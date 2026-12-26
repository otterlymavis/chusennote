import CryptoKit
import Foundation

// Port of chusennote/util.py plus the urllib.parse behaviour it relies on.

struct EngineError: LocalizedError {
    let message: String
    init(_ message: String) { self.message = message }
    var errorDescription: String? { message }
}

enum EngineText {
    private static let whitespaceRun = PyRegex(#"[\s\x{1C}-\x{1F}\x{85}]+"#)

    /// `re.sub(r"\s+", " ", value).strip()`
    static func clean(_ value: String) -> String {
        let collapsed = whitespaceRun.sub(value, with: " ")
        var scalars = Array(collapsed.unicodeScalars)
        while let first = scalars.first, pyIsSpace(first) { scalars.removeFirst() }
        while let last = scalars.last, pyIsSpace(last) { scalars.removeLast() }
        return String(String.UnicodeScalarView(scalars))
    }

    static func validatedKeyword(_ value: String) throws -> String {
        let keyword = clean(value)
        guard !keyword.isEmpty else { throw EngineError("keyword is required") }
        guard keyword.count <= Engine.maxKeywordLength else {
            throw EngineError("keyword must be \(Engine.maxKeywordLength) characters or fewer")
        }
        return keyword
    }

    /// `hashlib.sha256(value.encode()).hexdigest()[:24]`
    static func stableHash(_ value: String) -> String {
        let digest = SHA256.hash(data: Data(value.utf8))
        return String(digest.map { String(format: "%02x", $0) }.joined().prefix(24))
    }
}

/// Python's `urllib.parse.urlsplit`/`urlparse` result (3.9 semantics).
struct PyURL {
    var scheme: String
    var netloc: String
    var path: String
    var params: String
    var query: String
    var fragment: String

    private static let schemeChars = Set("abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789+-.")
    static let usesRelative: Set<String> = [
        "", "ftp", "http", "gopher", "nntp", "imap", "wais", "file", "https", "shttp", "mms", "prospero", "rtsp",
        "rtspu", "sftp", "svn", "svn+ssh", "ws", "wss",
    ]
    static let usesNetloc: Set<String> = [
        "", "ftp", "http", "gopher", "nntp", "telnet", "imap", "wais", "file", "mms", "https", "shttp", "snews",
        "prospero", "rtsp", "rtspu", "rsync", "svn", "svn+ssh", "sftp", "nfs", "git", "git+ssh", "ws", "wss",
    ]
    static let usesParams: Set<String> = [
        "", "ftp", "hdl", "prospero", "http", "imap", "https", "shttp", "rtsp", "rtspu", "sip", "sips", "mms", "sftp",
        "tel",
    ]

    /// `urlsplit` (params stay inside `path`).
    static func split(_ raw: String, defaultScheme: String = "") throws -> PyURL {
        var url = raw.replacingOccurrences(of: "\t", with: "")
            .replacingOccurrences(of: "\r", with: "")
            .replacingOccurrences(of: "\n", with: "")
        var scheme = defaultScheme
        var netloc = ""
        var query = ""
        var fragment = ""
        let colon = url.pyFind(":")
        if colon > 0 {
            let candidate = url.slice(0, colon)
            if candidate.allSatisfy({ schemeChars.contains($0) }) {
                scheme = candidate.lowercased()
                url = url.slice(colon + 1)
            }
        }
        if url.hasPrefix("//") {
            var delimiter = url.u16Count
            for character in ["/", "?", "#"] {
                let position = url.pyFind(character, from: 2)
                if position >= 0 { delimiter = min(delimiter, position) }
            }
            netloc = url.slice(2, delimiter)
            url = url.slice(delimiter)
            if (netloc.contains("[") && !netloc.contains("]")) || (netloc.contains("]") && !netloc.contains("[")) {
                throw EngineError("Invalid IPv6 URL")
            }
        }
        if let hash = url.firstIndex(of: "#") {
            fragment = String(url[url.index(after: hash)...])
            url = String(url[..<hash])
        }
        if let mark = url.firstIndex(of: "?") {
            query = String(url[url.index(after: mark)...])
            url = String(url[..<mark])
        }
        return PyURL(scheme: scheme, netloc: netloc, path: url, params: "", query: query, fragment: fragment)
    }

