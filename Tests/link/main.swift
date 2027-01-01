// 独立编译时为依赖框架 umbrella header 的源文件提供 Foundation。
@_exported import Foundation
import LoopKit
import Security

private func fail(_ message: String) -> Never {
    FileHandle.standardError.write(Data("LoopLink 测试失败，\(message)\n".utf8))
    exit(1)
}

private func waitFor(_ signal: DispatchSemaphore, _ step: String, seconds: Int = 10) {
    guard signal.wait(timeout: .now() + .seconds(seconds)) == .success else { fail("\(step)超时") }
}

private final class LoopbackTLS: NSObject, URLSessionTaskDelegate, @unchecked Sendable {
    let anchor: SecCertificate
    let port: Int
    let closed = DispatchSemaphore(value: 0)

    init(directory: URL, port: Int) throws {
        let data = try Data(contentsOf: directory.appendingPathComponent("ca.der"))
        guard let ca = SecCertificateCreateWithData(nil, data as CFData) else { fail("测试 CA 无效") }
        anchor = ca
        self.port = port
        super.init()
    }

    func urlSession(_ session: URLSession, didReceive challenge: URLAuthenticationChallenge,
                    completionHandler: @escaping (URLSession.AuthChallengeDisposition, URLCredential?) -> Void) {
        let space = challenge.protectionSpace
        guard space.authenticationMethod == NSURLAuthenticationMethodServerTrust,
              space.host == "127.0.0.1", space.port == port, let trust = space.serverTrust,
              SecTrustSetNetworkFetchAllowed(trust, false) == errSecSuccess,
              SecTrustSetPolicies(trust, SecPolicyCreateSSL(true, space.host as CFString)) == errSecSuccess,
              SecTrustSetAnchorCertificates(trust, [anchor] as CFArray) == errSecSuccess,
              SecTrustSetAnchorCertificatesOnly(trust, true) == errSecSuccess,
              SecTrustEvaluateWithError(trust, nil) else {
            completionHandler(.cancelAuthenticationChallenge, nil)
            fail("回环服务证书或地址校验失败")
        }
        completionHandler(.useCredential, URLCredential(trust: trust))
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
        completionHandler(nil)
        fail("拒绝重定向")
    }

    func urlSession(_ session: URLSession, didBecomeInvalidWithError error: Error?) {
        guard error == nil else { fail("关闭测试连接失败") }
        closed.signal()
    }
}

private func checkCode(_ code: String, in directory: URL) throws {
    try Data(code.utf8).write(to: directory.appendingPathComponent("phone-code"), options: .atomic)
    let watch = directory.appendingPathComponent("watch-code")
    let deadline = DispatchTime.now() + 10
    while !FileManager.default.fileExists(atPath: watch.path) {
        guard DispatchTime.now() < deadline else { fail("等待手表配对码超时") }
        Thread.sleep(forTimeInterval: 0.02)
    }
    guard try Data(contentsOf: watch) == Data(code.utf8) else { fail("两端配对码不一致") }
}

private func checkStatus(_ device: LoopServerDevice) {
    let done = DispatchSemaphore(value: 0)
    let tick = DispatchSemaphore(value: 0)
    let observer = NotificationCenter.default.addObserver(forName: .DeviceTimerDidTick,
                                                         object: device, queue: nil) { _ in
        tick.signal()
    }
    defer { NotificationCenter.default.removeObserver(observer) }
    device.setTick(true)
    device.updateBatteryLevel()
    // 模拟唤醒时相邻两个状态刷新。只应触发一次蓝牙读取和一次通知。
    device.setTick(true)
    device.updateBatteryLevel()
    device.readRSSI()
    device.getStatus { status in
        guard status.battery == 76, device.rssi == -48 else { fail("电量或信号强度不符") }
        done.signal()
    }
    waitFor(done, "读取模拟外设状态", seconds: 12)
    waitFor(tick, "手表异步通知")
    guard tick.wait(timeout: .now()) == .timedOut else { fail("重复投递通知") }
}

