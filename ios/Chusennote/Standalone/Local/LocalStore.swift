import Foundation

// The standalone app's database: one Codable document holding what the
// server keeps in SQLite, with the write path (crud.py) and the API views
// (read_models.py, notifications.py) ported on top. It is a plain value with
// no I/O; LocalBackend owns persistence, networking and the system calendar.

struct LocalState: Codable, Equatable {
    var version = 1
    var lastIDs: [String: Int] = [:]
    var watches: [LocalWatch] = []
    var watchSources: [LocalWatchSource] = []
    var events: [LocalEvent] = []
    var ticketLinks: [LocalTicketLink] = []
    var rounds: [LocalRound] = []
    var alerts: [LocalAlert] = []
    var subscriptions: [LocalSubscription] = []
    var notifications: [LocalNotification] = []
}

struct LocalWatch: Codable, Equatable {
    var id: Int
    var keyword: String
    var kind: String
    var tags: String
    var preferredRegions: String
    var preferredVenues: String
    var alertPreferences: String
    var muted: Bool
    var lastCheckedAt: String?
    var createdAt: String
    var updatedAt: String
}

struct LocalWatchSource: Codable, Equatable {
    var id: Int
    var watchId: Int
    var url: String
    var label: String
    var platform: String
    var confidence: Int
    var privateNote: Bool
    var muted: Bool
}

struct LocalEvent: Codable, Equatable {
    var id: Int
    var watchId: Int
    var title: String
    var officialURL: String
    var summary: String?
    var eventDates: [String]
    var venues: [String]
    var ticketRules: [String]
    var ticketPrices: [String]
    var organizers: [String]
    var lineup: [String]
    var status: String
    var eventKey: String
    var createdAt: String
    var updatedAt: String
}

/// A ticket link found on an event (the server's `sources` table).
struct LocalTicketLink: Codable, Equatable {
    var eventId: Int
    var url: String
    var label: String
    var platform: String
    var confidence: Int
    var provenance: String
}

struct LocalRound: Codable, Equatable {
    var eventId: Int
    var roundKey: String
    var round: EngineRound
    var updatedAt: String
}

struct LocalAlert: Codable, Equatable {
    var id: Int
    var eventId: Int?
    var key: String
    var type: String
    var payload: [String: String]
    var createdAt: String
}

struct LocalSubscription: Codable, Equatable {
    var id: Int
    var watchId: Int
    var scope: String
    var location: String
    var roundKey: String
    var channels: String
    var leadDays: String
    var enabled: Bool
}

struct LocalNotification: Codable, Equatable {
    var id: Int
    var key: String
    var subscriptionId: Int
    var eventId: Int?
    var channels: String
    var title: String
    var body: String
    var eventTitle: String?
    var subject: String
    var location: String
    var label: String
    var field: String
    var date: String
    var leadDays: Int
    var url: String
    var createdAt: String
}

/// A reminder to show on a future day (a local notification).
struct ScheduledReminder: Equatable {
    var key: String
    var fireDate: SimpleDate
    var title: String
    var body: String
    var eventId: Int
}

/// An `APIClientError.http(400, …)`-style failure the router reports as-is.
struct LocalStoreError: LocalizedError, Equatable {
    let message: String
    init(_ message: String) { self.message = message }
    var errorDescription: String? { message }
}

typealias AlertDict = [String: String]

struct LocalStore {
    var state = LocalState()
    /// Keep the alert log bounded; the app shows the newest 50.
    static let maxAlerts = 1000
    static let maxNotifications = 500

    init(state: LocalState = LocalState()) {
        self.state = state
    }

    private mutating func nextID(_ table: String) -> Int {
        let next = (state.lastIDs[table] ?? 0) + 1
        state.lastIDs[table] = next
        return next
    }

    // MARK: Watches

    func watchModel(_ watch: LocalWatch) -> Watch {
        Watch(
            id: watch.id, keyword: watch.keyword, kind: watch.kind, tags: watch.tags,
            preferredRegions: watch.preferredRegions, preferredVenues: watch.preferredVenues,
            alertPreferences: watch.alertPreferences, muted: watch.muted, lastCheckedAt: watch.lastCheckedAt
        )
    }

    func listWatches(includeMuted: Bool = false, kind: String? = nil) -> [Watch] {
        state.watches
            .filter { (includeMuted || !$0.muted) && (kind == nil || $0.kind == kind) }
            .sorted { $0.id < $1.id }
            .map(watchModel)
    }

    func activeWatches(kind: String? = nil) -> [LocalWatch] {
        state.watches.filter { !$0.muted && (kind == nil || $0.kind == kind) }.sorted { $0.id < $1.id }
    }

    /// `resolve_watch`: all digits means an id, anything else a keyword.
    func resolveWatch(_ identifier: String) -> Int? {
        if !identifier.isEmpty, identifier.allSatisfy(\.isNumber), let id = Int(identifier) {
            return state.watches.firstIndex { $0.id == id }
        }
        return state.watches.firstIndex { $0.keyword == identifier }
    }

    @discardableResult
    mutating func addWatch(
        keyword rawKeyword: String, kind: String = Engine.watchKindEvent, tags: String = "", regions: String = "",
        venues: String = "", alerts: String = Engine.defaultAlertPreferences, now: String
    ) throws -> Watch {
        let keyword: String
        do { keyword = try EngineText.validatedKeyword(rawKeyword) } catch { throw LocalStoreError(error.localizedDescription) }
        guard Engine.watchKinds.contains(kind) else {
            throw LocalStoreError("kind must be one of: \(Engine.watchKinds.joined(separator: ", "))")
        }
        if let index = state.watches.firstIndex(where: { $0.keyword == keyword }) {
            state.watches[index].kind = kind
            state.watches[index].tags = tags
            state.watches[index].preferredRegions = regions
            state.watches[index].preferredVenues = venues
            state.watches[index].alertPreferences = alerts
            state.watches[index].muted = false
            state.watches[index].updatedAt = now
            return watchModel(state.watches[index])
        }
        let watch = LocalWatch(
            id: nextID("watches"), keyword: keyword, kind: kind, tags: tags, preferredRegions: regions,
            preferredVenues: venues, alertPreferences: alerts, muted: false, lastCheckedAt: nil, createdAt: now, updatedAt: now
        )
        state.watches.append(watch)
        return watchModel(watch)
    }

