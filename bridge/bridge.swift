import AppKit
import CoreMIDI

// 平板 MIDI 桥（菜单栏版）
// Mac 端 AppleMIDI（RTP-MIDI）应答方 + CoreMIDI 虚拟输入源。
// 平板「鼓垫 MIDI」App 通过 Wi-Fi MIDI 连到本机 5004/5005 端口，
// 桥把收到的 MIDI 转发进一个名为「平板鼓垫」的 CoreMIDI 虚拟源，宿主软件就能把它当成一个 MIDI 输入端口。

// MARK: - 配置

struct BridgeConfig {
    var sessionName: String   // Bonjour 广播的 AppleMIDI 会话名
    var sourceName: String    // CoreMIDI 里显示的虚拟输入源名
    var ctrlPort: UInt16      // 控制端口，数据端口 = 控制端口 + 1
    var dataPort: UInt16 { ctrlPort &+ 1 }
}

enum Defaults {
    static let sessionName = "罗乐松萌-Mac"
    static let sourceName = "平板鼓垫"
    static let ctrlPort: UInt16 = 5004
    static let launchAgentLabel = "com.youwei.padbridge"
}

func loadConfig() -> BridgeConfig {
    let d = UserDefaults.standard
    let session = d.string(forKey: "sessionName").flatMap { $0.isEmpty ? nil : $0 } ?? Defaults.sessionName
    let source = d.string(forKey: "sourceName").flatMap { $0.isEmpty ? nil : $0 } ?? Defaults.sourceName
    let port = d.object(forKey: "ctrlPort") as? Int ?? Int(Defaults.ctrlPort)
    let safePort = UInt16(min(max(port, 1024), 65534))
    return BridgeConfig(sessionName: session, sourceName: source, ctrlPort: safePort)
}

func saveConfig(_ c: BridgeConfig) {
    let d = UserDefaults.standard
    d.set(c.sessionName, forKey: "sessionName")
    d.set(c.sourceName, forKey: "sourceName")
    d.set(Int(c.ctrlPort), forKey: "ctrlPort")
}

// MARK: - 日志（轮转：padbridge.log + padbridge-1.log + padbridge-2.log，单文件 5MB，最多保留 3 个）

let dateFmt: DateFormatter = {
    let f = DateFormatter()
    f.dateFormat = "HH:mm:ss.SSS"
    return f
}()

let logMaxBytes: Int64 = 5 * 1024 * 1024
let logMaxFiles = 3

let logDirURL: URL = {
    let dir = FileManager.default.urls(for: .libraryDirectory, in: .userDomainMask).first!
        .appendingPathComponent("Logs")
    try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
    return dir
}()

let logFileURL: URL = logDirURL.appendingPathComponent("padbridge.log")
let logQueue = DispatchQueue(label: "com.youwei.padbridge.log")

func logFilePath(_ index: Int) -> URL {
    logDirURL.appendingPathComponent(index == 0 ? "padbridge.log" : "padbridge-\(index).log")
}

/// 当前日志达到 5MB 时轮转：padbridge.log → padbridge-1.log → padbridge-2.log，超出 3 个删最老
func rotateLogsIfNeeded() {
    let fm = FileManager.default
    let attrs = try? fm.attributesOfItem(atPath: logFileURL.path)
    guard let size = (attrs?[.size] as? NSNumber)?.int64Value else { return }
    if size < logMaxBytes { return }
    for i in stride(from: logMaxFiles - 1, through: 1, by: -1) {
        let dst = logFilePath(i)
        try? fm.removeItem(at: dst)
        let src = logFilePath(i - 1)
        if fm.fileExists(atPath: src.path) {
            try? fm.moveItem(at: src, to: dst)
        }
    }
}

func logLine(_ s: String) {
    let line = "[\(dateFmt.string(from: Date()))] \(s)\n"
    guard let data = line.data(using: .utf8) else { return }
    logQueue.async {
        rotateLogsIfNeeded()
        if let h = try? FileHandle(forWritingTo: logFileURL) {
            h.seekToEndOfFile()
            h.write(data)
            try? h.close()
        } else {
            try? data.write(to: logFileURL)
        }
    }
}

/// 所有 padbridge 相关日志文件（含旧命名的残留）
func allLogFiles() -> [URL] {
    let fm = FileManager.default
    var result: [URL] = []
    for i in 0..<logMaxFiles {
        let u = logFilePath(i)
        if fm.fileExists(atPath: u.path) { result.append(u) }
    }
    if let items = try? fm.contentsOfDirectory(at: logDirURL, includingPropertiesForKeys: nil) {
        for u in items where u.lastPathComponent.hasPrefix("padbridge") && u.pathExtension == "log" && !result.contains(u) {
            result.append(u)
        }
    }
    return result
}

