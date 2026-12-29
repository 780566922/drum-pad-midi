package com.youwei.padmidi;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * RTP-MIDI（AppleMIDI 会话协议，RFC 6295）Wi-Fi 无线输出。
 *
 * 工作方式：
 * 1. 用 NsdManager 在局域网里找电脑（macOS 的「音频 MIDI 设置 → MIDI 网络」）发布的
 *    _apple-midi._udp 会话；也可以长按按钮手动填电脑 IP；
 * 2. 在本地 5004（控制）/ 5005（数据）两个相邻端口上完成 AppleMIDI 握手：
 *    邀请 IN → 对方回复 OK → 在数据端口再邀请一次 → 对方 OK → 会话建立；
 * 3. 建立后每秒发一次 CK 时钟同步心跳，鼓垫的 MIDI 字节用 RTP-MIDI 数据包（UDP 5005）发出。
 *
 * 也支持电脑主动发来邀请（广播的 IN 包），自动应答当应答方。
 */
public class RtpMidi {

    private static final String TAG = "PadMidi";
    public static final int DEFAULT_PORT = 5004;
    private static final byte[] SESSION_NAME = "鼓垫 MIDI".getBytes(StandardCharsets.UTF_8);
    /** 自动发现时优先连接的会话名关键词（命中任意一个即视为「自家电脑桥」） */
    private static final String[] PREFERRED_KEYWORDS = {"罗乐松萌", "mac", "平板", "鼓垫", "padbridge", "padmidi"};
    /** 名字里带这些的通常是手机/平板自己广播的僵尸会话，不作为电脑候选 */
    private static final String[] IGNORE_KEYWORDS = {"iphone", "ipad", "ipod"};

    public interface Listener {
        void onState(String text, boolean connected);
    }

    private static final int S_IDLE = 0;
    private static final int S_INVITING_CTRL = 1;
    private static final int S_INVITING_DATA = 2;
    private static final int S_WAIT_DATA_INV = 3;
    private static final int S_CONNECTED = 4;

    private final Context ctx;
    private final Handler main = new Handler(Looper.getMainLooper());
    private Listener listener;

    private volatile boolean running;
    private Thread thread;
    private Thread senderThread;
    private volatile DatagramSocket ctrlSock;
    private volatile DatagramSocket dataSock;
    private final LinkedBlockingQueue<Out> outQueue = new LinkedBlockingQueue<>();

    /** 待发送的 UDP 数据包（鼓垫在主线程触发，交给发送线程发，避免主线程网络异常） */
    private static final class Out {
        final byte[] data;
        final InetAddress addr;
        final int port;

        Out(byte[] data, InetAddress addr, int port) {
            this.data = data;
            this.addr = addr;
            this.port = port;
        }
    }
    private WifiManager.MulticastLock multicastLock;

    // ---- 以下只在 rtp 线程里读写 ----
    private int state = S_IDLE;
    private boolean initiator;
    private int mySsrc;
    private int myToken;
    private volatile InetAddress peerAddr;
    private volatile int peerCtrlPort = DEFAULT_PORT;
    private volatile int peerDataPort = DEFAULT_PORT + 1;
    private int peerSsrc;
    private String peerName = "";
    private int seq;
    private long lastInviteAt, lastAttemptAt, attemptStartAt, lastRxAt, lastSyncAt;

    // ---- 主线程写、rtp 线程读 ----
    private volatile InetAddress targetAddr;
    private volatile int targetPort = DEFAULT_PORT;
    private volatile String targetLabel = "";
    private volatile String manualIp;
    private volatile int manualPort = DEFAULT_PORT;
    private volatile boolean pendingSwitch;
    /** 手动指定过电脑 IP 后，Bonjour 自动发现到的其他会话不再抢占目标 */
    private volatile boolean manualMode;

    // ---- 状态快照，给 UI 用 ----
    private volatile String status = "未开启";
    private volatile boolean connected;
    private volatile int stateSnapshot = S_IDLE;

    private NsdManager nsdManager;
    private NsdManager.DiscoveryListener discoveryListener;
    private boolean discovering;
    private boolean resolving;
    private final ArrayDeque<NsdServiceInfo> resolveQueue = new ArrayDeque<>();
    private final Set<String> resolvedNames = new HashSet<>();

