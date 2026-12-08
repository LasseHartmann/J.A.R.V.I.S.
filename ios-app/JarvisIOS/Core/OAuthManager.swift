import AuthenticationServices
import CryptoKit
import Foundation
import Security
import UIKit

// MARK: - Shared Sendable HTTP Response Container (Swift 6 Strict-Concurrency Safe)

/// Sendable raw HTTP response wrapper so `actor`-isolated API clients never cross actor
/// boundaries with non-Sendable `[String: Any]` dictionaries.
struct HttpApiResponse: Sendable {
    let status: Int
    let data: Data

    var text: String {
        String(data: data, encoding: .utf8) ?? ""
    }

    func jsonDict() -> [String: Any]? {
        guard !data.isEmpty else { return nil }
        return (try? JSONSerialization.jsonObject(with: data)) as? [String: Any]
    }

    func jsonArray() -> [[String: Any]]? {
        guard !data.isEmpty else { return nil }
        return (try? JSONSerialization.jsonObject(with: data)) as? [[String: Any]]
    }

    func googleErrorMessage() -> String {
        if let dict = jsonDict() {
            if let err = dict["error"] as? [String: Any] {
                if let msg = err["message"] as? String, !msg.isEmpty {
                    return msg
                }
                if let statusText = err["status"] as? String, !statusText.isEmpty {
                    return statusText
                }
            }
            if let desc = dict["error_description"] as? String, !desc.isEmpty {
                return desc
            }
            if let errStr = dict["error"] as? String, !errStr.isEmpty {
                return errStr
            }
        }
        let snippet = text.trimmingCharacters(in: .whitespacesAndNewlines)
        return snippet.isEmpty ? "HTTP \(status)" : String(snippet.prefix(240))
    }

    func spotifyErrorInfo() -> (message: String, reason: String) {
        if let dict = jsonDict() {
            if let err = dict["error"] as? [String: Any] {
                let msg = (err["message"] as? String) ?? "HTTP \(status)"
                let reason = (err["reason"] as? String) ?? ""
                return (msg, reason)
            }
            if let desc = dict["error_description"] as? String, !desc.isEmpty {
                return (desc, (dict["error"] as? String) ?? "")
            }
            if let errStr = dict["error"] as? String, !errStr.isEmpty {
                return (errStr, "")
            }
        }
        let snippet = text.trimmingCharacters(in: .whitespacesAndNewlines)
        return (snippet.isEmpty ? "HTTP \(status)" : String(snippet.prefix(240)), "")
    }
}

// MARK: - OAuth Models & Errors

enum OAuthError: LocalizedError, Sendable {
    case missingClientId(String)
    case invalidUrl
    case sessionStartFailed
    case missingCallback
    case cancelled
    case stateMismatch
    case providerError(String)
    case tokenExchangeFailed(String)
    case missingRefreshToken(String)

    var errorDescription: String? {
        switch self {
        case .missingClientId(let service):
            return "Enter your \(service) Client ID in Settings first."
        case .invalidUrl:
            return "Could not construct OAuth authorization URL."
        case .sessionStartFailed:
            return "Could not launch the system authentication session."
        case .missingCallback:
            return "Authentication completed without a callback URL."
        case .cancelled:
            return "Sign-in cancelled."
        case .stateMismatch:
            return "OAuth security state verification failed. Please try again."
        case .providerError(let msg):
            return "OAuth authorization declined: \(msg)"
        case .tokenExchangeFailed(let msg):
            return "OAuth token exchange failed: \(msg)"
        case .missingRefreshToken(let service):
            return "\(service) did not return a refresh token. Revoke previous access or re-consent and try again."
        }
    }
}

struct OAuthTokenResponse: Sendable {
    let accessToken: String
    let refreshToken: String?
    let expiresIn: Int
    let scope: String
}

struct GoogleOAuthLoginResult: Sendable {
    let email: String
    let refreshToken: String
    let accessToken: String
    let expiresIn: Int
}