func formatBytes(_ bytes: Int64) -> String {
    if bytes < 1024 { return "\(bytes) B" }
    if bytes < 1024 * 1024 { return String(format: "%.1f KB", Double(bytes) / 1024) }
    return String(format: "%.2f MB", Double(bytes) / 1024 / 1024)
}

func clearAllLogs() {
    logQueue.sync {
        for u in allLogFiles() { try? FileManager.default.removeItem(at: u) }
    }
}

/// 调试开关：默认关，只在排查问题时记录每条 MIDI 数据包
var debugMidiLogging: Bool {
    get { UserDefaults.standard.bool(forKey: "debugMidiLog") }
    set { UserDefaults.standard.set(newValue, forKey: "debugMidiLog") }
}

// MARK: - 字节序工具

func be32(_ b: UnsafePointer<UInt8>, _ off: Int) -> UInt32 {
    (UInt32(b[off]) << 24) | (UInt32(b[off + 1]) << 16) | (UInt32(b[off + 2]) << 8) | UInt32(b[off + 3])
}

func putBE32(_ p: UnsafeMutablePointer<UInt8>, _ off: Int, _ v: UInt32) {
    p[off] = UInt8((v >> 24) & 0xFF)
    p[off + 1] = UInt8((v >> 16) & 0xFF)
    p[off + 2] = UInt8((v >> 8) & 0xFF)
    p[off + 3] = UInt8(v & 0xFF)
}

func putBE64(_ p: UnsafeMutablePointer<UInt8>, _ off: Int, _ v: UInt64) {
    for i in 0..<8 { p[off + i] = UInt8((v >> UInt64(56 - 8 * i)) & 0xFF) }
}

func readBE64(_ b: UnsafePointer<UInt8>, _ off: Int) -> UInt64 {
    var v: UInt64 = 0
    for i in 0..<8 { v = (v << 8) | UInt64(b[off + i]) }
    return v
}

// MARK: - 桥本体

final class Bridge: NSObject, NetServiceDelegate {
    private let lock = NSLock()
    private var config: BridgeConfig

    // UDP 套接字
    private var ctrlFd: Int32 = -1
    private var dataFd: Int32 = -1
    private var running = false
    private var generation = 0

    // 会话状态
    private let mySsrc: UInt32 = UInt32.random(in: 1...UInt32.max)
    private var peerSsrc: UInt32 = 0
    private var peerAddr = sockaddr_in()
    private var peerDataPort: UInt16 = 0
    private var _connected = false
    private var _peerName = ""
    private var waitingDataInvite = false
    private var lastRecv = Date.distantPast
    private var _midiCount = 0
    private var _lastMidi = ""
    private var _lastError: String?

    // CoreMIDI
    private var client = MIDIClientRef()
    private var source = MIDIEndpointRef()

    // Bonjour
    private var service: NetService?

    /// 状态变化回调（主线程）
    var onUpdate: (() -> Void)?

    init(config: BridgeConfig) {
        self.config = config
        super.init()
    }

    // MARK: 状态读取

    var isRunning: Bool { lock.lock(); defer { lock.unlock() }; return running }
    var isConnected: Bool { lock.lock(); defer { lock.unlock() }; return running && _connected }
    var peerName: String { lock.lock(); defer { lock.unlock() }; return _peerName }
    var midiCount: Int { lock.lock(); defer { lock.unlock() }; return _midiCount }
    var lastMidi: String { lock.lock(); defer { lock.unlock() }; return _lastMidi }
    var lastError: String? { lock.lock(); defer { lock.unlock() }; return _lastError }
    var currentConfig: BridgeConfig { lock.lock(); defer { lock.unlock() }; return config }

    private func notify() {
        DispatchQueue.main.async { [weak self] in self?.onUpdate?() }
    }

    private func isAlive(_ gen: Int) -> Bool {
        lock.lock(); defer { lock.unlock() }
        return running && generation == gen
    }

    // MARK: 启停

