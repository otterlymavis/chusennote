import XCTest
@testable import ChusennoteLocal

/// Replays inputs/outputs recorded from the Python engine while its test suite
/// ran (see golden_recorder.py), so the Swift port is checked against the real
/// implementation rather than against expectations written by hand.
final class EngineGoldenTests: XCTestCase {
    private static let cases: [String: [JSONValue]] = {
        let url = Bundle(for: EngineGoldenTests.self).url(forResource: "golden_cases", withExtension: "json")!
        let text = try! String(contentsOf: url, encoding: .utf8)
        guard case let .object(pairs)? = OrderedJSONParser.parse(text) else { fatalError("golden_cases.json did not parse") }
        var cases: [String: [JSONValue]] = [:]
        for (name, value) in pairs { cases[name] = value.arrayValue ?? [] }
        return cases
    }()

    override func tearDown() {
        EngineClock.override = nil
        super.tearDown()
    }

    /// Runs every recorded case of `function`; `check` returns nil on a match
    /// or a description of the difference.
    private func replay(_ function: String, file: StaticString = #filePath, line: UInt = #line,
                        _ check: (_ args: [JSONValue], _ kwargs: JSONValue, _ result: JSONValue) -> String?) {
        let cases = Self.cases[function] ?? []
        XCTAssertFalse(cases.isEmpty, "no golden cases for \(function)", file: file, line: line)
        var failures: [String] = []
        for (index, golden) in cases.enumerated() {
            EngineClock.override = SimpleDate.parseISO(golden["today"]?.stringValue)
            let args = golden["args"]?.arrayValue ?? []
            let kwargs = golden["kwargs"] ?? .object([])
            if let difference = check(args, kwargs, golden["result"] ?? .null) {
                failures.append("#\(index): \(difference)")
            }
        }
        EngineClock.override = nil
        if !failures.isEmpty {
            XCTFail("\(function): \(failures.count)/\(cases.count) cases differ\n" + failures.prefix(6).joined(separator: "\n"),
                    file: file, line: line)
        }
    }

    // MARK: Decoding recorded Python values

    static func string(_ value: JSONValue?) -> String? { value?.stringValue }

    static func strings(_ value: JSONValue?) -> [String] {
        (value?.arrayValue ?? []).compactMap(\.stringValue)
    }

    static func link(_ value: JSONValue) -> EngineLink {
        EngineLink(label: value["label"]?.stringValue ?? "", url: value["url"]?.stringValue ?? "")
    }

    static func page(_ value: JSONValue) -> EnginePage {
        EnginePage(
            url: value["url"]?.stringValue ?? "",
            title: value["title"]?.stringValue ?? "",
            text: value["text"]?.stringValue ?? "",
            links: (value["links"]?.arrayValue ?? []).map(link),
            structuredData: value["structured_data"]?.arrayValue ?? [],
            discoveryLinks: (value["discovery_links"]?.arrayValue ?? []).map(link)
        )
    }

    static func round(_ value: JSONValue) -> EngineRound {
        EngineRound(
            source: value["source"]?.stringValue ?? "",
            url: value["url"]?.stringValue ?? "",
            name: value["name"]?.stringValue ?? "",
            lotteryStart: value["lottery_start"]?.stringValue,
            lotteryEnd: value["lottery_end"]?.stringValue,
            resultsDate: value["results_date"]?.stringValue,
            generalSaleDate: value["general_sale_date"]?.stringValue,
            paymentDeadline: value["payment_deadline"]?.stringValue,
            evidence: value["evidence"]?.stringValue ?? "",
            roundNumber: value["round_number"]?.intValue,
            platform: value["platform"]?.stringValue,
            applicationStartAt: value["application_start_at"]?.stringValue,
            applicationEndAt: value["application_end_at"]?.stringValue,
            paymentStartAt: value["payment_start_at"]?.stringValue,
            paymentEndAt: value["payment_end_at"]?.stringValue,
            tradeStartAt: value["trade_start_at"]?.stringValue,
            tradeEndAt: value["trade_end_at"]?.stringValue,
            confidence: value["confidence"]?.intValue ?? 50,
            status: value["status"]?.stringValue ?? "unknown",
            roundType: value["round_type"]?.stringValue ?? "unknown",
            membershipRequired: value["membership_required"]?.stringValue ?? "unknown"
        )
    }