    /// `urlparse`: like `split`, then params split off the last path segment.
    static func parse(_ raw: String, defaultScheme: String = "") throws -> PyURL {
        var result = try split(raw, defaultScheme: defaultScheme)
        if usesParams.contains(result.scheme), result.path.contains(";") {
            let path = result.path
            let index: Int
            if path.contains("/") {
                let lastSlash = (path as NSString).range(of: "/", options: .backwards).location
                index = path.pyFind(";", from: lastSlash)
            } else {
                index = path.pyFind(";")
            }
            if index >= 0 {
                result.params = path.slice(index + 1)
                result.path = path.slice(0, index)
            }
        }
        return result
    }

    /// Lenient parse used where Python code calls `urlparse` without guarding:
    /// a ValueError there would propagate, so callers that must not throw use this.
    static func parseOrEmpty(_ raw: String) -> PyURL {
        (try? parse(raw)) ?? PyURL(scheme: "", netloc: "", path: raw, params: "", query: "", fragment: "")
    }

    func unparse() -> String {
        var url = path
        if !params.isEmpty { url = "\(url);\(params)" }
        return PyURL.unsplit(scheme: scheme, netloc: netloc, path: url, query: query, fragment: fragment)
    }

    static func unsplit(scheme: String, netloc: String, path: String, query: String, fragment: String) -> String {
        var url = path
        if !netloc.isEmpty || (!scheme.isEmpty && usesNetloc.contains(scheme) && !url.hasPrefix("//")) {
            if !url.isEmpty && !url.hasPrefix("/") { url = "/" + url }
            url = "//" + netloc + url
        }
        if !scheme.isEmpty { url = scheme + ":" + url }
        if !query.isEmpty { url += "?" + query }
        if !fragment.isEmpty { url += "#" + fragment }
        return url
    }

    private var hostInfo: (host: String, port: String?) {
        let hostinfo: String
        if let at = netloc.range(of: "@", options: .backwards) {
            hostinfo = String(netloc[at.upperBound...])
        } else {
            hostinfo = netloc
        }
        if let open = hostinfo.range(of: "[") {
            let bracketed = String(hostinfo[open.upperBound...])
            let host: String
            var rest = ""
            if let close = bracketed.range(of: "]") {
                host = String(bracketed[..<close.lowerBound])
                rest = String(bracketed[close.upperBound...])
            } else {
                host = bracketed
            }
            let port = rest.range(of: ":").map { String(rest[$0.upperBound...]) } ?? ""
            return (host, port.isEmpty ? nil : port)
        }
        if let colon = hostinfo.range(of: ":") {
            let port = String(hostinfo[colon.upperBound...])
            return (String(hostinfo[..<colon.lowerBound]), port.isEmpty ? nil : port)
        }
        return (hostinfo, nil)
    }

    /// `.hostname`: lowercased, without port or brackets; nil when empty.
    var hostname: String? {
        let host = hostInfo.host
        guard !host.isEmpty else { return nil }
        if let percent = host.range(of: "%") {
            return host[..<percent.lowerBound].lowercased() + "%" + host[percent.upperBound...]
        }
        return host.lowercased()
    }

    /// `.port`, throwing like Python for malformed or out-of-range ports.
    func port() throws -> Int? {
        guard let raw = hostInfo.port else { return nil }
        let trimmed = raw.trimmingCharacters(in: .whitespaces)
        guard let value = Int(trimmed.hasPrefix("+") ? String(trimmed.dropFirst()) : trimmed) else {
            throw EngineError("Port could not be cast to integer value")
        }
        guard (0...65535).contains(value) else { throw EngineError("Port out of range 0-65535") }
        return value
    }