    @discardableResult
    func start() -> Bool {
        lock.lock()
        if running { lock.unlock(); return true }
        let cfg = config
        lock.unlock()

        // 先试着开端口
        var c: Int32 = -1
        var d: Int32 = -1
        do {
            c = try makeSocket(cfg.ctrlPort)
            d = try makeSocket(cfg.dataPort)
        } catch {
            if c >= 0 { close(c) }
            let msg = "端口 \(cfg.ctrlPort)/\(cfg.dataPort) 被占用"
            logLine("绑定端口失败：\(msg)（可能已有另一个「平板MIDI桥」在运行）")
            lock.lock(); _lastError = msg; _connected = false; lock.unlock()
            notify()
            return false
        }

        lock.lock()
        generation += 1
        let gen = generation
        ctrlFd = c
        dataFd = d
        running = true
        _connected = false
        _lastError = nil
        _midiCount = 0
        _lastMidi = ""
        _peerName = ""
        peerSsrc = 0
        waitingDataInvite = false
        lock.unlock()

        setupMIDI(name: cfg.sourceName)
        publishBonjour(name: cfg.sessionName, port: cfg.ctrlPort)
        startRecvThread(fd: c, onControl: true, gen: gen)
        startRecvThread(fd: d, onControl: false, gen: gen)
        logLine("桥已启动：会话「\(cfg.sessionName)」 端口 \(cfg.ctrlPort)/\(cfg.dataPort) 虚拟端口「\(cfg.sourceName)」")
        notify()
        return true
    }

    func stop() {
        lock.lock()
        guard running else { lock.unlock(); return }
        running = false
        generation += 1
        _connected = false
        let c = ctrlFd, d = dataFd
        ctrlFd = -1; dataFd = -1
        let svc = service; service = nil
        let cl = client; let src = source
        client = 0; source = 0
        lock.unlock()

        if c >= 0 { shutdown(c, SHUT_RDWR); close(c) }
        if d >= 0 { shutdown(d, SHUT_RDWR); close(d) }
        svc?.stop()
        if src != 0 { MIDIEndpointDispose(src) }
        if cl != 0 { MIDIClientDispose(cl) }
        logLine("桥已停止")
        notify()
    }

    func restart(config newConfig: BridgeConfig) {
        stop()
        lock.lock(); config = newConfig; lock.unlock()
        _ = start()
    }

    // MARK: CoreMIDI

    private func setupMIDI(name: String) {
        let st0 = MIDIClientCreateWithBlock("padbridge" as CFString, &client) { _ in }
        let st1 = MIDISourceCreate(client, name as CFString, &source)
        logLine("CoreMIDI 虚拟源「\(name)」创建状态 client=\(st0) source=\(st1) 当前可见源数=\(MIDIGetNumberOfSources())")
    }

    private func sendToCoreMIDI(_ bytes: [UInt8]) {
        let size = 1024
        let raw = UnsafeMutableRawPointer.allocate(byteCount: size, alignment: 8)
        defer { raw.deallocate() }
        let listPtr = raw.bindMemory(to: MIDIPacketList.self, capacity: 1)
        var pkt = MIDIPacketListInit(listPtr)
        bytes.withUnsafeBufferPointer { bp in
            guard let base = bp.baseAddress else { return }
            pkt = MIDIPacketListAdd(listPtr, size, pkt, 0, bp.count, base)
        }
        MIDIReceived(source, listPtr)
    }

    // MARK: UDP