private func checkSession(_ device: LoopServerDevice, queue: DispatchQueue) {
    let done = DispatchSemaphore(value: 0)
    device.runSession(withName: "内存模拟外设验证") { session in
        dispatchPrecondition(condition: .onQueue(queue))
        do {
            let stats = try session.getRileyLinkStatistics()
            guard stats.uptime == 0, stats.radioRxOverflowCount == 0, stats.radioRxFifoOverflowCount == 0,
                  stats.packetRxCount == 0, stats.packetTxCount == 0, stats.crcFailureCount == 0,
                  stats.spiSyncFailureCount == 0 else { fail("统计数据非零") }
            guard try session.readRegister(.pktlen) == 7 else { fail("寄存器值不符") }
            guard try session.listen(onChannel: 0, timeout: 1)?.data == Data([0x42]) else { fail("监听结果不符") }
            let sample = Data([0x42])
            try session.send(sample, onChannel: 0, timeout: 1)
            let echo = try session.sendAndListen(sample, repeatCount: 0, timeout: 1, retryCount: 0)
            guard echo.data == sample else { fail("内存回送内容不符") }
        } catch { fail("模拟外设收发失败 \(error)") }
        // 等待 runSession 的 defer 完成 end，避免和下一次请求重叠。
        queue.async { done.signal() }
    }
    waitFor(done, "模拟会话", seconds: 28)
}

private func expectBlocked(_ step: String, _ operation: () throws -> Void) {
    do {
        try operation()
        fail("\(step)意外成功")
    } catch RileyLinkDeviceError.commandsBlocked {
        return
    } catch { fail("\(step)错误类型不符") }
}

private func checkLostWriteReply(_ device: LoopServerDevice, queue: DispatchQueue) {
    let done = DispatchSemaphore(value: 0)
    device.runSession(withName: "模拟写入丢包") { session in
        expectBlocked("未收到回复的写入") {
            try session.send(Data([0x42]), onChannel: 0, timeout: 1)
        }
        expectBlocked("中断后的查询") { _ = try session.getRileyLinkStatistics() }
        queue.async { done.signal() }
    }
    waitFor(done, "未确认模拟写入")
}

private func expectDisconnect(_ channel: LoopLinkTransport, epoch: UUID, step: String) {
    do {
        _ = try channel.request("rssi", epoch: epoch, timeout: 3)
        fail("\(step)意外成功")
    } catch LoopLinkError.disconnected {
        return
    } catch { fail("\(step)错误类型不符 \(error)") }
}