    /// Soft remove/restore. With `onlyIfChanged`, reports whether it changed.
    mutating func setWatchMuted(_ identifier: String, muted: Bool, onlyIfChanged: Bool = false, now: String) -> Bool {
        guard let index = resolveWatch(identifier) else { return false }
        if onlyIfChanged && state.watches[index].muted == muted { return false }
        state.watches[index].muted = muted
        state.watches[index].updatedAt = now
        return true
    }

    mutating func markWatchChecked(_ id: Int, now: String) {
        guard let index = state.watches.firstIndex(where: { $0.id == id }) else { return }
        state.watches[index].lastCheckedAt = now
        state.watches[index].updatedAt = now
    }

    // MARK: Manual sources

    func sourceModel(_ source: LocalWatchSource) -> WatchSource {
        WatchSource(
            id: source.id, watchId: source.watchId, url: source.url, label: source.label, platform: source.platform,
            privateNote: source.privateNote, muted: source.muted
        )
    }

    private func watchIsMuted(_ id: Int) -> Bool {
        state.watches.first { $0.id == id }?.muted ?? true
    }

    func listWatchSources(watchId: Int? = nil, includeMuted: Bool = false) -> [LocalWatchSource] {
        state.watchSources
            .filter { source in
                state.watches.contains { $0.id == source.watchId }
                    && (watchId == nil || source.watchId == watchId)
                    && (includeMuted || (!source.muted && !watchIsMuted(source.watchId)))
            }
            .sorted { ($0.watchId, $0.id) < ($1.watchId, $1.id) }
    }

    @discardableResult
    mutating func addWatchSource(watch identifier: String, url rawURL: String, label rawLabel: String, privateNote: Bool) throws -> WatchSource {
        let url = EngineText.clean(rawURL)
        if url.isEmpty { throw LocalStoreError("Source URL or private note is required") }
        if url.unicodeScalars.count > Engine.maxSourceValueLength {
            throw LocalStoreError("Source URL or private note must be \(Engine.maxSourceValueLength) characters or fewer")
        }
        if !privateNote && !EngineURL.isPublicFetch(url) {
            throw LocalStoreError("Public source must be a credential-free public HTTP(S) URL")
        }
        let label = EngineText.clean(rawLabel)
        if label.unicodeScalars.count > Engine.maxSourceLabelLength {
            throw LocalStoreError("Source label must be \(Engine.maxSourceLabelLength) characters or fewer")
        }
        guard let watchIndex = resolveWatch(identifier) else { throw LocalStoreError("Watch not found: \(identifier)") }
        let watchId = state.watches[watchIndex].id
        let platform = privateNote ? "manual" : EngineURL.sourceName(url)
        let confidence = privateNote ? 40 : EngineURL.platformConfidence(platform)
        if let index = state.watchSources.firstIndex(where: { $0.watchId == watchId && $0.url == url }) {
            state.watchSources[index].label = label.isEmpty ? url : label
            state.watchSources[index].platform = platform
            state.watchSources[index].confidence = confidence
            state.watchSources[index].privateNote = privateNote
            state.watchSources[index].muted = false
            return sourceModel(state.watchSources[index])
        }
        let source = LocalWatchSource(
            id: nextID("watch_sources"), watchId: watchId, url: url, label: label.isEmpty ? url : label,
            platform: platform, confidence: confidence, privateNote: privateNote, muted: false
        )
        state.watchSources.append(source)
        return sourceModel(source)
    }

    mutating func setSourceMuted(_ identifier: String, muted: Bool, onlyIfChanged: Bool = false) -> Bool {
        let byID = !identifier.isEmpty && identifier.allSatisfy(\.isNumber)
        guard let index = state.watchSources.firstIndex(where: { byID ? String($0.id) == identifier : $0.url == identifier }) else {
            return false
        }
        if onlyIfChanged && state.watchSources[index].muted == muted { return false }
        state.watchSources[index].muted = muted
        return true
    }

    // MARK: Saving discovery results (crud.save_blocks)

    static func eventIdentityKey(_ info: EventInfo) -> String {
        let venue = RoundNaming.normalize(info.venues.prefix(2).joined(separator: " "))
        let date = RoundNaming.normalize(info.eventDates.prefix(2).joined(separator: " "))
        let title = (info.title ?? "").isEmpty ? info.keyword : info.title!
        return EngineText.stableHash([RoundNaming.normalize(title), venue, date, info.officialPage ?? ""].joined(separator: "|"))
    }

    static func ticketRoundKey(_ ticket: EngineRound, today: SimpleDate? = nil) -> String {
        let normalized = Extract.normalizeTicketRound(ticket, today: today)
        return EngineText.stableHash([
            Extract.nonEmpty(normalized.platform) ?? normalized.source,
            normalized.url,
            RoundNaming.normalize(normalized.name),
            normalized.applicationStartAt ?? "",
            normalized.generalSaleDate ?? "",
            normalized.tradeStartAt ?? "",
        ].joined(separator: "|"))
    }

    static let roundFieldNames = [
        "lottery_start", "lottery_end", "results_date", "general_sale_date", "payment_deadline",
        "payment_start_at", "trade_start_at", "trade_end_at",
    ]

    /// `ticket_round_fields`, in `roundFieldNames` order.
    static func ticketRoundFields(_ ticket: EngineRound, today: SimpleDate? = nil) -> [String?] {
        let normalized = Extract.normalizeTicketRound(ticket, today: today)
        return [
            Extract.nonEmpty(normalized.applicationStartAt) ?? normalized.lotteryStart,
            Extract.nonEmpty(normalized.applicationEndAt) ?? normalized.lotteryEnd,
            normalized.resultsDate,
            normalized.generalSaleDate,
            Extract.nonEmpty(normalized.paymentEndAt) ?? normalized.paymentDeadline,
            normalized.paymentStartAt,
            normalized.tradeStartAt,
            normalized.tradeEndAt,
        ]
    }

    static let openStatuses: Set<String> = ["open", "closing_soon", "trade_open", "trade_closing_soon"]

