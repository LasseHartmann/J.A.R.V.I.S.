import CoreImage
import CoreImage.CIFilterBuiltins
import Darwin
import Foundation
import Network
import UIKit

/// Enumerates active LAN IPv4 and Tailscale/VPN (100.64.0.0/10) IPv4 addresses via POSIX `getifaddrs`.
enum LocalNetworkAddresses {
    struct Result: Equatable, Sendable {
        let lanIp: String?
        let vpnIp: String?
        let lanIps: [String]
        let vpnIps: [String]
    }

    static func isTailscaleCgnatIPv4(_ ip: String) -> Bool {
        let parts = ip.split(separator: ".").compactMap { Int($0) }
        guard parts.count == 4 else { return false }
        return parts[0] == 100 && parts[1] >= 64 && parts[1] <= 127
    }

    static func isLoopbackOrLinkLocal(_ ip: String) -> Bool {
        ip.hasPrefix("127.") || ip.hasPrefix("169.254.") || ip == "0.0.0.0"
    }

    static func detect() -> Result {
        var ifaddr: UnsafeMutablePointer<ifaddrs>? = nil
        guard getifaddrs(&ifaddr) == 0, let firstAddr = ifaddr else {
            return Result(lanIp: nil, vpnIp: nil, lanIps: [], vpnIps: [])
        }
        defer { freeifaddrs(ifaddr) }

        var preferredLan: [String] = []
        var otherLan: [String] = []
        var tailscaleVpn: [String] = []
        var otherVpn: [String] = []

        var ptr: UnsafeMutablePointer<ifaddrs>? = firstAddr
        while let current = ptr {
            let interface = current.pointee
            ptr = interface.ifa_next

            let flags = Int32(interface.ifa_flags)
            guard (flags & IFF_UP) != 0,
                  (flags & IFF_RUNNING) != 0,
                  (flags & IFF_LOOPBACK) == 0,
                  let addr = interface.ifa_addr,
                  addr.pointee.sa_family == UInt8(AF_INET) else {
                continue
            }

            var hostBuf = [CChar](repeating: 0, count: Int(NI_MAXHOST))
            let res = getnameinfo(
                addr,
                socklen_t(addr.pointee.sa_len),
                &hostBuf,
                socklen_t(hostBuf.count),
                nil,
                0,
                NI_NUMERICHOST
            )
            guard res == 0 else { continue }
            let ip = String(cString: hostBuf).trimmingCharacters(in: .whitespacesAndNewlines)
            guard !ip.isEmpty, !isLoopbackOrLinkLocal(ip) else { continue }

            let name = interface.ifa_name.map { String(cString: $0) } ?? ""
            if isTailscaleCgnatIPv4(ip) {
                if !tailscaleVpn.contains(ip) { tailscaleVpn.append(ip) }
            } else if name.hasPrefix("utun") || name.hasPrefix("ipsec") || name.hasPrefix("ppp") {
                if !otherVpn.contains(ip) { otherVpn.append(ip) }
            } else if name == "en0" || name == "en1" || name == "en2" {
                if !preferredLan.contains(ip) { preferredLan.append(ip) }
            } else if !name.hasPrefix("pdp_ip") && !name.hasPrefix("awdl") && !name.hasPrefix("llw") {
                if !otherLan.contains(ip) { otherLan.append(ip) }
            }
        }

        let allLan = preferredLan + otherLan
        let allVpn = tailscaleVpn + otherVpn
        return Result(
            lanIp: allLan.first,
            vpnIp: allVpn.first,
            lanIps: allLan,
            vpnIps: allVpn
        )
    }
}

/// 100% Native CoreImage QR code generator (zero external dependencies).
enum MeshQrGenerator {
    static func generate(from text: String, scale: CGFloat = 10.0) -> UIImage? {
        guard !text.isEmpty else { return nil }
        let filter = CIFilter.qrCodeGenerator()
        filter.message = Data(text.utf8)
        filter.correctionLevel = "M"
        guard let outputImage = filter.outputImage else { return nil }
        let transform = CGAffineTransform(scaleX: scale, y: scale)
        let scaled = outputImage.transformed(by: transform)
        let context = CIContext()
        guard let cgImage = context.createCGImage(scaled, from: scaled.extent) else { return nil }
        return UIImage(cgImage: cgImage)
    }
}

struct MeshQrSessionInfo: Sendable {
    let uri: String
    let port: UInt16
    let lanIp: String
    let vpnIp: String
    let meshId: String
}

