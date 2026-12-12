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

struct SpotifyConnectDevice: Sendable, Equatable {
    let id: String
    let name: String
    let type: String
    let isActive: Bool
    let volumePercent: Int?
}

@MainActor
private final class SpotifyWakeBackgroundTask {
    private var taskId: UIBackgroundTaskIdentifier = .invalid

    init() {
        taskId = UIApplication.shared.beginBackgroundTask(withName: "jarvis.spotify.wake") { [weak self] in
            Task { @MainActor [weak self] in
                self?.end()
            }
        }
    }

    func end() {
        guard taskId != .invalid else { return }
        let id = taskId
        taskId = .invalid
        UIApplication.shared.endBackgroundTask(id)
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

    @MainActor
    static func wakeLocalSpotifyApp() async -> Bool {
        guard let url = URL(string: "spotify:"), UIApplication.shared.canOpenURL(url) else {
            return false
        }
        return await UIApplication.shared.open(url)
    }

    nonisolated static func isLocalDeviceQuery(
        _ query: String,
        localNameHints: [String] = []
    ) -> Bool {
        let q = query.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        if q.isEmpty { return true }

        let localPhrases = [
            "this device", "my device", "here", "hier", "local",
            "dieses gerät", "dieses geraet", "auf diesem gerät", "auf diesem geraet",
            "this phone", "my phone", "this iphone", "my iphone",
            "this ipad", "my ipad", "this tablet", "my tablet",
            "dieses handy", "mein handy", "dieses smartphone", "mein smartphone"
        ]
        if localPhrases.contains(where: { q == $0 || q.contains($0) }) {
            return true
        }
        let exactSingle: Set<String> = ["phone", "handy", "smartphone", "mobile", "iphone", "ipad", "tablet"]
        if exactSingle.contains(q) {
            return true
        }
        let generic: Set<String> = ["iphone", "ipad", "ios", "device", "apple device", "smartphone", "tablet"]
        let cleanHints = localNameHints
            .map { $0.trimmingCharacters(in: .whitespacesAndNewlines).lowercased() }
            .filter { $0.count >= 3 && !generic.contains($0) }
        return cleanHints.contains(where: { hint in
            q == hint || (q.count >= 3 && (hint.contains(q) || q.contains(hint)))
        })
    }

    nonisolated static func findLocalDevice(
        in devices: [SpotifyConnectDevice],
        localNameHints: [String] = [],
        expectedTypes: [String] = ["Smartphone", "Tablet"]
    ) -> SpotifyConnectDevice? {
        guard !devices.isEmpty else { return nil }
        let generic: Set<String> = ["iphone", "ipad", "ios", "device", "apple device", "smartphone", "tablet", "phone"]
        let cleanHints = localNameHints
            .map { $0.trimmingCharacters(in: .whitespacesAndNewlines).lowercased() }
            .filter { $0.count >= 3 && !generic.contains($0) }
        let expectedSet = Set(expectedTypes.map { $0.lowercased() })

        // 1. Exact case-insensitive name match
        for hint in cleanHints {
            if let exact = devices.first(where: { $0.name.trimmingCharacters(in: .whitespacesAndNewlines).lowercased() == hint }) {
                return exact
            }
        }
        // 2. Substring match restricted to matching local device types
        for hint in cleanHints {
            if let partial = devices.first(where: { d in
                let dName = d.name.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
                return expectedSet.contains(d.type.lowercased())
                    && dName.count >= 3
                    && (dName.contains(hint) || hint.contains(dName))
            }) {
                return partial
            }
        }
        // 3. Active device of expected local type
        for t in expectedTypes {
            if let active = devices.first(where: { $0.isActive && $0.type.caseInsensitiveCompare(t) == .orderedSame }) {
                return active
            }
        }
        // 4. Any awake device of expected local type (never TV / CastVideo / Speaker / Computer)
        for t in expectedTypes {
            if let anyLocal = devices.first(where: { $0.type.caseInsensitiveCompare(t) == .orderedSame }) {
                return anyLocal
            }
        }
        return nil
    }

    nonisolated static func matchDevice(
        in devices: [SpotifyConnectDevice],
        query: String
    ) -> SpotifyConnectDevice? {
        let q = query.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        guard !q.isEmpty, !devices.isEmpty else { return nil }
        if let exactId = devices.first(where: { $0.id.lowercased() == q }) { return exactId }
        if let exact = devices.first(where: { $0.name.lowercased() == q }) { return exact }
        if let partial = devices.first(where: { $0.name.lowercased().contains(q) || q.contains($0.name.lowercased()) }) {
            return partial
        }
        let phoneAliases = ["this phone", "my phone", "phone", "handy", "smartphone", "mobile", "iphone"]
        if phoneAliases.contains(where: { q.contains($0) }) {
            if let d = devices.first(where: { $0.type.caseInsensitiveCompare("Smartphone") == .orderedSame }) { return d }
        }
        let tabletAliases = ["tablet", "ipad"]
        if tabletAliases.contains(where: { q.contains($0) }) {
            if let d = devices.first(where: { $0.type.caseInsensitiveCompare("Tablet") == .orderedSame }) { return d }
        }
        let pcAliases = ["pc", "computer", "desktop", "windows", "laptop", "rechner", "mac"]
        if pcAliases.contains(where: { alias in
            q == alias || q.range(of: "(^|\\b)\(NSRegularExpression.escapedPattern(for: alias))(\\b|$)", options: .regularExpression) != nil
        }) {
            if let d = devices.first(where: { $0.type.caseInsensitiveCompare("Computer") == .orderedSame }) { return d }
        }
        let speakerAliases = ["speaker", "echo", "alexa", "sonos", "lautsprecher"]
        if speakerAliases.contains(where: { q.contains($0) }) {
            if let d = devices.first(where: { $0.type.caseInsensitiveCompare("Speaker") == .orderedSame }) { return d }
        }
        let tvAliases = ["tv", "television", "fernseher", "firetv", "fire tv", "chromecast"]
        if tvAliases.contains(where: { q.contains($0) }) {
            if let d = devices.first(where: {
                $0.type.caseInsensitiveCompare("TV") == .orderedSame
                    || $0.type.caseInsensitiveCompare("CastVideo") == .orderedSame
            }) {
                return d
            }
        }
        return nil
    }

    nonisolated static func selectBestTrackItem(
        from items: [[String: Any]],
        query: String
    ) -> [String: Any]? {
        guard !items.isEmpty else { return nil }
        let qLow = query.lowercased()
        if let regex = try? NSRegularExpression(pattern: "\\b(?:part|pt\\.?)\\s*(\\d+)\\b", options: [.caseInsensitive]),
           let match = regex.firstMatch(in: qLow, range: NSRange(qLow.startIndex..., in: qLow)),
           let numRange = Range(match.range(at: 1), in: qLow) {
            let num = NSRegularExpression.escapedPattern(for: String(qLow[numRange]))
            if let nameRegex = try? NSRegularExpression(pattern: "\\b(?:part|pt\\.?)\\s*\(num)\\b", options: [.caseInsensitive]) {
                for item in items {
                    guard let uri = item["uri"] as? String, !uri.isEmpty,
                          let name = item["name"] as? String else { continue }
                    if nameRegex.firstMatch(in: name, range: NSRange(name.startIndex..., in: name)) != nil {
                        return item
                    }
                }
            }
        }
        for qualifier in ["remix", "acoustic", "live", "instrumental"] {
            if qLow.range(of: "\\b\(qualifier)\\b", options: .regularExpression) != nil {
                for item in items {
                    guard let uri = item["uri"] as? String, !uri.isEmpty,
                          let name = (item["name"] as? String)?.lowercased() else { continue }
                    if name.contains(qualifier) {
                        return item
                    }
                }
            }
        }
        return items.first(where: { (($0["uri"] as? String) ?? "").isEmpty == false }) ?? items.first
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

    // MARK: - v6.7.1 Spotify 2026 Development Mode Web API Endpoints & Helpers

    static func createPlaylistPrimaryUrl() -> String {
        "\(apiBase)/me/playlists"
    }

    static func createPlaylistFallbackUrl(userId: String) -> String {
        "\(apiBase)/users/\(GoogleToolsHelper.urlPathSegment(userId))/playlists"
    }

    static func playlistItemsPrimaryUrl(playlistId: String, limit: Int) -> String {
        "\(apiBase)/playlists/\(GoogleToolsHelper.urlPathSegment(playlistId))/items?limit=\(limit)"
    }

    static func playlistItemsFallbackUrl(playlistId: String, limit: Int) -> String {
        "\(apiBase)/playlists/\(GoogleToolsHelper.urlPathSegment(playlistId))/tracks?limit=\(limit)"
    }

    static func addPlaylistItemsPrimaryUrl(playlistId: String) -> String {
        "\(apiBase)/playlists/\(GoogleToolsHelper.urlPathSegment(playlistId))/items"
    }

    static func addPlaylistItemsFallbackUrl(playlistId: String) -> String {
        "\(apiBase)/playlists/\(GoogleToolsHelper.urlPathSegment(playlistId))/tracks"
    }

    static func saveLibraryPrimaryUrl(trackUris: [String]) -> String {
        let joined = trackUris.joined(separator: ",")
        return "\(apiBase)/me/library?uris=\(GoogleToolsHelper.urlQueryEncode(joined))"
    }

    static func saveTracksFallbackUrl(trackIds: [String]) -> String {
        let joined = trackIds.joined(separator: ",")
        return "\(apiBase)/me/tracks?ids=\(GoogleToolsHelper.urlQueryEncode(joined))"
    }

    /// Reads track object from Spotify 2026 `/items` response (`"item"`) or legacy `/tracks` (`"track"`).
    static func extractPlaylistTrackObject(from entry: [String: Any]) -> [String: Any]? {
        if let item = entry["item"] as? [String: Any] {
            return item
        }
        return entry["track"] as? [String: Any]
    }

    /// Reads playlist track count from Spotify 2026 `items.total` or legacy `tracks.total`.
    static func extractPlaylistTrackCount(from playlist: [String: Any]) -> Int {
        if let itemsObj = playlist["items"] as? [String: Any],
           let total = itemsObj["total"] as? Int {
            return total
        }
        if let tracksObj = playlist["tracks"] as? [String: Any],
           let total = tracksObj["total"] as? Int {
            return total
        }
        return 0
    }

    /// Extracts a bare Spotify playlist ID from a URI (`spotify:playlist:...`), web URL, or raw ID.
    static func extractPlaylistId(_ raw: String) -> String {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return "" }
        if trimmed.hasPrefix("spotify:playlist:") {
            return String(trimmed.dropFirst("spotify:playlist:".count))
        }
        if let range = trimmed.range(of: "open.spotify.com/playlist/") {
            let rest = String(trimmed[range.upperBound...])
            return rest.split(separator: "?").first.map(String.init) ?? rest
        }
        return trimmed
    }

    /// Creates a playlist using Spotify 2026 `POST /v1/me/playlists` first, falling back to
    /// `POST /v1/users/{id}/playlists` on HTTP 404/405.
    func createPlaylist(
        name: String,
        description: String,
        isPublic: Bool,
        keychain: KeychainStore,
        settings: JarvisSettings
    ) async throws -> HttpApiResponse {
        let payload: [String: Any] = [
            "name": name,
            "description": description,
            "public": isPublic
        ]
        let data = try JSONSerialization.data(withJSONObject: payload)
        let primaryResp = try await send(
            method: "POST",
            urlString: Self.createPlaylistPrimaryUrl(),
            body: data,
            contentType: "application/json",
            keychain: keychain,
            settings: settings
        )
        if primaryResp.status == 404 || primaryResp.status == 405 {
            let meResp = try await send(
                method: "GET",
                urlString: "\(Self.apiBase)/me",
                body: nil,
                contentType: nil,
                keychain: keychain,
                settings: settings
            )
            guard (200...299).contains(meResp.status),
                  let userId = meResp.jsonDict()?["id"] as? String,
                  !userId.isEmpty else {
                return meResp
            }
            return try await send(
                method: "POST",
                urlString: Self.createPlaylistFallbackUrl(userId: userId),
                body: data,
                contentType: "application/json",
                keychain: keychain,
                settings: settings
            )
        }
        return primaryResp
    }

    /// Fetches playlist tracks using Spotify 2026 `GET /v1/playlists/{id}/items` first,
    /// falling back to `GET /v1/playlists/{id}/tracks` on HTTP 404/405.
    func getPlaylistTracks(
        playlistId: String,
        limit: Int,
        keychain: KeychainStore,
        settings: JarvisSettings
    ) async throws -> HttpApiResponse {
        let primaryResp = try await send(
            method: "GET",
            urlString: Self.playlistItemsPrimaryUrl(playlistId: playlistId, limit: limit),
            body: nil,
            contentType: nil,
            keychain: keychain,
            settings: settings
        )
        if primaryResp.status == 404 || primaryResp.status == 405 {
            return try await send(
                method: "GET",
                urlString: Self.playlistItemsFallbackUrl(playlistId: playlistId, limit: limit),
                body: nil,
                contentType: nil,
                keychain: keychain,
                settings: settings
            )
        }
        return primaryResp
    }

    /// Adds track URIs to a playlist using Spotify 2026 `POST /v1/playlists/{id}/items` first
    /// (chunked by 100 URIs), falling back to `POST /v1/playlists/{id}/tracks` on HTTP 404/405.
    func addTracksToPlaylist(
        playlistId: String,
        uris: [String],
        keychain: KeychainStore,
        settings: JarvisSettings
    ) async throws -> HttpApiResponse {
        var seen = Set<String>()
        var cleanUris: [String] = []
        for raw in uris {
            let norm = Self.normalizeTrackUri(raw)
            if !norm.isEmpty && seen.insert(norm).inserted {
                cleanUris.append(norm)
            }
        }
        guard !cleanUris.isEmpty else {
            return HttpApiResponse(status: 400, data: Data("{\"error\":{\"message\":\"No valid Spotify track URIs provided.\"}}".utf8))
        }
        var lastResp = HttpApiResponse(status: 201, data: Data())
        var idx = 0
        while idx < cleanUris.count {
            let end = min(idx + 100, cleanUris.count)
            let chunk = Array(cleanUris[idx..<end])
            let payload: [String: [String]] = ["uris": chunk]
            let data = try JSONSerialization.data(withJSONObject: payload)
            let primaryResp = try await send(
                method: "POST",
                urlString: Self.addPlaylistItemsPrimaryUrl(playlistId: playlistId),
                body: data,
                contentType: "application/json",
                keychain: keychain,
                settings: settings
            )
            let chunkResp: HttpApiResponse
            if primaryResp.status == 404 || primaryResp.status == 405 {
                chunkResp = try await send(
                    method: "POST",
                    urlString: Self.addPlaylistItemsFallbackUrl(playlistId: playlistId),
                    body: data,
                    contentType: "application/json",
                    keychain: keychain,
                    settings: settings
                )
            } else {
                chunkResp = primaryResp
            }
            if !(200...299).contains(chunkResp.status) {
                return chunkResp
            }
            lastResp = chunkResp
            idx = end
        }
        return lastResp
    }

    /// Removes track URIs from a playlist using Spotify 2026 `DELETE /v1/playlists/{id}/items`
    /// (`{"items": [{"uri": ...}]}`), falling back to `DELETE /v1/playlists/{id}/tracks`
    /// (`{"tracks": [{"uri": ...}]}`) on HTTP 400/404/405.
    func removeTracksFromPlaylist(
        playlistId: String,
        uris: [String],
        keychain: KeychainStore,
        settings: JarvisSettings
    ) async throws -> HttpApiResponse {
        var seen = Set<String>()
        var cleanUris: [String] = []
        for raw in uris {
            let norm = Self.normalizeTrackUri(raw)
            if !norm.isEmpty && seen.insert(norm).inserted {
                cleanUris.append(norm)
            }
        }
        guard !cleanUris.isEmpty else {
            return HttpApiResponse(status: 400, data: Data("{\"error\":{\"message\":\"No valid Spotify track URIs provided to remove.\"}}".utf8))
        }
        var lastResp = HttpApiResponse(status: 200, data: Data())
        var idx = 0
        while idx < cleanUris.count {
            let end = min(idx + 100, cleanUris.count)
            let uriObjs = cleanUris[idx..<end].map { ["uri": $0] }
            let primaryData = try JSONSerialization.data(withJSONObject: ["items": uriObjs])
            let primaryResp = try await send(
                method: "DELETE",
                urlString: Self.addPlaylistItemsPrimaryUrl(playlistId: playlistId),
                body: primaryData,
                contentType: "application/json",
                keychain: keychain,
                settings: settings
            )
            let chunkResp: HttpApiResponse
            if primaryResp.status == 400 || primaryResp.status == 404 || primaryResp.status == 405 {
                let fallbackData = try JSONSerialization.data(withJSONObject: ["tracks": uriObjs])
                chunkResp = try await send(
                    method: "DELETE",
                    urlString: Self.addPlaylistItemsFallbackUrl(playlistId: playlistId),
                    body: fallbackData,
                    contentType: "application/json",
                    keychain: keychain,
                    settings: settings
                )
            } else {
                chunkResp = primaryResp
            }
            if !(200...299).contains(chunkResp.status) {
                return chunkResp
            }
            lastResp = chunkResp
            idx = end
        }
        return lastResp
    }

    /// Saves tracks to Liked Songs using Spotify 2026 `PUT /v1/me/library?uris=spotify:track:...` first,
    /// falling back to `PUT /v1/me/tracks?ids=...` on HTTP 400/404/405.
    func saveTracks(
        trackUrisOrIds: [String],
        keychain: KeychainStore,
        settings: JarvisSettings
    ) async throws -> HttpApiResponse {
        let normalizedUris = trackUrisOrIds.map { Self.normalizeTrackUri($0) }.filter { !$0.isEmpty }
        let primaryResp = try await send(
            method: "PUT",
            urlString: Self.saveLibraryPrimaryUrl(trackUris: normalizedUris),
            body: nil,
            contentType: nil,
            keychain: keychain,
            settings: settings
        )
        if primaryResp.status == 400 || primaryResp.status == 404 || primaryResp.status == 405 {
            let ids = trackUrisOrIds.map { Self.extractTrackId($0) }.filter { !$0.isEmpty }
            return try await send(
                method: "PUT",
                urlString: Self.saveTracksFallbackUrl(trackIds: ids),
                body: nil,
                contentType: nil,
                keychain: keychain,
                settings: settings
            )
        }
        return primaryResp
    }

    /// Removes tracks from Liked Songs using Spotify 2026 `DELETE /v1/me/library?uris=spotify:track:...` first,
    /// falling back to `DELETE /v1/me/tracks?ids=...` on HTTP 400/404/405.
    func removeTracks(
        trackUrisOrIds: [String],
        keychain: KeychainStore,
        settings: JarvisSettings
    ) async throws -> HttpApiResponse {
        let normalizedUris = trackUrisOrIds.map { Self.normalizeTrackUri($0) }.filter { !$0.isEmpty }
        let primaryResp = try await send(
            method: "DELETE",
            urlString: Self.saveLibraryPrimaryUrl(trackUris: normalizedUris),
            body: nil,
            contentType: nil,
            keychain: keychain,
            settings: settings
        )
        if primaryResp.status == 400 || primaryResp.status == 404 || primaryResp.status == 405 {
            let ids = trackUrisOrIds.map { Self.extractTrackId($0) }.filter { !$0.isEmpty }
            return try await send(
                method: "DELETE",
                urlString: Self.saveTracksFallbackUrl(trackIds: ids),
                body: nil,
                contentType: nil,
                keychain: keychain,
                settings: settings
            )
        }
        return primaryResp
    }

    /// Runs a full live diagnostic health check across Spotify OAuth, Profile, Playlists,
    /// Search, Player, Connect Devices, and Liked Songs (never logging tokens or secrets).
    func runFullHealthCheck(
        keychain: KeychainStore,
        settings: JarvisSettings
    ) async -> [IntegrationHealthCheck] {
        var checks: [IntegrationHealthCheck] = []
        do {
            _ = try await validAccessToken(keychain: keychain, settings: settings)
            checks.append(IntegrationHealthCheck(service: "Spotify OAuth Token", ok: true, detail: "Access token valid"))
        } catch {
            checks.append(IntegrationHealthCheck(service: "Spotify OAuth Token", ok: false, detail: error.localizedDescription))
            return checks
        }

        let probes: [(service: String, url: String, accept204: Bool)] = [
            ("Spotify Profile", "\(Self.apiBase)/me", false),
            ("Spotify Playlists", "\(Self.apiBase)/me/playlists?limit=1", false),
            ("Spotify Search", "\(Self.apiBase)/search?q=test&type=track&limit=1", false),
            ("Spotify Player", "\(Self.apiBase)/me/player", true),
            ("Spotify Connect Devices", "\(Self.apiBase)/me/player/devices", false),
            ("Spotify Liked Songs", "\(Self.apiBase)/me/tracks?limit=1", false)
        ]

        for probe in probes {
            do {
                let resp = try await send(
                    method: "GET",
                    urlString: probe.url,
                    body: nil,
                    contentType: nil,
                    keychain: keychain,
                    settings: settings
                )
                if (200...299).contains(resp.status) {
                    if probe.service == "Spotify Connect Devices",
                       let devs = resp.jsonDict()?["devices"] as? [[String: Any]] {
                        checks.append(IntegrationHealthCheck(service: probe.service, ok: true, detail: "\(devs.count) device(s) visible"))
                    } else {
                        checks.append(IntegrationHealthCheck(service: probe.service, ok: true, detail: "Ready"))
                    }
                } else if probe.accept204 && resp.status == 204 {
                    checks.append(IntegrationHealthCheck(service: probe.service, ok: true, detail: "Ready (idle)"))
                } else {
                    let info = resp.spotifyErrorInfo()
                    checks.append(IntegrationHealthCheck(service: probe.service, ok: false, detail: "HTTP \(resp.status): \(info.message)"))
                }
            } catch {
                checks.append(IntegrationHealthCheck(service: probe.service, ok: false, detail: error.localizedDescription))
            }
        }
        return checks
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

                var bodyDict: [String: Any] = [:]
                if !uri.isEmpty {
                    if uri.hasPrefix("spotify:track:") || uri.hasPrefix("spotify:episode:") {
                        bodyDict["uris"] = [uri]
                    } else {
                        bodyDict["context_uri"] = uri
                    }
                }
                let bodyData: Data? = bodyDict.isEmpty ? nil : try JSONSerialization.data(withJSONObject: bodyDict)

                let explicitId = GoogleToolsHelper.str(args, "device_id")
                let wantedName = GoogleToolsHelper.str(args, "device_name")
                let rawDeviceQuery = explicitId.isEmpty ? wantedName : explicitId
                let (localHints, expectedTypes) = await localDeviceIdentity(settings: settings)
                let wantsLocal = explicitId.isEmpty && SpotifyClient.isLocalDeviceQuery(wantedName, localNameHints: localHints)

                let devices = (try? await fetchDevices(client: client, keychain: ctx.keychain, settings: settings)) ?? []
                var targetDevice: SpotifyConnectDevice? = nil
                var targetDeviceId = explicitId
                var wokeLocalApp = false

                if !wantsLocal {
                    if targetDeviceId.isEmpty {
                        targetDevice = SpotifyClient.matchDevice(in: devices, query: rawDeviceQuery)
                        targetDeviceId = targetDevice?.id ?? ""
                        if targetDeviceId.isEmpty {
                            let avail = devices.map(\.name).joined(separator: ", ")
                            return .fail("No Spotify Connect device matched '\(rawDeviceQuery)'. Available: \(avail.isEmpty ? "none" : avail).")
                        }
                    }
                } else {
                    targetDevice = SpotifyClient.findLocalDevice(in: devices, localNameHints: localHints, expectedTypes: expectedTypes)
                    if let local = targetDevice {
                        targetDeviceId = local.id
                    } else if uri.isEmpty && query.isEmpty && wantedName.isEmpty,
                              let active = devices.first(where: { $0.isActive }) {
                        targetDevice = active
                        targetDeviceId = active.id
                    } else {
                        // Local Spotify app is closed/asleep: wake it inside a short background task,
                        // poll Connect briefly for this iPhone/iPad, and never hijack an idle TV/FireTV!
                        let (wokeDev, launched) = await wakeAndPollLocalDevice(
                            client: client,
                            keychain: ctx.keychain,
                            settings: settings,
                            localHints: localHints,
                            expectedTypes: expectedTypes
                        )
                        wokeLocalApp = launched
                        if let wokeDev {
                            targetDevice = wokeDev
                            targetDeviceId = wokeDev.id
                        } else {
                            let msg = await SpotifyClient.openSpotifyFallback(
                                uri: uri.isEmpty ? nil : uri,
                                query: query.isEmpty ? nil : query,
                                reasonNote: "No active local Spotify Connect device was awake on this device."
                            )
                            return .ok(msg)
                        }
                    }
                }

                let devParam = targetDeviceId.isEmpty ? "" : "?device_id=\(GoogleToolsHelper.urlQueryEncode(targetDeviceId))"
                var resp = try await client.send(method: "PUT", urlString: "\(SpotifyClient.apiBase)/me/player/play\(devParam)", body: bodyData, contentType: bodyData == nil ? nil : "application/json", keychain: ctx.keychain, settings: settings)

                if wantsLocal && !SpotifyClient.isPremiumRequired(resp) && (SpotifyClient.isNoActiveDevice(resp) || resp.status == 502 || resp.status == 503) {
                    if !wokeLocalApp {
                        let (wokeDev, launched) = await wakeAndPollLocalDevice(
                            client: client,
                            keychain: ctx.keychain,
                            settings: settings,
                            localHints: localHints,
                            expectedTypes: expectedTypes
                        )
                        wokeLocalApp = launched
                        if let wokeDev {
                            targetDevice = wokeDev
                            targetDeviceId = wokeDev.id
                        }
                    }
                    if !targetDeviceId.isEmpty {
                        try? await Task.sleep(nanoseconds: 450_000_000)
                        let retryParam = "?device_id=\(GoogleToolsHelper.urlQueryEncode(targetDeviceId))"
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
                let devSuffix = targetDevice.map { " on \($0.name)" } ?? ""
                if !resolvedLabel.isEmpty {
                    return .ok("Playing \(resolvedLabel) on Spotify\(devSuffix).")
                }
                return .ok(uri.isEmpty ? "Resumed Spotify playback\(devSuffix)." : "Playing \(uri) on Spotify\(devSuffix).")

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
                let explicitId = GoogleToolsHelper.str(args, "device_id")
                let wantedName = GoogleToolsHelper.str(args, "device_name")
                var targetId = try await resolveDeviceId(args: args, client: client, keychain: ctx.keychain, settings: settings)
                if targetId.isEmpty && explicitId.isEmpty && !wantedName.isEmpty {
                    let (localHints, expectedTypes) = await localDeviceIdentity(settings: settings)
                    if SpotifyClient.isLocalDeviceQuery(wantedName, localNameHints: localHints) {
                        let (wokeDev, _) = await wakeAndPollLocalDevice(
                            client: client,
                            keychain: ctx.keychain,
                            settings: settings,
                            localHints: localHints,
                            expectedTypes: expectedTypes
                        )
                        targetId = wokeDev?.id ?? ""
                    }
                }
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

    private func localDeviceIdentity(settings: JarvisSettings) async -> (hints: [String], expectedTypes: [String]) {
        await MainActor.run {
            let sysName = UIDevice.current.name.trimmingCharacters(in: .whitespacesAndNewlines)
            let custom = settings.deviceName.trimmingCharacters(in: .whitespacesAndNewlines)
            let hints = [sysName, custom].filter { !$0.isEmpty }
            let types = UIDevice.current.userInterfaceIdiom == .pad
                ? ["Tablet", "Smartphone"]
                : ["Smartphone", "Tablet"]
            return (hints, types)
        }
    }

    private func wakeAndPollLocalDevice(
        client: SpotifyClient,
        keychain: KeychainStore,
        settings: JarvisSettings,
        localHints: [String],
        expectedTypes: [String]
    ) async -> (SpotifyConnectDevice?, Bool) {
        let bgTask = await MainActor.run { SpotifyWakeBackgroundTask() }
        let launched = await SpotifyClient.wakeLocalSpotifyApp()
        guard launched else {
            await MainActor.run { bgTask.end() }
            return (nil, false)
        }
        for attempt in 0..<8 {
            let waitNs: UInt64 = attempt == 0 ? 800_000_000 : 450_000_000
            try? await Task.sleep(nanoseconds: waitNs)
            if let polled = try? await fetchDevices(client: client, keychain: keychain, settings: settings),
               let found = SpotifyClient.findLocalDevice(in: polled, localNameHints: localHints, expectedTypes: expectedTypes) {
                await MainActor.run { bgTask.end() }
                return (found, true)
            }
        }
        await MainActor.run { bgTask.end() }
        return (nil, true)
    }

    private func fetchDevices(
        client: SpotifyClient,
        keychain: KeychainStore,
        settings: JarvisSettings
    ) async throws -> [SpotifyConnectDevice] {
        let resp = try await client.send(method: "GET", urlString: "\(SpotifyClient.apiBase)/me/player/devices", body: nil, contentType: nil, keychain: keychain, settings: settings)
        guard (200...299).contains(resp.status) else {
            throw SpotifyApiError.apiError(resp.status, resp.spotifyErrorInfo().message)
        }
        let arr = (resp.jsonDict()?["devices"] as? [[String: Any]]) ?? []
        return arr.compactMap { d -> SpotifyConnectDevice? in
            guard let id = d["id"] as? String, !id.isEmpty else { return nil }
            let name = (d["name"] as? String) ?? id
            let type = (d["type"] as? String) ?? "Device"
            let active = (d["is_active"] as? Bool) ?? false
            let vol = d["volume_percent"] as? Int
            return SpotifyConnectDevice(id: id, name: name, type: type, isActive: active, volumePercent: vol)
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
        let wantedName = GoogleToolsHelper.str(args, "device_name")
        guard !wantedName.isEmpty else { return "" }
        let devices = try await fetchDevices(client: client, keychain: keychain, settings: settings)
        return SpotifyClient.matchDevice(in: devices, query: wantedName)?.id ?? ""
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
        let url = "\(SpotifyClient.apiBase)/search?q=\(GoogleToolsHelper.urlQueryEncode(query))&type=track,playlist,album&limit=5"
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
           let best = SpotifyClient.selectBestTrackItem(from: items, query: query),
           let uri = best["uri"] as? String {
            let name = (best["name"] as? String) ?? query
            let artists = ((best["artists"] as? [[String: Any]]) ?? []).compactMap { $0["name"] as? String }.joined(separator: ", ")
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

// MARK: - 2. spotify_library & AI Playlist Planner (v6.11.0)

struct SpotifyPlannedTrack: Sendable, Equatable {
    let title: String
    let artist: String
    let reason: String
    let uri: String

    init(title: String, artist: String = "", reason: String = "", uri: String = "") {
        self.title = title
        self.artist = artist
        self.reason = reason
        self.uri = uri
    }
}

struct SpotifyPlaylistPlan: Sendable, Equatable {
    let title: String
    let description: String
    let vibeSummary: String
    let energyArc: String
    let tracks: [SpotifyPlannedTrack]
}

struct SpotifyResolvedTrack: Sendable, Equatable {
    let uri: String
    let name: String
    let artists: String
    let requestedTitle: String
    let requestedArtist: String
    let reason: String
}

struct SpotifyLibraryTool: JarvisTool {
    static let defaultPlaylistTrackCount = 15
    static let minPlaylistTrackCount = 5
    static let maxPlaylistTrackCount = 40
    static let maxParallelSearchBatch = 5

    static let unwantedCoverMarkers: [String] = [
        "karaoke", "tribute", "instrumental", "lullaby", "ringtone", "8-bit",
        "8 bit", "chipmunk", "sped up", "slowed", "reverb", "cover version",
        "originally performed by", "made famous by", "piano version", "music box"
    ]

    static let playlistPlannerSystemPrompt =
        "You are J.A.R.V.I.S., an expert music curator and DJ designing cohesive, real Spotify playlists. " +
        "Recommend ONLY real, widely available songs on Spotify with exact official track titles and primary artist names. " +
        "Never invent fake tracks, never repeat songs, respect pacing/energy arc, and return ONLY valid raw JSON with zero markdown."

    let spec = ToolSpec(
        name: "spotify_library",
        description: "Search Spotify, plan & create AI-curated playlists from a brief + taste profile, batch add/remove playlist tracks, manage Liked Songs, and inspect top/recent music.",
        riskLevel: .safe,
        params: [
            ToolParamSpec("action", "string", "Spotify library or playlist-planner operation.", required: true, enumValues: ["plan_playlist", "create_curated_playlist", "search", "playlists", "playlist_tracks", "create_playlist", "add_to_playlist", "remove_from_playlist", "liked_songs", "like_current", "save_track", "remove_track", "recent", "recently_played", "top_tracks", "top_artists", "profile"]),
            ToolParamSpec("prompt", "string", "Playlist brief: mood, genres, eras, activity, or seed artists (for plan_playlist / create_curated_playlist)."),
            ToolParamSpec("query", "string", "Search query, playlist brief fallback, or track lookup."),
            ToolParamSpec("type", "string", "Comma-separated search types (track, artist, album, playlist; default 'track,artist,playlist')."),
            ToolParamSpec("playlist_id", "string", "Spotify playlist ID (optional when 'playlist_name' or 'name' is provided)."),
            ToolParamSpec("playlist_name", "string", "Playlist name for plan/create or natural lookup for playlist_tracks/add/remove."),
            ToolParamSpec("name", "string", "Alias for 'playlist_name'."),
            ToolParamSpec("description", "string", "Optional playlist description."),
            ToolParamSpec("tracks_json", "string", "Optional JSON array of tracks ({title, artist} or 'Artist - Track' or Spotify URIs) for batch create/add/remove."),
            ToolParamSpec("track_uris", "string", "Optional comma-separated Spotify track URIs for batch add/remove."),
            ToolParamSpec("track_uri", "string", "Single Spotify track URI or ID for add/remove/save_track."),
            ToolParamSpec("track_count", "integer", "Target song count for plan_playlist / create_curated_playlist (5-40, default 15)."),
            ToolParamSpec("use_taste_profile", "boolean", "Personalize planned playlists with Spotify top tracks/artists & recent plays (default true)."),
            ToolParamSpec("energy_arc", "string", "Optional pacing arc for planned playlists.", enumValues: ["steady", "build_up", "cooldown", "wave"]),
            ToolParamSpec("auto_play", "boolean", "Immediately start playing the created playlist (default false)."),
            ToolParamSpec("is_public", "boolean", "Whether a newly created playlist is public (default false)."),
            ToolParamSpec("device", "string", "Optional Spotify Connect device name when auto_play=true."),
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
            case "plan_playlist":
                return try await executePlanPlaylist(args: args, client: client, ctx: ctx, settings: settings)

            case "create_curated_playlist":
                return try await executeCreateCuratedPlaylist(args: args, client: client, ctx: ctx, settings: settings)

            case "profile":
                let resp = try await client.send(method: "GET", urlString: "\(SpotifyClient.apiBase)/me", body: nil, contentType: nil, keychain: ctx.keychain, settings: settings)
                guard (200...299).contains(resp.status), let dict = resp.jsonDict() else {
                    return .fail("Could not fetch Spotify profile: \(resp.spotifyErrorInfo().message)")
                }
                let name = (dict["display_name"] as? String) ?? (dict["id"] as? String) ?? "Spotify User"
                let rawTier = ((dict["product"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
                let tierLabel = rawTier.isEmpty ? "Connected" : rawTier.capitalized
                let country = (dict["country"] as? String) ?? ""
                return .ok("Spotify Profile: \(name) | Status: \(tierLabel)\(country.isEmpty ? "" : " | Region: \(country)")")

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
                    let count = SpotifyClient.extractPlaylistTrackCount(from: p)
                    return "- \(name) (\(count) tracks) [id: \(id), uri: spotify:playlist:\(id)]"
                }
                return .ok("Spotify Playlists (\(items.count)):\n" + lines.joined(separator: "\n"))

            case "playlist_tracks":
                let playlistId = try await resolvePlaylistId(args: args, client: client, keychain: ctx.keychain, settings: settings)
                guard !playlistId.isEmpty else { return .fail("Provide 'playlist_id' or matching 'playlist_name'/'name'.") }
                let resp = try await client.getPlaylistTracks(playlistId: playlistId, limit: limit, keychain: ctx.keychain, settings: settings)
                guard (200...299).contains(resp.status) else {
                    return .fail("Could not read playlist tracks: \(resp.spotifyErrorInfo().message)")
                }
                let items = (resp.jsonDict()?["items"] as? [[String: Any]]) ?? []
                let tracks = items.compactMap { SpotifyClient.extractPlaylistTrackObject(from: $0) }
                if tracks.isEmpty { return .ok("Playlist \(playlistId) has no tracks.") }
                return .ok("Playlist tracks (\(tracks.count)):\n" + tracks.map { Self.formatTrackLine($0) }.joined(separator: "\n"))

            case "create_playlist":
                let pName = GoogleToolsHelper.str(args, "playlist_name")
                let altName = GoogleToolsHelper.str(args, "name")
                let fallbackTitle = GoogleToolsHelper.str(args, "query")
                let finalName = !pName.isEmpty ? pName : (!altName.isEmpty ? altName : fallbackTitle)
                guard !finalName.isEmpty else { return .fail("Provide 'playlist_name' or 'name' to create a Spotify playlist.") }
                let resp = try await client.createPlaylist(
                    name: finalName,
                    description: GoogleToolsHelper.str(args, "description"),
                    isPublic: GoogleToolsHelper.bool(args, "is_public", fallback: false),
                    keychain: ctx.keychain,
                    settings: settings
                )
                guard (200...299).contains(resp.status), let created = resp.jsonDict() else {
                    return .fail("Could not create playlist: \(resp.spotifyErrorInfo().message)")
                }
                let newId = (created["id"] as? String) ?? ""
                return .ok("Created Spotify playlist '\(finalName)' (playlist_id: \(newId), uri: spotify:playlist:\(newId)).")

            case "add_to_playlist":
                let playlistId = try await resolvePlaylistId(args: args, client: client, keychain: ctx.keychain, settings: settings)
                guard !playlistId.isEmpty else { return .fail("Provide 'playlist_id' or matching 'playlist_name'/'name'.") }
                let candidates = Self.parseTracksInput(
                    tracksJson: GoogleToolsHelper.str(args, "tracks_json"),
                    trackUris: GoogleToolsHelper.str(args, "track_uris"),
                    singleUri: GoogleToolsHelper.str(args, "track_uri"),
                    singleQuery: GoogleToolsHelper.str(args, "query")
                )
                guard !candidates.isEmpty else {
                    return .fail("Provide 'track_uri', 'track_uris', 'tracks_json', or 'query' for the track(s) to add.")
                }
                let (resolved, missed) = await resolveTracksParallel(candidates: candidates, client: client, keychain: ctx.keychain, settings: settings)
                guard !resolved.isEmpty else {
                    return .fail("Could not match any requested track(s) on Spotify.")
                }
                let uris = resolved.map { $0.uri }
                let resp = try await client.addTracksToPlaylist(playlistId: playlistId, uris: uris, keychain: ctx.keychain, settings: settings)
                guard (200...299).contains(resp.status) else {
                    return .fail("Could not add track(s) to playlist: \(resp.spotifyErrorInfo().message)")
                }
                if resolved.count == 1 {
                    let t = resolved[0]
                    let label = t.name.isEmpty ? t.uri : "'\(t.name)'\(t.artists.isEmpty ? "" : " by \(t.artists)")"
                    return .ok("Added \(label) to Spotify playlist \(playlistId).")
                }
                let missNote = missed.isEmpty ? "" : " (\(missed.count) unmatched)"
                return .ok("Added \(resolved.count) tracks to Spotify playlist \(playlistId)\(missNote).")

            case "remove_from_playlist":
                let playlistId = try await resolvePlaylistId(args: args, client: client, keychain: ctx.keychain, settings: settings)
                guard !playlistId.isEmpty else { return .fail("Provide 'playlist_id' or matching 'playlist_name'/'name'.") }
                let candidates = Self.parseTracksInput(
                    tracksJson: GoogleToolsHelper.str(args, "tracks_json"),
                    trackUris: GoogleToolsHelper.str(args, "track_uris"),
                    singleUri: GoogleToolsHelper.str(args, "track_uri"),
                    singleQuery: GoogleToolsHelper.str(args, "query")
                )
                guard !candidates.isEmpty else {
                    return .fail("Provide 'track_uri', 'track_uris', 'tracks_json', or 'query' to remove.")
                }
                var existingTracks: [[String: Any]] = []
                if let plResp = try? await client.getPlaylistTracks(playlistId: playlistId, limit: 50, keychain: ctx.keychain, settings: settings),
                   (200...299).contains(plResp.status),
                   let rows = plResp.jsonDict()?["items"] as? [[String: Any]] {
                    existingTracks = rows.compactMap { SpotifyClient.extractPlaylistTrackObject(from: $0) }
                }
                var seenRm = Set<String>()
                var urisToRemove: [String] = []
                var unresolved: [SpotifyPlannedTrack] = []
                for cand in candidates {
                    let direct = SpotifyClient.normalizeTrackUri(cand.uri)
                    if !direct.isEmpty {
                        if seenRm.insert(direct).inserted { urisToRemove.append(direct) }
                        continue
                    }
                    if let matched = Self.selectBestPlannedTrackCandidate(existingTracks, expectedTitle: cand.title, expectedArtist: cand.artist),
                       Self.scoreTrackCandidate(matched, expectedTitle: cand.title, expectedArtist: cand.artist) > 25,
                       let u = matched["uri"] as? String, !u.isEmpty {
                        if seenRm.insert(u).inserted { urisToRemove.append(u) }
                    } else {
                        unresolved.append(cand)
                    }
                }
                if !unresolved.isEmpty {
                    let (resolved, _) = await resolveTracksParallel(candidates: unresolved, client: client, keychain: ctx.keychain, settings: settings)
                    for r in resolved where seenRm.insert(r.uri).inserted {
                        urisToRemove.append(r.uri)
                    }
                }
                guard !urisToRemove.isEmpty else {
                    return .fail("Could not find matching track(s) in Spotify playlist \(playlistId).")
                }
                let resp = try await client.removeTracksFromPlaylist(playlistId: playlistId, uris: urisToRemove, keychain: ctx.keychain, settings: settings)
                guard (200...299).contains(resp.status) else {
                    return .fail("Could not remove track(s) from playlist: \(resp.spotifyErrorInfo().message)")
                }
                return .ok(urisToRemove.count == 1 ? "Removed 1 track from Spotify playlist \(playlistId)." : "Removed \(urisToRemove.count) tracks from Spotify playlist \(playlistId).")

            case "liked_songs":
                let resp = try await client.send(method: "GET", urlString: "\(SpotifyClient.apiBase)/me/tracks?limit=\(limit)", body: nil, contentType: nil, keychain: ctx.keychain, settings: settings)
                guard (200...299).contains(resp.status) else {
                    return .fail("Could not read Liked Songs: \(resp.spotifyErrorInfo().message)")
                }
                let items = (resp.jsonDict()?["items"] as? [[String: Any]]) ?? []
                let tracks = items.compactMap { SpotifyClient.extractPlaylistTrackObject(from: $0) }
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
                let curUri = (item["uri"] as? String) ?? curId
                let likeResp = try await client.saveTracks(trackUrisOrIds: [curUri], keychain: ctx.keychain, settings: settings)
                guard (200...299).contains(likeResp.status) || likeResp.status == 204 else {
                    return .fail("Could not save current track: \(likeResp.spotifyErrorInfo().message)")
                }
                return .ok("Saved '\(curName)' to your Liked Songs.")

            case "save_track", "remove_track":
                let trackUri = try await resolveTrackUri(args: args, client: client, keychain: ctx.keychain, settings: settings)
                let trackId = SpotifyClient.extractTrackId(trackUri)
                guard !trackId.isEmpty else { return .fail("Provide 'track_uri' or 'query' for the track.") }
                let resp: HttpApiResponse
                if action == "save_track" {
                    resp = try await client.saveTracks(trackUrisOrIds: [trackUri], keychain: ctx.keychain, settings: settings)
                } else {
                    resp = try await client.removeTracks(trackUrisOrIds: [trackUri], keychain: ctx.keychain, settings: settings)
                }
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
            return SpotifyClient.extractPlaylistId(explicit)
        }
        let pName = GoogleToolsHelper.str(args, "playlist_name")
        let altName = GoogleToolsHelper.str(args, "name")
        let wanted = (pName.isEmpty ? altName : pName).lowercased()
        guard !wanted.isEmpty else { return "" }
        let resp = try await client.send(method: "GET", urlString: "\(SpotifyClient.apiBase)/me/playlists?limit=50", body: nil, contentType: nil, keychain: keychain, settings: settings)
        guard (200...299).contains(resp.status),
              let items = resp.jsonDict()?["items"] as? [[String: Any]] else {
            return ""
        }
        if let exact = items.first(where: { (($0["name"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines).lowercased() == wanted }),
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

    // MARK: - AI Playlist Planning & One-Shot Curated Creation (v6.11.0)

    private func executePlanPlaylist(
        args: [String: Any],
        client: SpotifyClient,
        ctx: ToolRuntimeContext,
        settings: JarvisSettings
    ) async throws -> ToolExecutionOutput {
        let promptArg = GoogleToolsHelper.str(args, "prompt")
        let queryArg = GoogleToolsHelper.str(args, "query")
        let nameArg = GoogleToolsHelper.str(args, "playlist_name").isEmpty
            ? GoogleToolsHelper.str(args, "name")
            : GoogleToolsHelper.str(args, "playlist_name")
        let brief = !promptArg.isEmpty ? promptArg : (!queryArg.isEmpty ? queryArg : nameArg)
        guard !brief.isEmpty else {
            return .fail("Provide a 'prompt' (mood, genre, activity, or seed artists) to plan a playlist.")
        }
        let trackCount = max(
            Self.minPlaylistTrackCount,
            min(Self.maxPlaylistTrackCount, GoogleToolsHelper.int(args, "track_count", fallback: Self.defaultPlaylistTrackCount))
        )
        let useTaste = GoogleToolsHelper.bool(args, "use_taste_profile", fallback: true)
        let energyArc = GoogleToolsHelper.str(args, "energy_arc").lowercased()

        let (plan, tasteUsed, err) = await generatePlaylistPlan(
            client: client,
            ctx: ctx,
            settings: settings,
            brief: brief,
            requestedName: nameArg,
            trackCount: trackCount,
            useTasteProfile: useTaste,
            energyArc: energyArc
        )
        guard let validPlan = plan, !validPlan.tracks.isEmpty else {
            return .fail(err.isEmpty ? "Could not generate a playlist plan for '\(brief)'." : err)
        }

        let compactPayload: [[String: String]] = validPlan.tracks.map { ["title": $0.title, "artist": $0.artist] }
        let compactJson = (try? JSONSerialization.data(withJSONObject: compactPayload))
            .flatMap { String(data: $0, encoding: .utf8) } ?? "[]"

        var lines: [String] = ["Planned Spotify playlist: '\(validPlan.title)' (\(validPlan.tracks.count) tracks)"]
        if !validPlan.description.isEmpty { lines.append("Description: \(validPlan.description)") }
        if !validPlan.vibeSummary.isEmpty { lines.append("Vibe / Arc: \(validPlan.vibeSummary)") }
        if tasteUsed { lines.append("Personalized with your Spotify listening profile.") }
        lines.append("")
        for (i, t) in validPlan.tracks.enumerated() {
            let art = t.artist.isEmpty ? "" : " — \(t.artist)"
            let rsn = t.reason.isEmpty ? "" : " (\(t.reason))"
            lines.append("\(i + 1). \(t.title)\(art)\(rsn)")
        }
        lines.append("")
        lines.append("READY_TO_CREATE_TRACKS_JSON: \(compactJson)")
        lines.append("Ask the user for tweaks, or call spotify_library(action='create_curated_playlist', name=..., description=..., tracks_json=...) to create it on Spotify.")
        return .ok(lines.joined(separator: "\n"))
    }

    private func executeCreateCuratedPlaylist(
        args: [String: Any],
        client: SpotifyClient,
        ctx: ToolRuntimeContext,
        settings: JarvisSettings
    ) async throws -> ToolExecutionOutput {
        let explicit = Self.parseTracksInput(
            tracksJson: GoogleToolsHelper.str(args, "tracks_json"),
            trackUris: GoogleToolsHelper.str(args, "track_uris"),
            singleUri: GoogleToolsHelper.str(args, "track_uri"),
            singleQuery: ""
        )
        let promptArg = GoogleToolsHelper.str(args, "prompt")
        let queryArg = GoogleToolsHelper.str(args, "query")
        let brief = !promptArg.isEmpty ? promptArg : queryArg
        let reqName = GoogleToolsHelper.str(args, "playlist_name").isEmpty
            ? GoogleToolsHelper.str(args, "name")
            : GoogleToolsHelper.str(args, "playlist_name")
        let reqDesc = GoogleToolsHelper.str(args, "description")
        let trackCount = max(
            Self.minPlaylistTrackCount,
            min(Self.maxPlaylistTrackCount, GoogleToolsHelper.int(args, "track_count", fallback: Self.defaultPlaylistTrackCount))
        )
        let useTaste = GoogleToolsHelper.bool(args, "use_taste_profile", fallback: true)
        let energyArc = GoogleToolsHelper.str(args, "energy_arc").lowercased()
        let isPublic = GoogleToolsHelper.bool(args, "is_public", fallback: false)
        let autoPlay = GoogleToolsHelper.bool(args, "auto_play", fallback: false)
        let deviceHint = GoogleToolsHelper.str(args, "device")

        let finalTitle: String
        let finalDesc: String
        let candidates: [SpotifyPlannedTrack]

        if !explicit.isEmpty {
            candidates = Array(explicit.prefix(Self.maxPlaylistTrackCount))
            finalTitle = !reqName.isEmpty ? reqName : (!brief.isEmpty ? String(brief.prefix(60)) : "J.A.R.V.I.S. Curated Mix")
            finalDesc = !reqDesc.isEmpty ? reqDesc : (!brief.isEmpty ? String("Curated by J.A.R.V.I.S. — \(brief)".prefix(280)) : "Curated by J.A.R.V.I.S.")
        } else {
            let planBrief = !brief.isEmpty ? brief : reqName
            guard !planBrief.isEmpty else {
                return .fail("Provide either 'prompt' (mood/theme brief) or 'tracks_json' to create a curated playlist.")
            }
            let (plan, _, err) = await generatePlaylistPlan(
                client: client,
                ctx: ctx,
                settings: settings,
                brief: planBrief,
                requestedName: reqName,
                trackCount: trackCount,
                useTasteProfile: useTaste,
                energyArc: energyArc
            )
            guard let validPlan = plan, !validPlan.tracks.isEmpty else {
                return .fail(err.isEmpty ? "Could not design tracks for '\(planBrief)'." : err)
            }
            candidates = validPlan.tracks
            finalTitle = !reqName.isEmpty ? reqName : (validPlan.title.isEmpty ? "J.A.R.V.I.S. Curated Mix" : validPlan.title)
            finalDesc = !reqDesc.isEmpty ? reqDesc : (validPlan.description.isEmpty ? "Curated by J.A.R.V.I.S." : validPlan.description)
        }

        let (resolved, missed) = await resolveTracksParallel(candidates: candidates, client: client, keychain: ctx.keychain, settings: settings)
        guard !resolved.isEmpty else {
            return .fail("Could not resolve any planned tracks on Spotify for '\(finalTitle)'.")
        }

        let createResp = try await client.createPlaylist(
            name: finalTitle,
            description: finalDesc,
            isPublic: isPublic,
            keychain: ctx.keychain,
            settings: settings
        )
        guard (200...299).contains(createResp.status), let created = createResp.jsonDict() else {
            return .fail("Could not create playlist '\(finalTitle)': \(createResp.spotifyErrorInfo().message)")
        }
        let pid = (created["id"] as? String) ?? ""
        let puri = ((created["uri"] as? String) ?? "").isEmpty ? (pid.isEmpty ? "" : "spotify:playlist:\(pid)") : ((created["uri"] as? String) ?? "")
        let purl = ((created["external_urls"] as? [String: Any])?["spotify"] as? String) ?? ""

        let addResp = try await client.addTracksToPlaylist(
            playlistId: pid,
            uris: resolved.map { $0.uri },
            keychain: ctx.keychain,
            settings: settings
        )
        guard (200...299).contains(addResp.status) else {
            return .fail("Created playlist '\(finalTitle)' (id: \(pid)), but adding tracks failed: \(addResp.spotifyErrorInfo().message)")
        }

        var autoPlayNote = ""
        if autoPlay && !puri.isEmpty {
            var playArgs: [String: Any] = ["action": "play", "uri": puri]
            if !deviceHint.isEmpty {
                playArgs["device_name"] = deviceHint
                playArgs["device"] = deviceHint
            }
            let playOut = await SpotifyControlTool().execute(args: playArgs, ctx: ctx)
            autoPlayNote = playOut.success ? playOut.message : "Playback note: \(playOut.message)"
        }

        var lines: [String] = ["Created Spotify playlist '\(finalTitle)' with \(resolved.count) tracks (id: \(pid), uri: \(puri))."]
        if !purl.isEmpty { lines.append("URL: \(purl)") }
        if !missed.isEmpty { lines.append("Skipped \(missed.count) unmatched suggestion(s).") }
        for (idx, t) in resolved.prefix(8).enumerated() {
            lines.append("\(idx + 1). \(t.name) — \(t.artists)")
        }
        if resolved.count > 8 {
            lines.append("...and \(resolved.count - 8) more track(s).")
        }
        if !autoPlayNote.isEmpty { lines.append(autoPlayNote) }
        return .ok(lines.joined(separator: "\n"))
    }

    private func fetchTasteContext(
        client: SpotifyClient,
        keychain: KeychainStore,
        settings: JarvisSettings
    ) async -> String {
        async let topTracksResp = try? client.send(
            method: "GET",
            urlString: "\(SpotifyClient.apiBase)/me/top/tracks?time_range=medium_term&limit=15",
            body: nil,
            contentType: nil,
            keychain: keychain,
            settings: settings
        )
        async let topArtistsResp = try? client.send(
            method: "GET",
            urlString: "\(SpotifyClient.apiBase)/me/top/artists?time_range=medium_term&limit=12",
            body: nil,
            contentType: nil,
            keychain: keychain,
            settings: settings
        )
        async let recentResp = try? client.send(
            method: "GET",
            urlString: "\(SpotifyClient.apiBase)/me/player/recently-played?limit=12",
            body: nil,
            contentType: nil,
            keychain: keychain,
            settings: settings
        )
        let (tt, ta, rec) = await (topTracksResp, topArtistsResp, recentResp)
        return Self.buildTasteContextSummary(
            topTracks: tt?.jsonDict(),
            topArtists: ta?.jsonDict(),
            recentlyPlayed: rec?.jsonDict()
        )
    }

    private func generatePlaylistPlan(
        client: SpotifyClient,
        ctx: ToolRuntimeContext,
        settings: JarvisSettings,
        brief: String,
        requestedName: String,
        trackCount: Int,
        useTasteProfile: Bool,
        energyArc: String
    ) async -> (SpotifyPlaylistPlan?, Bool, String) {
        let tasteSummary = useTasteProfile
            ? await fetchTasteContext(client: client, keychain: ctx.keychain, settings: settings)
            : ""
        let tasteUsed = !tasteSummary.isEmpty
        let prompt = Self.buildPlaylistPlannerPrompt(
            brief: brief,
            requestedName: requestedName,
            trackCount: trackCount,
            energyArc: energyArc,
            tasteSummary: tasteSummary
        )
        let rawJson: String
        do {
            rawJson = try await ctx.geminiFactory().analyzeImages(
                images: [],
                prompt: prompt,
                systemInstruction: Self.playlistPlannerSystemPrompt,
                responseMimeType: "application/json"
            )
        } catch {
            return (nil, tasteUsed, "Playlist planning failed: \(error.localizedDescription)")
        }
        guard let parsed = Self.parsePlaylistPlanJson(rawJson, fallbackName: requestedName.isEmpty ? String(brief.prefix(48)) : requestedName) else {
            return (nil, tasteUsed, "Playlist planner returned an unreadable response.")
        }
        let capped = SpotifyPlaylistPlan(
            title: parsed.title,
            description: parsed.description,
            vibeSummary: parsed.vibeSummary,
            energyArc: parsed.energyArc,
            tracks: Array(parsed.tracks.prefix(trackCount))
        )
        return (capped, tasteUsed, "")
    }

    private func resolveSingleTrack(
        candidate: SpotifyPlannedTrack,
        client: SpotifyClient,
        keychain: KeychainStore,
        settings: JarvisSettings
    ) async -> SpotifyResolvedTrack? {
        let title = candidate.title.trimmingCharacters(in: .whitespacesAndNewlines)
        let artist = candidate.artist.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !title.isEmpty || !artist.isEmpty else { return nil }

        let primaryQ = [title, artist].filter { !$0.isEmpty }.joined(separator: " ")
        var best: [String: Any]? = nil
        if let resp = try? await client.send(
            method: "GET",
            urlString: "\(SpotifyClient.apiBase)/search?q=\(GoogleToolsHelper.urlQueryEncode(primaryQ))&type=track&limit=5",
            body: nil,
            contentType: nil,
            keychain: keychain,
            settings: settings
        ), (200...299).contains(resp.status),
           let items = ((resp.jsonDict()?["tracks"] as? [String: Any])?["items"] as? [[String: Any]]) {
            best = Self.selectBestPlannedTrackCandidate(items, expectedTitle: title, expectedArtist: artist)
        }

        if best == nil && !title.isEmpty && !artist.isEmpty {
            if let resp = try? await client.send(
                method: "GET",
                urlString: "\(SpotifyClient.apiBase)/search?q=\(GoogleToolsHelper.urlQueryEncode(title))&type=track&limit=5",
                body: nil,
                contentType: nil,
                keychain: keychain,
                settings: settings
            ), (200...299).contains(resp.status),
               let items = ((resp.jsonDict()?["tracks"] as? [String: Any])?["items"] as? [[String: Any]]) {
                best = Self.selectBestPlannedTrackCandidate(items, expectedTitle: title, expectedArtist: artist)
            }
        }

        guard let picked = best, let uri = picked["uri"] as? String, !uri.isEmpty else { return nil }
        let name = ((picked["name"] as? String) ?? title).trimmingCharacters(in: .whitespacesAndNewlines)
        let artists = ((picked["artists"] as? [[String: Any]]) ?? []).compactMap { $0["name"] as? String }.joined(separator: ", ")
        return SpotifyResolvedTrack(
            uri: uri,
            name: name,
            artists: artists.isEmpty ? (artist.isEmpty ? "Unknown Artist" : artist) : artists,
            requestedTitle: title,
            requestedArtist: artist,
            reason: candidate.reason
        )
    }

    private func resolveTracksParallel(
        candidates: [SpotifyPlannedTrack],
        client: SpotifyClient,
        keychain: KeychainStore,
        settings: JarvisSettings
    ) async -> ([SpotifyResolvedTrack], [SpotifyPlannedTrack]) {
        var indexed: [(Int, SpotifyResolvedTrack?)] = []
        var offset = 0
        while offset < candidates.count {
            let end = min(offset + Self.maxParallelSearchBatch, candidates.count)
            let batchRange = offset..<end
            let batchResults = await withTaskGroup(of: (Int, SpotifyResolvedTrack?).self) { group in
                for idx in batchRange {
                    let cand = candidates[idx]
                    group.addTask {
                        let direct = SpotifyClient.normalizeTrackUri(cand.uri)
                        if !direct.isEmpty {
                            return (idx, SpotifyResolvedTrack(
                                uri: direct,
                                name: cand.title,
                                artists: cand.artist,
                                requestedTitle: cand.title,
                                requestedArtist: cand.artist,
                                reason: cand.reason
                            ))
                        }
                        let found = await self.resolveSingleTrack(candidate: cand, client: client, keychain: keychain, settings: settings)
                        return (idx, found)
                    }
                }
                var collected: [(Int, SpotifyResolvedTrack?)] = []
                for await pair in group {
                    collected.append(pair)
                }
                return collected
            }
            indexed.append(contentsOf: batchResults)
            offset = end
        }
        indexed.sort { $0.0 < $1.0 }
        var resolved: [SpotifyResolvedTrack] = []
        var missed: [SpotifyPlannedTrack] = []
        for (idx, item) in indexed {
            if let r = item {
                resolved.append(r)
            } else {
                missed.append(candidates[idx])
            }
        }
        return (Self.deduplicateResolvedTracks(resolved), missed)
    }

    // MARK: - Pure Static Playlist Helpers (Unit-Testable)

    static func buildTasteContextSummary(
        topTracks: [String: Any]?,
        topArtists: [String: Any]?,
        recentlyPlayed: [String: Any]?
    ) -> String {
        var artists: [String] = []
        if let items = topArtists?["items"] as? [[String: Any]] {
            for a in items.prefix(10) {
                if let n = (a["name"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines), !n.isEmpty, !artists.contains(n) {
                    artists.append(n)
                }
            }
        }
        var tracks: [String] = []
        if let items = topTracks?["items"] as? [[String: Any]] {
            for t in items.prefix(12) {
                let title = ((t["name"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
                let art = ((t["artists"] as? [[String: Any]]) ?? []).compactMap { $0["name"] as? String }.joined(separator: ", ")
                let line = art.isEmpty ? title : "\(title) — \(art)"
                if !title.isEmpty && !tracks.contains(line) { tracks.append(line) }
            }
        }
        var recent: [String] = []
        if let items = recentlyPlayed?["items"] as? [[String: Any]] {
            for row in items.prefix(8) {
                guard let t = row["track"] as? [String: Any] else { continue }
                let title = ((t["name"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
                let art = ((t["artists"] as? [[String: Any]]) ?? []).compactMap { $0["name"] as? String }.joined(separator: ", ")
                let line = art.isEmpty ? title : "\(title) — \(art)"
                if !title.isEmpty && !recent.contains(line) { recent.append(line) }
            }
        }
        var lines: [String] = []
        if !artists.isEmpty { lines.append("User's favorite Spotify artists: \(artists.joined(separator: ", "))") }
        if !tracks.isEmpty { lines.append("User's top Spotify tracks: \(tracks.joined(separator: "; "))") }
        if !recent.isEmpty { lines.append("Recently played: \(recent.joined(separator: "; "))") }
        return lines.joined(separator: "\n")
    }

    static func buildPlaylistPlannerPrompt(
        brief: String,
        requestedName: String = "",
        trackCount: Int = defaultPlaylistTrackCount,
        energyArc: String = "",
        tasteSummary: String = ""
    ) -> String {
        var lines: [String] = ["Design a cohesive Spotify playlist for this request: \(brief)"]
        if !requestedName.isEmpty { lines.append("Requested playlist title: \(requestedName)") }
        lines.append("Target track count: \(trackCount) songs.")
        if !energyArc.isEmpty { lines.append("Energy / pacing arc: \(energyArc).") }
        if !tasteSummary.isEmpty {
            lines.append("")
            lines.append("USER SPOTIFY TASTE PROFILE (blend subtly where it fits the brief; always prioritize the user's explicit genre/era/mood request):")
            lines.append(tasteSummary)
        }
        lines.append("")
        lines.append("Return ONLY a single raw JSON object with this exact shape:")
        lines.append("""
        {
          "title": "Short evocative playlist title",
          "description": "Crisp 1-sentence Spotify description (max 160 chars)",
          "vibe_summary": "Concise pacing/mood arc note (1 sentence)",
          "energy_arc": "steady|build_up|cooldown|wave",
          "tracks": [
            {"title": "Exact Song Title", "artist": "Primary Artist", "reason": "3-8 word fit note"}
          ]
        }
        """)
        lines.append("Rules:")
        lines.append("- Return exactly \(trackCount) distinct real tracks widely available on Spotify.")
        lines.append("- Limit any single artist to at most 2 tracks unless the user requested a single-artist playlist.")
        lines.append("- Sequence the tracks thoughtfully from opener to closer.")
        return lines.joined(separator: "\n")
    }

    static func parsePlaylistPlanJson(_ raw: String, fallbackName: String = "") -> SpotifyPlaylistPlan? {
        let cleaned = stripJsonFences(raw)
        guard !cleaned.isEmpty,
              let data = cleaned.data(using: .utf8),
              let obj = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] else {
            return nil
        }
        let rawTitle = ((obj["title"] as? String) ?? (obj["name"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        let title = !rawTitle.isEmpty ? rawTitle : (fallbackName.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? "J.A.R.V.I.S. Curated Mix" : fallbackName.trimmingCharacters(in: .whitespacesAndNewlines))
        let desc = String(((obj["description"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines).prefix(280))
        let vibe = ((obj["vibe_summary"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        let arc = ((obj["energy_arc"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        let rawTracks = (obj["tracks"] as? [Any]) ?? (obj["songs"] as? [Any]) ?? []
        var seen = Set<String>()
        var tracks: [SpotifyPlannedTrack] = []
        for entry in rawTracks {
            var parsed: SpotifyPlannedTrack? = nil
            if let dict = entry as? [String: Any] {
                let t = ((dict["title"] as? String) ?? (dict["name"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
                let a = ((dict["artist"] as? String) ?? (dict["artists"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
                let r = ((dict["reason"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
                let u = ((dict["uri"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
                if !t.isEmpty || !u.isEmpty {
                    parsed = SpotifyPlannedTrack(title: t, artist: a, reason: r, uri: u)
                }
            } else if let str = entry as? String {
                parsed = parseTrackLine(str)
            }
            guard let item = parsed else { continue }
            let key = "\(normalizeMatchText(item.title))|\(normalizeMatchText(item.artist))"
            if key != "|" && seen.insert(key).inserted {
                tracks.append(item)
            }
        }
        guard !tracks.isEmpty else { return nil }
        return SpotifyPlaylistPlan(title: title, description: desc, vibeSummary: vibe, energyArc: arc, tracks: tracks)
    }

    static func parseTracksInput(
        tracksJson: String = "",
        trackUris: String = "",
        singleUri: String = "",
        singleQuery: String = ""
    ) -> [SpotifyPlannedTrack] {
        var out: [SpotifyPlannedTrack] = []
        let cleaned = stripJsonFences(tracksJson)
        if !cleaned.isEmpty {
            if let data = cleaned.data(using: .utf8),
               let parsed = try? JSONSerialization.jsonObject(with: data) {
                let arr: [Any]?
                if let list = parsed as? [Any] {
                    arr = list
                } else if let dict = parsed as? [String: Any] {
                    arr = (dict["tracks"] as? [Any]) ?? (dict["songs"] as? [Any]) ?? (dict["uris"] as? [Any])
                } else {
                    arr = nil
                }
                if let list = arr {
                    for entry in list {
                        if let dict = entry as? [String: Any] {
                            let t = ((dict["title"] as? String) ?? (dict["name"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
                            let a = ((dict["artist"] as? String) ?? (dict["artists"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
                            let r = ((dict["reason"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
                            let u = ((dict["uri"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
                            if !t.isEmpty || !u.isEmpty {
                                out.append(SpotifyPlannedTrack(title: t, artist: a, reason: r, uri: u))
                            }
                        } else if let str = entry as? String, let p = parseTrackLine(str) {
                            out.append(p)
                        }
                    }
                }
            } else {
                for line in cleaned.components(separatedBy: CharacterSet(charactersIn: "\n;")) {
                    if let p = parseTrackLine(line) { out.append(p) }
                }
            }
        }
        let trimmedUris = trackUris.trimmingCharacters(in: .whitespacesAndNewlines)
        if !trimmedUris.isEmpty {
            for tok in trimmedUris.components(separatedBy: CharacterSet(charactersIn: ",;\n ")) {
                let norm = SpotifyClient.normalizeTrackUri(tok)
                if !norm.isEmpty { out.append(SpotifyPlannedTrack(title: "", artist: "", uri: norm)) }
            }
        }
        if out.isEmpty {
            let su = singleUri.trimmingCharacters(in: .whitespacesAndNewlines)
            if !su.isEmpty {
                out.append(SpotifyPlannedTrack(title: "", artist: "", uri: SpotifyClient.normalizeTrackUri(su)))
            } else if !singleQuery.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
                      let p = parseTrackLine(singleQuery) {
                out.append(p)
            }
        }
        return out
    }

    static func scoreTrackCandidate(_ item: [String: Any], expectedTitle: String, expectedArtist: String) -> Int {
        let itemName = ((item["name"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        let artistList = ((item["artists"] as? [[String: Any]]) ?? []).compactMap { ($0["name"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines) }.filter { !$0.isEmpty }
        let normName = normalizeMatchText(itemName)
        let normArtists = normalizeMatchText(artistList.joined(separator: ", "))
        let normExpTitle = normalizeMatchText(expectedTitle)
        let normExpArtist = normalizeMatchText(expectedArtist)

        var score = 0
        if !normExpTitle.isEmpty {
            if normName == normExpTitle {
                score += 55
            } else if normName.hasPrefix(normExpTitle) || normExpTitle.hasPrefix(normName) {
                score += 35
            } else if normName.contains(normExpTitle) || normExpTitle.contains(normName) {
                score += 24
            } else {
                let expW = Set(normExpTitle.split(separator: " ").filter { $0.count >= 2 })
                let itemW = Set(normName.split(separator: " ").filter { $0.count >= 2 })
                if !expW.isEmpty {
                    score += (expW.intersection(itemW).count * 24) / expW.count
                }
            }
        }

        if !normExpArtist.isEmpty {
            let normArtistNames = artistList.map { normalizeMatchText($0) }.filter { !$0.isEmpty }
            if normArtistNames.contains(normExpArtist) {
                score += 50
            } else if normArtistNames.contains(where: { $0.contains(normExpArtist) || normExpArtist.contains($0) }) || normArtists.contains(normExpArtist) {
                score += 35
            } else {
                let expW = Set(normExpArtist.split(separator: " ").filter { $0.count >= 2 })
                let itemW = Set(normArtists.split(separator: " ").filter { $0.count >= 2 })
                let overlap = expW.intersection(itemW).count
                score += (overlap > 0 && !expW.isEmpty) ? (overlap * 22) / expW.count : -20
            }
        }

        let combinedExp = "\(normExpTitle) \(normExpArtist)"
        let combinedItem = "\(normName) \(normArtists)"
        for marker in unwantedCoverMarkers {
            if combinedItem.contains(marker) && !combinedExp.contains(marker) {
                score -= 45
                break
            }
        }

        let pop = max(0, min(100, (item["popularity"] as? Int) ?? 0))
        score += pop / 10
        return score
    }

    static func selectBestPlannedTrackCandidate(
        _ items: [[String: Any]],
        expectedTitle: String,
        expectedArtist: String
    ) -> [String: Any]? {
        var best: [String: Any]? = nil
        var bestScore = Int.min
        for item in items {
            guard let uri = item["uri"] as? String, !uri.isEmpty else { continue }
            let sc = scoreTrackCandidate(item, expectedTitle: expectedTitle, expectedArtist: expectedArtist)
            if sc > bestScore {
                bestScore = sc
                best = item
            }
        }
        return best
    }

    static func deduplicateResolvedTracks(_ tracks: [SpotifyResolvedTrack]) -> [SpotifyResolvedTrack] {
        var seenUris = Set<String>()
        var seenKeys = Set<String>()
        var out: [SpotifyResolvedTrack] = []
        for t in tracks {
            guard !t.uri.isEmpty, seenUris.insert(t.uri).inserted else { continue }
            let primaryArtist = t.artists.split(separator: ",").first.map(String.init) ?? ""
            let key = "\(normalizeMatchText(t.name))|\(normalizeMatchText(primaryArtist))"
            if key != "|" && !seenKeys.insert(key).inserted { continue }
            out.append(t)
        }
        return out
    }

    private static func parseTrackLine(_ raw: String) -> SpotifyPlannedTrack? {
        var clean = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        while clean.hasPrefix("-") || clean.hasPrefix("•") {
            clean = String(clean.dropFirst()).trimmingCharacters(in: .whitespacesAndNewlines)
        }
        clean = clean.replacingOccurrences(of: "^\\d+[.)]\\s*", with: "", options: .regularExpression)
            .trimmingCharacters(in: .whitespacesAndNewlines)
        guard !clean.isEmpty else { return nil }
        if clean.hasPrefix("spotify:track:") {
            return SpotifyPlannedTrack(title: "", artist: "", uri: clean)
        }
        if let dashRange = clean.range(of: "\\s+[—–-]\\s+", options: .regularExpression) {
            let artist = String(clean[..<dashRange.lowerBound]).trimmingCharacters(in: .whitespacesAndNewlines)
            let title = String(clean[dashRange.upperBound...]).trimmingCharacters(in: .whitespacesAndNewlines)
            if !title.isEmpty { return SpotifyPlannedTrack(title: title, artist: artist) }
        }
        if let byRange = clean.range(of: " by ", options: .caseInsensitive) {
            let title = String(clean[..<byRange.lowerBound]).trimmingCharacters(in: .whitespacesAndNewlines)
            let artist = String(clean[byRange.upperBound...]).trimmingCharacters(in: .whitespacesAndNewlines)
            if !title.isEmpty { return SpotifyPlannedTrack(title: title, artist: artist) }
        }
        return SpotifyPlannedTrack(title: clean, artist: "")
    }

    private static func stripJsonFences(_ raw: String) -> String {
        var s = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        if s.hasPrefix("```") {
            if let nl = s.firstIndex(of: "\n") {
                s = String(s[s.index(after: nl)...])
            }
            if let end = s.range(of: "```", options: .backwards) {
                s = String(s[..<end.lowerBound])
            }
            s = s.trimmingCharacters(in: .whitespacesAndNewlines)
        }
        if !s.hasPrefix("{") && !s.hasPrefix("[") {
            let fo = s.firstIndex(of: "{")
            let lo = s.lastIndex(of: "}")
            let fa = s.firstIndex(of: "[")
            let la = s.lastIndex(of: "]")
            if let fo, let lo, lo > fo, (fa == nil || fo < fa!) {
                s = String(s[fo...lo])
            } else if let fa, let la, la > fa {
                s = String(s[fa...la])
            }
        }
        return s.trimmingCharacters(in: .whitespacesAndNewlines)
    }

    private static func normalizeMatchText(_ s: String) -> String {
        var low = s.lowercased()
        low = low.replacingOccurrences(
            of: "\\([^)]*(remaster|feat|ft\\.|deluxe|radio edit|version|mono|stereo)[^)]*\\)",
            with: " ",
            options: .regularExpression
        )
        low = low.replacingOccurrences(of: "[^\\p{L}\\p{N}\\s]+", with: " ", options: .regularExpression)
        low = low.replacingOccurrences(of: "\\s+", with: " ", options: .regularExpression)
        return low.trimmingCharacters(in: .whitespacesAndNewlines)
    }
}