    static func computeEventStatus(_ info: EventInfo, _ rounds: [EngineRound], today: SimpleDate) -> String {
        if rounds.contains(where: { openStatuses.contains(Extract.normalizeTicketRound($0, today: today).status) }) {
            return "lottery_open"
        }
        if !rounds.isEmpty { return "lottery_found" }
        if info.ticketLinks.contains(where: { EngineURL.isActionableTicketLink($0.url, label: $0.label) }) { return "ticket_links_found" }
        if !(info.officialPage ?? "").isEmpty { return "official_found" }
        return "watching"
    }

    static func lifecycleAlertsForRound(eventTitle: String, ticket original: EngineRound, today: SimpleDate) -> [AlertDict] {
        let ticket = Extract.normalizeTicketRound(original, today: today)
        func alert(_ type: String, _ field: String, _ date: SimpleDate) -> AlertDict {
            [
                "type": type, "event": eventTitle, "round": ticket.name, "source": ticket.source, "date": date.iso,
                "days_until": String(today.days(until: date)), "url": ticket.url, "field": field,
            ]
        }
        func within(_ date: SimpleDate?, _ days: ClosedRange<Int>) -> SimpleDate? {
            guard let date, days.contains(today.days(until: date)) else { return nil }
            return date
        }
        var alerts: [AlertDict] = []
        let lotteryStart = SimpleDate.parseISO(Extract.nonEmpty(ticket.applicationStartAt) ?? ticket.lotteryStart)
        let lotteryEnd = SimpleDate.parseISO(Extract.nonEmpty(ticket.applicationEndAt) ?? ticket.lotteryEnd)
        let results = SimpleDate.parseISO(ticket.resultsDate)
        let generalSale = SimpleDate.parseISO(ticket.generalSaleDate)
        let payment = SimpleDate.parseISO(Extract.nonEmpty(ticket.paymentEndAt) ?? ticket.paymentDeadline)
        let tradeStart = SimpleDate.parseISO(ticket.tradeStartAt)
        let tradeEnd = SimpleDate.parseISO(ticket.tradeEndAt)
        if let date = within(lotteryStart, 0...0) { alerts.append(alert("lottery_opened", "lottery_start", date)) }
        if let date = within(lotteryEnd, 0...2) { alerts.append(alert("lottery_closing_soon", "lottery_end", date)) }
        if let date = within(results, 0...0) { alerts.append(alert("results_today", "results_date", date)) }
        if let date = within(payment, 0...1) { alerts.append(alert("payment_due_soon", "payment_deadline", date)) }
        if let date = within(generalSale, 0...2) { alerts.append(alert("general_sale_soon", "general_sale_date", date)) }
        if let date = within(tradeStart, 0...0) { alerts.append(alert("trade_opened", "trade_start_at", date)) }
        if let date = within(tradeEnd, 0...2) { alerts.append(alert("trade_closing_soon", "trade_end_at", date)) }
        return alerts
    }

    private mutating func deleteEvent(_ id: Int) {
        state.events.removeAll { $0.id == id }
        state.ticketLinks.removeAll { $0.eventId == id }
        state.rounds.removeAll { $0.eventId == id }
        state.alerts.removeAll { $0.eventId == id }
    }

    /// Appends to the alert log unless an alert with `key` exists; returns
    /// whether it was added.
    @discardableResult
    private mutating func logAlert(eventId: Int, key: String, payload: AlertDict, now: String) -> Bool {
        if state.alerts.contains(where: { $0.key == key }) { return false }
        state.alerts.append(LocalAlert(id: nextID("alerts"), eventId: eventId, key: key, type: payload["type"] ?? "", payload: payload, createdAt: now))
        if state.alerts.count > Self.maxAlerts { state.alerts.removeFirst(state.alerts.count - Self.maxAlerts) }
        return true
    }

    static func sortedPayload(_ payload: AlertDict) -> String {
        JSONValue.object(payload.sorted { pyLess($0.key, $1.key) }.map { ($0.key, .string($0.value)) }).compactDump
    }

    mutating func saveBlocks(_ blocks: AppBlocks, watchId: Int, now: String, today: SimpleDate) -> [AlertDict] {
        let info = blocks.generalInfo
        let rounds = Extract.dedupeTicketRounds(blocks.ticketInfo, today: today)

        // upsert_event
        let officialURL = info.officialPage ?? "keyword:\(info.keyword)"
        let eventTitle = (info.title ?? "").isEmpty ? info.keyword : info.title!
        let status = Self.computeEventStatus(info, rounds, today: today)
        let eventId: Int
        let isNewEvent: Bool
        if let index = state.events.firstIndex(where: { $0.watchId == watchId && $0.officialURL == officialURL }) {
            eventId = state.events[index].id
            isNewEvent = false
            state.events[index].title = eventTitle
            state.events[index].summary = info.summary
            state.events[index].eventDates = info.eventDates
            state.events[index].venues = info.venues
            state.events[index].ticketRules = info.ticketRules
            state.events[index].ticketPrices = info.ticketPrices
            state.events[index].organizers = info.organizers
            state.events[index].lineup = info.lineup
            state.events[index].status = status
            state.events[index].eventKey = Self.eventIdentityKey(info)
            state.events[index].updatedAt = now
        } else {
            eventId = nextID("events")
            isNewEvent = true
            state.events.append(LocalEvent(
                id: eventId, watchId: watchId, title: eventTitle, officialURL: officialURL, summary: info.summary,
                eventDates: info.eventDates, venues: info.venues, ticketRules: info.ticketRules, ticketPrices: info.ticketPrices,
                organizers: info.organizers, lineup: info.lineup, status: status, eventKey: Self.eventIdentityKey(info),
                createdAt: now, updatedAt: now
            ))
        }
        if let official = info.officialPage, EngineURL.isWeb(official) {
            for stale in state.events where stale.watchId == watchId && stale.id != eventId && stale.officialURL.lowercased().hasPrefix("keyword:") {
                deleteEvent(stale.id)
            }
            if !EngineURL.isPortalSearch(official) {
                for stale in state.events where stale.watchId == watchId && stale.id != eventId && EngineURL.isPortalSearch(stale.officialURL) {
                    deleteEvent(stale.id)
                }
            }
        }

        var alerts: [AlertDict] = []
        if isNewEvent, let official = info.officialPage, !official.isEmpty {
            alerts.append(["type": "new_official_page", "event": eventTitle, "url": official])
        }
        alerts += upsertTicketLinks(eventId: eventId, links: info.ticketLinks)
        alerts += upsertRounds(eventId: eventId, eventTitle: eventTitle, rounds: rounds, now: now, today: today)
        for alert in alerts {
            logAlert(eventId: eventId, key: EngineText.stableHash("change|\(now)|\(Self.sortedPayload(alert))"), payload: alert, now: now)
        }
        for ticket in rounds {
            for alert in Self.lifecycleAlertsForRound(eventTitle: eventTitle, ticket: ticket, today: today) {
                let key = EngineText.stableHash(
                    [alert["type"]!, Self.ticketRoundKey(ticket, today: today), alert["field"]!, alert["date"]!].joined(separator: "|")
                )
                if logAlert(eventId: eventId, key: key, payload: alert, now: now) { alerts.append(alert) }
            }
        }
        return alerts
    }