    static func date(_ value: JSONValue?) -> SimpleDate? {
        guard let value, value["__type"]?.stringValue == "date" else { return nil }
        return SimpleDate.parseISO(value["value"]?.stringValue)
    }

    /// Positional or keyword argument.
    static func arg(_ args: [JSONValue], _ kwargs: JSONValue, _ index: Int, _ name: String) -> JSONValue? {
        if index < args.count { return args[index] }
        return kwargs[name]
    }

    static func describe(_ round: EngineRound) -> String {
        "\(round.name) [\(round.platform ?? round.source)] app=\(round.applicationStartAt ?? "-")…\(round.applicationEndAt ?? "-") "
            + "lot=\(round.lotteryStart ?? "-")…\(round.lotteryEnd ?? "-") res=\(round.resultsDate ?? "-") "
            + "sale=\(round.generalSaleDate ?? "-") pay=\(round.paymentDeadline ?? "-")/\(round.paymentEndAt ?? "-") "
            + "trade=\(round.tradeStartAt ?? "-")…\(round.tradeEndAt ?? "-") status=\(round.status) type=\(round.roundType) "
            + "member=\(round.membershipRequired) conf=\(round.confidence) num=\(round.roundNumber.map(String.init) ?? "-")"
            + " ev=\(round.evidence.prefix(80))"
    }

    static func compareRounds(_ actual: [EngineRound], _ expected: JSONValue) -> String? {
        let expectedRounds = (expected.arrayValue ?? []).map(round)
        if actual == expectedRounds { return nil }
        if actual.count != expectedRounds.count {
            return "count \(actual.count) != \(expectedRounds.count)\n  got: \(actual.map(describe))\n  want: \(expectedRounds.map(describe))"
        }
        for (got, want) in zip(actual, expectedRounds) where got != want {
            return "\n  got:  \(describe(got))\n  want: \(describe(want))"
        }
        return nil
    }

    static func compareStrings(_ actual: [String], _ expected: JSONValue) -> String? {
        let want = strings(expected)
        return actual == want ? nil : "got \(actual) want \(want)"
    }

    // MARK: Parsing

    func testParsePage() {
        replay("parse_page") { args, _, result in
            let page = EngineHTML.parsePage(url: args[0].stringValue ?? "", html: args[1].stringValue ?? "")
            let want = Self.page(result)
            if page.title != want.title { return "title \(page.title.debugDescription) != \(want.title.debugDescription)" }
            if page.text != want.text { return "text\n  got:  \(page.text.prefix(300))\n  want: \(want.text.prefix(300))" }
            if page.links != want.links { return "links got \(page.links.prefix(5)) want \(want.links.prefix(5))" }
            if page.discoveryLinks != want.discoveryLinks { return "discovery got \(page.discoveryLinks) want \(want.discoveryLinks)" }
            if page.structuredData != want.structuredData {
                return "structured got \(page.structuredData.map(\.compactDump)) want \(want.structuredData.map(\.compactDump))"
            }
            return nil
        }
    }

    func testParseDiscoveryDocument() {
        replay("parse_discovery_document") { args, kwargs, result in
            let limit = Self.arg(args, kwargs, 2, "limit")?.intValue ?? 1000
            let (pages, manifests) = EngineHTML.parseDiscoveryDocument(
                baseURL: args[0].stringValue ?? "", xml: args[1].stringValue ?? "", limit: limit
            )
            let parts = result.arrayValue ?? []
            let wantPages = (parts.first?.arrayValue ?? []).map(Self.link)
            let wantManifests = Self.strings(parts.count > 1 ? parts[1] : nil)
            return pages == wantPages && manifests == wantManifests ? nil : "got \(pages) \(manifests) want \(wantPages) \(wantManifests)"
        }
    }

