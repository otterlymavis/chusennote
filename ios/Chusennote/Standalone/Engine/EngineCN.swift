import Foundation

// Port of chusennote/cnplayguide.py: CN Playguide (CNプレイガイド) search.
// Its keyword search is a plain server-rendered page that robots.txt allows;
// each result lists one event with its current sale, show dates and venue.
// The page and its query are Shift_JIS (Windows-31J). Show dates carry no
// year, so they are only shown as text; an open lottery closes on the next
// such day from today.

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

    static func eventRounds(_ events: [CnEvent], today: SimpleDate? = nil) -> [EngineRound] {
        events.compactMap { saleRound($0, today: today) }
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
