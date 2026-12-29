package com.youwei.padmidi;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.text.InputType;
import android.graphics.Insets;
import android.view.Gravity;
import android.view.View;
import android.view.DragEvent;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

/**
 * 鼓垫 MIDI：13 个方块鼓垫，按演奏习惯排布。
 * 可同时通过三种方式把 Note On / Note Off 发给电脑：
 * - USB MIDI（插线，通知栏「USB 用途」切到 MIDI）
 * - Wi-Fi MIDI（RTP-MIDI，局域网直连电脑的 MIDI 网络会话）
 * - 蓝牙 MIDI（BLE MIDI，电脑搜索蓝牙 MIDI 设备）
 */
public class MainActivity extends Activity implements PadView.Listener, MidiOut.Listener {

    private static final String PREFS = "padmidi";
    private static final int REQ_BLE = 1001;

    /** 鼓垫对应 GM 鼓组音符号，名称与映射按 .drm 鼓组定义（已去掉名称末尾的 * 号） */
    private static final String[] DEFAULT_NAMES = {
            "底鼓", "军鼓边击", "传统小军鼓", "踩镲",
            "踏踩镲", "嗵3", "开音踩镲", "嗵2",
            "强音镲 1", "嗵1", "钉钉镲", "钉钉镲帽",
            "强音镲2"
    };
    private static final int[] DEFAULT_NOTES = {36, 37, 38, 42, 44, 45, 46, 48, 49, 50, 51, 53, 55};
    private static final int[] PAD_COLORS = {
            0xFFC62828, 0xFFE65100, 0xFFEF6C00, 0xFF2E7D32,
            0xFF558B2F, 0xFF1E88E5, 0xFF43A047, 0xFF1976D2,
            0xFF8E24AA, 0xFF1565C0, 0xFF5E35B1, 0xFFAD1457,
            0xFF4527A0
    };

    /** 方块在屏幕上的排布顺序（元素是 DEFAULT_ 数组里的下标，-1 表示空位），默认布局为用户手动编排后固化的结果 */
    private static final int EMPTY = -1;
    private static final int GRID_SLOTS = 16; // 4 列 × 4 行，空位也能放
    private static final int[] LAYOUT_ORDER = {
            8, EMPTY, 12, 11,
            3, 9, 7, 10,
            6, 2, 1, 5,
            4, EMPTY, 0, EMPTY
    };

    private SharedPreferences prefs;
    private MidiOut midi;
    private RtpMidi rtp;
    private BleMidi ble;
    private DrumSfx sfx;
    private boolean rtpOn;
    private boolean bleOn;
    private boolean audition = true;

    private final PadView[] slotPads = new PadView[GRID_SLOTS];
    private int[] order;
    private boolean adjustMode;
    private int dragSourceSlot = -1;
    private int hoverSlot = -1;
    private TextView layoutChip;
    private TextView kitChip;
    private TextView auditionChip;
    private TextView statusText;
    private TextView logText;
    private TextView channelText;
    private TextView usbChip;
    private TextView rtpChip;
    private TextView bleChip;
    private int channel = 9; // 0 起算：9 = MIDI 通道 10（GM 鼓组默认通道）

    private String usbStatus = "正在查找 USB MIDI 端口…";
    private boolean usbConnected;
    private String rtpStatus = "未开启";
    private boolean rtpConnected;
    private String bleStatus = "未开启";
    private boolean bleConnected;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        // 鼓组映射换过一版：清掉旧版本按索引存的鼓垫名称/音符，避免错配
        if (!prefs.getBoolean("schema_v2", false)) {
            SharedPreferences.Editor ed = prefs.edit();
            for (int i = 0; i < 16; i++) {
                ed.remove("name_" + i);
                ed.remove("note_" + i);
            }
            ed.putBoolean("schema_v2", true).apply();
        }
        channel = prefs.getInt("channel", 9);
        order = loadOrder();
        audition = prefs.getBoolean("audition", true);
        sfx = new DrumSfx(this);
        sfx.setKit(prefs.getInt("kit", 0));

        buildUi();

        midi = new MidiOut(this);
        midi.setListener(this);

        rtp = new RtpMidi(this);
        rtp.setListener((text, connected) -> {
            rtpStatus = text;
            rtpConnected = connected;
            updateStatusText();
        });

        ble = new BleMidi(this);
        ble.setListener((text, connected) -> {
            bleStatus = text;
            bleConnected = connected;
            updateStatusText();
        });