    // MARK: Text extraction

    func testExtractEventDates() {
        replay("extract_event_dates") { args, _, result in Self.compareStrings(Extract.extractEventDates(args[0].stringValue ?? ""), result) }
    }

    func testExtractVenues() {
        replay("extract_venues") { args, _, result in Self.compareStrings(Extract.extractVenues(args[0].stringValue ?? ""), result) }
    }

    func testExtractOrganizers() {
        replay("extract_organizers") { args, _, result in Self.compareStrings(Extract.extractOrganizers(args[0].stringValue ?? ""), result) }
    }

    func testExtractLineup() {
        replay("extract_lineup") { args, _, result in Self.compareStrings(Extract.extractLineup(args[0].stringValue ?? ""), result) }
    }

    func testExtractTicketRuleItems() {
        replay("extract_ticket_rule_items") { args, kwargs, result in
            let limit = Self.arg(args, kwargs, 1, "limit")?.intValue ?? 6
            return Self.compareStrings(Extract.extractTicketRuleItems(args[0].stringValue ?? "", limit: limit), result)
        }
    }

    func testExtractTicketPriceItems() {
        replay("extract_ticket_price_items") { args, kwargs, result in
            let limit = Self.arg(args, kwargs, 1, "limit")?.intValue ?? 6
            return Self.compareStrings(Extract.extractTicketPriceItems(args[0].stringValue ?? "", limit: limit), result)
        }
    }

    func testExtractTicketLinks() {
        replay("extract_ticket_links") { args, _, result in
            let got = Extract.extractTicketLinks(Self.page(args[0]))
            let want = (result.arrayValue ?? []).map(Self.link)
            return got == want ? nil : "got \(got) want \(want)"
        }
    }

    func testTourVenueFromWindow() {
        replay("tour_venue_from_window") { args, _, result in
            let got = Extract.tourVenueFromWindow(args[0].stringValue ?? "")
            return got == result.stringValue ? nil : "got \(got) want \(result.stringValue ?? "nil")"
        }
    }

    func testExtractTourDates() {
        replay("extract_tour_dates") { args, _, result in
            let got = Extract.extractTourDates(Self.page(args[0]))
            let want = (result.arrayValue ?? []).map {
                Extract.TourEntry(
                    date: $0["date"]?.stringValue ?? "", dateText: $0["date_text"]?.stringValue ?? "",
                    title: $0["title"]?.stringValue ?? "", venue: $0["venue"]?.stringValue ?? "",
                    ended: ($0["ended"]?.stringValue ?? "") == "1"
                )
            }
            return got == want ? nil : "got \(got) want \(want)"
        }
    }

    // MARK: Event info and rounds

    func testBuildEventInfo() {
        replay("build_event_info") { args, _, result in
            let info = Extract.buildEventInfo(args[0].stringValue ?? "", (args[1].arrayValue ?? []).map(Self.page))
            var differences: [String] = []
            func check(_ name: String, _ got: [String], _ key: String) {
                let want = Self.strings(result[key])
                if got != want { differences.append("\(name) got \(got) want \(want)") }
            }
            if info.officialPage != result["official_page"]?.stringValue { differences.append("official_page") }
            if info.title != result["title"]?.stringValue { differences.append("title \(info.title ?? "nil") != \(result["title"]?.stringValue ?? "nil")") }
            if info.summary != result["summary"]?.stringValue { differences.append("summary \(info.summary ?? "nil") != \(result["summary"]?.stringValue ?? "nil")") }
            check("dates", info.eventDates, "event_dates")
            check("venues", info.venues, "venues")
            check("rules", info.ticketRules, "ticket_rules")
            check("prices", info.ticketPrices, "ticket_prices")
            check("organizers", info.organizers, "organizers")
            check("lineup", info.lineup, "lineup")
            let wantLinks = (result["ticket_links"]?.arrayValue ?? []).map(Self.link)
            if info.ticketLinks != wantLinks { differences.append("links got \(info.ticketLinks) want \(wantLinks)") }
            return differences.isEmpty ? nil : differences.joined(separator: "; ")
        }
    }

