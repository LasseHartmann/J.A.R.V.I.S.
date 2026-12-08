import Foundation
import UIKit

// MARK: - Google Workspace API Error & Actor Client

enum GoogleApiError: LocalizedError, Sendable {
    case notConnected
    case invalidUrl
    case apiError(Int, String)

    var errorDescription: String? {
        switch self {
        case .notConnected:
            return "Google Workspace is not connected. Connect your account in Settings -> Google Workspace."
        case .invalidUrl:
            return "Malformed Google API request URL."
        case .apiError(let code, let message):
            return "Google API error (\(code)): \(message)"
        }
    }
}

/// Swift 6 `actor`-isolated Google Workspace REST client with automatic refresh-token exchange,
/// in-memory access-token caching, and automatic single-retry on HTTP 401.
actor GoogleWorkspaceClient {
    static let shared = GoogleWorkspaceClient()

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
        let clientId = settings.googleClientId.trimmingCharacters(in: .whitespacesAndNewlines)
        let clientSecret = keychain.getSecret(.googleClientSecret).trimmingCharacters(in: .whitespacesAndNewlines)
        let refreshToken = keychain.getSecret(.googleRefreshToken).trimmingCharacters(in: .whitespacesAndNewlines)
        guard !clientId.isEmpty, !refreshToken.isEmpty else {
            throw GoogleApiError.notConnected
        }

        let fp = "\(clientId)|\(refreshToken)"
        if fp == cachedFingerprint,
           !cachedAccessToken.isEmpty,
           Date().addingTimeInterval(60) < tokenExpiresAt {
            return cachedAccessToken
        }

        let refreshed = try await OAuthManager.refreshGoogleAccessToken(
            clientId: clientId,
            clientSecret: clientSecret,
            refreshToken: refreshToken
        )
        if let rotated = refreshed.refreshToken, !rotated.isEmpty, rotated != refreshToken {
            keychain.setSecret(.googleRefreshToken, value: rotated)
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
            throw GoogleApiError.invalidUrl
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
        req.timeoutInterval = 25
        req.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
        if let contentType, body != nil {
            req.setValue(contentType, forHTTPHeaderField: "Content-Type")
        }
        req.httpBody = body

        let (data, resp) = try await URLSession.shared.data(for: req)
        let status = (resp as? HTTPURLResponse)?.statusCode ?? 0
        return HttpApiResponse(status: status, data: data)
    }
}

// MARK: - Bidirectional Google Drive Notes Sync (Markdown + YAML Frontmatter · CRDT LWW)

struct DriveNotesSyncReport: Sendable {
    let success: Bool
    let uploaded: Int
    let downloaded: Int
    let updated: Int
    let trashed: Int
    let message: String
}

enum GoogleDriveNotesSync {
    static let notesFolderName = "J.A.R.V.I.S. Notes"
    private static let driveFilesBase = "https://www.googleapis.com/drive/v3/files"
    private static let driveUploadBase = "https://www.googleapis.com/upload/drive/v3/files"

    /// Serializes a `JarvisNote` into cross-platform Markdown with YAML frontmatter
    /// matching Android & Windows (`note_id`, `title`, `notebook`, `tags`, `pinned`, `updated_at_ms`).
    static func serializeNoteToMarkdown(_ note: JarvisNote) -> String {
        let escapedTitle = escapeYamlString(note.title)
        let escapedNotebook = escapeYamlString(note.notebook)
        let tagsLiteral = note.tags
            .map { "\"\(escapeYamlString($0))\"" }
            .joined(separator: ", ")

        var headerLines: [String] = [
            "---",
            "note_id: \(note.noteId)",
            "title: \"\(escapedTitle)\"",
            "notebook: \"\(escapedNotebook)\"",
            "tags: [\(tagsLiteral)]",
            "pinned: \(note.pinned ? "true" : "false")",
            "updated_at_ms: \(note.updatedAtMs)"
        ]
        if note.archived {
            headerLines.append("archived: true")
        }
        headerLines.append("---")
        let body = note.contentMd.trimmingCharacters(in: .whitespacesAndNewlines)
        if body.isEmpty {
            return headerLines.joined(separator: "\n") + "\n"
        }
        return headerLines.joined(separator: "\n") + "\n\n" + body + "\n"
    }