    private func makeSocket(_ port: UInt16) throws -> Int32 {
        let fd = socket(AF_INET, SOCK_DGRAM, 0)
        if fd < 0 { throw NSError(domain: "socket", code: Int(errno)) }
        var yes: Int32 = 1
        setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &yes, socklen_t(MemoryLayout<Int32>.size))
        var addr = sockaddr_in()
        addr.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
        addr.sin_family = sa_family_t(AF_INET)
        addr.sin_port = port.bigEndian
        addr.sin_addr = in_addr(s_addr: INADDR_ANY)
        let r = withUnsafePointer(to: &addr) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { Darwin.bind(fd, $0, socklen_t(MemoryLayout<sockaddr_in>.size)) }
        }
        if r != 0 {
            close(fd)
            throw NSError(domain: "bind", code: Int(errno))
        }
        return fd
    }

    private func sendPacket(fd: Int32, bytes: [UInt8], to: sockaddr_in, port: UInt16) {
        var dst = to
        dst.sin_port = port.bigEndian
        bytes.withUnsafeBufferPointer { bp in
            guard let base = bp.baseAddress else { return }
            withUnsafePointer(to: &dst) {
                $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                    _ = sendto(fd, base, bp.count, 0, $0, socklen_t(MemoryLayout<sockaddr_in>.size))
                }
            }
        }
    }

    private func startRecvThread(fd: Int32, onControl: Bool, gen: Int) {
        let t = Thread { [weak self] in
            var buf = [UInt8](repeating: 0, count: 2048)
            while let s = self, s.isAlive(gen) {
                var src = sockaddr_in()
                var srcLen = socklen_t(MemoryLayout<sockaddr_in>.size)
                let n = withUnsafeMutablePointer(to: &src) {
                    $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                        recvfrom(fd, &buf, buf.count, 0, $0, &srcLen)
                    }
                }
                if n <= 0 {
                    if !s.isAlive(gen) { break }
                    usleep(10_000)
                    continue
                }
                s.handle(buf, n, src, onControl, gen)
            }
        }
        t.name = onControl ? "ctrl" : "data"
        t.start()
    }

    // MARK: AppleMIDI 协议

    private func sendOk(fd: Int32, token: UInt32, sessionName: String, to: sockaddr_in, port: UInt16) {
        var p = [UInt8](repeating: 0, count: 16 + sessionName.utf8.count)
        p[0] = 0xFF; p[1] = 0xFF; p[2] = 0x4F; p[3] = 0x4B  // 'O' 'K'
        putBE32(&p, 4, 2)
        putBE32(&p, 8, token)
        putBE32(&p, 12, mySsrc)
        let nm = Array(sessionName.utf8)
        for i in 0..<nm.count { p[16 + i] = nm[i] }
        sendPacket(fd: fd, bytes: p, to: to, port: port)
    }

    private func sendCK(fd: Int32, count: UInt8, t0: UInt64, t1: UInt64, t2: UInt64, to: sockaddr_in, port: UInt16) {
        var p = [UInt8](repeating: 0, count: 40)
        p[0] = 0xFF; p[1] = 0xFF; p[2] = 0x43; p[3] = 0x4B  // 'C' 'K'
        putBE32(&p, 4, 2)
        putBE32(&p, 8, mySsrc)
        p[12] = count
        putBE64(&p, 16, t0)
        putBE64(&p, 24, t1)
        putBE64(&p, 32, t2)
        sendPacket(fd: fd, bytes: p, to: to, port: port)
    }

    private func handle(_ buf: [UInt8], _ len: Int, _ src: sockaddr_in, _ onControl: Bool, _ gen: Int) {
        buf.withUnsafeBufferPointer { raw in
            guard let b = raw.baseAddress else { return }
            if len >= 4 && b[0] == 0xFF && b[1] == 0xFF {
                let c0 = b[2], c1 = b[3]
                lock.lock()
                guard running && generation == gen else { lock.unlock(); return }
                let cfg = config
                let cf = ctrlFd, df = dataFd
                var changed = false
                if c0 == 0x49 && c1 == 0x4E { // 'IN'
                    guard len >= 16 else { lock.unlock(); return }
                    let token = be32(b, 8)
                    let ssrc = be32(b, 12)
                    let name = String(bytes: buf[16..<len].filter { $0 != 0 }, encoding: .utf8) ?? ""
                    if onControl {
                        peerAddr = src
                        peerDataPort = UInt16(bigEndian: src.sin_port) &+ 1
                        peerSsrc = ssrc
                        waitingDataInvite = true
                        _connected = false
                        lastRecv = Date()
                        sendOk(fd: cf, token: token, sessionName: cfg.sessionName, to: src, port: UInt16(bigEndian: src.sin_port))
                        logLine("收到平板邀请(控制) \(name) ssrc=\(ssrc)，已回复 OK，等待数据端口邀请")
                    } else {
                        if ssrc == peerSsrc {
                            peerDataPort = UInt16(bigEndian: src.sin_port)
                            sendOk(fd: df, token: token, sessionName: cfg.sessionName, to: src, port: UInt16(bigEndian: src.sin_port))
                            _connected = true
                            _peerName = name
                            _lastError = nil
                            waitingDataInvite = false
                            lastRecv = Date()
                            changed = true
                            logLine("数据端口握手完成，已连接平板 \(name)")
                        } else {
                            logLine("数据端口邀请 ssrc 不匹配(\(ssrc) != \(peerSsrc))，忽略")
                        }
                    }
                } else if c0 == 0x43 && c1 == 0x4B { // 'CK'
                    guard len >= 40 else { lock.unlock(); return }
                    lastRecv = Date()
                    let count = b[12]
                    let t0 = readBE64(b, 16)
                    let t1 = readBE64(b, 24)
                    if _connected && count == 0 {
                        let now10k = UInt64(DispatchTime.now().uptimeNanoseconds / 100)
                        sendCK(fd: df, count: 1, t0: t0, t1: now10k, t2: 0, to: peerAddr, port: peerDataPort)
                    } else if count == 1 {
                        _ = t1
                    }
                } else if c0 == 0x42 && c1 == 0x59 { // 'BY'
                    if _connected {
                        logLine("平板结束了会话")
                        changed = true
                    }
                    _connected = false
                    waitingDataInvite = false
                }
                lock.unlock()
                if changed { notify() }
                return
            }
            // RTP-MIDI 数据包
            if len >= 13 && (b[0] & 0xF0) == 0x80 && (b[1] & 0x7F) == 0x61 {
                lock.lock()
                guard running && generation == gen else { lock.unlock(); return }
                lastRecv = Date()
                let wasConnected = _connected
                lock.unlock()
                if !wasConnected { return }
                parseRTP(buf, len)
            }
        }
    }

    private func parseRTP(_ buf: [UInt8], _ len: Int) {
        var off = 12
        var msgs: [[UInt8]] = []
        while off < len {
            let c = buf[off]
            let shortHeader = (c & 0x80) == 0
            var n: Int
            if shortHeader {
                n = Int(c & 0x0F)
                off += 1
            } else {
                guard off + 1 < len else { break }
                n = (Int(c & 0x0F) << 8) | Int(buf[off + 1])
                off += 2
            }
            guard n > 0, off + n <= len else { break }
            msgs.append(Array(buf[off..<(off + n)]))
            off += n
        }
        var didReceive = false
        for m in msgs {
            guard m.count >= 1 else { continue }
            let st = m[0] & 0xF0
            var summary = m.map { String(format: "%02X", $0) }.joined(separator: " ")
            if st == 0x90 || st == 0x80 {
                let note = m.count > 1 ? Int(m[1]) : 0
                let vel = m.count > 2 ? Int(m[2]) : 0
                let on = st == 0x90 && vel > 0
                if debugMidiLogging {
                    logLine("收到 MIDI \(summary)  (Note \(on ? "On" : "Off") ch\(Int(m[0] & 0x0F) + 1) note=\(note) vel=\(vel))")
                }
                if on { summary = "音符 \(note)" }
            } else if debugMidiLogging {
                logLine("收到 MIDI \(summary)")
            }
            sendToCoreMIDI(m)
            lock.lock()
            _midiCount += 1
            if st == 0x90 || st == 0x80 { _lastMidi = summary }
            lock.unlock()
            didReceive = true
        }
        if didReceive { notify() }
    }

    // MARK: Bonjour

    private func publishBonjour(name: String, port: UInt16) {
        let svc = NetService(domain: "local.", type: "_apple-midi._udp.", name: name, port: Int32(port))
        let txt = NetService.data(fromTXTRecord: [
            "txtvers": "1".data(using: .utf8)!,
            "version": "2".data(using: .utf8)!,
            "name": name.data(using: .utf8)!,
        ])
        svc.setTXTRecord(txt)
        svc.delegate = self
        svc.publish()
        service = svc
    }

    func netServiceDidPublish(_ sender: NetService) {
        logLine("Bonjour 已发布会话「\(sender.name)」 _apple-midi._udp 端口 \(sender.port)")
    }

    func netService(_ sender: NetService, didNotPublish errorDict: [String: NSNumber]) {
        logLine("Bonjour 发布失败 \(errorDict)")
    }
}