    func testExtractTicketRounds() {
        replay("extract_ticket_rounds") { args, _, result in
            Self.compareRounds(Extract.extractTicketRounds(Self.page(args[0])), result)
        }
    }

    func testExtractTicketRoundsForPage() {
        replay("extract_ticket_rounds_for_page") { args, _, result in
            Self.compareRounds(Extract.extractTicketRoundsForPage(Self.page(args[0])), result)
        }
    }

    func testClearPerformanceWindowRounds() {
        replay("clear_performance_window_rounds") { args, kwargs, result in
            let rounds = (args[0].arrayValue ?? []).map(Self.round)
            let dates = Self.strings(Self.arg(args, kwargs, 1, "event_dates"))
            return Self.compareRounds(Extract.clearPerformanceWindowRounds(rounds, eventDates: dates), result)
        }
    }

    func testDedupeTicketRounds() {
        replay("dedupe_ticket_rounds") { args, kwargs, result in
            let rounds = (args[0].arrayValue ?? []).map(Self.round)
            let today = Self.date(Self.arg(args, kwargs, 1, "today"))
            return Self.compareRounds(Extract.dedupeTicketRounds(rounds, today: today), result)
        }
    }

    func testNormalizeTicketRound() {
        replay("normalize_ticket_round") { args, kwargs, result in
            let today = Self.date(Self.arg(args, kwargs, 1, "today"))
            return Self.compareRounds([Extract.normalizeTicketRound(Self.round(args[0]), today: today)], .array([result]))
        }
    }

    func testComputeTicketStatus() {
        replay("compute_ticket_status") { args, kwargs, result in
            let today = Self.date(Self.arg(args, kwargs, 1, "today"))
            let got = Extract.computeTicketStatus(Self.round(args[0]), today: today)
            return got == result.stringValue ? nil : "got \(got) want \(result.stringValue ?? "nil") for \(Self.describe(Self.round(args[0])))"
        }
    }

    func testNormalizeDate() {
        replay("normalize_date") { args, kwargs, result in
            let hint = Self.arg(args, kwargs, 1, "year_hint")?.intValue
            let got = Extract.normalizeDate(args[0].stringValue ?? "", yearHint: hint)
            return got == result.stringValue ? nil : "\(args[0].stringValue ?? "") got \(got) want \(result.stringValue ?? "nil")"
        }
    }

    // MARK: Search

    static func searchResult(_ value: JSONValue) -> EngineSearchResult {
        EngineSearchResult(
            title: value["title"]?.stringValue ?? "", url: value["url"]?.stringValue ?? "",
            snippet: value["snippet"]?.stringValue ?? ""
        )
    }

    func testDecodeBingURL() {
        replay("decode_bing_url") { args, _, result in
            let got = EngineSearch.decodeBingURL(args[0].stringValue ?? "")
            return got == result.stringValue ? nil : "got \(got) want \(result.stringValue ?? "nil")"
        }
    }

    func testKeywordOverlap() {
        replay("keyword_overlap") { args, _, result in
            let got = EngineSearch.keywordOverlap(args[0].stringValue ?? "", args[1].stringValue ?? "")
            return abs(got - (result.doubleValue ?? .nan)) < 1e-9 ? nil : "\(args[0].pyRepr) got \(got) want \(result.pyRepr)"
        }
    }