    /** 自动发现到的候选电脑会话（只在主线程读写） */
    private static final class Candidate {
        String name = "";
        InetAddress host;
        int port;
        int failures;
        long lastFailAt;
    }
    private final List<Candidate> candidates = new ArrayList<>();
    /** 当前连接目标是自动发现选出来的 */
    private volatile boolean autoTarget;
    private volatile int targetScore;
    private long lastDiscoveryAt;
    private boolean watchdogPosted;

    public RtpMidi(Context context) {
        ctx = context.getApplicationContext();
        nsdManager = (NsdManager) ctx.getSystemService(Context.NSD_SERVICE);
    }

    public void setListener(Listener l) {
        listener = l;
    }

    public boolean isConnected() {
        return connected;
    }

    /** 开启 Wi-Fi MIDI（主线程调用） */
    public void start() {
        if (running) return;
        running = true;
        Random r = new Random();
        mySsrc = r.nextInt() | 1;
        seq = r.nextInt(0xFFFF);
        state = S_IDLE;
        stateSnapshot = S_IDLE;
        connected = false;
        // 每次开启都重新走自动搜索（除非又手动指定 IP）
        manualMode = false;
        autoTarget = false;
        targetAddr = null;
        targetPort = DEFAULT_PORT;
        targetLabel = "";
        targetScore = 0;
        candidates.clear();
        resolveQueue.clear();
        resolvedNames.clear();
        resolving = false;
        thread = new Thread(this::loop, "PadMidiRtp");
        thread.start();
        senderThread = new Thread(this::senderLoop, "PadMidiRtpTx");
        senderThread.start();
        acquireMulticastLock();
        startDiscovery();
        scheduleWatchdog();
        setStatus("正在搜索电脑上的 MIDI 网络会话…", false);
    }

    /** 关闭 Wi-Fi MIDI（主线程调用） */
    public void stop() {
        if (!running) return;
        running = false;
        outQueue.clear();
        stopDiscovery();
        main.removeCallbacks(watchdog);
        watchdogPosted = false;
        Thread t = thread;
        thread = null;
        if (t != null) {
            try {
                t.join(1500);
            } catch (InterruptedException ignored) {
            }
        }
        releaseMulticastLock();
        setStatus("未开启", false);
    }

    /** 手动指定电脑 IP（长按按钮输入的兜底方式，主线程调用） */
    public void connectManual(String ip, int port) {
        manualIp = ip;
        manualPort = port;
        manualMode = true;
        pendingSwitch = true;   // 立刻断开当前会话，改连这个地址
    }

    // ======================= UDP 收发循环 =======================

    private void loop() {
        try {
            openSockets();
        } catch (IOException e) {
            Log.e(TAG, "rtp bind failed", e);
            setStatus("Wi-Fi MIDI 无法启动：" + e.getMessage(), false);
            running = false;
            return;
        }
        Log.i(TAG, "rtp sockets: ctrl=" + ctrlSock.getLocalPort() + " data=" + dataSock.getLocalPort());
        try {
            while (running) {
                if (manualIp != null) resolveManual();
                byte[] buf = new byte[2048];
                long deadline = SystemClock.elapsedRealtime() + 100;
                while (true) {
                    try {
                        DatagramPacket p = new DatagramPacket(buf, buf.length);
                        ctrlSock.receive(p);
                        handle(buf, p.getLength(), p.getAddress(), p.getPort(), true);
                    } catch (SocketTimeoutException e) {
                        break;
                    }
                    if (SystemClock.elapsedRealtime() >= deadline) break;
                }
                while (true) {
                    try {
                        DatagramPacket p = new DatagramPacket(buf, buf.length);
                        dataSock.receive(p);
                        handle(buf, p.getLength(), p.getAddress(), p.getPort(), false);
                    } catch (SocketTimeoutException e) {
                        break;
                    }
                    if (SystemClock.elapsedRealtime() >= deadline) break;
                }
                tick(SystemClock.elapsedRealtime());
            }
        } catch (Exception e) {
            Log.e(TAG, "rtp loop error", e);
        } finally {
            if (state == S_CONNECTED && peerAddr != null) sendBye();
            closeQuietly(ctrlSock);
            closeQuietly(dataSock);
            ctrlSock = null;
            dataSock = null;
            state = S_IDLE;
            stateSnapshot = S_IDLE;
            connected = false;
        }
    }