        // 恢复上次开着的无线输出，打开 App 就自动连
        if (prefs.getBoolean("rtp_on", false)) {
            rtpOn = true;
            rtp.start();
        }
        if (prefs.getBoolean("ble_on", false) && hasBlePermission()) {
            bleOn = ble.start();
        }
        updateChips();
        updateAuditionChip();
        updateStatusText();
    }

    private boolean hasBlePermission() {
        if (Build.VERSION.SDK_INT < 31) return true;
        return checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
                && checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE) == PackageManager.PERMISSION_GRANTED;
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFF101014);
        int p = dp(12);
        root.setPadding(p, p, p, p);
        final int base = p;
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            int top;
            int bottom;
            if (Build.VERSION.SDK_INT >= 30) {
                Insets bars = insets.getInsets(WindowInsets.Type.systemBars());
                top = bars.top;
                bottom = bars.bottom;
            } else {
                top = insets.getSystemWindowInsetTop();
                bottom = insets.getSystemWindowInsetBottom();
            }
            v.setPadding(base, base + top, base, base + bottom);
            return insets;
        });

        // ---- 顶部：连接状态 + 通道 ----
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);

        statusText = new TextView(this);
        statusText.setTextSize(13);
        statusText.setTextColor(0xFFFFB74D);
        header.addView(statusText, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        channelText = new TextView(this);
        channelText.setTextSize(16);
        channelText.setTextColor(Color.WHITE);
        channelText.setPadding(dp(14), dp(8), dp(14), dp(8));
        channelText.setBackgroundColor(0xFF30303A);
        channelText.setOnClickListener(v -> cycleChannel());
        channelText.setOnLongClickListener(v -> {
            setChannel(9);
            Toast.makeText(this, "已重置为通道 10（GM 鼓组）", Toast.LENGTH_SHORT).show();
            return true;
        });
        header.addView(channelText);
        root.addView(header);

        // ---- 输出方式开关 ----
        LinearLayout modes = new LinearLayout(this);
        modes.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams modesLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        modesLp.topMargin = dp(8);
        root.addView(modes, modesLp);

        usbChip = makeChip("USB 外设");
        rtpChip = makeChip("Wi-Fi MIDI · 关");
        bleChip = makeChip("蓝牙 MIDI · 关");
        layoutChip = makeChip("编排 · 关");
        modes.addView(usbChip, chipLp());
        modes.addView(rtpChip, chipLp());
        modes.addView(bleChip, chipLp());
        modes.addView(layoutChip, chipLp());

        usbChip.setOnClickListener(v -> {
            midi.start();
            Toast.makeText(this, "已重新扫描 USB 端口", Toast.LENGTH_SHORT).show();
        });
        rtpChip.setOnClickListener(v -> toggleRtp());
        rtpChip.setOnLongClickListener(v -> {
            showRtpManualDialog();
            return true;
        });
        bleChip.setOnClickListener(v -> toggleBle());
        layoutChip.setOnClickListener(v -> toggleAdjustMode());
        layoutChip.setOnLongClickListener(v -> {
            prefs.edit().remove("custom_order").apply();
            order = LAYOUT_ORDER.clone();
 for (int k = 0; k < slotPads.length; k++) bindSlot(k);
            Toast.makeText(this, "已恢复默认布局", Toast.LENGTH_SHORT).show();
            return true;
        });

        // ---- 本地音源（点击鼓垫先听到声音） ----
        LinearLayout soundRow = new LinearLayout(this);
        soundRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams soundLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        soundLp.topMargin = dp(6);
        root.addView(soundRow, soundLp);

        kitChip = makeChip("音源 · " + DrumSfx.KIT_NAMES[sfx.getKit()]);
        auditionChip = makeChip("试听 · 开");
        soundRow.addView(kitChip, chipLp(2f));
        soundRow.addView(auditionChip, chipLp(1f));

        kitChip.setOnClickListener(v -> {
            sfx.setKit(sfx.getKit() + 1);
            prefs.edit().putInt("kit", sfx.getKit()).apply();
            kitChip.setText("音源 · " + DrumSfx.KIT_NAMES[sfx.getKit()]);
            if (audition) sfx.play(2, 120); // 换音源时敲一下军鼓试听
        });
        kitChip.setOnLongClickListener(v -> {
            new AlertDialog.Builder(this)
                    .setTitle("鼓音源说明")
                    .setMessage(DrumSfx.KIT_CREDIT)
                    .setPositiveButton("知道了", null)
                    .show();
            return true;
        });
        auditionChip.setOnClickListener(v -> {
            audition = !audition;
            prefs.edit().putBoolean("audition", audition).apply();
            updateAuditionChip();
            if (audition) sfx.play(0, 120);
        });

        // ---- 提示 ----
        logText = new TextView(this);
        logText.setTextSize(13);
        logText.setTextColor(0xFF9E9E9E);
        logText.setText("点鼓垫发声 · 长按鼓垫可改名称和音符 · 点右上角切通道 · Wi-Fi MIDI 自动搜索电脑（长按可手动填 IP）");
        LinearLayout.LayoutParams logLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        logLp.topMargin = dp(4);
        root.addView(logText, logLp);

        // ---- 鼓垫网格 ----
        LinearLayout grid = new LinearLayout(this);
        grid.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams gridLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        gridLp.topMargin = dp(6);
        root.addView(grid, gridLp);

        int cols = 4;
        int rows = (GRID_SLOTS + cols - 1) / cols;
        for (int r = 0; r < rows; r++) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            grid.addView(row, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
            for (int c = 0; c < cols; c++) {
                int k = r * cols + c;
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
                int mg = dp(5);
                lp.setMargins(mg, mg, mg, mg);
                PadView pad = new PadView(this);
                pad.setListener(this);
                pad.setOnDragListener(this::onDrag);
                slotPads[k] = pad;
                bindSlot(k);
                row.addView(pad, lp);
            }
        }

        updateChannelText();
        setContentView(root);
    }

    private TextView makeChip(String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(14);
        t.setTextColor(Color.WHITE);
        t.setGravity(Gravity.CENTER);
        t.setPadding(0, dp(8), 0, dp(8));
        t.setBackgroundColor(0xFF30303A);
        return t;
    }

    private LinearLayout.LayoutParams chipLp() {
        return chipLp(1f);
    }

    private LinearLayout.LayoutParams chipLp(float weight) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, weight);
        lp.setMargins(dp(3), 0, dp(3), 0);
        return lp;
    }

    private void updateAuditionChip() {
        auditionChip.setText(audition ? "试听 · 开" : "试听 · 关");
        auditionChip.setBackgroundColor(audition ? 0xFF2E7D32 : 0xFF30303A);
    }

    private void updateChips() {
        rtpChip.setText(rtpOn ? "Wi-Fi MIDI · 开" : "Wi-Fi MIDI · 关");
        rtpChip.setBackgroundColor(rtpOn ? 0xFF2E7D32 : 0xFF30303A);
        bleChip.setText(bleOn ? "蓝牙 MIDI · 开" : "蓝牙 MIDI · 关");
        bleChip.setBackgroundColor(bleOn ? 0xFF2E7D32 : 0xFF30303A);
    }

    private void updateStatusText() {
        if (statusText == null) return;
        statusText.setText("USB  " + usbStatus + "\nWi-Fi  " + rtpStatus + "\n蓝牙  " + bleStatus);
        statusText.setTextColor((usbConnected || rtpConnected || bleConnected)
                ? 0xFF66BB6A : 0xFFFFB74D);
    }

    private void toggleRtp() {
        rtpOn = !rtpOn;
        prefs.edit().putBoolean("rtp_on", rtpOn).apply();
        if (rtpOn) {
            rtp.start();
        } else {
            rtp.stop();
        }
        updateChips();
        updateStatusText();
    }

    private void showRtpManualDialog() {
        final EditText ipEt = new EditText(this);
        ipEt.setHint("电脑 IP，如 192.168.1.100");
        ipEt.setInputType(InputType.TYPE_CLASS_TEXT);
        ipEt.setText(prefs.getString("rtp_ip", ""));
        LinearLayout box = new LinearLayout(this);
        box.setPadding(dp(24), dp(8), dp(24), 0);
        box.addView(ipEt);

        new AlertDialog.Builder(this)
                .setTitle("手动连接电脑（Wi-Fi MIDI）")
                .setView(box)
                .setPositiveButton("连接", (d, w) -> {
                    String ip = ipEt.getText().toString().trim();
                    if (ip.isEmpty()) return;
                    prefs.edit().putString("rtp_ip", ip).apply();
                    if (!rtpOn) {
                        rtpOn = true;
                        rtp.start();
                    }
                    prefs.edit().putBoolean("rtp_on", true).apply();
                    rtp.connectManual(ip, RtpMidi.DEFAULT_PORT);
                    updateChips();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void toggleBle() {
        if (!bleOn) {
            if (!hasBlePermission()) {
                requestPermissions(new String[]{
                        Manifest.permission.BLUETOOTH_CONNECT,
                        Manifest.permission.BLUETOOTH_ADVERTISE}, REQ_BLE);
                return;
            }
            bleOn = ble.start();
        } else {
            bleOn = false;
            ble.stop();
        }
        prefs.edit().putBoolean("ble_on", bleOn).apply();
        updateChips();
        updateStatusText();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_BLE) {
            boolean granted = grantResults.length > 0;
            for (int r : grantResults) {
                if (r != PackageManager.PERMISSION_GRANTED) granted = false;
            }
            if (granted) {
                bleOn = ble.start();
                prefs.edit().putBoolean("ble_on", bleOn).apply();
                updateChips();
                updateStatusText();
            } else {
                Toast.makeText(this, "需要「附近的设备」权限才能开蓝牙 MIDI", Toast.LENGTH_SHORT).show();
            }
        }
    }

    private int[] loadOrder() {
        int n = DEFAULT_NAMES.length;
        String s = prefs.getString("custom_order", null);
        if (s != null && !s.isEmpty()) {
            String[] parts = s.split(",");
            // 旧版只存 13 个鼓垫的位置，读到时在末尾补 3 个空位
            if (parts.length == n) {
                String[] expanded = new String[GRID_SLOTS];
                System.arraycopy(parts, 0, expanded, 0, n);
                for (int i = n; i < GRID_SLOTS; i++) expanded[i] = String.valueOf(EMPTY);
                parts = expanded;
            }
            if (parts.length == GRID_SLOTS) {
                try {
                    int[] arr = new int[GRID_SLOTS];
                    boolean[] seen = new boolean[n];
                    for (int i = 0; i < GRID_SLOTS; i++) {
                        int v = Integer.parseInt(parts[i].trim());
                        if (v != EMPTY) {
                            if (v < 0 || v >= n || seen[v]) return LAYOUT_ORDER.clone();
                            seen[v] = true;
                        }
                        arr[i] = v;
                    }
                    for (boolean b : seen) if (!b) return LAYOUT_ORDER.clone();
                    return arr;
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return LAYOUT_ORDER.clone();
    }

    private void saveOrder() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < order.length; i++) {
            if (i > 0) sb.append(",");
            sb.append(order[i]);
        }
        prefs.edit().putString("custom_order", sb.toString()).apply();
    }

    private void bindSlot(int k) {
        int idx = order[k];
        PadView p = slotPads[k];
        p.setCurrentIndex(idx);
        if (idx == EMPTY) {
            p.setPad(null, -1, 0);
            return;
        }
        String name = prefs.getString("name_" + idx, DEFAULT_NAMES[idx]);
        int note = prefs.getInt("note_" + idx, DEFAULT_NOTES[idx]);
        p.setPad(name, note, PAD_COLORS[idx]);
    }

    private int slotOf(PadView pad) {
        for (int k = 0; k < slotPads.length; k++) {
            if (slotPads[k] == pad) return k;
        }
        return -1;
    }

    private void swapSlots(int a, int b) {
        if (a < 0 || b < 0 || a == b) return;
        int t = order[a];
        order[a] = order[b];
        order[b] = t;
        bindSlot(a);
        bindSlot(b);
        saveOrder();
    }

    private void toggleAdjustMode() {
        adjustMode = !adjustMode;
        layoutChip.setText(adjustMode ? "编排 · 开" : "编排 · 关");
        layoutChip.setBackgroundColor(adjustMode ? 0xFF6A1B9A : 0xFF30303A);
        logText.setText(adjustMode
                ? "编排模式：长按方块拖动，拖到另一个方块或空位上松手（经过不换），再点「编排」退出"
                : "点鼓垫发声 · 长按鼓垫可改名称和音符 · 点右上角切通道 · Wi-Fi MIDI 自动搜索电脑（长按可手动填 IP）");
    }

    private boolean onDrag(View v, DragEvent ev) {
        PadView target = (PadView) v;
        int dst = slotOf(target);
        switch (ev.getAction()) {
            case DragEvent.ACTION_DRAG_STARTED:
                return true;
            case DragEvent.ACTION_DRAG_ENTERED:
                // 经过的方块只高亮，不交换；松手（DROP）才落位
                if (dst >= 0 && dst != dragSourceSlot) {
                    target.setHighlighted(true);
                    hoverSlot = dst;
                }
                return true;
            case DragEvent.ACTION_DRAG_EXITED:
                target.setHighlighted(false);
                if (hoverSlot == dst) hoverSlot = -1;
                return true;
            case DragEvent.ACTION_DROP:
                target.setHighlighted(false);
                if (dst >= 0 && dst != dragSourceSlot) swapSlots(dragSourceSlot, dst);
                hoverSlot = -1;
                return true;
            case DragEvent.ACTION_DRAG_ENDED:
                for (PadView p : slotPads) {
                    if (p != null) p.setHighlighted(false);
                }
                dragSourceSlot = -1;
                hoverSlot = -1;
                return true;
        }
        return false;
    }

    private void refreshPad(int index) {
        for (int k = 0; k < order.length; k++) {
            if (order[k] == index) {
                bindSlot(k);
                return;
            }
        }
    }

    private void updateChannelText() {
        channelText.setText("MIDI 通道 " + (channel + 1));
    }

    private void cycleChannel() {
        setChannel((channel + 1) % 16);
    }

    private void setChannel(int ch) {
        channel = ((ch % 16) + 16) % 16;
        prefs.edit().putInt("channel", channel).apply();
        updateChannelText();
    }

    // ---------------- 鼓垫 → 三种输出 ----------------

    @Override
    public void onPadDown(PadView pad, int velocity) {
        if (adjustMode || pad.getCurrentIndex() == EMPTY) return;
        if (audition && sfx != null) sfx.play(pad.getCurrentIndex(), velocity);
        byte[] msg = {
                (byte) (0x90 | (channel & 0x0F)),
                (byte) (pad.getNote() & 0x7F),
                (byte) (velocity & 0x7F)
        };
        dispatchMidi(msg, "Note On  ch" + (channel + 1) + "  note " + pad.getNote() + "  vel " + velocity);
    }

    @Override
    public void onPadUp(PadView pad) {
        if (adjustMode || pad.getCurrentIndex() == EMPTY) return;
        byte[] msg = {
                (byte) (0x80 | (channel & 0x0F)),
                (byte) (pad.getNote() & 0x7F),
                0
        };
        dispatchMidi(msg, "Note Off ch" + (channel + 1) + "  note " + pad.getNote());
    }

    private void dispatchMidi(byte[] msg, String description) {
        midi.sendRaw(msg);
        if (rtpOn) rtp.sendMidi(msg);
        if (bleOn) ble.send(msg);
        logText.setText("▸ " + description);
    }

    @Override
    public void onPadLongPress(PadView pad) {
        if (pad.getCurrentIndex() == EMPTY) return; // 空位不能拖也不能编辑
        if (adjustMode) {
            startDrag(pad);
            return;
        }
        showEditDialog(pad.getCurrentIndex());
    }

    private void startDrag(PadView pad) {
        dragSourceSlot = slotOf(pad);
        ClipData clip = ClipData.newPlainText("slot", String.valueOf(dragSourceSlot));
        pad.startDrag(clip, new View.DragShadowBuilder(pad), null, 0);
    }

    // ---------------- MidiOut.Listener ----------------

    @Override
    public void onStatusChanged(String status, boolean connected) {
        usbStatus = status;
        usbConnected = connected;
        updateStatusText();
    }

    @Override
    protected void onResume() {
        super.onResume();
        midi.start(); // 切回前台时重新扫一次 USB 外设端口
    }

    @Override
    protected void onDestroy() {
        if (rtp != null) rtp.stop();
        if (ble != null) ble.stop();
        if (sfx != null) sfx.release();
        midi.release();
        super.onDestroy();
    }

    // ---------------- 编辑鼓垫 ----------------

    private void showEditDialog(final int index) {
        int slot = -1;
 for (int k = 0; k < order.length; k++) if (order[k] == index) { slot = k; break; }
        final PadView pad = slot >= 0 ? slotPads[slot] : null;

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(24), dp(8), dp(24), 0);

        final EditText nameEt = new EditText(this);
        nameEt.setHint("名称");
        nameEt.setText(pad.getLabel());
        box.addView(nameEt);

        final EditText noteEt = new EditText(this);
        noteEt.setHint("MIDI 音符 0–127");
        noteEt.setInputType(InputType.TYPE_CLASS_NUMBER);
        noteEt.setText(String.valueOf(pad.getNote()));
        box.addView(noteEt);

        new AlertDialog.Builder(this)
                .setTitle("编辑鼓垫 " + (index + 1))
                .setView(box)
                .setPositiveButton("保存", (d, w) -> {
                    String name = nameEt.getText().toString().trim();
                    if (name.isEmpty()) name = DEFAULT_NAMES[index];
                    int note;
                    try {
                        note = Integer.parseInt(noteEt.getText().toString().trim());
                    } catch (NumberFormatException e) {
                        note = DEFAULT_NOTES[index];
                    }
                    note = Math.max(0, Math.min(127, note));
                    prefs.edit()
                            .putString("name_" + index, name)
                            .putInt("note_" + index, note)
                            .apply();
                    refreshPad(index);
                })
                .setNeutralButton("恢复默认", (d, w) -> {
                    prefs.edit()
                            .remove("name_" + index)
                            .remove("note_" + index)
                            .apply();
                    refreshPad(index);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