struct SpotifyOAuthLoginResult: Sendable {
    let accountName: String
    let productTier: String
    let refreshToken: String
    let accessToken: String
    let expiresIn: Int
}

// MARK: - RFC 7636 PKCE & URL Form Encoding Helpers

enum PKCEHelper {
    private static let formUnreserved = CharacterSet(
        charactersIn: "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~"
    )

    static func base64UrlEncode(_ data: Data) -> String {
        data.base64EncodedString()
            .replacingOccurrences(of: "+", with: "-")
            .replacingOccurrences(of: "/", with: "_")
            .replacingOccurrences(of: "=", with: "")
    }

    /// Generates an RFC 7636 PKCE `code_verifier` (default 48 random bytes -> 64 URL-safe chars, within 43..128).
    static func generateCodeVerifier(byteCount: Int = 48) -> String {
        let clampedBytes = max(32, min(96, byteCount))
        var bytes = [UInt8](repeating: 0, count: clampedBytes)
        let status = SecRandomCopyBytes(kSecRandomDefault, bytes.count, &bytes)
        if status != errSecSuccess {
            var rng = SystemRandomNumberGenerator()
            for idx in 0..<bytes.count {
                bytes[idx] = UInt8.random(in: 0...255, using: &rng)
            }
        }
        return base64UrlEncode(Data(bytes))
    }

    /// Computes RFC 7636 `S256` challenge: `BASE64URL(SHA256(ASCII(code_verifier)))`.
    static func computeS256Challenge(_ verifier: String) -> String {
        let digest = SHA256.hash(data: Data(verifier.utf8))
        return base64UrlEncode(Data(digest))
    }

    /// Generates a cryptographically random anti-CSRF OAuth `state` nonce.
    static func generateState() -> String {
        var bytes = [UInt8](repeating: 0, count: 24)
        let status = SecRandomCopyBytes(kSecRandomDefault, bytes.count, &bytes)
        if status != errSecSuccess {
            var rng = SystemRandomNumberGenerator()
            for idx in 0..<bytes.count {
                bytes[idx] = UInt8.random(in: 0...255, using: &rng)
            }
        }
        return base64UrlEncode(Data(bytes))
    }

    /// Encodes `application/x-www-form-urlencoded` body strictly escaping `+`, `/`, `=`, `&`, and spaces.
    static func formUrlEncodedBody(_ params: [(String, String)]) -> Data {
        let encoded = params.map { key, value -> String in
            let ek = key.addingPercentEncoding(withAllowedCharacters: formUnreserved) ?? key
            let ev = value.addingPercentEncoding(withAllowedCharacters: formUnreserved) ?? value
            return "\(ek)=\(ev)"
        }.joined(separator: "&")
        return Data(encoded.utf8)
    }

    /// Auto-derives the appropriate Google OAuth redirect URI & `ASWebAuthenticationSession` callback scheme:
    /// - When using an iOS Google OAuth Client ID (`<prefix>.apps.googleusercontent.com` without a client secret),
    ///   Google requires the reversed client ID scheme `com.googleusercontent.apps.<prefix>:/oauth2redirect`.
    /// - When using a custom-scheme or Desktop/Web client (with client secret or `preferCustomScheme == true`),
    ///   uses the registered `jarvis://oauth/google` redirect URI.
    static func resolveGoogleRedirect(
        clientId: String,
        hasClientSecret: Bool,
        preferCustomScheme: Bool = false
    ) -> (redirectUri: String, callbackScheme: String) {
        let trimmed = clientId.trimmingCharacters(in: .whitespacesAndNewlines)
        let suffix = ".apps.googleusercontent.com"
        if !preferCustomScheme,
           !hasClientSecret,
           trimmed.lowercased().hasSuffix(suffix) {
            let prefixLen = trimmed.count - suffix.count
            if prefixLen > 0 {
                let prefix = String(trimmed.prefix(prefixLen))
                let scheme = "com.googleusercontent.apps.\(prefix)"
                return (redirectUri: "\(scheme):/oauth2redirect", callbackScheme: scheme)
            }
        }
        return (redirectUri: "jarvis://oauth/google", callbackScheme: "jarvis")
    }
}

