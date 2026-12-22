import Foundation

// Port of the fetching half of chusennote/netio.py.

/// What the engine needs from the network; tests substitute canned pages.
protocol EngineNetwork: Sendable {
    /// GET `url` (plus urlencoded `params`) and decode the body as text.
    func requestHTML(_ url: String, params: [(String, String)]) async throws -> String
    /// GET, or POST when `jsonBody` is given, and parse the JSON reply.
    func requestJSON(_ url: String, headers: [String: String], jsonBody: JSONValue?) async throws -> JSONValue
}

extension EngineNetwork {
    func requestHTML(_ url: String) async throws -> String {
        try await requestHTML(url, params: [])
    }

    func fetchPage(_ url: String) async throws -> EnginePage {
        EngineHTML.parsePage(url: url, html: try await requestHTML(url))
    }
}

/// URLSession-backed fetching with the server's safety rules: only public,
/// credential-free HTTP(S) targets (checked again on every redirect hop), API
/// keys never forwarded to another origin, and a 5 MB response cap.
final class URLSessionEngineNetwork: EngineNetwork, @unchecked Sendable {
    static let shared = URLSessionEngineNetwork()

    private let session: URLSession

    init() {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.timeoutIntervalForRequest = Engine.timeoutSeconds
        configuration.timeoutIntervalForResource = Engine.timeoutSeconds * 3
        configuration.httpCookieStorage = nil
        configuration.urlCache = nil
        session = URLSession(configuration: configuration, delegate: PublicRedirectDelegate(), delegateQueue: nil)
    }

    func requestHTML(_ url: String, params: [(String, String)]) async throws -> String {
        var target = url
        if !params.isEmpty {
            let separator = PyURL.parseOrEmpty(url).query.isEmpty ? "?" : "&"
            target = url + separator + PyQuote.urlencode(params)
        }
        var request = try makeRequest(target)
        request.setValue(Engine.userAgent, forHTTPHeaderField: "User-Agent")
        request.setValue("ja,en;q=0.8", forHTTPHeaderField: "Accept-Language")
        let (body, response) = try await perform(request)
        return Self.decode(body, response: response)
    }

    func requestJSON(_ url: String, headers: [String: String], jsonBody: JSONValue?) async throws -> JSONValue {
        var request = try makeRequest(url)
        request.setValue(Engine.userAgent, forHTTPHeaderField: "User-Agent")
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        for (name, value) in headers { request.setValue(value, forHTTPHeaderField: name) }
        if let jsonBody {
            request.httpMethod = "POST"
            request.httpBody = Data(jsonBody.compactDump.utf8)
            if request.value(forHTTPHeaderField: "Content-Type") == nil {
                request.setValue("application/json", forHTTPHeaderField: "Content-Type")
            }
        }
        let (body, response) = try await perform(request)
        guard let value = OrderedJSONParser.parse(Self.decode(body, response: response, sniffMeta: false)) else {
            throw EngineError("Response from \(PyURL.parseOrEmpty(url).netloc) was not JSON")
        }
        return value
    }

    private func makeRequest(_ url: String) throws -> URLRequest {
        guard EngineURL.isPublicFetch(url), let target = URL(string: url) ?? URL(string: Self.percentEncodeNonASCII(url)) else {
            throw EngineError("Fetch target must be a credential-free public HTTP(S) URL")
        }
        var request = URLRequest(url: target, timeoutInterval: Engine.timeoutSeconds)
        request.httpShouldHandleCookies = false
        return request
    }

    private func perform(_ request: URLRequest) async throws -> (Data, HTTPURLResponse) {
        let (bytes, response) = try await session.bytes(for: request)
        guard let http = response as? HTTPURLResponse else { throw EngineError("Unexpected response") }
        guard EngineURL.isPublicFetch(http.url?.absoluteString) else {
            throw EngineError("Fetch response URL is not a public HTTP(S) URL")
        }
        guard 200..<300 ~= http.statusCode else {
            throw EngineError("HTTP \(http.statusCode) from \(http.url?.host() ?? "server")")
        }
        if http.expectedContentLength > Int64(Engine.maxFetchResponseBytes) {
            throw EngineError("Fetch response exceeds \(Engine.maxFetchResponseBytes) bytes")
        }
        var body = Data()
        body.reserveCapacity(max(0, min(Int(http.expectedContentLength), Engine.maxFetchResponseBytes)))
        var chunk = [UInt8]()
        chunk.reserveCapacity(64 * 1024)
        for try await byte in bytes {
            chunk.append(byte)
            if chunk.count == 64 * 1024 {
                body.append(contentsOf: chunk)
                chunk.removeAll(keepingCapacity: true)
                if body.count > Engine.maxFetchResponseBytes {
                    throw EngineError("Fetch response exceeds \(Engine.maxFetchResponseBytes) bytes")
                }
            }
        }
        body.append(contentsOf: chunk)
        if body.count > Engine.maxFetchResponseBytes {
            throw EngineError("Fetch response exceeds \(Engine.maxFetchResponseBytes) bytes")
        }
        return (body, http)
    }

