package com.youwei.padmidi;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattServer;
import android.bluetooth.BluetoothGattServerCallback;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.AdvertiseCallback;
import android.bluetooth.le.AdvertiseData;
import android.bluetooth.le.AdvertiseSettings;
import android.bluetooth.le.BluetoothLeAdvertiser;
import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;
import android.os.SystemClock;
import android.util.Log;

import java.util.Arrays;
import java.util.UUID;

/**
 * BLE MIDI（蓝牙低功耗 MIDI）输出：把平板变成一台 BLE MIDI 乐器。
 *
 * 原理：
 * - 平板端开一个 GATT 服务（UUID 03B80E5A-…-6CE34EC4C700），特征 7772E5DB-…-F2669D106BF3，支持 Notify；
 * - 同时发 BLE 广播（带服务 UUID 和设备名），电脑作为中心设备连上来、订阅 Notify 后，
 *   每条 MIDI 消息打包成 [时间戳高字节, 时间戳低字节, 状态, 数据1, 数据2] 用通知发出；
 * - 电脑端（macOS「音频 MIDI 设置 → MIDI 工作室 → 蓝牙」、Windows 10+、Android 都可以）直接识别为蓝牙 MIDI 设备。
 */
public class BleMidi {

    private static final String TAG = "PadMidi";
    public static final UUID SERVICE_UUID = UUID.fromString("03b80e5a-ede8-4b33-a751-6ce34ec4c700");
    public static final UUID CHAR_UUID = UUID.fromString("7772e5db-3868-4112-a1a9-f2669d106bf3");
    private static final UUID CCCD_UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    public interface Listener {
        void onState(String text, boolean connected);
    }

    private final Context ctx;
    private final Handler main = new Handler(Looper.getMainLooper());
    private Listener listener;

    private BluetoothManager bm;
    private BluetoothGattServer server;
    private BluetoothGattCharacteristic midiChar;
    private BluetoothLeAdvertiser advertiser;
    private BluetoothDevice device;      // 已连接的电脑
    private boolean notifyEnabled;
    private boolean advertising;
    private boolean advertiseWithName = true;
    private boolean running;
    private volatile String lastStatus = "未开启";
    private volatile boolean lastConnected;