// MARK: - 菜单栏应用

final class AppDelegate: NSObject, NSApplicationDelegate, NSMenuDelegate {
    private var statusItem: NSStatusItem!
    private var bridge: Bridge!
    private var paused = false

    private let launchAgentPath: URL = {
        FileManager.default.homeDirectoryForCurrentUser
            .appendingPathComponent("Library/LaunchAgents/\(Defaults.launchAgentLabel).plist")
    }()

    func applicationDidFinishLaunching(_ notification: Notification) {
        // 单实例：已有同 bundle id 的实例在跑就直接退出
        let me = ProcessInfo.processInfo.processIdentifier
        let others = NSRunningApplication.runningApplications(withBundleIdentifier: Bundle.main.bundleIdentifier ?? "")
            .filter { $0.processIdentifier != me }
        if !others.isEmpty {
            NSApp.terminate(nil)
            return
        }

        NSApp.setActivationPolicy(.accessory)

        statusItem = NSStatusBar.system.statusItem(withLength: NSStatusItem.variableLength)
        if let button = statusItem.button {
            button.imagePosition = .imageOnly
        }
        let menu = NSMenu()
        menu.delegate = self
        statusItem.menu = menu

        logQueue.sync { rotateLogsIfNeeded() }

        bridge = Bridge(config: loadConfig())
        bridge.onUpdate = { [weak self] in self?.refreshStatusIcon() }
        _ = bridge.start()
        refreshStatusIcon()
    }

    // MARK: 状态栏图标

