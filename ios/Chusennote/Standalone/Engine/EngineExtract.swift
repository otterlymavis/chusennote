import Foundation

// Port of chusennote/extract.py. Function names follow the Python ones so the
// two can be read side by side; offsets are UTF-16 (see PyRegex).

enum Extract {
    // MARK: - Shared helpers

    static func nearbyPhrases(_ text: String, _ labels: [String], width: Int = 90, limit: Int = 4) -> [String] {
        var phrases: [String] = []
        var seen = Set<String>()
        let length = text.u16Count
        for label in labels {
            for found in PyRegex(PyRegex.escape(label), ignoreCase: true).finditer(text) {
                let start = max(0, found.start - width / 3)
                let end = min(length, found.end + width)
                let phrase = EngineText.clean(text.slice(start, end))
                if seen.insert(phrase).inserted { phrases.append(phrase) }
                if phrases.count >= limit { return phrases }
            }
        }
        return phrases
    }

    /// Python `len()` (code points).
    static func pyLen(_ value: String) -> Int { value.unicodeScalars.count }

    private static func stripSpaces(_ value: String) -> String {
        value.replacingOccurrences(of: " ", with: "").replacingOccurrences(of: "　", with: "")
    }

    // MARK: - Event dates

    private static let periodDate = #"20\d{2}\s*年\s*\d{1,2}\s*月\s*\d{1,2}\s*日(?:\s*[(（][^)）]{1,5}[)）])?"#
    private static let periodDateEnd = #"(?:20\d{2}\s*年\s*)?(?:\d{1,2}\s*月\s*)?\d{1,2}\s*日(?:\s*[(（][^)）]{1,5}[)）])?"#
    static let performancePeriodRE = PyRegex(
        #"期\s*間\s*[：:]?\s*(?P<range>"# + periodDate + #"(?:\s*[～~〜\-]\s*"# + periodDateEnd + #")?)"#
    )
    static let slashPerformancePeriodRE = PyRegex(
        #"(?P<range>20\d{2}/\d{1,2}/\d{1,2}\s*[～~〜\-]\s*20\d{2}/\d{1,2}/\d{1,2})\s*公演"#
    )
    static let labeledSlashEventRangeRE = PyRegex(
        #"(?:公演日|開催日|開催日時)\s*[：:]?\s*(?P<start>(?:20\d{2}/)?\d{1,2}/\d{1,2})\s*[～~〜\-]\s*(?P<end>(?:20\d{2}/)?\d{1,2}/\d{1,2})"#
    )
    private static let joinedDay = #"\s*[・、]\s*(?:20\d{2}\s*年\s*)?(?:\d{1,2}\s*月\s*)?\d{1,2}\s*日(?:\s*[(（][^)）]{1,5}[)）]|(?=[\s・、～~〜\-]|$))"#
    static let labeledEventDateRE = PyRegex(
        #"(?:公演日|開催日時|開催日)\s*[：:]?\s*(?P<range>(?:20\d{2}\s*年\s*)?\d{1,2}\s*月\s*\d{1,2}\s*日"#
            + #"(?:\s*[(（][^)）]{1,5}[)）])?(?:\s*[～~〜\-]\s*"# + periodDateEnd + "|" + joinedDay + ")*)"
    )
    static let periodLeadNoise = ["受付", "申込", "抽選", "先行", "販売", "入金", "支払", "発売"]
    static let regionalPerformanceRE = PyRegex(
        #"(?P<region>東京|大阪|名古屋|京都|福岡|札幌|仙台|静岡|広島|群馬|愛知|全国)\s*公演\s*"#
            + #"(?P<range>(?:20\d{2}\s*年\s*)?\d{1,2}\s*月\s*\d{1,2}\s*日"#
            + #"(?:\s*[(（][^)）]{1,5}[)）])?\s*[～~〜\-]\s*"# + periodDateEnd + ")"
    )
    static let eventDateNoise = ["一般前売", "発売", "先行", "抽選", "料金", "消費税込", "備考", "小人", "追記", "各公演日", "公演日の前日"]
    private static let eventDateLabels = ["公演日", "公演期間", "開催日", "開催日時"]