    /** 打开一对相邻的本地 UDP 端口（控制 n / 数据 n+1），默认 5004 / 5005 */
    private void openSockets() throws IOException {
        int[] bases = {5004, 5010, 5020, 5030, 5040};
        IOException last = null;
        for (int base : bases) {
            DatagramSocket c = null, d = null;
            try {
                c = new DatagramSocket(null);
                c.setReuseAddress(true);
                c.bind(new InetSocketAddress(base));
                d = new DatagramSocket(null);
                d.setReuseAddress(true);
                d.bind(new InetSocketAddress(base + 1));
                c.setSoTimeout(100);
                d.setSoTimeout(10);
                ctrlSock = c;
                dataSock = d;
                return;
            } catch (IOException e) {
                last = e;
                closeQuietly(c);
                closeQuietly(d);
            }
        }
        throw last != null ? last : new IOException("没有可用端口");
    }

    private void resolveManual() {
        String ip = manualIp;
        if (ip == null) return;
        int port = manualPort;
        manualIp = null;
        try {
            InetAddress a = InetAddress.getByName(ip.trim());
            targetAddr = a;
            targetPort = port;
            targetLabel = ip.trim();
            lastAttemptAt = 0;
        } catch (Exception e) {
            setStatus("IP 无法解析：" + ip, false);
        }
    }

    // ======================= 状态机 =======================

    private void tick(long now) {
        if (pendingSwitch) {
            pendingSwitch = false;
            if (state == S_CONNECTED && peerAddr != null) sendBye();
            resetSession();
            lastAttemptAt = 0;
        }
        switch (state) {
            case S_IDLE:
                if (!running || now - lastAttemptAt < 4000) return;
                InetAddress t = targetAddr;
                if (t != null) {
                    lastAttemptAt = now;
                    beginInvite(t, targetPort);
                }
                break;
            case S_INVITING_CTRL:
            case S_INVITING_DATA:
                if (now - attemptStartAt > 10000) {
                    resetSession();
                    lastAttemptAt = now;
                    setStatus("未连接：等待电脑开启 MIDI 网络会话", false);
                    main.post(this::onTargetFailed);
                } else if (now - lastInviteAt >= 500) {
                    lastInviteAt = now;
                    if (state == S_INVITING_CTRL) {
                        sendInvite(ctrlSock, peerAddr, peerCtrlPort, myToken, mySsrc);
                    } else {
                        sendInvite(dataSock, peerAddr, peerDataPort, myToken, mySsrc);
                    }
                }
                break;
            case S_WAIT_DATA_INV:
                if (now - attemptStartAt > 8000) {
                    resetSession();
                    lastAttemptAt = now;
                    setStatus("未连接：握手超时，等待重试", false);
                    main.post(this::onTargetFailed);
                }
                break;
            case S_CONNECTED:
                // 本端每秒发一次 sync，电脑活着就会回 CK；8 秒没收到任何包判定断线（电脑重启/睡眠/桥退出）
                if (now - lastRxAt > (initiator ? 8000 : 60000)) {
                    resetSession();
                    lastAttemptAt = now;
                    setStatus("连接超时，等待重新连接…", false);
                    main.post(this::onTargetFailed);
                } else if (initiator && now - lastSyncAt > 1000) {
                    lastSyncAt = now;
                    sendSync(0, clockNow(), 0, 0);
                }
                break;
            default:
                break;
        }
    }

    private void beginInvite(InetAddress addr, int port) {
        myToken = new Random().nextInt() | 1;
        initiator = true;
        peerAddr = addr;
        peerCtrlPort = port;
        peerDataPort = port + 1;
        peerSsrc = 0;
        peerName = "";
        state = S_INVITING_CTRL;
        stateSnapshot = state;
        attemptStartAt = SystemClock.elapsedRealtime();
        lastInviteAt = 0;
        setStatus("正在连接：" + targetLabel, false);
    }

    private void onConnected(long now) {
        state = S_CONNECTED;
        stateSnapshot = state;
        connected = true;
        lastRxAt = now;
        lastInviteAt = 0;
        lastAttemptAt = now;
        if (initiator) lastSyncAt = 0;
        if (autoTarget && !peerName.isEmpty()) targetScore = scoreName(peerName);
        setStatus("已连接：" + dispName(), true);
        main.post(this::onConnectedSelect);
    }

