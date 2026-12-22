import XCTest
@testable import ChusennoteLocal

/// Golden replays for the store-side helpers, then the local backend end to
/// end against canned pages (no network).
final class LocalStoreGoldenTests: XCTestCase {
    private static let cases: [String: [JSONValue]] = {
        let url = Bundle(for: LocalStoreGoldenTests.self).url(forResource: "golden_cases", withExtension: "json")!
        let text = try! String(contentsOf: url, encoding: .utf8)
        guard case let .object(pairs)? = OrderedJSONParser.parse(text) else { fatalError("golden_cases.json did not parse") }
        var cases: [String: [JSONValue]] = [:]
        for (name, value) in pairs { cases[name] = value.arrayValue ?? [] }
        return cases
    }()

    private func replay(_ function: String, file: StaticString = #filePath, line: UInt = #line,
                        _ check: (_ args: [JSONValue], _ result: JSONValue) -> String?) {
        let cases = Self.cases[function] ?? []
        XCTAssertFalse(cases.isEmpty, "no golden cases for \(function)", file: file, line: line)
        var failures: [String] = []
        for (index, golden) in cases.enumerated() {
            EngineClock.override = SimpleDate.parseISO(golden["today"]?.stringValue)
            if let difference = check(golden["args"]?.arrayValue ?? [], golden["result"] ?? .null) {
                failures.append("#\(index): \(difference)")
            }
        }
        EngineClock.override = nil
        if !failures.isEmpty {
            XCTFail("\(function): \(failures.count)/\(cases.count) cases differ\n" + failures.prefix(6).joined(separator: "\n"), file: file, line: line)
        }
    }

    /// Decodes a recorded API dict into the app's model.
    private static func model<T: Decodable>(_ type: T.Type, _ value: JSONValue) -> T? {
        try? JSONDecoder().decode(T.self, from: Data(value.compactDump.utf8))
    }

    private static func alertDicts(_ value: JSONValue) -> [AlertDict] {
        (value.arrayValue ?? []).map { item in
            var dict: AlertDict = [:]
            for (key, value) in item.objectPairs ?? [] { dict[key] = value.stringValue ?? value.pyStr }
            return dict
        }
    }

    func testLifecycleAlertsForRound() {
        replay("lifecycle_alerts_for_round") { args, result in
            let got = LocalStore.lifecycleAlertsForRound(
                eventTitle: args[0].stringValue ?? "", ticket: EngineGoldenTests.round(args[1]),
                today: EngineGoldenTests.date(args[2])!
            )
            let want = Self.alertDicts(result)
            return got == want ? nil : "got \(got) want \(want)"
        }
    }

    func testTicketRoundKey() {
        replay("ticket_round_key") { args, result in
            let got = LocalStore.ticketRoundKey(EngineGoldenTests.round(args[0]))
            return got == result.stringValue ? nil : "got \(got)"
        }
    }

    func testVenueLabel() {
        replay("venue_label") { args, result in
            let venues = (args[0]["venues"]?.arrayValue ?? []).map { $0.stringValue ?? $0.pyStr }
            let got = ReadModels.venueLabel(venues: venues, title: args[0]["title"]?.stringValue)
            return got == result.stringValue ? nil : "got \(got) want \(result.stringValue ?? "nil")"
        }
    }

    func testRoundScheduleLabel() {
        replay("round_schedule_label") { args, result in
            let round = args[0]
            func field(_ name: String) -> String? { round[name].flatMap { $0 == .null ? nil : ($0.stringValue ?? $0.pyStr) } }
            let got = ReadModels.roundScheduleLabel(
                applicationStart: field("application_start_at"), applicationEnd: field("application_end_at"),
                results: field("results_date"), paymentEnd: field("payment_end_at"), generalSale: field("general_sale_date"),
                tradeStart: field("trade_start_at"), tradeEnd: field("trade_end_at")
            )
            return got == result.stringValue ? nil : "got \(got) want \(result.stringValue ?? "nil")"
        }
    }

    func testDetectRoundLocation() {
        replay("detect_round_location") { args, result in
            let got = ReadModels.detectRoundLocation(
                name: args[0]["name"]?.stringValue, evidence: args[0]["evidence"]?.stringValue,
                venues: (args[1].arrayValue ?? []).compactMap(\.stringValue)
            )
            return got == result.stringValue ? nil : "got \(got) want \(result.stringValue ?? "nil")"
        }
    }

