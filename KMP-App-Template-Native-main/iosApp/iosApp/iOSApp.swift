import SwiftUI
import Shared
import SRP
import CryptoKit

/// Swift-SRP handles the exchange. Evidence uses Bouncy Castle's fixed-width SRP-6a wire format.
private final class AppleSrp: ManualSrp {
    private let config = SRPConfiguration<SHA256>(.N3072)
    private var credentials: (String, String, [UInt8], SRPKeyPair)?
    private var expected: [UInt8]?

    private func hex(_ bytes: [UInt8]) -> String {
        bytes.map { String(format: "%02x", $0) }.joined()
    }

    func start(identity: String, code: String, salt: String) -> String {
        guard let saltKey = SRPKey(hex: salt, padding: 32) else { return "" }
        let keys = SRPClient(configuration: config).generateKeys()
        credentials = (identity, code, saltKey.bytes, keys)
        return hex(keys.public.bytes)
    }

    func answer(serverKey: String) -> String {
        defer { credentials = nil }
        guard let (name, password, salt, keys) = credentials,
              let b = SRPKey(hex: serverKey, padding: 384), b.number < config.N,
              let secret = try? SRPClient(configuration: config).calculateSharedSecret(
                username: name, password: password, salt: salt, clientKeys: keys, serverPublicKey: b)
        else { return "" }
        let a = keys.public.bytes
        let m1 = Array(SHA256.hash(data: a + b.bytes + secret.bytes))
        let padded = [UInt8](repeating: 0, count: 384 - m1.count) + m1
        expected = Array(SHA256.hash(data: a + padded + secret.bytes))
        return hex(m1)
    }

    func verify(serverProof: String) -> Bool {
        defer { expected = nil }
        guard let expected, let proof = SRPKey(hex: serverProof, padding: 32) else { return false }
        return zip(expected, proof.bytes).reduce(UInt8(0)) { $0 | ($1.0 ^ $1.1) } == 0
    }
}

@main
struct iOSApp: App {
    init() {
        ApplePairing.shared.factory = { AppleSrp() }
        KoinKt.doInitKoin()
    }
    
    var body: some Scene {
        WindowGroup {
            ListView()            
        }
    }
}