    func testKeywordMatchesText() {
        replay("keyword_matches_text") { args, _, result in
            let got = EngineSearch.keywordMatchesText(args[0].stringValue ?? "", args[1].stringValue ?? "")
            return got == result.boolValue ? nil : "\(args[0].pyRepr) in \(String((args[1].stringValue ?? "").prefix(80))) got \(got)"
        }
    }

    func testOfficialScore() {
        replay("official_score") { args, _, result in
            let got = EngineSearch.officialScore(Self.searchResult(args[0]), keyword: args[1].stringValue ?? "")
            return abs(got - (result.doubleValue ?? .nan)) < 1e-9 ? nil : "\(args[0].compactDump) got \(got) want \(result.pyRepr)"
        }
    }

    func testChooseOfficialResults() {
        replay("choose_official_results") { args, kwargs, result in
            let limit = Self.arg(args, kwargs, 2, "limit")?.intValue ?? 3
            let got = EngineSearch.chooseOfficialResults(
                (args[0].arrayValue ?? []).map(Self.searchResult), keyword: args[1].stringValue ?? "", limit: limit
            )
            let want = (result.arrayValue ?? []).map(Self.searchResult)
            return got == want ? nil : "got \(got.map(\.url)) want \(want.map(\.url))"
        }
    }

    func testPageMatchesKeyword() {
        replay("page_matches_keyword") { args, _, result in
            let got = EngineSearch.pageMatchesKeyword(args[0].stringValue ?? "", Self.page(args[1]))
            return got == result.boolValue ? nil : "got \(got)"
        }
    }

    // MARK: Small helpers

    func testIsPublicFetchURL() {
        replay("is_public_fetch_url") { args, _, result in
            let got = EngineURL.isPublicFetch(args[0].stringValue)
            return got == result.boolValue ? nil : "\(args[0].pyRepr) got \(got)"
        }
    }

    func testIsActionableTicketLink() {
        replay("is_actionable_ticket_link") { args, kwargs, result in
            let label = Self.arg(args, kwargs, 1, "label")?.stringValue ?? ""
            let got = EngineURL.isActionableTicketLink(args[0].stringValue ?? "", label: label)
            return got == result.boolValue ? nil : "\(args[0].stringValue ?? "") got \(got)"
        }
    }

    func testParseRoundNumber() {
        replay("parse_round_number") { args, _, result in
            let got = RoundNaming.parseRoundNumber(args[0].stringValue ?? "")
            return got == result.intValue ? nil : "\(args[0].stringValue ?? "") got \(String(describing: got))"
        }
    }

    func testStableHash() {
        replay("stable_hash") { args, _, result in
            let got = EngineText.stableHash(args[0].stringValue ?? "")
            return got == result.stringValue ? nil : "got \(got)"
        }
    }

    // MARK: Pia

    static func piaSale(_ value: JSONValue) -> PiaSale {
        PiaSale(
            title: value["title"]?.stringValue ?? "", url: value["url"]?.stringValue ?? "",
            status: value["status"]?.stringValue ?? "", period: value["period"]?.stringValue ?? "",
            startDate: value["start_date"]?.stringValue, endDate: value["end_date"]?.stringValue,
            venues: strings(value["venues"])
        )
    }

    static func piaEvent(_ value: JSONValue) -> PiaEvent {
        PiaEvent(
            title: value["title"]?.stringValue ?? "", url: value["url"]?.stringValue ?? "",
            sales: (value["sales"]?.arrayValue ?? []).map(piaSale)
        )
    }

    static func piaEvents(_ value: JSONValue?) -> [PiaEvent] { (value?.arrayValue ?? []).map(piaEvent) }

    func testParsePiaListings() {
        replay("parse_pia_listings") { args, _, result in
            let got = Pia.parseListings(args[0].stringValue ?? "")
            let want = Self.piaEvents(result)
            return got == want ? nil : "got \(got)\nwant \(want)"
        }
    }