    static func extractEventDates(_ text: String) -> [String] {
        var dates: [String] = []
        var seen = Set<String>()
        let pageYearHint = dominantYear(text)
        for original in nearbyPhrases(text, eventDateLabels, limit: 5) {
            var candidate = original
            if let slashRange = labeledSlashEventRangeRE.search(candidate) {
                var start = slashRange.group("start")
                var end = slashRange.group("end")
                if let hint = pageYearHint {
                    if PyRegex(#"20\d{2}/"#).match(start) == nil { start = "\(hint)/\(start)" }
                    if PyRegex(#"20\d{2}/"#).match(end) == nil { end = "\(hint)/\(end)" }
                }
                candidate = "\(start)～\(end)"
            }
            let performancePeriod = performancePeriodRE.search(candidate)
            let periodLead = performancePeriod.map {
                stripSpaces(candidate.slice(max(0, $0.start - 12), $0.start))
            } ?? ""
            let usedPeriod = performancePeriod != nil && !periodLeadNoise.contains { periodLead.pyContains($0) }
            if usedPeriod, let period = performancePeriod {
                candidate = EngineText.clean(period.group("range")).pyStrip(" ：:、。")
            }
            let dateMatch = Engine.dateRE.search(candidate)
            let lead = dateMatch.map { candidate.slice(0, $0.start) } ?? candidate
            let labelBeforeDate = eventDateLabels.contains { lead.pyContains($0) }
            let noiseScope = labelBeforeDate ? lead : candidate
            let keep = dateMatch != nil && !eventDateNoise.contains { noiseScope.pyContains($0) }
            let labeledDates = keep && !usedPeriod
                ? labeledEventDateRE.finditer(candidate).map { EngineText.clean($0.group("range")) }
                : []
            if !labeledDates.isEmpty {
                for labeled in labeledDates where seen.insert(labeled).inserted {
                    dates.append(labeled)
                }
                continue
            }
            if keep && seen.insert(candidate).inserted { dates.append(candidate) }
        }
        for found in slashPerformancePeriodRE.finditer(text) {
            let lead = stripSpaces(text.slice(max(0, found.start - 24), found.start))
            if periodLeadNoise.contains(where: { lead.pyContains($0) }) { continue }
            let phrase = EngineText.clean(found.group("range")).pyStrip(" ：:、。")
            if !phrase.isEmpty && seen.insert(phrase).inserted { dates.append(phrase) }
        }
        for found in performancePeriodRE.finditer(text) {
            let lead = stripSpaces(text.slice(max(0, found.start - 12), found.start))
            if periodLeadNoise.contains(where: { lead.pyContains($0) }) { continue }
            let phrase = EngineText.clean(found.group("range")).pyStrip(" ：:、。")
            if !phrase.isEmpty && seen.insert(phrase).inserted { dates.append(phrase) }
        }
        let capturedYears = Set(dates.flatMap { PyRegex(#"20\d{2}"#).findall($0) })
        let pageYear = capturedYears.count == 1 ? Int(capturedYears.first!) : pageYearHint
        for found in regionalPerformanceRE.finditer(text) {
            var dateRange = EngineText.clean(found.group("range")).pyStrip(" ：:、。")
            if let year = pageYear, PyRegex(#"20\d{2}\s*年"#).search(dateRange) == nil {
                dateRange = "\(year)年\(dateRange)"
            }
            let phrase = "\(found.group("region"))公演 \(dateRange)"
            if seen.insert(phrase).inserted { dates.append(phrase) }
        }
        return dates
    }

    // MARK: - Venues

    private static let saleLabelRE = #"(?:チケット|抽選|先行|受付|申込|発売)"#
    private static let saleQualifierRE = #"(?:FC|ファンクラブ|オフィシャル\S*|\S*最速|一般|会員|プレイガイド|\S*次)"#
    private static let venueBoundary = #"(?=〒|MAP|座席表|【|チケット|抽選|先行|受付|申込|発売|公演日|出演|料金|開場|開演|主催|お問い?合せ|お問い合わせ|TEL|$)"#
    private static let venuePatterns: [PyRegex] = [
        PyRegex(#"(?:東京|大阪|名古屋|京都|福岡|札幌|仙台|静岡|広島|群馬|愛知)\s*公演\s+.{0,100}?\s+(?P<venue>[^\s。]{1,30}(?:座|劇場|ホール|アリーナ|ドーム|会館))(?=\s|$)"#, ignoreCase: true),
        PyRegex(#"会\s*場のご案内\s*(?P<venue>[^。【\n\r]{2,80}?)"# + venueBoundary, ignoreCase: true),
        PyRegex(#"会\s*場\s*(?P<venue>[^。【\n\r]{2,80}?)"# + venueBoundary, ignoreCase: true),
        PyRegex(#"(?:東京|大阪|名古屋|京都|福岡|札幌|仙台|静岡|広島|全国)\s+(?P<venue>[^\s。]{2,40}(?:劇場|ホール|アリーナ|ドーム|会館)(?:［[^］]+］)?(?:（[^）]+）)?)"#, ignoreCase: true),
        PyRegex(#"(?P<venue>(?-i:[A-Z][A-Z.-]*(?:\s+[A-Z][A-Z.-]*){0,2}\s+DOME))"#, ignoreCase: true),
        PyRegex(#"(?P<venue>[A-Za-z一-龥ぁ-んァ-ヶー・.\-]+(?:\s+[A-Za-z一-龥ぁ-んァ-ヶー・.\-]+){1,5}\s+(?:HALL|THEATRE|THEATER))"#, ignoreCase: true),
        PyRegex(#"(?P<venue>[\w一-龥ぁ-んァ-ヶー・（）() ]{2,40}(?:劇場|ホール|アリーナ|ドーム|会館|大劇場|小劇場))"#, ignoreCase: true),
    ]

    static func extractVenues(_ text: String) -> [String] {
        var venues: [String] = []
        var seen: [String] = []
        let length = text.u16Count
        for (patternIndex, pattern) in venuePatterns.enumerated() {
            for found in pattern.finditer(text) {
                let rawVenue = found.group("venue")
                var venue = EngineText.clean(rawVenue).pyStrip(" ：:、。")
                venue = PyRegex(#"^(?:のご案内|会場のご案内)\s*"#).sub(venue, with: "").trimmingCharacters(in: .whitespacesAndNewlines)
                if venue.contains(" "),
                   let lastScalar = rawVenue.unicodeScalars.last, !pyIsSpace(lastScalar),
                   let lastSpace = venue.range(of: " ", options: .backwards) {
                    let tail = String(venue[lastSpace.upperBound...])
                    if PyRegex(saleQualifierRE).fullMatch(tail),
                       PyRegex(saleLabelRE).match(text.slice(found.end("venue"))) != nil {
                        venue = String(venue[..<lastSpace.lowerBound]).trimmingCharacters(in: .whitespacesAndNewlines)
                    }
                }
                if venue.isEmpty || seen.contains(venue) { continue }
                let context = EngineText.clean(text.slice(max(0, found.start - 24), min(length, found.end + 80)))
                if venueLooksNoisy(venue, context: context) { continue }
                if seen.contains(where: { $0.pyContains(venue) || venue.pyContains($0) }) { continue }
                venues.append(venue)
                seen.append(venue)
                if venues.count >= 5 { return venues }
            }
            if !venues.isEmpty && patternIndex == 5 { return venues }
        }
        return venues
    }

    static func venueLooksNoisy(_ rawVenue: String, context rawContext: String = "") -> Bool {
        let venue = EngineText.clean(rawVenue)
        let context = EngineText.clean(rawContext)
        if PyRegex(#"〒\s*\d{3}-\d{4}"#).search(venue) != nil { return true }
        if PyRegex(#"^(?:会場|場所|日程|開場|開演)(?:\s|[：:]|$)"#).match(venue) != nil { return true }
        if ["交通アクセス", "駐車場", "公演スケジュール情報はありません"].contains(where: { context.pyContains($0) }) { return true }
        return [
            "チケット", "ご購入", "ご予約", "販売", "受付", "お問い合わせ", "お問合せ", "主催", "電話", "ぜひ", "グループ観劇", "座席料金",
            "座席図", "アクセス", "車いす", "現在", "スケジュール情報", "公演一覧", "Facebook", "LINE",
        ].contains { venue.pyContains($0) }
    }

    // MARK: - Organizers and lineup

    static let eventFactBoundaries = [
        "公演日", "開催日", "会場", "料金", "チケット", "お問い合わせ", "主催", "共催", "協力", "後援", "企画・制作", "企画・製作", "企画制作",
        "企画製作", "制作", "製作", "出演者", "出演", "キャスト", "CAST", "STAFF", "Tickets & Schedule", "Tour", "Story", "News",
    ]

    /// Python `sorted(values, key=len, reverse=True)` (stable).
    private static func longestFirst(_ values: [String]) -> [String] {
        values.enumerated().sorted { lhs, rhs in
            let left = pyLen(lhs.element), right = pyLen(rhs.element)
            return left != right ? left > right : lhs.offset < rhs.offset
        }.map(\.element)
    }

    static func extractLabeledEventFacts(_ text: String, _ labels: [String], limit: Int = 8, allowColonless: Bool = false) -> [String] {
        var facts: [String] = []
        var seen = Set<String>()
        let boundaries = longestFirst(orderedUnique(eventFactBoundaries))
        let separator = #"(?:\s*[：:]\s*|\s+)"#
        let boundaryRE = PyRegex("(?:" + boundaries.map(PyRegex.escape).joined(separator: "|") + ")" + separator, ignoreCase: true)
        var matches: [(Int, Int)] = []
        for label in longestFirst(labels) {
            let pattern = PyRegex.escape(label) + (allowColonless ? separator : #"\s*[：:]\s*"#)
            for found in PyRegex(pattern, ignoreCase: true).finditer(text) {
                matches.append((found.start, found.end))
            }
        }
        matches.sort { $0.0 != $1.0 ? $0.0 < $1.0 : $0.1 < $1.1 }
        let length = text.u16Count
        for (_, valueStart) in matches {
            let window = text.slice(valueStart, min(length, valueStart + 180))
            var value = boundaryRE.search(window).map { window.slice(0, $0.start) } ?? window
            value = value.components(separatedBy: "。").first ?? value
            for rawItem in PyRegex(#"\s*(?:／|/|、|,|\||｜)\s*"#).split(value) {
                let item = EngineText.clean(rawItem).pyStrip(" ・:：。")
                if allowColonless && item.pyStartsWith(["する", "した", "され", "の", "によ", "として", "は", "が"]) { continue }
                if item.isEmpty || pyLen(item) > 80 || seen.contains(item) { continue }
                facts.append(item)
                seen.insert(item)
                if facts.count >= limit { return facts }
            }
        }
        return facts
    }

    static func extractOrganizers(_ text: String) -> [String] {
        extractLabeledEventFacts(text, ["企画・制作", "企画・製作", "企画制作", "企画製作", "主催", "共催"], allowColonless: true)
    }

    static func extractLineup(_ text: String) -> [String] {
        var lineup = extractLabeledEventFacts(text, ["出演者", "出演", "キャスト", "CAST"])
        var seen = Set(lineup)
        for section in PyRegex(#"(?:^|\s)Cast\s+(.*?)(?=\s+Staff\s|\s+Tickets\s*&\s*Schedule\s|$)"#, ignoreCase: true).finditer(text) {
            let body = section.group(1)
            for found in PyRegex(#"(?:^|コメント\s)([\wぁ-んァ-ヶ一-龯々・.\-]+(?:\s+[\wぁ-んァ-ヶ一-龯々・.\-]+)?)\s*（トラック\d+）"#).finditer(body) {
                let performer = EngineText.clean(found.group(1))
                if !performer.isEmpty && seen.insert(performer).inserted { lineup.append(performer) }
            }
        }
        for section in PyRegex(#"(?:^|\s)CAST\s+(.*?)(?=\s+CREATIVES(?:\s|$)|$)"#, ignoreCase: true).finditer(text) {
            let body = section.group(1)
            for found in PyRegex(#"(?:^|\s)([^\s]{1,12}(?:\s+[^\s]{1,8})?)\s+COMMENT(?=\s|$)"#).finditer(body) {
                var parts = EngineText.clean(found.group(1)).split(separator: " ").map(String.init)
                if parts.count == 2 && PyRegex(#"[ぁ-ゖー]+"#).fullMatch(parts[0]) { parts = Array(parts.dropFirst()) }
                let performer = parts.joined(separator: " ")
                if !performer.isEmpty && seen.insert(performer).inserted { lineup.append(performer) }
            }
        }
        return lineup
    }

    static func extractTicketLinks(_ page: EnginePage) -> [EngineLink] {
        var links: [EngineLink] = []
        var seen = Set<String>()
        for link in page.links where EngineURL.isActionableTicketLink(link.url, label: link.label) {
            if seen.insert(link.url).inserted { links.append(link) }
        }
        return links
    }

    // MARK: - Structured data (JSON-LD)

    static let schemaEventTypes: Set<String> = [
        "event", "eventseries", "musicevent", "theaterevent", "danceevent", "festival", "comedyevent", "screeningevent",
        "sportsevent", "exhibitionevent", "saleevent", "socialevent", "childrensevent", "visualartsevent",
        "performingartsevent",
    ]

    /// Python dict view of an object: duplicate keys collapse to the last
    /// value, at the first key's position.
    static func dictPairs(_ pairs: [(String, JSONValue)]) -> [(String, JSONValue)] {
        var seen: [String: Int] = [:]
        var ordered: [(String, JSONValue)] = []
        for (key, value) in pairs {
            if let index = seen[key] { ordered[index].1 = value } else { seen[key] = ordered.count; ordered.append((key, value)) }
        }
        return ordered
    }

    static func jsonLDNodes(_ value: JSONValue) -> [[(String, JSONValue)]] {
        switch value {
        case let .object(pairs):
            let collapsed = dictPairs(pairs)
            return [collapsed] + collapsed.flatMap { jsonLDNodes($0.1) }
        case let .array(items):
            return items.flatMap(jsonLDNodes)
        default:
            return []
        }
    }

    static func schemaTypes(_ value: JSONValue?) -> Set<String> {
        let values: [JSONValue] = value?.arrayValue ?? (value.map { [$0] } ?? [.null])
        var types = Set<String>()
        for item in values {
            if case let .string(text) = item, !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                types.insert((text.components(separatedBy: "/").last ?? text).lowercased())
            }
        }
        return types
    }

    static func get(_ node: [(String, JSONValue)], _ key: String) -> JSONValue? {
        node.first(where: { $0.0 == key })?.1
    }

    /// `str(value or "")`.
    static func strOrEmpty(_ value: JSONValue?) -> String {
        guard let value, value.isTruthy else { return "" }
        return value.pyStr
    }

    static func structuredEventObjects(_ page: EnginePage) -> [[(String, JSONValue)]] {
        page.structuredData.flatMap(jsonLDNodes).filter { !schemaTypes(get($0, "@type")).isDisjoint(with: schemaEventTypes) }
    }

    static func structuredNames(_ value: JSONValue?) -> [String] {
        let values: [JSONValue] = value?.arrayValue ?? [value ?? .null]
        var names: [String] = []
        for item in values {
            let raw: JSONValue?
            if case let .object(pairs) = item { raw = get(dictPairs(pairs), "name") } else { raw = item }
            let name = EngineText.clean(strOrEmpty(raw))
            if !name.isEmpty && pyLen(name) <= 120 && !names.contains(name) { names.append(name) }
        }
        return names
    }

    static func structuredEventDates(_ event: [(String, JSONValue)]) -> [String] {
        var start = EngineText.clean(strOrEmpty(get(event, "startDate")))
        var end = EngineText.clean(strOrEmpty(get(event, "endDate")))
        let isoPrefix = PyRegex(#"^20\d{2}-\d{2}-\d{2}"#)
        if isoPrefix.match(start) == nil { start = "" }
        if isoPrefix.match(end) == nil { end = "" }
        if !start.isEmpty && !end.isEmpty && end != start { return ["\(start) – \(end)"] }
        if !start.isEmpty { return [start] }
        return end.isEmpty ? [] : [end]
    }

    static func structuredEventVenues(_ event: [(String, JSONValue)]) -> [String] {
        let value = get(event, "location")
        let locations: [JSONValue] = value?.arrayValue ?? [value ?? .null]
        var venues: [String] = []
        for location in locations {
            let name: String
            switch location {
            case let .object(pairs): name = EngineText.clean(strOrEmpty(get(dictPairs(pairs), "name")))
            case let .string(text): name = EngineText.clean(text)
            default: name = ""
            }
            if !name.isEmpty && pyLen(name) <= 160 && !venues.contains(name) { venues.append(name) }
        }
        return venues
    }

    static func structuredOfferLinks(_ page: EnginePage, _ event: [(String, JSONValue)]) -> [EngineLink] {
        let value = get(event, "offers")
        let offers: [JSONValue] = value?.arrayValue ?? [value ?? .null]
        var links: [EngineLink] = []
        for offer in offers {
            guard case let .object(rawPairs) = offer else { continue }
            let pairs = dictPairs(rawPairs)
            let url = EngineURL.absolute(page.url, EngineText.clean(strOrEmpty(get(pairs, "url"))))
            let nameValue = get(pairs, "name")
            let label = EngineText.clean(nameValue?.isTruthy == true ? nameValue!.pyStr : "Tickets").pyPrefix(120)
            if !url.isEmpty && EngineURL.isActionableTicketLink(url, label: label) {
                links.append(EngineLink(label: label, url: url))
            }
        }
        return links
    }

    static func portalSearchLinks(_ keyword: String) -> [EngineLink] {
        let plus = PyQuote.quotePlus(keyword)
        let path = PyQuote.quote(keyword)
        return [
            EngineLink(label: "Pia search", url: "https://t.pia.jp/pia/search_all.do?kw=\(plus)"),
            EngineLink(label: "eplus search", url: "https://eplus.jp/sf/search?block=true&keyword=\(plus)"),
            EngineLink(label: "Lawson Ticket search", url: "https://l-tike.com/search/?keyword=\(path)"),
        ]
    }

    // MARK: - Event info

    static func buildEventInfo(_ keyword: String, _ officialPages: [EnginePage]) -> EventInfo {
        let official = officialPages.first
        var ticketLinks: [EngineLink] = []
        var seen = Set<String>()
        var eventDates: [String] = []
        var venues: [String] = []
        var ticketRules: [String] = []
        var ticketPrices: [String] = []
        var organizers: [String] = []
        var lineup: [String] = []
        var structuredEvents: [[(String, JSONValue)]] = []
        func add(_ value: String, to list: inout [String]) {
            if !list.contains(value) { list.append(value) }
        }
        for page in officialPages {
            let pageEvents = structuredEventObjects(page)
            structuredEvents.append(contentsOf: pageEvents)
            for link in extractTicketLinks(page) where seen.insert(link.url).inserted {
                ticketLinks.append(link)
            }
            for event in pageEvents {
                for link in structuredOfferLinks(page, event) where seen.insert(link.url).inserted {
                    ticketLinks.append(link)
                }
                structuredEventDates(event).forEach { add($0, to: &eventDates) }
                structuredEventVenues(event).forEach { add($0, to: &venues) }
                structuredNames(get(event, "organizer")).forEach { add($0, to: &organizers) }
                structuredNames(get(event, "performer")).forEach { add($0, to: &lineup) }
            }
            extractEventDates(page.text).forEach { add($0, to: &eventDates) }
            extractVenues(page.text).forEach { add($0, to: &venues) }
            extractTicketRuleItems(page.text).forEach { add($0, to: &ticketRules) }
            extractTicketPriceItems(page.text).forEach { add($0, to: &ticketPrices) }
            extractOrganizers(page.text).forEach { add($0, to: &organizers) }
            extractLineup(page.text).forEach { add($0, to: &lineup) }
        }
        if ticketLinks.isEmpty { ticketLinks.append(contentsOf: portalSearchLinks(keyword)) }

        var summary: String?
        let structuredPrimary = structuredEvents.count == 1 ? structuredEvents[0] : nil
        if let official {
            let phrases = nearbyPhrases(official.text, ["公演概要", "ストーリー", "あらすじ"], width: 180, limit: 2)
            let joined = orderedUnique(phrases).joined(separator: " ")
            summary = joined.isEmpty ? nil : joined
        }
        if let structuredPrimary {
            let structuredSummary = EngineText.clean(strOrEmpty(get(structuredPrimary, "description"))).pyPrefix(500)
            if !structuredSummary.isEmpty { summary = structuredSummary }
        }
        let structuredTitle = structuredPrimary.map { EngineText.clean(strOrEmpty(get($0, "name"))).pyPrefix(240) } ?? ""
        let title: String
        if !structuredTitle.isEmpty {
            title = structuredTitle
        } else if let official, !official.title.isEmpty {
            title = official.title
        } else {
            title = keyword
        }
        return EventInfo(
            keyword: keyword,
            officialPage: official?.url,
            title: title,
            summary: summary,
            eventDates: eventDates,
            venues: venues,
            ticketLinks: ticketLinks,
            ticketRules: ticketRules,
            ticketPrices: ticketPrices,
            organizers: organizers,
            lineup: lineup
        )
    }

    // MARK: - Dates

    static func dominantYear(_ text: String) -> Int? {
        let years = Set(PyRegex(#"20\d{2}"#).findall(text))
        return years.count == 1 ? Int(years.first!) : nil
    }

    static func inferYear(month: Int, day: Int, today: SimpleDate? = nil, yearHint: Int? = nil) -> Int {
        if let yearHint { return yearHint }
        let today = today ?? EngineClock.today
        // Python raises for an impossible date such as 2月30日 (and the whole
        // extraction fails); keep the current year instead.
        guard let candidate = SimpleDate(year: today.year, month: month, day: day) else { return today.year }
        if candidate < today.adding(days: -180) { return today.year + 1 }
        return today.year
    }

    static func isValidMonthDay(_ month: Int, _ day: Int) -> Bool {
        (1...12).contains(month) && (1...31).contains(day)
    }

    private static let jpDateRE = PyRegex(#"(20\d{2})年\s*(\d{1,2})月\s*(\d{1,2})日"#)
    private static let westernDateRE = PyRegex(#"(20\d{2})[./-](\d{1,2})[./-](\d{1,2})"#)
    private static let jpShortDateRE = PyRegex(#"(\d{1,2})月\s*(\d{1,2})日"#)
    private static let shortDateRE = PyRegex(#"(\d{1,2})[./-](\d{1,2})"#)
    private static let isoDateRE = PyRegex(#"20\d{2}-\d{2}-\d{2}"#)

    static func normalizeDate(_ raw: String, yearHint: Int? = nil) -> String {
        let value = EngineText.clean(raw)
        func iso(_ year: Int, _ month: Int, _ day: Int) -> String {
            String(format: "%04d-%02d-%02d", year, month, day)
        }
        if let jp = jpDateRE.search(value) {
            let month = jp.group(2).pyInt!, day = jp.group(3).pyInt!
            return isValidMonthDay(month, day) ? iso(jp.group(1).pyInt!, month, day) : value
        }
        if let western = westernDateRE.search(value) {
            let month = western.group(2).pyInt!, day = western.group(3).pyInt!
            return isValidMonthDay(month, day) ? iso(western.group(1).pyInt!, month, day) : value
        }
        if let short = jpShortDateRE.search(value) {
            let month = short.group(1).pyInt!, day = short.group(2).pyInt!
            return isValidMonthDay(month, day)
                ? iso(inferYear(month: month, day: day, yearHint: yearHint), month, day) : value
        }
        if let short = shortDateRE.search(value) {
            let month = short.group(1).pyInt!, day = short.group(2).pyInt!
            return isValidMonthDay(month, day)
                ? iso(inferYear(month: month, day: day, yearHint: yearHint), month, day) : value
        }
        return value
    }

    static func normalizedISODate(_ value: String, yearHint: Int? = nil) -> String? {
        let normalized = normalizeDate(value, yearHint: yearHint)
        return isoDateRE.fullMatch(normalized) ? normalized : nil
    }

    static func contextWindows(_ text: String, _ patterns: [String], width: Int = 220) -> [String] {
        var windows: [String] = []
        var seen = Set<String>()
        let length = text.u16Count
        for pattern in patterns {
            let regex = PyRegex.compile(pattern, ignoreCase: true) ?? PyRegex(PyRegex.escape(pattern), ignoreCase: true)
            for found in regex.finditer(text) {
                let window = EngineText.clean(text.slice(max(0, found.start - 60), min(length, found.end + width)))
                if seen.insert(window).inserted { windows.append(window) }
            }
        }
        return windows
    }

    static func labelForwardContexts(_ text: String, _ labels: [String], lead: Int = 12, width: Int = 180) -> [String] {
        var windows: [String] = []
        var seen = Set<String>()
        let length = text.u16Count
        for label in labels {
            for found in PyRegex(PyRegex.escape(label), ignoreCase: true).finditer(text) {
                let window = EngineText.clean(text.slice(max(0, found.start - lead), min(length, found.end + width)))
                if seen.insert(window).inserted { windows.append(window) }
            }
        }
        return windows
    }

    static func extractFirstDate(_ text: String, _ labels: [String], yearHint: Int? = nil) -> String? {
        let length = text.u16Count
        for label in labels {
            for found in PyRegex(PyRegex.escape(label), ignoreCase: true).finditer(text) {
                let window = text.slice(found.start, min(length, found.end + 100))
                if let date = Engine.dateRE.search(window),
                   let normalized = normalizedISODate(date.group(0), yearHint: dominantYear(window) ?? yearHint) {
                    return normalized
                }
            }
        }
        return nil
    }

    static func extractLastDateBeforeLabel(_ text: String, _ labels: [String], yearHint: Int? = nil, width: Int = 60) -> String? {
        for label in labels {
            for found in PyRegex(PyRegex.escape(label), ignoreCase: true).finditer(text) {
                let window = text.slice(max(0, found.start - width), found.start)
                let hint = dominantYear(window) ?? yearHint
                let dates = Engine.dateRE.finditer(window).compactMap { normalizedISODate($0.group(0), yearHint: hint) }
                if let last = dates.last { return last }
            }
        }
        return nil
    }

    static func extractRange(_ text: String, yearHint: Int? = nil) -> (String?, String?) {
        let hint = dominantYear(text) ?? yearHint
        guard let found = Engine.rangeRE.search(text) else {
            let dates = Engine.dateRE.finditer(text).compactMap { normalizedISODate($0.group(0), yearHint: hint) }
            if dates.count >= 2 { return (dates[0], dates[1]) }
            if dates.count == 1 { return (dates[0], nil) }
            return (nil, nil)
        }
        return (normalizedISODate(found.group("start"), yearHint: hint), normalizedISODate(found.group("end"), yearHint: hint))
    }

    static func extractRangeAfterLabel(_ text: String, _ labels: [String], yearHint: Int? = nil) -> (String?, String?) {
        let length = text.u16Count
        for label in labels {
            for found in PyRegex(PyRegex.escape(label), ignoreCase: true).finditer(text) {
                let window = text.slice(found.start, min(length, found.end + 140))
                let (start, end) = extractRange(window, yearHint: yearHint)
                if start != nil || end != nil { return (start, end) }
            }
        }
        return (nil, nil)
    }

    // MARK: - Ticket rounds

    static let advanceRangeLabels = [
        "受付期間", "申込期間", "申込み期間", "申込受付期間", "抽選申込期間", "抽選受付期間", "抽選先行", "先行抽選エントリー", "先着先行",
        "先行先着販売", "ゴールド会員", "レギュラー会員", "å…ˆç€å…ˆè¡Œ", "å…ˆè¡Œå…ˆç€è²©å£²", "ã‚´ãƒ¼ãƒ«ãƒ‰ä¼šå“¡",
        "ãƒ¬ã‚®ãƒ¥ãƒ©ãƒ¼ä¼šå“¡",
    ]
    static let paymentRangeLabels = ["入金期間", "支払期間", "支払い期間", "払込期間", "決済期間"]
    static let tradeRangeLabels = [
        "定価リセール受付期間", "公式リセール受付期間", "チケットトレード受付期間", "リセール申込期間", "リセール受付期間", "トレード受付期間",
        "公式リセール期間", "リセール期間", "トレード期間", "公式トレード期間", "チケットトレード期間",
    ]
    static let membershipRangeLabels = [
        "ゴールド会員", "レギュラー会員", "シルバー会員", "プレミアム会員", "FC会員", "ファンクラブ会員", "有料会員", "無料会員", "非会員",
        "会員登録なし", "会員登録不要",
    ]

    static func membershipRoundsFromContext(
        _ context: String,
        baseName: String,
        source: String,
        url: String,
        resultsDate: String? = nil,
        generalSaleDate: String? = nil,
        paymentDeadline: String? = nil,
        paymentStartAt: String? = nil,
        paymentEndAt: String? = nil,
        tradeStartAt: String? = nil,
        tradeEndAt: String? = nil,
        yearHint: Int? = nil
    ) -> [EngineRound] {
        let token = Engine.dateToken
        let labelPattern = membershipRangeLabels.map(PyRegex.escape).joined(separator: "|")
        let rangePattern = PyRegex(
            "(?P<label>\(labelPattern))[：:]\\s*(?P<range>\(token)(?:(?!\(token)).){0,60}[〜～~–—](?:(?!\(token)).){0,60}\(token))"
        )
        let contextYear = dominantYear(context) ?? yearHint
        var rounds: [EngineRound] = []
        var seen: [(String, String?, String?)] = []
        for found in rangePattern.finditer(context) {
            let label = EngineText.clean(found.group("label"))
            let (start, end) = extractRange(found.group("range"), yearHint: contextYear)
            let name = !baseName.isEmpty && !baseName.pyContains(label) ? "\(baseName) / \(label)" : label
            if seen.contains(where: { $0.0 == name && $0.1 == start && $0.2 == end }) { continue }
            seen.append((name, start, end))
            rounds.append(EngineRound(
                source: source, url: url, name: name, lotteryStart: start, lotteryEnd: end, resultsDate: resultsDate,
                generalSaleDate: generalSaleDate, paymentDeadline: paymentDeadline, evidence: context.pyPrefix(260),
                paymentStartAt: paymentStartAt, paymentEndAt: paymentEndAt, tradeStartAt: tradeStartAt, tradeEndAt: tradeEndAt
            ))
        }
        return rounds
    }

    static func extractFirstDateAfterLabel(_ text: String, _ labels: [String], yearHint: Int? = nil) -> String? {
        let length = text.u16Count
        for label in labels {
            for found in PyRegex(PyRegex.escape(label), ignoreCase: true).finditer(text) {
                let window = text.slice(found.start, min(length, found.end + 40))
                if let date = Engine.dateRE.search(window),
                   let normalized = normalizedISODate(date.group(0), yearHint: dominantYear(window) ?? yearHint) {
                    return normalized
                }
            }
        }
        return nil
    }

    static let roundNameLabels = [
        "追加公演・抽選先行", "追加公演・先着先行", "追加公演・一般発売", "追加公演・一般前売", "座席選択先行受付", "座席選択先行", "先行抽選エントリー",
        "先行抽選", "抽選先行", "先行先着販売", "先着先行受付", "先着先行", "先行先着", "会員先行予約", "四季の会会員先行", "オフィシャル先行",
        "オフィシャル抽選", "ファンクラブ先行", "プレリザーブ", "プレオーダー", "先行予約", "先行受付", "一般前売", "一般発売",
    ]
    static let providerRoundLabels: [String: [String]] = [
        "pia": ["いち早プレリザーブ", "セブン-イレブンWEB抽選先行", "ぴあ抽選先行"],
        "eplus": ["プレオーダー（抽選）", "プレオーダー(抽選)"],
        "lawson": ["プレリク先行", "LEncore先行", "エルアンコール先行"],
        "rakuten": ["抽選先行受付", "先行抽選受付"],
        "ticketboard": ["先行抽選受付", "抽選販売"],
        "cnplayguide": ["先行抽選予約"],
        "shiki.jp": ["「四季の会」会員先行予約", "事前抽選販売"],
        "horipro-stage.jp": ["最速抽選先行", "最終抽選先行"],
        "tohostage.com": ["東宝ナビザーブ 先行抽選エントリー"],
    ]
    static let providerRoundPatterns: [String: [String]] = [
        "cnplayguide": [#"(?:[0-9０-９一二三四五六七八九十]+\s*次\s*)?(?:公式(?:最速|最終)?\s*)?先行抽選予約"#],
        "horipro-stage.jp": [#"(?:最速|最終)?抽選先行"#],
        "tohostage.com": [#"東宝ナビザーブ\s*先行抽選エントリー"#],
        "ticketboard": [#"ファンクラブ(?:[0-9０-９]+次)?先行[（(]抽選[）)]"#, #"[A-Z][A-Z0-9 ]{1,40}先行[（(]抽選[）)]"#],
    ]
    static let providerApplicationLabels: [String: [String]] = [
        "pia": ["申込受付期間", "公開日時"],
        "eplus": ["プレオーダー（抽選）申込期間", "プレオーダー(抽選)申込期間"],
        "lawson": [],
        "rakuten": ["受付期間"],
        "ticketboard": ["申込期間", "受付期間"],
        "cnplayguide": ["抽選予約受付期間"],
        "shiki.jp": [],
        "horipro-stage.jp": [],
        "tohostage.com": ["申込受付期間"],
    ]
    static let providerResultsLabels: [String: [String]] = [
        "pia": ["抽選結果発表日時", "抽選結果発表"],
        "eplus": ["抽選結果確認期間", "結果確認期間"],
        "lawson": ["抽選結果発表日時", "抽選当落発表", "当落発表"],
        "rakuten": ["結果発表日時", "結果発表"],
        "ticketboard": ["当選発表日", "当選発表", "抽選結果発表"],
        "cnplayguide": [],
        "shiki.jp": ["抽選結果発表"],
        "horipro-stage.jp": ["結果発表日", "当落発表日"],
        "tohostage.com": ["抽選結果発表", "結果発表"],
    ]
    static let providerPaymentLabels: [String: [String]] = [
        "pia": ["お支払い期限", "支払期限"],
        "eplus": ["支払期限", "入金期間"],
        "lawson": ["店頭入金期間", "入金期間"],
        "rakuten": ["入金期間", "支払期限"],
        "ticketboard": ["入金期間", "支払期限"],
        "cnplayguide": ["入金期間", "支払期限"],
        "shiki.jp": [],
        "horipro-stage.jp": [],
        "tohostage.com": ["入金期間", "支払期限"],
    ]

    static func providerRoundNames(_ text: String, platform: String) -> [String] {
        var names: [String] = []
        for pattern in providerRoundPatterns[platform] ?? [] {
            for found in PyRegex(pattern, ignoreCase: true).finditer(text) {
                let name = EngineText.clean(found.group(0))
                if !name.isEmpty && !names.contains(name) { names.append(name) }
            }
        }
        return names
    }

    static let applicationSignalLabels = ["受付期間", "申込期間", "申込受付", "エントリー", "受付開始", "お申し込み", "申込開始"]
    static let generalSaleSignalLabels = ["発売日", "一般発売", "一般前売", "発売開始", "販売開始"]

    static func applicationRoundName(_ context: String) -> String? {
        if tradeRangeLabels.contains(where: { context.pyContains($0) }) { return nil }
        if applicationSignalLabels.contains(where: { context.pyContains($0) }) { return "先行受付" }
        if generalSaleSignalLabels.contains(where: { context.pyContains($0) }) { return "一般発売" }
        return nil
    }

    private static let numberedRoundRE = PyRegex(#"第\s*[0-9０-９一二三四五六七八九十]+\s*次\s*(?:抽選)?\s*先行"#)

    static func roundNameFromContext(_ context: String, fallback: String? = nil, labels: [String] = roundNameLabels) -> String? {
        let datePosition = Engine.dateRE.search(context)?.start ?? context.u16Count
        var spans: [(Int, Int, String)] = []
        if let numbered = numberedRoundRE.search(context) {
            spans.append((numbered.start, numbered.end, EngineText.clean(numbered.group(0))))
        }
        for label in labels {
            let position = context.pyFind(label)
            if position != -1 { spans.append((position, position + label.u16Count, label)) }
        }
        if spans.isEmpty { return fallback }
        let candidates = spans.filter { start, end, _ in
            !spans.contains { otherStart, otherEnd, _ in
                otherStart <= start && end <= otherEnd && (otherStart, otherEnd) != (start, end)
            }
        }.map { ($0.0, $0.2) }
        func minimum(_ values: [(Int, String)]) -> String? {
            values.min { $0.0 != $1.0 ? $0.0 < $1.0 : pyLess($0.1, $1.1) }?.1
        }
        let before = candidates.filter { $0.0 <= datePosition }.map { (datePosition - $0.0, $0.1) }
        if let name = minimum(before) { return name }
        return minimum(candidates.map { ($0.0 - datePosition, $0.1) })
    }

    static func roundSectionFromContext(_ context: String, name: String, labels: [String] = roundNameLabels) -> String {
        let start = context.pyFind(name)
        if start < 0 { return context }
        let previous = start > 0 ? context.slice(start - 1, start) : ""
        let sectionStart = start > 0 && (previous == "【" || previous == "[") ? start - 1 : start
        var end = context.u16Count
        let searchStart = start + name.u16Count
        for label in labels {
            let position = context.pyFind(label, from: searchStart)
            if position >= 0 { end = min(end, position) }
        }
        return context.slice(sectionStart, end).pyRStrip(" \t\r\n【[")
    }

    static func extractStandaloneTradeRounds(_ page: EnginePage, yearHint: Int? = nil) -> [EngineRound] {
        let labels = longestFirst(tradeRangeLabels)
        let labelPattern = PyRegex(labels.map(PyRegex.escape).joined(separator: "|"), ignoreCase: true)
        var rounds: [EngineRound] = []
        var seen: [(String?, String?)] = []
        let length = page.text.u16Count
        for found in labelPattern.finditer(page.text) {
            let label = EngineText.clean(found.group(0))
            let context = EngineText.clean(page.text.slice(max(0, found.start - 60), min(length, found.end + 180)))
            let (start, end) = extractRangeAfterLabel(context, [label], yearHint: yearHint)
            if (start == nil && end == nil) || seen.contains(where: { $0.0 == start && $0.1 == end }) { continue }
            seen.append((start, end))
            var name = label
            for suffix in ["申込期間", "受付期間", "期間"] where name.hasSuffix(suffix) {
                name = String(name.dropLast(suffix.count))
                break
            }
            rounds.append(EngineRound(
                source: EngineURL.sourceName(page.url), url: page.url, name: name, evidence: context.pyPrefix(260),
                tradeStartAt: start, tradeEndAt: end, roundType: "trade"
            ))
        }
        return rounds
    }

    static func removeContainedNameShadows(_ rounds: [EngineRound]) -> [EngineRound] {
        var kept: [EngineRound] = []
        for (index, ticket) in rounds.enumerated() {
            let name = RoundNaming.normalize(ticket.name)
            let window = (ticket.applicationStartAt ?? ticket.lotteryStart, ticket.applicationEndAt ?? ticket.lotteryEnd)
            let shadowed = rounds.enumerated().contains { otherIndex, other in
                let otherName = RoundNaming.normalize(other.name)
                return otherIndex != index
                    && other.url == ticket.url
                    && (window.0 != nil || window.1 != nil)
                    && window.0 == (other.applicationStartAt ?? other.lotteryStart)
                    && window.1 == (other.applicationEndAt ?? other.lotteryEnd)
                    && !name.isEmpty
                    && otherName.pyContains(name)
                    && pyLen(name) < pyLen(otherName)
            }
            if !shadowed { kept.append(ticket) }
        }
        return kept
    }

    static func mergeTicketRoundObservations(_ first: EngineRound, _ later: EngineRound) -> EngineRound {
        var merged = first
        func fill(_ keyPath: WritableKeyPath<EngineRound, String?>) {
            if (merged[keyPath: keyPath] ?? "").isEmpty, let value = later[keyPath: keyPath], !value.isEmpty {
                merged[keyPath: keyPath] = value
            }
        }
        fill(\.lotteryStart)
        fill(\.lotteryEnd)
        fill(\.resultsDate)
        fill(\.generalSaleDate)
        fill(\.paymentDeadline)
        fill(\.applicationStartAt)
        fill(\.applicationEndAt)
        fill(\.paymentStartAt)
        fill(\.paymentEndAt)
        fill(\.tradeStartAt)
        fill(\.tradeEndAt)
        if (merged.roundNumber ?? 0) == 0, let number = later.roundNumber, number != 0 { merged.roundNumber = number }
        fill(\.platform)
        if pyLen(later.evidence) > pyLen(first.evidence) { merged.evidence = later.evidence }
        return merged
    }

    private static let acceptingNowRE = PyRegex(#"受付中\s*[～~〜\-]"#)

    static func extractTicketRounds(_ page: EnginePage) -> [EngineRound] {
        let platform = EngineURL.sourceName(page.url)
        let providerLabels = orderedUnique(providerRoundNames(page.text, platform: platform) + (providerRoundLabels[platform] ?? []))
        let roundLabels = orderedUnique(providerLabels + roundNameLabels)
        let providerApplication = providerApplicationLabels[platform] ?? []
        let applicationLabels = orderedUnique(providerApplication + advanceRangeLabels)
        let resultsLabels = orderedUnique((providerResultsLabels[platform] ?? []) + ["抽選結果", "結果発表", "当落", "当選発表"])
        let providerPayment = providerPaymentLabels[platform] ?? []
        let paymentLabels = orderedUnique(providerPayment + paymentRangeLabels)
        let paymentRangeOnly = paymentLabels.filter { $0.pyContains("期間") }
        let deadlineLabels = orderedUnique(providerPayment + ["お支払い期限", "支払期限", "入金締切", "決済期限"])

        var contexts = contextWindows(
            page.text,
            Engine.roundLabelPatterns + roundLabels + applicationLabels + resultsLabels + paymentLabels + ["受付期間", "申込期間", "一般発売"]
        )
        contexts += labelForwardContexts(page.text, providerLabels, lead: 4, width: 140)
        if platform == "cnplayguide" {
            contexts += labelForwardContexts(page.text, ["一般発売", "一般前売"], lead: 4, width: 180)
        }
        contexts += labelForwardContexts(page.text, ["先行先着販売", "先着先行"])
        contexts += contextWindows(page.text, Engine.roundContextHints)
        let pageYear = dominantYear(page.text)

        var rounds: [EngineRound] = []
        var seen: [RoundKey: Int] = [:]
        func store(_ ticket: EngineRound, _ key: RoundKey) {
            if let existing = seen[key] {
                rounds[existing] = mergeTicketRoundObservations(rounds[existing], ticket)
            } else {
                seen[key] = rounds.count
                rounds.append(ticket)
            }
        }

        for context in contexts {
            guard let name = roundNameFromContext(context, labels: roundLabels) ?? applicationRoundName(context) else { continue }
            let roundContext = roundSectionFromContext(context, name: name, labels: roundLabels)
            var (start, end) = extractRangeAfterLabel(roundContext, providerApplication, yearHint: pageYear)
            if start == nil && end == nil { (start, end) = extractRangeAfterLabel(roundContext, [name], yearHint: pageYear) }
            if start == nil && end == nil { (start, end) = extractRangeAfterLabel(roundContext, applicationLabels, yearHint: pageYear) }
            if start != nil && end == nil && acceptingNowRE.search(roundContext) != nil {
                (start, end) = (nil, start)
            }
            var resultsDate = extractFirstDate(roundContext, resultsLabels, yearHint: pageYear)
            var generalSaleDate = extractFirstDateAfterLabel(context, ["一般発売", "一般前売"], yearHint: pageYear)
            generalSaleDate = generalSaleDate ?? extractLastDateBeforeLabel(context, ["一般発売", "一般前売", "発売開始"], yearHint: pageYear)
            generalSaleDate = generalSaleDate ?? extractFirstDate(context, ["発売日"], yearHint: pageYear)
            let (paymentStart, paymentEnd) = extractRangeAfterLabel(roundContext, paymentRangeOnly, yearHint: pageYear)
            var paymentDeadline = paymentEnd ?? paymentStart ?? extractFirstDate(roundContext, deadlineLabels, yearHint: pageYear)
            let (tradeStart, tradeEnd) = extractRangeAfterLabel(roundContext, tradeRangeLabels, yearHint: pageYear)
            if ["会員先行予約", "先行予約"].contains(where: { name.pyContains($0) }) {
                start = extractLastDateBeforeLabel(context, ["会員先行予約", "先行予約"], yearHint: pageYear) ?? start
            }
            start = start ?? extractLastDateBeforeLabel(context, ["会員先行予約", "先行予約", "先着先行"], yearHint: pageYear)
            start = start ?? extractFirstDateAfterLabel(context, ["先行先着販売", "先着先行"], yearHint: pageYear)
            resultsDate = resultsDate ?? extractFirstDate(roundContext, resultsLabels, yearHint: pageYear)
            generalSaleDate = generalSaleDate ?? extractFirstDateAfterLabel(context, ["一般発売", "発売開始"], yearHint: pageYear)
            paymentDeadline = paymentDeadline ?? extractFirstDate(roundContext, deadlineLabels, yearHint: pageYear)
            let anyDate = [start, end, resultsDate, generalSaleDate, paymentDeadline, tradeStart, tradeEnd].contains { $0 != nil }
            if !anyDate { continue }
            if ["抽選", "エントリー"].contains(where: { name.pyContains($0) })
                && ![start, end, resultsDate, paymentDeadline, tradeStart, tradeEnd].contains(where: { $0 != nil }) {
                continue
            }
            let isGeneral = name.pyContains("一般発売") || name.pyContains("一般前売")
            var membershipRounds: [EngineRound] = []
            if isGeneral {
                (start, end) = (nil, nil)
            } else {
                membershipRounds = membershipRoundsFromContext(
                    roundContext, baseName: name, source: EngineURL.sourceName(page.url), url: page.url,
                    resultsDate: resultsDate, generalSaleDate: generalSaleDate, paymentDeadline: paymentDeadline,
                    paymentStartAt: paymentStart, paymentEndAt: paymentEnd, tradeStartAt: tradeStart, tradeEndAt: tradeEnd,
                    yearHint: pageYear
                )
            }
            if !membershipRounds.isEmpty {
                for ticket in membershipRounds {
                    store(ticket, RoundKey(ticket.name, ticket.lotteryStart, ticket.lotteryEnd))
                }
                continue
            }
            let ticket = EngineRound(
                source: EngineURL.sourceName(page.url), url: page.url, name: name, lotteryStart: start, lotteryEnd: end,
                resultsDate: resultsDate, generalSaleDate: generalSaleDate, paymentDeadline: paymentDeadline,
                evidence: roundContext.pyPrefix(260), paymentStartAt: paymentStart, paymentEndAt: paymentEnd,
                tradeStartAt: tradeStart, tradeEndAt: tradeEnd
            )
            var key = RoundKey(name, start, end)
            if isGeneral, let generalSaleDate { key = RoundKey(name, generalSaleDate, nil) }
            store(ticket, key)
        }
        rounds = removeContainedNameShadows(rounds)
        let applicationRounds = rounds.filter { $0.lotteryStart != nil || $0.lotteryEnd != nil }
        if applicationRounds.count == 1, let target = applicationRounds.first, let index = rounds.firstIndex(of: target) {
            var enriched = target
            enriched.resultsDate = target.resultsDate ?? extractFirstDate(page.text, resultsLabels, yearHint: pageYear)
            enriched.paymentDeadline = target.paymentDeadline ?? extractFirstDate(page.text, providerPayment, yearHint: pageYear)
            rounds[index] = enriched
        }
        let existingTradeWindows = rounds.map { [$0.tradeStartAt, $0.tradeEndAt] }
        rounds += extractStandaloneTradeRounds(page, yearHint: pageYear).filter {
            !existingTradeWindows.contains([$0.tradeStartAt, $0.tradeEndAt])
        }
        return rounds
    }

    struct RoundKey: Hashable {
        let name: String
        let start: String?
        let end: String?
        init(_ name: String, _ start: String?, _ end: String?) {
            self.name = name
            self.start = start
            self.end = end
        }
    }

    static func ticketYearHint(_ ticket: EngineRound) -> Int? {
        let known = [ticket.lotteryStart, ticket.lotteryEnd, ticket.resultsDate, ticket.generalSaleDate, ticket.paymentStartAt,
                     ticket.paymentEndAt].lazy.compactMap { SimpleDate.parseISO($0) }.first
        return dominantYear(ticket.evidence) ?? known?.year
    }

    static func adaptTicketRounds(_ page: EnginePage, platform: String) -> [EngineRound] {
        let rounds = extractTicketRounds(page).map { ticket -> EngineRound in
            var adapted = ticket
            adapted.source = platform
            adapted.platform = platform
            adapted.confidence = EngineURL.platformConfidence(platform)
            return normalizeTicketRound(adapted)
        }
        return dedupeTicketRounds(rounds)
    }

    static func extractTicketRoundsForPage(_ page: EnginePage) -> [EngineRound] {
        let platform = EngineURL.sourceName(page.url)
        if Engine.ticketPlatformNames.contains(platform) { return adaptTicketRounds(page, platform: platform) }
        return dedupeTicketRounds(extractTicketRounds(page))
    }

    // MARK: - Performance-window clean-up

    static let performancePeriodCutLabels = ["受付", "申込", "抽選", "先行", "発売", "販売", "入金", "支払", "エントリー"]
    private static let evidenceDateToken = #"(?:20\d{2}年\s*\d{1,2}月\s*\d{1,2}日|20\d{2}[./-]\d{1,2}[./-]\d{1,2}|\d{1,2}月\s*\d{1,2}日)(?:\s*[(（][^()（）]{1,5}[)）])?"#
    static let evidenceRangeRE = PyRegex(evidenceDateToken + #"(?:[^0-9]{0,14})?[〜～~–—](?:[^0-9]{0,14})?"# + evidenceDateToken)
    static let prefectureLocationRE = PyRegex(#"[（(]\s*(?:北海道|東京都|大阪府|京都府|.{2,3}県)\s*[）)]"#)
    static let venueLocationRE = PyRegex(#"(?:劇場|ホール|アリーナ|ドーム|会館|スタジアム|シアター|THEATER|ARENA|HALL|ＴＨＥＡＴＥＲ|ＡＲＥＮＡ|ＨＡＬＬ)"#, ignoreCase: true)
    static let applicationWindowSignals = ["受付期間", "申込期間", "申込み期間", "申込受付期間", "抽選申込期間", "抽選受付期間", "エントリー期間", "受付開始", "申込開始"]

    struct Period: Hashable {
        let start: String
        let end: String
    }

    static func performancePeriods(_ eventDates: [String]) -> Set<Period> {
        var periods = Set<Period>()
        for text in eventDates {
            let cut = performancePeriodCutLabels.filter { text.pyContains($0) }.map { text.pyFind($0) }.min() ?? text.u16Count
            let (start, end) = extractRange(text.slice(0, cut))
            if let start, let end { periods.insert(Period(start: start, end: end)) }
        }
        return periods
    }

    static func evidenceRangePeriods(_ evidence: String) -> Set<Period> {
        var periods = Set<Period>()
        for found in evidenceRangeRE.finditer(evidence) {
            let (start, end) = extractRange(found.group(0))
            if let start, let end { periods.insert(Period(start: start, end: end)) }
        }
        return periods
    }

    static func looksLikePerformanceListing(_ evidence: String) -> Bool {
        let hasLocation = prefectureLocationRE.search(evidence) != nil || venueLocationRE.search(evidence) != nil
        return hasLocation && !applicationWindowSignals.contains { evidence.pyContains($0) }
    }

    private static func period(of match: PyMatch) -> Period? {
        let (start, end) = extractRange(match.group(0))
        guard let start, let end else { return nil }
        return Period(start: start, end: end)
    }

    static func dateOccursOutsideRanges(_ date: String, _ evidence: String, _ ranges: Set<Period>) -> Bool {
        let withoutRanges = evidenceRangeRE.sub(evidence) { found in
            if let period = period(of: found), ranges.contains(period) { return " " }
            return found.group(0)
        }
        return Engine.dateRE.finditer(withoutRanges).contains { normalizedISODate($0.group(0)) == date }
    }

    static func clearPerformanceWindowRounds(_ rounds: [EngineRound], eventDates: [String]) -> [EngineRound] {
        let periods = performancePeriods(eventDates)
        return rounds.map { original in
            var ticket = original
            let allEvidencePeriods = evidenceRangePeriods(ticket.evidence)
            var evidencePeriods = allEvidencePeriods.intersection(periods)
            if looksLikePerformanceListing(ticket.evidence) { evidencePeriods.formUnion(allEvidencePeriods) }
            let performanceDates = Set(periods.union(evidencePeriods).flatMap { [$0.start, $0.end] })
            func pair(_ start: String?, _ end: String?) -> Period? {
                guard let start, let end else { return nil }
                return Period(start: start, end: end)
            }
            let lotteryPeriod = pair(ticket.lotteryStart, ticket.lotteryEnd)
            let applicationPeriod = pair(ticket.applicationStartAt, ticket.applicationEndAt)
            let lotteryMatchesRun = lotteryPeriod.map { evidencePeriods.contains($0) || periods.contains($0) } ?? false
            let applicationMatchesRun = applicationPeriod.map { evidencePeriods.contains($0) || periods.contains($0) } ?? false
            let evidenceMatchesRun = !evidencePeriods.isEmpty
            let applicationDates = [ticket.lotteryStart, ticket.lotteryEnd, ticket.applicationStartAt, ticket.applicationEndAt]
                .compactMap { $0 }.filter { !$0.isEmpty }
            let isolatedBoundary = applicationDates.count == 1
                && performanceDates.contains(applicationDates[0])
                && looksLikePerformanceListing(ticket.evidence)
            let saleMatchesRun = evidenceMatchesRun
                && ticket.generalSaleDate.map { performanceDates.contains($0) } == true
                && !dateOccursOutsideRanges(ticket.generalSaleDate!, ticket.evidence, evidencePeriods)
            guard lotteryMatchesRun || applicationMatchesRun || evidenceMatchesRun || isolatedBoundary else { return ticket }
            var evidence = EngineText.clean(evidenceRangeRE.sub(ticket.evidence) { found in
                if let period = period(of: found), evidencePeriods.contains(period) { return " " }
                return found.group(0)
            })
            let rejected = Set(
                [ticket.lotteryStart, ticket.lotteryEnd, ticket.applicationStartAt, ticket.applicationEndAt]
                    .compactMap { $0 }
                    .filter { !$0.isEmpty && performanceDates.contains($0) && (lotteryMatchesRun || applicationMatchesRun || isolatedBoundary) }
            )
            if !rejected.isEmpty {
                evidence = EngineText.clean(Engine.dateRE.sub(evidence) { found in
                    if let normalized = normalizedISODate(found.group(0)), rejected.contains(normalized) { return " " }
                    return found.group(0)
                })
            }
            if lotteryMatchesRun || isolatedBoundary {
                ticket.lotteryStart = nil
                ticket.lotteryEnd = nil
            }
            if applicationMatchesRun || isolatedBoundary {
                ticket.applicationStartAt = nil
                ticket.applicationEndAt = nil
            }
            if saleMatchesRun { ticket.generalSaleDate = nil }
            ticket.evidence = evidence
            return ticket
        }
    }

    // MARK: - Artist tour dates

    static let jpPrefectures = [
        "北海道", "青森", "岩手", "宮城", "秋田", "山形", "福島", "茨城", "栃木", "群馬", "埼玉", "千葉", "東京", "神奈川", "新潟", "富山", "石川",
        "福井", "山梨", "長野", "岐阜", "静岡", "愛知", "三重", "滋賀", "京都", "大阪", "兵庫", "奈良", "和歌山", "鳥取", "島根", "岡山", "広島",
        "山口", "徳島", "香川", "愛媛", "高知", "福岡", "佐賀", "長崎", "熊本", "大分", "宮崎", "鹿児島", "沖縄",
    ]
    static let venueSuffixHints = [
        "アリーナ", "ホール", "ドーム", "スタジアム", "スタジオ", "劇場", "会館", "公会堂", "体育館", "メッセ", "フォーラム", "ガーデン", "センター",
        "Zepp", "国際展示場", "サンプラザ", "ベイホール", "プラザ", "ピット", "ラウンジ",
    ]
    static let scheduleLinkHints = [
        "live", "tour", "schedule", "concert", "event", "公演", "ライブ", "ツアー", "スケジュール", "コンサート", "live-information", "liveinfo",
    ]
    private static let venueSuffixRE = venueSuffixHints.map(PyRegex.escape).joined(separator: "|")
    private static let prefectureRE = jpPrefectures.map(PyRegex.escape).joined(separator: "|")
    private static let titleLocationRE = PyRegex(#"\b(?:AT|IN)\s+(?P<loc>[A-Z][A-Za-z'’.]+(?:\s+(?:&\s+)?[A-Z][A-Za-z'’.]+){0,3})"#)

    static func tourVenueFromWindow(_ raw: String) -> String {
        let window = EngineText.clean(raw)
        if let found = PyRegex("(?:\(prefectureRE))\\s*[・:：]?\\s*[^\\s、,，。]{0,24}?(?:\(venueSuffixRE))").search(window) {
            return EngineText.clean(found.group(0))
        }
        if let found = PyRegex("[^\\s、,，。]{1,24}?(?:\(venueSuffixRE))").search(window) {
            return EngineText.clean(found.group(0))
        }
        if let found = titleLocationRE.search(window) {
            return EngineText.clean(found.group("loc"))
        }
        return PyRegex("(?:\(prefectureRE))").search(window)?.group(0) ?? ""
    }

    private static let dayMarkerRE = PyRegex(#"^[\[\(（][^\]\)）]{1,12}[\]\)）]\s*"#)
    private static let endedPrefixRE = PyRegex(#"^[\[【]?\s*終了\s*[\]】]?\s*"#)

    struct TourEntry: Equatable {
        var date: String
        var dateText: String
        var title: String
        var venue: String
        var ended: Bool
    }

    static func extractTourDates(_ page: EnginePage) -> [TourEntry] {
        let text = page.text
        let pageYear = dominantYear(text)
        let matches = Engine.dateRE.finditer(text).filter { normalizedISODate($0.group(0), yearHint: pageYear) != nil }
        var entries: [TourEntry] = []
        var seen = Set<[String]>()
        let length = text.u16Count
        for (index, found) in matches.enumerated() {
            let isoDate = normalizedISODate(found.group(0), yearHint: pageYear)!
            let boundary = index + 1 < matches.count ? matches[index + 1].start : min(length, found.end + 80)
            var chunk = EngineText.clean(text.slice(found.end, boundary))
            chunk = dayMarkerRE.sub(chunk, with: "")
            let ended = endedPrefixRE.match(chunk) != nil || chunk.hasPrefix("終了")
            chunk = endedPrefixRE.sub(chunk, with: "")
            let title = chunk.pyPrefix(60).pyStrip(" 　・-—:：")
            if title.isEmpty { continue }
            if !seen.insert([isoDate, title]).inserted { continue }
            entries.append(TourEntry(
                date: isoDate, dateText: EngineText.clean(found.group(0)), title: title,
                venue: tourVenueFromWindow(chunk), ended: ended
            ))
        }
        return entries
    }

    // MARK: - Rules and prices

    static func splitEventNotes(_ text: String) -> [String] {
        let normalized = EngineText.clean(text)
        return PyRegex(#"(?=※)|[。\n\r]+"#).split(normalized)
            .map { $0.pyStrip(" ・:：。") }
            .filter { !$0.isEmpty }
    }

    static func sanitizeTicketNote(_ raw: String) -> String {
        var value = PyRegex(#"https?://\S+"#).sub(raw, with: " ")
        value = PyRegex(#"(?<!:)//\S+"#).sub(value, with: " ")
        value = PyRegex(#"(?:^|\s)(?:同意|注意)$"#).sub(value, with: " ")
        return EngineText.clean(value).pyStrip(" ・:：。")
    }

    static func extractTicketRuleItems(_ text: String, limit: Int = 6) -> [String] {
        let hints = ["未就学", "入場", "有償譲渡", "転売", "車椅子", "身分証", "本人確認", "禁止", "注意", "同意"]
        var items: [String] = []
        var seen = Set<String>()
        for rawNote in splitEventNotes(text) {
            let note = sanitizeTicketNote(rawNote)
            if note.isEmpty || ["同意", "注意", "禁止", "入場"].contains(note) { continue }
            if note.pyContains("重要なお知らせ") || note.pyContains("＞＞") || note.pyContains(">>") || note.pyContains("クッキー")
                || note.lowercased().pyContains("cookie") {
                continue
            }
            if !items.isEmpty && note.pyStartsWith(["なお、", "なお "]) {
                if items[items.count - 1].pyContains(note) { continue }
                let merged = "\(items[items.count - 1]) \(note)"
                items[items.count - 1] = merged
                seen.insert(merged)
                continue
            }
            if items.contains(where: { $0.pyContains(note) || note.pyContains($0) }) { continue }
            if hints.contains(where: { note.pyContains($0) }) && !seen.contains(note) {
                items.append(note)
                seen.insert(note)
            }
            if items.count >= limit { break }
        }
        return items
    }

    private static let yenRE = PyRegex(#"\d[\d,]*\s*円"#)

    static func extractTicketPriceItems(_ text: String, limit: Int = 6) -> [String] {
        var items: [String] = []
        var seen = Set<String>()
        let normalized = EngineText.clean(text)
        let tierMatches = PyRegex(#"(?:チケット\s*)?(S席|A席|Yシート(?:（[^）]+）)?|U-25(?:（[^）]+）)?)[：:]"#).finditer(normalized)
        let normalizedNS = normalized as NSString
        for (index, found) in tierMatches.enumerated() {
            let start = found.result.range(at: 1).location
            let end = index + 1 < tierMatches.count ? tierMatches[index + 1].result.range(at: 1).location : normalizedNS.length
            var note = normalized.slice(start, end)
            note = (PyRegex(#"(?=＊＝|※|チケット販売|Tickets|News|Tour|Cast)"#).split(note).first ?? note).pyStrip(" ・:：。＊*")
            if !note.isEmpty && yenRE.search(note) != nil && seen.insert(note).inserted { items.append(note) }
            if items.count >= limit { return items }
        }
        if !items.isEmpty { return items }
        let pricePattern = PyRegex(#"(?:チケット\s*)?(?:S席|A席|Yシート|U-25)[^。※\n\r]{0,260}?\d[\d,]*\s*円[^。※\n\r]{0,260}"#)
        for found in pricePattern.finditer(normalized) {
            let note = found.group(0).pyStrip(" ・:：。")
            if !note.isEmpty && seen.insert(note).inserted { items.append(note) }
            if items.count >= limit { return items }
        }
        if !items.isEmpty { return items }
        for rawNote in splitEventNotes(text) {
            guard yenRE.search(rawNote) != nil else { continue }
            let note = PyRegex(#"^.*?(?=(?:チケット|料金|S席|A席|Yシート|U-25))"#).sub(rawNote, with: "")
                .trimmingCharacters(in: .whitespacesAndNewlines)
            if !note.isEmpty && seen.insert(note).inserted { items.append(note) }
            if items.count >= limit { break }
        }
        return items
    }

    // MARK: - Status and normalization

    static func computeTicketStatus(_ ticket: EngineRound, today: SimpleDate? = nil) -> String {
        let today = today ?? EngineClock.today
        let applicationStart = SimpleDate.parseISO(nonEmpty(ticket.applicationStartAt) ?? ticket.lotteryStart)
        let applicationEnd = SimpleDate.parseISO(nonEmpty(ticket.applicationEndAt) ?? ticket.lotteryEnd)
        let resultsDate = SimpleDate.parseISO(ticket.resultsDate)
        let paymentEnd = SimpleDate.parseISO(nonEmpty(ticket.paymentEndAt) ?? ticket.paymentDeadline)
        let generalSale = SimpleDate.parseISO(ticket.generalSaleDate)
        let tradeStart = SimpleDate.parseISO(ticket.tradeStartAt)
        let tradeEnd = SimpleDate.parseISO(ticket.tradeEndAt)

        let isTradeRound = ticket.roundType == "trade" || RoundNaming.inferRoundType(ticket.name) == "trade"
        if isTradeRound {
            if let tradeEnd, today > tradeEnd { return "closed" }
            if let tradeEnd, (0...2).contains(today.days(until: tradeEnd)), tradeStart.map({ $0 <= today }) ?? true {
                return "trade_closing_soon"
            }
            if let tradeStart, today < tradeStart { return "upcoming" }
            if tradeStart != nil, tradeEnd.map({ today <= $0 }) ?? true { return "trade_open" }
            if let tradeEnd, today <= tradeEnd { return "trade_open" }
        }
        if resultsDate == today { return "results_today" }
        if let paymentEnd, (0...1).contains(today.days(until: paymentEnd)) { return "payment_due" }
        if let generalSale, (0...2).contains(today.days(until: generalSale)) { return "general_sale_soon" }
        if let generalSale, today > generalSale { return "closed" }
        if let applicationStart, let applicationEnd, applicationStart <= today, today <= applicationEnd {
            return today.days(until: applicationEnd) <= 2 ? "closing_soon" : "open"
        }
        if let applicationStart, today < applicationStart { return "upcoming" }
        if let applicationEnd, today > applicationEnd { return "closed" }
        return "unknown"
    }

    static func normalizeTicketRound(_ ticket: EngineRound, today: SimpleDate? = nil) -> EngineRound {
        let platform = nonEmpty(ticket.platform) ?? nonEmpty(ticket.source) ?? EngineURL.sourceName(ticket.url)
        var applicationStart = nonEmpty(ticket.applicationStartAt) ?? nonEmpty(ticket.lotteryStart)
        var applicationEnd = nonEmpty(ticket.applicationEndAt) ?? nonEmpty(ticket.lotteryEnd)
        if !ticket.evidence.isEmpty && (applicationStart == nil || applicationEnd == nil) {
            let (evidenceStart, evidenceEnd) = extractRangeAfterLabel(
                ticket.evidence, advanceRangeLabels, yearHint: dominantYear(ticket.evidence)
            )
            applicationStart = applicationStart ?? evidenceStart
            applicationEnd = applicationEnd ?? evidenceEnd
        }
        if ticket.name.pyContains("一般発売") || ticket.name.pyContains("一般前売") {
            applicationStart = nil
            applicationEnd = nil
        }
        var normalized = ticket
        normalized.roundNumber = ticket.roundNumber ?? RoundNaming.parseRoundNumber(ticket.name)
        normalized.platform = platform
        normalized.applicationStartAt = applicationStart
        normalized.applicationEndAt = applicationEnd
        normalized.paymentEndAt = nonEmpty(ticket.paymentEndAt) ?? ticket.paymentDeadline
        normalized.confidence = ticket.confidence != 0 ? ticket.confidence : EngineURL.platformConfidence(platform)
        normalized.roundType = ticket.roundType != "unknown" ? ticket.roundType : RoundNaming.inferRoundType(ticket.name)
        normalized.membershipRequired = ticket.membershipRequired != "unknown"
            ? ticket.membershipRequired
            : RoundNaming.inferMembershipRequired(ticket.name, evidence: ticket.evidence)
        normalized.status = computeTicketStatus(normalized, today: today)
        return normalized
    }

    /// Python `a or b` for optional strings: empty counts as missing.
    static func nonEmpty(_ value: String?) -> String? {
        guard let value, !value.isEmpty else { return nil }
        return value
    }

    static func ticketRoundLatestOrdinal(_ ticket: EngineRound) -> Int {
        let candidates = [
            nonEmpty(ticket.applicationStartAt) ?? ticket.lotteryStart,
            nonEmpty(ticket.applicationEndAt) ?? ticket.lotteryEnd,
            ticket.resultsDate,
            ticket.generalSaleDate,
            nonEmpty(ticket.paymentEndAt) ?? ticket.paymentDeadline,
            ticket.tradeStartAt,
            ticket.tradeEndAt,
        ]
        return candidates.compactMap { SimpleDate.parseISO($0) }.map(\.ordinal).max() ?? 0
    }

    static func dedupeTicketRounds(_ rounds: [EngineRound], today: SimpleDate? = nil) -> [EngineRound] {
        var deduped: [EngineRound] = []
        var seen = Set<[String?]>()
        for ticket in rounds {
            let normalized = normalizeTicketRound(ticket, today: today)
            let key: [String?] = [
                nonEmpty(normalized.platform) ?? normalized.source,
                normalized.url,
                RoundNaming.normalize(normalized.name),
                normalized.applicationStartAt,
                normalized.applicationEndAt,
                normalized.resultsDate,
                normalized.generalSaleDate,
                normalized.tradeStartAt,
                normalized.tradeEndAt,
            ]
            if seen.insert(key).inserted { deduped.append(normalized) }
        }
        // Python's sort is stable; Swift's isn't, so tie-break on position.
        return deduped.enumerated().sorted { lhs, rhs in
            let left = lhs.element, right = rhs.element
            let leftOrdinal = ticketRoundLatestOrdinal(left), rightOrdinal = ticketRoundLatestOrdinal(right)
            if leftOrdinal != rightOrdinal { return leftOrdinal > rightOrdinal }
            let leftPlatform = nonEmpty(left.platform) ?? left.source, rightPlatform = nonEmpty(right.platform) ?? right.source
            if leftPlatform != rightPlatform { return pyLess(leftPlatform, rightPlatform) }
            if left.name != right.name { return pyLess(left.name, right.name) }
            return lhs.offset < rhs.offset
        }.map(\.element)
    }
}

/// `urllib.parse.quote` / `quote_plus`.
enum PyQuote {
    static func quote(_ value: String, safe: String = "/") -> String {
        let unreserved = Set("ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789_.-~".utf8)
        let safeBytes = Set(safe.utf8)
        var out = ""
        for byte in value.utf8 {
            if unreserved.contains(byte) || safeBytes.contains(byte) {
                out.append(Character(Unicode.Scalar(byte)))
            } else {
                out += String(format: "%%%02X", byte)
            }
        }
        return out
    }

    static func quotePlus(_ value: String) -> String {
        guard value.contains(" ") else { return quote(value, safe: "") }
        return quote(value, safe: " ").replacingOccurrences(of: " ", with: "+")
    }
}