    private func setSymbol(_ name: String, alpha: CGFloat, fallback: String) {
        guard let button = statusItem.button else { return }
        if let img = NSImage(systemSymbolName: name, accessibilityDescription: "平板 MIDI 桥") {
            let cfg = NSImage.SymbolConfiguration(pointSize: 15, weight: .regular)
            let sized = img.withSymbolConfiguration(cfg) ?? img
            sized.isTemplate = true
            button.image = sized
            button.title = ""
            button.alphaValue = alpha
        } else {
            button.image = nil
            button.title = fallback
        }
    }

    private func refreshStatusIcon() {
        if paused {
            setSymbol("pianokeys", alpha: 0.35, fallback: "鼓")
            statusItem.button?.toolTip = "平板 MIDI 桥 · 已暂停"
        } else if bridge.isConnected {
            let name = bridge.isConnected ? "pianokeys.inverse" : "pianokeys"
            setSymbol(name, alpha: 1.0, fallback: "鼓●")
            statusItem.button?.toolTip = "平板 MIDI 桥 · 已连接：\(bridge.peerName)"
        } else if bridge.lastError != nil {
            setSymbol("exclamationmark.triangle", alpha: 1.0, fallback: "鼓!")
            statusItem.button?.toolTip = "平板 MIDI 桥 · 启动失败：\(bridge.lastError ?? "")"
        } else {
            setSymbol("pianokeys", alpha: 1.0, fallback: "鼓")
            statusItem.button?.toolTip = "平板 MIDI 桥 · 等待平板连接"
        }
        // 图标变化后顺手标记菜单需要重建（菜单打开时会自动走 menuNeedsUpdate）
    }

    // MARK: 菜单