    func testParsePiaVenues() {
        replay("parse_pia_venues") { args, _, result in
            let got = Pia.parseVenues(args[0].stringValue ?? "")
            return got == Self.strings(result) ? nil : "got \(got) want \(result.pyRepr)"
        }
    }

    func testPiaRoundName() {
        replay("pia_round_name") { args, _, result in
            let got = Pia.roundName(Self.piaSale(args[0]))
            return got == result.stringValue ? nil : "got \(got) want \(result.pyRepr)"
        }
    }

    func testPiaSaleRound() {
        replay("pia_sale_round") { args, _, result in
            let got = Pia.saleRound(Self.piaSale(args[0]))
            if result == .null { return got.map { "got \(Self.describe($0)) want None" } }
            return Self.compareRounds(got.map { [$0] } ?? [], .array([result]))
        }
    }

    func testPiaEventSummary() {
        replay("pia_event_summary") { args, _, result in
            let got = Pia.eventSummary(Self.piaEvent(args[0]))
            return got == result.stringValue ? nil : "got \(got) want \(result.pyRepr)"
        }
    }

    func testPiaMatchingEvents() {
        replay("pia_matching_events") { args, kwargs, result in
            let limit = Self.arg(args, kwargs, 2, "limit")?.intValue ?? Pia.maxEvents
            let strict = Self.arg(args, kwargs, 3, "strict")?.boolValue ?? false
            let got = Pia.matchingEvents(args[0].stringValue ?? "", Self.piaEvents(args[1]), limit: limit, strict: strict)
            let want = Self.piaEvents(result)
            return got == want ? nil : "got \(got.map(\.title)) want \(want.map(\.title))"
        }
    }

    func testPiaKeywordMatches() {
        replay("pia_keyword_matches") { args, _, result in
            let got = Pia.keywordMatches(args[0].stringValue ?? "", args[1].stringValue ?? "")
            return got == result.boolValue ? nil : "\(args[0].pyRepr) in \(args[1].pyRepr) got \(got)"
        }
    }

    static func codePairs(_ value: JSONValue) -> Set<[String]> {
        Set((value.arrayValue ?? []).compactMap { $0.arrayValue?.compactMap(\.stringValue) })
    }

    func testPiaEventCodes() {
        replay("pia_event_codes") { args, _, result in
            let got = Pia.eventCodes(args[0].stringValue ?? "")
            return got == Self.codePairs(result) ? nil : "\(args[0].pyRepr) got \(got) want \(result.pyRepr)"
        }
    }

    func testPiaListedCodes() {
        replay("pia_listed_codes") { args, _, result in
            let got = Pia.listedCodes(Self.piaEvent(args[0]))
            return got == Self.codePairs(result) ? nil : "got \(got) want \(result.pyRepr)"
        }
    }

    func testPlatformLabel() {
        replay("platform_label") { args, _, result in
            let got = ReadModels.platformLabel(args.first?.stringValue)
            return got == result.stringValue ? nil : "\(args.first?.pyRepr ?? "") got \(got) want \(result.pyRepr)"
        }
    }

    // MARK: CN Playguide

    static func cnEvent(_ value: JSONValue) -> CnEvent {
        CnEvent(
            title: value["title"]?.stringValue ?? "", url: value["url"]?.stringValue ?? "",
            status: value["status"]?.stringValue ?? "", state: value["state"]?.stringValue ?? "",
            dates: value["dates"]?.stringValue ?? "", venue: value["venue"]?.stringValue ?? ""
        )
    }

    static func cnEvents(_ value: JSONValue?) -> [CnEvent] { (value?.arrayValue ?? []).map(cnEvent) }

    func testParseCnListings() {
        replay("parse_cn_listings") { args, _, result in
            let got = CnPlayguide.parseListings(args[0].stringValue ?? "")
            return got == Self.cnEvents(result) ? nil : "got \(got)\nwant \(Self.cnEvents(result))"
        }
    }

