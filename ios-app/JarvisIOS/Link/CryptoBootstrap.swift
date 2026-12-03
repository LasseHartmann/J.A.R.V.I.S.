import CryptoKit
import Foundation

struct ParsedPairingQR: Equatable, Sendable {
    let host: String
    let port: Int
    let mdnsHost: String
    let token: String
    let ephemeralKeyB64: String
    let pcId: String

    var baseUrl: String { "http://\(host):\(port)" }
}

/// Wire-compatible 1-Scan QR URI parser & AES-256-GCM bootstrap encryptor
/// matching J.A.R.V.I.S. for Windows (phone_hub.py) and Android (JarvisPcLinkClient.kt).
enum CryptoBootstrap {
    static func parsePairingUri(_ raw: String) -> ParsedPairingQR? {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard trimmed.hasPrefix("jarvis-pair://"),
              let comps = URLComponents(string: trimmed) else {
            return nil
        }
        let items = comps.queryItems ?? []
        func param(_ name: String) -> String {
            items.first(where: { $0.name == name })?.value?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        }
        let host = param("host")
        let tok = param("tok")
        guard !host.isEmpty, !tok.isEmpty else { return nil }
        let port = Int(param("port")) ?? 8765
        return ParsedPairingQR(
            host: host,
            port: port,
            mdnsHost: param("mdns"),
            token: tok,
            ephemeralKeyB64: param("ek"),
            pcId: param("id")
        )
    }

    static func encryptBundle(ephemeralKeyUrlSafeB64: String, payload: [String: Any]) throws -> (iv: String, ciphertext: String) {
        guard let keyData = decodeBase64Url(ephemeralKeyUrlSafeB64), keyData.count == 32 else {
            throw NSError(domain: "JarvisCrypto", code: 1, userInfo: [NSLocalizedDescriptionKey: "Invalid ephemeral AES-256 key."])
        }
        let plain = try JSONSerialization.data(withJSONObject: payload, options: [])
        let symKey = SymmetricKey(data: keyData)
        let nonce = AES.GCM.Nonce()
        let sealed = try AES.GCM.seal(plain, using: symKey, nonce: nonce)
        var combinedCipherAndTag = Data(sealed.ciphertext)
        combinedCipherAndTag.append(sealed.tag)
        let ivStr = encodeBase64Url(Data(nonce))
        let ctStr = encodeBase64Url(combinedCipherAndTag)
        return (ivStr, ctStr)
    }

    static func decryptBundle(ephemeralKeyUrlSafeB64: String, ivB64: String, ciphertextB64: String) throws -> [String: Any] {
        guard let keyData = decodeBase64Url(ephemeralKeyUrlSafeB64), keyData.count == 32,
              let ivData = decodeBase64Url(ivB64),
              let ctAndTag = decodeBase64Url(ciphertextB64), ctAndTag.count > 16 else {
            throw NSError(domain: "JarvisCrypto", code: 2, userInfo: [NSLocalizedDescriptionKey: "Malformed encrypted bundle."])
        }
        let ct = ctAndTag.prefix(ctAndTag.count - 16)
        let tag = ctAndTag.suffix(16)
        let box = try AES.GCM.SealedBox(nonce: AES.GCM.Nonce(data: ivData), ciphertext: ct, tag: tag)
        let plain = try AES.GCM.open(box, using: SymmetricKey(data: keyData))
        return (try JSONSerialization.jsonObject(with: plain) as? [String: Any]) ?? [:]
    }

    static func encodeBase64Url(_ data: Data) -> String {
        data.base64EncodedString()
            .replacingOccurrences(of: "+", with: "-")
            .replacingOccurrences(of: "/", with: "_")
            .replacingOccurrences(of: "=", with: "")
    }

    static func decodeBase64Url(_ str: String) -> Data? {
        var s = str.replacingOccurrences(of: "-", with: "+").replacingOccurrences(of: "_", with: "/")
        let rem = s.count % 4
        if rem > 0 { s += String(repeating: "=", count: 4 - rem) }
        return Data(base64Encoded: s)
    }

    static func sanitizeFilename(_ raw: String) -> String {
        let lastSlash = raw.split(whereSeparator: { $0 == "/" || $0 == "\\" }).last.map(String.init) ?? ""
        let trimmed = lastSlash.trimmingCharacters(in: .whitespacesAndNewlines)
        let allowed = CharacterSet.alphanumerics.union(CharacterSet(charactersIn: "._-"))
        let cleaned = String(trimmed.unicodeScalars.map { allowed.contains($0) ? Character($0) : "_" })
        let nonEmpty = cleaned.isEmpty ? "jarvis_beam.bin" : cleaned
        return String(nonEmpty.prefix(120))
    }
}