/// Lightweight pure-Apple `Network.NWListener` on-demand HTTP/1.1 bootstrap server.
/// Active ONLY while the "Add Device (Show QR)" sheet is open on iPad/iPhone.
/// Answers `POST /pair/bootstrap` with AES-256-GCM encrypted `pc_bootstrap` containing
/// `mesh_id`, `mesh_secret`, `mesh_token`, all global settings, and full `sync_snapshot`.
final class OnDemandBootstrapHost: @unchecked Sendable {
    private let keychain: KeychainStore
    private let store: JarvisStore
    private let queue = DispatchQueue(label: "com.jarvis.mesh.bootstrap.host", qos: .userInitiated)
    private let lock = NSLock()

    private var listener: NWListener?
    private var connections: [ObjectIdentifier: NWConnection] = [:]
    private var activeMeshId: String = ""
    private var activeMeshSecret: String = ""
    private var activeMeshToken: String = ""
    private var activeEphemeralKey: String = ""
    private var activePlatform: String = "ios"

    var onReady: ((MeshQrSessionInfo, UIImage?) -> Void)?
    var onError: ((String) -> Void)?
    var onPeerPaired: ((String, [String]) -> Void)?

    init(keychain: KeychainStore, store: JarvisStore) {
        self.keychain = keychain
        self.store = store
    }

    func start(selfPlatform: String, preferredPort: UInt16? = nil) {
        stop()

        let creds = keychain.ensureMeshCredentials()
        let ek = CryptoBootstrap.generateEphemeralKeyBase64Url()
        let settings = keychain.loadSettings()

        // Ensure encrypted global config is fresh in CRDT store before any peer joins.
        let nowMs = Int64(Date().timeIntervalSince1970 * 1000.0)
        if store.getGlobalConfig() == nil || settings.meshGlobalConfigUpdatedAtMs == 0 {
            if let encGc = try? CryptoBootstrap.encryptGlobalConfig(
                meshSecret: creds.meshSecret,
                settings: settings,
                keychain: keychain,
                updatedAtMs: max(nowMs, settings.meshGlobalConfigUpdatedAtMs + 1)
            ) {
                store.setGlobalConfig(encGc, notify: false)
                _ = keychain.updateSettings { $0.meshGlobalConfigUpdatedAtMs = encGc.updatedAtMs }
            }
        }

        withLock {
            activeMeshId = creds.meshId
            activeMeshSecret = creds.meshSecret
            activeMeshToken = creds.meshToken
            activeEphemeralKey = ek
            activePlatform = selfPlatform
        }

        let nwPort: NWEndpoint.Port
        if let p = preferredPort, let explicit = NWEndpoint.Port(rawValue: p) {
            nwPort = explicit
        } else {
            nwPort = .any
        }

        do {
            let params = NWParameters.tcp
            params.allowLocalEndpointReuse = true
            let nwListener = try NWListener(using: params, on: nwPort)
            withLock { listener = nwListener }

            nwListener.stateUpdateHandler = { [weak self] state in
                guard let self else { return }
                switch state {
                case .ready:
                    let boundPort = nwListener.port?.rawValue ?? 8766
                    self.emitReadyInfo(port: boundPort)
                case .failed(let err):
                    let msg = "Could not start local pairing server: \(err.localizedDescription)"
                    DispatchQueue.main.async { [weak self] in
                        self?.onError?(msg)
                    }
                default:
                    break
                }
            }

            nwListener.newConnectionHandler = { [weak self] conn in
                self?.acceptConnection(conn)
            }

            nwListener.start(queue: queue)
        } catch {
            let msg = "Failed to bind pairing host: \(error.localizedDescription)"
            DispatchQueue.main.async { [weak self] in
                self?.onError?(msg)
            }
        }
    }

    func stop() {
        let (oldListener, oldConns): (NWListener?, [NWConnection]) = withLock {
            let l = listener
            listener = nil
            let c = Array(connections.values)
            connections.removeAll()
            return (l, c)
        }
        oldListener?.cancel()
        for c in oldConns {
            c.cancel()
        }
    }