// MARK: - @MainActor ASWebAuthenticationSession Presentation Provider

@MainActor
private final class OAuthPresentationContextProvider: NSObject, ASWebAuthenticationPresentationContextProviding {
    func presentationAnchor(for session: ASWebAuthenticationSession) -> ASPresentationAnchor {
        let scenes = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
        if let active = scenes.first(where: { $0.activationState == .foregroundActive }),
           let key = active.windows.first(where: { $0.isKeyWindow }) ?? active.windows.first {
            return key
        }
        if let anyWin = scenes.flatMap(\.windows).first {
            return anyWin
        }
        return ASPresentationAnchor()
    }
}

@MainActor
private final class OAuthSessionRetainer {
    static let shared = OAuthSessionRetainer()
    var session: ASWebAuthenticationSession?
    var provider: OAuthPresentationContextProvider?

    func clear() {
        session = nil
        provider = nil
    }
}

// MARK: - Unified PKCE OAuth Manager (Google Workspace & Spotify)

enum OAuthManager {
    static let googleAuthEndpoint = "https://accounts.google.com/o/oauth2/v2/auth"
    static let googleTokenEndpoint = "https://oauth2.googleapis.com/token"
    static let googleUserInfoEndpoint = "https://www.googleapis.com/oauth2/v2/userinfo"

    static let googlePersonalScopes: [String] = [
        "openid",
        "email",
        "https://www.googleapis.com/auth/gmail.modify",
        "https://www.googleapis.com/auth/gmail.compose",
        "https://www.googleapis.com/auth/calendar",
        "https://www.googleapis.com/auth/drive",
        "https://www.googleapis.com/auth/documents",
        "https://www.googleapis.com/auth/spreadsheets",
        "https://www.googleapis.com/auth/presentations",
        "https://www.googleapis.com/auth/tasks",
        "https://www.googleapis.com/auth/contacts.readonly"
    ]
    static let googleEnterpriseKeepScope = "https://www.googleapis.com/auth/keep"

    static let spotifyAuthEndpoint = "https://accounts.spotify.com/authorize"
    static let spotifyTokenEndpoint = "https://accounts.spotify.com/api/token"
    static let spotifyMeEndpoint = "https://api.spotify.com/v1/me"
    static let spotifyRedirectUri = "jarvis://oauth/spotify"
    static let spotifyCallbackScheme = "jarvis"

    static let spotifyScopes: [String] = [
        "user-read-playback-state",
        "user-modify-playback-state",
        "user-read-currently-playing",
        "user-read-recently-played",
        "playlist-read-private",
        "playlist-read-collaborative",
        "playlist-modify-public",
        "playlist-modify-private",
        "user-library-read",
        "user-library-modify",
        "user-top-read",
        "user-read-private"
    ]

    static func googleScopes(includeEnterpriseKeep: Bool) -> [String] {
        includeEnterpriseKeep ? googlePersonalScopes + [googleEnterpriseKeepScope] : googlePersonalScopes
    }

    static func buildGoogleAuthorizeURL(
        clientId: String,
        redirectUri: String,
        codeChallenge: String,
        state: String,
        includeEnterpriseKeep: Bool
    ) -> URL? {
        guard var comps = URLComponents(string: googleAuthEndpoint) else { return nil }
        let scopeStr = googleScopes(includeEnterpriseKeep: includeEnterpriseKeep).joined(separator: " ")
        comps.queryItems = [
            URLQueryItem(name: "client_id", value: clientId),
            URLQueryItem(name: "redirect_uri", value: redirectUri),
            URLQueryItem(name: "response_type", value: "code"),
            URLQueryItem(name: "scope", value: scopeStr),
            URLQueryItem(name: "code_challenge", value: codeChallenge),
            URLQueryItem(name: "code_challenge_method", value: "S256"),
            URLQueryItem(name: "state", value: state),
            URLQueryItem(name: "access_type", value: "offline"),
            URLQueryItem(name: "prompt", value: "consent")
        ]
        return comps.url
    }