private func run(directory: URL, port: Int) throws {
    let token = try String(contentsOf: directory.appendingPathComponent("token"), encoding: .utf8)
    let pairing = try LoopLinkPairing(link: "https://127.0.0.1:\(port)", token: token)
    let tls = try LoopbackTLS(directory: directory, port: port)
    let config = URLSessionConfiguration.ephemeral
    config.connectionProxyDictionary = [:]
    config.urlCredentialStorage = nil
    let session = URLSession(configuration: config, delegate: tls, delegateQueue: nil)
    let queue = DispatchQueue(label: "org.loopremote.tests.cross.session")
    let ready = DispatchSemaphore(value: 0)
    let current = Locked<LoopLinkTransport.Ready?>(nil)
    let device = Locked<LoopServerDevice?>(nil)
    // 配对记录和确认次数只在 transport 的网络队列访问。
    var saved: LoopLinkPairing?
    var confirmed = false
    let channel = LoopLinkTransport(pairing: pairing, makeSocket: { request in
        guard request.url?.absoluteString == "wss://127.0.0.1:\(port)/v1/sim/ws/bridge/phone" else {
            fail("拒绝非测试地址")
        }
        let task = session.webSocketTask(with: request)
        task.maximumMessageSize = 2048
        return task
    }, savePairing: { record in
        guard saved == nil, record.privateKey == pairing.privateKey, record.watchKey?.count == 65 else {
            fail("重复保存或配对身份不符")
        }
        let restored = try JSONDecoder().decode(LoopLinkPairing.self, from: JSONEncoder().encode(record))
        guard restored.watchKey == record.watchKey, restored.privateKey == pairing.privateKey,
              restored.endpoint == pairing.endpoint, restored.token == pairing.token else {
            fail("恢复后的配对记录不一致")
        }
        saved = restored
    })
    channel.update = { [weak channel] update in
        switch update {
        case .confirm(let code):
            guard !confirmed, let channel else { fail("重复请求配对") }
            confirmed = true
            queue.async {
                do { try checkCode(code, in: directory) }
                catch { fail("读写配对码失败") }
                channel.confirm(code)
            }
        case .ready(let link):
            guard confirmed, saved?.deviceID == link.id else { fail("未配对或设备身份已变更") }
            current.value = link
            ready.signal()
        case .status(let message): print(message)
        case .event(let epoch, let operation, let data, let stamp):
            guard operation == "tick", data.isEmpty, epoch == current.value?.epoch, let active = device.value else {
                fail("设备事件与当前连接不符")
            }
            active.receive(epoch: epoch, operation: operation, data: data, stamp: stamp)
        }
    }
    let reports = Locked<[LoopLinkTransport.SessionTiming]>([])
    channel.didFinishSession = { report in
        reports.mutate { $0.append(report) }
    }
    channel.start()
    waitFor(ready, "首次配对", seconds: 25)
    guard let first = current.value else { fail("首次连接未就绪") }
    // 手表延迟处理本次请求，应明确报告未执行，后续同一会话仍可正常读取。
    do {
        _ = try channel.request("battery", epoch: first.epoch, timeout: 4)
        fail("过期读取未被拒绝")
    } catch LoopLinkError.unavailable {
        print("超过两秒的请求已被手表拒绝")
    } catch { fail("过期读取错误类型不符") }
    let original = LoopServerDevice(first, transport: channel, queue: queue)
    device.value = original
    checkStatus(original)
    channel.resumeAfterWake()
    checkSession(original, queue: queue)
    guard reports.value.count == 1, let timing = reports.value.first, timing.roundTrips == 7,
          let watchMs = timing.watch, watchMs >= 79, timing.total >= 79, timing.setup == 0 else {
        fail("手表耗时或往返计数不符")
    }
    print("去重和计时通过，\(timing.roundTrips) 次往返合计 \(timing.total) ms，其中手表 \(watchMs) ms")

    // readRSSI 会保留之前的读数，直接检查被手表中断的请求返回的错误。
    expectDisconnect(channel, epoch: first.epoch, step: "第二次 RSSI 请求")
    original.invalidate()
    device.value = nil
    waitFor(ready, "自动重连", seconds: 20)
    guard let next = current.value, next.id == first.id, next.epoch != first.epoch else { fail("重连身份或会话不符") }
    expectDisconnect(channel, epoch: first.epoch, step: "旧会话请求")
    let replacement = LoopServerDevice(next, transport: channel, queue: queue)
    device.value = replacement
    checkStatus(replacement)
    checkLostWriteReply(replacement, queue: queue)
    guard reports.value.count == 1 else { fail("中断的会话不应生成完整计时报告") }
    device.value = nil
    channel.stop()
    session.finishTasksAndInvalidate()
    waitFor(tls.closed, "关闭连接")
    print("LoopLink 回环配对、内存收发、异步通知、读写中断、重连与旧会话隔离通过")
}

let arguments = CommandLine.arguments
guard arguments.count == 3, let port = Int(arguments[2]), (1...65535).contains(port) else {
    fail("需要测试目录和回环服务端口")
}
do {
    try run(directory: URL(fileURLWithPath: arguments[1], isDirectory: true), port: port)
} catch { fail("测试配置加载失败 \(error)") }