    static func sourceConfidence(_ link: EngineLink) -> Int {
        if EngineURL.isActionableTicketLink(link.url, label: link.label) { return 90 }
        let haystack = "\(link.label) \(link.url)".pyLower
        if Engine.ticketLinkHints.contains(where: { haystack.pyContains($0.pyLower) }) { return 60 }
        return 40
    }

    private mutating func upsertTicketLinks(eventId: Int, links: [EngineLink]) -> [AlertDict] {
        var alerts: [AlertDict] = []
        for link in links where EngineURL.isActionableTicketLink(link.url, label: link.label) {
            let stored = LocalTicketLink(
                eventId: eventId, url: link.url, label: link.label, platform: EngineURL.sourceName(link.url),
                confidence: Self.sourceConfidence(link), provenance: EngineURL.provenance(link.url, label: link.label)
            )
            if let index = state.ticketLinks.firstIndex(where: { $0.eventId == eventId && $0.url == link.url }) {
                state.ticketLinks[index] = stored
            } else {
                state.ticketLinks.append(stored)
                alerts.append(["type": "new_ticket_link", "label": link.label, "url": link.url])
            }
        }
        return alerts
    }

    private mutating func upsertRounds(eventId: Int, eventTitle: String, rounds: [EngineRound], now: String, today: SimpleDate) -> [AlertDict] {
        var alerts: [AlertDict] = []
        var currentKeys = Set<String>()
        var currentPlatforms = Set<String>()
        for original in Extract.dedupeTicketRounds(rounds, today: today) {
            let ticket = Extract.normalizeTicketRound(original, today: today)
            let key = Self.ticketRoundKey(ticket, today: today)
            currentKeys.insert(key)
            currentPlatforms.insert(Extract.nonEmpty(ticket.platform) ?? ticket.source)
            let fields = Self.ticketRoundFields(ticket, today: today)
            if let index = state.rounds.firstIndex(where: { $0.eventId == eventId && $0.roundKey == key }) {
                // The server compares the stored raw columns; comparing the
                // same normalized fields on both sides avoids reporting a
                // change when only the fallback column was filled in.
                let previous = Self.ticketRoundFields(state.rounds[index].round, today: today)
                state.rounds[index].round = ticket
                state.rounds[index].updatedAt = now
                for (name, (old, new)) in zip(Self.roundFieldNames, zip(previous, fields)) where old != new {
                    alerts.append([
                        "type": "ticket_field_changed", "event": eventTitle, "round": ticket.name, "field": name,
                        "old": old ?? "", "new": new ?? "", "url": ticket.url,
                    ])
                }
            } else {
                state.rounds.append(LocalRound(eventId: eventId, roundKey: key, round: ticket, updatedAt: now))
                alerts.append(["type": "new_lottery_round", "event": eventTitle, "round": ticket.name, "url": ticket.url])
            }
        }
        // Prune rounds that vanished, only for platforms seen in this save so a
        // failed fetch cannot wipe a platform's earlier rounds.
        if !currentKeys.isEmpty && !currentPlatforms.isEmpty {
            state.rounds.removeAll { stored in
                stored.eventId == eventId
                    && currentPlatforms.contains(Extract.nonEmpty(stored.round.platform) ?? stored.round.source)
                    && !currentKeys.contains(stored.roundKey)
            }
        }
        return alerts
    }

    static func commaValues(_ value: String) -> [String] {
        value.components(separatedBy: ",").map(EngineText.clean).filter { !$0.isEmpty }.map { $0.pyLower }
    }

    static func watchMatchesBlocks(_ watch: LocalWatch, _ blocks: AppBlocks) -> Bool {
        let regions = commaValues(watch.preferredRegions)
        let venues = commaValues(watch.preferredVenues)
        if regions.isEmpty && venues.isEmpty { return true }
        let info = blocks.generalInfo
        let haystack = (info.eventDates + info.venues + [info.summary ?? ""]).joined(separator: " ").pyLower
        return regions.contains { haystack.pyContains($0) } || venues.contains { haystack.pyContains($0) }
    }

    static func filterAlertsForWatch(_ watch: LocalWatch, _ blocks: AppBlocks, _ alerts: [AlertDict]) -> [AlertDict] {
        let allowed = Set(commaValues(watch.alertPreferences.isEmpty ? Engine.defaultAlertPreferences : watch.alertPreferences))
        if !watchMatchesBlocks(watch, blocks) {
            return [[
                "type": "watch_filtered", "watch_id": String(watch.id), "keyword": watch.keyword,
                "reason": "preferred region/venue did not match",
            ]]
        }
        if allowed.isEmpty { return [] }
        return alerts.filter { allowed.contains(($0["type"] ?? "").pyLower) }
    }

    // MARK: API views (read_models.py)