    func testSubscriptionOccasions() {
        replay("subscription_occasions") { args, result in
            guard let event = Self.model(EventSummary.self, args[1]) else { return "event did not decode" }
            let subscription = args[0]
            let got = ReadModels.subscriptionOccasions(
                scope: subscription["scope"]?.stringValue ?? "", location: subscription["location"]?.stringValue ?? "",
                roundKey: subscription["round_key"]?.stringValue ?? "", event: event
            )
            let want = (result.arrayValue ?? []).map {
                ReadModels.Occasion(
                    eventId: $0["event_id"]?.intValue ?? 0, eventTitle: $0["event_title"]?.stringValue,
                    location: $0["location"]?.stringValue ?? "", label: $0["label"]?.stringValue ?? "",
                    field: $0["field"]?.stringValue ?? "", date: $0["date"]?.stringValue ?? "",
                    subject: $0["subject"]?.stringValue ?? "", url: $0["url"]?.stringValue ?? "", kind: $0["kind"]?.stringValue ?? ""
                )
            }
            return got == want ? nil : "got \(got) want \(want)"
        }
    }
}

/// Serves canned HTML by URL; anything else fails like an unreachable page.
private struct FakeNetwork: EngineNetwork {
    var pages: [String: String]

    func requestHTML(_ url: String, params: [(String, String)]) async throws -> String {
        guard params.isEmpty, let html = pages[url] else { throw EngineError("unreachable: \(url)") }
        return html
    }

    func requestJSON(_ url: String, headers: [String: String], jsonBody: JSONValue?) async throws -> JSONValue {
        throw EngineError("no JSON in tests")
    }
}

private actor RecordingReminders: ReminderScheduling {
    var scheduled: [ScheduledReminder] = []
    var delivered: [String] = []

    func replaceScheduled(with reminders: [ScheduledReminder]) async { scheduled = reminders }
    func deliverNow(title: String, body: String, identifier: String) async { delivered.append(title) }
}

final class LocalBackendTests: XCTestCase {
    private static let officialURL = "https://official.example/stage"
    private static let officialHTML = """
    <html><head><title>Example Musical 2027 | Official</title></head><body>
    <h1>Example Musical 2027</h1>
    <p>公演期間：2027年3月1日（月）～2027年3月20日（土）</p>
    <p>会場 東京 Example Theatre</p>
    <p>【オフィシャル先行】受付期間：2027年1月5日（火）12:00～2027年1月12日（火）23:59 抽選結果：2027年1月15日（金）</p>
    <p>一般発売 2027年2月1日（月）</p>
    <a href="https://t.pia.jp/pia/event/event.do?eventCd=123">チケットぴあ</a>
    </body></html>
    """

    private func makeBackend(
        today: SimpleDate, file: URL? = nil, reminders: RecordingReminders = RecordingReminders()
    ) -> (LocalBackend, RecordingReminders) {
        let network = FakeNetwork(pages: [Self.officialURL: Self.officialHTML])
        let backend = LocalBackend(
            fileURL: file, network: network, reminders: reminders,
            clock: { ("\(today.iso)T00:00:00+00:00", today) }
        )
        return (backend, reminders)
    }

    private func get<T: Decodable>(_ backend: LocalBackend, _ path: String, as type: T.Type = T.self) async throws -> T {
        try JSONDecoder().decode(T.self, from: try await backend.respond(method: "GET", path: path, body: ""))
    }

    private func post<T: Decodable>(_ backend: LocalBackend, _ path: String, _ fields: [String: String], as type: T.Type = T.self) async throws -> T {
        var components = URLComponents()
        components.queryItems = fields.sorted { $0.key < $1.key }.map { URLQueryItem(name: $0.key, value: $0.value) }
        return try JSONDecoder().decode(T.self, from: try await backend.respond(method: "POST", path: path, body: components.percentEncodedQuery ?? ""))
    }