    static func buildSpotifyAuthorizeURL(
        clientId: String,
        codeChallenge: String,
        state: String
    ) -> URL? {
        guard var comps = URLComponents(string: spotifyAuthEndpoint) else { return nil }
        comps.queryItems = [
            URLQueryItem(name: "client_id", value: clientId),
            URLQueryItem(name: "response_type", value: "code"),
            URLQueryItem(name: "redirect_uri", value: spotifyRedirectUri),
            URLQueryItem(name: "scope", value: spotifyScopes.joined(separator: " ")),
            URLQueryItem(name: "code_challenge_method", value: "S256"),
            URLQueryItem(name: "code_challenge", value: codeChallenge),
            URLQueryItem(name: "state", value: state),
            URLQueryItem(name: "show_dialog", value: "true")
        ]
        return comps.url
    }

    // MARK: - Interactive In-App Sign-In Flows

    @MainActor
    static func authorizeGoogle(
        clientId: String,
        clientSecret: String,
        includeEnterpriseKeep: Bool,
        existingRefreshToken: String = ""
    ) async throws -> GoogleOAuthLoginResult {
        let cleanClientId = clientId.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !cleanClientId.isEmpty else {
            throw OAuthError.missingClientId("Google")
        }
        let cleanSecret = clientSecret.trimmingCharacters(in: .whitespacesAndNewlines)
        let redirect = PKCEHelper.resolveGoogleRedirect(
            clientId: cleanClientId,
            hasClientSecret: !cleanSecret.isEmpty
        )
        let verifier = PKCEHelper.generateCodeVerifier()
        let challenge = PKCEHelper.computeS256Challenge(verifier)
        let state = PKCEHelper.generateState()

        guard let authUrl = buildGoogleAuthorizeURL(
            clientId: cleanClientId,
            redirectUri: redirect.redirectUri,
            codeChallenge: challenge,
            state: state,
            includeEnterpriseKeep: includeEnterpriseKeep
        ) else {
            throw OAuthError.invalidUrl
        }

        let callbackUrl = try await startWebAuthSession(url: authUrl, callbackScheme: redirect.callbackScheme)
        let code = try extractAuthorizationCode(from: callbackUrl, expectedState: state)

        var tokenParams: [(String, String)] = [
            ("grant_type", "authorization_code"),
            ("code", code),
            ("redirect_uri", redirect.redirectUri),
            ("client_id", cleanClientId),
            ("code_verifier", verifier)
        ]
        if !cleanSecret.isEmpty {
            tokenParams.append(("client_secret", cleanSecret))
        }

        let tokenResp = try await exchangeToken(endpoint: googleTokenEndpoint, params: tokenParams)
        let refresh = (tokenResp.refreshToken?.isEmpty == false)
            ? tokenResp.refreshToken!
            : existingRefreshToken.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !refresh.isEmpty else {
            throw OAuthError.missingRefreshToken("Google")
        }

        let email = await fetchGoogleUserEmail(accessToken: tokenResp.accessToken)
        return GoogleOAuthLoginResult(
            email: email,
            refreshToken: refresh,
            accessToken: tokenResp.accessToken,
            expiresIn: tokenResp.expiresIn
        )
    }