    private func emitReadyInfo(port: UInt16) {
        let addrs = LocalNetworkAddresses.detect()
        let hostIp = addrs.lanIp ?? addrs.vpnIp ?? "127.0.0.1"
        let vpnIp = addrs.vpnIp ?? ""
        let settings = keychain.loadSettings()
        let (meshId, tok, ek, plat) = withLock {
            (activeMeshId, activeMeshToken, activeEphemeralKey, activePlatform)
        }

        let uri = CryptoBootstrap.buildMeshPairingUri(
            host: hostIp,
            vpnHost: vpnIp,
            port: Int(port),
            mdnsHost: "",
            token: tok,
            ephemeralKeyB64: ek,
            meshId: meshId,
            hostDeviceId: settings.deviceId,
            hostDisplayName: settings.deviceName,
            hostDeviceType: settings.deviceType,
            hostPlatform: plat
        )
        let qr = MeshQrGenerator.generate(from: uri, scale: 10.0)
        let info = MeshQrSessionInfo(
            uri: uri,
            port: port,
            lanIp: addrs.lanIp ?? "",
            vpnIp: vpnIp,
            meshId: meshId
        )
        DispatchQueue.main.async { [weak self] in
            self?.onReady?(info, qr)
        }
    }

    private func acceptConnection(_ conn: NWConnection) {
        let key = ObjectIdentifier(conn)
        withLock { connections[key] = conn }
        conn.stateUpdateHandler = { [weak self] state in
            if case .failed = state {
                self?.closeConnection(conn)
            } else if case .cancelled = state {
                self?.removeConnection(key)
            }
        }
        conn.start(queue: queue)
        readHttpRequest(on: conn, buffer: Data())
    }

    private func closeConnection(_ conn: NWConnection) {
        let key = ObjectIdentifier(conn)
        removeConnection(key)
        conn.cancel()
    }

    private func removeConnection(_ key: ObjectIdentifier) {
        withLock { _ = connections.removeValue(forKey: key) }
    }

    private func readHttpRequest(on conn: NWConnection, buffer: Data) {
        conn.receive(minimumIncompleteLength: 1, maximumLength: 65_536) { [weak self] data, _, isComplete, error in
            guard let self else { return }
            if error != nil {
                self.closeConnection(conn)
                return
            }
            var acc = buffer
            if let chunk = data, !chunk.isEmpty {
                acc.append(chunk)
            }
            if acc.count > 4 * 1024 * 1024 {
                self.sendHttpResponse(on: conn, status: "413 Payload Too Large", json: ["ok": false, "error": "Payload too large"])
                return
            }

            let sep = Data("\r\n\r\n".utf8)
            if let headerRange = acc.range(of: sep) {
                let headerData = acc[..<headerRange.lowerBound]
                let bodyStart = headerRange.upperBound
                let headerText = String(data: headerData, encoding: .utf8) ?? ""
                let parsedHeaders = Self.parseHttpHeader(headerText)
                let expectedLen = parsedHeaders.contentLength
                let bodyData = acc[bodyStart...]

                if bodyData.count >= expectedLen {
                    let exactBody = Data(bodyData.prefix(expectedLen))
                    self.handleHttpRequest(
                        on: conn,
                        method: parsedHeaders.method,
                        path: parsedHeaders.path,
                        headers: parsedHeaders.headers,
                        body: exactBody
                    )
                    return
                }
            }

            if isComplete {
                self.sendHttpResponse(on: conn, status: "400 Bad Request", json: ["ok": false, "error": "Incomplete HTTP request"])
            } else {
                self.readHttpRequest(on: conn, buffer: acc)
            }
        }
    }

    private struct ParsedHttpHead {
        let method: String
        let path: String
        let headers: [String: String]
        let contentLength: Int
    }

    private static func parseHttpHeader(_ raw: String) -> ParsedHttpHead {
        let lines = raw.components(separatedBy: "\r\n")
        let reqParts = (lines.first ?? "").split(separator: " ").map(String.init)
        let method = reqParts.first?.uppercased() ?? "GET"
        let fullPath = reqParts.count >= 2 ? reqParts[1] : "/"
        let pathOnly = fullPath.split(separator: "?").first.map(String.init) ?? "/"

        var headers: [String: String] = [:]
        for line in lines.dropFirst() {
            if let colon = line.firstIndex(of: ":") {
                let k = line[..<colon].trimmingCharacters(in: .whitespaces).lowercased()
                let v = line[line.index(after: colon)...].trimmingCharacters(in: .whitespaces)
                headers[k] = v
            }
        }
        let len = Int(headers["content-length"] ?? "0") ?? 0
        return ParsedHttpHead(method: method, path: pathOnly, headers: headers, contentLength: max(0, len))
    }

