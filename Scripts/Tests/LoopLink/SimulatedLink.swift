import CryptoKit
import LoopKit
// 独立编译时为原框架中依赖 umbrella header 的源文件提供 Foundation。
@_exported import Foundation

// 只在 macOS 的独立测试进程中替换网络和外设。设备、命令会话、响应解码仍使用构建中的真实实现。
private final class SimulatedSocket: LoopLinkSocket {
    typealias Message = URLSessionWebSocketTask.Message
    let response: URLResponse? = nil
    let identity: P256.KeyAgreement.PrivateKey
    let id: UUID
    private let drop: Bool
    private var input = [Message]()
    private var reader: ((Result<Message, Error>) -> Void)?
    private var fromPhone: SymmetricKey?
    private var toPhone: SymmetricKey?
    private var received: UInt64 = 0
    private var sent: UInt64 = 0
    private var nextID = 1
    private var pending: Int?
    private var running = false
    private(set) var operations: [String] = []
    private(set) var pings = 0
    var ignorePings = false

    init(_ identity: P256.KeyAgreement.PrivateKey, id: UUID, drop: Bool) {
        self.identity = identity
        self.id = id
        self.drop = drop
    }

    func resume() { enqueue(.string("joined")) }

    func cancel(with closeCode: URLSessionWebSocketTask.CloseCode, reason: Data?) {
        reader = nil
    }

    private func enqueue(_ message: Message) {
        if let reader {
            self.reader = nil
            reader(.success(message))
        } else {
            input.append(message)
        }
    }

    func read(_ completion: @escaping @Sendable (Result<Message, Error>) -> Void) {
        precondition(reader == nil)
        if input.isEmpty { reader = completion }
        else { completion(.success(input.removeFirst())) }
    }

    func write(_ message: Message, _ completion: @escaping @Sendable (Error?) -> Void) {
        do {
            if case .data(let data) = message {
                if fromPhone == nil { try handshake(data) }
                else { try receive(data) }
            }
            completion(nil)
        } catch {
            completion(error)
        }
    }

    private func handshake(_ request: Data) throws {
        let remote = try P256.KeyAgreement.PublicKey(x963Representation: Data(request.suffix(65)))
        let shared = try identity.sharedSecretFromKeyAgreement(with: remote)
        let response = Data([1]) + SymmetricKey(size: .bits128).withUnsafeBytes { Data($0) }
            + identity.publicKey.x963Representation
        func key(_ name: String) -> SymmetricKey {
            shared.x963DerivedSymmetricKey(using: SHA256.self,
                sharedInfo: Data("LoopLink/1/\(name)".utf8) + request + response, outputByteCount: 32)
        }
        fromPhone = key("phone")
        toPhone = key("watch")
        enqueue(.data(response))
    }

    private func emit(_ message: LoopLinkFrame) throws {
        let data = try JSONEncoder().encode(message)
        let aad = withUnsafeBytes(of: sent.bigEndian) { Data($0) }
        let box = try AES.GCM.seal(data, using: toPhone!, authenticating: aad)
        sent += 1
        enqueue(.data(Data([2]) + box.combined!))
    }

    private func receive(_ data: Data) throws {
        let box = try AES.GCM.SealedBox(combined: Data(data.dropFirst()))
        let aad = withUnsafeBytes(of: received.bigEndian) { Data($0) }
        let text = try AES.GCM.open(box, using: fromPhone!, authenticating: aad)
        let frame = try JSONDecoder().decode(LoopLinkFrame.self, from: text)
        received += 1
        switch frame.kind {
        case "accept":
            try emit(LoopLinkFrame(kind: "ready", device: id, ble: "ble_rfspy 2.1",
                                   radio: "subg_rfspy 2.3", orange: false))
        case "ping":
            pings += 1
            if ignorePings { return }
            try emit(LoopLinkFrame(kind: "pong"))
        case "ack":
            precondition(pending == frame.id)
            pending = nil
            nextID += 1
        case "request":
            precondition(frame.id == nextID && pending == nil && frame.data != nil)
            pending = nextID
            let operation = frame.op!
            operations.append(operation)
            var value = Data()
            switch operation {
            case "begin": precondition(!running); running = true
            case "end": precondition(running); running = false
            case "battery": value = Data([76])
            case "rssi": value = Data([UInt8(bitPattern: -48)])
            case "idle", "tick": break
            case "radio":
                precondition(running)
                if drop && operations.count > 9 { throw LoopLinkError.disconnected }
                switch frame.data!.first {
                case 14: value = Data([0xdd]) + Data(repeating: 0, count: 16)
                case 9: value = Data([0xdd, 7])
                case 4: value = Data([0xdd])
                case 3, 5: value = Data([0xdd, 0x80, 1, 0x42])
                default: fatalError("意外的模拟操作")
                }
            default: fatalError("未知操作")
            }
            // 同时覆盖旧手表不提供耗时和新手表提供耗时的情况。
            try emit(LoopLinkFrame(kind: "reply", id: nextID, data: value,
                                   elapsedMs: drop ? nil : 7, ok: true))
        default: fatalError("未知帧")
        }
    }
}