    @MainActor
    static func authorizeSpotify(
        clientId: String,
        existingRefreshToken: String = ""
    ) async throws -> SpotifyOAuthLoginResult {
        let cleanClientId = clientId.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !cleanClientId.isEmpty else {
            throw OAuthError.missingClientId("Spotify")
        }
        let verifier = PKCEHelper.generateCodeVerifier()
        let challenge = PKCEHelper.computeS256Challenge(verifier)
        let state = PKCEHelper.generateState()

        guard let authUrl = buildSpotifyAuthorizeURL(
            clientId: cleanClientId,
            codeChallenge: challenge,
            state: state
        ) else {
            throw OAuthError.invalidUrl
        }

        let callbackUrl = try await startWebAuthSession(url: authUrl, callbackScheme: spotifyCallbackScheme)
        let code = try extractAuthorizationCode(from: callbackUrl, expectedState: state)

        let tokenParams: [(String, String)] = [
            ("grant_type", "authorization_code"),
            ("code", code),
            ("redirect_uri", spotifyRedirectUri),
            ("client_id", cleanClientId),
            ("code_verifier", verifier)
        ]

        let tokenResp = try await exchangeToken(endpoint: spotifyTokenEndpoint, params: tokenParams)
        let refresh = (tokenResp.refreshToken?.isEmpty == false)
            ? tokenResp.refreshToken!
            : existingRefreshToken.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !refresh.isEmpty else {
            throw OAuthError.missingRefreshToken("Spotify")
        }

        let profile = await fetchSpotifyProfile(accessToken: tokenResp.accessToken)
        return SpotifyOAuthLoginResult(
            accountName: profile.accountName,
            productTier: profile.productTier,
            refreshToken: refresh,
            accessToken: tokenResp.accessToken,
            expiresIn: tokenResp.expiresIn
        )
    }

    // MARK: - Non-Interactive Refresh Token Exchange

    static func refreshGoogleAccessToken(
        clientId: String,
        clientSecret: String,
        refreshToken: String
    ) async throws -> OAuthTokenResponse {
        let cleanId = clientId.trimmingCharacters(in: .whitespacesAndNewlines)
        let cleanSecret = clientSecret.trimmingCharacters(in: .whitespacesAndNewlines)
        let cleanRefresh = refreshToken.trimmingCharacters(in: .whitespacesAndNewlines)
        var params: [(String, String)] = [
            ("grant_type", "refresh_token"),
            ("client_id", cleanId),
            ("refresh_token", cleanRefresh)
        ]
        if !cleanSecret.isEmpty {
            params.append(("client_secret", cleanSecret))
        }
        return try await exchangeToken(endpoint: googleTokenEndpoint, params: params)
    }

    static func refreshSpotifyAccessToken(
        clientId: String,
        refreshToken: String
    ) async throws -> OAuthTokenResponse {
        let cleanId = clientId.trimmingCharacters(in: .whitespacesAndNewlines)
        let cleanRefresh = refreshToken.trimmingCharacters(in: .whitespacesAndNewlines)
        let params: [(String, String)] = [
            ("grant_type", "refresh_token"),
            ("client_id", cleanId),
            ("refresh_token", cleanRefresh)
        ]
        return try await exchangeToken(endpoint: spotifyTokenEndpoint, params: params)
    }

