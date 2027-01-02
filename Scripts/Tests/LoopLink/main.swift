import Foundation
import CryptoKit

// 手表端 JVM 生成的固定测试向量，与任何实际配对无关。
let identity = try P256.KeyAgreement.PrivateKey(rawRepresentation: Data(base64Encoded: "7PxYUvthGGjL/WYByzTZLhfvMFFcubC5crtl4IJM5mY=")!)
let challenge = SymmetricKey(data: Data(base64Encoded: "5i+5yVdRj6ttFKjCAnfljQ==")!)
let hello = Data(base64Encoded: "AZOy3qEx32pFMgAHgkGCL5UERjcRiAwrjosfhq6AD7EjTpcVYXqm50/5z/WwKKT32lEBcAPG1xku+5nPgSiR0gavUCToWUCyh9eVGsRuxOrz0w==")!
let reply = Data(base64Encoded: "AspehCU75+ax3WU3E02kkk5UQiy3NAoGyHLK9BLqPGYDPAuT5BIJzx4MuVkvD98agp8mryafEuJQsSZUEXbqw2F+j6mN2qLx/1+nYJjxE2RgXrEi8Uw=")!
let phone = LoopLinkCipher(identity: identity, challenge: challenge)
let comparison = try phone.accept(hello, pinned: nil)
precondition(comparison == "3525AE57")
let payload = try phone.open(reply)
let message = try JSONDecoder().decode(LoopLinkFrame.self, from: payload)
precondition(message.kind == "reply" && message.id == 1 && message.ok == true && message.data == Data([76]))

func expectFailure<T>(_ work: () throws -> T) {
    do {
        _ = try work()
        fatalError("应当拒绝此输入")
    } catch {}
}

expectFailure { try phone.open(reply) }
expectFailure { try phone.accept(hello, pinned: nil) }
let retry = LoopLinkCipher(identity: identity)
_ = try retry.accept(hello, pinned: phone.peer)
expectFailure { try retry.open(reply) }
let replacement = LoopLinkCipher(identity: identity)
expectFailure { try replacement.accept(hello, pinned: Data(repeating: 0, count: 65)) }
let checkExpiry = LoopLinkCipher(identity: identity, challenge: challenge)
_ = try checkExpiry.accept(hello, pinned: nil)
do {
    _ = try LoopLinkFrame.decode(reply, using: checkExpiry)
    fatalError("过期消息不应进入设备会话")
} catch LoopLinkError.expired {}

// 手机方向样本校验收发密钥分离和首帧序号。
let watch = try P256.KeyAgreement.PublicKey(x963Representation: Data(hello.suffix(65)))
let secret = try identity.sharedSecretFromKeyAgreement(with: watch)
let outboundKey = secret.x963DerivedSymmetricKey(using: SHA256.self,
    sharedInfo: Data("LoopLink/1/phone".utf8) + phone.hello + hello, outputByteCount: 32)
let fixture = Data(base64Encoded: "Ag4f9Q0dUBoX9N/IFaTLWwaGX+0zZOaQ3tD/IjAso/aSiEnA")!
let sealed = try phone.seal(Data("interop".utf8))
for bytes in [fixture, sealed] {
    let box = try AES.GCM.SealedBox(combined: Data(bytes.dropFirst()))
    let value = try AES.GCM.open(box, using: outboundKey, authenticating: Data(repeating: 0, count: 8))
    precondition(value == Data("interop".utf8))
}
let token = String(repeating: "x", count: 32)
let qr = try LoopLinkPairing(link: "loopserver://example.invalid:9443/base/#token=" + token, token: "")
let manual = try LoopLinkPairing(link: "https://example.invalid:9443/base", token: token)
precondition(qr.endpoint == manual.endpoint && qr.token == manual.token)
precondition(qr.endpoint.absoluteString == "wss://example.invalid:9443/base/v1/sim/ws/bridge/phone")
for bad in ["http://example.invalid", "https://abc@example.invalid", "wss://example.invalid/?token=x",
            "loopserver://example.invalid#token=ambiguous"] {
    expectFailure { try LoopLinkPairing(link: bad, token: token) }
}
print("LoopLink JVM ↔ CryptoKit and pairing checks passed")
try testDeviceSession()
try testResumeAndHousekeeping()
testRemoteRefresh()
