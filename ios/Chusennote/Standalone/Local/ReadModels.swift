import Foundation

// Port of the label and reminder helpers in chusennote/read_models.py and
// chusennote/notifications.py, shared by LocalStore's API views.

enum ReadModels {
    static let tourCityKeywords = [
        "東京", "大阪", "名古屋", "福岡", "札幌", "仙台", "横浜", "京都", "神戸", "広島",
        "金沢", "静岡", "北海道", "愛知", "兵庫", "群馬", "埼玉", "千葉", "神奈川", "新潟",
    ]
    static let venueCityHints: [(String, String)] = [
        ("御園座", "名古屋"), ("梅田", "大阪"), ("有明", "東京"), ("EXシアター", "東京"),
        ("日生劇場", "東京"), ("帝国劇場", "東京"), ("博多座", "福岡"), ("南座", "京都"),
        ("シアターBRAVA", "大阪"), ("オリックス", "大阪"), ("キャナルシティ", "福岡"),
    ]
    static let unspecifiedLocation = "公演共通 (all performances)"

    static let statusLabels = [
        "closing_soon": "Closing soon",
        "results_today": "Results today",
        "payment_due": "Payment due",
        "general_sale_soon": "General sale soon",
        "open": "Open now",
        "trade_open": "Resale open",
        "trade_closing_soon": "Resale closing soon",
        "upcoming": "Upcoming",
        "closed": "Closed",
    ]
    static let eventStatusLabels = [
        "watching": "Watching",
        "official_found": "Official page found",
        "ticket_links_found": "Ticket links found",
        "lottery_found": "Ticket rounds found",
        "lottery_open": "Ticket window open",
    ]
    static let alertTypeLabels = [
        "new_official_page": "Official page found",
        "new_ticket_link": "Ticket link found",
        "new_lottery_round": "New ticket round",
        "ticket_field_changed": "Ticket details changed",
        "lottery_opened": "Lottery opened",
        "lottery_closing_soon": "Lottery closing soon",
        "results_today": "Results today",
        "payment_due_soon": "Payment due soon",
        "general_sale_soon": "General sale soon",
        "trade_opened": "Official resale opened",
        "trade_closing_soon": "Official resale closing soon",
        "watch_failed": "Watch check failed",
        "watch_filtered": "Watch filtered",
    ]
    static let roundTypeLabels = [
        "fc": "Fan club",
        "general": "General sale",
        "trade": "Resale",
        "official": "Official",
        "platform": "Platform presale",
    ]
    static let membershipLabels = ["yes": "Membership required", "no": "No membership needed"]
    /// The names the ticket sites go by, for the engine's platform keys.
    static let platformLabels = [
        "pia": "チケットぴあ", "eplus": "イープラス", "lawson": "ローチケ", "rakuten": "楽天チケット",
        "ticketboard": "チケボ", "cnplayguide": "CNプレイガイド", "toho-navi": "東宝ナビザーブ", "tv-asahi-ticket": "テレ朝チケット",
    ]

    static func cityForText(_ text: String) -> String {
        if let city = tourCityKeywords.first(where: { text.pyContains($0) }) { return city }
        return venueCityHints.first(where: { text.pyContains($0.0) })?.1 ?? ""
    }

    static func detectRoundLocation(name rawName: String?, evidence: String?, venues: [String]) -> String {
        let name = EngineText.clean(rawName ?? "")
        let haystack = "\(name) \(EngineText.clean(evidence ?? ""))"
        let city = cityForText(haystack)
        if !city.isEmpty { return city }
        for venue in venues where !venue.isEmpty && haystack.pyContains(venue) {
            let venueCity = cityForText(venue)
            return venueCity.isEmpty ? venue : venueCity
        }
        if name.pyContains("追加公演") { return "追加公演" }
        return ""
    }

    static func tourStops(venues: [String], eventDates: [String]) -> [(city: String, venue: String, date: String)] {
        venues.enumerated().map { index, venue in
            (cityForText(venue), venue, index < eventDates.count ? eventDates[index] : "")
        }
    }

    static func humanStatus(_ status: String?) -> String { statusLabels[status ?? ""] ?? "" }
    static func humanEventStatus(_ status: String?) -> String { eventStatusLabels[status ?? ""] ?? "" }

    static func humanAlertType(_ alertType: String?) -> String {
        let code = EngineText.clean(alertType ?? "")
        if code.isEmpty { return "" }
        if let label = alertTypeLabels[code] { return label }
        // Python str.capitalize(): first character upper, the rest lower.
        let spaced = code.replacingOccurrences(of: "_", with: " ")
        return spaced.prefix(1).uppercased() + spaced.dropFirst().lowercased()
    }

    static func roundTypeLabel(_ value: String?) -> String { roundTypeLabels[value ?? ""] ?? "" }
    static func membershipLabel(_ value: String?) -> String { membershipLabels[value ?? ""] ?? "" }
    static func platformLabel(_ value: String?) -> String { platformLabels[value ?? ""] ?? "" }

    static func roundScheduleLabel(
        applicationStart: String?, applicationEnd: String?, results: String?, paymentEnd: String?,
        generalSale: String?, tradeStart: String?, tradeEnd: String?
    ) -> String {
        func text(_ value: String?) -> String { EngineText.clean(value ?? "") }
        var parts: [String] = []
        let start = text(applicationStart), end = text(applicationEnd)
        if !start.isEmpty && !end.isEmpty { parts.append("Apply \(start) – \(end)") }
        else if !start.isEmpty { parts.append("Apply from \(start)") }
        else if !end.isEmpty { parts.append("Apply by \(end)") }
        if !text(results).isEmpty { parts.append("Results \(text(results))") }
        if !text(paymentEnd).isEmpty { parts.append("Pay by \(text(paymentEnd))") }
        if !text(generalSale).isEmpty { parts.append("Sale \(text(generalSale))") }
        let tradeStartText = text(tradeStart), tradeEndText = text(tradeEnd)
        if !tradeStartText.isEmpty && !tradeEndText.isEmpty { parts.append("Resale \(tradeStartText) – \(tradeEndText)") }
        else if !tradeStartText.isEmpty { parts.append("Resale from \(tradeStartText)") }
        else if !tradeEndText.isEmpty { parts.append("Resale by \(tradeEndText)") }
        return parts.joined(separator: " · ")
    }