    func testCnQuote() {
        replay("cn_quote") { args, _, result in
            let got = CnPlayguide.quote(args[0].stringValue ?? "")
            return got == result.stringValue ? nil : "\(args[0].pyRepr) got \(got) want \(result.pyRepr)"
        }
    }

    func testCnNextDate() {
        replay("cn_next_date") { args, kwargs, result in
            guard let today = Self.date(Self.arg(args, kwargs, 2, "today")) else { return "no today" }
            let got = CnPlayguide.nextDate(month: args[0].intValue ?? 0, day: args[1].intValue ?? 0, today: today)
            return got == result.stringValue ? nil : "got \(String(describing: got)) want \(result.pyRepr)"
        }
    }

    func testCnSaleRound() {
        replay("cn_sale_round") { args, kwargs, result in
            let got = CnPlayguide.saleRound(Self.cnEvent(args[0]), today: Self.date(Self.arg(args, kwargs, 1, "today")))
            if result == .null { return got.map { "got \(Self.describe($0)) want None" } }
            return Self.compareRounds(got.map { [$0] } ?? [], .array([result]))
        }
    }

    func testCnEventSummary() {
        replay("cn_event_summary") { args, _, result in
            let got = CnPlayguide.eventSummary(Self.cnEvent(args[0]))
            return got == result.stringValue ? nil : "got \(got) want \(result.pyRepr)"
        }
    }

    func testCnEventCode() {
        replay("cn_event_code") { args, _, result in
            let got = CnPlayguide.eventCode(args[0].stringValue ?? "")
            return got == result.stringValue ? nil : "\(args[0].pyRepr) got \(String(describing: got)) want \(result.pyRepr)"
        }
    }

    func testCnSaleDate() {
        replay("cn_sale_date") { args, kwargs, result in
            guard let today = Self.date(Self.arg(args, kwargs, 1, "today")) else { return "no today" }
            let got = CnPlayguide.saleDate(args[0].stringValue ?? "", today: today)
            return got == result.stringValue ? nil : "\(args[0].pyRepr) got \(String(describing: got)) want \(result.pyRepr)"
        }
    }

    func testCnPageRounds() {
        replay("cn_page_rounds") { args, kwargs, result in
            let got = CnPlayguide.pageRounds(
                args[0].stringValue ?? "", url: args[1].stringValue ?? "", today: Self.date(Self.arg(args, kwargs, 2, "today"))
            )
            if result == .null { return got.map { "got \($0.map(Self.describe)) want None" } }
            return Self.compareRounds(got ?? [], result)
        }
    }

    func testCnMatchingEvents() {
        replay("cn_matching_events") { args, kwargs, result in
            let limit = Self.arg(args, kwargs, 2, "limit")?.intValue ?? CnPlayguide.maxEvents
            let strict = Self.arg(args, kwargs, 3, "strict")?.boolValue ?? false
            let got = CnPlayguide.matchingEvents(args[0].stringValue ?? "", Self.cnEvents(args[1]), limit: limit, strict: strict)
            return got == Self.cnEvents(result) ? nil : "got \(got.map(\.title)) want \(Self.cnEvents(result).map(\.title))"
        }
    }

    func testPiaEventKey() {
        replay("pia_event_key") { args, _, result in
            let got = Pia.eventKey(args[0].stringValue ?? "")
            let want = result.arrayValue.map { $0.compactMap(\.stringValue) }
            return got == want ? nil : "got \(String(describing: got)) want \(result.pyRepr)"
        }
    }
}

extension JSONValue {
    var stringValue: String? {
        if case let .string(value) = self { return value }
        return nil
    }

    var intValue: Int? {
        switch self {
        case let .int(value): return value
        case let .double(value): return Int(value)
        default: return nil
        }
    }

    var doubleValue: Double? {
        switch self {
        case let .int(value): return Double(value)
        case let .double(value): return value
        default: return nil
        }
    }

    var boolValue: Bool? {
        if case let .bool(value) = self { return value }
        return nil
    }

}