    func menuNeedsUpdate(_ menu: NSMenu) {
        menu.removeAllItems()
        let cfg = bridge.currentConfig

        // 状态区
        let stateItem = NSMenuItem(title: statusText(), action: nil, keyEquivalent: "")
        stateItem.isEnabled = false
        menu.addItem(stateItem)

        if bridge.isRunning {
            let n = bridge.midiCount
            let info: String
            if n > 0 {
                info = "已收到 \(n) 条 MIDI · 最近：\(bridge.lastMidi)"
            } else {
                info = "已收到 0 条 MIDI"
            }
            let infoItem = NSMenuItem(title: info, action: nil, keyEquivalent: "")
            infoItem.isEnabled = false
            menu.addItem(infoItem)
        }

        let addrItem = NSMenuItem(title: "虚拟端口「\(cfg.sourceName)」 · UDP \(cfg.ctrlPort)/\(cfg.dataPort)", action: nil, keyEquivalent: "")
        addrItem.isEnabled = false
        menu.addItem(addrItem)

        menu.addItem(.separator())

        // 暂停 / 继续
        let pauseItem = NSMenuItem(
            title: paused ? "继续转发" : "暂停转发",
            action: paused ? #selector(resumeBridge) : #selector(pauseBridge),
            keyEquivalent: ""
        )
        pauseItem.target = self
        menu.addItem(pauseItem)

        // 设置
        let settingsItem = NSMenuItem(title: "调整设置…", action: #selector(openSettings), keyEquivalent: ",")
        settingsItem.target = self
        menu.addItem(settingsItem)

        // 开机自启
        let auto = NSMenuItem(title: "登录时自动启动", action: #selector(toggleAutoStart), keyEquivalent: "")
        auto.target = self
        auto.state = FileManager.default.fileExists(atPath: launchAgentPath.path) ? .on : .off
        menu.addItem(auto)

        // 日志
        let logItem = NSMenuItem(title: "打开日志", action: #selector(openLog), keyEquivalent: "")
        logItem.target = self
        menu.addItem(logItem)

        let logInfoItem = NSMenuItem(title: "查看日志大小", action: #selector(showLogInfo), keyEquivalent: "")
        logInfoItem.target = self
        menu.addItem(logInfoItem)

        let clearLogItem = NSMenuItem(title: "清空日志…", action: #selector(confirmClearLogs), keyEquivalent: "")
        clearLogItem.target = self
        menu.addItem(clearLogItem)

        menu.addItem(.separator())

        // 卸载
        let uninstallItem = NSMenuItem(title: "卸载并删除全部文件…", action: #selector(uninstall), keyEquivalent: "")
        uninstallItem.target = self
        menu.addItem(uninstallItem)

        // 退出
        let quitItem = NSMenuItem(title: "退出", action: #selector(quit), keyEquivalent: "q")
        quitItem.target = self
        menu.addItem(quitItem)
    }

    private func statusText() -> String {
        if paused { return "状态：已暂停" }
        if let err = bridge.lastError, !bridge.isRunning { return "状态：启动失败 — \(err)" }
        if bridge.isConnected {
            let n = bridge.peerName
            return "状态：已连接平板\(n.isEmpty ? "" : "「\(n)」")"
        }
        if bridge.isRunning { return "状态：等待平板连接…" }
        return "状态：未运行"
    }

    // MARK: 操作

    @objc private func pauseBridge() {
        bridge.stop()
        paused = true
        refreshStatusIcon()
    }

    @objc private func resumeBridge() {
        paused = false
        if !bridge.start() {
            refreshStatusIcon()
            showSimpleAlert(title: "无法启动桥", text: "\(bridge.lastError ?? "端口被占用")\n\n可能另一个「平板MIDI桥」正在运行。")
        }
        refreshStatusIcon()
    }

    @objc private func openSettings() {
        let cfg = bridge.currentConfig

        // NSAlert 的 accessoryView 不会按 Auto Layout 撑开，这里用固定坐标布局
        let container = NSView(frame: NSRect(x: 0, y: 0, width: 330, height: 176))

        func addRow(y: CGFloat, title: String, field: NSTextField, hint: String) {
            let l = NSTextField(labelWithString: title)
            l.alignment = .right
            l.frame = NSRect(x: 0, y: y + 2, width: 88, height: 20)
            field.frame = NSRect(x: 98, y: y, width: 226, height: 24)
            field.placeholderString = hint
            container.addSubview(l)
            container.addSubview(field)
        }

        let sessionField = NSTextField(string: cfg.sessionName)
        addRow(y: 144, title: "会话名称", field: sessionField, hint: "平板自动发现的会话名")
        let sourceField = NSTextField(string: cfg.sourceName)
        addRow(y: 112, title: "虚拟 MIDI 端口", field: sourceField, hint: "宿主软件里显示的输入源名称")
        let portField = NSTextField(string: String(cfg.ctrlPort))
        addRow(y: 80, title: "控制端口", field: portField, hint: "1024–65534，数据端口为 +1")

        let note = NSTextField(labelWithString: "改名后宿主里要重新选一次这个端口；改端口后需重连平板。")
        note.font = NSFont.systemFont(ofSize: 10)
        note.textColor = .secondaryLabelColor
        note.frame = NSRect(x: 4, y: 54, width: 322, height: 22)
        container.addSubview(note)

        let debugCheck = NSButton(checkboxWithTitle: "调试：在日志里记录每条 MIDI 数据包", target: nil, action: nil)
        debugCheck.frame = NSRect(x: 2, y: 16, width: 322, height: 22)
        debugCheck.state = debugMidiLogging ? .on : .off
        container.addSubview(debugCheck)

        let alert = NSAlert()
        alert.messageText = "平板 MIDI 桥设置"
        alert.informativeText = ""
        alert.accessoryView = container
        alert.addButton(withTitle: "保存并应用")
        alert.addButton(withTitle: "恢复默认")
        alert.addButton(withTitle: "取消")

        let resp = alert.runModal()
        if resp == .alertSecondButtonReturn {
            debugMidiLogging = false
            let def = BridgeConfig(sessionName: Defaults.sessionName, sourceName: Defaults.sourceName, ctrlPort: Defaults.ctrlPort)
            applyConfig(def)
            return
        }
        if resp != .alertFirstButtonReturn { return }
        debugMidiLogging = (debugCheck.state == .on)

        let session = sessionField.stringValue.trimmingCharacters(in: .whitespacesAndNewlines)
        let source = sourceField.stringValue.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !session.isEmpty, !source.isEmpty else {
            showSimpleAlert(title: "名称不能为空", text: "会话名称和虚拟 MIDI 端口名都要填写。")
            return
        }
        let portText = portField.stringValue.trimmingCharacters(in: .whitespacesAndNewlines)
        guard let port = UInt16(portText), port >= 1024, port <= 65534 else {
            showSimpleAlert(title: "端口无效", text: "控制端口请填 1024 到 65534 之间的整数。")
            return
        }
        applyConfig(BridgeConfig(sessionName: session, sourceName: source, ctrlPort: port))
    }

    private func applyConfig(_ newConfig: BridgeConfig) {
        let old = bridge.currentConfig
        saveConfig(newConfig)
        if paused { return }
        if old.sessionName == newConfig.sessionName && old.sourceName == newConfig.sourceName && old.ctrlPort == newConfig.ctrlPort {
            return
        }
        bridge.restart(config: newConfig)
        if !bridge.isRunning {
            showSimpleAlert(title: "已保存，但启动失败", text: "\(bridge.lastError ?? "端口被占用")\n\n端口 \(newConfig.ctrlPort)/\(newConfig.dataPort) 可能被其他程序占用。")
        }
        refreshStatusIcon()
    }

    @objc private func toggleAutoStart() {
        let fm = FileManager.default
        if fm.fileExists(atPath: launchAgentPath.path) {
            try? fm.removeItem(at: launchAgentPath)
            bootoutLaunchAgent()
        } else {
            let dir = launchAgentPath.deletingLastPathComponent()
            try? fm.createDirectory(at: dir, withIntermediateDirectories: true)
            let plist: [String: Any] = [
                "Label": Defaults.launchAgentLabel,
                "ProgramArguments": [Bundle.main.executablePath ?? ""],
                "RunAtLoad": true,
                "KeepAlive": false,
                "ProcessType": "Interactive",
            ]
            if let data = try? PropertyListSerialization.data(fromPropertyList: plist, format: .xml, options: 0) {
                do {
                    try data.write(to: launchAgentPath)
                } catch {
                    showSimpleAlert(title: "无法写入登录项", text: error.localizedDescription)
                }
            }
        }
    }

    private func bootoutLaunchAgent() {
        let p = Process()
        p.executableURL = URL(fileURLWithPath: "/bin/launchctl")
        p.arguments = ["bootout", "gui/\(getuid())/\(Defaults.launchAgentLabel)"]
        try? p.run()
        p.waitUntilExit()
    }

    @objc private func openLog() {
        NSWorkspace.shared.open(logFileURL)
    }

    @objc private func showLogInfo() {
        let files = allLogFiles()
        var total: Int64 = 0
        var lines: [String] = []
        for u in files {
            let size = ((try? FileManager.default.attributesOfItem(atPath: u.path))?[.size] as? NSNumber)?.int64Value ?? 0
            total += size
            lines.append("\(u.lastPathComponent)：\(formatBytes(size))")
        }
        if files.isEmpty { lines.append("还没有日志文件") }
        let text = lines.joined(separator: "\n") + "\n\n共 \(formatBytes(total))（最多保留 \(logMaxFiles) 个文件，每个上限 5MB）"
        showSimpleAlert(title: "日志大小", text: text)
    }

    @objc private func confirmClearLogs() {
        let alert = NSAlert()
        alert.messageText = "清空全部日志？"
        alert.informativeText = "会删除 padbridge.log 及所有轮转出来的旧日志，桥本身不受影响。"
        alert.addButton(withTitle: "清空")
        alert.addButton(withTitle: "取消")
        if alert.runModal() != .alertFirstButtonReturn { return }
        clearAllLogs()
    }

    @objc private func quit() {
        NSApp.terminate(nil)
    }

    func applicationWillTerminate(_ notification: Notification) {
        bridge?.stop()
    }

    // MARK: 卸载

    @objc private func uninstall() {
        let alert = NSAlert()
        alert.alertStyle = .warning
        alert.messageText = "卸载平板 MIDI 桥？"
        alert.informativeText = """
        将执行以下操作：
        · 停止桥（平板现在无法通过 Wi‑Fi MIDI 连到这台 Mac）
        · 移除「登录时自动启动」
        · 删除设置和日志（~/Library/Logs/padbridge.log）
        · 把「平板MIDI桥.app」移到废纸篓
        """
        alert.addButton(withTitle: "卸载")
        alert.addButton(withTitle: "取消")
        if alert.runModal() != .alertFirstButtonReturn { return }

        bridge.stop()
        try? FileManager.default.removeItem(at: launchAgentPath)
        bootoutLaunchAgent()
        if let bid = Bundle.main.bundleIdentifier {
            UserDefaults.standard.removePersistentDomain(forName: bid)
        }
        clearAllLogs()

        let appURL = Bundle.main.bundleURL
        // 先尝试移到废纸篓；失败就等进程退出后用 shell 移
        var trashed = false
        do {
            _ = try FileManager.default.trashItem(at: appURL, resultingItemURL: nil)
            trashed = true
        } catch {
            trashed = false
        }
        if !trashed {
            let script = "sleep 1; /bin/mv \"$APP\" \"$HOME/.Trash/\""
            let p = Process()
            p.executableURL = URL(fileURLWithPath: "/bin/sh")
            p.arguments = ["-c", script]
            var env = ProcessInfo.processInfo.environment
            env["APP"] = appURL.path
            p.environment = env
            try? p.run()
        }
        NSApp.terminate(nil)
    }

    private func showSimpleAlert(title: String, text: String) {
        let a = NSAlert()
        a.messageText = title
        a.informativeText = text
        a.addButton(withTitle: "好")
        a.runModal()
    }
}

// MARK: - 入口

let app = NSApplication.shared
let delegate = AppDelegate()
app.delegate = delegate
app.run()