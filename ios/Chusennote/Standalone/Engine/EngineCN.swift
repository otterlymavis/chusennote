import Foundation

// Port of chusennote/cnplayguide.py: CN Playguide (CNプレイガイド) search.
// Its keyword search is a plain server-rendered page that robots.txt allows;
// each result lists one event with its current sale, show dates and venue.
// The page and its query are Shift_JIS (Windows-31J). Show dates carry no
// year, so they are only shown as text. An event page lists every sale
// ("発売一覧") with its period, also without a year: the weekday fixes it.
// When the page cannot be read, the listing's open lottery stands in,
// closing on the next such day from today.

/// A row of an event page's sales list; `start` and `end` as written.
struct CnSale: Equatable {
    var name: String
    var start: String
    var end: String
}

struct CnEvent: Equatable {
    var title: String
    var url: String
    var status: String
    var state: String
    var dates: String
    var venue: String
}

enum CnPlayguide {
    static let searchURL = "https://www.cnplayguide.com/evt/cttop.aspx"
    static let eventBase = "https://www.cnplayguide.com/evt/"
    static let maxEvents = 3
    static let confidence = 80
    static let label = "CNプレイガイド"

    private static let rowRE = PyRegex(#"<a id="[^"]*kouenNameHyperLink" href="([^"]+)">(.*?)</a>"#, dotAll: true)
    private static let statusRE = PyRegex(#"<span class="uketukejoukyou">(.*?)</span>"#, dotAll: true)
    private static let stateRE = PyRegex(#"<span class="HatubaiIcon">(.*?)</span>"#, dotAll: true)
    private static let datesRE = PyRegex(#"jouenDateLabel">(.*?)</span>"#, dotAll: true)
    private static let venueRE = PyRegex(#"kaijoNameLabel">(.*?)</span>"#, dotAll: true)
    private static let saleNameRE = PyRegex(#"lblYoyakuKbnNm">(.*?)</span>"#, dotAll: true)
    private static let saleFromRE = PyRegex(#"lblKikanFrom">(.*?)</span>"#, dotAll: true)
    private static let saleToRE = PyRegex(#"lblKikanTo">(.*?)</span>"#, dotAll: true)
    private static let dayRE = PyRegex(#"(\d{1,2})/(\d{1,2})(?:\(([月火水木金土日])\))?"#)
    private static let weekdays = Array("月火水木金土日").map(String.init)
    private static let openRE = PyRegex(#"^(\d{1,2})/(\d{1,2})\([^)]*\)\s*\d{1,2}:\d{2}まで(.+?)受付中$"#)
    private static let tagRE = PyRegex("<[^>]+>")
    private static let windows31J = String.Encoding(
        rawValue: CFStringConvertEncodingToNSStringEncoding(CFStringEncoding(CFStringEncodings.dosJapanese.rawValue))
    )
    private static let unreserved = Set("ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789_.-~".utf8)

    static func text(_ value: String) -> String {
        EngineText.clean(HTMLUnescape.unescape(tagRE.sub(value, with: " ")))
    }

    /// Percent-encodes `keyword` as Windows-31J, dropping characters it lacks.
    static func quote(_ keyword: String) -> String {
        var out = ""
        for scalar in keyword.unicodeScalars {
            guard let bytes = String(scalar).data(using: windows31J, allowLossyConversion: false) else { continue }
            for byte in bytes {
                if unreserved.contains(byte) {
                    out.append(Character(UnicodeScalar(byte)))
                } else {
                    out += String(format: "%%%02X", byte)
                }
            }
        }
        return out
    }

    static func searchURL(_ keyword: String) -> String {
        "\(searchURL)?pgt=Search&Keyword=\(quote(keyword))&rNum=1"
    }

    /// Events from a CN Playguide search result page.
    static func parseListings(_ page: String) -> [CnEvent] {
        let matches = rowRE.finditer(page)
        var events: [CnEvent] = []
        for (index, match) in matches.enumerated() {
            let end = index + 1 < matches.count ? matches[index + 1].start : page.u16Count
            let row = page.slice(match.end, end)
            let title = text(match.group(2))
            let url = PyURL.join(eventBase, HTMLUnescape.unescape(match.group(1)))
            if title.isEmpty || !EngineURL.isWeb(url) { continue }
            func field(_ pattern: PyRegex) -> String { pattern.search(row).map { text($0.group(1)) } ?? "" }
            events.append(CnEvent(
                title: title,
                url: url,
                status: field(statusRE),
                state: field(stateRE),
                dates: field(datesRE),
                venue: field(venueRE).removingPrefix("会場名－").trimmingCharacters(in: .whitespaces)
            ))
        }
        return events
    }

    /// CN Playguide's listings for `keyword`; empty when it cannot be read.
    static func search(_ keyword: String, network: EngineNetwork) async -> [CnEvent] {
        let clean = EngineText.clean(keyword)
        guard !clean.isEmpty, !quote(clean).isEmpty else { return [] }
        guard let page = try? await network.requestHTML(searchURL(clean)) else { return [] }
        return parseListings(page)
    }

    /// The next `month`/`day` on or after `today`, as an ISO date.
    static func nextDate(month: Int, day: Int, today: SimpleDate) -> String? {
        for year in [today.year, today.year + 1] {
            if let candidate = SimpleDate(year: year, month: month, day: day), candidate >= today {
                return candidate.iso
            }
        }
        return nil
    }

    /// A round for an open lottery, closing on its stated day; else nil.
    static func saleRound(_ event: CnEvent, today: SimpleDate? = nil) -> EngineRound? {
        guard let found = openRE.match(event.status), found.group(3).pyContains("抽選"),
              let month = Int(found.group(1)), let day = Int(found.group(2)),
              let applicationEnd = nextDate(month: month, day: day, today: today ?? EngineClock.todayInJapan)
        else { return nil }
        let name = EngineText.clean(found.group(3))
        let roundType = RoundNaming.inferRoundType(name)
        return EngineRound(
            source: "cnplayguide",
            url: event.url,
            name: name,
            evidence: event.status,
            roundNumber: RoundNaming.parseRoundNumber(name),
            platform: "cnplayguide",
            applicationEndAt: applicationEnd,
            confidence: confidence,
            roundType: roundType != "unknown" ? roundType : "platform",
            membershipRequired: RoundNaming.inferMembershipRequired(name, evidence: event.status)
        )
    }

    /// The sales list ("発売一覧") of a CN Playguide event page.
    static func parseSales(_ page: String) -> [CnSale] {
        let matches = saleNameRE.finditer(page)
        var sales: [CnSale] = []
        for (index, match) in matches.enumerated() {
            let end = index + 1 < matches.count ? matches[index + 1].start : page.u16Count
            let row = page.slice(match.end, end)
            let name = text(match.group(1))
            if name.isEmpty { continue }
            func field(_ pattern: PyRegex) -> String { pattern.search(row).map { text($0.group(1)) } ?? "" }
            sales.append(CnSale(name: name, start: field(saleFromRE), end: field(saleToRE)))
        }
        return sales
    }

    /// The ISO date of a period end such as "12/21(月)23:59", year from its
    /// weekday: of last, this and next year, one alone puts a day on a given
    /// weekday. With no weekday, the date nearest today is taken.
    static func saleDate(_ text: String, today: SimpleDate) -> String? {
        guard let found = dayRE.match(text), let month = Int(found.group(1)), let day = Int(found.group(2)) else { return nil }
        let weekday = found.group(3)
        let candidates = [today.year - 1, today.year, today.year + 1].compactMap { SimpleDate(year: $0, month: month, day: day) }
        if !weekday.isEmpty {
            let matching = candidates.filter { weekdays[($0.ordinal + 6) % 7] == weekday }
            if matching.count == 1 { return matching[0].iso }
        }
        return candidates.min { abs($0.ordinal - today.ordinal) < abs($1.ordinal - today.ordinal) }?.iso
    }

    /// A round for a sale with a date still ahead, or nil. A lottery ("抽選")
    /// is an application period, kept until it closes; any other sale is its
    /// opening, kept until it opens (as for Pia).
    static func pageSaleRound(_ sale: CnSale, url: String, today: SimpleDate) -> EngineRound? {
        let start = saleDate(sale.start, today: today)
        let end = saleDate(sale.end, today: today)
        let now = today.iso
        var applicationStart: String?
        var applicationEnd: String?
        var generalSale: String?
        if sale.name.pyContains("抽選") {
            let ahead = end.map { $0 >= now } ?? (start.map { $0 >= now } ?? false)
            guard ahead else { return nil }
            applicationStart = start
            applicationEnd = end
        } else if let start, start >= now {
            generalSale = start
        } else {
            return nil
        }
        let evidence = EngineText.clean("\(sale.name) \(sale.start) \(sale.end)")
        let roundType = RoundNaming.inferRoundType(sale.name)
        return EngineRound(
            source: "cnplayguide",
            url: url,
            name: sale.name,
            generalSaleDate: generalSale,
            evidence: evidence,
            roundNumber: RoundNaming.parseRoundNumber(sale.name),
            platform: "cnplayguide",
            applicationStartAt: applicationStart,
            applicationEndAt: applicationEnd,
            confidence: confidence,
            roundType: roundType != "unknown" ? roundType : (generalSale != nil ? "general" : "platform"),
            membershipRequired: RoundNaming.inferMembershipRequired(sale.name, evidence: evidence)
        )
    }

    /// Rounds from an event page's sales list; nil when it has none.
    static func pageRounds(_ page: String, url: String, today: SimpleDate? = nil) -> [EngineRound]? {
        let sales = parseSales(page)
        if sales.isEmpty { return nil }
        let day = today ?? EngineClock.todayInJapan
        return sales.compactMap { pageSaleRound($0, url: url, today: day) }
    }

    /// Rounds read from the event page at `url`; nil when it cannot be read.
    static func eventPageRounds(_ url: String, network: EngineNetwork, today: SimpleDate? = nil) async -> [EngineRound]? {
        guard let page = try? await network.requestHTML(url) else { return nil }
        return pageRounds(page, url: url, today: today)
    }

    /// Each event's rounds from its page, else its listing's open lottery.
    static func eventRounds(_ events: [CnEvent], network: EngineNetwork, today: SimpleDate? = nil) async -> [EngineRound] {
        var rounds: [EngineRound] = []
        for event in events {
            if let pageRounds = await eventPageRounds(event.url, network: network, today: today) {
                rounds += pageRounds
            } else if let round = saleRound(event, today: today) {
                rounds.append(round)
            }
        }
        return rounds
    }

    /// A one-line description for search results: sale, show dates and venue.
    static func eventSummary(_ event: CnEvent) -> String {
        [label, event.status.isEmpty ? event.state : event.status, event.dates, event.venue]
            .filter { !$0.isEmpty }.joined(separator: " · ")
    }

    /// The `ecd` event code of a CN Playguide event page.
    static func eventCode(_ url: String) -> String? {
        let parsed = PyURL.parseOrEmpty(url)
        guard parsed.netloc.pyLower.removingPrefix("www.") == "cnplayguide.com",
              let value = PyQuote.parseQS(parsed.query)["ecd"]?.first, !value.isEmpty
        else { return nil }
        return value.uppercased()
    }

    /// Events whose title matches `keyword`; `strict` as for Pia.
    static func matchingEvents(_ keyword: String, _ events: [CnEvent], limit: Int = maxEvents, strict: Bool = false) -> [CnEvent] {
        Array(events.filter {
            strict ? Pia.keywordMatches(keyword, $0.title) : EngineSearch.keywordMatchesText(keyword, $0.title)
        }.prefix(limit))
    }

    static func searchResults(_ events: [CnEvent]) -> [EngineSearchResult] {
        events.map { EngineSearchResult(title: $0.title, url: $0.url, snippet: eventSummary($0)) }
    }
}