    private func handleHttpRequest(
        on conn: NWConnection,
        method: String,
        path: String,
        headers: [String: String],
        body: Data
    ) {
        let (meshId, meshSecret, meshToken, ek, plat) = withLock {
            (activeMeshId, activeMeshSecret, activeMeshToken, activeEphemeralKey, activePlatform)
        }

        if method == "GET" && path == "/health" {
            let s = keychain.loadSettings()
            sendHttpResponse(on: conn, status: "200 OK", json: [
                "ok": true,
                "mesh_id": meshId,
                "device_id": s.deviceId,
                "display_name": s.deviceName,
                "platform": plat
            ])
            return
        }

        guard method == "POST" && path == "/pair/bootstrap" else {
            sendHttpResponse(on: conn, status: "404 Not Found", json: ["ok": false, "error": "Not found"])
            return
        }

        let authHeader = headers["authorization"] ?? ""
        guard authHeader == "Bearer \(meshToken)" else {
            sendHttpResponse(on: conn, status: "401 Unauthorized", json: ["ok": false, "error": "Invalid pairing token"])
            return
        }

        guard let reqJson = try? JSONSerialization.jsonObject(with: body) as? [String: Any],
              let iv = reqJson["iv"] as? String,
              let ct = reqJson["ciphertext"] as? String,
              let joinerBundle = try? CryptoBootstrap.decryptBundle(
                  ephemeralKeyUrlSafeB64: ek,
                  ivB64: iv,
                  ciphertextB64: ct
              ) else {
            sendHttpResponse(on: conn, status: "400 Bad Request", json: ["ok": false, "error": "Invalid encrypted bootstrap payload"])
            return
        }

        let (joinerName, discoveredPeerUrls) = adoptJoinerBundle(joinerBundle)

        // Ensure global config is encrypted and present in store before snapshotting
        let s = keychain.loadSettings()
        let nowMs = Int64(Date().timeIntervalSince1970 * 1000.0)
        if let encGc = try? CryptoBootstrap.encryptGlobalConfig(
            meshSecret: meshSecret,
            settings: s,
            keychain: keychain,
            updatedAtMs: max(nowMs, s.meshGlobalConfigUpdatedAtMs)
        ) {
            store.setGlobalConfig(encGc, notify: false)
            _ = keychain.updateSettings { $0.meshGlobalConfigUpdatedAtMs = encGc.updatedAtMs }
        }

        var responseBundle = CryptoBootstrap.buildGlobalConfigPlaintext(settings: keychain.loadSettings(), keychain: keychain)
        responseBundle["mesh_id"] = meshId
        responseBundle["mesh_secret"] = meshSecret
        responseBundle["mesh_token"] = meshToken
        responseBundle["device_id"] = s.deviceId
        responseBundle["device_name"] = s.deviceName
        responseBundle["device_type"] = s.deviceType.rawValue
        responseBundle["platform"] = plat
        responseBundle["sync_snapshot"] = store.exportSyncSnapshot()

        do {
            let encryptedReply = try CryptoBootstrap.encryptBundle(ephemeralKeyUrlSafeB64: ek, payload: responseBundle)
            sendHttpResponse(on: conn, status: "200 OK", json: [
                "ok": true,
                "mesh_id": meshId,
                "pc_bootstrap": [
                    "iv": encryptedReply.iv,
                    "ciphertext": encryptedReply.ciphertext
                ]
            ])
            DispatchQueue.main.async { [weak self] in
                self?.onPeerPaired?(joinerName, discoveredPeerUrls)
            }
        } catch {
            sendHttpResponse(on: conn, status: "500 Internal Server Error", json: ["ok": false, "error": error.localizedDescription])
        }
    }

