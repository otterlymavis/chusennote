import Foundation
import UserNotifications

/// Where reminders go: local notifications in the app, a recorder in tests.
protocol ReminderScheduling: Sendable {
    func replaceScheduled(with reminders: [ScheduledReminder]) async
    func deliverNow(title: String, body: String, identifier: String) async
}

/// Answers the app's `/api/...` requests on this device, with the same JSON
/// the server sends, so every screen works unchanged. Owns the saved
/// LocalState, runs checks through EnginePipeline, and keeps local reminder
/// notifications in step with subscriptions.
actor LocalBackend: LocalRequestHandling {
    static let shared = LocalBackend(
        fileURL: LocalBackend.defaultFileURL,
        network: URLSessionEngineNetwork.shared,
        reminders: LocalNotificationReminders(),
        searchConfig: { SearchSettings.current }
    )

    static var defaultFileURL: URL {
        let base = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
        return base.appendingPathComponent("chusennote", isDirectory: true).appendingPathComponent("local.json")
    }

    private let fileURL: URL?
    private let network: EngineNetwork
    private let reminders: ReminderScheduling
    private let searchConfig: @Sendable () -> SearchAPIConfig?
    private let clock: @Sendable () -> (now: String, today: SimpleDate)
    private var store: LocalStore
    /// False while the saved file exists but cannot be read yet (before the
    /// first unlock after a restart). Saves wait until it has been loaded, so
    /// they never replace the real data with an empty state.
    private var isLoaded = false
    private var activeRuns: [String: Task<[AlertDict], Error>] = [:]

    init(
        fileURL: URL?,
        network: EngineNetwork,
        reminders: ReminderScheduling,
        searchConfig: @escaping @Sendable () -> SearchAPIConfig? = { nil },
        clock: @escaping @Sendable () -> (now: String, today: SimpleDate) = { (EngineClock.nowISO(), EngineClock.today) }
    ) {
        self.fileURL = fileURL
        self.network = network
        self.reminders = reminders
        self.searchConfig = searchConfig
        self.clock = clock
        store = LocalStore(state: LocalState())
        if let state = Self.load(fileURL) {
            store = LocalStore(state: state)
            isLoaded = true
        }
    }

    /// The saved state; nil while the file exists but cannot be read.
    private static func load(_ fileURL: URL?) -> LocalState? {
        guard let fileURL, FileManager.default.fileExists(atPath: fileURL.path) else { return LocalState() }
        guard let data = try? Data(contentsOf: fileURL) else { return nil }
        if let state = try? JSONDecoder().decode(LocalState.self, from: data) { return state }
        // Never save over data that could not be decoded: set it aside
        // (local.json.unreadable-<time>) and start empty.
        let aside = fileURL.deletingLastPathComponent()
            .appendingPathComponent("\(fileURL.lastPathComponent).unreadable-\(Int(Date().timeIntervalSince1970))")
        try? FileManager.default.moveItem(at: fileURL, to: aside)
        return LocalState()
    }

    /// Loads the saved state if an earlier attempt could not read it.
    private func ensureLoaded() {
        guard !isLoaded, let state = Self.load(fileURL) else { return }
        store = LocalStore(state: state)
        isLoaded = true
    }

    private func save() {
        guard let fileURL, isLoaded else { return }
        do {
            try FileManager.default.createDirectory(at: fileURL.deletingLastPathComponent(), withIntermediateDirectories: true)
            let data = try JSONEncoder().encode(store.state)
            try data.write(to: fileURL, options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
        } catch {
            // Keep serving from memory; the next successful save catches up.
        }
    }

    var state: LocalState {
        ensureLoaded()
        return store.state
    }

    private var pipeline: EnginePipeline {
        EnginePipeline(network: network, searchConfig: searchConfig())
    }

    // MARK: Routing

    func respond(method: String, path rawPath: String, body: String) async throws -> Data {
        ensureLoaded()
        let components = URLComponents(string: rawPath)
        let path = components?.path ?? rawPath
        let query = Self.fields(components?.queryItems)
        let form = Self.fields(URLComponents(string: "?" + body)?.queryItems)
        do {
            return try await route(method: method, path: path, query: query, form: form)
        } catch let error as LocalStoreError {
            throw APIClientError.http(status: 400, message: error.message)
        } catch let error as EngineError {
            throw APIClientError.http(status: 400, message: error.message)
        }
    }

    private static func fields(_ items: [URLQueryItem]?) -> [String: String] {
        var fields: [String: String] = [:]
        for item in items ?? [] where fields[item.name] == nil { fields[item.name] = item.value ?? "" }
        return fields
    }

    private static func flag(_ value: String?) -> Bool {
        ["1", "true", "yes"].contains((value ?? "0").lowercased())
    }

    private func encode<T: Encodable>(_ value: T) throws -> Data {
        try JSONEncoder().encode(value)
    }

    private func route(method: String, path: String, query: [String: String], form: [String: String]) async throws -> Data {
        let (now, today) = clock()
        switch (method, path) {
        case ("GET", "/api/health"):
            let info = Bundle.main.infoDictionary
            let build = (info?["CFBundleVersion"] as? String).flatMap(Int.init)
            return try encode(store.health(version: info?["CFBundleShortVersionString"] as? String, build: build))
        case ("GET", "/api/watchlist"):
            return try encode(store.listWatches(includeMuted: Self.flag(query["include_muted"])))
        case ("GET", "/api/events"):
            return try encode(store.eventModels(includeMuted: Self.flag(query["include_muted"]), today: today))
        case ("GET", "/api/upcoming"):
            return try encode(store.upcomingModels(today: today))
        case ("GET", "/api/alerts"):
            return try encode(store.recentAlerts())
        case ("GET", "/api/notifications"):
            // No server records reminders on their day, so the feed does it
            // whenever the app looks.
            if !store.runNotifications(now: now, today: today).isEmpty { save() }
            await rescheduleReminders()
            let limit = min(max(Int(query["limit"] ?? "") ?? 100, 1), 500)
            return try encode(store.notificationFeed(limit: limit))
        case ("GET", "/api/subscriptions"):
            return try encode(store.listSubscriptions())
        case ("GET", "/api/devices"):
            return try encode([DeviceToken]())
        case ("GET", "/api/sources"):
            return try encode(store.listWatchSources(includeMuted: Self.flag(query["include_muted"])).map(store.sourceModel))
        case ("GET", "/api/event/search"):
            let keyword: String
            do { keyword = try EngineText.validatedKeyword(query["keyword"] ?? "") } catch { throw LocalStoreError(error.localizedDescription) }
            let limit = min(max(Int(query["limit"] ?? "") ?? 6, 1), 20)
            let results: [EngineSearchResult]
            do { results = try await pipeline.searchEvents(keyword, limit: limit) } catch {
                throw LocalStoreError("Search failed: \(error.localizedDescription)")
            }
            return try encode(results.map { SearchResult(title: $0.title, url: $0.url, snippet: $0.snippet) })

        case ("POST", "/api/watchlist"):
            if EngineText.clean(form["keyword"] ?? "").isEmpty { throw LocalStoreError("keyword is required") }
            let watch = try store.addWatch(
                keyword: form["keyword"] ?? "", kind: form["kind"] ?? Engine.watchKindEvent, tags: form["tags"] ?? "",
                regions: form["regions"] ?? "", venues: form["venues"] ?? "",
                alerts: form["alerts"] ?? Engine.defaultAlertPreferences, now: now
            )
            save()
            return try encode(watch)
        case ("POST", "/api/watchlist/remove"):
            let removed = store.setWatchMuted(form["identifier"] ?? "", muted: true, onlyIfChanged: true, now: now)
            save()
            await rescheduleReminders()
            return try encode(RemoveResponse(removed: removed))
        case ("POST", "/api/watchlist/unmute"):
            let unmuted = store.setWatchMuted(form["identifier"] ?? "", muted: false, now: now)
            save()
            await rescheduleReminders()
            return try encode(UnmuteResponse(unmuted: unmuted))
        case ("POST", "/api/run"):
            let kind = form["kind"].flatMap { $0.isEmpty ? nil : $0 }
            let alerts = try await runWatches(kind: kind)
            return try encode(alerts.map { store.alertModel($0) })
        case ("POST", "/api/event/add"):
            let keyword = EngineText.clean(form["keyword"] ?? "")
            let title = EngineText.clean(form["title"] ?? "")
            let url = EngineText.clean(form["url"] ?? "")
            let snippet = EngineText.clean(form["snippet"] ?? "")
            guard EngineURL.isPublicFetch(url) else { throw LocalStoreError("Pick a public credential-free HTTP(S) event page.") }
            var eventKeyword = keyword.isEmpty ? title : keyword
            if !eventKeyword.isEmpty { _ = try EngineText.validatedKeyword(eventKeyword) }
            let blocks: AppBlocks
            do { blocks = try await pipeline.buildExactEventBlocks(keyword: eventKeyword, title: title, url: url, snippet: snippet) } catch {
                throw LocalStoreError("Could not read that page: \(error.localizedDescription)")
            }
            if eventKeyword.isEmpty {
                // A pasted URL: name the watch after the page.
                let info = blocks.generalInfo
                eventKeyword = EngineText.clean((info.title ?? "").isEmpty ? info.keyword : info.title!).pyPrefix(Engine.maxKeywordLength)
                if eventKeyword.isEmpty { eventKeyword = PyURL.parseOrEmpty(url).netloc }
            }
            let (savedNow, savedToday) = clock()
            let watch = try store.addWatch(keyword: eventKeyword, kind: Engine.watchKindEvent, now: savedNow)
            let alerts = store.saveBlocks(blocks, watchId: watch.id, now: savedNow, today: savedToday)
            store.markWatchChecked(watch.id, now: savedNow)
            save()
            await rescheduleReminders()
            return try encode(AddedEventResponse(added: true, alerts: alerts.map { store.alertModel($0) }))
        case ("POST", "/api/subscriptions"):
            let subscription = try store.addSubscription(
                watch: form["watch"] ?? "", scope: form["scope"] ?? Engine.notifyScopeEventAll, location: form["location"] ?? "",
                roundKey: form["round_key"] ?? "", channels: form["channels"] ?? Engine.defaultNotifyChannels,
                leadDays: form["lead_days"] ?? "7,1,0"
            )
            save()
            await rescheduleReminders()
            return try encode(subscription)
        case ("POST", "/api/subscriptions/remove"):
            let identifier = form["identifier"] ?? ""
            let removed = identifier.allSatisfy(\.isNumber) && !identifier.isEmpty ? store.removeSubscription(id: Int(identifier) ?? -1) : false
            save()
            await rescheduleReminders()
            return try encode(RemoveResponse(removed: removed))
        case ("POST", "/api/notifications/run"):
            let delivered = store.runNotifications(now: now, today: today)
            save()
            await rescheduleReminders()
            return try encode(delivered)
        case ("POST", "/api/sources"):
            let source = try store.addWatchSource(
                watch: form["watch"] ?? "", url: form["url"] ?? "", label: form["label"] ?? "",
                privateNote: !(form["private_note"] ?? "").isEmpty
            )
            save()
            return try encode(source)
        case ("POST", "/api/sources/remove"):
            let removed = store.setSourceMuted(form["identifier"] ?? "", muted: true, onlyIfChanged: true)
            save()
            return try encode(RemoveResponse(removed: removed))
        case ("POST", "/api/sources/unmute"):
            let unmuted = store.setSourceMuted(form["identifier"] ?? "", muted: false)
            save()
            return try encode(UnmuteResponse(unmuted: unmuted))
        default:
            throw APIClientError.http(status: 404, message: "Not available in the standalone app.")
        }
    }

    // MARK: Checks

    /// Checks every active watch (of `kind`), saving what it finds. A second
    /// caller while a run is in progress waits for that run instead.
    func runWatches(kind: String? = nil) async throws -> [AlertDict] {
        ensureLoaded()
        let runKey = kind ?? "all"
        if let active = activeRuns[runKey] { return try await active.value }
        let task = Task { try await self.performRun(kind: kind) }
        activeRuns[runKey] = task
        defer { activeRuns[runKey] = nil }
        return try await task.value
    }

    /// Whether any active watch has gone unchecked for `interval`.
    func needsCheck(olderThan interval: TimeInterval = 6 * 60 * 60) -> Bool {
        ensureLoaded()
        let formatter = ISO8601DateFormatter()
        let cutoff = Date().addingTimeInterval(-interval)
        return store.activeWatches().contains { watch in
            guard let checked = watch.lastCheckedAt.flatMap(formatter.date(from:)) else { return true }
            return checked < cutoff
        }
    }

    private func performRun(kind: String?) async throws -> [AlertDict] {
        let watches = store.activeWatches(kind: kind)
        guard !watches.isEmpty else { return [] }
        let pipeline = self.pipeline
        var alerts: [AlertDict] = []
        var failures: [String] = []
        // A few watches at a time: each one fans out to several page fetches.
        try await withThrowingTaskGroup(of: (LocalWatch, Result<[AppBlocks], Error>).self) { group in
            var pending = watches[...]
            func startNext() {
                guard let watch = pending.popFirst() else { return }
                let sources = store.listWatchSources(watchId: watch.id).map { ($0.label, $0.url, $0.privateNote) }
                group.addTask {
                    do {
                        if watch.kind == Engine.watchKindArtist {
                            return (watch, .success(try await pipeline.buildArtistEventBlocks(watch.keyword)))
                        }
                        let blocks = try await pipeline.buildBlocksForWatch(
                            keyword: watch.keyword, kind: watch.kind,
                            sources: sources.map { (label: $0.0, url: $0.1, privateNote: $0.2) }
                        )
                        return (watch, .success([blocks]))
                    } catch {
                        return (watch, .failure(error))
                    }
                }
            }
            for _ in 0..<3 { startNext() }
            while let (watch, result) = try await group.next() {
                let (now, today) = clock()
                switch result {
                case let .success(blockList):
                    for blocks in blockList {
                        let saved = store.saveBlocks(blocks, watchId: watch.id, now: now, today: today)
                        alerts += LocalStore.filterAlertsForWatch(watch, blocks, saved)
                    }
                case let .failure(error):
                    if error is CancellationError { throw error }
                    failures.append("\(watch.keyword): \(error.localizedDescription)")
                    alerts.append(["type": "watch_failed", "watch_id": String(watch.id), "keyword": watch.keyword, "error": error.localizedDescription])
                }
                store.markWatchChecked(watch.id, now: now)
                save()
                startNext()
            }
        }
        await rescheduleReminders()
        if failures.count == watches.count {
            // Nothing could be checked (offline, or search blocked): say so.
            throw APIClientError.http(status: 502, message: "Could not check watches. \(failures[0])")
        }
        return alerts
    }

    /// Background refresh: check everything, record due reminders, and tell
    /// the user about new rounds and openings found while the app was closed.
    func runBackgroundCheck() async {
        ensureLoaded()
        // Before the first unlock there is nothing safe to check or save.
        guard isLoaded else { return }
        let alerts = (try? await runWatches()) ?? []
        let (now, today) = clock()
        let due = store.runNotifications(now: now, today: today)
        save()
        for item in due {
            await reminders.deliverNow(title: item.title ?? "Reminder", body: item.body ?? "", identifier: "reminder-\(item.id)")
        }
        let notable: Set<String> = ["new_lottery_round", "lottery_opened", "trade_opened", "new_ticket_link"]
        let found = alerts.filter { notable.contains($0["type"] ?? "") }
        if let first = found.first {
            let label = ReadModels.humanAlertType(first["type"])
            let subject = first["round"] ?? first["label"] ?? ""
            let event = first["event"].map { " · \($0)" } ?? ""
            let more = found.count > 1 ? " (+\(found.count - 1) more)" : ""
            await reminders.deliverNow(title: label + more, body: subject + event, identifier: "check-\(now)")
        }
        await rescheduleReminders()
    }

    /// Replaces scheduled local notifications with the reminders still ahead.
    func rescheduleReminders() async {
        ensureLoaded()
        // Without the saved subscriptions, keep the reminders already scheduled.
        guard isLoaded else { return }
        let (_, today) = clock()
        await reminders.replaceScheduled(with: store.futureReminders(today: today))
    }
}

/// Schedules reminders as local notifications at 9:00 on their day. iOS
/// keeps at most 64 pending per app, so only the soonest are scheduled; the
/// rest follow as earlier ones fire and the app reschedules.
struct LocalNotificationReminders: ReminderScheduling {
    static let prefix = "chusennote.reminder."
    static let limit = 60
    static let hour = 9

    func replaceScheduled(with reminders: [ScheduledReminder]) async {
        let center = UNUserNotificationCenter.current()
        let settings = await center.notificationSettings()
        let pending = await center.pendingNotificationRequests()
        center.removePendingNotificationRequests(withIdentifiers: pending.map(\.identifier).filter { $0.hasPrefix(Self.prefix) })
        guard [.authorized, .provisional, .ephemeral].contains(settings.authorizationStatus) else { return }
        let now = Date()
        var scheduled = 0
        for reminder in reminders {
            if scheduled >= Self.limit { break }
            var components = DateComponents()
            components.year = reminder.fireDate.year
            components.month = reminder.fireDate.month
            components.day = reminder.fireDate.day
            components.hour = Self.hour
            guard let fireAt = Calendar.current.date(from: components), fireAt > now else { continue }
            let content = UNMutableNotificationContent()
            content.title = reminder.title
            content.body = reminder.body
            content.sound = .default
            content.userInfo = ["event_id": reminder.eventId]
            let trigger = UNCalendarNotificationTrigger(dateMatching: components, repeats: false)
            try? await center.add(UNNotificationRequest(identifier: Self.prefix + reminder.key, content: content, trigger: trigger))
            scheduled += 1
        }
    }

    func deliverNow(title: String, body: String, identifier: String) async {
        let center = UNUserNotificationCenter.current()
        let settings = await center.notificationSettings()
        guard [.authorized, .provisional, .ephemeral].contains(settings.authorizationStatus) else { return }
        let content = UNMutableNotificationContent()
        content.title = title
        content.body = body
        content.sound = .default
        try? await center.add(UNNotificationRequest(identifier: identifier, content: content, trigger: nil))
    }
}

/// The optional search API the user enters in Settings. The key lives in the
/// Keychain; the provider name in UserDefaults.
enum SearchSettings {
    static let providerKey = "searchProvider"
    static let apiKeyKey = "searchAPIKey"

    static var provider: String {
        get { UserDefaults.standard.string(forKey: providerKey) ?? "tavily" }
        set { UserDefaults.standard.set(newValue, forKey: providerKey) }
    }

    static var apiKey: String {
        get { KeychainStore.string(forKey: apiKeyKey) ?? "" }
        set { KeychainStore.set(newValue.trimmingCharacters(in: .whitespacesAndNewlines), forKey: apiKeyKey) }
    }

    static var current: SearchAPIConfig? {
        let config = SearchAPIConfig(provider: provider, apiKey: apiKey)
        return config.isUsable ? config : nil
    }
}