    func testWatchWithSourceFindsRoundsAndSchedulesReminders() async throws {
        let today = SimpleDate(year: 2026, month: 12, day: 21)!
        EngineClock.override = today
        defer { EngineClock.override = nil }
        let (backend, reminders) = makeBackend(today: today)

        let watch: Watch = try await post(backend, "/api/watchlist", ["keyword": "Example Musical", "kind": "event"])
        XCTAssertEqual(watch.keyword, "Example Musical")
        let source: WatchSource = try await post(backend, "/api/sources", ["watch": String(watch.id), "url": Self.officialURL, "label": "Official"])
        XCTAssertEqual(source.platform, "official.example")

        let alerts: [AlertPayload] = try await post(backend, "/api/run", ["kind": "event"])
        XCTAssertTrue(alerts.contains { $0.type == "new_lottery_round" }, "alerts: \(alerts.map(\.type))")

        let events: [EventSummary] = try await get(backend, "/api/events")
        let event = try XCTUnwrap(events.first)
        XCTAssertEqual(event.title, "Example Musical 2027 | Official")
        XCTAssertEqual(event.status, "lottery_found")
        XCTAssertEqual(event.manualSources?.map(\.url), [Self.officialURL])
        let presale = try XCTUnwrap(event.rounds.first { $0.name == "オフィシャル先行" }, "rounds: \(event.rounds.map(\.name))")
        XCTAssertEqual(presale.applicationStartAt, "2027-01-05")
        XCTAssertEqual(presale.applicationEndAt, "2027-01-12")
        XCTAssertEqual(presale.resultsDate, "2027-01-15")
        XCTAssertEqual(presale.status, "upcoming")
        XCTAssertEqual(presale.scheduleLabel, "Apply 2027-01-05 – 2027-01-12 · Results 2027-01-15 · Sale 2027-02-01")

        let upcoming: [UpcomingItem] = try await get(backend, "/api/upcoming")
        XCTAssertEqual(upcoming.first?.roundName, "オフィシャル先行")

        let feedAlerts: [AlertPayload] = try await get(backend, "/api/alerts")
        XCTAssertTrue(feedAlerts.contains { $0.typeLabel == "New ticket round" && $0.watchKeyword == "Example Musical" })

        // A reminder subscription schedules local notifications for lead days ahead.
        let subscription: NotificationSubscription = try await post(
            backend, "/api/subscriptions", ["watch": String(watch.id), "scope": "event_all", "channels": "feed,push", "lead_days": "7,1,0"]
        )
        XCTAssertEqual(subscription.leadDays, "7,1,0")
        let scheduled = await reminders.scheduled
        let opening = try XCTUnwrap(scheduled.first { $0.title == "Lottery application opens in 7 days" })
        XCTAssertEqual(opening.fireDate, SimpleDate(year: 2026, month: 12, day: 29))
        XCTAssertTrue(opening.body.hasPrefix("オフィシャル先行"), opening.body)

        // Re-running finds nothing new.
        let second: [AlertPayload] = try await post(backend, "/api/run", ["kind": "event"])
        XCTAssertFalse(second.contains { $0.type == "new_lottery_round" })

        // Removing the watch hides its event and alerts; restoring brings them back.
        let removed: RemoveResponse = try await post(backend, "/api/watchlist/remove", ["identifier": String(watch.id)])
        XCTAssertTrue(removed.removed)
        let hidden: [EventSummary] = try await get(backend, "/api/events")
        XCTAssertTrue(hidden.isEmpty)
        let all: [Watch] = try await get(backend, "/api/watchlist?include_muted=1")
        XCTAssertEqual(all.map(\.muted), [true])
        let restored: UnmuteResponse = try await post(backend, "/api/watchlist/unmute", ["identifier": String(watch.id)])
        XCTAssertTrue(restored.unmuted)
        let shown: [EventSummary] = try await get(backend, "/api/events")
        XCTAssertEqual(shown.count, 1)
    }

    func testRemindersAreRecordedOnTheirDay() async throws {
        let firstDay = SimpleDate(year: 2026, month: 12, day: 21)!
        EngineClock.override = firstDay
        defer { EngineClock.override = nil }
        let file = FileManager.default.temporaryDirectory.appendingPathComponent("local-\(UUID().uuidString).json")
        defer { try? FileManager.default.removeItem(at: file) }
        let (backend, _) = makeBackend(today: firstDay, file: file)
        let watch: Watch = try await post(backend, "/api/watchlist", ["keyword": "Example Musical"])
        let _: WatchSource = try await post(backend, "/api/sources", ["watch": String(watch.id), "url": Self.officialURL, "label": ""])
        let _: [AlertPayload] = try await post(backend, "/api/run", ["kind": "event"])
        let _: NotificationSubscription = try await post(backend, "/api/subscriptions", ["watch": String(watch.id), "scope": "event_all"])
        let none: [NotificationFeedItem] = try await post(backend, "/api/notifications/run", [:])
        XCTAssertTrue(none.isEmpty)

        // A new backend reads the saved file; on the day before results it records the reminder once.
        let resultsEve = SimpleDate(year: 2027, month: 1, day: 14)!
        EngineClock.override = resultsEve
        let (reopened, _) = makeBackend(today: resultsEve, file: file)
        let due: [NotificationFeedItem] = try await post(reopened, "/api/notifications/run", [:])
        XCTAssertTrue(due.contains { $0.title == "Lottery results announced in 1 day" }, "due: \(due.map { $0.title ?? "" })")
        // The application-close reminder (lead 1 on 01-11) was missed while closed; it is recorded once, late.
        XCTAssertFalse(due.contains { $0.field == "application_end_at" }, "closed windows are past")
        let again: [NotificationFeedItem] = try await post(reopened, "/api/notifications/run", [:])
        XCTAssertTrue(again.isEmpty)
        let feed: [NotificationFeedItem] = try await get(reopened, "/api/notifications?limit=100")
        XCTAssertEqual(feed.count, due.count)
    }