    /// Parses a Markdown file (with or without YAML frontmatter) or exported Google Doc into a `JarvisNote`.
    static func parseMarkdownNote(
        _ raw: String,
        fallbackNoteId: String? = nil,
        fallbackTitle: String? = nil,
        fallbackUpdatedAtMs: Int64 = 0
    ) -> JarvisNote {
        let normalized = raw
            .replacingOccurrences(of: "\u{FEFF}", with: "")
            .replacingOccurrences(of: "\r\n", with: "\n")
            .replacingOccurrences(of: "\r", with: "\n")

        var noteId = (fallbackNoteId ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        var title = (fallbackTitle ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        var notebook = "Inbox"
        var tags: [String] = []
        var pinned = false
        var archived = false
        var updatedAtMs: Int64 = fallbackUpdatedAtMs
        var body = normalized

        let lines = normalized.split(separator: "\n", omittingEmptySubsequences: false).map(String.init)
        if let first = lines.first, first.trimmingCharacters(in: .whitespaces) == "---" {
            var closingIndex: Int? = nil
            for idx in 1..<lines.count {
                let t = lines[idx].trimmingCharacters(in: .whitespaces)
                if t == "---" || t == "..." {
                    closingIndex = idx
                    break
                }
            }
            if let closeIdx = closingIndex {
                let fmLines = Array(lines[1..<closeIdx])
                var collectingYamlTags = false
                for fmLine in fmLines {
                    let trimmed = fmLine.trimmingCharacters(in: .whitespaces)
                    if trimmed.isEmpty || trimmed.hasPrefix("#") { continue }
                    if collectingYamlTags && trimmed.hasPrefix("- ") {
                        let item = unquoteYamlString(String(trimmed.dropFirst(2)))
                        if !item.isEmpty { tags.append(item) }
                        continue
                    } else {
                        collectingYamlTags = false
                    }
                    guard let colon = trimmed.firstIndex(of: ":") else { continue }
                    let key = String(trimmed[..<colon]).trimmingCharacters(in: .whitespaces).lowercased()
                    let valRaw = String(trimmed[trimmed.index(after: colon)...]).trimmingCharacters(in: .whitespaces)
                    switch key {
                    case "note_id", "id":
                        let parsed = unquoteYamlString(valRaw)
                        if !parsed.isEmpty { noteId = parsed }
                    case "title":
                        let parsed = unquoteYamlString(valRaw)
                        if !parsed.isEmpty { title = parsed }
                    case "notebook":
                        let parsed = unquoteYamlString(valRaw)
                        if !parsed.isEmpty { notebook = parsed }
                    case "tags":
                        if valRaw.isEmpty {
                            collectingYamlTags = true
                        } else {
                            tags = parseYamlTagList(valRaw)
                        }
                    case "pinned":
                        pinned = parseYamlBool(valRaw)
                    case "archived":
                        archived = parseYamlBool(valRaw)
                    case "updated_at_ms":
                        if let parsed = Int64(unquoteYamlString(valRaw)) {
                            updatedAtMs = parsed
                        }
                    default:
                        break
                    }
                }
                let bodyLines = Array(lines.dropFirst(closeIdx + 1))
                body = bodyLines.joined(separator: "\n").trimmingCharacters(in: .whitespacesAndNewlines)
            }
        } else {
            body = normalized.trimmingCharacters(in: .whitespacesAndNewlines)
        }

        if noteId.isEmpty {
            noteId = "note_\(UUID().uuidString.prefix(12).lowercased())"
        }
        if title.isEmpty {
            title = NotesMarkdownHelper.inferTitle(from: body, fallback: "Imported Note")
        }
        let nowMs = Int64(Date().timeIntervalSince1970 * 1000.0)
        let resolvedTs = updatedAtMs > 0 ? updatedAtMs : nowMs

        return JarvisNote(
            noteId: noteId,
            title: title,
            notebook: notebook,
            tags: JarvisNote.normalizeTags(tags),
            contentMd: body,
            pinned: pinned,
            archived: archived,
            deleted: false,
            sourceContext: "google_drive",
            createdAtMs: resolvedTs,
            updatedAtMs: resolvedTs
        )
    }

    static func sanitizeDriveFilename(title: String, noteId: String) -> String {
        let forbidden = CharacterSet(charactersIn: "/\\:*?\"<>|\n\r\t")
        let stripped = title
            .trimmingCharacters(in: .whitespacesAndNewlines)
            .unicodeScalars
            .map { forbidden.contains($0) ? " " : String($0) }
            .joined()
            .replacingOccurrences(of: "\\s+", with: " ", options: .regularExpression)
            .trimmingCharacters(in: .whitespacesAndNewlines)
        let base = stripped.isEmpty ? noteId : String(stripped.prefix(80))
        if base.lowercased().hasSuffix(".md") {
            return base
        }
        return "\(base).md"
    }

    static func parseRfc3339Ms(_ raw: String) -> Int64 {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return 0 }
        let isoFrac = ISO8601DateFormatter()
        isoFrac.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
        if let d = isoFrac.date(from: trimmed) {
            return Int64(d.timeIntervalSince1970 * 1000.0)
        }
        let iso = ISO8601DateFormatter()
        iso.formatOptions = [.withInternetDateTime]
        if let d = iso.date(from: trimmed) {
            return Int64(d.timeIntervalSince1970 * 1000.0)
        }
        return 0
    }

    /// Synchronizes all `JarvisStore` notes bidirectionally with the `"J.A.R.V.I.S. Notes"` folder in Google Drive.
    static func syncNow(
        store: JarvisStore,
        keychain: KeychainStore,
        settings: JarvisSettings,
        client: GoogleWorkspaceClient = .shared
    ) async -> DriveNotesSyncReport {
        guard !settings.googleClientId.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
              !keychain.getSecret(.googleRefreshToken).trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else {
            return DriveNotesSyncReport(
                success: false,
                uploaded: 0,
                downloaded: 0,
                updated: 0,
                trashed: 0,
                message: "Google Workspace is not connected."
            )
        }

        do {
            let folderId = try await ensureNotesFolder(client: client, keychain: keychain, settings: settings)
            let remoteFiles = try await listFilesInFolder(folderId: folderId, client: client, keychain: keychain, settings: settings)

            let localAll = store.listAllNotesIncludingDeleted()
            var localById: [String: JarvisNote] = [:]
            for note in localAll {
                localById[note.noteId] = note
            }

            var matchedLocalIds: Set<String> = []
            var uploaded = 0
            var downloaded = 0
            var updated = 0
            var trashed = 0

            for file in remoteFiles {
                guard file.mimeType != "application/vnd.google-apps.folder" else { continue }
                let isGoogleDoc = (file.mimeType == "application/vnd.google-apps.document")
                let isTextLike = isGoogleDoc
                    || file.mimeType.hasPrefix("text/")
                    || file.name.lowercased().hasSuffix(".md")
                    || file.name.lowercased().hasSuffix(".txt")
                guard isTextLike else { continue }

                let rawContent = try await downloadFileText(
                    fileId: file.id,
                    isGoogleDoc: isGoogleDoc,
                    client: client,
                    keychain: keychain,
                    settings: settings
                )

                let strippedFileTitle = stripNoteExtension(file.name)
                let fallbackId = file.appNoteId.isEmpty ? "gdrive_\(String(file.id.prefix(16)))" : file.appNoteId
                let parsed = parseMarkdownNote(
                    rawContent,
                    fallbackNoteId: fallbackId,
                    fallbackTitle: strippedFileTitle,
                    fallbackUpdatedAtMs: file.modifiedAtMs
                )
                let noteId = file.appNoteId.isEmpty ? parsed.noteId : file.appNoteId
                let remoteUpdatedMs = max(parsed.updatedAtMs, max(file.appUpdatedAtMs, file.modifiedAtMs))
                matchedLocalIds.insert(noteId)

                if let local = localById[noteId] {
                    if local.deleted {
                        if local.updatedAtMs >= remoteUpdatedMs {
                            try await trashDriveFile(fileId: file.id, client: client, keychain: keychain, settings: settings)
                            trashed += 1
                        } else {
                            // Remote edit is newer than local tombstone -> revive note
                            _ = store.upsertNote(
                                noteId: noteId,
                                title: parsed.title,
                                contentMd: parsed.contentMd,
                                notebook: parsed.notebook,
                                tags: parsed.tags,
                                pinned: parsed.pinned,
                                archived: parsed.archived,
                                sourceContext: "google_drive",
                                updatedAtMs: remoteUpdatedMs
                            )
                            downloaded += 1
                        }
                    } else if remoteUpdatedMs > local.updatedAtMs + 1000 {
                        // Remote newer -> pull into local store
                        _ = store.upsertNote(
                            noteId: noteId,
                            title: parsed.title,
                            contentMd: parsed.contentMd,
                            notebook: parsed.notebook,
                            tags: parsed.tags,
                            pinned: parsed.pinned,
                            archived: parsed.archived,
                            sourceContext: "google_drive",
                            updatedAtMs: remoteUpdatedMs
                        )
                        downloaded += 1
                    } else if local.updatedAtMs > remoteUpdatedMs + 1000 {
                        // Local newer -> push update to Drive
                        try await updateDriveNoteFile(
                            fileId: file.id,
                            note: local,
                            isGoogleDoc: isGoogleDoc,
                            client: client,
                            keychain: keychain,
                            settings: settings
                        )
                        updated += 1
                    }
                } else {
                    // New note discovered on Drive (e.g. from another device or created in Drive)
                    let saved = store.upsertNote(
                        noteId: noteId,
                        title: parsed.title,
                        contentMd: parsed.contentMd,
                        notebook: parsed.notebook,
                        tags: parsed.tags,
                        pinned: parsed.pinned,
                        archived: parsed.archived,
                        sourceContext: "google_drive",
                        updatedAtMs: remoteUpdatedMs
                    )
                    if file.appNoteId.isEmpty {
                        try? await tagDriveFileAppProperties(
                            fileId: file.id,
                            noteId: saved.noteId,
                            updatedAtMs: saved.updatedAtMs,
                            client: client,
                            keychain: keychain,
                            settings: settings
                        )
                    }
                    downloaded += 1
                }
            }

            // Upload local non-deleted notes that do not yet exist in Drive folder
            for local in localAll where !local.deleted && !matchedLocalIds.contains(local.noteId) {
                try await createDriveNoteFile(
                    folderId: folderId,
                    note: local,
                    client: client,
                    keychain: keychain,
                    settings: settings
                )
                uploaded += 1
            }

            let summary = "Drive Notes synced: \(uploaded) uploaded, \(downloaded) downloaded, \(updated) updated, \(trashed) trashed."
            return DriveNotesSyncReport(
                success: true,
                uploaded: uploaded,
                downloaded: downloaded,
                updated: updated,
                trashed: trashed,
                message: summary
            )
        } catch {
            return DriveNotesSyncReport(
                success: false,
                uploaded: 0,
                downloaded: 0,
                updated: 0,
                trashed: 0,
                message: "Drive Notes sync failed: \(error.localizedDescription)"
            )
        }
    }

    // MARK: - Private Drive REST Helpers

    private struct DriveFileEntry: Sendable {
        let id: String
        let name: String
        let mimeType: String
        let modifiedAtMs: Int64
        let appNoteId: String
        let appUpdatedAtMs: Int64
    }

    private static func ensureNotesFolder(
        client: GoogleWorkspaceClient,
        keychain: KeychainStore,
        settings: JarvisSettings
    ) async throws -> String {
        let escaped = GoogleToolsHelper.escapeDriveQuery(notesFolderName)
        let q = "mimeType = 'application/vnd.google-apps.folder' and name = '\(escaped)' and trashed = false"
        let urlStr = "\(driveFilesBase)?q=\(GoogleToolsHelper.urlQueryEncode(q))&fields=files(id,name)&pageSize=5"
        let resp = try await client.send(method: "GET", urlString: urlStr, body: nil, contentType: nil, keychain: keychain, settings: settings)
        guard (200...299).contains(resp.status) else {
            throw GoogleApiError.apiError(resp.status, resp.googleErrorMessage())
        }
        if let dict = resp.jsonDict(),
           let files = dict["files"] as? [[String: Any]],
           let firstId = files.first?["id"] as? String,
           !firstId.isEmpty {
            return firstId
        }

        let payload: [String: Any] = [
            "name": notesFolderName,
            "mimeType": "application/vnd.google-apps.folder"
        ]
        let body = try JSONSerialization.data(withJSONObject: payload)
        let createResp = try await client.send(method: "POST", urlString: "\(driveFilesBase)?fields=id", body: body, contentType: "application/json", keychain: keychain, settings: settings)
        guard (200...299).contains(createResp.status),
              let createdId = createResp.jsonDict()?["id"] as? String,
              !createdId.isEmpty else {
            throw GoogleApiError.apiError(createResp.status, createResp.googleErrorMessage())
        }
        return createdId
    }

    private static func listFilesInFolder(
        folderId: String,
        client: GoogleWorkspaceClient,
        keychain: KeychainStore,
        settings: JarvisSettings
    ) async throws -> [DriveFileEntry] {
        let q = "'\(GoogleToolsHelper.escapeDriveQuery(folderId))' in parents and trashed = false"
        let urlStr = "\(driveFilesBase)?q=\(GoogleToolsHelper.urlQueryEncode(q))&fields=files(id,name,mimeType,modifiedTime,appProperties)&pageSize=100"
        let resp = try await client.send(method: "GET", urlString: urlStr, body: nil, contentType: nil, keychain: keychain, settings: settings)
        guard (200...299).contains(resp.status) else {
            throw GoogleApiError.apiError(resp.status, resp.googleErrorMessage())
        }
        guard let files = resp.jsonDict()?["files"] as? [[String: Any]] else { return [] }
        return files.compactMap { item -> DriveFileEntry? in
            guard let id = item["id"] as? String, !id.isEmpty else { return nil }
            let name = (item["name"] as? String) ?? id
            let mime = (item["mimeType"] as? String) ?? "text/plain"
            let modMs = parseRfc3339Ms((item["modifiedTime"] as? String) ?? "")
            let props = (item["appProperties"] as? [String: Any]) ?? [:]
            let appNoteId = ((props["jarvis_note_id"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
            let appUpdatedStr = (props["jarvis_updated_at_ms"] as? String) ?? ""
            let appUpdatedMs = Int64(appUpdatedStr) ?? 0
            return DriveFileEntry(
                id: id,
                name: name,
                mimeType: mime,
                modifiedAtMs: modMs,
                appNoteId: appNoteId,
                appUpdatedAtMs: appUpdatedMs
            )
        }
    }

    private static func downloadFileText(
        fileId: String,
        isGoogleDoc: Bool,
        client: GoogleWorkspaceClient,
        keychain: KeychainStore,
        settings: JarvisSettings
    ) async throws -> String {
        let encodedId = GoogleToolsHelper.urlPathSegment(fileId)
        let urlStr = isGoogleDoc
            ? "\(driveFilesBase)/\(encodedId)/export?mimeType=text%2Fplain"
            : "\(driveFilesBase)/\(encodedId)?alt=media"
        let resp = try await client.send(method: "GET", urlString: urlStr, body: nil, contentType: nil, keychain: keychain, settings: settings)
        guard (200...299).contains(resp.status) else {
            throw GoogleApiError.apiError(resp.status, resp.googleErrorMessage())
        }
        return resp.text
    }

    private static func createDriveNoteFile(
        folderId: String,
        note: JarvisNote,
        client: GoogleWorkspaceClient,
        keychain: KeychainStore,
        settings: JarvisSettings
    ) async throws {
        let metadata: [String: Any] = [
            "name": sanitizeDriveFilename(title: note.title, noteId: note.noteId),
            "parents": [folderId],
            "mimeType": "text/markdown",
            "appProperties": [
                "jarvis_note_id": note.noteId,
                "jarvis_updated_at_ms": String(note.updatedAtMs)
            ]
        ]
        let metaData = try JSONSerialization.data(withJSONObject: metadata)
        let contentData = Data(serializeNoteToMarkdown(note).utf8)
        let boundary = "jarvis_drive_\(UUID().uuidString.replacingOccurrences(of: "-", with: ""))"
        let body = buildMultipartRelatedBody(
            metadataJson: metaData,
            contentData: contentData,
            contentMimeType: "text/markdown; charset=UTF-8",
            boundary: boundary
        )
        let resp = try await client.send(
            method: "POST",
            urlString: "\(driveUploadBase)?uploadType=multipart&fields=id",
            body: body,
            contentType: "multipart/related; boundary=\(boundary)",
            keychain: keychain,
            settings: settings
        )
        guard (200...299).contains(resp.status) else {
            throw GoogleApiError.apiError(resp.status, resp.googleErrorMessage())
        }
    }

    private static func updateDriveNoteFile(
        fileId: String,
        note: JarvisNote,
        isGoogleDoc: Bool,
        client: GoogleWorkspaceClient,
        keychain: KeychainStore,
        settings: JarvisSettings
    ) async throws {
        let metadata: [String: Any] = [
            "name": isGoogleDoc ? note.title : sanitizeDriveFilename(title: note.title, noteId: note.noteId),
            "appProperties": [
                "jarvis_note_id": note.noteId,
                "jarvis_updated_at_ms": String(note.updatedAtMs)
            ]
        ]
        let metaData = try JSONSerialization.data(withJSONObject: metadata)
        let contentData = Data(serializeNoteToMarkdown(note).utf8)
        let boundary = "jarvis_drive_\(UUID().uuidString.replacingOccurrences(of: "-", with: ""))"
        let body = buildMultipartRelatedBody(
            metadataJson: metaData,
            contentData: contentData,
            contentMimeType: isGoogleDoc ? "text/plain; charset=UTF-8" : "text/markdown; charset=UTF-8",
            boundary: boundary
        )
        let encodedId = GoogleToolsHelper.urlPathSegment(fileId)
        let resp = try await client.send(
            method: "PATCH",
            urlString: "\(driveUploadBase)/\(encodedId)?uploadType=multipart&fields=id",
            body: body,
            contentType: "multipart/related; boundary=\(boundary)",
            keychain: keychain,
            settings: settings
        )
        guard (200...299).contains(resp.status) else {
            throw GoogleApiError.apiError(resp.status, resp.googleErrorMessage())
        }
    }

    private static func tagDriveFileAppProperties(
        fileId: String,
        noteId: String,
        updatedAtMs: Int64,
        client: GoogleWorkspaceClient,
        keychain: KeychainStore,
        settings: JarvisSettings
    ) async throws {
        let payload: [String: Any] = [
            "appProperties": [
                "jarvis_note_id": noteId,
                "jarvis_updated_at_ms": String(updatedAtMs)
            ]
        ]
        let body = try JSONSerialization.data(withJSONObject: payload)
        let encodedId = GoogleToolsHelper.urlPathSegment(fileId)
        _ = try await client.send(
            method: "PATCH",
            urlString: "\(driveFilesBase)/\(encodedId)?fields=id",
            body: body,
            contentType: "application/json",
            keychain: keychain,
            settings: settings
        )
    }

    private static func trashDriveFile(
        fileId: String,
        client: GoogleWorkspaceClient,
        keychain: KeychainStore,
        settings: JarvisSettings
    ) async throws {
        let body = try JSONSerialization.data(withJSONObject: ["trashed": true])
        let encodedId = GoogleToolsHelper.urlPathSegment(fileId)
        let resp = try await client.send(
            method: "PATCH",
            urlString: "\(driveFilesBase)/\(encodedId)?fields=id",
            body: body,
            contentType: "application/json",
            keychain: keychain,
            settings: settings
        )
        guard (200...299).contains(resp.status) else {
            throw GoogleApiError.apiError(resp.status, resp.googleErrorMessage())
        }
    }

    static func buildMultipartRelatedBody(
        metadataJson: Data,
        contentData: Data,
        contentMimeType: String,
        boundary: String
    ) -> Data {
        var out = Data()
        out.append(Data("--\(boundary)\r\n".utf8))
        out.append(Data("Content-Type: application/json; charset=UTF-8\r\n\r\n".utf8))
        out.append(metadataJson)
        out.append(Data("\r\n--\(boundary)\r\n".utf8))
        out.append(Data("Content-Type: \(contentMimeType)\r\n\r\n".utf8))
        out.append(contentData)
        out.append(Data("\r\n--\(boundary)--\r\n".utf8))
        return out
    }

    // MARK: - YAML Frontmatter Helpers

    private static func escapeYamlString(_ raw: String) -> String {
        raw
            .replacingOccurrences(of: "\\", with: "\\\\")
            .replacingOccurrences(of: "\"", with: "\\\"")
            .replacingOccurrences(of: "\r\n", with: " ")
            .replacingOccurrences(of: "\n", with: " ")
    }

    private static func unquoteYamlString(_ raw: String) -> String {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        if trimmed.count >= 2 && trimmed.hasPrefix("\"") && trimmed.hasSuffix("\"") {
            let inner = String(trimmed.dropFirst().dropLast())
            return inner
                .replacingOccurrences(of: "\\\"", with: "\"")
                .replacingOccurrences(of: "\\\\", with: "\\")
        }
        if trimmed.count >= 2 && trimmed.hasPrefix("'") && trimmed.hasSuffix("'") {
            return String(trimmed.dropFirst().dropLast())
                .replacingOccurrences(of: "''", with: "'")
        }
        return trimmed
    }

    private static func parseYamlTagList(_ raw: String) -> [String] {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, trimmed != "[]" else { return [] }
        if let data = trimmed.data(using: .utf8),
           let arr = try? JSONSerialization.jsonObject(with: data) as? [Any] {
            return JarvisNote.normalizeTags(arr.compactMap { $0 as? String })
        }
        let inner: String
        if trimmed.hasPrefix("[") && trimmed.hasSuffix("]") {
            inner = String(trimmed.dropFirst().dropLast())
        } else {
            inner = trimmed
        }
        let parts = inner.split(separator: ",").map { unquoteYamlString(String($0)) }
        return JarvisNote.normalizeTags(parts)
    }

    private static func parseYamlBool(_ raw: String) -> Bool {
        let low = unquoteYamlString(raw).lowercased()
        return low == "true" || low == "1" || low == "yes"
    }

    private static func stripNoteExtension(_ name: String) -> String {
        let lower = name.lowercased()
        if lower.hasSuffix(".md") {
            return String(name.dropLast(3))
        }
        if lower.hasSuffix(".txt") {
            return String(name.dropLast(4))
        }
        return name
    }
}

// MARK: - Shared Helpers for Google Workspace Tools

enum GoogleToolsHelper {
    private static let queryAllowed = CharacterSet(
        charactersIn: "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~"
    )

    static func str(_ args: [String: Any], _ key: String, fallback: String = "") -> String {
        ((args[key] as? String) ?? fallback).trimmingCharacters(in: .whitespacesAndNewlines)
    }

    static func int(_ args: [String: Any], _ key: String, fallback: Int) -> Int {
        if let v = args[key] as? Int { return v }
        if let n = args[key] as? NSNumber { return n.intValue }
        if let s = args[key] as? String, let v = Int(s.trimmingCharacters(in: .whitespacesAndNewlines)) { return v }
        return fallback
    }

    static func bool(_ args: [String: Any], _ key: String, fallback: Bool = false) -> Bool {
        if let b = args[key] as? Bool { return b }
        if let n = args[key] as? NSNumber { return n.intValue != 0 }
        if let s = args[key] as? String {
            let low = s.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
            if ["true", "1", "yes"].contains(low) { return true }
            if ["false", "0", "no"].contains(low) { return false }
        }
        return fallback
    }

    static func urlQueryEncode(_ raw: String) -> String {
        raw.addingPercentEncoding(withAllowedCharacters: queryAllowed) ?? raw
    }

    static func urlPathSegment(_ raw: String) -> String {
        raw.addingPercentEncoding(withAllowedCharacters: queryAllowed) ?? raw
    }

    static func escapeDriveQuery(_ raw: String) -> String {
        raw
            .replacingOccurrences(of: "\\", with: "\\\\")
            .replacingOccurrences(of: "'", with: "\\'")
    }

    static func decodeBase64UrlText(_ raw: String) -> String {
        var s = raw
            .replacingOccurrences(of: "-", with: "+")
            .replacingOccurrences(of: "_", with: "/")
            .replacingOccurrences(of: "\n", with: "")
            .replacingOccurrences(of: "\r", with: "")
        let rem = s.count % 4
        if rem > 0 { s += String(repeating: "=", count: 4 - rem) }
        guard let data = Data(base64Encoded: s) else { return "" }
        return String(data: data, encoding: .utf8) ?? ""
    }

    static func stripHtml(_ html: String) -> String {
        html
            .replacingOccurrences(of: "(?is)<(script|style).*?>.*?</\\1>", with: " ", options: .regularExpression)
            .replacingOccurrences(of: "<br\\s*/?>", with: "\n", options: [.regularExpression, .caseInsensitive])
            .replacingOccurrences(of: "</p>", with: "\n", options: .caseInsensitive)
            .replacingOccurrences(of: "<[^>]+>", with: " ", options: .regularExpression)
            .replacingOccurrences(of: "&nbsp;", with: " ")
            .replacingOccurrences(of: "&amp;", with: "&")
            .replacingOccurrences(of: "&lt;", with: "<")
            .replacingOccurrences(of: "&gt;", with: ">")
            .replacingOccurrences(of: "[ \\t]+", with: " ", options: .regularExpression)
            .replacingOccurrences(of: "\\n{3,}", with: "\n\n", options: .regularExpression)
            .trimmingCharacters(in: .whitespacesAndNewlines)
    }

    static func extractGmailBody(payload: [String: Any]) -> String {
        let mime = ((payload["mimeType"] as? String) ?? "").lowercased()
        if mime == "text/plain",
           let body = payload["body"] as? [String: Any],
           let data = body["data"] as? String {
            let decoded = decodeBase64UrlText(data)
            if !decoded.isEmpty { return decoded }
        }
        if let parts = payload["parts"] as? [[String: Any]] {
            // Prefer text/plain first
            for part in parts {
                let pMime = ((part["mimeType"] as? String) ?? "").lowercased()
                if pMime == "text/plain",
                   let body = part["body"] as? [String: Any],
                   let data = body["data"] as? String {
                    let decoded = decodeBase64UrlText(data)
                    if !decoded.isEmpty { return decoded }
                }
            }
            // Recurse into multipart children
            for part in parts {
                let nested = extractGmailBody(payload: part)
                if !nested.isEmpty { return nested }
            }
            // Fallback to stripped text/html
            for part in parts {
                let pMime = ((part["mimeType"] as? String) ?? "").lowercased()
                if pMime == "text/html",
                   let body = part["body"] as? [String: Any],
                   let data = body["data"] as? String {
                    let decoded = stripHtml(decodeBase64UrlText(data))
                    if !decoded.isEmpty { return decoded }
                }
            }
        }
        if let body = payload["body"] as? [String: Any],
           let data = body["data"] as? String {
            let decoded = decodeBase64UrlText(data)
            return mime == "text/html" ? stripHtml(decoded) : decoded
        }
        return ""
    }

    static func formatRfc3339(_ date: Date) -> String {
        let fmt = ISO8601DateFormatter()
        fmt.timeZone = TimeZone.current
        fmt.formatOptions = [.withInternetDateTime]
        return fmt.string(from: date)
    }

    static func parseIsoDate(_ raw: String) -> Date? {
        let clean = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !clean.isEmpty else { return nil }
        let isoFrac = ISO8601DateFormatter()
        isoFrac.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
        if let d = isoFrac.date(from: clean) { return d }
        let iso = ISO8601DateFormatter()
        iso.formatOptions = [.withInternetDateTime]
        if let d = iso.date(from: clean) { return d }
        let df = DateFormatter()
        df.locale = Locale(identifier: "en_US_POSIX")
        df.timeZone = TimeZone.current
        for fmt in ["yyyy-MM-dd'T'HH:mm:ss", "yyyy-MM-dd HH:mm:ss", "yyyy-MM-dd'T'HH:mm", "yyyy-MM-dd HH:mm", "yyyy-MM-dd"] {
            df.dateFormat = fmt
            if let d = df.date(from: clean) { return d }
        }
        return nil
    }

    /// Copies a note to the iOS/iPadOS clipboard and opens Google Keep (`comgooglekeep://` or `https://keep.google.com/`).
    @MainActor
    static func exportToGoogleKeepApp(title: String, body: String) async -> String {
        let cleanTitle = title.trimmingCharacters(in: .whitespacesAndNewlines)
        let cleanBody = body.trimmingCharacters(in: .whitespacesAndNewlines)
        let combined: String
        if cleanTitle.isEmpty {
            combined = cleanBody
        } else if cleanBody.isEmpty {
            combined = cleanTitle
        } else {
            combined = "\(cleanTitle)\n\n\(cleanBody)"
        }
        UIPasteboard.general.string = combined

        if let nativeUrl = URL(string: "comgooglekeep://"),
           UIApplication.shared.canOpenURL(nativeUrl) {
            _ = await UIApplication.shared.open(nativeUrl)
            return "Copied '\(cleanTitle.isEmpty ? "note" : cleanTitle)' to clipboard and opened the Google Keep app — paste to save it."
        }
        if let webUrl = URL(string: "https://keep.google.com/") {
            _ = await UIApplication.shared.open(webUrl)
            return "Copied '\(cleanTitle.isEmpty ? "note" : cleanTitle)' to clipboard and opened keep.google.com — paste to save it."
        }
        return "Copied '\(cleanTitle.isEmpty ? "note" : cleanTitle)' to clipboard for Google Keep."
    }
}

// MARK: - 1. google_gmail

struct GoogleGmailTool: JarvisTool {
    private static let base = "https://gmail.googleapis.com/gmail/v1/users/me"
    private static let sensitiveActions: Set<String> = ["send", "reply", "trash"]

    let spec = ToolSpec(
        name: "google_gmail",
        description: "Reads, searches, drafts, sends, replies to, marks read, archives, or trashes emails in Gmail.",
        riskLevel: .sensitive,
        params: [
            ToolParamSpec("action", "string", "Gmail operation to perform.", required: true, enumValues: ["list", "search", "read", "send", "reply", "draft", "mark_read", "archive", "trash"]),
            ToolParamSpec("query", "string", "Gmail search query (e.g. 'is:unread', 'from:alice', 'subject:receipt')."),
            ToolParamSpec("message_id", "string", "Gmail message ID for read, reply, mark_read, archive, or trash."),
            ToolParamSpec("to", "string", "Recipient email address(es) for send or draft."),
            ToolParamSpec("cc", "string", "Optional CC recipient address(es)."),
            ToolParamSpec("subject", "string", "Email subject line."),
            ToolParamSpec("body", "string", "Plain-text email body."),
            ToolParamSpec("max_results", "integer", "Maximum emails to return for list/search (1-20, default 10).")
        ]
    )

    func confirmationSummary(args: [String: Any]) -> String {
        let action = GoogleToolsHelper.str(args, "action").lowercased()
        switch action {
        case "send":
            let to = GoogleToolsHelper.str(args, "to")
            let subj = GoogleToolsHelper.str(args, "subject")
            return "send Gmail to \(to.isEmpty ? "recipient" : to)\(subj.isEmpty ? "" : " ('\(subj)')")"
        case "reply":
            return "reply to Gmail message \(GoogleToolsHelper.str(args, "message_id"))"
        case "trash":
            return "move Gmail message \(GoogleToolsHelper.str(args, "message_id")) to Trash"
        default:
            return "run Gmail action '\(action)'"
        }
    }

    func requiresConfirmation(args: [String: Any], safetyMode: SafetyMode) -> (Bool, String) {
        let action = GoogleToolsHelper.str(args, "action").lowercased()
        guard Self.sensitiveActions.contains(action) else { return (false, "") }
        return safetyMode == .autonomous ? (false, "") : (true, confirmationSummary(args: args))
    }

    func execute(args: [String: Any], ctx: ToolRuntimeContext) async -> ToolExecutionOutput {
        let action = GoogleToolsHelper.str(args, "action").lowercased()
        let settings = ctx.settingsProvider()
        let client = GoogleWorkspaceClient.shared

        do {
            switch action {
            case "list", "search":
                let q = GoogleToolsHelper.str(args, "query")
                let maxRes = max(1, min(20, GoogleToolsHelper.int(args, "max_results", fallback: 10)))
                var url = "\(Self.base)/messages?maxResults=\(maxRes)"
                if !q.isEmpty {
                    url += "&q=\(GoogleToolsHelper.urlQueryEncode(q))"
                }
                let resp = try await client.send(method: "GET", urlString: url, body: nil, contentType: nil, keychain: ctx.keychain, settings: settings)
                guard (200...299).contains(resp.status) else {
                    return .fail("Gmail \(action) failed: \(resp.googleErrorMessage())")
                }
                let list = (resp.jsonDict()?["messages"] as? [[String: Any]]) ?? []
                if list.isEmpty {
                    return .ok(q.isEmpty ? "Your Gmail inbox has no matching messages." : "No Gmail messages matched '\(q)'.")
                }
                var lines: [String] = ["Gmail messages (\(list.count)):"]
                for item in list.prefix(12) {
                    guard let msgId = item["id"] as? String else { continue }
                    let metaUrl = "\(Self.base)/messages/\(GoogleToolsHelper.urlPathSegment(msgId))?format=metadata&metadataHeaders=From&metadataHeaders=Subject&metadataHeaders=Date"
                    let metaResp = try await client.send(method: "GET", urlString: metaUrl, body: nil, contentType: nil, keychain: ctx.keychain, settings: settings)
                    if (200...299).contains(metaResp.status), let mDict = metaResp.jsonDict() {
                        let headers = ((mDict["payload"] as? [String: Any])?["headers"] as? [[String: Any]]) ?? []
                        let from = Self.headerValue("From", in: headers)
                        let subject = Self.headerValue("Subject", in: headers)
                        let date = Self.headerValue("Date", in: headers)
                        let snippet = ((mDict["snippet"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
                        let labels = (mDict["labelIds"] as? [String]) ?? []
                        let unreadTag = labels.contains("UNREAD") ? "[UNREAD] " : ""
                        lines.append("- \(unreadTag)[\(msgId)] \(subject.isEmpty ? "(No Subject)" : subject) — From: \(from) (\(date)) | \(String(snippet.prefix(120)))")
                    } else {
                        lines.append("- [\(msgId)]")
                    }
                }
                return .ok(lines.joined(separator: "\n"))

            case "read":
                let msgId = GoogleToolsHelper.str(args, "message_id")
                guard !msgId.isEmpty else { return .fail("Provide 'message_id' to read a Gmail message.") }
                let url = "\(Self.base)/messages/\(GoogleToolsHelper.urlPathSegment(msgId))?format=full"
                let resp = try await client.send(method: "GET", urlString: url, body: nil, contentType: nil, keychain: ctx.keychain, settings: settings)
                guard (200...299).contains(resp.status), let dict = resp.jsonDict() else {
                    return .fail("Could not read Gmail message: \(resp.googleErrorMessage())")
                }
                let payload = (dict["payload"] as? [String: Any]) ?? [:]
                let headers = (payload["headers"] as? [[String: Any]]) ?? []
                let from = Self.headerValue("From", in: headers)
                let to = Self.headerValue("To", in: headers)
                let subject = Self.headerValue("Subject", in: headers)
                let date = Self.headerValue("Date", in: headers)
                let bodyText = GoogleToolsHelper.extractGmailBody(payload: payload)
                let snippet = (dict["snippet"] as? String) ?? ""
                let finalBody = bodyText.isEmpty ? snippet : String(bodyText.prefix(4000))
                return .ok("Subject: \(subject)\nFrom: \(from)\nTo: \(to)\nDate: \(date)\nMessage ID: \(msgId)\n\n\(finalBody)")

            case "send", "draft":
                let to = GoogleToolsHelper.str(args, "to")
                let cc = GoogleToolsHelper.str(args, "cc")
                let subject = GoogleToolsHelper.str(args, "subject")
                let bodyText = GoogleToolsHelper.str(args, "body")
                guard !to.isEmpty else { return .fail("Provide recipient email in 'to'.") }
                let rawMime = Self.buildRawMime(to: to, cc: cc, subject: subject, body: bodyText, inReplyTo: nil)
                let encodedRaw = PKCEHelper.base64UrlEncode(Data(rawMime.utf8))
                if action == "draft" {
                    let payload: [String: Any] = ["message": ["raw": encodedRaw]]
                    let data = try JSONSerialization.data(withJSONObject: payload)
                    let resp = try await client.send(method: "POST", urlString: "\(Self.base)/drafts", body: data, contentType: "application/json", keychain: ctx.keychain, settings: settings)
                    guard (200...299).contains(resp.status) else {
                        return .fail("Could not save Gmail draft: \(resp.googleErrorMessage())")
                    }
                    let draftId = (resp.jsonDict()?["id"] as? String) ?? ""
                    return .ok("Saved Gmail draft to \(to) (Subject: '\(subject)', draft_id: \(draftId)).")
                } else {
                    let payload: [String: Any] = ["raw": encodedRaw]
                    let data = try JSONSerialization.data(withJSONObject: payload)
                    let resp = try await client.send(method: "POST", urlString: "\(Self.base)/messages/send", body: data, contentType: "application/json", keychain: ctx.keychain, settings: settings)
                    guard (200...299).contains(resp.status) else {
                        return .fail("Could not send Gmail: \(resp.googleErrorMessage())")
                    }
                    return .ok("Sent email to \(to) with subject '\(subject)'.")
                }

            case "reply":
                let msgId = GoogleToolsHelper.str(args, "message_id")
                let bodyText = GoogleToolsHelper.str(args, "body")
                guard !msgId.isEmpty, !bodyText.isEmpty else {
                    return .fail("Provide 'message_id' and 'body' to reply.")
                }
                let metaUrl = "\(Self.base)/messages/\(GoogleToolsHelper.urlPathSegment(msgId))?format=metadata&metadataHeaders=From&metadataHeaders=Reply-To&metadataHeaders=Subject&metadataHeaders=Message-ID"
                let metaResp = try await client.send(method: "GET", urlString: metaUrl, body: nil, contentType: nil, keychain: ctx.keychain, settings: settings)
                guard (200...299).contains(metaResp.status), let metaDict = metaResp.jsonDict() else {
                    return .fail("Could not fetch original message for reply: \(metaResp.googleErrorMessage())")
                }
                let threadId = (metaDict["threadId"] as? String) ?? ""
                let headers = ((metaDict["payload"] as? [String: Any])?["headers"] as? [[String: Any]]) ?? []
                let replyTo = Self.headerValue("Reply-To", in: headers)
                let origFrom = Self.headerValue("From", in: headers)
                let targetTo = GoogleToolsHelper.str(args, "to").isEmpty ? (replyTo.isEmpty ? origFrom : replyTo) : GoogleToolsHelper.str(args, "to")
                let origSubj = Self.headerValue("Subject", in: headers)
                let replySubj = origSubj.lowercased().hasPrefix("re:") ? origSubj : "Re: \(origSubj)"
                let rfcMsgId = Self.headerValue("Message-ID", in: headers)

                let rawMime = Self.buildRawMime(to: targetTo, cc: GoogleToolsHelper.str(args, "cc"), subject: replySubj, body: bodyText, inReplyTo: rfcMsgId)
                var payload: [String: Any] = ["raw": PKCEHelper.base64UrlEncode(Data(rawMime.utf8))]
                if !threadId.isEmpty { payload["threadId"] = threadId }
                let data = try JSONSerialization.data(withJSONObject: payload)
                let resp = try await client.send(method: "POST", urlString: "\(Self.base)/messages/send", body: data, contentType: "application/json", keychain: ctx.keychain, settings: settings)
                guard (200...299).contains(resp.status) else {
                    return .fail("Could not send reply: \(resp.googleErrorMessage())")
                }
                return .ok("Replied to \(targetTo) on '\(replySubj)'.")

            case "mark_read":
                let msgId = GoogleToolsHelper.str(args, "message_id")
                guard !msgId.isEmpty else { return .fail("Provide 'message_id' to mark read.") }
                let data = try JSONSerialization.data(withJSONObject: ["removeLabelIds": ["UNREAD"]])
                let resp = try await client.send(method: "POST", urlString: "\(Self.base)/messages/\(GoogleToolsHelper.urlPathSegment(msgId))/modify", body: data, contentType: "application/json", keychain: ctx.keychain, settings: settings)
                guard (200...299).contains(resp.status) else {
                    return .fail("Could not mark message read: \(resp.googleErrorMessage())")
                }
                return .ok("Marked Gmail message \(msgId) as read.")

            case "archive":
                let msgId = GoogleToolsHelper.str(args, "message_id")
                guard !msgId.isEmpty else { return .fail("Provide 'message_id' to archive.") }
                let data = try JSONSerialization.data(withJSONObject: ["removeLabelIds": ["INBOX"]])
                let resp = try await client.send(method: "POST", urlString: "\(Self.base)/messages/\(GoogleToolsHelper.urlPathSegment(msgId))/modify", body: data, contentType: "application/json", keychain: ctx.keychain, settings: settings)
                guard (200...299).contains(resp.status) else {
                    return .fail("Could not archive message: \(resp.googleErrorMessage())")
                }
                return .ok("Archived Gmail message \(msgId).")

            case "trash":
                let msgId = GoogleToolsHelper.str(args, "message_id")
                guard !msgId.isEmpty else { return .fail("Provide 'message_id' to trash.") }
                let resp = try await client.send(method: "POST", urlString: "\(Self.base)/messages/\(GoogleToolsHelper.urlPathSegment(msgId))/trash", body: Data("{}".utf8), contentType: "application/json", keychain: ctx.keychain, settings: settings)
                guard (200...299).contains(resp.status) else {
                    return .fail("Could not move message to Trash: \(resp.googleErrorMessage())")
                }
                return .ok("Moved Gmail message \(msgId) to Trash.")

            default:
                return .fail("Unsupported google_gmail action '\(action)'.")
            }
        } catch {
            return .fail(error.localizedDescription)
        }
    }

    private static func headerValue(_ name: String, in headers: [[String: Any]]) -> String {
        let target = name.lowercased()
        for h in headers {
            if let k = h["name"] as? String, k.lowercased() == target, let v = h["value"] as? String {
                return v.trimmingCharacters(in: .whitespacesAndNewlines)
            }
        }
        return ""
    }

    private static func buildRawMime(to: String, cc: String, subject: String, body: String, inReplyTo: String?) -> String {
        var lines: [String] = [
            "To: \(to)"
        ]
        if !cc.isEmpty { lines.append("Cc: \(cc)") }
        let encodedSubject = "=?UTF-8?B?\(Data(subject.utf8).base64EncodedString())?="
        lines.append("Subject: \(encodedSubject)")
        if let replyId = inReplyTo, !replyId.isEmpty {
            lines.append("In-Reply-To: \(replyId)")
            lines.append("References: \(replyId)")
        }
        lines.append("MIME-Version: 1.0")
        lines.append("Content-Type: text/plain; charset=UTF-8")
        lines.append("")
        lines.append(body)
        return lines.joined(separator: "\r\n")
    }
}

// MARK: - 2. google_calendar

struct GoogleCalendarTool: JarvisTool {
    private static let base = "https://www.googleapis.com/calendar/v3"
    private static let sensitiveActions: Set<String> = ["delete_event", "delete"]

    let spec = ToolSpec(
        name: "google_calendar",
        description: "Lists, creates, updates, or deletes events in Google Calendar, lists calendars, and checks free/busy availability.",
        riskLevel: .sensitive,
        params: [
            ToolParamSpec("action", "string", "Calendar operation to perform.", required: true, enumValues: ["list_events", "create_event", "update_event", "delete_event", "list_calendars", "freebusy"]),
            ToolParamSpec("calendar_id", "string", "Google Calendar ID (default 'primary')."),
            ToolParamSpec("event_id", "string", "Event ID for update_event or delete_event."),
            ToolParamSpec("title", "string", "Event title/summary."),
            ToolParamSpec("start_iso", "string", "Start date/time in ISO-8601 (e.g. '2026-12-10T14:00:00')."),
            ToolParamSpec("end_iso", "string", "Optional end date/time in ISO-8601."),
            ToolParamSpec("duration_minutes", "integer", "Duration in minutes when end_iso is omitted (default 60)."),
            ToolParamSpec("days_ahead", "integer", "Days ahead to query for list_events or freebusy (1-30, default 7)."),
            ToolParamSpec("description", "string", "Event notes/description."),
            ToolParamSpec("location", "string", "Event location or meeting URL."),
            ToolParamSpec("attendees", "string", "Comma-separated attendee email addresses."),
            ToolParamSpec("query", "string", "Optional search filter for list_events.")
        ]
    )

    func confirmationSummary(args: [String: Any]) -> String {
        let evId = GoogleToolsHelper.str(args, "event_id")
        return "delete Google Calendar event '\(evId.isEmpty ? "selected event" : evId)'"
    }

    func requiresConfirmation(args: [String: Any], safetyMode: SafetyMode) -> (Bool, String) {
        let action = GoogleToolsHelper.str(args, "action").lowercased()
        guard Self.sensitiveActions.contains(action) else { return (false, "") }
        return safetyMode == .autonomous ? (false, "") : (true, confirmationSummary(args: args))
    }

    func execute(args: [String: Any], ctx: ToolRuntimeContext) async -> ToolExecutionOutput {
        let action = GoogleToolsHelper.str(args, "action").lowercased()
        let calId = GoogleToolsHelper.str(args, "calendar_id", fallback: "primary")
        let encodedCal = GoogleToolsHelper.urlPathSegment(calId.isEmpty ? "primary" : calId)
        let settings = ctx.settingsProvider()
        let client = GoogleWorkspaceClient.shared

        do {
            switch action {
            case "list_calendars":
                let resp = try await client.send(method: "GET", urlString: "\(Self.base)/users/me/calendarList?maxResults=25", body: nil, contentType: nil, keychain: ctx.keychain, settings: settings)
                guard (200...299).contains(resp.status) else {
                    return .fail("Could not list Google Calendars: \(resp.googleErrorMessage())")
                }
                let items = (resp.jsonDict()?["items"] as? [[String: Any]]) ?? []
                if items.isEmpty { return .ok("No Google Calendars found.") }
                let lines = items.map { c -> String in
                    let id = (c["id"] as? String) ?? ""
                    let sum = (c["summary"] as? String) ?? id
                    let prim = ((c["primary"] as? Bool) == true) ? " [primary]" : ""
                    return "- \(sum)\(prim) (id: \(id))"
                }
                return .ok("Google Calendars:\n" + lines.joined(separator: "\n"))

            case "list_events":
                let days = max(1, min(30, GoogleToolsHelper.int(args, "days_ahead", fallback: 7)))
                let now = Date()
                let end = Calendar.current.date(byAdding: .day, value: days, to: now) ?? now.addingTimeInterval(Double(days) * 86400)
                let q = GoogleToolsHelper.str(args, "query")
                var url = "\(Self.base)/calendars/\(encodedCal)/events?singleEvents=true&orderBy=startTime&maxResults=20&timeMin=\(GoogleToolsHelper.urlQueryEncode(GoogleToolsHelper.formatRfc3339(now)))&timeMax=\(GoogleToolsHelper.urlQueryEncode(GoogleToolsHelper.formatRfc3339(end)))"
                if !q.isEmpty {
                    url += "&q=\(GoogleToolsHelper.urlQueryEncode(q))"
                }
                let resp = try await client.send(method: "GET", urlString: url, body: nil, contentType: nil, keychain: ctx.keychain, settings: settings)
                guard (200...299).contains(resp.status) else {
                    return .fail("Could not list calendar events: \(resp.googleErrorMessage())")
                }
                let items = (resp.jsonDict()?["items"] as? [[String: Any]]) ?? []
                if items.isEmpty {
                    return .ok("No Google Calendar events in the next \(days) day(s).")
                }
                let lines = items.map { ev -> String in
                    let id = (ev["id"] as? String) ?? ""
                    let sum = (ev["summary"] as? String) ?? "(Untitled)"
                    let startObj = (ev["start"] as? [String: Any]) ?? [:]
                    let startStr = (startObj["dateTime"] as? String) ?? (startObj["date"] as? String) ?? ""
                    let loc = ((ev["location"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
                    let locPart = loc.isEmpty ? "" : " @ \(loc)"
                    return "- [\(id)] \(startStr): \(sum)\(locPart)"
                }
                return .ok("Google Calendar events (\(items.count)):\n" + lines.joined(separator: "\n"))

            case "create_event":
                let titleArg = GoogleToolsHelper.str(args, "title")
                let summary = titleArg.isEmpty ? GoogleToolsHelper.str(args, "summary") : titleArg
                let startRaw = GoogleToolsHelper.str(args, "start_iso")
                guard !summary.isEmpty, let startDate = GoogleToolsHelper.parseIsoDate(startRaw) else {
                    return .fail("Provide 'title' and valid ISO-8601 'start_iso' to create a calendar event.")
                }
                let durMins = max(5, min(1440, GoogleToolsHelper.int(args, "duration_minutes", fallback: 60)))
                let endDate = GoogleToolsHelper.parseIsoDate(GoogleToolsHelper.str(args, "end_iso"))
                    ?? startDate.addingTimeInterval(Double(durMins) * 60.0)
                let tz = TimeZone.current.identifier

                var payload: [String: Any] = [
                    "summary": summary,
                    "start": ["dateTime": GoogleToolsHelper.formatRfc3339(startDate), "timeZone": tz],
                    "end": ["dateTime": GoogleToolsHelper.formatRfc3339(endDate), "timeZone": tz]
                ]
                let desc = GoogleToolsHelper.str(args, "description")
                if !desc.isEmpty { payload["description"] = desc }
                let loc = GoogleToolsHelper.str(args, "location")
                if !loc.isEmpty { payload["location"] = loc }
                let attRaw = GoogleToolsHelper.str(args, "attendees")
                if !attRaw.isEmpty {
                    let emails = attRaw.split(separator: ",").map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }.filter { !$0.isEmpty }
                    payload["attendees"] = emails.map { ["email": $0] }
                }

                let data = try JSONSerialization.data(withJSONObject: payload)
                let resp = try await client.send(method: "POST", urlString: "\(Self.base)/calendars/\(encodedCal)/events", body: data, contentType: "application/json", keychain: ctx.keychain, settings: settings)
                guard (200...299).contains(resp.status) else {
                    return .fail("Could not create calendar event: \(resp.googleErrorMessage())")
                }
                let createdId = (resp.jsonDict()?["id"] as? String) ?? ""
                return .ok("Created Google Calendar event '\(summary)' starting \(GoogleToolsHelper.formatRfc3339(startDate)) (event_id: \(createdId)).")

            case "update_event":
                let eventId = GoogleToolsHelper.str(args, "event_id")
                guard !eventId.isEmpty else { return .fail("Provide 'event_id' to update an event.") }
                var patch: [String: Any] = [:]
                let titleArg = GoogleToolsHelper.str(args, "title")
                if !titleArg.isEmpty { patch["summary"] = titleArg }
                let desc = GoogleToolsHelper.str(args, "description")
                if !desc.isEmpty { patch["description"] = desc }
                let loc = GoogleToolsHelper.str(args, "location")
                if !loc.isEmpty { patch["location"] = loc }
                let tz = TimeZone.current.identifier
                if let startDate = GoogleToolsHelper.parseIsoDate(GoogleToolsHelper.str(args, "start_iso")) {
                    patch["start"] = ["dateTime": GoogleToolsHelper.formatRfc3339(startDate), "timeZone": tz]
                    if let endDate = GoogleToolsHelper.parseIsoDate(GoogleToolsHelper.str(args, "end_iso")) {
                        patch["end"] = ["dateTime": GoogleToolsHelper.formatRfc3339(endDate), "timeZone": tz]
                    } else if args["duration_minutes"] != nil {
                        let mins = max(5, min(1440, GoogleToolsHelper.int(args, "duration_minutes", fallback: 60)))
                        patch["end"] = ["dateTime": GoogleToolsHelper.formatRfc3339(startDate.addingTimeInterval(Double(mins) * 60.0)), "timeZone": tz]
                    }
                } else if let endDate = GoogleToolsHelper.parseIsoDate(GoogleToolsHelper.str(args, "end_iso")) {
                    patch["end"] = ["dateTime": GoogleToolsHelper.formatRfc3339(endDate), "timeZone": tz]
                }
                guard !patch.isEmpty else { return .fail("Provide at least one field to update (title, start_iso, end_iso, location, description).") }
                let data = try JSONSerialization.data(withJSONObject: patch)
                let url = "\(Self.base)/calendars/\(encodedCal)/events/\(GoogleToolsHelper.urlPathSegment(eventId))"
                let resp = try await client.send(method: "PATCH", urlString: url, body: data, contentType: "application/json", keychain: ctx.keychain, settings: settings)
                guard (200...299).contains(resp.status) else {
                    return .fail("Could not update calendar event: \(resp.googleErrorMessage())")
                }
                return .ok("Updated Google Calendar event \(eventId).")

            case "delete_event", "delete":
                let eventId = GoogleToolsHelper.str(args, "event_id")
                guard !eventId.isEmpty else { return .fail("Provide 'event_id' to delete an event.") }
                let url = "\(Self.base)/calendars/\(encodedCal)/events/\(GoogleToolsHelper.urlPathSegment(eventId))"
                let resp = try await client.send(method: "DELETE", urlString: url, body: nil, contentType: nil, keychain: ctx.keychain, settings: settings)
                guard (200...299).contains(resp.status) || resp.status == 204 else {
                    return .fail("Could not delete calendar event: \(resp.googleErrorMessage())")
                }
                return .ok("Deleted Google Calendar event \(eventId).")

            case "freebusy":
                let days = max(1, min(14, GoogleToolsHelper.int(args, "days_ahead", fallback: 2)))
                let now = Date()
                let end = Calendar.current.date(byAdding: .day, value: days, to: now) ?? now.addingTimeInterval(Double(days) * 86400)
                let bodyObj: [String: Any] = [
                    "timeMin": GoogleToolsHelper.formatRfc3339(now),
                    "timeMax": GoogleToolsHelper.formatRfc3339(end),
                    "items": [["id": calId.isEmpty ? "primary" : calId]]
                ]
                let data = try JSONSerialization.data(withJSONObject: bodyObj)
                let resp = try await client.send(method: "POST", urlString: "\(Self.base)/freeBusy", body: data, contentType: "application/json", keychain: ctx.keychain, settings: settings)
                guard (200...299).contains(resp.status) else {
                    return .fail("Free/busy check failed: \(resp.googleErrorMessage())")
                }
                let calendars = (resp.jsonDict()?["calendars"] as? [String: Any]) ?? [:]
                let entry = (calendars[calId] as? [String: Any]) ?? (calendars.values.first as? [String: Any]) ?? [:]
                let busy = (entry["busy"] as? [[String: Any]]) ?? []
                if busy.isEmpty {
                    return .ok("You are completely free on Google Calendar for the next \(days) day(s).")
                }
                let slots = busy.prefix(20).map { slot -> String in
                    "- \((slot["start"] as? String) ?? "") to \((slot["end"] as? String) ?? "")"
                }
                return .ok("Busy intervals over the next \(days) day(s):\n" + slots.joined(separator: "\n"))

            default:
                return .fail("Unsupported google_calendar action '\(action)'.")
            }
        } catch {
            return .fail(error.localizedDescription)
        }
    }
}

// MARK: - 3. google_drive

struct GoogleDriveTool: JarvisTool {
    private static let base = "https://www.googleapis.com/drive/v3/files"
    private static let uploadBase = "https://www.googleapis.com/upload/drive/v3/files"
    private static let sensitiveActions: Set<String> = ["trash_file", "trash", "delete"]

    let spec = ToolSpec(
        name: "google_drive",
        description: "Lists, searches, reads text from, creates files/folders in, or trashes files in Google Drive, and runs bidirectional J.A.R.V.I.S. Notes sync with Drive.",
        riskLevel: .sensitive,
        params: [
            ToolParamSpec("action", "string", "Google Drive operation to perform.", required: true, enumValues: ["list", "search", "read_text", "create_file", "create_folder", "trash_file", "sync_notes"]),
            ToolParamSpec("query", "string", "Search keywords or Drive file name."),
            ToolParamSpec("file_id", "string", "Google Drive file ID for read_text or trash_file."),
            ToolParamSpec("name", "string", "Name for create_file or create_folder."),
            ToolParamSpec("content", "string", "Plain-text or Markdown content for create_file."),
            ToolParamSpec("mime_type", "string", "Optional MIME type for create_file (default 'text/plain')."),
            ToolParamSpec("folder_id", "string", "Optional parent folder ID."),
            ToolParamSpec("max_results", "integer", "Max files to list/search (1-30, default 15).")
        ]
    )

    func confirmationSummary(args: [String: Any]) -> String {
        let fid = GoogleToolsHelper.str(args, "file_id")
        return "move Google Drive file '\(fid.isEmpty ? "selected file" : fid)' to Trash"
    }

    func requiresConfirmation(args: [String: Any], safetyMode: SafetyMode) -> (Bool, String) {
        let action = GoogleToolsHelper.str(args, "action").lowercased()
        guard Self.sensitiveActions.contains(action) else { return (false, "") }
        return safetyMode == .autonomous ? (false, "") : (true, confirmationSummary(args: args))
    }

    func execute(args: [String: Any], ctx: ToolRuntimeContext) async -> ToolExecutionOutput {
        let action = GoogleToolsHelper.str(args, "action").lowercased()
        let settings = ctx.settingsProvider()
        let client = GoogleWorkspaceClient.shared

        do {
            switch action {
            case "sync_notes":
                let report = await GoogleDriveNotesSync.syncNow(
                    store: ctx.store,
                    keychain: ctx.keychain,
                    settings: settings,
                    client: client
                )
                return report.success ? .ok(report.message) : .fail(report.message)

            case "list", "search":
                let qRaw = GoogleToolsHelper.str(args, "query")
                let folderId = GoogleToolsHelper.str(args, "folder_id")
                let maxRes = max(1, min(30, GoogleToolsHelper.int(args, "max_results", fallback: 15)))
                var clauses = ["trashed = false"]
                if !folderId.isEmpty {
                    clauses.append("'\(GoogleToolsHelper.escapeDriveQuery(folderId))' in parents")
                }
                if !qRaw.isEmpty {
                    let esc = GoogleToolsHelper.escapeDriveQuery(qRaw)
                    clauses.append("(name contains '\(esc)' or fullText contains '\(esc)')")
                }
                let driveQuery = clauses.joined(separator: " and ")
                let url = "\(Self.base)?q=\(GoogleToolsHelper.urlQueryEncode(driveQuery))&fields=files(id,name,mimeType,modifiedTime,size,webViewLink)&orderBy=modifiedTime%20desc&pageSize=\(maxRes)"
                let resp = try await client.send(method: "GET", urlString: url, body: nil, contentType: nil, keychain: ctx.keychain, settings: settings)
                guard (200...299).contains(resp.status) else {
                    return .fail("Google Drive \(action) failed: \(resp.googleErrorMessage())")
                }
                let files = (resp.jsonDict()?["files"] as? [[String: Any]]) ?? []
                if files.isEmpty {
                    return .ok(qRaw.isEmpty ? "No files found in Google Drive." : "No Google Drive files matched '\(qRaw)'.")
                }
                let lines = files.map { f -> String in
                    let id = (f["id"] as? String) ?? ""
                    let name = (f["name"] as? String) ?? id
                    let mime = (f["mimeType"] as? String) ?? ""
                    let mod = (f["modifiedTime"] as? String) ?? ""
                    return "- [\(id)] \(name) (\(mime), modified \(mod))"
                }
                return .ok("Google Drive files (\(files.count)):\n" + lines.joined(separator: "\n"))

            case "read_text":
                let fileId = GoogleToolsHelper.str(args, "file_id")
                guard !fileId.isEmpty else { return .fail("Provide 'file_id' to read a Google Drive file.") }
                let encodedId = GoogleToolsHelper.urlPathSegment(fileId)
                let metaResp = try await client.send(method: "GET", urlString: "\(Self.base)/\(encodedId)?fields=id,name,mimeType", body: nil, contentType: nil, keychain: ctx.keychain, settings: settings)
                guard (200...299).contains(metaResp.status), let meta = metaResp.jsonDict() else {
                    return .fail("Could not fetch file metadata: \(metaResp.googleErrorMessage())")
                }
                let name = (meta["name"] as? String) ?? fileId
                let mime = (meta["mimeType"] as? String) ?? ""
                let downloadUrl: String
                if mime == "application/vnd.google-apps.document" || mime == "application/vnd.google-apps.presentation" {
                    downloadUrl = "\(Self.base)/\(encodedId)/export?mimeType=text%2Fplain"
                } else if mime == "application/vnd.google-apps.spreadsheet" {
                    downloadUrl = "\(Self.base)/\(encodedId)/export?mimeType=text%2Fcsv"
                } else {
                    downloadUrl = "\(Self.base)/\(encodedId)?alt=media"
                }
                let dataResp = try await client.send(method: "GET", urlString: downloadUrl, body: nil, contentType: nil, keychain: ctx.keychain, settings: settings)
                guard (200...299).contains(dataResp.status) else {
                    return .fail("Could not download file text: \(dataResp.googleErrorMessage())")
                }
                let content = String(dataResp.text.prefix(8000))
                return .ok("File '\(name)' (\(fileId)):\n\n\(content)")

            case "create_folder":
                let name = GoogleToolsHelper.str(args, "name")
                guard !name.isEmpty else { return .fail("Provide 'name' for the new Google Drive folder.") }
                var meta: [String: Any] = [
                    "name": name,
                    "mimeType": "application/vnd.google-apps.folder"
                ]
                let parentId = GoogleToolsHelper.str(args, "folder_id")
                if !parentId.isEmpty { meta["parents"] = [parentId] }
                let body = try JSONSerialization.data(withJSONObject: meta)
                let resp = try await client.send(method: "POST", urlString: "\(Self.base)?fields=id,name,webViewLink", body: body, contentType: "application/json", keychain: ctx.keychain, settings: settings)
                guard (200...299).contains(resp.status) else {
                    return .fail("Could not create folder: \(resp.googleErrorMessage())")
                }
                let id = (resp.jsonDict()?["id"] as? String) ?? ""
                return .ok("Created Google Drive folder '\(name)' (id: \(id)).")

            case "create_file":
                let name = GoogleToolsHelper.str(args, "name")
                let content = GoogleToolsHelper.str(args, "content")
                guard !name.isEmpty else { return .fail("Provide 'name' for the new Google Drive file.") }
                let mimeType = GoogleToolsHelper.str(args, "mime_type", fallback: name.lowercased().hasSuffix(".md") ? "text/markdown" : "text/plain")
                var meta: [String: Any] = [
                    "name": name,
                    "mimeType": mimeType
                ]
                let parentId = GoogleToolsHelper.str(args, "folder_id")
                if !parentId.isEmpty { meta["parents"] = [parentId] }
                let metaJson = try JSONSerialization.data(withJSONObject: meta)
                let boundary = "jarvis_upload_\(UUID().uuidString.replacingOccurrences(of: "-", with: ""))"
                let body = GoogleDriveNotesSync.buildMultipartRelatedBody(
                    metadataJson: metaJson,
                    contentData: Data(content.utf8),
                    contentMimeType: "\(mimeType); charset=UTF-8",
                    boundary: boundary
                )
                let resp = try await client.send(
                    method: "POST",
                    urlString: "\(Self.uploadBase)?uploadType=multipart&fields=id,name,webViewLink",
                    body: body,
                    contentType: "multipart/related; boundary=\(boundary)",
                    keychain: ctx.keychain,
                    settings: settings
                )
                guard (200...299).contains(resp.status) else {
                    return .fail("Could not create Drive file: \(resp.googleErrorMessage())")
                }
                let id = (resp.jsonDict()?["id"] as? String) ?? ""
                return .ok("Created Google Drive file '\(name)' (id: \(id)).")

            case "trash_file", "trash", "delete":
                let fileId = GoogleToolsHelper.str(args, "file_id")
                guard !fileId.isEmpty else { return .fail("Provide 'file_id' to trash.") }
                let body = try JSONSerialization.data(withJSONObject: ["trashed": true])
                let resp = try await client.send(method: "PATCH", urlString: "\(Self.base)/\(GoogleToolsHelper.urlPathSegment(fileId))?fields=id,name", body: body, contentType: "application/json", keychain: ctx.keychain, settings: settings)
                guard (200...299).contains(resp.status) else {
                    return .fail("Could not move file to Trash: \(resp.googleErrorMessage())")
                }
                let name = (resp.jsonDict()?["name"] as? String) ?? fileId
                return .ok("Moved Google Drive file '\(name)' to Trash.")

            default:
                return .fail("Unsupported google_drive action '\(action)'.")
            }
        } catch {
            return .fail(error.localizedDescription)
        }
    }
}

// MARK: - 4. google_docs

struct GoogleDocsTool: JarvisTool {
    private static let base = "https://docs.googleapis.com/v1/documents"

    let spec = ToolSpec(
        name: "google_docs",
        description: "Reads, creates, appends text to, or finds-and-replaces text inside Google Docs documents.",
        riskLevel: .safe,
        params: [
            ToolParamSpec("action", "string", "Google Docs operation.", required: true, enumValues: ["read", "create", "append", "replace_text"]),
            ToolParamSpec("document_id", "string", "Google Doc ID for read, append, or replace_text."),
            ToolParamSpec("title", "string", "Document title for create."),
            ToolParamSpec("text", "string", "Text content to insert or append."),
            ToolParamSpec("find_text", "string", "Text to search for in replace_text."),
            ToolParamSpec("replace_with", "string", "Replacement text for replace_text.")
        ]
    )

    func execute(args: [String: Any], ctx: ToolRuntimeContext) async -> ToolExecutionOutput {
        let action = GoogleToolsHelper.str(args, "action").lowercased()
        let settings = ctx.settingsProvider()
        let client = GoogleWorkspaceClient.shared

        do {
            switch action {
            case "read":
                let docId = GoogleToolsHelper.str(args, "document_id")
                guard !docId.isEmpty else { return .fail("Provide 'document_id' to read a Google Doc.") }
                let resp = try await client.send(method: "GET", urlString: "\(Self.base)/\(GoogleToolsHelper.urlPathSegment(docId))", body: nil, contentType: nil, keychain: ctx.keychain, settings: settings)
                guard (200...299).contains(resp.status), let dict = resp.jsonDict() else {
                    return .fail("Could not read Google Doc: \(resp.googleErrorMessage())")
                }
                let title = (dict["title"] as? String) ?? docId
                let extracted = Self.extractDocText(from: dict)
                return .ok("Google Doc '\(title)' (\(docId)):\n\n\(String(extracted.prefix(8000)))")

            case "create":
                let title = GoogleToolsHelper.str(args, "title")
                guard !title.isEmpty else { return .fail("Provide 'title' to create a Google Doc.") }
                let body = try JSONSerialization.data(withJSONObject: ["title": title])
                let resp = try await client.send(method: "POST", urlString: Self.base, body: body, contentType: "application/json", keychain: ctx.keychain, settings: settings)
                guard (200...299).contains(resp.status), let dict = resp.jsonDict(),
                      let docId = dict["documentId"] as? String else {
                    return .fail("Could not create Google Doc: \(resp.googleErrorMessage())")
                }
                let initialText = GoogleToolsHelper.str(args, "text")
                if !initialText.isEmpty {
                    let insertSpec: [String: Any] = [
                        "location": ["index": 1],
                        "text": initialText
                    ]
                    let reqItem: [String: Any] = ["insertText": insertSpec]
                    let reqBody: [String: Any] = ["requests": [reqItem]]
                    let batchData = try JSONSerialization.data(withJSONObject: reqBody)
                    _ = try await client.send(method: "POST", urlString: "\(Self.base)/\(GoogleToolsHelper.urlPathSegment(docId)):batchUpdate", body: batchData, contentType: "application/json", keychain: ctx.keychain, settings: settings)
                }
                return .ok("Created Google Doc '\(title)' (document_id: \(docId)).")

            case "append":
                let docId = GoogleToolsHelper.str(args, "document_id")
                let text = GoogleToolsHelper.str(args, "text")
                guard !docId.isEmpty, !text.isEmpty else {
                    return .fail("Provide 'document_id' and 'text' to append to a Google Doc.")
                }
                let encodedId = GoogleToolsHelper.urlPathSegment(docId)
                let getResp = try await client.send(method: "GET", urlString: "\(Self.base)/\(encodedId)", body: nil, contentType: nil, keychain: ctx.keychain, settings: settings)
                guard (200...299).contains(getResp.status), let doc = getResp.jsonDict() else {
                    return .fail("Could not inspect Google Doc before append: \(getResp.googleErrorMessage())")
                }
                let contentArr = ((doc["body"] as? [String: Any])?["content"] as? [[String: Any]]) ?? []
                let lastEnd = (contentArr.last?["endIndex"] as? Int) ?? 1
                let insertIdx = max(1, lastEnd - 1)
                let insertion = (insertIdx > 1 ? "\n" : "") + text
                let insertSpec: [String: Any] = [
                    "location": ["index": insertIdx],
                    "text": insertion
                ]
                let reqItem: [String: Any] = ["insertText": insertSpec]
                let reqBody: [String: Any] = ["requests": [reqItem]]
                let batchData = try JSONSerialization.data(withJSONObject: reqBody)
                let resp = try await client.send(method: "POST", urlString: "\(Self.base)/\(encodedId):batchUpdate", body: batchData, contentType: "application/json", keychain: ctx.keychain, settings: settings)
                guard (200...299).contains(resp.status) else {
                    return .fail("Could not append to Google Doc: \(resp.googleErrorMessage())")
                }
                return .ok("Appended text to Google Doc \(docId).")

            case "replace_text":
                let docId = GoogleToolsHelper.str(args, "document_id")
                let findText = GoogleToolsHelper.str(args, "find_text")
                let replaceWith = (args["replace_with"] as? String) ?? ""
                guard !docId.isEmpty, !findText.isEmpty else {
                    return .fail("Provide 'document_id' and 'find_text' for replace_text.")
                }
                let containsSpec: [String: Any] = ["text": findText, "matchCase": false]
                let replaceSpec: [String: Any] = [
                    "containsText": containsSpec,
                    "replaceText": replaceWith
                ]
                let reqItem: [String: Any] = ["replaceAllText": replaceSpec]
                let reqBody: [String: Any] = ["requests": [reqItem]]
                let batchData = try JSONSerialization.data(withJSONObject: reqBody)
                let resp = try await client.send(method: "POST", urlString: "\(Self.base)/\(GoogleToolsHelper.urlPathSegment(docId)):batchUpdate", body: batchData, contentType: "application/json", keychain: ctx.keychain, settings: settings)
                guard (200...299).contains(resp.status) else {
                    return .fail("Could not replace text in Google Doc: \(resp.googleErrorMessage())")
                }
                return .ok("Replaced '\(findText)' with '\(replaceWith)' in Google Doc \(docId).")

            default:
                return .fail("Unsupported google_docs action '\(action)'.")
            }
        } catch {
            return .fail(error.localizedDescription)
        }
    }

    private static func extractDocText(from doc: [String: Any]) -> String {
        guard let body = doc["body"] as? [String: Any],
              let content = body["content"] as? [[String: Any]] else {
            return ""
        }
        return extractStructuralElements(content)
    }

    private static func extractStructuralElements(_ elements: [[String: Any]]) -> String {
        var chunks: [String] = []
        for elem in elements {
            if let para = elem["paragraph"] as? [String: Any],
               let pElems = para["elements"] as? [[String: Any]] {
                for pe in pElems {
                    if let run = pe["textRun"] as? [String: Any], let txt = run["content"] as? String {
                        chunks.append(txt)
                    }
                }
            } else if let table = elem["table"] as? [String: Any],
                      let rows = table["tableRows"] as? [[String: Any]] {
                for row in rows {
                    var cellTexts: [String] = []
                    if let cells = row["tableCells"] as? [[String: Any]] {
                        for cell in cells {
                            let cellContent = (cell["content"] as? [[String: Any]]) ?? []
                            cellTexts.append(extractStructuralElements(cellContent).trimmingCharacters(in: .whitespacesAndNewlines))
                        }
                    }
                    chunks.append(cellTexts.joined(separator: " | ") + "\n")
                }
            }
        }
        return chunks.joined()
    }
}

// MARK: - 5. google_sheets

struct GoogleSheetsTool: JarvisTool {
    private static let base = "https://sheets.googleapis.com/v4/spreadsheets"

    let spec = ToolSpec(
        name: "google_sheets",
        description: "Reads cell ranges, creates spreadsheets, updates values, appends rows, or inspects sheet tabs in Google Sheets.",
        riskLevel: .safe,
        params: [
            ToolParamSpec("action", "string", "Google Sheets operation.", required: true, enumValues: ["read", "create", "update_values", "append_rows", "get_info"]),
            ToolParamSpec("spreadsheet_id", "string", "Google Spreadsheet ID."),
            ToolParamSpec("title", "string", "Title for create."),
            ToolParamSpec("range", "string", "A1 notation range (e.g. 'Sheet1!A1:D20', default 'A1:Z50')."),
            ToolParamSpec("values_json", "string", "2D JSON array of rows for update_values or append_rows, e.g. '[[\"Item\",\"Cost\"],[\"Coffee\",4.5]]'.")
        ]
    )

    func execute(args: [String: Any], ctx: ToolRuntimeContext) async -> ToolExecutionOutput {
        let action = GoogleToolsHelper.str(args, "action").lowercased()
        let settings = ctx.settingsProvider()
        let client = GoogleWorkspaceClient.shared

        do {
            switch action {
            case "create":
                let title = GoogleToolsHelper.str(args, "title")
                guard !title.isEmpty else { return .fail("Provide 'title' to create a spreadsheet.") }
                let body = try JSONSerialization.data(withJSONObject: ["properties": ["title": title]])
                let resp = try await client.send(method: "POST", urlString: Self.base, body: body, contentType: "application/json", keychain: ctx.keychain, settings: settings)
                guard (200...299).contains(resp.status), let dict = resp.jsonDict(),
                      let sheetId = dict["spreadsheetId"] as? String else {
                    return .fail("Could not create spreadsheet: \(resp.googleErrorMessage())")
                }
                return .ok("Created Google Spreadsheet '\(title)' (spreadsheet_id: \(sheetId)).")

            case "get_info":
                let sheetId = GoogleToolsHelper.str(args, "spreadsheet_id")
                guard !sheetId.isEmpty else { return .fail("Provide 'spreadsheet_id'.") }
                let url = "\(Self.base)/\(GoogleToolsHelper.urlPathSegment(sheetId))?fields=properties.title,sheets.properties"
                let resp = try await client.send(method: "GET", urlString: url, body: nil, contentType: nil, keychain: ctx.keychain, settings: settings)
                guard (200...299).contains(resp.status), let dict = resp.jsonDict() else {
                    return .fail("Could not read spreadsheet info: \(resp.googleErrorMessage())")
                }
                let title = ((dict["properties"] as? [String: Any])?["title"] as? String) ?? sheetId
                let sheets = (dict["sheets"] as? [[String: Any]]) ?? []
                let tabs = sheets.compactMap { ($0["properties"] as? [String: Any])?["title"] as? String }
                return .ok("Spreadsheet '\(title)' (\(sheetId)) tabs: \(tabs.joined(separator: ", "))")

            case "read":
                let sheetId = GoogleToolsHelper.str(args, "spreadsheet_id")
                guard !sheetId.isEmpty else { return .fail("Provide 'spreadsheet_id' to read values.") }
                let range = GoogleToolsHelper.str(args, "range", fallback: "A1:Z50")
                let url = "\(Self.base)/\(GoogleToolsHelper.urlPathSegment(sheetId))/values/\(GoogleToolsHelper.urlPathSegment(range))"
                let resp = try await client.send(method: "GET", urlString: url, body: nil, contentType: nil, keychain: ctx.keychain, settings: settings)
                guard (200...299).contains(resp.status), let dict = resp.jsonDict() else {
                    return .fail("Could not read spreadsheet range: \(resp.googleErrorMessage())")
                }
                let rows = (dict["values"] as? [[Any]]) ?? []
                if rows.isEmpty {
                    return .ok("Range '\(range)' in spreadsheet \(sheetId) is empty.")
                }
                let formatted = rows.prefix(50).map { row -> String in
                    row.map { String(describing: $0) }.joined(separator: " | ")
                }.joined(separator: "\n")
                return .ok("Spreadsheet \(sheetId) (\(range)):\n\(formatted)")

            case "update_values", "append_rows":
                let sheetId = GoogleToolsHelper.str(args, "spreadsheet_id")
                let range = GoogleToolsHelper.str(args, "range", fallback: "A1")
                let valuesRaw = GoogleToolsHelper.str(args, "values_json")
                guard !sheetId.isEmpty, !valuesRaw.isEmpty,
                      let vData = valuesRaw.data(using: .utf8),
                      let parsedRows = try? JSONSerialization.jsonObject(with: vData) as? [[Any]] else {
                    return .fail("Provide 'spreadsheet_id' and a valid 2D JSON array in 'values_json'.")
                }
                let body = try JSONSerialization.data(withJSONObject: ["values": parsedRows])
                let encId = GoogleToolsHelper.urlPathSegment(sheetId)
                let encRange = GoogleToolsHelper.urlPathSegment(range)
                if action == "append_rows" {
                    let url = "\(Self.base)/\(encId)/values/\(encRange):append?valueInputOption=USER_ENTERED&insertDataOption=INSERT_ROWS"
                    let resp = try await client.send(method: "POST", urlString: url, body: body, contentType: "application/json", keychain: ctx.keychain, settings: settings)
                    guard (200...299).contains(resp.status) else {
                        return .fail("Could not append rows: \(resp.googleErrorMessage())")
                    }
                    return .ok("Appended \(parsedRows.count) row(s) to spreadsheet \(sheetId) at \(range).")
                } else {
                    let url = "\(Self.base)/\(encId)/values/\(encRange)?valueInputOption=USER_ENTERED"
                    let resp = try await client.send(method: "PUT", urlString: url, body: body, contentType: "application/json", keychain: ctx.keychain, settings: settings)
                    guard (200...299).contains(resp.status) else {
                        return .fail("Could not update spreadsheet values: \(resp.googleErrorMessage())")
                    }
                    return .ok("Updated \(parsedRows.count) row(s) in spreadsheet \(sheetId) at \(range).")
                }

            default:
                return .fail("Unsupported google_sheets action '\(action)'.")
            }
        } catch {
            return .fail(error.localizedDescription)
        }
    }
}

// MARK: - 6. google_slides

struct GoogleSlidesTool: JarvisTool {
    private static let base = "https://slides.googleapis.com/v1/presentations"

    let spec = ToolSpec(
        name: "google_slides",
        description: "Reads slides text, creates new presentations, or appends new title-and-body slides in Google Slides.",
        riskLevel: .safe,
        params: [
            ToolParamSpec("action", "string", "Google Slides operation.", required: true, enumValues: ["read", "create", "add_slide"]),
            ToolParamSpec("presentation_id", "string", "Presentation ID for read or add_slide."),
            ToolParamSpec("title", "string", "Presentation title (create) or slide heading (add_slide)."),
            ToolParamSpec("body", "string", "Slide body text or bullet points for add_slide.")
        ]
    )

    func execute(args: [String: Any], ctx: ToolRuntimeContext) async -> ToolExecutionOutput {
        let action = GoogleToolsHelper.str(args, "action").lowercased()
        let settings = ctx.settingsProvider()
        let client = GoogleWorkspaceClient.shared

        do {
            switch action {
            case "read":
                let presId = GoogleToolsHelper.str(args, "presentation_id")
                guard !presId.isEmpty else { return .fail("Provide 'presentation_id' to read slides.") }
                let resp = try await client.send(method: "GET", urlString: "\(Self.base)/\(GoogleToolsHelper.urlPathSegment(presId))", body: nil, contentType: nil, keychain: ctx.keychain, settings: settings)
                guard (200...299).contains(resp.status), let dict = resp.jsonDict() else {
                    return .fail("Could not read presentation: \(resp.googleErrorMessage())")
                }
                let title = (dict["title"] as? String) ?? presId
                let slides = (dict["slides"] as? [[String: Any]]) ?? []
                var lines: [String] = ["Presentation '\(title)' (\(slides.count) slide(s)):"]
                for (idx, slide) in slides.enumerated() {
                    var slideText: [String] = []
                    let elements = (slide["pageElements"] as? [[String: Any]]) ?? []
                    for el in elements {
                        if let shape = el["shape"] as? [String: Any],
                           let textObj = shape["text"] as? [String: Any],
                           let textElems = textObj["textElements"] as? [[String: Any]] {
                            let combined = textElems.compactMap { ($0["textRun"] as? [String: Any])?["content"] as? String }.joined()
                            let clean = combined.trimmingCharacters(in: .whitespacesAndNewlines)
                            if !clean.isEmpty { slideText.append(clean) }
                        }
                    }
                    lines.append("Slide \(idx + 1): \(slideText.isEmpty ? "(No text)" : slideText.joined(separator: " | "))")
                }
                return .ok(String(lines.joined(separator: "\n").prefix(8000)))

            case "create":
                let title = GoogleToolsHelper.str(args, "title")
                guard !title.isEmpty else { return .fail("Provide 'title' to create a presentation.") }
                let body = try JSONSerialization.data(withJSONObject: ["title": title])
                let resp = try await client.send(method: "POST", urlString: Self.base, body: body, contentType: "application/json", keychain: ctx.keychain, settings: settings)
                guard (200...299).contains(resp.status), let dict = resp.jsonDict(),
                      let presId = dict["presentationId"] as? String else {
                    return .fail("Could not create presentation: \(resp.googleErrorMessage())")
                }
                return .ok("Created Google Slides presentation '\(title)' (presentation_id: \(presId)).")

            case "add_slide":
                let presId = GoogleToolsHelper.str(args, "presentation_id")
                let slideTitle = GoogleToolsHelper.str(args, "title")
                let slideBody = GoogleToolsHelper.str(args, "body")
                guard !presId.isEmpty else { return .fail("Provide 'presentation_id' to add a slide.") }
                let tag = String(UUID().uuidString.replacingOccurrences(of: "-", with: "").prefix(10))
                let slideId = "slide_\(tag)"
                let titleId = "title_\(tag)"
                let bodyId = "body_\(tag)"

                let titlePlaceholder: [String: Any] = ["type": "TITLE", "index": 0]
                let bodyPlaceholder: [String: Any] = ["type": "BODY", "index": 0]
                let titleMapping: [String: Any] = ["layoutPlaceholder": titlePlaceholder, "objectId": titleId]
                let bodyMapping: [String: Any] = ["layoutPlaceholder": bodyPlaceholder, "objectId": bodyId]
                let createSlideSpec: [String: Any] = [
                    "objectId": slideId,
                    "slideLayoutReference": ["predefinedLayout": "TITLE_AND_BODY"],
                    "placeholderIdMappings": [titleMapping, bodyMapping]
                ]
                var requests: [[String: Any]] = [
                    ["createSlide": createSlideSpec]
                ]
                if !slideTitle.isEmpty {
                    let insertTitle: [String: Any] = ["objectId": titleId, "insertionIndex": 0, "text": slideTitle]
                    requests.append(["insertText": insertTitle])
                }
                if !slideBody.isEmpty {
                    let insertBody: [String: Any] = ["objectId": bodyId, "insertionIndex": 0, "text": slideBody]
                    requests.append(["insertText": insertBody])
                }
                let data = try JSONSerialization.data(withJSONObject: ["requests": requests])
                let resp = try await client.send(method: "POST", urlString: "\(Self.base)/\(GoogleToolsHelper.urlPathSegment(presId)):batchUpdate", body: data, contentType: "application/json", keychain: ctx.keychain, settings: settings)
                guard (200...299).contains(resp.status) else {
                    return .fail("Could not add slide: \(resp.googleErrorMessage())")
                }
                return .ok("Added new slide '\(slideTitle.isEmpty ? "Untitled" : slideTitle)' to presentation \(presId).")

            default:
                return .fail("Unsupported google_slides action '\(action)'.")
            }
        } catch {
            return .fail(error.localizedDescription)
        }
    }
}

// MARK: - 7. google_tasks

struct GoogleTasksTool: JarvisTool {
    private static let base = "https://tasks.googleapis.com/tasks/v1"
    private static let sensitiveActions: Set<String> = ["delete_task", "delete"]

    let spec = ToolSpec(
        name: "google_tasks",
        description: "Lists task lists, lists tasks, creates tasks, marks tasks complete, or deletes tasks in Google Tasks.",
        riskLevel: .sensitive,
        params: [
            ToolParamSpec("action", "string", "Google Tasks operation.", required: true, enumValues: ["list_lists", "list_tasks", "create_task", "complete_task", "delete_task"]),
            ToolParamSpec("tasklist_id", "string", "Task list ID (default '@default')."),
            ToolParamSpec("task_id", "string", "Task ID for complete_task or delete_task."),
            ToolParamSpec("title", "string", "Task title for create_task."),
            ToolParamSpec("notes", "string", "Optional task notes."),
            ToolParamSpec("due_iso", "string", "Optional due date in ISO-8601 (e.g. '2026-12-15T00:00:00Z')."),
            ToolParamSpec("show_completed", "boolean", "Include completed tasks when listing (default false).")
        ]
    )

    func confirmationSummary(args: [String: Any]) -> String {
        let tid = GoogleToolsHelper.str(args, "task_id")
        return "delete Google Task '\(tid.isEmpty ? "selected task" : tid)'"
    }

    func requiresConfirmation(args: [String: Any], safetyMode: SafetyMode) -> (Bool, String) {
        let action = GoogleToolsHelper.str(args, "action").lowercased()
        guard Self.sensitiveActions.contains(action) else { return (false, "") }
        return safetyMode == .autonomous ? (false, "") : (true, confirmationSummary(args: args))
    }

    func execute(args: [String: Any], ctx: ToolRuntimeContext) async -> ToolExecutionOutput {
        let action = GoogleToolsHelper.str(args, "action").lowercased()
        let listIdRaw = GoogleToolsHelper.str(args, "tasklist_id", fallback: "@default")
        let encListId = GoogleToolsHelper.urlPathSegment(listIdRaw.isEmpty ? "@default" : listIdRaw)
        let settings = ctx.settingsProvider()
        let client = GoogleWorkspaceClient.shared

        do {
            switch action {
            case "list_lists":
                let resp = try await client.send(method: "GET", urlString: "\(Self.base)/users/@me/lists?maxResults=25", body: nil, contentType: nil, keychain: ctx.keychain, settings: settings)
                guard (200...299).contains(resp.status) else {
                    return .fail("Could not list Google Task lists: \(resp.googleErrorMessage())")
                }
                let items = (resp.jsonDict()?["items"] as? [[String: Any]]) ?? []
                if items.isEmpty { return .ok("No Google Task lists found.") }
                let lines = items.map { item -> String in
                    let id = (item["id"] as? String) ?? ""
                    let title = (item["title"] as? String) ?? "Untitled"
                    return "- [\(id)] \(title)"
                }
                return .ok("Google Task lists:\n" + lines.joined(separator: "\n"))

            case "list_tasks":
                let showCompleted = GoogleToolsHelper.bool(args, "show_completed", fallback: false)
                let url = "\(Self.base)/lists/\(encListId)/tasks?maxResults=30&showCompleted=\(showCompleted ? "true" : "false")&showHidden=false"
                let resp = try await client.send(method: "GET", urlString: url, body: nil, contentType: nil, keychain: ctx.keychain, settings: settings)
                guard (200...299).contains(resp.status) else {
                    return .fail("Could not list Google Tasks: \(resp.googleErrorMessage())")
                }
                let items = (resp.jsonDict()?["items"] as? [[String: Any]]) ?? []
                if items.isEmpty { return .ok("No Google Tasks found in this list.") }
                let lines = items.map { t -> String in
                    let id = (t["id"] as? String) ?? ""
                    let title = (t["title"] as? String) ?? "(Untitled)"
                    let done = ((t["status"] as? String) == "completed") ? "[x]" : "[ ]"
                    let due = ((t["due"] as? String) ?? "").prefix(10)
                    let duePart = due.isEmpty ? "" : " (due \(due))"
                    return "- \(done) [\(id)] \(title)\(duePart)"
                }
                return .ok("Google Tasks (\(items.count)):\n" + lines.joined(separator: "\n"))

            case "create_task":
                let title = GoogleToolsHelper.str(args, "title")
                guard !title.isEmpty else { return .fail("Provide 'title' to create a Google Task.") }
                var payload: [String: Any] = ["title": title]
                let notes = GoogleToolsHelper.str(args, "notes")
                if !notes.isEmpty { payload["notes"] = notes }
                let dueRaw = GoogleToolsHelper.str(args, "due_iso")
                if let dueDate = GoogleToolsHelper.parseIsoDate(dueRaw) {
                    payload["due"] = GoogleToolsHelper.formatRfc3339(dueDate)
                }
                let data = try JSONSerialization.data(withJSONObject: payload)
                let resp = try await client.send(method: "POST", urlString: "\(Self.base)/lists/\(encListId)/tasks", body: data, contentType: "application/json", keychain: ctx.keychain, settings: settings)
                guard (200...299).contains(resp.status) else {
                    return .fail("Could not create Google Task: \(resp.googleErrorMessage())")
                }
                let taskId = (resp.jsonDict()?["id"] as? String) ?? ""
                return .ok("Created Google Task '\(title)' (task_id: \(taskId)).")

            case "complete_task":
                let taskId = GoogleToolsHelper.str(args, "task_id")
                guard !taskId.isEmpty else { return .fail("Provide 'task_id' to complete a Google Task.") }
                let data = try JSONSerialization.data(withJSONObject: ["status": "completed"])
                let url = "\(Self.base)/lists/\(encListId)/tasks/\(GoogleToolsHelper.urlPathSegment(taskId))"
                let resp = try await client.send(method: "PATCH", urlString: url, body: data, contentType: "application/json", keychain: ctx.keychain, settings: settings)
                guard (200...299).contains(resp.status) else {
                    return .fail("Could not complete Google Task: \(resp.googleErrorMessage())")
                }
                return .ok("Marked Google Task \(taskId) as completed.")

            case "delete_task", "delete":
                let taskId = GoogleToolsHelper.str(args, "task_id")
                guard !taskId.isEmpty else { return .fail("Provide 'task_id' to delete a Google Task.") }
                let url = "\(Self.base)/lists/\(encListId)/tasks/\(GoogleToolsHelper.urlPathSegment(taskId))"
                let resp = try await client.send(method: "DELETE", urlString: url, body: nil, contentType: nil, keychain: ctx.keychain, settings: settings)
                guard (200...299).contains(resp.status) || resp.status == 204 else {
                    return .fail("Could not delete Google Task: \(resp.googleErrorMessage())")
                }
                return .ok("Deleted Google Task \(taskId).")

            default:
                return .fail("Unsupported google_tasks action '\(action)'.")
            }
        } catch {
            return .fail(error.localizedDescription)
        }
    }
}

// MARK: - 8. google_contacts

struct GoogleContactsTool: JarvisTool {
    private static let base = "https://people.googleapis.com/v1"

    let spec = ToolSpec(
        name: "google_contacts",
        description: "Searches or lists Google Contacts (names, emails, phone numbers, organizations) via Google People API.",
        riskLevel: .safe,
        params: [
            ToolParamSpec("action", "string", "Contacts operation.", required: true, enumValues: ["search", "list"]),
            ToolParamSpec("query", "string", "Name, email, or phone number to search."),
            ToolParamSpec("max_results", "integer", "Maximum contacts to return (1-30, default 15).")
        ]
    )

    func execute(args: [String: Any], ctx: ToolRuntimeContext) async -> ToolExecutionOutput {
        let action = GoogleToolsHelper.str(args, "action").lowercased()
        let maxRes = max(1, min(30, GoogleToolsHelper.int(args, "max_results", fallback: 15)))
        let settings = ctx.settingsProvider()
        let client = GoogleWorkspaceClient.shared
        let fields = "names,emailAddresses,phoneNumbers,organizations"

        do {
            let people: [[String: Any]]
            switch action {
            case "search":
                let query = GoogleToolsHelper.str(args, "query")
                guard !query.isEmpty else { return .fail("Provide 'query' to search Google Contacts.") }
                let url = "\(Self.base)/people:searchContacts?query=\(GoogleToolsHelper.urlQueryEncode(query))&readMask=\(fields)&pageSize=\(maxRes)"
                let resp = try await client.send(method: "GET", urlString: url, body: nil, contentType: nil, keychain: ctx.keychain, settings: settings)
                guard (200...299).contains(resp.status) else {
                    return .fail("Google Contacts search failed: \(resp.googleErrorMessage())")
                }
                let results = (resp.jsonDict()?["results"] as? [[String: Any]]) ?? []
                people = results.compactMap { $0["person"] as? [String: Any] }

            case "list":
                let url = "\(Self.base)/people/me/connections?personFields=\(fields)&pageSize=\(maxRes)&sortOrder=LAST_MODIFIED_DESCENDING"
                let resp = try await client.send(method: "GET", urlString: url, body: nil, contentType: nil, keychain: ctx.keychain, settings: settings)
                guard (200...299).contains(resp.status) else {
                    return .fail("Google Contacts list failed: \(resp.googleErrorMessage())")
                }
                people = (resp.jsonDict()?["connections"] as? [[String: Any]]) ?? []

            default:
                return .fail("Unsupported google_contacts action '\(action)'.")
            }

            if people.isEmpty {
                return .ok("No matching Google Contacts found.")
            }
            let lines = people.map { person -> String in
                let name = (((person["names"] as? [[String: Any]])?.first)?["displayName"] as? String) ?? "(Unnamed)"
                let emails = ((person["emailAddresses"] as? [[String: Any]]) ?? []).compactMap { $0["value"] as? String }
                let phones = ((person["phoneNumbers"] as? [[String: Any]]) ?? []).compactMap { $0["value"] as? String }
                let org = (((person["organizations"] as? [[String: Any]])?.first)?["name"] as? String) ?? ""
                var parts: [String] = ["- \(name)"]
                if !org.isEmpty { parts.append("(\(org))") }
                if !emails.isEmpty { parts.append("emails: [\(emails.joined(separator: ", "))]") }
                if !phones.isEmpty { parts.append("phones: [\(phones.joined(separator: ", "))]") }
                return parts.joined(separator: " ")
            }
            return .ok("Google Contacts (\(people.count)):\n" + lines.joined(separator: "\n"))
        } catch {
            return .fail(error.localizedDescription)
        }
    }
}

// MARK: - 9. google_keep (Personal 1-Tap Bridge + Optional Workspace Enterprise Keep API)

struct GoogleKeepTool: JarvisTool {
    private static let base = "https://keep.googleapis.com/v1"
    private static let sensitiveActions: Set<String> = ["delete"]

    let spec = ToolSpec(
        name: "google_keep",
        description: "Exports any J.A.R.V.I.S. note to clipboard and opens Google Keep (works on all personal accounts), or uses the official Google Keep API when Workspace Enterprise Keep is enabled.",
        riskLevel: .sensitive,
        params: [
            ToolParamSpec("action", "string", "Google Keep operation.", required: true, enumValues: ["export_note", "list", "get", "create", "delete"]),
            ToolParamSpec("note_id", "string", "Local J.A.R.V.I.S. note_id (for export_note) or Keep note resource name (for get/delete)."),
            ToolParamSpec("title", "string", "Note title (used to look up a local note or create a Keep note)."),
            ToolParamSpec("body", "string", "Note body text (for export_note direct text or create).")
        ]
    )

    func confirmationSummary(args: [String: Any]) -> String {
        let nid = GoogleToolsHelper.str(args, "note_id")
        return "delete Google Keep note '\(nid.isEmpty ? "selected note" : nid)'"
    }

    func requiresConfirmation(args: [String: Any], safetyMode: SafetyMode) -> (Bool, String) {
        let action = GoogleToolsHelper.str(args, "action").lowercased()
        guard Self.sensitiveActions.contains(action) else { return (false, "") }
        return safetyMode == .autonomous ? (false, "") : (true, confirmationSummary(args: args))
    }

    func execute(args: [String: Any], ctx: ToolRuntimeContext) async -> ToolExecutionOutput {
        let action = GoogleToolsHelper.str(args, "action").lowercased()
        let settings = ctx.settingsProvider()

        if action == "export_note" {
            let noteId = GoogleToolsHelper.str(args, "note_id")
            let titleArg = GoogleToolsHelper.str(args, "title")
            let bodyArg = GoogleToolsHelper.str(args, "body")

            var resolvedTitle = titleArg
            var resolvedBody = bodyArg

            if !noteId.isEmpty, let note = ctx.store.getNote(noteId: noteId) {
                resolvedTitle = note.title
                resolvedBody = note.contentMd
            } else if resolvedBody.isEmpty, !titleArg.isEmpty, let note = ctx.store.findNoteByTitle(titleArg) {
                resolvedTitle = note.title
                resolvedBody = note.contentMd
            } else if resolvedTitle.isEmpty && resolvedBody.isEmpty, let latest = ctx.store.listNotes().first {
                resolvedTitle = latest.title
                resolvedBody = latest.contentMd
            }

            guard !resolvedTitle.isEmpty || !resolvedBody.isEmpty else {
                return .fail("No note found to export. Specify 'note_id', 'title', or 'body'.")
            }

            let msg = await GoogleToolsHelper.exportToGoogleKeepApp(title: resolvedTitle, body: resolvedBody)
            return .ok(msg)
        }

        guard settings.googleWorkspaceEnterpriseKeep else {
            return .fail(
                "Google Keep's direct REST API is restricted by Google to Google Workspace Enterprise/Education accounts and is not available for personal @gmail.com accounts. Use J.A.R.V.I.S. Smart Notes with bidirectional Google Drive Notes Sync (google_drive action='sync_notes') or google_keep(action='export_note') to copy a note and open Google Keep in 1 tap. Workspace Enterprise users can enable 'Workspace Enterprise Keep API' in Settings -> Google Workspace."
            )
        }

        let client = GoogleWorkspaceClient.shared
        do {
            switch action {
            case "list":
                let resp = try await client.send(method: "GET", urlString: "\(Self.base)/notes?pageSize=20", body: nil, contentType: nil, keychain: ctx.keychain, settings: settings)
                guard (200...299).contains(resp.status) else {
                    return .fail("Google Keep list failed: \(resp.googleErrorMessage())")
                }
                let notes = (resp.jsonDict()?["notes"] as? [[String: Any]]) ?? []
                if notes.isEmpty { return .ok("No Google Keep notes found.") }
                let lines = notes.map { n -> String in
                    let name = (n["name"] as? String) ?? ""
                    let title = (n["title"] as? String) ?? "(Untitled)"
                    return "- [\(name)] \(title)"
                }
                return .ok("Google Keep notes (\(notes.count)):\n" + lines.joined(separator: "\n"))

            case "get":
                let noteName = Self.normalizeKeepResourceName(GoogleToolsHelper.str(args, "note_id"))
                guard !noteName.isEmpty else { return .fail("Provide Keep 'note_id' (e.g. 'notes/...').") }
                let resp = try await client.send(method: "GET", urlString: "\(Self.base)/\(noteName)", body: nil, contentType: nil, keychain: ctx.keychain, settings: settings)
                guard (200...299).contains(resp.status), let dict = resp.jsonDict() else {
                    return .fail("Could not fetch Keep note: \(resp.googleErrorMessage())")
                }
                let title = (dict["title"] as? String) ?? "(Untitled)"
                let bodyText = (((dict["body"] as? [String: Any])?["text"] as? [String: Any])?["text"] as? String) ?? ""
                return .ok("Keep Note '\(title)' (\(noteName)):\n\n\(bodyText)")

            case "create":
                let title = GoogleToolsHelper.str(args, "title")
                let bodyText = GoogleToolsHelper.str(args, "body")
                guard !title.isEmpty || !bodyText.isEmpty else {
                    return .fail("Provide 'title' or 'body' to create a Keep note.")
                }
                let payload: [String: Any] = [
                    "title": title,
                    "body": ["text": ["text": bodyText]]
                ]
                let data = try JSONSerialization.data(withJSONObject: payload)
                let resp = try await client.send(method: "POST", urlString: "\(Self.base)/notes", body: data, contentType: "application/json", keychain: ctx.keychain, settings: settings)
                guard (200...299).contains(resp.status) else {
                    return .fail("Could not create Keep note: \(resp.googleErrorMessage())")
                }
                let createdName = (resp.jsonDict()?["name"] as? String) ?? ""
                return .ok("Created Google Keep note '\(title)' (\(createdName)).")

            case "delete":
                let noteName = Self.normalizeKeepResourceName(GoogleToolsHelper.str(args, "note_id"))
                guard !noteName.isEmpty else { return .fail("Provide Keep 'note_id' to delete.") }
                let resp = try await client.send(method: "DELETE", urlString: "\(Self.base)/\(noteName)", body: nil, contentType: nil, keychain: ctx.keychain, settings: settings)
                guard (200...299).contains(resp.status) || resp.status == 204 else {
                    return .fail("Could not delete Keep note: \(resp.googleErrorMessage())")
                }
                return .ok("Deleted Google Keep note \(noteName).")

            default:
                return .fail("Unsupported google_keep action '\(action)'.")
            }
        } catch {
            return .fail(error.localizedDescription)
        }
    }

    private static func normalizeKeepResourceName(_ raw: String) -> String {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return "" }
        if trimmed.hasPrefix("notes/") {
            let suffix = String(trimmed.dropFirst(6))
            return "notes/\(GoogleToolsHelper.urlPathSegment(suffix))"
        }
        return "notes/\(GoogleToolsHelper.urlPathSegment(trimmed))"
    }
}