private func checkEvents(_ device: LoopServerDevice, epoch: UUID, queue: DispatchQueue) {
    let tick = DispatchSemaphore(value: 0)
    let observer = NotificationCenter.default.addObserver(forName: .DeviceTimerDidTick,
                                                         object: device, queue: nil) { _ in
        dispatchPrecondition(condition: .onQueue(queue))
        tick.signal()
    }
    defer { NotificationCenter.default.removeObserver(observer) }
    // 模拟经过主队列后才到达的过期事件，以及重连前的事件。
    device.receive(epoch: epoch, operation: "tick", data: Data(), stamp: LoopLinkFrame.now - 2000)
    device.receive(epoch: UUID(), operation: "tick", data: Data(), stamp: LoopLinkFrame.now)
    queue.sync {}
    precondition(tick.wait(timeout: .now()) == .timedOut)
    device.receive(epoch: epoch, operation: "tick", data: Data(), stamp: LoopLinkFrame.now)
    precondition(tick.wait(timeout: .now() + 3) == .success)
}

func testDeviceSession() throws {
    let id = UUID()
    let local = RileyLinkConnectionState(autoConnectIDs: [UUID().uuidString])
    precondition(RileyLinkConnectionState(rawValue: local.rawValue) == local)
    var remote = RileyLinkConnectionState(autoConnectIDs: [])
    remote.loopServerID = id
    precondition(RileyLinkConnectionState(rawValue: remote.rawValue) == remote)
    var invalid = local.rawValue
    invalid["loopServerID"] = id.uuidString
    precondition(RileyLinkConnectionState(rawValue: invalid) == nil)
    let key = P256.KeyAgreement.PrivateKey()
    var saved = try LoopLinkPairing(link: "https://example.invalid", token: String(repeating: "x", count: 32))
    saved.deviceID = id
    saved.watchKey = key.publicKey.x963Representation
    var sockets: [SimulatedSocket] = []
    let channel = LoopLinkTransport(pairing: saved, makeSocket: { request in
        precondition(request.url?.fragment == nil && request.url?.query == nil)
        let socket = SimulatedSocket(key, id: id, drop: sockets.isEmpty)
        sockets.append(socket)
        return socket
    })
    defer { channel.stop() }
    let ready = DispatchSemaphore(value: 0)
    var last: LoopLinkTransport.Ready?
    channel.update = { update in
        if case .ready(let connection) = update {
            last = connection
            ready.signal()
        }
    }
    channel.start()
    precondition(ready.wait(timeout: .now() + 10) == .success)
    let first = last!
    expectFailure { try channel.request("battery", epoch: first.epoch, stamp: LoopLinkFrame.now - 2000) }
    expectFailure { try channel.request("battery", epoch: first.epoch, stamp: LoopLinkFrame.now + 10000) }
    precondition(sockets[0].operations.isEmpty)
    let queue = DispatchQueue(label: "org.loopremote.tests.session")
    let device = LoopServerDevice(first, transport: channel, queue: queue)
    checkEvents(device, epoch: first.epoch, queue: queue)
    let done = DispatchSemaphore(value: 0)
    var previous: CommandSession?
    device.updateBatteryLevel()
    device.readRSSI()
    device.runSession(withName: "模拟外设") { session in
        dispatchPrecondition(condition: .onQueue(queue))
        session.assertOnSessionQueue()
        previous = session
        do {
            let stats = try session.getRileyLinkStatistics()
            precondition(stats.packetRxCount == 0)
            let register = try session.readRegister(.pktlen)
            precondition(register == 7)
            let sample = Data([0x42])
            try session.send(sample, onChannel: 0, timeout: 1)
            let reply = try session.sendAndListen(sample, repeatCount: 0, timeout: 1, retryCount: 0)
            let packet = try session.listen(onChannel: 0, timeout: 1)
            precondition(reply.data == sample && packet?.data == sample)
        } catch { fatalError("模拟会话失败 \(error)") }
    }
    device.getStatus { status in
        precondition(status.battery == 76 && device.rssi == -48)
        done.signal()
    }
    precondition(done.wait(timeout: .now() + 10) == .success)
    precondition(sockets[0].operations == ["battery", "rssi", "begin", "radio", "radio", "radio", "radio", "radio", "end"])
    let releasePrevious = DispatchSemaphore(value: 0)
    let disconnected = DispatchSemaphore(value: 0)
    var observer: NSObjectProtocol?
    defer { if let observer { NotificationCenter.default.removeObserver(observer) } }
    var previousFinished = false
    device.runSession(withName: "模拟回传中断") { session in
        expectFailure { try previous!.readRegister(.pktlen) }
        precondition(sockets[0].operations.last == "begin")
        expectFailure { try session.getRileyLinkStatistics() }
        done.signal()
        // 在新连接就绪前不退出旧回调，复现两代会话短暂重叠。
        precondition(releasePrevious.wait(timeout: .now() + 15) == .success)
        // 对齐 PumpOps 在设备配置完成后才注册断开监听的时序。
        observer = NotificationCenter.default.addObserver(forName: .DeviceConnectionStateDidChange,
                                                         object: device, queue: nil) { _ in
            dispatchPrecondition(condition: .onQueue(queue))
            disconnected.signal()
        }
        previousFinished = true
    }
    precondition(done.wait(timeout: .now() + 10) == .success)
    device.invalidate()
    precondition(!device.isConnected)
    precondition(ready.wait(timeout: .now() + 10) == .success)
    precondition(first.epoch != last!.epoch)
    expectFailure { try channel.request("battery", epoch: first.epoch) }
    precondition(sockets.count == 2 && sockets[1].operations.isEmpty)
    let replacement = LoopServerDevice(last!, transport: channel, queue: queue)
    replacement.updateBatteryLevel()
    replacement.runSession(withName: "重连后读取") { session in
        dispatchPrecondition(condition: .onQueue(queue))
        precondition(previousFinished)
        precondition(disconnected.wait(timeout: .now()) == .success)
        let register = try? session.readRegister(.pktlen)
        precondition(register == 7)
    }
    replacement.getStatus { status in
        precondition(status.battery == 76)
        done.signal()
    }
    releasePrevious.signal()
    precondition(done.wait(timeout: .now() + 10) == .success)
    precondition(sockets[1].operations == ["battery", "begin", "radio", "end"])
    print("Loop Server device session, interruption and stale-session checks passed")
}

