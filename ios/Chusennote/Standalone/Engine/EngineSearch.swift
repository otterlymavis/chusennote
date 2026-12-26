import Foundation

// Port of chusennote/search.py: search backends and official-page ranking.

/// A managed search API the user can configure in Settings. Without one,
/// search scrapes DuckDuckGo/Bing HTML, which those sites may throttle.
struct SearchAPIConfig: Equatable, Sendable {
    var provider: String
    var apiKey: String

    static let providers = ["tavily", "brave", "bing", "serpapi"]

    var isUsable: Bool {
        Self.providers.contains(provider.lowercased()) && !apiKey.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
    }
}

enum EngineSearch {
    static func searchQuery(_ keyword: String) -> String {
        "\(keyword) 公式 チケット 抽選 先行"
    }

    static func searchAPI(_ keyword: String, limit: Int = 8, config: SearchAPIConfig?, network: EngineNetwork) async -> [EngineSearchResult] {
        guard let config, config.isUsable else { return [] }
        let provider = config.provider.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        let apiKey = config.apiKey.trimmingCharacters(in: .whitespacesAndNewlines)
        let query = searchQuery(keyword)
        do {
            switch provider {
            case "tavily":
                let body: JSONValue = .object([
                    ("query", .string(query)),
                    ("search_depth", .string("basic")),
                    ("max_results", .int(limit)),
                    ("include_answer", .bool(false)),
                    ("include_raw_content", .bool(false)),
                    ("include_images", .bool(false)),
                    ("country", .string("japan")),
                ])
                let data = try await network.requestJSON(
                    "https://api.tavily.com/search", headers: ["Authorization": "Bearer \(apiKey)"], jsonBody: body
                )
                return parseAPIResults(data["results"], titleKey: "title", urlKey: "url", snippetKey: "content", limit: limit)
            case "brave":
                let url = "https://api.search.brave.com/res/v1/web/search?" + PyQuote.urlencode([
                    ("q", query), ("count", String(limit)), ("search_lang", "jp"), ("country", "jp"),
                ])
                let data = try await network.requestJSON(url, headers: ["X-Subscription-Token": apiKey], jsonBody: nil)
                return parseAPIResults(data["web"]?["results"], titleKey: "title", urlKey: "url", snippetKey: "description", limit: limit)
            case "bing":
                let url = "https://api.bing.microsoft.com/v7.0/search?" + PyQuote.urlencode([
                    ("q", query), ("count", String(limit)), ("mkt", "ja-JP"),
                ])
                let data = try await network.requestJSON(url, headers: ["Ocp-Apim-Subscription-Key": apiKey], jsonBody: nil)
                return parseAPIResults(data["webPages"]?["value"], titleKey: "name", urlKey: "url", snippetKey: "snippet", limit: limit)
            case "serpapi":
                let url = "https://serpapi.com/search.json?" + PyQuote.urlencode([
                    ("engine", "google"), ("q", query), ("num", String(limit)), ("hl", "ja"), ("gl", "jp"), ("api_key", apiKey),
                ])
                let data = try await network.requestJSON(url, headers: [:], jsonBody: nil)
                return parseAPIResults(data["organic_results"], titleKey: "title", urlKey: "link", snippetKey: "snippet", limit: limit)
            default:
                return []
            }
        } catch {
            return []
        }
    }

    static func parseAPIResults(_ rows: JSONValue?, titleKey: String, urlKey: String, snippetKey: String, limit: Int) -> [EngineSearchResult] {
        guard let rows = rows?.arrayValue else { return [] }
        var results: [EngineSearchResult] = []
        for row in rows {
            guard case .object = row, case let .string(url)? = row[urlKey], EngineURL.isWeb(url) else { continue }
            results.append(EngineSearchResult(
                title: EngineText.clean(row[titleKey].map(\.pyStr) ?? ""),
                url: url,
                snippet: EngineText.clean(row[snippetKey].map(\.pyStr) ?? "")
            ))
            if results.count >= limit { break }
        }
        return results
    }

    static func searchWeb(_ keyword: String, limit: Int = 8, config: SearchAPIConfig?, network: EngineNetwork) async throws -> [EngineSearchResult] {
        let apiResults = await searchAPI(keyword, limit: limit, config: config, network: network)
        if !apiResults.isEmpty { return apiResults }
        let query = searchQuery(keyword)
        let html = try await network.requestHTML(Engine.searchURL, params: [("q", query)])
        let page = EngineHTML.parsePage(url: Engine.searchURL, html: html)
        var results: [EngineSearchResult] = []
        for link in page.links {
            if !link.url.pyContains("duckduckgo.com/l/") && !link.url.pyContains("uddg=") { continue }
            let parsed = PyURL.parseOrEmpty(link.url)
            let href = PyQuote.parseQS(parsed.query)["uddg"]?.first ?? link.url
            if !href.hasPrefix("http") { continue }
            results.append(EngineSearchResult(title: link.label, url: href, snippet: ""))
            if results.count >= limit { break }
        }
        if !results.isEmpty { return results }
        return try await searchBing(keyword, limit: limit, network: network)
    }