    private func adoptJoinerBundle(_ joinerBundle: [String: Any]) -> (String, [String]) {
        let nowMs = Int64(Date().timeIntervalSince1970 * 1000.0)
        let selfId = keychain.loadSettings().deviceId

        // Adopt missing API keys if our device didn't have them yet
        if keychain.getSecret(.geminiApiKey).isEmpty,
           let k = joinerBundle["gemini_api_key"] as? String, !k.isEmpty {
            keychain.setSecret(.geminiApiKey, value: k)
        }
        if keychain.getSecret(.openAiApiKey).isEmpty,
           let k = joinerBundle["open_ai_api_key"] as? String, !k.isEmpty {
            keychain.setSecret(.openAiApiKey, value: k)
        }
        if keychain.getSecret(.homeAssistantToken).isEmpty,
           let k = joinerBundle["home_assistant_token"] as? String, !k.isEmpty {
            keychain.setSecret(.homeAssistantToken, value: k)
        }
        if keychain.getSecret(.alexaVoiceMonkeyToken).isEmpty,
           let k = joinerBundle["alexa_voice_monkey_token"] as? String, !k.isEmpty {
            keychain.setSecret(.alexaVoiceMonkeyToken, value: k)
        }
        if keychain.getSecret(.googleClientSecret).isEmpty,
           let k = joinerBundle["google_client_secret"] as? String, !k.isEmpty {
            keychain.setSecret(.googleClientSecret, value: k)
        }
        if keychain.getSecret(.googleRefreshToken).isEmpty,
           let k = joinerBundle["google_refresh_token"] as? String, !k.isEmpty {
            keychain.setSecret(.googleRefreshToken, value: k)
        }
        if keychain.getSecret(.spotifyRefreshToken).isEmpty,
           let k = joinerBundle["spotify_refresh_token"] as? String, !k.isEmpty {
            keychain.setSecret(.spotifyRefreshToken, value: k)
        }
        _ = keychain.updateSettings { cfg in
            if cfg.googleClientId.isEmpty, let v = joinerBundle["google_client_id"] as? String, !v.isEmpty {
                cfg.googleClientId = v
            }
            if cfg.googleAccountEmail.isEmpty, let v = joinerBundle["google_account_email"] as? String, !v.isEmpty {
                cfg.googleAccountEmail = v
            }
            if cfg.spotifyClientId.isEmpty, let v = joinerBundle["spotify_client_id"] as? String, !v.isEmpty {
                cfg.spotifyClientId = v
            }
            if cfg.spotifyAccountName.isEmpty, let v = joinerBundle["spotify_account_name"] as? String, !v.isEmpty {
                cfg.spotifyAccountName = v
            }
            if cfg.spotifyProductTier.isEmpty, let v = joinerBundle["spotify_product_tier"] as? String, !v.isEmpty {
                cfg.spotifyProductTier = v
            }
        }

        // Merge incoming CRDT snapshot
        if let snap = joinerBundle["sync_snapshot"] as? [String: Any] {
            _ = store.mergeSyncSnapshotDetailed(snap, selfDeviceId: selfId)
        }

        // Upsert joiner device record if provided directly in bootstrap bundle
        let joinerId = ((joinerBundle["device_id"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        let joinerName = ((joinerBundle["device_name"] as? String) ?? "Mesh Device").trimmingCharacters(in: .whitespacesAndNewlines)
        var lanUrls = (joinerBundle["lan_urls"] as? [String]) ?? []
        var vpnUrls = (joinerBundle["vpn_urls"] as? [String]) ?? []
        if !joinerId.isEmpty && joinerId != selfId {
            let existing = store.getMeshDevice(joinerId)
            if lanUrls.isEmpty, let existingLan = existing?.lanUrls { lanUrls = existingLan }
            if vpnUrls.isEmpty, let existingVpn = existing?.vpnUrls { vpnUrls = existingVpn }
            let joinerType = DeviceType.fromWire((joinerBundle["device_type"] as? String) ?? "other")
            let joinerPlat = ((joinerBundle["platform"] as? String) ?? "unknown").lowercased()
            let caps = (joinerBundle["capabilities"] as? [String]) ?? existing?.capabilities ?? []
            if existing == nil {
                let rec = MeshDeviceRecord(
                    deviceId: joinerId,
                    displayName: joinerName.isEmpty ? joinerId : joinerName,
                    deviceType: joinerType,
                    platform: joinerPlat,
                    capabilities: caps,
                    lanUrls: lanUrls,
                    vpnUrls: vpnUrls,
                    online: true,
                    appVersion: (joinerBundle["app_version"] as? String) ?? "6.10.0",
                    lastSeenMs: nowMs,
                    updatedAtMs: nowMs,
                    revoked: false
                )
                _ = store.upsertMeshDevice(rec, notify: false)
            } else {
                store.updateMeshDeviceRuntimeStatus(
                    deviceId: joinerId,
                    online: true,
                    lastSeenMs: nowMs,
                    lanUrls: lanUrls,
                    vpnUrls: vpnUrls,
                    capabilities: caps
                )
            }
        }
        return (joinerName.isEmpty ? "New Device" : joinerName, lanUrls + vpnUrls)
    }

    private func sendHttpResponse(on conn: NWConnection, status: String, json: [String: Any]) {
        let bodyData = (try? JSONSerialization.data(withJSONObject: json)) ?? Data("{}".utf8)
        let header = "HTTP/1.1 \(status)\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: \(bodyData.count)\r\nConnection: close\r\n\r\n"
        var packet = Data(header.utf8)
        packet.append(bodyData)
        conn.send(content: packet, completion: .contentProcessed { [weak self] _ in
            self?.closeConnection(conn)
        })
    }

    private func withLock<T>(_ body: () -> T) -> T {
        lock.lock()
        defer { lock.unlock() }
        return body()
    }
}