    /// Ticket rounds of an event as the API shows them, statuses as of `today`.
    func roundModels(eventId: Int, today: SimpleDate) -> [TicketRound] {
        let stored = state.rounds.filter { $0.eventId == eventId && !EngineURL.isNoisy($0.round.url) }
        // SQL "ORDER BY platform, round_number, name" (NULLs first) ...
        let ordered = stored.enumerated().sorted { lhs, rhs in
            let left = lhs.element.round, right = rhs.element.round
            if (left.platform ?? "") != (right.platform ?? "") { return pyLess(left.platform ?? "", right.platform ?? "") }
            if left.roundNumber != right.roundNumber {
                guard let leftNumber = left.roundNumber else { return true }
                guard let rightNumber = right.roundNumber else { return false }
                return leftNumber < rightNumber
            }
            if left.name != right.name { return pyLess(left.name, right.name) }
            return lhs.offset < rhs.offset
        }.map(\.element)
        let models = ordered.map { stored -> TicketRound in
            let round = stored.round
            let status = Extract.computeTicketStatus(round, today: today)
            return TicketRound(
                name: round.name, platform: round.platform, platformLabel: ReadModels.platformLabel(round.platform),
                url: round.url, status: status,
                statusLabel: ReadModels.humanStatus(status), applicationStartAt: round.applicationStartAt,
                applicationEndAt: round.applicationEndAt, resultsDate: round.resultsDate, generalSaleDate: round.generalSaleDate,
                paymentEndAt: round.paymentEndAt, tradeStartAt: round.tradeStartAt, tradeEndAt: round.tradeEndAt,
                scheduleLabel: ReadModels.roundScheduleLabel(
                    applicationStart: round.applicationStartAt, applicationEnd: round.applicationEndAt, results: round.resultsDate,
                    paymentEnd: round.paymentEndAt, generalSale: round.generalSaleDate, tradeStart: round.tradeStartAt,
                    tradeEnd: round.tradeEndAt
                ),
                confidence: round.confidence, roundType: round.roundType, roundTypeLabel: ReadModels.roundTypeLabel(round.roundType),
                membershipRequired: round.membershipRequired, membershipLabel: ReadModels.membershipLabel(round.membershipRequired),
                evidence: round.evidence, roundKey: stored.roundKey
            )
        }
        // ... then Python's stable sort by latest date, platform, name.
        return models.enumerated().sorted { lhs, rhs in
            let left = Self.latestOrdinal(lhs.element), right = Self.latestOrdinal(rhs.element)
            if left != right { return left > right }
            if (lhs.element.platform ?? "") != (rhs.element.platform ?? "") { return pyLess(lhs.element.platform ?? "", rhs.element.platform ?? "") }
            if (lhs.element.name ?? "") != (rhs.element.name ?? "") { return pyLess(lhs.element.name ?? "", rhs.element.name ?? "") }
            return lhs.offset < rhs.offset
        }.map(\.element)
    }

    static func latestOrdinal(_ round: TicketRound) -> Int {
        [round.applicationStartAt, round.applicationEndAt, round.resultsDate, round.generalSaleDate, round.paymentEndAt,
         round.tradeStartAt, round.tradeEndAt].compactMap { SimpleDate.parseISO($0) }.map(\.ordinal).max() ?? 0
    }

    static func matchReasons(keyword: String, title: String, summary: String?, dates: [String], venues: [String],
                             sources: [WatchSource], rounds: [TicketRound]) -> [String] {
        var reasons: [String] = []
        let keyword = EngineText.clean(keyword)
        let dates = dates.map(EngineText.clean).filter { !$0.isEmpty }
        let venues = venues.map(EngineText.clean).filter { !$0.isEmpty }
        let haystack = [EngineText.clean(title), EngineText.clean(summary ?? ""), dates.joined(separator: " "), venues.joined(separator: " ")]
            .joined(separator: " ").pyLower
        if !keyword.isEmpty && haystack.pyContains(keyword.pyLower) { reasons.append("keyword match: \(keyword)") }
        else if !keyword.isEmpty { reasons.append("tracked keyword: \(keyword)") }
        if let date = dates.first { reasons.append("date clue: \(date)") }
        if let venue = venues.first { reasons.append("venue clue: \(venue)") }
        let publicCount = sources.filter { !$0.privateNote }.count
        let privateCount = sources.filter(\.privateNote).count
        if publicCount > 0 { reasons.append("manual public source: \(publicCount)") }
        if privateCount > 0 { reasons.append("private source note: \(privateCount)") }
        if !rounds.isEmpty {
            let bestConfidence = rounds.map { $0.confidence ?? 0 }.max() ?? 0
            let platforms = Set(rounds.compactMap(\.platform).filter { !$0.isEmpty }).sorted(by: pyLess)
            let urgent = rounds.compactMap(\.status).filter { Engine.upcomingStatusOrder[$0] != nil }
            if !platforms.isEmpty { reasons.append("ticket platforms: \(platforms.prefix(3).joined(separator: ", "))") }
            if bestConfidence > 0 { reasons.append("source confidence: \(bestConfidence)") }
            if let status = urgent.first { reasons.append("ticket status: \(status)") }
        }
        if reasons.isEmpty { reasons.append("saved local event") }
        return reasons
    }