    /// Decodes with the charset from Content-Type, else (unlike the Python
    /// engine, which assumes UTF-8) a `<meta charset>` near the top, so
    /// Shift_JIS and EUC-JP pages read correctly. Invalid bytes are replaced.
    static func decode(_ body: Data, response: HTTPURLResponse?, sniffMeta: Bool = true) -> String {
        var charset = response?.textEncodingName
        if charset == nil && sniffMeta {
            charset = metaCharset(body)
        }
        if let charset, let encoding = stringEncoding(charset), encoding != .utf8,
           let text = String(data: body, encoding: encoding) {
            return text
        }
        return String(decoding: body, as: UTF8.self)
    }

    static func metaCharset(_ body: Data) -> String? {
        let head = String(decoding: body.prefix(4096), as: UTF8.self)
        let pattern = PyRegex(#"<meta[^>]+charset\s*=\s*["']?\s*([A-Za-z0-9_\-:.]+)"#, ignoreCase: true)
        return pattern.search(head)?.group(1)
    }

    static func stringEncoding(_ charset: String) -> String.Encoding? {
        let name = charset.trimmingCharacters(in: CharacterSet(charactersIn: "\"' ")).lowercased()
        switch name {
        case "utf-8", "utf8": return .utf8
        case "shift_jis", "shift-jis", "sjis", "x-sjis", "ms_kanji", "csshiftjis", "windows-31j", "cp932", "ms932":
            // Windows-31J is the superset Japanese sites actually serve as Shift_JIS.
            return String.Encoding(rawValue: CFStringConvertEncodingToNSStringEncoding(CFStringEncoding(CFStringEncodings.dosJapanese.rawValue)))
        case "euc-jp", "eucjp", "x-euc-jp":
            return .japaneseEUC
        case "iso-2022-jp", "csiso2022jp":
            return .iso2022JP
        default:
            let cfEncoding = CFStringConvertIANACharSetNameToEncoding(name as CFString)
            guard cfEncoding != kCFStringEncodingInvalidId else { return nil }
            return String.Encoding(rawValue: CFStringConvertEncodingToNSStringEncoding(cfEncoding))
        }
    }

    /// `URL(string:)` rejects raw non-ASCII; Python's urllib sends it as-is
    /// (it fails), so encoding it here only widens what can be fetched.
    static func percentEncodeNonASCII(_ url: String) -> String {
        var allowed = CharacterSet.urlQueryAllowed
        allowed.insert(charactersIn: "#%")
        return url.addingPercentEncoding(withAllowedCharacters: allowed) ?? url
    }
}

/// Follows a redirect only while it stays a public web URL, and never carries
/// a credential header to a different origin.
private final class PublicRedirectDelegate: NSObject, URLSessionTaskDelegate {
    private static let credentialHeaders: Set<String> = ["authorization", "ocp-apim-subscription-key", "x-subscription-token"]

    func urlSession(
        _ session: URLSession,
        task: URLSessionTask,
        willPerformHTTPRedirection response: HTTPURLResponse,
        newRequest request: URLRequest,
        completionHandler: @escaping (URLRequest?) -> Void
    ) {
        guard let target = request.url?.absoluteString, EngineURL.isPublicFetch(target) else {
            completionHandler(nil)
            return
        }
        let original = task.originalRequest
        let credentialed = (original?.allHTTPHeaderFields ?? [:]).keys.contains { Self.credentialHeaders.contains($0.lowercased()) }
        if credentialed, Self.origin(original?.url) != Self.origin(request.url) {
            completionHandler(nil)
            return
        }
        completionHandler(request)
    }

    private static func origin(_ url: URL?) -> String {
        guard let url else { return "" }
        let scheme = (url.scheme ?? "").lowercased()
        let port = url.port ?? (scheme == "https" ? 443 : scheme == "http" ? 80 : -1)
        return "\(scheme)://\((url.host() ?? "").lowercased()):\(port)"
    }
}