    static func fetchGoogleUserEmail(accessToken: String) async -> String {
        guard let url = URL(string: googleUserInfoEndpoint) else { return "" }
        var req = URLRequest(url: url)
        req.httpMethod = "GET"
        req.timeoutInterval = 15
        req.setValue("Bearer \(accessToken)", forHTTPHeaderField: "Authorization")
        guard let (data, resp) = try? await URLSession.shared.data(for: req),
              let http = resp as? HTTPURLResponse,
              (200...299).contains(http.statusCode),
              let dict = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any],
              let email = dict["email"] as? String else {
            return ""
        }
        return email.trimmingCharacters(in: .whitespacesAndNewlines)
    }

    static func fetchSpotifyProfile(accessToken: String) async -> (accountName: String, productTier: String) {
        guard let url = URL(string: spotifyMeEndpoint) else { return ("", "") }
        var req = URLRequest(url: url)
        req.httpMethod = "GET"
        req.timeoutInterval = 15
        req.setValue("Bearer \(accessToken)", forHTTPHeaderField: "Authorization")
        guard let (data, resp) = try? await URLSession.shared.data(for: req),
              let http = resp as? HTTPURLResponse,
              (200...299).contains(http.statusCode),
              let dict = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] else {
            return ("", "")
        }
        let displayName = ((dict["display_name"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        let userId = ((dict["id"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        let product = ((dict["product"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        let name = displayName.isEmpty ? userId : displayName
        return (accountName: name, productTier: product)
    }

    // MARK: - ASWebAuthenticationSession Runner & Callback Parsing

    @MainActor
    static func startWebAuthSession(url: URL, callbackScheme: String) async throws -> URL {
        let provider = OAuthPresentationContextProvider()
        return try await withCheckedThrowingContinuation { (cont: CheckedContinuation<URL, Error>) in
            let session = ASWebAuthenticationSession(
                url: url,
                callbackURLScheme: callbackScheme
            ) { callbackUrl, error in
                Task { @MainActor in
                    OAuthSessionRetainer.shared.clear()
                }
                if let error {
                    if let authErr = error as? ASWebAuthenticationSessionError,
                       authErr.code == .canceledLogin {
                        cont.resume(throwing: OAuthError.cancelled)
                        return
                    }
                    cont.resume(throwing: error)
                    return
                }
                guard let callbackUrl else {
                    cont.resume(throwing: OAuthError.missingCallback)
                    return
                }
                cont.resume(returning: callbackUrl)
            }
            session.presentationContextProvider = provider
            session.prefersEphemeralWebBrowserSession = false
            OAuthSessionRetainer.shared.provider = provider
            OAuthSessionRetainer.shared.session = session
            if !session.start() {
                OAuthSessionRetainer.shared.clear()
                cont.resume(throwing: OAuthError.sessionStartFailed)
            }
        }
    }

    static func extractAuthorizationCode(from callbackUrl: URL, expectedState: String) throws -> String {
        guard let comps = URLComponents(url: callbackUrl, resolvingAgainstBaseURL: false) else {
            throw OAuthError.missingCallback
        }
        let items = comps.queryItems ?? []
        if let err = items.first(where: { $0.name == "error" })?.value, !err.isEmpty {
            let desc = items.first(where: { $0.name == "error_description" })?.value ?? err
            throw OAuthError.providerError(desc)
        }
        let returnedState = items.first(where: { $0.name == "state" })?.value ?? ""
        guard !expectedState.isEmpty, returnedState == expectedState else {
            throw OAuthError.stateMismatch
        }
        guard let code = items.first(where: { $0.name == "code" })?.value,
              !code.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else {
            throw OAuthError.providerError("Authorization code missing from redirect.")
        }
        return code
    }

    private static func exchangeToken(endpoint: String, params: [(String, String)]) async throws -> OAuthTokenResponse {
        guard let url = URL(string: endpoint) else {
            throw OAuthError.invalidUrl
        }
        var req = URLRequest(url: url)
        req.httpMethod = "POST"
        req.timeoutInterval = 20
        req.setValue("application/x-www-form-urlencoded", forHTTPHeaderField: "Content-Type")
        req.setValue("application/json", forHTTPHeaderField: "Accept")
        req.httpBody = PKCEHelper.formUrlEncodedBody(params)

        let (data, resp) = try await URLSession.shared.data(for: req)
        let status = (resp as? HTTPURLResponse)?.statusCode ?? 0
        let apiResp = HttpApiResponse(status: status, data: data)
        guard (200...299).contains(status), let dict = apiResp.jsonDict(),
              let accessToken = dict["access_token"] as? String, !accessToken.isEmpty else {
            throw OAuthError.tokenExchangeFailed(apiResp.googleErrorMessage())
        }
        let refreshToken = (dict["refresh_token"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines)
        let expiresIn: Int
        if let n = dict["expires_in"] as? Int {
            expiresIn = n
        } else if let n = dict["expires_in"] as? NSNumber {
            expiresIn = n.intValue
        } else {
            expiresIn = 3600
        }
        let scope = (dict["scope"] as? String) ?? ""
        return OAuthTokenResponse(
            accessToken: accessToken,
            refreshToken: (refreshToken?.isEmpty == false) ? refreshToken : nil,
            expiresIn: max(60, expiresIn),
            scope: scope
        )
    }
}