    func eventModels(limit: Int = 50, includeMuted: Bool = false, today: SimpleDate) -> [EventSummary] {
        let watchesByID = Dictionary(uniqueKeysWithValues: state.watches.map { ($0.id, $0) })
        let rows = state.events
            .filter { event in
                guard let watch = watchesByID[event.watchId] else { return false }
                return includeMuted || !watch.muted
            }
            .enumerated()
            .sorted { $0.element.updatedAt != $1.element.updatedAt ? $0.element.updatedAt > $1.element.updatedAt : $0.offset < $1.offset }
            .prefix(limit)
            .map(\.element)

        var summaries: [EventSummary] = []
        var recommendable: [Int: Bool] = [:]
        for event in rows {
            let watch = watchesByID[event.watchId]!
            let sources = state.watchSources
                .filter { $0.watchId == event.watchId && (includeMuted || !$0.muted) }
                .sorted { $0.id < $1.id }
                .map(sourceModel)
            let rounds = roundModels(eventId: event.id, today: today)
            let links = state.ticketLinks
                .filter { $0.eventId == event.id && EngineURL.isActionableTicketLink($0.url, label: $0.label) }
                .enumerated()
                .sorted { lhs, rhs in
                    if lhs.element.confidence != rhs.element.confidence { return lhs.element.confidence > rhs.element.confidence }
                    if lhs.element.label != rhs.element.label { return pyLess(lhs.element.label, rhs.element.label) }
                    return lhs.offset < rhs.offset
                }
                .map { TicketLink(label: $0.element.label, url: $0.element.url, platform: $0.element.platform,
                                  confidence: $0.element.confidence, provenance: $0.element.provenance) }
            // The stored status is from the last check; re-derive the
            // round-dependent part so an open window shows up without a re-check.
            var status = event.status
            if rounds.contains(where: { Self.openStatuses.contains($0.status ?? "") }) { status = "lottery_open" }
            else if !rounds.isEmpty { status = "lottery_found" }
            let cleanVenues = event.venues.map(EngineText.clean).filter { !$0.isEmpty }
            let cleanDates = event.eventDates.map(EngineText.clean).filter { !$0.isEmpty }
            let locations = ReadModels.tourStops(venues: cleanVenues, eventDates: cleanDates)
                .filter { !$0.city.isEmpty || !$0.venue.isEmpty }
                .map { EventLocation(location: $0.city.isEmpty ? $0.venue : $0.city, city: $0.city, venue: $0.venue, date: $0.date) }
            summaries.append(EventSummary(
                id: event.id, watchId: event.watchId, keyword: watch.keyword, watchKind: watch.kind, title: event.title,
                status: status, statusLabel: ReadModels.humanEventStatus(status), officialUrl: event.officialURL,
                summary: event.summary, eventDates: event.eventDates, venues: event.venues, eventLocations: locations,
                ticketRules: event.ticketRules, ticketPrices: event.ticketPrices, organizers: event.organizers,
                lineup: event.lineup, updatedAt: event.updatedAt,
                venueLabel: ReadModels.venueLabel(venues: event.venues, title: event.title),
                matchReasons: Self.matchReasons(keyword: watch.keyword, title: event.title, summary: event.summary,
                                                dates: event.eventDates, venues: event.venues, sources: sources, rounds: rounds),
                relatedEvents: [], ticketLinks: links, manualSources: sources, rounds: rounds
            ))
            let hasSchedule = !cleanDates.isEmpty || rounds.contains { round in
                [round.applicationStartAt, round.applicationEndAt, round.resultsDate, round.paymentEndAt,
                 round.generalSaleDate, round.tradeStartAt, round.tradeEndAt].contains { !EngineText.clean($0 ?? "").isEmpty }
            }
            recommendable[event.id] = !watch.muted && EngineURL.isPublicFetch(event.officialURL) && hasSchedule
        }
        return Self.attachRelatedEvents(summaries, recommendable: recommendable)
    }

    private static func factMap(_ values: [String]?) -> [String: String] {
        var map: [String: String] = [:]
        for value in values ?? [] {
            let clean = EngineText.clean(value)
            if !clean.isEmpty { map[clean.lowercased()] = clean }
        }
        return map
    }

    static func attachRelatedEvents(_ events: [EventSummary], recommendable: [Int: Bool], limit: Int = 3) -> [EventSummary] {
        events.map { source in
            var ranked: [(score: Int, updated: String, candidate: EventSummary, reasons: [String], index: Int)] = []
            if recommendable[source.id] == true && source.watchKind == Engine.watchKindEvent {
                for (index, candidate) in events.enumerated() where candidate.id != source.id && recommendable[candidate.id] == true {
                    var score = 0
                    var reasons: [String] = []
                    for (sourceValues, candidateValues, label, weight) in [
                        (source.organizers, candidate.organizers, "Shared organizer", 4),
                        (source.lineup, candidate.lineup, "Shared performer", 3),
                        (source.venues, candidate.venues, "Shared venue", 2),
                    ] {
                        let sourceMap = factMap(sourceValues), candidateMap = factMap(candidateValues)
                        let shared = Set(sourceMap.keys).intersection(candidateMap.keys).sorted(by: pyLess)
                        if let first = shared.first {
                            score += weight * shared.count
                            reasons.append("\(label): \(sourceMap[first]!)")
                        }
                    }
                    let sourceKeyword = EngineText.clean(source.keyword ?? "").lowercased()
                    if !sourceKeyword.isEmpty && sourceKeyword == EngineText.clean(candidate.keyword ?? "").lowercased() {
                        score += 2
                        reasons.append("Same tracked event: \(source.keyword ?? "")")
                    }
                    if score > 0 { ranked.append((score, candidate.updatedAt ?? "", candidate, reasons, index)) }
                }
            }
            // Python: sort by (score, updated_at) descending, stable.
            ranked.sort { lhs, rhs in
                if lhs.score != rhs.score { return lhs.score > rhs.score }
                if lhs.updated != rhs.updated { return pyLess(rhs.updated, lhs.updated) }
                return lhs.index < rhs.index
            }
            let related = ranked.prefix(limit).map {
                RelatedEventSummary(
                    id: $0.candidate.id, title: $0.candidate.title, officialUrl: $0.candidate.officialUrl,
                    eventDate: $0.candidate.eventDates?.first ?? "", venueLabel: $0.candidate.venueLabel,
                    statusLabel: $0.candidate.statusLabel, recommendationReasons: Array($0.reasons.prefix(3))
                )
            }
            return EventSummary(
                id: source.id, watchId: source.watchId, keyword: source.keyword, watchKind: source.watchKind, title: source.title,
                status: source.status, statusLabel: source.statusLabel, officialUrl: source.officialUrl, summary: source.summary,
                eventDates: source.eventDates, venues: source.venues, eventLocations: source.eventLocations,
                ticketRules: source.ticketRules, ticketPrices: source.ticketPrices, organizers: source.organizers,
                lineup: source.lineup, updatedAt: source.updatedAt, venueLabel: source.venueLabel, matchReasons: source.matchReasons,
                relatedEvents: related, ticketLinks: source.ticketLinks, manualSources: source.manualSources, rounds: source.rounds
            )
        }
    }