    var hasUserInfo: Bool { netloc.contains("@") }

    /// `urljoin(base, url)`.
    static func join(_ base: String, _ url: String) -> String {
        if base.isEmpty { return url }
        if url.isEmpty { return base }
        guard let b = try? parse(base), var u = try? parse(url, defaultScheme: b.scheme) else { return url }
        if u.scheme != b.scheme || !usesRelative.contains(u.scheme) { return url }
        if usesNetloc.contains(u.scheme) {
            if !u.netloc.isEmpty { return u.unparse() }
            u.netloc = b.netloc
        }
        if u.path.isEmpty && u.params.isEmpty {
            u.path = b.path
            u.params = b.params
            if u.query.isEmpty { u.query = b.query }
            return u.unparse()
        }
        var baseParts = b.path.components(separatedBy: "/")
        if baseParts.last != "" { baseParts.removeLast() }
        var segments: [String]
        if u.path.hasPrefix("/") {
            segments = u.path.components(separatedBy: "/")
        } else {
            segments = baseParts + u.path.components(separatedBy: "/")
            if segments.count > 2 {
                let middle = segments[1..<(segments.count - 1)].filter { !$0.isEmpty }
                segments = [segments[0]] + middle + [segments[segments.count - 1]]
            }
        }
        var resolved: [String] = []
        for segment in segments {
            if segment == ".." {
                if !resolved.isEmpty { resolved.removeLast() }
            } else if segment == "." {
                continue
            } else {
                resolved.append(segment)
            }
        }
        if let last = segments.last, last == "." || last == ".." { resolved.append("") }
        let joinedPath = resolved.joined(separator: "/")
        u.path = joinedPath.isEmpty ? "/" : joinedPath
        return u.unparse()
    }
}

enum EngineURL {
    static func absolute(_ base: String, _ href: String) -> String {
        PyURL.join(base, href)
    }

    /// `urlparse(url).netloc.lower().removeprefix("www.")`
    static func hostname(_ url: String) -> String {
        PyURL.parseOrEmpty(url).netloc.lowercased().removingPrefix("www.")
    }

    static func isNoisy(_ url: String?) -> Bool {
        let host = hostname(url ?? "")
        return Engine.socialOrNoisyDomains.contains { host.pyContains($0) }
    }

    static func isTicket(_ url: String) -> Bool {
        let host = hostname(url)
        return Engine.ticketDomains.contains { $0.1.contains { host.pyContains($0) } }
    }

    static func isActionableTicketLink(_ url: String, label: String = "") -> Bool {
        if isNoisy(url) || isGenericTicketInfo(url) { return false }
        let parsed = PyURL.parseOrEmpty(url)
        let host = parsed.netloc.lowercased().removingPrefix("www.")
        let path = parsed.path.lowercased()
        let fragment = parsed.fragment.lowercased()
        let haystack = "\(label) \(url)".lowercased()
        if haystack.pyContains("hoken") || haystack.pyContains("insurance") { return false }
        if Engine.officialHostHints.contains(host)
            && (["schedule", "ticket", "tickets"].contains(fragment) || path.pyContains("/stage/")) {
            return false
        }
        return isTicket(url)
    }

    static func isPortalSearch(_ url: String) -> Bool {
        let parsed = PyURL.parseOrEmpty(url)
        let host = parsed.netloc.lowercased().removingPrefix("www.")
        let path = parsed.path.lowercased()
        return (host == "t.pia.jp" && path.hasSuffix("/search_all.do"))
            || (host == "eplus.jp" && path.hasPrefix("/sf/search"))
            || (host == "l-tike.com" && path.hasPrefix("/search/"))
    }

    static func isShikiStageSchedule(_ url: String) -> Bool {
        let parsed = PyURL.parseOrEmpty(url)
        return parsed.netloc.lowercased().removingPrefix("www.") == "shiki.jp" && parsed.path == "/stage_schedule/"
    }