private func checkTimingPeaks() {
    var sample = LoopLinkTransport.SessionTiming(enqueuedAt: 100, queued: 10)
    sample.record(started: 110, finished: 200, elapsed: 80, bridgeSetup: false)
    precondition(sample.longestWasBegin && sample.longest == 90 && sample.longestWatch == 80)
    sample.record(started: 230, finished: 330, elapsed: 20, bridgeSetup: true)
    sample.record(started: 330, finished: 335, elapsed: nil, bridgeSetup: false)
    precondition(!sample.longestWasBegin && sample.longest == 100 && sample.longestWatch == 20)
    precondition(sample.duration == 235 && sample.total == 195 && sample.setup == 100 && sample.watch == nil)
    // 手机时间回拨，且本次最慢往返没有可用的手表计时。
    sample.record(started: 120, finished: 240, elapsed: -1, bridgeSetup: false)
    precondition(sample.duration == sample.queued + sample.total && sample.longestWatch == nil)
}

func testResumeAndHousekeeping() throws {
    checkTimingPeaks()
    let id = UUID()
    let identity = P256.KeyAgreement.PrivateKey()
    var binding = try LoopLinkPairing(link: "https://example.invalid", token: String(repeating: "z", count: 32))
    binding.deviceID = id
    binding.watchKey = identity.publicKey.x963Representation
    let time = Locked(Date())
    let ready = DispatchSemaphore(value: 0)
    var active: LoopLinkTransport.Ready?
    var sockets: [SimulatedSocket] = []
    let channel = LoopLinkTransport(pairing: binding, activityTime: { time.value }, makeSocket: { _ in
        let socket = SimulatedSocket(identity, id: id, drop: false)
        sockets.append(socket)
        return socket
    })
    channel.update = { update in
        if case .ready(let connection) = update {
            active = connection
            ready.signal()
        }
    }
    var timings: [LoopLinkTransport.SessionTiming] = []
    channel.didFinishSession = { timings.append($0) }
    channel.start()
    precondition(ready.wait(timeout: .now() + 5) == .success)
    let first = active!
    let queue = DispatchQueue(label: "org.loopremote.tests.resume")
    let device = LoopServerDevice(first, transport: channel, queue: queue)
    // 模拟恢复时连续重复设置。计时、监听和电量仅在需要时访问手表。
    device.listen(.disabled)
    device.setTick(false)
    for _ in 0..<3 {
        device.setTick(true)
        device.updateBatteryLevel()
        device.listen(.enabled(timeout: 240, channel: 0))
    }
    queue.sync {}
    precondition(sockets[0].operations == ["tick", "battery", "idle"])
    time.value = time.value.addingTimeInterval(2)
    channel.resumeAfterWake()
    device.runSession(withName: "短暂后台后的只读请求") { session in
        let value = try? session.readRegister(.pktlen)
        precondition(value == 7)
    }
    queue.sync {}
    precondition(sockets.count == 1 && sockets[0].pings == 0)
    precondition(timings.count == 1 && timings[0].roundTrips == 3 && timings[0].watch == 21)
    precondition(sockets[0].operations == ["tick", "battery", "idle", "begin", "radio", "end"])
    device.runSession(withName: "连续只读请求与手机本地处理") { session in
        let register = try? session.readRegister(.pktlen)
        Thread.sleep(forTimeInterval: 0.05)
        let stats = try? session.getRileyLinkStatistics()
        precondition(register == 7 && stats?.packetRxCount == 0)
    }
    queue.sync {}
    precondition(timings.count == 2 && timings[0].roundTrips == 3)
    let next = timings[1]
    precondition(next.roundTrips == 4 && next.watch == 28 && next.longestWatch == 7)
    precondition(next.longest <= next.total && next.duration >= next.queued + next.total + 40)
    precondition(sockets.count == 1 && sockets[0].operations.suffix(4) == ["begin", "radio", "radio", "end"])
    let checked = DispatchSemaphore(value: 0)
    let before = sockets[0].operations
    channel.resumeAfterWake(verify: { verified in
        precondition(verified)
        checked.signal()
    })
    precondition(checked.wait(timeout: .now() + 3) == .success)
    precondition(sockets[0].pings == 1 && sockets[0].operations == before)
    // 系统挂起超过会话寿命，唤醒必须直接重建，旧请求不得送至新连接。
    time.value = time.value.addingTimeInterval(21)
    expectFailure { try channel.request("battery", epoch: first.epoch) }
    channel.resumeAfterWake(verify: { verified in
        precondition(verified)
        checked.signal()
    })
    channel.resumeAfterWake()
    precondition(ready.wait(timeout: .now() + 5) == .success)
    precondition(checked.wait(timeout: .now() + 3) == .success)
    let second = active!
    precondition(first.id == second.id && first.epoch != second.epoch)
    expectFailure { try channel.request("battery", epoch: first.epoch) }
    precondition(sockets.count == 2 && sockets[1].operations.isEmpty)
    let battery = try channel.request("battery", epoch: second.epoch)
    precondition(battery == Data([76]))
    sockets[1].ignorePings = true
    // 同时验证只需一个探测。退出时两个请求都必须失败。
    let count = sockets[1].pings
    for _ in 0..<2 {
        channel.resumeAfterWake(verify: { verified in
            precondition(!verified)
            checked.signal()
        })
    }
    channel.stop()
    for _ in 0..<2 { precondition(checked.wait(timeout: .now() + 3) == .success) }
    precondition(sockets[1].pings == count + 1 && sockets[1].operations == ["battery"])
    channel.resumeAfterWake()
    expectFailure { try channel.request("battery", epoch: second.epoch) }
    precondition(sockets.count == 2)
    print("Loop Server foreground resume, session timing and request coalescing passed")
}