    func testPastedPageURLBecomesAWatchNamedAfterThePage() async throws {
        let today = SimpleDate(year: 2026, month: 12, day: 21)!
        EngineClock.override = today
        defer { EngineClock.override = nil }
        let (backend, _) = makeBackend(today: today)
        let response: AddedEventResponse = try await post(backend, "/api/event/add", ["keyword": "", "title": "", "url": Self.officialURL, "snippet": ""])
        XCTAssertTrue(response.added)
        let watches: [Watch] = try await get(backend, "/api/watchlist")
        XCTAssertEqual(watches.map(\.keyword), ["Example Musical 2027 | Official"])
        let events: [EventSummary] = try await get(backend, "/api/events")
        XCTAssertEqual(events.first?.officialUrl, Self.officialURL)
        XCTAssertFalse(events.first?.rounds.isEmpty ?? true)
        XCTAssertNotNil(watches.first?.lastCheckedAt)
    }

    func testValidationMessagesMatchTheServer() async throws {
        let (backend, _) = makeBackend(today: SimpleDate(year: 2026, month: 12, day: 21)!)
        await assertHTTP400(backend, "/api/watchlist", ["keyword": "  "], "keyword is required")
        await assertHTTP400(backend, "/api/sources", ["watch": "nope", "url": "https://official.example/", "label": ""], "Watch not found: nope")
        await assertHTTP400(backend, "/api/sources", ["watch": "1", "url": "http://localhost/x", "label": ""],
                            "Public source must be a credential-free public HTTP(S) URL")
        await assertHTTP400(backend, "/api/event/add", ["url": "ftp://example.com"], "Pick a public credential-free HTTP(S) event page.")
        let _: Watch = try await post(backend, "/api/watchlist", ["keyword": "A"])
        await assertHTTP400(backend, "/api/subscriptions", ["watch": "1", "scope": "everything"], "Unknown notification scope: everything")
    }

    func testRunReportsWhenNothingCouldBeChecked() async throws {
        let (backend, _) = makeBackend(today: SimpleDate(year: 2026, month: 12, day: 21)!)
        let _: Watch = try await post(backend, "/api/watchlist", ["keyword": "Unreachable Show"])
        do {
            let _: [AlertPayload] = try await post(backend, "/api/run", ["kind": "event"])
            XCTFail("expected an error")
        } catch let error as APIClientError {
            XCTAssertEqual(error.statusCode, 502)
            XCTAssertTrue(error.localizedDescription.hasPrefix("Could not check watches."), error.localizedDescription)
        }
        let watches: [Watch] = try await get(backend, "/api/watchlist")
        XCTAssertNotNil(watches.first?.lastCheckedAt)
    }

    func testAnUnreadableStateFileIsSetAsideNotOverwritten() async throws {
        let folder = FileManager.default.temporaryDirectory.appendingPathComponent("local-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: folder) }
        let file = folder.appendingPathComponent("local.json")
        try Data("{\"watches\": [".utf8).write(to: file)
        let (backend, _) = makeBackend(today: SimpleDate(year: 2026, month: 12, day: 21)!, file: file)
        let _: Watch = try await post(backend, "/api/watchlist", ["keyword": "After"])
        let kept = try FileManager.default.contentsOfDirectory(atPath: folder.path).filter { $0.hasPrefix("local.json.unreadable-") }
        XCTAssertEqual(kept.count, 1)
        XCTAssertEqual(try String(contentsOf: folder.appendingPathComponent(kept[0]), encoding: .utf8), "{\"watches\": [")
        let (reopened, _) = makeBackend(today: SimpleDate(year: 2026, month: 12, day: 21)!, file: file)
        let watches: [Watch] = try await get(reopened, "/api/watchlist")
        XCTAssertEqual(watches.map(\.keyword), ["After"])
    }

    private func assertHTTP400(_ backend: LocalBackend, _ path: String, _ fields: [String: String], _ message: String,
                               file: StaticString = #filePath, line: UInt = #line) async {
        do {
            let _: JSONValueBox = try await post(backend, path, fields)
            XCTFail("expected HTTP 400 for \(path)", file: file, line: line)
        } catch let error as APIClientError {
            XCTAssertEqual(error.statusCode, 400, file: file, line: line)
            XCTAssertEqual(error.localizedDescription, message, file: file, line: line)
        } catch {
            XCTFail("unexpected \(error)", file: file, line: line)
        }
    }
}

/// Decodes any JSON, for calls whose reply shape the test ignores.
private struct JSONValueBox: Decodable {
    init(from decoder: Decoder) throws {}
}