    static func upcomingRelevantDate(_ round: TicketRound) -> String {
        func first(_ values: String?...) -> String { values.compactMap { $0 }.first { !$0.isEmpty } ?? "" }
        switch round.status ?? "unknown" {
        case "closing_soon", "open", "upcoming": return first(round.applicationEndAt, round.applicationStartAt)
        case "results_today": return round.resultsDate ?? ""
        case "payment_due": return round.paymentEndAt ?? ""
        case "general_sale_soon": return round.generalSaleDate ?? ""
        default:
            return first(round.applicationStartAt, round.applicationEndAt, round.resultsDate, round.paymentEndAt, round.generalSaleDate)
        }
    }

    func upcomingModels(limit: Int = 50, today: SimpleDate) -> [UpcomingItem] {
        var rows: [UpcomingItem] = []
        for event in eventModels(limit: 500, today: today) where event.watchKind == Engine.watchKindEvent {
            for round in event.rounds {
                let status = round.status ?? "unknown"
                guard Engine.upcomingStatusOrder[status] != nil, status != "closed", status != "unknown" else { continue }
                rows.append(UpcomingItem(
                    eventId: event.id, eventTitle: event.title, watchId: event.watchId, watchKind: event.watchKind,
                    platform: round.platform, roundName: round.name, status: status, statusLabel: ReadModels.humanStatus(status),
                    relevantDate: Self.upcomingRelevantDate(round), url: round.url, matchReasons: event.matchReasons ?? []
                ))
            }
        }
        return rows.enumerated().sorted { lhs, rhs in
            let left = lhs.element, right = rhs.element
            let leftOrder = Engine.upcomingStatusOrder[left.status ?? "unknown"] ?? 99
            let rightOrder = Engine.upcomingStatusOrder[right.status ?? "unknown"] ?? 99
            if leftOrder != rightOrder { return leftOrder < rightOrder }
            let leftDate = (left.relevantDate ?? "").isEmpty ? "9999-12-31" : left.relevantDate!
            let rightDate = (right.relevantDate ?? "").isEmpty ? "9999-12-31" : right.relevantDate!
            if leftDate != rightDate { return pyLess(leftDate, rightDate) }
            if (left.eventTitle ?? "") != (right.eventTitle ?? "") { return pyLess(left.eventTitle ?? "", right.eventTitle ?? "") }
            return lhs.offset < rhs.offset
        }.prefix(limit).map(\.element)
    }

    func alertModel(_ payload: AlertDict, alertId: Int? = nil, eventId: Int? = nil, createdAt: String? = nil) -> AlertPayload {
        let event = state.events.first { $0.id == eventId }
        let watch = event.flatMap { event in state.watches.first { $0.id == event.watchId } }
        let type = payload["type"] ?? ""
        return AlertPayload(
            alertId: alertId, eventId: eventId, eventTitle: event?.title, watchId: watch?.id, watchKeyword: watch?.keyword,
            watchKind: watch?.kind, watchMuted: watch?.muted, type: type, typeLabel: ReadModels.humanAlertType(type),
            event: payload["event"], keyword: payload["keyword"], round: payload["round"], label: payload["label"],
            createdAt: createdAt
        )
    }

    func recentAlerts(limit: Int = 50) -> [AlertPayload] {
        guard limit > 0 else { return [] }
        let watchesByID = Dictionary(uniqueKeysWithValues: state.watches.map { ($0.id, $0) })
        let eventsByID = Dictionary(uniqueKeysWithValues: state.events.map { ($0.id, $0) })
        return state.alerts
            .filter { alert in
                guard let eventId = alert.eventId, let event = eventsByID[eventId], let watch = watchesByID[event.watchId] else { return false }
                return !watch.muted
            }
            .sorted { $0.createdAt != $1.createdAt ? $0.createdAt > $1.createdAt : $0.id > $1.id }
            .prefix(limit)
            .map { alertModel($0.payload, alertId: $0.id, eventId: $0.eventId, createdAt: $0.createdAt) }
    }

    func health(version: String?, build: Int?) -> HealthSummary {
        let active = state.watches.filter { !$0.muted }
        return HealthSummary(
            app: "chusennote", version: version, build: build, status: "ok", schemaVersion: state.version,
            trackedArtists: active.filter { $0.kind == Engine.watchKindArtist }.count,
            trackedEvents: active.filter { $0.kind == Engine.watchKindEvent }.count,
            savedEvents: state.events.count,
            manualSources: listWatchSources().count,
            alerts: state.alerts.count
        )
    }

    // MARK: Reminders (notifications.py)

    func subscriptionModel(_ subscription: LocalSubscription) -> NotificationSubscription {
        NotificationSubscription(
            id: subscription.id, watchId: subscription.watchId, scope: subscription.scope, location: subscription.location,
            roundKey: subscription.roundKey, channels: subscription.channels, leadDays: subscription.leadDays, enabled: subscription.enabled
        )
    }

    func listSubscriptions() -> [NotificationSubscription] {
        state.subscriptions.sorted { $0.id < $1.id }.map(subscriptionModel)
    }

    @discardableResult
    mutating func addSubscription(watch identifier: String, scope: String, location: String = "", roundKey: String = "",
                                  channels: String = Engine.defaultNotifyChannels, leadDays: String = "7,1,0") throws -> NotificationSubscription {
        guard Engine.notifyScopes.contains(scope) else { throw LocalStoreError("Unknown notification scope: \(scope)") }
        let requested = orderedUnique(channels.components(separatedBy: ",").map { EngineText.clean($0).pyLower }.filter { !$0.isEmpty })
        if let unknown = requested.first(where: { !Engine.notifyChannels.contains($0) }) {
            throw LocalStoreError("Unknown notification channel: \(unknown)")
        }
        let channelText = requested.isEmpty ? Engine.defaultNotifyChannels : requested.joined(separator: ",")
        let leads = leadDays.components(separatedBy: ",").map(EngineText.clean)
        if leads.contains(where: { !$0.isEmpty && !($0.allSatisfy(\.isNumber)) }) {
            throw LocalStoreError("Reminder lead days must be comma-separated non-negative integers")
        }
        let normalizedLeads = orderedUnique(leads.filter { !$0.isEmpty }.compactMap { Int($0).map(String.init) })
        let leadText = normalizedLeads.isEmpty ? Engine.defaultLeadDays.map(String.init).joined(separator: ",") : normalizedLeads.joined(separator: ",")
        guard let watchIndex = resolveWatch(identifier) else { throw LocalStoreError("Watch not found: \(identifier)") }
        let watchId = state.watches[watchIndex].id
        if let index = state.subscriptions.firstIndex(where: {
            $0.watchId == watchId && $0.scope == scope && $0.location == location && $0.roundKey == roundKey
        }) {
            state.subscriptions[index].channels = channelText
            state.subscriptions[index].leadDays = leadText
            state.subscriptions[index].enabled = true
            return subscriptionModel(state.subscriptions[index])
        }
        let subscription = LocalSubscription(
            id: nextID("subscriptions"), watchId: watchId, scope: scope, location: location, roundKey: roundKey,
            channels: channelText, leadDays: leadText, enabled: true
        )
        state.subscriptions.append(subscription)
        return subscriptionModel(subscription)
    }

