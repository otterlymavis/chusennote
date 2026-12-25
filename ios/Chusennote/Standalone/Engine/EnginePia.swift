import Foundation

// Port of chusennote/pia.py: Pia (チケットぴあ) ticket search. Pia's search
// page loads its result list from /pia/rlsInfo.do, a plain HTML fragment that
// Pia's robots.txt does not restrict; each event lists its sale rounds with
// their status and dates. eplus (robots.txt disallows its search) and Lawson
// Ticket (refuses non-browser clients) stay as plain search links.

struct PiaSale: Equatable {
    var title: String
    var url: String
    var status: String
    var period: String
    var startDate: String?
    var endDate: String?
    var venues: [String]
}

struct PiaEvent: Equatable {
    var title: String
    var url: String
    var sales: [PiaSale]
}

enum Pia {
    static let searchURL = "https://t.pia.jp/pia/rlsInfo.do"
    static let maxEvents = 3
    static let confidence = 80
    static let lotteryOpen = "抽選受付中"
    static let saleUpcoming = "発売前"
    static let lotteryUpcoming = ["抽選受付前", "受付前"]

    private static let tagRE = PyRegex("<[^>]+>")
    private static let dateRE = PyRegex(#"(\d{4})/(\d{1,2})/(\d{1,2})"#)
    private static let venueRE = PyRegex(
        #"<span itemprop="name"([^>]*)>([^<]*)</span>\s*\(?\s*"#
            + #"(?:<span itemprop="address"[^>]*>\s*<span\s+itemprop="addressRegion">([^<]*)</span>)?"#
    )
    private static let titleRE = PyRegex(#"<li class="is_title">(.*?)</li>"#, dotAll: true)
    private static let statusRE = PyRegex(#"<li class="is_status">(.*?)</li>"#, dotAll: true)
    private static let labelRE = PyRegex(#"<span[^>]*>(.*?)</span>"#, dotAll: true)
    private static let linkRE = PyRegex(#"<a href="([^"]+)""#)
    private static let startRE = PyRegex(#"itemprop="startDate" datetime="(\d{4}-\d{2}-\d{2})"#)
    private static let endRE = PyRegex(#"itemprop="endDate" datetime="(\d{4}-\d{2}-\d{2})"#)
    private static let placeRE = PyRegex(#"<li class="is_place"[^>]*>(.*?)</li>"#, dotAll: true)
    private static let sectionRE = PyRegex(#"<section class="sales_data">"#)
    private static let headingRE = PyRegex(#"<h3 class="sales_data_title">\s*<a href="([^"]+)"[^>]*>(.*?)</a>"#, dotAll: true)
    private static let rowRE = PyRegex(#"<div class="event_link"(.*?)</div>"#, dotAll: true)

    /// The query Pia's own search page sends for its result list.
    static func searchParams(_ keyword: String) -> [(String, String)] {
        [
            ("kw", keyword),
            ("cAsgnFlg", "false"),
            ("bAsgnFlg", "false"),
            ("includeSaleEnd", "false"),
            ("page", "1"),
            ("responsive", "true"),
            ("noConvert", "true"),
            ("searchMode", "1"),
            ("mode", "2"),
            ("dispMode", "1"),
        ]
    }

    static func text(_ value: String) -> String {
        EngineText.clean(HTMLUnescape.unescape(tagRE.sub(value, with: " ")))
    }

    static func isoDate(_ value: String) -> String? {
        guard let match = dateRE.search(value),
              let year = Int(match.group(1)), let month = Int(match.group(2)), let day = Int(match.group(3))
        else { return nil }
        return String(format: "%04d-%02d-%02d", year, month, day)
    }

    /// Venue names with their prefecture; an event at several venues drops its summary.
    static func parseVenues(_ place: String) -> [String] {
        var entries = venueRE.finditer(place).map { match in
            (hidden: match.group(1).pyContains("display: none"), name: text(match.group(2)), region: text(match.group(3)))
        }
        if entries.contains(where: \.hidden) { entries = entries.filter(\.hidden) }
        var venues: [String] = []
        for entry in entries where !entry.name.isEmpty {
            let venue = !entry.region.isEmpty && entry.region != entry.name ? "\(entry.name)(\(entry.region))" : entry.name
            if !venues.contains(venue) { venues.append(venue) }
        }
        return venues
    }

    static func parseSale(_ row: String, eventURL: String) -> PiaSale? {
        guard let titleMatch = titleRE.search(row), let statusMatch = statusRE.search(row) else { return nil }
        let statusHTML = statusMatch.group(1)
        let labelMatch = labelRE.search(statusHTML)
        let status = labelMatch.map { text($0.group(1)) } ?? ""
        let period = text(labelMatch.map { statusHTML.slice($0.end) } ?? statusHTML)
        var url = linkRE.search(row).map { HTMLUnescape.unescape($0.group(1)) } ?? eventURL
        if !EngineURL.isWeb(url) { url = eventURL }
        let start = startRE.search(row)?.group(1)
        let end = endRE.search(row)?.group(1)
        return PiaSale(
            title: text(titleMatch.group(1)),
            url: url,
            status: status,
            period: period,
            startDate: start,
            endDate: end ?? start,
            venues: placeRE.search(row).map { parseVenues($0.group(1)) } ?? []
        )
    }

    /// Events and their sale rounds from a Pia rlsInfo.do result page.
    static func parseListings(_ html: String) -> [PiaEvent] {
        var events: [PiaEvent] = []
        for chunk in sectionRE.split(html).dropFirst() {
            guard let heading = headingRE.search(chunk) else { continue }
            let url = HTMLUnescape.unescape(heading.group(1))
            let title = text(heading.group(2))
            if title.isEmpty || !EngineURL.isWeb(url) { continue }
            let sales = rowRE.finditer(chunk).compactMap { parseSale($0.group(1), eventURL: url) }
            events.append(PiaEvent(title: title, url: url, sales: sales))
        }
        return events
    }

    /// Pia's listings for `keyword`; empty when Pia cannot be reached.
    static func search(_ keyword: String, network: EngineNetwork) async -> [PiaEvent] {
        let clean = EngineText.clean(keyword)
        guard !clean.isEmpty else { return [] }
        guard let html = try? await network.requestHTML(searchURL, params: searchParams(clean)) else { return [] }
        return parseListings(html)
    }

    /// The round part of a listing title: `<event>★2次受付〔東京〕` or `一般発売／<event>`.
    static func roundName(_ sale: PiaSale) -> String {
        var name = sale.title
        if let star = name.range(of: "★") {
            name = String(name[star.upperBound...])
        } else if let slash = name.range(of: "／") {
            name = String(name[..<slash.lowerBound])
        }
        name = EngineText.clean(name.pyStrip("★☆／ 　"))
        if !name.isEmpty && name != sale.title { return name }
        return sale.status.pyContains("抽選") ? "先行抽選" : "一般発売"
    }

    /// A ticket round for a sale with dates still ahead, or nil. An open lottery's opening date is not guessed.
    static func saleRound(_ sale: PiaSale) -> EngineRound? {
        var applicationStart: String?
        var applicationEnd: String?
        var generalSale: String?
        if sale.status == lotteryOpen {
            guard let tilde = sale.period.range(of: "～") else { return nil }
            applicationEnd = isoDate(String(sale.period[tilde.upperBound...]))
        } else if lotteryUpcoming.contains(sale.status) {
            if let tilde = sale.period.range(of: "～") {
                applicationStart = isoDate(String(sale.period[..<tilde.lowerBound]))
                let after = String(sale.period[tilde.upperBound...])
                applicationEnd = after.isEmpty ? nil : isoDate(after)
            } else {
                applicationStart = isoDate(sale.period)
            }
        } else if sale.status == saleUpcoming {
            generalSale = isoDate(sale.period)
        } else {
            return nil
        }
        if applicationStart == nil && applicationEnd == nil && generalSale == nil { return nil }
        let name = roundName(sale)
        let evidence = EngineText.clean("\(sale.status) \(sale.period)")
        var roundType = RoundNaming.inferRoundType(name)
        if roundType == "unknown" {
            roundType = generalSale != nil && applicationStart == nil && applicationEnd == nil ? "general" : "platform"
        }
        return EngineRound(
            source: "pia",
            url: sale.url,
            name: name,
            generalSaleDate: generalSale,
            evidence: evidence,
            roundNumber: RoundNaming.parseRoundNumber(name),
            platform: "pia",
            applicationStartAt: applicationStart,
            applicationEndAt: applicationEnd,
            confidence: confidence,
            roundType: roundType,
            membershipRequired: RoundNaming.inferMembershipRequired(name, evidence: evidence)
        )
    }

    static func eventRounds(_ events: [PiaEvent]) -> [EngineRound] {
        events.flatMap { $0.sales.compactMap(saleRound) }
    }

    /// A one-line description for search results: status, dates and venue.
    static func eventSummary(_ event: PiaEvent) -> String {
        var parts = ["チケットぴあ"]
        if let sale = event.sales.first {
            parts.append(EngineText.clean("\(sale.status) \(sale.period)"))
            if let start = sale.startDate, !start.isEmpty {
                parts.append(sale.endDate == nil || sale.endDate == start ? start : "\(start)～\(sale.endDate!)")
            }
            if !sale.venues.isEmpty { parts.append(sale.venues.prefix(2).joined(separator: "、")) }
        }
        return parts.filter { !$0.isEmpty }.joined(separator: " · ")
    }

    /// Pia events whose title or round titles match `keyword`.
    static func matchingEvents(_ keyword: String, _ events: [PiaEvent], limit: Int = maxEvents, strict: Bool = false) -> [PiaEvent] {
        var matched: [PiaEvent] = []
        for event in events {
            let haystack = ([event.title] + event.sales.map(\.title)).joined(separator: " ")
            let matches = strict ? keywordMatches(keyword, haystack) : EngineSearch.keywordMatchesText(keyword, haystack)
            if matches { matched.append(event) }
            if matched.count >= limit { break }
        }
        return matched
    }

    static func searchResults(_ events: [PiaEvent]) -> [EngineSearchResult] {
        events.map { EngineSearchResult(title: $0.title, url: $0.url, snippet: eventSummary($0)) }
    }

    /// Lower case, full-width forms folded (Pia writes `２０２７`).
    static func normalize(_ value: String) -> String {
        EngineText.clean(value.precomposedStringWithCompatibilityMapping).pyLower
    }

    /// Strict match for watches: the whole keyword, or every word of it.
    static func keywordMatches(_ keyword: String, _ text: String) -> Bool {
        let normalizedKeyword = normalize(keyword)
        let haystack = normalize(text)
        if normalizedKeyword.isEmpty { return false }
        if haystack.pyContains(normalizedKeyword) { return true }
        return normalizedKeyword.split(separator: " ").allSatisfy { haystack.pyContains(String($0)) }
    }

    /// The Pia event codes (`eventBundleCd`/`eventCd`) a Pia URL names, as `[name, value]` pairs.
    static func eventCodes(_ url: String) -> Set<[String]> {
        let parsed = PyURL.parseOrEmpty(url)
        let host = parsed.netloc.pyLower.removingPrefix("www.")
        guard ["t.pia.jp", "ticket.pia.jp"].contains(host) else { return [] }
        let query = PyQuote.parseQS(parsed.query)
        return Set(["eventBundleCd", "eventCd"].flatMap { name in
            (query[name] ?? []).filter { !$0.isEmpty }.map { [name, $0] }
        })
    }

    /// Every event code an event's listing uses: its page and its sale rows.
    static func listedCodes(_ event: PiaEvent) -> Set<[String]> {
        event.sales.reduce(eventCodes(event.url)) { $0.union(eventCodes($1.url)) }
    }

    /// Identifies a Pia event page by its event code, whatever the host or scheme.
    static func eventKey(_ url: String) -> [String]? {
        let parsed = PyURL.parseOrEmpty(url)
        let host = parsed.netloc.pyLower.removingPrefix("www.")
        guard ["t.pia.jp", "ticket.pia.jp"].contains(host), parsed.path.hasSuffix("event.do") else { return nil }
        let query = PyQuote.parseQS(parsed.query)
        for name in ["eventBundleCd", "eventCd"] {
            if let value = query[name]?.first, !value.isEmpty { return [name, value] }
        }
        return nil
    }
}