    static func isGenericTicketInfo(_ url: String) -> Bool {
        let parsed = PyURL.parseOrEmpty(url)
        let host = parsed.netloc.lowercased().removingPrefix("www.")
        let path = parsed.path.pyRStrip("/")
        return host == "shiki.jp"
            && (["/tickets", "/tickets_guide", "/door", "/special/info/warning"].contains(path)
                || path.hasPrefix("/tickets_guide/"))
    }

    static func sourceName(_ url: String) -> String {
        let host = hostname(url)
        for (name, domains) in Engine.ticketDomains where domains.contains(where: { host.pyContains($0) }) {
            return name
        }
        return host.isEmpty ? "unknown" : host
    }

    static func provenance(_ url: String, label: String = "") -> String {
        let platform = sourceName(url)
        let haystack = "\(label) \(url)".lowercased()
        if Engine.ticketPlatformNames.contains(platform) { return "ticket_primary" }
        if Engine.officialHints.contains(where: { haystack.pyContains($0.lowercased()) }) { return "official" }
        if platform == "unknown" { return "low_confidence" }
        return "manual_public"
    }

    static func isWeb(_ url: String?) -> Bool {
        guard let parsed = try? PyURL.parse(url ?? "") else { return false }
        return ["http", "https"].contains(parsed.scheme) && !parsed.netloc.isEmpty
    }

    /// `is_public_fetch_url`: http(s), no credentials, not localhost or a
    /// non-global IP literal.
    static func isPublicFetch(_ url: String?) -> Bool {
        guard let parsed = try? PyURL.parse(url ?? "") else { return false }
        let host = (parsed.hostname ?? "").pyRStrip(".")
        do { _ = try parsed.port() } catch { return false }
        guard ["http", "https"].contains(parsed.scheme), !host.isEmpty else { return false }
        if parsed.hasUserInfo { return false }
        if host == "localhost" || host.hasSuffix(".localhost") { return false }
        if let isGlobal = IPAddressPolicy.isGlobal(host) { return isGlobal }
        return true
    }

    static func platformConfidence(_ platform: String) -> Int {
        if Engine.ticketPlatformNames.contains(platform) { return 90 }
        if platform == "official" || platform == "manual" { return 70 }
        return 50
    }
}

/// `ipaddress.ip_address(host).is_global` (Python 3.9); nil when `host` is not an IP literal.
enum IPAddressPolicy {
    static func isGlobal(_ host: String) -> Bool? {
        if let octets = ipv4(host) {
            let value = octets.reduce(UInt32(0)) { $0 << 8 | UInt32($1) }
            if inNetwork(value, "100.64.0.0", 10) { return false }
            let privateNetworks: [(String, Int)] = [
                ("0.0.0.0", 8), ("10.0.0.0", 8), ("127.0.0.0", 8), ("169.254.0.0", 16), ("172.16.0.0", 12),
                ("192.0.0.0", 29), ("192.0.0.170", 31), ("192.0.2.0", 24), ("192.168.0.0", 16), ("198.18.0.0", 15),
                ("198.51.100.0", 24), ("203.0.113.0", 24), ("240.0.0.0", 4), ("255.255.255.255", 32),
            ]
            return !privateNetworks.contains { inNetwork(value, $0.0, $0.1) }
        }
        if let bytes = ipv6(host) {
            let privateNetworks: [(String, Int)] = [
                ("::1", 128), ("::", 128), ("::ffff:0:0", 96), ("100::", 64), ("2001::", 23), ("2001:2::", 48),
                ("2001:db8::", 32), ("2001:10::", 28), ("fc00::", 7), ("fe80::", 10),
            ]
            return !privateNetworks.contains { network, prefix in
                guard let networkBytes = ipv6(network) else { return false }
                return prefixMatches(bytes, networkBytes, prefix)
            }
        }
        return nil
    }