    mutating func removeSubscription(id: Int) -> Bool {
        let before = state.subscriptions.count
        state.subscriptions.removeAll { $0.id == id }
        return state.subscriptions.count != before
    }

    struct DueOccasion {
        var subscription: LocalSubscription
        var occasion: ReadModels.Occasion
        var lead: Int
        var daysUntil: Int
        var key: String
    }

    /// Every (subscription, occasion, lead day) still ahead of `today`,
    /// keyed like the server's notification log.
    func reminderOccasions(today: SimpleDate) -> [DueOccasion] {
        let subscriptions = state.subscriptions.filter(\.enabled)
        guard !subscriptions.isEmpty else { return [] }
        let events = Dictionary(grouping: eventModels(limit: 500, today: today), by: \.watchId)
        var due: [DueOccasion] = []
        for subscription in subscriptions {
            let leads = ReadModels.parseLeadDays(subscription.leadDays)
            for event in events[subscription.watchId] ?? [] {
                for occasion in ReadModels.subscriptionOccasions(
                    scope: subscription.scope, location: subscription.location, roundKey: subscription.roundKey, event: event
                ) {
                    guard let date = SimpleDate.parseISO(occasion.date), !(date < today) else { continue }
                    let daysUntil = today.days(until: date)
                    for lead in leads {
                        let key = EngineText.stableHash([
                            String(subscription.id), occasion.field, occasion.subject, occasion.location, occasion.date, String(lead),
                        ].joined(separator: "|"))
                        due.append(DueOccasion(subscription: subscription, occasion: occasion, lead: lead, daysUntil: daysUntil, key: key))
                    }
                }
            }
        }
        return due
    }

    /// Records reminders that are due and returns them (`run_notifications`).
    /// Unlike the server, which only runs on the exact day, a reminder whose
    /// day passed while the app was closed is still recorded once (with the
    /// days actually left), as long as its date has not gone by.
    mutating func runNotifications(now: String, today: SimpleDate) -> [NotificationFeedItem] {
        let recorded = Set(state.notifications.map(\.key))
        // For each occasion, only the latest lead whose day has arrived.
        var best: [String: DueOccasion] = [:]
        for item in reminderOccasions(today: today) where item.lead >= item.daysUntil {
            let occasionID = "\(item.subscription.id)|\(item.occasion.field)|\(item.occasion.subject)|\(item.occasion.location)|\(item.occasion.date)"
            if let existing = best[occasionID], existing.lead <= item.lead { continue }
            best[occasionID] = item
        }
        var delivered: [NotificationFeedItem] = []
        for item in best.values.sorted(by: { ($0.occasion.date, $0.key) < ($1.occasion.date, $1.key) }) where !recorded.contains(item.key) {
            let (title, body) = ReadModels.notificationHeadline(
                label: item.occasion.label, subject: item.occasion.subject, location: item.occasion.location,
                date: item.occasion.date, eventTitle: item.occasion.eventTitle, leadDays: item.daysUntil
            )
            let record = LocalNotification(
                id: nextID("notifications"), key: item.key, subscriptionId: item.subscription.id, eventId: item.occasion.eventId,
                channels: item.subscription.channels, title: title, body: body, eventTitle: item.occasion.eventTitle,
                subject: item.occasion.subject, location: item.occasion.location, label: item.occasion.label,
                field: item.occasion.field, date: item.occasion.date, leadDays: item.daysUntil, url: item.occasion.url, createdAt: now
            )
            state.notifications.append(record)
            delivered.append(Self.feedItem(record))
        }
        if state.notifications.count > Self.maxNotifications {
            state.notifications.removeFirst(state.notifications.count - Self.maxNotifications)
        }
        return delivered
    }

    /// Reminders to schedule as local notifications: lead days still ahead.
    func futureReminders(today: SimpleDate) -> [ScheduledReminder] {
        let recorded = Set(state.notifications.map(\.key))
        return reminderOccasions(today: today)
            .filter { $0.lead < $0.daysUntil && $0.subscription.channels.components(separatedBy: ",").contains("push") && !recorded.contains($0.key) }
            .compactMap { item in
                guard let date = SimpleDate.parseISO(item.occasion.date) else { return nil }
                let (title, body) = ReadModels.notificationHeadline(
                    label: item.occasion.label, subject: item.occasion.subject, location: item.occasion.location,
                    date: item.occasion.date, eventTitle: item.occasion.eventTitle, leadDays: item.lead
                )
                return ScheduledReminder(key: item.key, fireDate: date.adding(days: -item.lead), title: title, body: body, eventId: item.occasion.eventId)
            }
            .sorted { ($0.fireDate.ordinal, $0.key) < ($1.fireDate.ordinal, $1.key) }
    }

    static func feedItem(_ record: LocalNotification) -> NotificationFeedItem {
        NotificationFeedItem(
            title: record.title, body: record.body, eventId: record.eventId, eventTitle: record.eventTitle, subject: record.subject,
            location: record.location, label: record.label, field: record.field, date: record.date, leadDays: record.leadDays,
            url: record.url, channel: record.channels, createdAt: record.createdAt
        )
    }

    func notificationFeed(limit: Int = 100) -> [NotificationFeedItem] {
        state.notifications.sorted { $0.id > $1.id }.prefix(limit).map(Self.feedItem)
    }
}
