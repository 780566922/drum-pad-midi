package com.youwei.padmidi;

import android.content.Context;
import android.media.midi.MidiDevice;
import android.media.midi.MidiDeviceInfo;
import android.media.midi.MidiInputPort;
import android.media.midi.MidiManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.util.Log;

import java.io.IOException;
import java.util.Locale;

/**
 * 通过 Android 的“USB 外设端口”把 MIDI 消息发给电脑。
 *
 * 原理：
 * 1. 平板用数据线连接电脑，把通知栏里的“USB 用途”切换为 MIDI；
 * 2. Android 的 MidiManager 会多出一个名字里带 “Peripheral” 的设备
 *    （AOSP 里叫 “Android USB Peripheral Port”）；
 * 3. 打开这个设备的输入端口（MidiInputPort），把 MIDI 字节写进去；
 * 4. 电脑端（macOS / Windows / Linux）就会识别到一个标准 MIDI 设备，
 *    名字通常是平板型号（例如“一加平板 3 Pro”）。
 *
 * 所有 MIDI 调用都放在自己的 HandlerThread 里，避免卡 UI。
 */
public class MidiOut {

    private static final String TAG = "PadMidi";

    public interface Listener {
        /** 连接状态变化（已切回主线程回调） */
        void onStatusChanged(String status, boolean connected);
    }

    private final MidiManager midiManager;
    private final HandlerThread thread;
    private final Handler handler;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private Listener listener;

    private MidiDevice device;
    private MidiInputPort inputPort;
    private int openedDeviceId = -1;

    private final MidiManager.DeviceCallback deviceCallback = new MidiManager.DeviceCallback() {
        @Override
        public void onDeviceAdded(MidiDeviceInfo info) {
            Log.i(TAG, "device added: " + nameOf(info));
            rescan();
        }

        @Override
        public void onDeviceRemoved(MidiDeviceInfo info) {
            Log.i(TAG, "device removed: " + nameOf(info));
            rescan();
        }
    };

    public MidiOut(Context context) {
        midiManager = (MidiManager) context.getApplicationContext()
                .getSystemService(Context.MIDI_SERVICE);
        thread = new HandlerThread("PadMidiMidi");
        thread.start();
        handler = new Handler(thread.getLooper());
        if (midiManager != null) {
            midiManager.registerDeviceCallback(deviceCallback, handler);
        }
    }

    public void setListener(Listener l) {
        listener = l;
    }

    /** 扫描并连接 USB 外设端口（在 onResume / 启动时调用） */
    public void start() {
        handler.post(this::rescan);
    }

    public void release() {
        handler.post(() -> {
            if (midiManager != null) {
                midiManager.unregisterDeviceCallback(deviceCallback);
            }
            closeDevice();
            thread.quitSafely();
        });
    }

    private static String nameOf(MidiDeviceInfo info) {
        if (info == null) return "";
        Bundle props = info.getProperties();
        String name = props == null ? null : props.getString(MidiDeviceInfo.PROPERTY_NAME);
        return name == null ? "" : name;
    }

    private void rescan() {
        if (midiManager == null) {
            status("这台设备没有 MIDI 服务", false);
            return;
        }
        MidiDeviceInfo[] devices = midiManager.getDevices();
        MidiDeviceInfo found = null;
        MidiDeviceInfo single = devices.length == 1 ? devices[0] : null;
        StringBuilder names = new StringBuilder();
        for (MidiDeviceInfo info : devices) {
            String n = nameOf(info);
            Log.i(TAG, "MIDI device: [" + n + "] type=" + info.getType()
                    + " id=" + info.getId()
                    + " in=" + info.getInputPortCount()
                    + " out=" + info.getOutputPortCount());
            if (names.length() > 0) names.append(" | ");
            names.append(n);
            String lower = n.toLowerCase(Locale.ROOT);
            // AOSP 命名：Android USB Peripheral Port；个别 ROM 可能改名，所以多匹配几种写法
            if (lower.contains("peripheral") || lower.contains("usb peripheral") || n.contains("外设")) {
                found = info;
            }
        }
        // 兜底：只有一个 MIDI 设备时直接采用（切到 MIDI 模式后通常只剩外设端口）
        if (found == null) found = single;
        Log.i(TAG, "scan: " + devices.length + " device(s): " + names);

        if (found == null) {
            closeDevice();
            status("未找到 USB 外设端口 · 请在通知栏把「USB 用途」切换为 MIDI", false);
            return;
        }
        if (inputPort != null && openedDeviceId == found.getId()) {
            status("已连接：" + nameOf(found), true);
            return;
        }
        openDevice(found);
    }

    private void openDevice(MidiDeviceInfo info) {
        closeDevice();
        final String devName = nameOf(info);
        midiManager.openDevice(info, device -> {
            if (device == null) {
                status("打开 MIDI 设备失败：" + devName, false);
                return;
            }
            MidiInputPort port = null;
            for (MidiDeviceInfo.PortInfo p : device.getInfo().getPorts()) {
                Log.i(TAG, "  port " + p.getPortNumber() + " [" + p.getName()
                        + "] type=" + p.getType());
                if (p.getType() == MidiDeviceInfo.PortInfo.TYPE_INPUT) {
                    port = device.openInputPort(p.getPortNumber());
                    if (port != null) break;
                }
            }
            if (port == null) {
                try {
                    device.close();
                } catch (IOException ignored) {
                }
                status("设备没有可用的输入端口：" + devName, false);
                return;
            }
            this.device = device;
            this.inputPort = port;
            this.openedDeviceId = info.getId();
            Log.i(TAG, "connected: " + devName + " port=" + port.getPortNumber());
            status("已连接：" + devName, true);
        }, handler);
    }

    private void closeDevice() {
        if (inputPort != null) {
            try {
                inputPort.close();
            } catch (IOException ignored) {
            }
            inputPort = null;
        }
        if (device != null) {
            try {
                device.close();
            } catch (IOException ignored) {
            }
            device = null;
        }
        openedDeviceId = -1;
    }

    // ---------------- 发送 MIDI ----------------

    /** 直接发送一条原始 MIDI 字节（如 90 24 6E = 通道 1 音符 36 力度 110） */
    public void sendRaw(byte[] data) {
        handler.post(() -> {
            MidiInputPort port = inputPort;
            if (port == null) {
                return; // 没连接就静默丢弃（状态栏已有提示）
            }
            try {
                port.send(data, 0, data.length);
            } catch (IOException e) {
                Log.e(TAG, "send failed", e);
                closeDevice();
                rescan();
            }
        });
    }

    private void status(String text, boolean connected) {
        Log.i(TAG, "status: " + text);
        if (listener != null) {
            mainHandler.post(() -> listener.onStatusChanged(text, connected));
        }
    }
}