    public BleMidi(Context context) {
        ctx = context.getApplicationContext();
        bm = (BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
    }

    public void setListener(Listener l) {
        listener = l;
    }

    public boolean isConnected() {
        return lastConnected;
    }

    public String status() {
        return lastStatus;
    }

    /** 开启蓝牙 MIDI 广播（主线程调用） */
    public boolean start() {
        if (running) return true;
        BluetoothAdapter adapter = bm == null ? null : bm.getAdapter();
        if (adapter == null) {
            setState("这台设备没有蓝牙", false);
            return false;
        }
        try {
            if (!adapter.isEnabled()) {
                setState("请先打开系统蓝牙", false);
                return false;
            }
            server = bm.openGattServer(ctx, gattCallback);
            if (server == null) {
                setState("打开蓝牙服务失败", false);
                return false;
            }
            midiChar = new BluetoothGattCharacteristic(CHAR_UUID,
                    BluetoothGattCharacteristic.PROPERTY_READ
                            | BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE
                            | BluetoothGattCharacteristic.PROPERTY_NOTIFY,
                    BluetoothGattCharacteristic.PERMISSION_READ
                            | BluetoothGattCharacteristic.PERMISSION_WRITE);
            midiChar.addDescriptor(new BluetoothGattDescriptor(CCCD_UUID,
                    BluetoothGattDescriptor.PERMISSION_READ | BluetoothGattDescriptor.PERMISSION_WRITE));
            BluetoothGattService svc = new BluetoothGattService(SERVICE_UUID,
                    BluetoothGattService.SERVICE_TYPE_PRIMARY);
            svc.addCharacteristic(midiChar);
            if (!server.addService(svc)) {
                setState("注册蓝牙 MIDI 服务失败", false);
                try {
                    server.close();
                } catch (Exception ignored) {
                }
                server = null;
                return false;
            }
        } catch (SecurityException e) {
            Log.w(TAG, "ble permission missing", e);
            setState("缺少蓝牙权限", false);
            return false;
        } catch (Exception e) {
            Log.w(TAG, "ble start failed", e);
            setState("蓝牙启动失败：" + e.getMessage(), false);
            return false;
        }
        running = true;
        notifyEnabled = false;
        device = null;
        advertiseWithName = true;
        startAdvertising(adapter);
        return true;
    }

    /** 关闭蓝牙 MIDI（主线程调用） */
    public void stop() {
        running = false;
        stopAdvertising();
        try {
            BluetoothDevice d = device;
            BluetoothGattServer s = server;
            if (s != null) {
                if (d != null) s.cancelConnection(d);
                s.close();
            }
        } catch (Exception ignored) {
        }
        server = null;
        midiChar = null;
        device = null;
        notifyEnabled = false;
        setState("未开启", false);
    }

    /**
     * 发一条 MIDI 消息（主线程调用）。
     * BLE MIDI 包：bit7=1 的时间戳高字节（6 位）+ 时间戳低字节（7 位）+ MIDI 字节。
     */
    public boolean send(byte[] midi) {
        BluetoothGattServer s = server;
        BluetoothDevice d = device;
        BluetoothGattCharacteristic ch = midiChar;
        if (!running || s == null || d == null || ch == null || !notifyEnabled
                || midi == null || midi.length == 0) {
            return false;
        }
        int t = (int) (SystemClock.elapsedRealtime() & 0x1FFF);
        byte[] pkt = new byte[midi.length + 2];
        pkt[0] = (byte) (0x80 | ((t >> 7) & 0x3F));
        pkt[1] = (byte) (t & 0x7F);
        System.arraycopy(midi, 0, pkt, 2, midi.length);
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                s.notifyCharacteristicChanged(d, ch, false, pkt);
            } else {
                ch.setValue(pkt);
                s.notifyCharacteristicChanged(d, ch, false);
            }
            return true;
        } catch (Exception e) {
            Log.w(TAG, "ble notify failed", e);
            return false;
        }
    }

    // ======================= GATT 回调 =======================

    private final BluetoothGattServerCallback gattCallback = new BluetoothGattServerCallback() {
        @Override
        public void onServiceAdded(int status, BluetoothGattService service) {
            Log.i(TAG, "ble service added status=" + status);
        }

        @Override
        public void onConnectionStateChange(BluetoothDevice d, int status, int newState) {
            Log.i(TAG, "ble connection state=" + newState + " device=" + d);
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                device = d;
                notifyEnabled = false;
                stopAdvertising();
                setState("已连接：" + deviceName(d) + "，等待开启 MIDI 通知…", false);
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                if (device != null && device.equals(d)) {
                    device = null;
                    notifyEnabled = false;
                    if (running) startAdvertising(bm == null ? null : bm.getAdapter());
                    setState("广播中，等待电脑连接…", false);
                }
            }
        }

        @Override
        public void onCharacteristicReadRequest(BluetoothDevice d, int requestId, int offset,
                                                BluetoothGattCharacteristic ch) {
            BluetoothGattServer s = server;
            if (s == null) return;
            byte[] val = ch.getValue() == null ? new byte[0] : ch.getValue();
            if (offset > val.length) {
                s.sendResponse(d, requestId, BluetoothGatt.GATT_INVALID_OFFSET, offset, new byte[0]);
                return;
            }
            s.sendResponse(d, requestId, BluetoothGatt.GATT_SUCCESS, offset,
                    Arrays.copyOfRange(val, offset, val.length));
        }

        @Override
        public void onCharacteristicWriteRequest(BluetoothDevice d, int requestId,
                                                 BluetoothGattCharacteristic ch, boolean preparedWrite,
                                                 boolean responseNeeded, int offset, byte[] value) {
            BluetoothGattServer s = server;
            if (s != null && responseNeeded) {
                s.sendResponse(d, requestId, BluetoothGatt.GATT_SUCCESS, offset, new byte[0]);
            }
        }

        @Override
        public void onDescriptorReadRequest(BluetoothDevice d, int requestId, int offset,
                                            BluetoothGattDescriptor desc) {
            BluetoothGattServer s = server;
            if (s == null) return;
            byte[] val = notifyEnabled
                    ? BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    : BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE;
            if (offset != 0) {
                s.sendResponse(d, requestId, BluetoothGatt.GATT_INVALID_OFFSET, offset, new byte[0]);
                return;
            }
            s.sendResponse(d, requestId, BluetoothGatt.GATT_SUCCESS, offset, val);
        }

        @Override
        public void onDescriptorWriteRequest(BluetoothDevice d, int requestId, BluetoothGattDescriptor descriptor,
                                             boolean preparedWrite, boolean responseNeeded, int offset,
                                             byte[] value) {
            BluetoothGattServer s = server;
            if (s != null && responseNeeded) {
                s.sendResponse(d, requestId, BluetoothGatt.GATT_SUCCESS, offset, new byte[0]);
            }
            if (!CCCD_UUID.equals(descriptor.getUuid())) return;
            boolean enabled = value == null || value.length == 0 || (value[0] & 0x01) != 0;
            notifyEnabled = enabled;
            if (enabled) {
                setState("已连接：" + deviceName(d), true);
            } else {
                setState("已连接：" + deviceName(d) + "（MIDI 通道未开启）", false);
            }
        }
    };

    // ======================= 广播 =======================

    private synchronized void startAdvertising(BluetoothAdapter adapter) {
        if (!running || advertising || adapter == null) return;
        advertiser = adapter.getBluetoothLeAdvertiser();
        if (advertiser == null) {
            setState("这台设备不支持蓝牙 LE 广播", false);
            return;
        }
        AdvertiseSettings settings = new AdvertiseSettings.Builder()
                .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
                .setConnectable(true)
                .setTimeout(0)
                .build();
        AdvertiseData data = new AdvertiseData.Builder()
                .setIncludeDeviceName(false)
                .addServiceUuid(new ParcelUuid(SERVICE_UUID))
                .build();
        AdvertiseData scanResp = new AdvertiseData.Builder()
                .setIncludeDeviceName(advertiseWithName)
                .build();
        try {
            advertiser.startAdvertising(settings, data, scanResp, advertiseCallback);
        } catch (Exception e) {
            Log.w(TAG, "ble advertise failed", e);
            setState("蓝牙广播失败：" + e.getMessage(), false);
        }
    }

    private synchronized void stopAdvertising() {
        if (!advertising || advertiser == null) return;
        try {
            advertiser.stopAdvertising(advertiseCallback);
        } catch (Exception ignored) {
        }
        advertising = false;
    }

    private final AdvertiseCallback advertiseCallback = new AdvertiseCallback() {
        @Override
        public void onStartSuccess(AdvertiseSettings settingsInEffect) {
            advertising = true;
            setState("广播中，等待电脑连接…", false);
        }

        @Override
        public void onStartFailure(int errorCode) {
            Log.w(TAG, "ble advertise failure code=" + errorCode);
            advertising = false;
            if (errorCode == AdvertiseCallback.ADVERTISE_FAILED_DATA_TOO_LARGE && advertiseWithName) {
                // 设备名太长时去掉扫描响应里的名称再试
                advertiseWithName = false;
                startAdvertising(bm == null ? null : bm.getAdapter());
                return;
            }
            setState("蓝牙广播失败（" + errorCode + "）", false);
        }
    };

    private String deviceName(BluetoothDevice d) {
        try {
            String n = d.getName();
            if (n != null && !n.isEmpty()) return n;
        } catch (Exception ignored) {
        }
        return "电脑";
    }

    private void setState(String text, boolean connected) {
        lastStatus = text;
        lastConnected = connected;
        Log.i(TAG, "ble: " + text);
        Listener l = listener;
        if (l != null) main.post(() -> l.onState(text, connected));
    }
}