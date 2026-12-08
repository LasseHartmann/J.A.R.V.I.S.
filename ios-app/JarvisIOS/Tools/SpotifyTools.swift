import Foundation
import UIKit

// MARK: - Spotify API Error & Actor Client

enum SpotifyApiError: LocalizedError, Sendable {
    case notConnected
    case invalidUrl
    case apiError(Int, String)

    var errorDescription: String? {
        switch self {
        case .notConnected:
            return "Spotify is not connected. Connect your Spotify account in Settings -> Spotify."
        case .invalidUrl:
            return "Malformed Spotify API request URL."
        case .apiError(let code, let message):
            return "Spotify API error (\(code)): \(message)"
        }
    }
}

/// Swift 6 `actor`-isolated Spotify Web API client with PKCE refresh-token rotation persistence,
/// in-memory access-token caching, automatic single-retry on HTTP 401, and `403 PREMIUM_REQUIRED` fallback.
actor SpotifyClient {
    static let shared = SpotifyClient()
    static let apiBase = "https://api.spotify.com/v1"

    private var cachedAccessToken: String = ""
    private var tokenExpiresAt: Date = .distantPast
    private var cachedFingerprint: String = ""

    func invalidateToken() {
        cachedAccessToken = ""
        tokenExpiresAt = .distantPast
        cachedFingerprint = ""
    }

    func primeAccessToken(_ token: String, expiresIn: Int, clientId: String, refreshToken: String) {
        let cleanToken = token.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !cleanToken.isEmpty else { return }
        cachedAccessToken = cleanToken
        tokenExpiresAt = Date().addingTimeInterval(TimeInterval(max(60, expiresIn)))
        cachedFingerprint = "\(clientId.trimmingCharacters(in: .whitespacesAndNewlines))|\(refreshToken.trimmingCharacters(in: .whitespacesAndNewlines))"
    }

    func validAccessToken(keychain: KeychainStore, settings: JarvisSettings) async throws -> String {
        let clientId = settings.spotifyClientId.trimmingCharacters(in: .whitespacesAndNewlines)
        let refreshToken = keychain.getSecret(.spotifyRefreshToken).trimmingCharacters(in: .whitespacesAndNewlines)
        guard !clientId.isEmpty, !refreshToken.isEmpty else {
            throw SpotifyApiError.notConnected
        }

        let fp = "\(clientId)|\(refreshToken)"
        if fp == cachedFingerprint,
           !cachedAccessToken.isEmpty,
           Date().addingTimeInterval(60) < tokenExpiresAt {
            return cachedAccessToken
        }

        let refreshed = try await OAuthManager.refreshSpotifyAccessToken(
            clientId: clientId,
            refreshToken: refreshToken
        )
        // Spotify PKCE refresh frequently rotates refresh_token — always persist it back to Keychain!
        if let rotated = refreshed.refreshToken, !rotated.isEmpty, rotated != refreshToken {
            keychain.setSecret(.spotifyRefreshToken, value: rotated)
            cachedFingerprint = "\(clientId)|\(rotated)"
        } else {
            cachedFingerprint = fp
        }
        cachedAccessToken = refreshed.accessToken
        tokenExpiresAt = Date().addingTimeInterval(TimeInterval(refreshed.expiresIn))
        return refreshed.accessToken
    }

    func send(
        method: String,
        urlString: String,
        body: Data? = nil,
        contentType: String? = "application/json",
        keychain: KeychainStore,
        settings: JarvisSettings
    ) async throws -> HttpApiResponse {
        guard let url = URL(string: urlString) else {
            throw SpotifyApiError.invalidUrl
        }
        var token = try await validAccessToken(keychain: keychain, settings: settings)
        let first = try await perform(method: method, url: url, token: token, body: body, contentType: contentType)
        if first.status == 401 {
            invalidateToken()
            token = try await validAccessToken(keychain: keychain, settings: settings)
            return try await perform(method: method, url: url, token: token, body: body, contentType: contentType)
        }
        return first
    }

    private func perform(
        method: String,
        url: URL,
        token: String,
        body: Data?,
        contentType: String?
    ) async throws -> HttpApiResponse {
        var req = URLRequest(url: url)
        req.httpMethod = method
        req.timeoutInterval = 20
        req.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
        if let contentType, body != nil {
            req.setValue(contentType, forHTTPHeaderField: "Content-Type")
        }
        req.httpBody = body

        let (data, resp) = try await URLSession.shared.data(for: req)
        let status = (resp as? HTTPURLResponse)?.statusCode ?? 0
        return HttpApiResponse(status: status, data: data)
    }

    // MARK: - Static Error Detection & Deep-Link Fallback Helpers

    static func isPremiumRequired(_ resp: HttpApiResponse) -> Bool {
        guard resp.status == 403 else { return false }
        let info = resp.spotifyErrorInfo()
        return info.reason.uppercased().contains("PREMIUM_REQUIRED")
            || info.message.lowercased().contains("premium")
    }

    static func isNoActiveDevice(_ resp: HttpApiResponse) -> Bool {
        guard resp.status == 404 else { return false }
        let info = resp.spotifyErrorInfo()
        return info.reason.uppercased().contains("NO_ACTIVE_DEVICE")
            || info.message.lowercased().contains("no active device")
    }

    static func resolveFallbackUrls(uri: String?, query: String?) -> (native: URL?, web: URL?) {
        let cleanUri = (uri ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        if cleanUri.hasPrefix("spotify:") {
            let parts = cleanUri.split(separator: ":").map(String.init)
            if parts.count >= 3 {
                let kind = parts[1]
                let itemId = parts[2]
                return (
                    native: URL(string: cleanUri),
                    web: URL(string: "https://open.spotify.com/\(kind)/\(itemId)")
                )
            }
            return (native: URL(string: cleanUri), web: URL(string: "https://open.spotify.com/"))
        }
        let cleanQuery = (query ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        if !cleanQuery.isEmpty {
            let encoded = GoogleToolsHelper.urlQueryEncode(cleanQuery)
            return (
                native: URL(string: "spotify:search:\(encoded)"),
                web: URL(string: "https://open.spotify.com/search/\(encoded)")
            )
        }
        return (native: URL(string: "spotify:"), web: URL(string: "https://open.spotify.com/"))
    }

    @MainActor
    static func openSpotifyFallback(uri: String?, query: String?, reasonNote: String) async -> String {
        let urls = resolveFallbackUrls(uri: uri, query: query)
        if let native = urls.native, UIApplication.shared.canOpenURL(native) {
            _ = await UIApplication.shared.open(native)
            return "\(reasonNote) Opened directly in the Spotify app."
        }
        if let web = urls.web {
            _ = await UIApplication.shared.open(web)
            return "\(reasonNote) Opened in Spotify Web Player."
        }
        return reasonNote
    }

    static func extractTrackId(_ raw: String) -> String {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return "" }
        if trimmed.hasPrefix("spotify:track:") {
            return String(trimmed.dropFirst("spotify:track:".count))
        }
        if let range = trimmed.range(of: "open.spotify.com/track/") {
            let rest = String(trimmed[range.upperBound...])
            return rest.split(separator: "?").first.map(String.init) ?? rest
        }
        return trimmed
    }

    static func normalizeTrackUri(_ raw: String) -> String {
        let id = extractTrackId(raw)
        return id.isEmpty ? "" : "spotify:track:\(id)"
    }

    static func formatDurationMs(_ ms: Int) -> String {
        let totalSec = max(0, ms / 1000)
        let mins = totalSec / 60
        let secs = totalSec % 60
        return String(format: "%d:%02d", mins, secs)
    }
}

// MARK: - 1. spotify_control

struct SpotifyControlTool: JarvisTool {
    let spec = ToolSpec(
        name: "spotify_control",
        description: "Controls Spotify playback and Spotify Connect devices: now playing, play/resume, pause, next, previous, seek, volume, shuffle, repeat, add to queue, list Connect devices, or transfer playback.",
        riskLevel: .safe,
        params: [
            ToolParamSpec("action", "string", "Playback or Connect action.", required: true, enumValues: ["now_playing", "play", "pause", "next", "previous", "seek", "volume", "shuffle", "repeat", "queue", "devices", "transfer"]),
            ToolParamSpec("query", "string", "Song, artist, album, or playlist query to play or queue."),
            ToolParamSpec("uri", "string", "Explicit Spotify URI (e.g. 'spotify:track:...', 'spotify:playlist:...', 'spotify:album:...')."),
            ToolParamSpec("device_id", "string", "Target Spotify Connect device ID."),
            ToolParamSpec("device_name", "string", "Target Spotify Connect device name (matched automatically against active devices)."),
            ToolParamSpec("volume_percent", "integer", "Playback volume 0-100 for action='volume'."),
            ToolParamSpec("position_ms", "integer", "Seek position in milliseconds for action='seek'."),
            ToolParamSpec("shuffle_state", "boolean", "Shuffle on/off for action='shuffle'."),
            ToolParamSpec("repeat_state", "string", "Repeat mode for action='repeat'.", enumValues: ["off", "track", "context"])
        ]
    )

    func execute(args: [String: Any], ctx: ToolRuntimeContext) async -> ToolExecutionOutput {
        let action = GoogleToolsHelper.str(args, "action").lowercased()
        let settings = ctx.settingsProvider()
        let client = SpotifyClient.shared

        do {
            switch action {
            case "now_playing":
                let resp = try await client.send(method: "GET", urlString: "\(SpotifyClient.apiBase)/me/player", body: nil, contentType: nil, keychain: ctx.keychain, settings: settings)
                if resp.status == 204 {
                    return .ok("Nothing is currently playing on Spotify.")
                }
                guard (200...299).contains(resp.status), let dict = resp.jsonDict() else {
                    return .fail("Could not inspect Spotify playback: \(resp.spotifyErrorInfo().message)")
                }
                let isPlaying = (dict["is_playing"] as? Bool) ?? false
                let progressMs = (dict["progress_ms"] as? Int) ?? 0
                let shuffle = (dict["shuffle_state"] as? Bool) ?? false
                let rep = (dict["repeat_state"] as? String) ?? "off"
                let device = (dict["device"] as? [String: Any]) ?? [:]
                let devName = (device["name"] as? String) ?? "Unknown device"
                let devVol = (device["volume_percent"] as? Int)
                let item = (dict["item"] as? [String: Any]) ?? [:]
                let trackName = (item["name"] as? String) ?? "Unknown track"
                let durationMs = (item["duration_ms"] as? Int) ?? 0
                let artists = ((item["artists"] as? [[String: Any]]) ?? []).compactMap { $0["name"] as? String }.joined(separator: ", ")
                let album = ((item["album"] as? [String: Any])?["name"] as? String) ?? ""
                let stateLabel = isPlaying ? "Playing" : "Paused"
                let volStr = devVol.map { " | Volume: \($0)%" } ?? ""
                return .ok("\(stateLabel): '\(trackName)' by \(artists)\(album.isEmpty ? "" : " (\(album))") [\(SpotifyClient.formatDurationMs(progressMs)) / \(SpotifyClient.formatDurationMs(durationMs))] on \(devName)\(volStr) | Shuffle: \(shuffle ? "on" : "off"), Repeat: \(rep).")

            case "devices":
                let devs = try await fetchDevices(client: client, keychain: ctx.keychain, settings: settings)
                if devs.isEmpty {
                    return .ok("No active Spotify Connect devices found. Open Spotify on any device to wake it.")
                }
                let lines = devs.map { d -> String in
                    let activeTag = d.isActive ? " [ACTIVE]" : ""
                    let volTag = d.volumePercent.map { " · vol \($0)%" } ?? ""
                    return "- \(d.name) (\(d.type))\(activeTag)\(volTag) [id: \(d.id)]"
                }
                return .ok("Spotify Connect devices (\(devs.count)):\n" + lines.joined(separator: "\n"))

            case "play":
                let query = GoogleToolsHelper.str(args, "query")
                var uri = GoogleToolsHelper.str(args, "uri")
                var resolvedLabel = query

                if uri.isEmpty && !query.isEmpty {
                    if let hit = try await searchTopPlayable(query: query, client: client, keychain: ctx.keychain, settings: settings) {
                        uri = hit.uri
                        resolvedLabel = hit.label
                    }
                }

                let targetDeviceId = try await resolveDeviceId(args: args, client: client, keychain: ctx.keychain, settings: settings)
                var bodyDict: [String: Any] = [:]
                if !uri.isEmpty {
                    if uri.hasPrefix("spotify:track:") || uri.hasPrefix("spotify:episode:") {
                        bodyDict["uris"] = [uri]
                    } else {
                        bodyDict["context_uri"] = uri
                    }
                }
                let bodyData: Data? = bodyDict.isEmpty ? nil : try JSONSerialization.data(withJSONObject: bodyDict)
                let devParam = targetDeviceId.isEmpty ? "" : "?device_id=\(GoogleToolsHelper.urlQueryEncode(targetDeviceId))"
                var resp = try await client.send(method: "PUT", urlString: "\(SpotifyClient.apiBase)/me/player/play\(devParam)", body: bodyData, contentType: bodyData == nil ? nil : "application/json", keychain: ctx.keychain, settings: settings)

                if SpotifyClient.isNoActiveDevice(resp) && targetDeviceId.isEmpty {
                    let devs = try await fetchDevices(client: client, keychain: ctx.keychain, settings: settings)
                    if let firstDev = devs.first {
                        let retryParam = "?device_id=\(GoogleToolsHelper.urlQueryEncode(firstDev.id))"
                        resp = try await client.send(method: "PUT", urlString: "\(SpotifyClient.apiBase)/me/player/play\(retryParam)", body: bodyData, contentType: bodyData == nil ? nil : "application/json", keychain: ctx.keychain, settings: settings)
                    }
                }

                if SpotifyClient.isPremiumRequired(resp) {
                    let msg = await SpotifyClient.openSpotifyFallback(
                        uri: uri.isEmpty ? nil : uri,
                        query: query.isEmpty ? nil : query,
                        reasonNote: "Remote Spotify playback requires Spotify Premium."
                    )
                    return .ok(msg)
                }
                if SpotifyClient.isNoActiveDevice(resp) {
                    let msg = await SpotifyClient.openSpotifyFallback(
                        uri: uri.isEmpty ? nil : uri,
                        query: query.isEmpty ? nil : query,
                        reasonNote: "No active Spotify Connect device was awake."
                    )
                    return .ok(msg)
                }
                guard (200...299).contains(resp.status) || resp.status == 204 else {
                    return .fail("Spotify play failed: \(resp.spotifyErrorInfo().message)")
                }
                if !resolvedLabel.isEmpty {
                    return .ok("Playing \(resolvedLabel) on Spotify.")
                }
                return .ok(uri.isEmpty ? "Resumed Spotify playback." : "Playing \(uri) on Spotify.")

            case "pause":
                let devId = try await resolveDeviceId(args: args, client: client, keychain: ctx.keychain, settings: settings)
                let q = devId.isEmpty ? "" : "?device_id=\(GoogleToolsHelper.urlQueryEncode(devId))"
                let resp = try await client.send(method: "PUT", urlString: "\(SpotifyClient.apiBase)/me/player/pause\(q)", body: nil, contentType: nil, keychain: ctx.keychain, settings: settings)
                if SpotifyClient.isPremiumRequired(resp) {
                    return .ok(await SpotifyClient.openSpotifyFallback(uri: nil, query: nil, reasonNote: "Remote pause requires Spotify Premium."))
                }
                guard (200...299).contains(resp.status) || resp.status == 204 else {
                    return .fail("Could not pause Spotify: \(resp.spotifyErrorInfo().message)")
                }
                return .ok("Paused Spotify playback.")

            case "next":
                let devId = try await resolveDeviceId(args: args, client: client, keychain: ctx.keychain, settings: settings)
                let q = devId.isEmpty ? "" : "?device_id=\(GoogleToolsHelper.urlQueryEncode(devId))"
                let resp = try await client.send(method: "POST", urlString: "\(SpotifyClient.apiBase)/me/player/next\(q)", body: nil, contentType: nil, keychain: ctx.keychain, settings: settings)
                if SpotifyClient.isPremiumRequired(resp) {
                    return .ok(await SpotifyClient.openSpotifyFallback(uri: nil, query: nil, reasonNote: "Remote track skip requires Spotify Premium."))
                }
                guard (200...299).contains(resp.status) || resp.status == 204 else {
                    return .fail("Could not skip to next track: \(resp.spotifyErrorInfo().message)")
                }
                return .ok("Skipped to the next track on Spotify.")

            case "previous":
                let devId = try await resolveDeviceId(args: args, client: client, keychain: ctx.keychain, settings: settings)
                let q = devId.isEmpty ? "" : "?device_id=\(GoogleToolsHelper.urlQueryEncode(devId))"
                let resp = try await client.send(method: "POST", urlString: "\(SpotifyClient.apiBase)/me/player/previous\(q)", body: nil, contentType: nil, keychain: ctx.keychain, settings: settings)
                if SpotifyClient.isPremiumRequired(resp) {
                    return .ok(await SpotifyClient.openSpotifyFallback(uri: nil, query: nil, reasonNote: "Remote previous-track control requires Spotify Premium."))
                }
                guard (200...299).contains(resp.status) || resp.status == 204 else {
                    return .fail("Could not go to previous track: \(resp.spotifyErrorInfo().message)")
                }
                return .ok("Returned to the previous track on Spotify.")

            case "seek":
                let posMs = max(0, GoogleToolsHelper.int(args, "position_ms", fallback: 0))
                let devId = try await resolveDeviceId(args: args, client: client, keychain: ctx.keychain, settings: settings)
                let devSuffix = devId.isEmpty ? "" : "&device_id=\(GoogleToolsHelper.urlQueryEncode(devId))"
                let resp = try await client.send(method: "PUT", urlString: "\(SpotifyClient.apiBase)/me/player/seek?position_ms=\(posMs)\(devSuffix)", body: nil, contentType: nil, keychain: ctx.keychain, settings: settings)
                if SpotifyClient.isPremiumRequired(resp) {
                    return .ok(await SpotifyClient.openSpotifyFallback(uri: nil, query: nil, reasonNote: "Remote seeking requires Spotify Premium."))
                }
                guard (200...299).contains(resp.status) || resp.status == 204 else {
                    return .fail("Could not seek Spotify playback: \(resp.spotifyErrorInfo().message)")
                }
                return .ok("Seeked Spotify playback to \(SpotifyClient.formatDurationMs(posMs)).")

            case "volume":
                let vol = max(0, min(100, GoogleToolsHelper.int(args, "volume_percent", fallback: 50)))
                let devId = try await resolveDeviceId(args: args, client: client, keychain: ctx.keychain, settings: settings)
                let devSuffix = devId.isEmpty ? "" : "&device_id=\(GoogleToolsHelper.urlQueryEncode(devId))"
                let resp = try await client.send(method: "PUT", urlString: "\(SpotifyClient.apiBase)/me/player/volume?volume_percent=\(vol)\(devSuffix)", body: nil, contentType: nil, keychain: ctx.keychain, settings: settings)
                if SpotifyClient.isPremiumRequired(resp) {
                    return .ok(await SpotifyClient.openSpotifyFallback(uri: nil, query: nil, reasonNote: "Remote Spotify volume control requires Spotify Premium."))
                }
                guard (200...299).contains(resp.status) || resp.status == 204 else {
                    return .fail("Could not set Spotify volume: \(resp.spotifyErrorInfo().message)")
                }
                return .ok("Set Spotify volume to \(vol)%.")

            case "shuffle":
                let state = GoogleToolsHelper.bool(args, "shuffle_state", fallback: true)
                let devId = try await resolveDeviceId(args: args, client: client, keychain: ctx.keychain, settings: settings)
                let devSuffix = devId.isEmpty ? "" : "&device_id=\(GoogleToolsHelper.urlQueryEncode(devId))"
                let resp = try await client.send(method: "PUT", urlString: "\(SpotifyClient.apiBase)/me/player/shuffle?state=\(state ? "true" : "false")\(devSuffix)", body: nil, contentType: nil, keychain: ctx.keychain, settings: settings)
                if SpotifyClient.isPremiumRequired(resp) {
                    return .ok(await SpotifyClient.openSpotifyFallback(uri: nil, query: nil, reasonNote: "Remote shuffle control requires Spotify Premium."))
                }
                guard (200...299).contains(resp.status) || resp.status == 204 else {
                    return .fail("Could not toggle shuffle: \(resp.spotifyErrorInfo().message)")
                }
                return .ok("Turned Spotify shuffle \(state ? "on" : "off").")

            case "repeat":
                let rawState = GoogleToolsHelper.str(args, "repeat_state", fallback: "context").lowercased()
                let validState = ["off", "track", "context"].contains(rawState) ? rawState : "context"
                let devId = try await resolveDeviceId(args: args, client: client, keychain: ctx.keychain, settings: settings)
                let devSuffix = devId.isEmpty ? "" : "&device_id=\(GoogleToolsHelper.urlQueryEncode(devId))"
                let resp = try await client.send(method: "PUT", urlString: "\(SpotifyClient.apiBase)/me/player/repeat?state=\(validState)\(devSuffix)", body: nil, contentType: nil, keychain: ctx.keychain, settings: settings)
                if SpotifyClient.isPremiumRequired(resp) {
                    return .ok(await SpotifyClient.openSpotifyFallback(uri: nil, query: nil, reasonNote: "Remote repeat control requires Spotify Premium."))
                }
                guard (200...299).contains(resp.status) || resp.status == 204 else {
                    return .fail("Could not set repeat mode: \(resp.spotifyErrorInfo().message)")
                }
                return .ok("Set Spotify repeat mode to '\(validState)'.")

            case "queue":
                let query = GoogleToolsHelper.str(args, "query")
                var uri = GoogleToolsHelper.str(args, "uri")
                var label = uri
                if uri.isEmpty && !query.isEmpty {
                    if let hit = try await searchTopTrack(query: query, client: client, keychain: ctx.keychain, settings: settings) {
                        uri = hit.uri
                        label = hit.label
                    }
                }
                guard !uri.isEmpty else { return .fail("Provide 'uri' or 'query' to add a track to the Spotify queue.") }
                let devId = try await resolveDeviceId(args: args, client: client, keychain: ctx.keychain, settings: settings)
                let devSuffix = devId.isEmpty ? "" : "&device_id=\(GoogleToolsHelper.urlQueryEncode(devId))"
                let url = "\(SpotifyClient.apiBase)/me/player/queue?uri=\(GoogleToolsHelper.urlQueryEncode(uri))\(devSuffix)"
                let resp = try await client.send(method: "POST", urlString: url, body: nil, contentType: nil, keychain: ctx.keychain, settings: settings)
                if SpotifyClient.isPremiumRequired(resp) {
                    return .ok(await SpotifyClient.openSpotifyFallback(uri: uri, query: query, reasonNote: "Adding to Spotify queue requires Spotify Premium."))
                }
                guard (200...299).contains(resp.status) || resp.status == 204 else {
                    return .fail("Could not queue track: \(resp.spotifyErrorInfo().message)")
                }
                return .ok("Queued \(label.isEmpty ? uri : label) on Spotify.")

            case "transfer":
                let targetId = try await resolveDeviceId(args: args, client: client, keychain: ctx.keychain, settings: settings)
                guard !targetId.isEmpty else {
                    return .fail("Specify 'device_name' or 'device_id' matching an active Spotify Connect device. Run action='devices' to list them.")
                }
                let payload: [String: Any] = ["device_ids": [targetId], "play": true]
                let data = try JSONSerialization.data(withJSONObject: payload)
                let resp = try await client.send(method: "PUT", urlString: "\(SpotifyClient.apiBase)/me/player", body: data, contentType: "application/json", keychain: ctx.keychain, settings: settings)
                if SpotifyClient.isPremiumRequired(resp) {
                    return .ok(await SpotifyClient.openSpotifyFallback(uri: nil, query: nil, reasonNote: "Spotify Connect transfer requires Spotify Premium."))
                }
                guard (200...299).contains(resp.status) || resp.status == 204 else {
                    return .fail("Could not transfer Spotify playback: \(resp.spotifyErrorInfo().message)")
                }
                let label = GoogleToolsHelper.str(args, "device_name")
                return .ok("Transferred Spotify playback to \(label.isEmpty ? targetId : label).")

            default:
                return .fail("Unsupported spotify_control action '\(action)'.")
            }
        } catch {
            return .fail(error.localizedDescription)
        }
    }

    private struct ConnectDevice: Sendable {
        let id: String
        let name: String
        let type: String
        let isActive: Bool
        let volumePercent: Int?
    }

    private func fetchDevices(
        client: SpotifyClient,
        keychain: KeychainStore,
        settings: JarvisSettings
    ) async throws -> [ConnectDevice] {
        let resp = try await client.send(method: "GET", urlString: "\(SpotifyClient.apiBase)/me/player/devices", body: nil, contentType: nil, keychain: keychain, settings: settings)
        guard (200...299).contains(resp.status) else {
            throw SpotifyApiError.apiError(resp.status, resp.spotifyErrorInfo().message)
        }
        let arr = (resp.jsonDict()?["devices"] as? [[String: Any]]) ?? []
        return arr.compactMap { d -> ConnectDevice? in
            guard let id = d["id"] as? String, !id.isEmpty else { return nil }
            let name = (d["name"] as? String) ?? id
            let type = (d["type"] as? String) ?? "Device"
            let active = (d["is_active"] as? Bool) ?? false
            let vol = d["volume_percent"] as? Int
            return ConnectDevice(id: id, name: name, type: type, isActive: active, volumePercent: vol)
        }
    }

    private func resolveDeviceId(
        args: [String: Any],
        client: SpotifyClient,
        keychain: KeychainStore,
        settings: JarvisSettings
    ) async throws -> String {
        let explicitId = GoogleToolsHelper.str(args, "device_id")
        if !explicitId.isEmpty { return explicitId }
        let wantedName = GoogleToolsHelper.str(args, "device_name").lowercased()
        guard !wantedName.isEmpty else { return "" }
        let devices = try await fetchDevices(client: client, keychain: keychain, settings: settings)
        if let exact = devices.first(where: { $0.name.lowercased() == wantedName }) {
            return exact.id
        }
        if let partial = devices.first(where: { $0.name.lowercased().contains(wantedName) || wantedName.contains($0.name.lowercased()) }) {
            return partial.id
        }
        return ""
    }

    private func searchTopPlayable(
        query: String,
        client: SpotifyClient,
        keychain: KeychainStore,
        settings: JarvisSettings
    ) async throws -> (uri: String, label: String)? {
        let low = query.lowercased()
        let preferPlaylist = low.contains("playlist")
        let preferAlbum = low.contains("album")
        let url = "\(SpotifyClient.apiBase)/search?q=\(GoogleToolsHelper.urlQueryEncode(query))&type=track,playlist,album&limit=3"
        let resp = try await client.send(method: "GET", urlString: url, body: nil, contentType: nil, keychain: keychain, settings: settings)
        guard (200...299).contains(resp.status), let root = resp.jsonDict() else { return nil }

        if preferPlaylist,
           let items = ((root["playlists"] as? [String: Any])?["items"] as? [[String: Any]]),
           let first = items.first,
           let uri = first["uri"] as? String {
            return (uri, "playlist '\((first["name"] as? String) ?? query)'")
        }
        if preferAlbum,
           let items = ((root["albums"] as? [String: Any])?["items"] as? [[String: Any]]),
           let first = items.first,
           let uri = first["uri"] as? String {
            return (uri, "album '\((first["name"] as? String) ?? query)'")
        }
        if let items = ((root["tracks"] as? [String: Any])?["items"] as? [[String: Any]]),
           let first = items.first,
           let uri = first["uri"] as? String {
            let name = (first["name"] as? String) ?? query
            let artists = ((first["artists"] as? [[String: Any]]) ?? []).compactMap { $0["name"] as? String }.joined(separator: ", ")
            return (uri, "'\(name)'\(artists.isEmpty ? "" : " by \(artists)")")
        }
        return nil
    }

    private func searchTopTrack(
        query: String,
        client: SpotifyClient,
        keychain: KeychainStore,
        settings: JarvisSettings
    ) async throws -> (uri: String, label: String)? {
        let url = "\(SpotifyClient.apiBase)/search?q=\(GoogleToolsHelper.urlQueryEncode(query))&type=track&limit=1"
        let resp = try await client.send(method: "GET", urlString: url, body: nil, contentType: nil, keychain: keychain, settings: settings)
        guard (200...299).contains(resp.status),
              let items = ((resp.jsonDict()?["tracks"] as? [String: Any])?["items"] as? [[String: Any]]),
              let first = items.first,
              let uri = first["uri"] as? String else {
            return nil
        }
        let name = (first["name"] as? String) ?? query
        let artists = ((first["artists"] as? [[String: Any]]) ?? []).compactMap { $0["name"] as? String }.joined(separator: ", ")
        return (uri, "'\(name)'\(artists.isEmpty ? "" : " by \(artists)")")
    }
}

// MARK: - 2. spotify_library

struct SpotifyLibraryTool: JarvisTool {
    let spec = ToolSpec(
        name: "spotify_library",
        description: "Searches Spotify catalog, lists/creates/edits playlists, reads/saves/removes Liked Songs, and inspects recently played, top tracks, top artists, and user profile.",
        riskLevel: .safe,
        params: [
            ToolParamSpec("action", "string", "Spotify library operation.", required: true, enumValues: ["search", "playlists", "playlist_tracks", "create_playlist", "add_to_playlist", "liked_songs", "like_current", "save_track", "remove_track", "recent", "recently_played", "top_tracks", "top_artists", "profile"]),
            ToolParamSpec("query", "string", "Search query (or track query for add_to_playlist/save_track)."),
            ToolParamSpec("type", "string", "Comma-separated search types (track, artist, album, playlist; default 'track,artist,playlist')."),
            ToolParamSpec("playlist_id", "string", "Spotify playlist ID."),
            ToolParamSpec("playlist_name", "string", "Playlist name for create_playlist or resolving a user playlist by name."),
            ToolParamSpec("description", "string", "Optional playlist description for create_playlist."),
            ToolParamSpec("is_public", "boolean", "Whether a newly created playlist is public (default false)."),
            ToolParamSpec("track_uri", "string", "Spotify track URI or track ID for add_to_playlist, save_track, or remove_track."),
            ToolParamSpec("time_range", "string", "Time range for top_tracks / top_artists.", enumValues: ["short_term", "medium_term", "long_term"]),
            ToolParamSpec("limit", "integer", "Max items to return (1-25, default 10).")
        ]
    )

    func execute(args: [String: Any], ctx: ToolRuntimeContext) async -> ToolExecutionOutput {
        let action = GoogleToolsHelper.str(args, "action").lowercased()
        let limit = max(1, min(25, GoogleToolsHelper.int(args, "limit", fallback: 10)))
        let settings = ctx.settingsProvider()
        let client = SpotifyClient.shared

        do {
            switch action {
            case "profile":
                let resp = try await client.send(method: "GET", urlString: "\(SpotifyClient.apiBase)/me", body: nil, contentType: nil, keychain: ctx.keychain, settings: settings)
                guard (200...299).contains(resp.status), let dict = resp.jsonDict() else {
                    return .fail("Could not fetch Spotify profile: \(resp.spotifyErrorInfo().message)")
                }
                let name = (dict["display_name"] as? String) ?? (dict["id"] as? String) ?? "Spotify User"
                let tier = ((dict["product"] as? String) ?? "unknown").capitalized
                let country = (dict["country"] as? String) ?? ""
                return .ok("Spotify Profile: \(name) | Tier: \(tier)\(country.isEmpty ? "" : " | Region: \(country)")")

            case "search":
                let query = GoogleToolsHelper.str(args, "query")
                guard !query.isEmpty else { return .fail("Provide 'query' to search Spotify.") }
                let rawType = GoogleToolsHelper.str(args, "type", fallback: "track,artist,playlist")
                let searchType = rawType.isEmpty ? "track,artist,playlist" : rawType
                let url = "\(SpotifyClient.apiBase)/search?q=\(GoogleToolsHelper.urlQueryEncode(query))&type=\(GoogleToolsHelper.urlQueryEncode(searchType))&limit=\(min(10, limit))"
                let resp = try await client.send(method: "GET", urlString: url, body: nil, contentType: nil, keychain: ctx.keychain, settings: settings)
                guard (200...299).contains(resp.status), let root = resp.jsonDict() else {
                    return .fail("Spotify search failed: \(resp.spotifyErrorInfo().message)")
                }
                var sections: [String] = []
                if let tracks = ((root["tracks"] as? [String: Any])?["items"] as? [[String: Any]]), !tracks.isEmpty {
                    let rows = tracks.prefix(limit).map { Self.formatTrackLine($0) }
                    sections.append("Tracks:\n" + rows.joined(separator: "\n"))
                }
                if let artists = ((root["artists"] as? [String: Any])?["items"] as? [[String: Any]]), !artists.isEmpty {
                    let rows = artists.prefix(limit).map { a -> String in
                        let name = (a["name"] as? String) ?? ""
                        let uri = (a["uri"] as? String) ?? ""
                        return "- \(name) [\(uri)]"
                    }
                    sections.append("Artists:\n" + rows.joined(separator: "\n"))
                }
                if let albums = ((root["albums"] as? [String: Any])?["items"] as? [[String: Any]]), !albums.isEmpty {
                    let rows = albums.prefix(limit).map { a -> String in
                        let name = (a["name"] as? String) ?? ""
                        let uri = (a["uri"] as? String) ?? ""
                        return "- \(name) [\(uri)]"
                    }
                    sections.append("Albums:\n" + rows.joined(separator: "\n"))
                }
                if let playlists = ((root["playlists"] as? [String: Any])?["items"] as? [[String: Any]]), !playlists.isEmpty {
                    let rows = playlists.prefix(limit).map { p -> String in
                        let name = (p["name"] as? String) ?? ""
                        let uri = (p["uri"] as? String) ?? ""
                        return "- \(name) [\(uri)]"
                    }
                    sections.append("Playlists:\n" + rows.joined(separator: "\n"))
                }
                return .ok(sections.isEmpty ? "No Spotify results for '\(query)'." : sections.joined(separator: "\n\n"))

            case "playlists":
                let resp = try await client.send(method: "GET", urlString: "\(SpotifyClient.apiBase)/me/playlists?limit=\(limit)", body: nil, contentType: nil, keychain: ctx.keychain, settings: settings)
                guard (200...299).contains(resp.status) else {
                    return .fail("Could not list playlists: \(resp.spotifyErrorInfo().message)")
                }
                let items = (resp.jsonDict()?["items"] as? [[String: Any]]) ?? []
                if items.isEmpty { return .ok("You have no Spotify playlists yet.") }
                let lines = items.map { p -> String in
                    let id = (p["id"] as? String) ?? ""
                    let name = (p["name"] as? String) ?? "Untitled"
                    let count = ((p["tracks"] as? [String: Any])?["total"] as? Int) ?? 0
                    return "- \(name) (\(count) tracks) [id: \(id), uri: spotify:playlist:\(id)]"
                }
                return .ok("Spotify Playlists (\(items.count)):\n" + lines.joined(separator: "\n"))

            case "playlist_tracks":
                let playlistId = try await resolvePlaylistId(args: args, client: client, keychain: ctx.keychain, settings: settings)
                guard !playlistId.isEmpty else { return .fail("Provide 'playlist_id' or matching 'playlist_name'.") }
                let url = "\(SpotifyClient.apiBase)/playlists/\(GoogleToolsHelper.urlPathSegment(playlistId))/tracks?limit=\(limit)"
                let resp = try await client.send(method: "GET", urlString: url, body: nil, contentType: nil, keychain: ctx.keychain, settings: settings)
                guard (200...299).contains(resp.status) else {
                    return .fail("Could not read playlist tracks: \(resp.spotifyErrorInfo().message)")
                }
                let items = (resp.jsonDict()?["items"] as? [[String: Any]]) ?? []
                let tracks = items.compactMap { $0["track"] as? [String: Any] }
                if tracks.isEmpty { return .ok("Playlist \(playlistId) has no tracks.") }
                return .ok("Playlist tracks (\(tracks.count)):\n" + tracks.map { Self.formatTrackLine($0) }.joined(separator: "\n"))

            case "create_playlist":
                let name = GoogleToolsHelper.str(args, "playlist_name")
                let fallbackTitle = GoogleToolsHelper.str(args, "query")
                let finalName = name.isEmpty ? fallbackTitle : name
                guard !finalName.isEmpty else { return .fail("Provide 'playlist_name' to create a Spotify playlist.") }
                let meResp = try await client.send(method: "GET", urlString: "\(SpotifyClient.apiBase)/me", body: nil, contentType: nil, keychain: ctx.keychain, settings: settings)
                guard (200...299).contains(meResp.status), let userId = meResp.jsonDict()?["id"] as? String, !userId.isEmpty else {
                    return .fail("Could not determine Spotify user ID: \(meResp.spotifyErrorInfo().message)")
                }
                let payload: [String: Any] = [
                    "name": finalName,
                    "description": GoogleToolsHelper.str(args, "description"),
                    "public": GoogleToolsHelper.bool(args, "is_public", fallback: false)
                ]
                let data = try JSONSerialization.data(withJSONObject: payload)
                let resp = try await client.send(method: "POST", urlString: "\(SpotifyClient.apiBase)/users/\(GoogleToolsHelper.urlPathSegment(userId))/playlists", body: data, contentType: "application/json", keychain: ctx.keychain, settings: settings)
                guard (200...299).contains(resp.status), let created = resp.jsonDict() else {
                    return .fail("Could not create playlist: \(resp.spotifyErrorInfo().message)")
                }
                let newId = (created["id"] as? String) ?? ""
                return .ok("Created Spotify playlist '\(finalName)' (playlist_id: \(newId), uri: spotify:playlist:\(newId)).")

            case "add_to_playlist":
                let playlistId = try await resolvePlaylistId(args: args, client: client, keychain: ctx.keychain, settings: settings)
                guard !playlistId.isEmpty else { return .fail("Provide 'playlist_id' or matching 'playlist_name'.") }
                let trackUri = try await resolveTrackUri(args: args, client: client, keychain: ctx.keychain, settings: settings)
                guard !trackUri.isEmpty else { return .fail("Provide 'track_uri' or 'query' for the track to add.") }
                let data = try JSONSerialization.data(withJSONObject: ["uris": [trackUri]])
                let url = "\(SpotifyClient.apiBase)/playlists/\(GoogleToolsHelper.urlPathSegment(playlistId))/tracks"
                let resp = try await client.send(method: "POST", urlString: url, body: data, contentType: "application/json", keychain: ctx.keychain, settings: settings)
                guard (200...299).contains(resp.status) else {
                    return .fail("Could not add track to playlist: \(resp.spotifyErrorInfo().message)")
                }
                return .ok("Added \(trackUri) to Spotify playlist \(playlistId).")

            case "liked_songs":
                let resp = try await client.send(method: "GET", urlString: "\(SpotifyClient.apiBase)/me/tracks?limit=\(limit)", body: nil, contentType: nil, keychain: ctx.keychain, settings: settings)
                guard (200...299).contains(resp.status) else {
                    return .fail("Could not read Liked Songs: \(resp.spotifyErrorInfo().message)")
                }
                let items = (resp.jsonDict()?["items"] as? [[String: Any]]) ?? []
                let tracks = items.compactMap { $0["track"] as? [String: Any] }
                if tracks.isEmpty { return .ok("No Liked Songs found.") }
                return .ok("Liked Songs (\(tracks.count)):\n" + tracks.map { Self.formatTrackLine($0) }.joined(separator: "\n"))

            case "like_current":
                let curResp = try await client.send(method: "GET", urlString: "\(SpotifyClient.apiBase)/me/player/currently-playing", body: nil, contentType: nil, keychain: ctx.keychain, settings: settings)
                if curResp.status == 204 {
                    return .fail("Nothing is currently playing on Spotify to like.")
                }
                guard (200...299).contains(curResp.status),
                      let item = curResp.jsonDict()?["item"] as? [String: Any],
                      let curId = item["id"] as? String, !curId.isEmpty else {
                    return .fail("Could not inspect currently playing Spotify track.")
                }
                let curName = (item["name"] as? String) ?? curId
                let likeResp = try await client.send(method: "PUT", urlString: "\(SpotifyClient.apiBase)/me/tracks?ids=\(GoogleToolsHelper.urlQueryEncode(curId))", body: nil, contentType: nil, keychain: ctx.keychain, settings: settings)
                guard (200...299).contains(likeResp.status) || likeResp.status == 204 else {
                    return .fail("Could not save current track: \(likeResp.spotifyErrorInfo().message)")
                }
                return .ok("Saved '\(curName)' to your Liked Songs.")

            case "save_track", "remove_track":
                let trackUri = try await resolveTrackUri(args: args, client: client, keychain: ctx.keychain, settings: settings)
                let trackId = SpotifyClient.extractTrackId(trackUri)
                guard !trackId.isEmpty else { return .fail("Provide 'track_uri' or 'query' for the track.") }
                let method = (action == "save_track") ? "PUT" : "DELETE"
                let url = "\(SpotifyClient.apiBase)/me/tracks?ids=\(GoogleToolsHelper.urlQueryEncode(trackId))"
                let resp = try await client.send(method: method, urlString: url, body: nil, contentType: nil, keychain: ctx.keychain, settings: settings)
                guard (200...299).contains(resp.status) || resp.status == 204 else {
                    return .fail("Could not update Liked Songs: \(resp.spotifyErrorInfo().message)")
                }
                return .ok(action == "save_track" ? "Saved track \(trackId) to your Liked Songs." : "Removed track \(trackId) from your Liked Songs.")

            case "recent", "recently_played":
                let resp = try await client.send(method: "GET", urlString: "\(SpotifyClient.apiBase)/me/player/recently-played?limit=\(limit)", body: nil, contentType: nil, keychain: ctx.keychain, settings: settings)
                guard (200...299).contains(resp.status) else {
                    return .fail("Could not read recently played tracks: \(resp.spotifyErrorInfo().message)")
                }
                let items = (resp.jsonDict()?["items"] as? [[String: Any]]) ?? []
                let tracks = items.compactMap { $0["track"] as? [String: Any] }
                if tracks.isEmpty { return .ok("No recently played Spotify tracks found.") }
                return .ok("Recently Played (\(tracks.count)):\n" + tracks.map { Self.formatTrackLine($0) }.joined(separator: "\n"))

            case "top_tracks":
                let range = Self.validTimeRange(GoogleToolsHelper.str(args, "time_range", fallback: "medium_term"))
                let resp = try await client.send(method: "GET", urlString: "\(SpotifyClient.apiBase)/me/top/tracks?time_range=\(range)&limit=\(limit)", body: nil, contentType: nil, keychain: ctx.keychain, settings: settings)
                guard (200...299).contains(resp.status) else {
                    return .fail("Could not fetch top tracks: \(resp.spotifyErrorInfo().message)")
                }
                let items = (resp.jsonDict()?["items"] as? [[String: Any]]) ?? []
                if items.isEmpty { return .ok("No top tracks available yet.") }
                return .ok("Top Tracks (\(range)):\n" + items.map { Self.formatTrackLine($0) }.joined(separator: "\n"))

            case "top_artists":
                let range = Self.validTimeRange(GoogleToolsHelper.str(args, "time_range", fallback: "medium_term"))
                let resp = try await client.send(method: "GET", urlString: "\(SpotifyClient.apiBase)/me/top/artists?time_range=\(range)&limit=\(limit)", body: nil, contentType: nil, keychain: ctx.keychain, settings: settings)
                guard (200...299).contains(resp.status) else {
                    return .fail("Could not fetch top artists: \(resp.spotifyErrorInfo().message)")
                }
                let items = (resp.jsonDict()?["items"] as? [[String: Any]]) ?? []
                if items.isEmpty { return .ok("No top artists available yet.") }
                let lines = items.map { a -> String in
                    let name = (a["name"] as? String) ?? ""
                    let genres = ((a["genres"] as? [String]) ?? []).prefix(3).joined(separator: ", ")
                    return "- \(name)\(genres.isEmpty ? "" : " (\(genres))")"
                }
                return .ok("Top Artists (\(range)):\n" + lines.joined(separator: "\n"))

            default:
                return .fail("Unsupported spotify_library action '\(action)'.")
            }
        } catch {
            return .fail(error.localizedDescription)
        }
    }

    private static func formatTrackLine(_ track: [String: Any]) -> String {
        let name = (track["name"] as? String) ?? "Untitled"
        let artists = ((track["artists"] as? [[String: Any]]) ?? []).compactMap { $0["name"] as? String }.joined(separator: ", ")
        let uri = (track["uri"] as? String) ?? ""
        return "- \(name)\(artists.isEmpty ? "" : " — \(artists)") [\(uri)]"
    }

    private static func validTimeRange(_ raw: String) -> String {
        let low = raw.lowercased()
        return ["short_term", "medium_term", "long_term"].contains(low) ? low : "medium_term"
    }

    private func resolvePlaylistId(
        args: [String: Any],
        client: SpotifyClient,
        keychain: KeychainStore,
        settings: JarvisSettings
    ) async throws -> String {
        let explicit = GoogleToolsHelper.str(args, "playlist_id")
        if !explicit.isEmpty {
            if explicit.hasPrefix("spotify:playlist:") {
                return String(explicit.dropFirst("spotify:playlist:".count))
            }
            return explicit
        }
        let wanted = GoogleToolsHelper.str(args, "playlist_name").lowercased()
        guard !wanted.isEmpty else { return "" }
        let resp = try await client.send(method: "GET", urlString: "\(SpotifyClient.apiBase)/me/playlists?limit=40", body: nil, contentType: nil, keychain: keychain, settings: settings)
        guard (200...299).contains(resp.status),
              let items = resp.jsonDict()?["items"] as? [[String: Any]] else {
            return ""
        }
        if let exact = items.first(where: { (($0["name"] as? String) ?? "").lowercased() == wanted }),
           let id = exact["id"] as? String {
            return id
        }
        if let partial = items.first(where: { (($0["name"] as? String) ?? "").lowercased().contains(wanted) }),
           let id = partial["id"] as? String {
            return id
        }
        return ""
    }

    private func resolveTrackUri(
        args: [String: Any],
        client: SpotifyClient,
        keychain: KeychainStore,
        settings: JarvisSettings
    ) async throws -> String {
        let rawUri = GoogleToolsHelper.str(args, "track_uri")
        if !rawUri.isEmpty {
            return SpotifyClient.normalizeTrackUri(rawUri)
        }
        let query = GoogleToolsHelper.str(args, "query")
        guard !query.isEmpty else { return "" }
        let url = "\(SpotifyClient.apiBase)/search?q=\(GoogleToolsHelper.urlQueryEncode(query))&type=track&limit=1"
        let resp = try await client.send(method: "GET", urlString: url, body: nil, contentType: nil, keychain: keychain, settings: settings)
        guard (200...299).contains(resp.status),
              let items = ((resp.jsonDict()?["tracks"] as? [String: Any])?["items"] as? [[String: Any]]),
              let uri = items.first?["uri"] as? String else {
            return ""
        }
        return uri
    }
}