    private static let tourTitleRE = PyRegex(#"\bTOUR\b|ツアー|\d+\s*-?\s*CITY"#, ignoreCase: true)

    static func venueLabel(venues rawVenues: [String], title: String?) -> String {
        let venues = rawVenues.map(EngineText.clean).filter { !$0.isEmpty }
        if !venues.isEmpty { return venues.prefix(3).joined(separator: "; ") }
        if tourTitleRE.search(EngineText.clean(title ?? "")) != nil { return "Multiple cities" }
        return "—"
    }

    // MARK: Reminders

    static let notifyDateFields: [(String, String)] = [
        ("application_start_at", "Lottery application opens"),
        ("application_end_at", "Lottery application closes"),
        ("results_date", "Lottery results announced"),
        ("payment_end_at", "Payment deadline"),
        ("general_sale_date", "General sale"),
        ("trade_start_at", "Official resale opens"),
        ("trade_end_at", "Official resale closes"),
    ]

    struct Occasion: Equatable {
        var eventId: Int
        var eventTitle: String?
        var location: String
        var label: String
        var field: String
        var date: String
        var subject: String
        var url: String
        var kind: String
    }

    static func roundDate(_ round: TicketRound, _ field: String) -> String? {
        switch field {
        case "application_start_at": return round.applicationStartAt
        case "application_end_at": return round.applicationEndAt
        case "results_date": return round.resultsDate
        case "payment_end_at": return round.paymentEndAt
        case "general_sale_date": return round.generalSaleDate
        case "trade_start_at": return round.tradeStartAt
        case "trade_end_at": return round.tradeEndAt
        default: return nil
        }
    }

    static func firstISODate(_ text: String) -> String? {
        for found in Engine.dateRE.finditer(text) {
            if let iso = Extract.normalizedISODate(found.group(0)) { return iso }
        }
        return nil
    }

    static func subscriptionOccasions(scope: String, location subscriptionLocation: String, roundKey: String, event: EventSummary) -> [Occasion] {
        let venues = (event.venues ?? []).filter { !$0.isEmpty }
        var occasions: [Occasion] = []
        func base(_ location: String, _ label: String, _ field: String, _ date: String, _ subject: String, _ url: String, _ kind: String) -> Occasion {
            Occasion(
                eventId: event.id, eventTitle: event.title, location: location, label: label, field: field, date: date,
                subject: subject, url: url.isEmpty ? (event.officialUrl ?? "") : url, kind: kind
            )
        }
        for round in event.rounds {
            if scope == Engine.notifyScopeRound && round.roundKey != roundKey { continue }
            let detected = detectRoundLocation(name: round.name, evidence: round.evidence, venues: venues)
            let location = detected.isEmpty ? unspecifiedLocation : detected
            if scope == Engine.notifyScopeEventLocation && !subscriptionLocation.isEmpty && location != subscriptionLocation { continue }
            for (field, label) in notifyDateFields {
                guard let value = roundDate(round, field), !value.isEmpty else { continue }
                let subject = (round.name ?? "").isEmpty ? "Ticket round" : round.name!
                occasions.append(base(location, label, field, value, subject, round.url ?? "", "lottery"))
            }
        }
        if [Engine.notifyScopeArtistAll, Engine.notifyScopeEventAll, Engine.notifyScopeEventLocation].contains(scope) {
            let stops = tourStops(venues: venues, eventDates: event.eventDates ?? [])
            if !stops.isEmpty {
                for stop in stops {
                    let location = stop.city.isEmpty ? stop.venue : stop.city
                    if scope == Engine.notifyScopeEventLocation && !subscriptionLocation.isEmpty && location != subscriptionLocation {
                        continue
                    }
                    if let iso = firstISODate(stop.date) {
                        occasions.append(base(location, "Performance date", "show", iso, stop.venue, "", "show"))
                    }
                }
            } else {
                for dateText in event.eventDates ?? [] {
                    if let iso = firstISODate(dateText) {
                        occasions.append(base("", "Performance date", "show", iso, event.title ?? "", "", "show"))
                    }
                }
            }
        }
        return occasions
    }

    static func parseLeadDays(_ text: String) -> [Int] {
        var days: [Int] = []
        for part in text.components(separatedBy: ",") {
            let value = part.trimmingCharacters(in: .whitespaces)
            if !value.isEmpty, value.allSatisfy(\.isASCII), let number = Int(value), number >= 0, !days.contains(number) {
                days.append(number)
            }
        }
        return days.isEmpty ? [0] : days
    }

    static func notificationHeadline(label: String, subject: String, location: String, date: String, eventTitle: String?, leadDays: Int) -> (String, String) {
        let when = leadDays == 0 ? "today" : "in \(leadDays) day\(leadDays != 1 ? "s" : "")"
        let suffix = !location.isEmpty && location != unspecifiedLocation ? " (\(location))" : ""
        // Python formats None as "None"; an event title is always present here.
        return ("\(label) \(when)", "\(subject)\(suffix) — \(date) · \(eventTitle ?? "None")")
    }
}