func testRemoteRefresh() {
    let gate = RemotePumpRefresh()
    let first = NSObject(), second = NSObject()
    let now = Date()
    var finish: RemotePumpRefresh.Completion?
    var callbacks = 0
    var rechecks = 0
    for _ in 0..<3 {
        gate.perform(on: first, at: now, reconnect: true, completion: { date in
            precondition(date == now)
            callbacks += 1
        }) { done in
            precondition(finish == nil)
            finish = done
        }
    }
    for _ in 0..<2 {
        gate.perform(on: second, at: now, reconnect: true, completion: nil, recheck: { rechecks += 1 }) { _ in
            fatalError("新连接不能并发读取或复用旧会话")
        }
    }
    finish?(now)
    finish?(now)
    precondition(callbacks == 3 && rechecks == 1)
    gate.perform(on: second, at: now, reconnect: true, completion: nil) { done in
        callbacks += 1
        done(now)
    }
    gate.perform(on: second, at: now.addingTimeInterval(59), reconnect: true, completion: nil) { _ in
        fatalError("网络切换不能连续唤醒设备")
    }
    gate.receivedSentry(at: now.addingTimeInterval(60))
    gate.perform(on: second, at: now.addingTimeInterval(70), reconnect: false, completion: nil) { _ in
        fatalError("不能打断 MySentry 接收")
    }
    gate.perform(on: second, at: now.addingTimeInterval(71), reconnect: true, completion: nil) { done in
        callbacks += 1
        done(nil)
    }
    precondition(callbacks == 5)
    print("Loop Server background validation and remote pump refresh checks passed")
}