    /// Strict dotted-quad like Python 3.9.5+: four decimal octets, no leading zeros.
    static func ipv4(_ host: String) -> [UInt8]? {
        let parts = host.split(separator: ".", omittingEmptySubsequences: false)
        guard parts.count == 4 else { return nil }
        var octets: [UInt8] = []
        for part in parts {
            guard !part.isEmpty, part.count <= 3, part.allSatisfy({ $0.isASCII && $0.isNumber }) else { return nil }
            if part.count > 1 && part.hasPrefix("0") { return nil }
            guard let value = UInt8(part) else { return nil }
            octets.append(value)
        }
        return octets
    }

    static func ipv6(_ host: String) -> [UInt8]? {
        guard host.contains(":") else { return nil }
        var address = in6_addr()
        let ok = host.withCString { inet_pton(AF_INET6, $0, &address) }
        guard ok == 1 else { return nil }
        return withUnsafeBytes(of: &address) { Array($0) }
    }

    private static func inNetwork(_ value: UInt32, _ network: String, _ prefix: Int) -> Bool {
        guard let octets = ipv4(network) else { return false }
        let base = octets.reduce(UInt32(0)) { $0 << 8 | UInt32($1) }
        let mask: UInt32 = prefix == 0 ? 0 : ~UInt32(0) << UInt32(32 - prefix)
        return value & mask == base & mask
    }

    private static func prefixMatches(_ a: [UInt8], _ b: [UInt8], _ prefix: Int) -> Bool {
        var remaining = prefix
        for index in 0..<16 where remaining > 0 {
            let bits = min(8, remaining)
            let mask: UInt8 = bits == 8 ? 0xFF : ~UInt8(0) << UInt8(8 - bits)
            if a[index] & mask != b[index] & mask { return false }
            remaining -= bits
        }
        return true
    }
}

enum RoundNaming {
    static func inferRoundType(_ name: String) -> String {
        let text = name.lowercased()
        if text.pyContains("fc") || text.pyContains("ファンクラブ") { return "fc" }
        if name.pyContains("一般発売") { return "general" }
        if name.pyContains("トレード") || name.pyContains("リセール") { return "trade" }
        if name.pyContains("公式") || name.pyContains("オフィシャル") { return "official" }
        if ["pia", "ぴあ", "e+", "ローソン", "lawson"].contains(where: { text.pyContains($0) }) { return "platform" }
        if ["抽選", "先行", "プレオーダー"].contains(where: { name.pyContains($0) }) { return "platform" }
        return "unknown"
    }

    static func inferMembershipRequired(_ name: String, evidence: String = "") -> String {
        let text = "\(name) \(evidence)".lowercased()
        if text.pyContains("fc") || text.pyContains("ファンクラブ") || text.pyContains("会員") { return "yes" }
        if name.pyContains("一般発売") { return "no" }
        return "unknown"
    }

    static func normalize(_ name: String) -> String {
        EngineText.clean(name).lowercased()
    }

    private static let numerals: [Character: Int] = [
        "一": 1, "二": 2, "三": 3, "四": 4, "五": 5, "六": 6, "七": 7, "八": 8, "九": 9, "十": 10,
    ]
    private static let roundNumberRE = PyRegex(#"([0-9０-９一二三四五六七八九十]+)\s*次"#)

    static func parseRoundNumber(_ value: String) -> Int? {
        guard let found = roundNumberRE.search(value) else { return nil }
        let raw = String(found.group(1).map { character -> Character in
            if let digit = character.wholeNumberValue, !numerals.keys.contains(character) {
                return Character(String(digit))
            }
            return character
        })
        if let value = raw.pyInt { return value }
        let chars = Array(raw)
        if raw == "十" { return 10 }
        if chars.count == 2 && chars[0] == "十" { return 10 + (numerals[chars[1]] ?? 0) }
        if chars.count == 2 && chars[1] == "十" { return (numerals[chars[0]] ?? 0) * 10 }
        if chars.contains("十") && chars.count == 3 { return (numerals[chars[0]] ?? 0) * 10 + (numerals[chars[2]] ?? 0) }
        return chars.count == 1 ? numerals[chars[0]] : nil
    }
}