    private void resetSession() {
        state = S_IDLE;
        stateSnapshot = state;
        initiator = false;
        peerAddr = null;
        peerSsrc = 0;
        peerName = "";
        connected = false;
    }

    private String dispName() {
        if (!peerName.isEmpty()) return peerName;
        if (!targetLabel.isEmpty()) return targetLabel;
        return "电脑";
    }

    // ======================= 收包处理 =======================

    private void handle(byte[] b, int len, InetAddress src, int srcPort, boolean onControl) {
        if (len >= 4 && (b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xFF) {
            int c0 = b[2] & 0xFF;
            int c1 = b[3] & 0xFF;
            long now = SystemClock.elapsedRealtime();

            if (c0 == 'I' && c1 == 'N') {                       // 邀请
                if (len < 16) return;
                int token = readInt(b, 8);
                int ssrc = readInt(b, 12);
                String name = readName(b, 16, len);
                if (onControl) {
                    boolean samePeer = peerAddr != null && peerAddr.equals(src);
                    if (state == S_CONNECTED) {
                        if (samePeer && ssrc == peerSsrc) {
                            sendOk(ctrlSock, src, srcPort, token); // 对方重发邀请，再确认一次
                        }
                        return;
                    }
                    if ((state == S_INVITING_CTRL || state == S_INVITING_DATA) && !samePeer) return;
                    // 应答方路径（电脑主动邀请，或双方同时邀请）
                    initiator = false;
                    peerAddr = src;
                    peerCtrlPort = srcPort;
                    peerDataPort = srcPort + 1;
                    peerSsrc = ssrc;
                    peerName = name;
                    lastRxAt = now;
                    state = S_WAIT_DATA_INV;
                    stateSnapshot = state;
                    attemptStartAt = now;
                    sendOk(ctrlSock, src, srcPort, token);
                    setStatus("正在连接：" + dispName(), false);
                } else {                                        // 数据端口上的第二次邀请
                    if ((state == S_WAIT_DATA_INV || state == S_CONNECTED) && ssrc == peerSsrc) {
                        peerDataPort = srcPort;
                        peerCtrlPort = Math.max(1, srcPort - 1);
                        sendOk(dataSock, src, srcPort, token);
                        if (state == S_WAIT_DATA_INV) onConnected(now);
                    } else {
                        sendReject(dataSock, src, srcPort, token);
                    }
                }
            } else if (c0 == 'O' && c1 == 'K') {                // 接受
                if (len < 16) return;
                int token = readInt(b, 8);
                int ssrc = readInt(b, 12);
                String name = readName(b, 16, len);
                if (initiator && token == myToken) {
                    if (onControl && state == S_INVITING_CTRL) {
                        peerSsrc = ssrc;
                        peerName = name;
                        lastRxAt = now;
                        state = S_INVITING_DATA;
                        stateSnapshot = state;
                        lastInviteAt = 0;
                        setStatus("正在连接：" + dispName(), false);
                    } else if (!onControl && state == S_INVITING_DATA) {
                        peerSsrc = ssrc;
                        if (!name.isEmpty()) peerName = name;
                        peerDataPort = srcPort;
                        onConnected(now);
                    }
                }
            } else if (c0 == 'N' && c1 == 'O') {                // 拒绝
                if (len >= 16 && readInt(b, 8) == myToken && state != S_CONNECTED) {
                    resetSession();
                    lastAttemptAt = now;
                    setStatus("电脑拒绝了连接", false);
                    main.post(this::onTargetFailed);
                }
            } else if (c0 == 'B' && c1 == 'Y') {                // 结束会话
                if (state != S_IDLE && (peerAddr == null || src.equals(peerAddr))) {
                    resetSession();
                    lastAttemptAt = now;
                    setStatus("电脑已断开，等待重新连接…", false);
                }
            } else if (c0 == 'C' && c1 == 'K') {                // 时钟同步
                if (len >= 40 && state == S_CONNECTED && readInt(b, 8) == peerSsrc) {
                    lastRxAt = now;
                    int count = b[12] & 0xFF;
                    long t0 = readLong(b, 16);
                    long t1 = readLong(b, 24);
                    if (count == 0) {
                        sendSync(1, t0, clockNow(), 0);
                    } else if (count == 1 && initiator) {
                        sendSync(2, t0, t1, clockNow());
                    }
                }
            }
            // RS（接收反馈）/ RL（码率限制）忽略
        } else if (len >= 13 && (b[0] & 0xFF) == 0x80 && (b[1] & 0x7F) == 0x61) {
            // 电脑发来的 RTP-MIDI 数据包：只用来刷新活跃时间
            if (state == S_CONNECTED && peerAddr != null && peerAddr.equals(src)) {
                lastRxAt = SystemClock.elapsedRealtime();
            }
        }
    }

    // ======================= 发包 =======================

    private static long clockNow() {
        // AppleMIDI 时钟：10 kHz，即 100 微秒一格
        return SystemClock.elapsedRealtime() * 10L;
    }

    private void send(DatagramSocket s, byte[] data, InetAddress addr, int port) {
        if (s == null || addr == null || port <= 0 || port > 65535) return;
        try {
            s.send(new DatagramPacket(data, data.length, addr, port));
        } catch (IOException e) {
            Log.w(TAG, "rtp send failed: " + e.getMessage());
        }
    }

    private void sendInvite(DatagramSocket s, InetAddress addr, int port, int token, int ssrc) {
        byte[] p = new byte[16 + SESSION_NAME.length + 1];
        p[0] = (byte) 0xFF;
        p[1] = (byte) 0xFF;
        p[2] = 'I';
        p[3] = 'N';
        putInt(p, 4, 2);
        putInt(p, 8, token);
        putInt(p, 12, ssrc);
        System.arraycopy(SESSION_NAME, 0, p, 16, SESSION_NAME.length);
        send(s, p, addr, port);
    }

    private void sendOk(DatagramSocket s, InetAddress addr, int port, int token) {
        byte[] p = new byte[16 + SESSION_NAME.length + 1];
        p[0] = (byte) 0xFF;
        p[1] = (byte) 0xFF;
        p[2] = 'O';
        p[3] = 'K';
        putInt(p, 4, 2);
        putInt(p, 8, token);
        putInt(p, 12, mySsrc);
        System.arraycopy(SESSION_NAME, 0, p, 16, SESSION_NAME.length);
        send(s, p, addr, port);
    }

    private void sendReject(DatagramSocket s, InetAddress addr, int port, int token) {
        byte[] p = new byte[16];
        p[0] = (byte) 0xFF;
        p[1] = (byte) 0xFF;
        p[2] = 'N';
        p[3] = 'O';
        putInt(p, 4, 2);
        putInt(p, 8, token);
        putInt(p, 12, mySsrc);
        send(s, p, addr, port);
    }

    private void sendBye() {
        byte[] p = new byte[16];
        p[0] = (byte) 0xFF;
        p[1] = (byte) 0xFF;
        p[2] = 'B';
        p[3] = 'Y';
        putInt(p, 4, 2);
        putInt(p, 8, 0);
        putInt(p, 12, mySsrc);
        send(ctrlSock, p, peerAddr, peerCtrlPort);
    }

    /** CK 时钟同步包：FF FF 'CK' 版本 ssrc count(1)+pad(3) + 3 个 64 位时间戳 */
    private void sendSync(int count, long t0, long t1, long t2) {
        byte[] p = new byte[40];
        p[0] = (byte) 0xFF;
        p[1] = (byte) 0xFF;
        p[2] = 'C';
        p[3] = 'K';
        putInt(p, 4, 2);
        putInt(p, 8, mySsrc);
        p[12] = (byte) count;
        putLong(p, 16, t0);
        putLong(p, 24, t1);
        putLong(p, 32, t2);
        send(dataSock, p, peerAddr, peerDataPort);
    }

    /**
     * 发一条 MIDI 消息（主线程调用）。
     * 包结构：12 字节 RTP 头（PT=97）+ 命令段（长度字节 + MIDI 字节，Z=0 无增量时间）。
     */
    public boolean sendMidi(byte[] midi) {
        if (!running || stateSnapshot != S_CONNECTED || dataSock == null || midi == null || midi.length == 0) {
            return false;
        }
        int len = midi.length;
        boolean shortHeader = len <= 15;
        byte[] pkt = new byte[12 + (shortHeader ? 1 : 2) + len];
        pkt[0] = (byte) 0x80;      // RTP v2
        pkt[1] = (byte) 0x61;      // M=0，载荷类型 97（RTP-MIDI）
        seq = (seq + 1) & 0xFFFF;
        putShort(pkt, 2, seq);
        putInt(pkt, 4, (int) clockNow());
        putInt(pkt, 8, mySsrc);
        int off;
        if (shortHeader) {
            pkt[12] = (byte) (len & 0x0F);   // B=0 J=0 Z=0 P=0，低 4 位为长度
            off = 13;
        } else {
            pkt[12] = (byte) (0x80 | ((len >> 8) & 0x0F));
            pkt[13] = (byte) (len & 0xFF);
            off = 14;
        }
        System.arraycopy(midi, 0, pkt, off, len);
        outQueue.offer(new Out(pkt, peerAddr, peerDataPort));
        return true;
    }

    /** 发送线程：把主线程塞进来的鼓垫消息立即用数据端口发出 */
    private void senderLoop() {
        while (running) {
            Out o;
            try {
                o = outQueue.poll(100, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                break;
            }
            if (o != null) send(dataSock, o.data, o.addr, o.port);
        }
    }

    private void setStatus(String text, boolean isConnected) {
        status = text;
        connected = isConnected;
        Log.i(TAG, "rtp: " + text);
        Listener l = listener;
        if (l != null) main.post(() -> l.onState(text, isConnected));
    }

    // ======================= 局域网发现（NSD / Bonjour） =======================

    /** 给会话名打分：命中电脑桥关键词 +10，名字像手机/平板僵尸会话 -5，其余 1 */
    private static int scoreName(String name) {
        if (name == null) return 1;
        String n = name.toLowerCase(Locale.ROOT);
        int score = 1;
        for (String k : IGNORE_KEYWORDS) {
            if (n.contains(k)) { score -= 5; break; }
        }
        for (String k : PREFERRED_KEYWORDS) {
            if (n.contains(k)) { score += 10; break; }
        }
        return score;
    }

    private void startDiscovery() {
        if (nsdManager == null || discovering) return;
        lastDiscoveryAt = SystemClock.elapsedRealtime();
        discoveryListener = new NsdManager.DiscoveryListener() {
            @Override
            public void onDiscoveryStarted(String serviceType) {
                Log.i(TAG, "nsd discovery started");
            }

            @Override
            public void onServiceFound(NsdServiceInfo info) {
                // 可在任意线程回调，交给主线程串行解析
                main.post(() -> resolveIfNeeded(info));
            }

            @Override
            public void onServiceLost(NsdServiceInfo info) {
                main.post(() -> onCandidateLost(info));
            }

            @Override
            public void onDiscoveryStopped(String serviceType) {
                discovering = false;
            }

            @Override
            public void onStartDiscoveryFailed(String serviceType, int errorCode) {
                discovering = false;
                Log.w(TAG, "nsd discovery failed: " + errorCode);
                setStatus("搜索失败（" + errorCode + "），稍后自动重试…", false);
            }

            @Override
            public void onStopDiscoveryFailed(String serviceType, int errorCode) {
                discovering = false;
            }
        };
        try {
            nsdManager.discoverServices("_apple-midi._udp", NsdManager.PROTOCOL_DNS_SD, discoveryListener);
            discovering = true;
        } catch (Exception e) {
            discovering = false;
            Log.w(TAG, "nsd start failed", e);
        }
    }

    private void stopDiscovery() {
        discovering = false;
        NsdManager.DiscoveryListener l = discoveryListener;
        discoveryListener = null;
        if (l != null && nsdManager != null) {
            try {
                nsdManager.stopServiceDiscovery(l);
            } catch (Exception ignored) {
            }
        }
        candidates.clear();
        resolveQueue.clear();
        resolvedNames.clear();
        resolving = false;
    }

    /** 主线程：把服务放进解析队列（同名去重），串行解析 */
    private void resolveIfNeeded(NsdServiceInfo si) {
        if (!running || nsdManager == null || si == null) return;
        String name = si.getServiceName() == null ? "" : si.getServiceName();
        if (resolvedNames.contains(name)) return;     // 这个会话已经解析过
        for (NsdServiceInfo q : resolveQueue) {
            if (name.equals(q.getServiceName())) return;
        }
        resolveQueue.add(si);
        nextResolve();
    }

    private void nextResolve() {
        if (resolving || resolveQueue.isEmpty() || !running || nsdManager == null) return;
        NsdServiceInfo si = resolveQueue.poll();
        resolving = true;
        try {
            nsdManager.resolveService(si, new NsdManager.ResolveListener() {
                @Override
                public void onResolveFailed(NsdServiceInfo serviceInfo, int errorCode) {
                    Log.w(TAG, "nsd resolve failed: " + errorCode + " " + serviceInfo.getServiceName());
                    resolving = false;
                    nextResolve();
                }

                @Override
                public void onServiceResolved(NsdServiceInfo serviceInfo) {
                    resolving = false;
                    InetAddress host = serviceInfo.getHost();
                    int port = serviceInfo.getPort();
                    String name = serviceInfo.getServiceName();
                    if (host != null && port > 0 && name != null) {
                        Log.i(TAG, "nsd resolved: " + name + " -> " + host + ":" + port);
                        resolvedNames.add(name);
                        upsertCandidate(name, host, port);
                        selectAutoTarget();
                    }
                    nextResolve();
                }
            });
        } catch (Exception e) {
            resolving = false;
            Log.w(TAG, "nsd resolve error", e);
        }
    }

    private void upsertCandidate(String name, InetAddress host, int port) {
        for (Candidate c : candidates) {
            if (c.host.equals(host) && c.port == port) {
                if (name != null && !name.isEmpty() && !name.equals(c.name)) {
                    c.name = name;
                    c.failures = 0;    // 会话名变了（比如从 iPhone 变成 Mac 桥），重新给机会
                }
                return;
            }
        }
        Candidate c = new Candidate();
        c.name = name == null ? "" : name;
        c.host = host;
        c.port = port;
        candidates.add(c);
    }

    private void onCandidateLost(NsdServiceInfo info) {
        if (!running) return;
        String name = info.getServiceName();
        resolvedNames.remove(name == null ? "" : name);
        // ServiceLost 里通常拿不到地址，按名字移除同名候选
        for (int i = candidates.size() - 1; i >= 0; i--) {
            Candidate c = candidates.get(i);
            if (c.name.equals(name)) {
                if (targetAddr != null && targetAddr.equals(c.host) && targetPort == c.port
                        && stateSnapshot != S_CONNECTED) {
                    targetAddr = null;
                }
                candidates.remove(i);
            }
        }
        selectAutoTarget();
    }

    private boolean sameTarget(Candidate c) {
        return targetAddr != null && targetAddr.equals(c.host) && targetPort == c.port;
    }

    private long cooldownFor(Candidate c, long now) {
        if (c.failures <= 0) return 0;
        return Math.min(30000L, 6000L * c.failures);
    }

    /** 主线程：在候选里挑分数最高的（跳过手机僵尸会话和冷却中的失败候选），必要时切目标 */
    private void selectAutoTarget() {
        if (!running || manualMode) return;
        long now = SystemClock.elapsedRealtime();
        Candidate best = null;
        int bestScore = -99;
        for (Candidate c : candidates) {
            if (c.host == null || c.port <= 0) continue;
            int sc = scoreName(c.name);
            if (sc <= 0) continue;                       // 手机/平板自己的僵尸会话，不连
            if (c.failures > 0 && now - c.lastFailAt < cooldownFor(c, now)) continue;
            if (sc > bestScore) {
                bestScore = sc;
                best = c;
            }
        }
        if (best == null) return;

        if (stateSnapshot == S_CONNECTED) {
            // 已经连着：只有发现更优的会话（比如连着普通会话时 Mac 桥出现了）才切过去
            if (bestScore > targetScore && !sameTarget(best)) switchTarget(best, bestScore);
            return;
        }
        if (sameTarget(best)) {
            // 正在连这个目标（或等待重试），不重复重置
            if (autoTarget && bestScore > targetScore) targetScore = bestScore;
            return;
        }
        // 正在连别的候选且对方分数更高才换：优先抢占更高分（自家桥优先）
        if (targetAddr != null && autoTarget && stateSnapshot != S_IDLE && bestScore <= targetScore) return;
        switchTarget(best, bestScore);
    }

    private void switchTarget(Candidate c, int sc) {
        targetAddr = c.host;
        targetPort = c.port;
        targetLabel = c.name;
        targetScore = sc;
        autoTarget = true;
        lastAttemptAt = 0;
        pendingSwitch = true;
        Log.i(TAG, "rtp auto target -> " + c.name + " " + c.host + ":" + c.port + " score=" + sc);
    }

    /** 主线程：自动选中的目标握手失败，记一次失败并尝试下一个候选 */
    private void onTargetFailed() {
        if (!autoTarget || targetAddr == null) return;
        long now = SystemClock.elapsedRealtime();
        for (Candidate c : candidates) {
            if (c.host.equals(targetAddr) && c.port == targetPort) {
                c.failures++;
                c.lastFailAt = now;
                break;
            }
        }
        selectAutoTarget();
    }

    /** 主线程：刚连上，记一下对方的分数（如果是自动选的） */
    private void onConnectedSelect() {
        if (!autoTarget || peerAddr == null) return;
        for (Candidate c : candidates) {
            if (c.host.equals(peerAddr)) {
                c.failures = 0;
                targetScore = scoreName(c.name);
                return;
            }
        }
    }

    private void scheduleWatchdog() {
        if (watchdogPosted) return;
        watchdogPosted = true;
        main.postDelayed(watchdog, 15000);
    }

    private final Runnable watchdog = new Runnable() {
        @Override
        public void run() {
            watchdogPosted = false;
            if (!running) return;
            long now = SystemClock.elapsedRealtime();
            if (!discovering && now - lastDiscoveryAt > 10000) {
                // 系统把发现停了或失败了，重新发起
                stopOnlyNsd();
                startDiscovery();
            } else if (candidates.isEmpty() && now - lastDiscoveryAt > 30000) {
                resolvedNames.clear();
                resolveQueue.clear();
                stopOnlyNsd();
                startDiscovery();
            } else if (targetAddr == null && !manualMode) {
                selectAutoTarget();
            }
            if (stateSnapshot == S_IDLE && targetAddr == null && !manualMode) {
                setStatus("正在搜索电脑上的 MIDI 网络会话…", false);
            }
            scheduleWatchdog();
        }
    };

    private void stopOnlyNsd() {
        NsdManager.DiscoveryListener l = discoveryListener;
        discoveryListener = null;
        discovering = false;
        if (l != null && nsdManager != null) {
            try {
                nsdManager.stopServiceDiscovery(l);
            } catch (Exception ignored) {
            }
        }
    }

    // ======================= 杂项 =======================

    private void acquireMulticastLock() {
        try {
            WifiManager wm = (WifiManager) ctx.getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                multicastLock = wm.createMulticastLock("padmidi-rtp");
                multicastLock.setReferenceCounted(false);
                multicastLock.acquire();
            }
        } catch (Exception ignored) {
        }
    }

    private void releaseMulticastLock() {
        try {
            if (multicastLock != null) {
                multicastLock.release();
                multicastLock = null;
            }
        } catch (Exception ignored) {
        }
    }

    private static void closeQuietly(DatagramSocket s) {
        if (s != null) {
            try {
                s.close();
            } catch (Exception ignored) {
            }
        }
    }

    private static String readName(byte[] b, int off, int len) {
        int end = len;
        while (end > off && b[end - 1] == 0) end--;
        if (end <= off) return "";
        return new String(b, off, end - off, StandardCharsets.UTF_8);
    }

    private static void putShort(byte[] b, int off, int v) {
        b[off] = (byte) ((v >> 8) & 0xFF);
        b[off + 1] = (byte) (v & 0xFF);
    }

    private static void putInt(byte[] b, int off, int v) {
        b[off] = (byte) ((v >> 24) & 0xFF);
        b[off + 1] = (byte) ((v >> 16) & 0xFF);
        b[off + 2] = (byte) ((v >> 8) & 0xFF);
        b[off + 3] = (byte) (v & 0xFF);
    }

    private static void putLong(byte[] b, int off, long v) {
        for (int i = 0; i < 8; i++) {
            b[off + i] = (byte) ((v >> (56 - 8 * i)) & 0xFF);
        }
    }

    private static int readInt(byte[] b, int off) {
        return ((b[off] & 0xFF) << 24) | ((b[off + 1] & 0xFF) << 16)
                | ((b[off + 2] & 0xFF) << 8) | (b[off + 3] & 0xFF);
    }

    private static long readLong(byte[] b, int off) {
        long v = 0;
        for (int i = 0; i < 8; i++) {
            v = (v << 8) | (b[off + i] & 0xFFL);
        }
        return v;
    }
}