    static func decodeBingURL(_ url: String) -> String {
        let parsed = PyURL.parseOrEmpty(HTMLUnescape.unescape(url))
        let encoded = PyQuote.parseQS(parsed.query)["u"]?.first ?? ""
        guard encoded.hasPrefix("a1") else { return url }
        // base64.urlsafe_b64decode: non-alphabet characters are discarded.
        var payload = String(encoded.unicodeScalars.dropFirst(2).compactMap { scalar -> Character? in
            switch scalar {
            case "-": return "+"
            case "_": return "/"
            case "A"..."Z", "a"..."z", "0"..."9", "+", "/": return Character(scalar)
            default: return nil
            }
        })
        let originalLength = encoded.unicodeScalars.count - 2
        payload += String(repeating: "=", count: (4 - originalLength % 4) % 4)
        guard payload.count % 4 == 0, let data = Data(base64Encoded: payload) else { return url }
        return String(decoding: data, as: UTF8.self)
    }

    static func stripTags(_ value: String) -> String {
        EngineText.clean(PyRegex("<[^>]+>").sub(HTMLUnescape.unescape(value), with: " "))
    }

    private static let bingBlockRE = PyRegex(#"<li class="b_algo".*?</li>"#, dotAll: true)
    private static let bingAnchorRE = PyRegex(#"<h2[^>]*>\s*<a[^>]+href="([^"]+)"[^>]*>(.*?)</a>"#, dotAll: true)
    private static let bingSnippetRE = PyRegex(#"<p[^>]*>(.*?)</p>"#, dotAll: true)

    static func searchBing(_ keyword: String, limit: Int = 8, network: EngineNetwork) async throws -> [EngineSearchResult] {
        let html = try await network.requestHTML(Engine.bingSearchURL, params: [("q", searchQuery(keyword))])
        return parseBingResults(html, limit: limit)
    }

    static func parseBingResults(_ html: String, limit: Int = 8) -> [EngineSearchResult] {
        var results: [EngineSearchResult] = []
        var seen = Set<String>()
        for block in bingBlockRE.findall(html) {
            guard let anchor = bingAnchorRE.search(block) else { continue }
            let url = decodeBingURL(anchor.group(1))
            let title = stripTags(anchor.group(2))
            let snippet = bingSnippetRE.search(block).map { stripTags($0.group(1)) } ?? ""
            if title.isEmpty || !EngineURL.isWeb(url) { continue }
            if PyURL.parseOrEmpty(url).netloc.hasSuffix("bing.com") { continue }
            if !seen.insert(url).inserted { continue }
            results.append(EngineSearchResult(title: title, url: url, snippet: snippet))
            if results.count >= limit { break }
        }
        return results
    }

    // MARK: Keyword matching

    private static let bigramNoise = PyRegex(#"[\s　〜～・！？、。「」『』【】（）()"'’”|/\\-]+"#)

    static func textBigrams(_ value: String) -> Set<String> {
        let chars = Array(bigramNoise.sub(value.pyLower, with: "").unicodeScalars)
        guard chars.count >= 2 else { return [] }
        var grams = Set<String>()
        for index in 0..<(chars.count - 1) {
            var gram = String.UnicodeScalarView()
            gram.append(chars[index])
            gram.append(chars[index + 1])
            grams.insert(String(gram))
        }
        return grams
    }

    static func keywordOverlap(_ keyword: String, _ text: String) -> Double {
        let keywordGrams = textBigrams(keyword)
        if keywordGrams.isEmpty { return 0 }
        return Double(keywordGrams.intersection(textBigrams(text)).count) / Double(keywordGrams.count)
    }

    private static let latinKeywordRE = PyRegex(#"[a-z0-9 ._'-]+"#)

    static func keywordMatchesText(_ keyword: String, _ text: String) -> Bool {
        let normalizedKeyword = EngineText.clean(keyword).pyLower
        let haystack = EngineText.clean(text).pyLower
        if normalizedKeyword.isEmpty { return false }
        if haystack.pyContains(normalizedKeyword) { return true }
        let tokens = PyRegex(#"\s+"#).split(normalizedKeyword).filter { $0.unicodeScalars.count >= 3 }
        if !tokens.isEmpty && tokens.contains(where: { haystack.pyContains($0) }) { return true }
        if latinKeywordRE.fullMatch(normalizedKeyword) { return false }
        return keywordOverlap(keyword, text) >= Engine.minKeywordOverlap
    }

    /// Python `str.split()` with no separator.
    static func pySplitWhitespace(_ value: String) -> [String] {
        var parts: [String] = []
        var current = String.UnicodeScalarView()
        for scalar in value.unicodeScalars {
            if pyIsSpace(scalar) {
                if !current.isEmpty { parts.append(String(current)); current = String.UnicodeScalarView() }
            } else {
                current.append(scalar)
            }
        }
        if !current.isEmpty { parts.append(String(current)) }
        return parts
    }

    static func officialScore(_ result: EngineSearchResult, keyword: String) -> Double {
        let host = EngineURL.hostname(result.url)
        let text = "\(result.title) \(result.snippet) \(result.url)".pyLower
        let titleSnippet = "\(result.title) \(result.snippet)"
        let overlap = keywordOverlap(keyword, titleSnippet)
        let tokenScore = pySplitWhitespace(keyword.pyLower)
            .filter { $0.unicodeScalars.count >= 3 && text.pyContains($0) }.count * 2
        let trustedHost = Engine.officialHostHints.contains { host.pyContains($0) }
        let noisy = Engine.socialOrNoisyDomains.contains { host.pyContains($0) }
        let hasKeywordRelevance = keywordMatchesText(keyword, titleSnippet) || tokenScore > 0
        if !trustedHost && !hasKeywordRelevance { return noisy ? -20 : 0 }

        var score = 0.0
        if noisy { score -= 20 }
        if EngineURL.isTicket(result.url) { score -= 5 }
        if Engine.officialHints.contains(where: { text.pyContains($0.pyLower) }) { score += 10 }
        score += 30 * overlap
        score += Double(tokenScore)
        if trustedHost { score += 6 }
        if host.hasSuffix(".co.jp") || host.hasSuffix(".or.jp") { score += 4 }
        if result.url.pyContains("news") || result.url.pyContains("live") || result.url.pyContains("stage") { score += 3 }
        return score
    }

    static func chooseOfficialResults(_ results: [EngineSearchResult], keyword: String, limit: Int = 3) -> [EngineSearchResult] {
        let scored = results.enumerated().map { (officialScore($0.element, keyword: keyword), $0.offset, $0.element) }
        return scored
            .sorted { $0.0 != $1.0 ? $0.0 > $1.0 : $0.1 < $1.1 }
            .filter { $0.0 > 0 }
            .prefix(limit)
            .map(\.2)
    }

    static func pageMatchesKeyword(_ keyword: String, _ page: EnginePage) -> Bool {
        var structuredIntro = ""
        if !page.structuredData.isEmpty {
            structuredIntro = JSONValue.array(page.structuredData).compactDump.pyPrefix(4000)
        }
        let titleAndIntro = "\(page.title) \(page.text.pyPrefix(1200)) \(structuredIntro)"
        return keywordMatchesText(keyword, titleAndIntro)
    }
}

extension PyQuote {
    /// `urllib.parse.urlencode` for string pairs (quote_plus on both sides).
    static func urlencode(_ pairs: [(String, String)]) -> String {
        pairs.map { "\(quotePlus($0.0))=\(quotePlus($0.1))" }.joined(separator: "&")
    }

    /// `urllib.parse.unquote` (UTF-8, invalid sequences replaced).
    static func unquote(_ value: String) -> String {
        guard value.contains("%") else { return value }
        let utf8 = Array(value.utf8)
        var output: [UInt8] = []
        var index = 0
        while index < utf8.count {
            if utf8[index] == UInt8(ascii: "%"), index + 2 < utf8.count,
               let high = hexValue(utf8[index + 1]), let low = hexValue(utf8[index + 2]) {
                output.append(high << 4 | low)
                index += 3
            } else {
                output.append(utf8[index])
                index += 1
            }
        }
        return String(decoding: output, as: UTF8.self)
    }

    private static func hexValue(_ byte: UInt8) -> UInt8? {
        switch byte {
        case UInt8(ascii: "0")...UInt8(ascii: "9"): return byte - UInt8(ascii: "0")
        case UInt8(ascii: "a")...UInt8(ascii: "f"): return byte - UInt8(ascii: "a") + 10
        case UInt8(ascii: "A")...UInt8(ascii: "F"): return byte - UInt8(ascii: "A") + 10
        default: return nil
        }
    }

    /// `urllib.parse.parse_qs` (3.9.2+: "&" separator, blank values dropped).
    static func parseQS(_ query: String) -> [String: [String]] {
        var result: [String: [String]] = [:]
        for field in query.components(separatedBy: "&") where !field.isEmpty {
            guard let equals = field.firstIndex(of: "=") else { continue }
            let name = unquote(field[..<equals].replacingOccurrences(of: "+", with: " "))
            let value = unquote(field[field.index(after: equals)...].replacingOccurrences(of: "+", with: " "))
            if value.isEmpty { continue }
            result[name, default: []].append(value)
        }
        return result
    }
}
