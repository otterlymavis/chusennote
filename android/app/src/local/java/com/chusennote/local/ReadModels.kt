package com.chusennote.local

import com.chusennote.engine.Engine
import com.chusennote.engine.EngineText
import com.chusennote.engine.Extract
import com.chusennote.engine.PyRegex
import com.chusennote.engine.pyContains
import com.chusennote.engine.pyLower
import org.json.JSONArray
import org.json.JSONObject

// The API's JSON shapes (what the server's read_models.py returns), plus the
// label and reminder helpers from read_models.py and notifications.py.

internal fun JSONObject.putOpt2(key: String, value: Any?): JSONObject = put(key, value ?: JSONObject.NULL)

internal fun strings(values: List<String>): JSONArray = JSONArray().also { array -> values.forEach { array.put(it) } }

internal fun <T> jsonArray(values: List<T>, transform: (T) -> JSONObject): JSONArray =
    JSONArray().also { array -> values.forEach { array.put(transform(it)) } }

data class WatchModel(
    val id: Int, val keyword: String, val kind: String, val tags: String, val preferredRegions: String,
    val preferredVenues: String, val alertPreferences: String, val muted: Boolean, val lastCheckedAt: String?,
) {
    fun toJSON(): JSONObject = JSONObject()
        .put("id", id).put("keyword", keyword).put("kind", kind).put("tags", tags)
        .put("preferred_regions", preferredRegions).put("preferred_venues", preferredVenues)
        .put("alert_preferences", alertPreferences).put("muted", muted).putOpt2("last_checked_at", lastCheckedAt)
}

data class WatchSourceModel(
    val id: Int, val watchId: Int, val url: String, val label: String, val platform: String,
    val privateNote: Boolean, val muted: Boolean,
) {
    fun toJSON(): JSONObject = JSONObject()
        .put("id", id).put("watch_id", watchId).put("url", url).put("label", label).put("platform", platform)
        .put("private_note", privateNote).put("muted", muted)
}

data class TicketRoundModel(
    val name: String, val platform: String?, val platformLabel: String = "", val url: String, val status: String, val statusLabel: String,
    val applicationStartAt: String?, val applicationEndAt: String?, val resultsDate: String?, val generalSaleDate: String?,
    val paymentEndAt: String?, val tradeStartAt: String?, val tradeEndAt: String?, val scheduleLabel: String,
    val confidence: Int, val roundType: String, val roundTypeLabel: String, val membershipRequired: String,
    val membershipLabel: String, val evidence: String, val roundKey: String,
) {
    fun toJSON(): JSONObject = JSONObject()
        .put("name", name).putOpt2("platform", platform).put("platform_label", platformLabel).put("url", url).put("status", status).put("status_label", statusLabel)
        .putOpt2("application_start_at", applicationStartAt).putOpt2("application_end_at", applicationEndAt)
        .putOpt2("results_date", resultsDate).putOpt2("general_sale_date", generalSaleDate)
        .putOpt2("payment_end_at", paymentEndAt).putOpt2("trade_start_at", tradeStartAt).putOpt2("trade_end_at", tradeEndAt)
        .put("schedule_label", scheduleLabel).put("confidence", confidence).put("round_type", roundType)
        .put("round_type_label", roundTypeLabel).put("membership_required", membershipRequired)
        .put("membership_label", membershipLabel).put("evidence", evidence).put("round_key", roundKey)
}

data class TicketLinkModel(val label: String, val url: String, val platform: String, val confidence: Int, val provenance: String) {
    fun toJSON(): JSONObject = JSONObject()
        .put("label", label).put("url", url).put("platform", platform).put("confidence", confidence).put("provenance", provenance)
}

data class EventLocationModel(val location: String, val city: String, val venue: String, val date: String) {
    fun toJSON(): JSONObject = JSONObject().put("location", location).put("city", city).put("venue", venue).put("date", date)
}

data class RelatedEventModel(
    val id: Int, val title: String, val officialUrl: String, val eventDate: String, val venueLabel: String,
    val statusLabel: String, val recommendationReasons: List<String>,
) {
    fun toJSON(): JSONObject = JSONObject()
        .put("id", id).put("title", title).put("official_url", officialUrl).put("event_date", eventDate)
        .put("venue_label", venueLabel).put("status_label", statusLabel).put("recommendation_reasons", strings(recommendationReasons))
}

data class EventSummaryModel(
    val id: Int, val watchId: Int, val keyword: String, val watchKind: String, val title: String, val status: String,
    val statusLabel: String, val officialUrl: String, val summary: String?, val eventDates: List<String>,
    val venues: List<String>, val eventLocations: List<EventLocationModel>, val ticketRules: List<String>,
    val ticketPrices: List<String>, val organizers: List<String>, val lineup: List<String>, val updatedAt: String,
    val venueLabel: String, val matchReasons: List<String>, val relatedEvents: List<RelatedEventModel>,
    val ticketLinks: List<TicketLinkModel>, val manualSources: List<WatchSourceModel>, val rounds: List<TicketRoundModel>,
) {
    fun toJSON(): JSONObject = JSONObject()
        .put("id", id).put("watch_id", watchId).put("keyword", keyword).put("watch_kind", watchKind).put("title", title)
        .put("status", status).put("status_label", statusLabel).put("official_url", officialUrl).putOpt2("summary", summary)
        .put("event_dates", strings(eventDates)).put("venues", strings(venues))
        .put("event_locations", jsonArray(eventLocations) { it.toJSON() })
        .put("ticket_rules", strings(ticketRules)).put("ticket_prices", strings(ticketPrices))
        .put("organizers", strings(organizers)).put("lineup", strings(lineup)).put("updated_at", updatedAt)
        .put("venue_label", venueLabel).put("match_reasons", strings(matchReasons))
        .put("related_events", jsonArray(relatedEvents) { it.toJSON() })
        .put("ticket_links", jsonArray(ticketLinks) { it.toJSON() })
        .put("manual_sources", jsonArray(manualSources) { it.toJSON() })
        .put("rounds", jsonArray(rounds) { it.toJSON() })
}

data class UpcomingModel(
    val eventId: Int, val eventTitle: String, val watchId: Int, val watchKind: String, val platform: String?,
    val roundName: String, val status: String, val statusLabel: String, val relevantDate: String, val url: String,
    val matchReasons: List<String>,
) {
    fun toJSON(): JSONObject = JSONObject()
        .put("event_id", eventId).put("event_title", eventTitle).put("watch_id", watchId).put("watch_kind", watchKind)
        .putOpt2("platform", platform).put("round_name", roundName).put("status", status).put("status_label", statusLabel)
        .put("relevant_date", relevantDate).put("url", url).put("match_reasons", strings(matchReasons))
}

data class SubscriptionModel(
    val id: Int, val watchId: Int, val scope: String, val location: String, val roundKey: String, val channels: String,
    val leadDays: String, val enabled: Boolean,
) {
    fun toJSON(): JSONObject = JSONObject()
        .put("id", id).put("watch_id", watchId).put("scope", scope).put("location", location).put("round_key", roundKey)
        .put("channels", channels).put("lead_days", leadDays).put("enabled", enabled)
}

data class FeedItemModel(
    val title: String, val body: String, val eventId: Int?, val eventTitle: String?, val subject: String,
    val location: String, val label: String, val field: String, val date: String, val leadDays: Int, val url: String,
    val channel: String, val createdAt: String,
) {
    fun toJSON(): JSONObject = JSONObject()
        .put("title", title).put("body", body).putOpt2("event_id", eventId).putOpt2("event_title", eventTitle)
        .put("subject", subject).put("location", location).put("label", label).put("field", field).put("date", date)
        .put("lead_days", leadDays).put("url", url).put("channel", channel).put("created_at", createdAt)
}

object ReadModels {
    val tourCityKeywords = listOf(
        "東京", "大阪", "名古屋", "福岡", "札幌", "仙台", "横浜", "京都", "神戸", "広島",
        "金沢", "静岡", "北海道", "愛知", "兵庫", "群馬", "埼玉", "千葉", "神奈川", "新潟",
    )
    val venueCityHints = listOf(
        "御園座" to "名古屋", "梅田" to "大阪", "有明" to "東京", "EXシアター" to "東京",
        "日生劇場" to "東京", "帝国劇場" to "東京", "博多座" to "福岡", "南座" to "京都",
        "シアターBRAVA" to "大阪", "オリックス" to "大阪", "キャナルシティ" to "福岡",
    )
    const val UNSPECIFIED_LOCATION = "公演共通 (all performances)"

    val statusLabels = mapOf(
        "closing_soon" to "Closing soon",
        "results_today" to "Results today",
        "payment_due" to "Payment due",
        "general_sale_soon" to "General sale soon",
        "open" to "Open now",
        "trade_open" to "Resale open",
        "trade_closing_soon" to "Resale closing soon",
        "upcoming" to "Upcoming",
        "closed" to "Closed",
    )
    val eventStatusLabels = mapOf(
        "watching" to "Watching",
        "official_found" to "Official page found",
        "ticket_links_found" to "Ticket links found",
        "lottery_found" to "Ticket rounds found",
        "lottery_open" to "Ticket window open",
    )
    val alertTypeLabels = mapOf(
        "new_official_page" to "Official page found",
        "new_ticket_link" to "Ticket link found",
        "new_lottery_round" to "New ticket round",
        "ticket_field_changed" to "Ticket details changed",
        "lottery_opened" to "Lottery opened",
        "lottery_closing_soon" to "Lottery closing soon",
        "results_today" to "Results today",
        "payment_due_soon" to "Payment due soon",
        "general_sale_soon" to "General sale soon",
        "trade_opened" to "Official resale opened",
        "trade_closing_soon" to "Official resale closing soon",
        "watch_failed" to "Watch check failed",
        "watch_filtered" to "Watch filtered",
    )
    val roundTypeLabels = mapOf(
        "fc" to "Fan club",
        "general" to "General sale",
        "trade" to "Resale",
        "official" to "Official",
        "platform" to "Platform presale",
    )
    val membershipLabels = mapOf("yes" to "Membership required", "no" to "No membership needed")

    /** The names the ticket sites go by, for the engine's platform keys. */
    val platformLabels = mapOf(
        "pia" to "チケットぴあ", "eplus" to "イープラス", "lawson" to "ローチケ", "rakuten" to "楽天チケット",
        "ticketboard" to "チケボ", "cnplayguide" to "CNプレイガイド", "toho-navi" to "東宝ナビザーブ", "tv-asahi-ticket" to "テレ朝チケット",
    )

    fun cityForText(text: String): String {
        tourCityKeywords.firstOrNull { text.pyContains(it) }?.let { return it }
        return venueCityHints.firstOrNull { text.pyContains(it.first) }?.second ?: ""
    }

    fun detectRoundLocation(name: String?, evidence: String?, venues: List<String>): String {
        val cleanName = EngineText.clean(name ?: "")
        val haystack = "$cleanName ${EngineText.clean(evidence ?: "")}"
        val city = cityForText(haystack)
        if (city.isNotEmpty()) return city
        for (venue in venues) {
            if (venue.isNotEmpty() && haystack.pyContains(venue)) return cityForText(venue).ifEmpty { venue }
        }
        if (cleanName.pyContains("追加公演")) return "追加公演"
        return ""
    }

    data class TourStop(val city: String, val venue: String, val date: String)

    fun tourStops(venues: List<String>, eventDates: List<String>): List<TourStop> =
        venues.mapIndexed { index, venue -> TourStop(cityForText(venue), venue, eventDates.getOrElse(index) { "" }) }

    fun humanStatus(status: String?): String = statusLabels[status ?: ""] ?: ""
    fun humanEventStatus(status: String?): String = eventStatusLabels[status ?: ""] ?: ""

    fun humanAlertType(alertType: String?): String {
        val code = EngineText.clean(alertType ?: "")
        if (code.isEmpty()) return ""
        alertTypeLabels[code]?.let { return it }
        // Python str.capitalize(): first character upper, the rest lower.
        val spaced = code.replace("_", " ")
        return spaced.take(1).uppercase() + spaced.drop(1).lowercase()
    }

    fun roundTypeLabel(value: String?): String = roundTypeLabels[value ?: ""] ?: ""
    fun membershipLabel(value: String?): String = membershipLabels[value ?: ""] ?: ""

    fun platformLabel(value: String?): String = platformLabels[value ?: ""] ?: ""

    fun roundScheduleLabel(
        applicationStart: String?, applicationEnd: String?, results: String?, paymentEnd: String?,
        generalSale: String?, tradeStart: String?, tradeEnd: String?,
    ): String {
        fun text(value: String?) = EngineText.clean(value ?: "")
        val parts = ArrayList<String>()
        val start = text(applicationStart)
        val end = text(applicationEnd)
        when {
            start.isNotEmpty() && end.isNotEmpty() -> parts.add("Apply $start – $end")
            start.isNotEmpty() -> parts.add("Apply from $start")
            end.isNotEmpty() -> parts.add("Apply by $end")
        }
        if (text(results).isNotEmpty()) parts.add("Results ${text(results)}")
        if (text(paymentEnd).isNotEmpty()) parts.add("Pay by ${text(paymentEnd)}")
        if (text(generalSale).isNotEmpty()) parts.add("Sale ${text(generalSale)}")
        val tradeStartText = text(tradeStart)
        val tradeEndText = text(tradeEnd)
        when {
            tradeStartText.isNotEmpty() && tradeEndText.isNotEmpty() -> parts.add("Resale $tradeStartText – $tradeEndText")
            tradeStartText.isNotEmpty() -> parts.add("Resale from $tradeStartText")
            tradeEndText.isNotEmpty() -> parts.add("Resale by $tradeEndText")
        }
        return parts.joinToString(" · ")
    }

    private val tourTitleRE = PyRegex("""\bTOUR\b|ツアー|\d+\s*-?\s*CITY""", ignoreCase = true)

    fun venueLabel(venues: List<String>, title: String?): String {
        val clean = venues.map { EngineText.clean(it) }.filter { it.isNotEmpty() }
        if (clean.isNotEmpty()) return clean.take(3).joinToString("; ")
        if (tourTitleRE.search(EngineText.clean(title ?: "")) != null) return "Multiple cities"
        return "—"
    }

    // MARK: Reminders

    val notifyDateFields = listOf(
        "application_start_at" to "Lottery application opens",
        "application_end_at" to "Lottery application closes",
        "results_date" to "Lottery results announced",
        "payment_end_at" to "Payment deadline",
        "general_sale_date" to "General sale",
        "trade_start_at" to "Official resale opens",
        "trade_end_at" to "Official resale closes",
    )

    data class Occasion(
        val eventId: Int, val eventTitle: String?, val location: String, val label: String, val field: String,
        val date: String, val subject: String, val url: String, val kind: String,
    )

    fun roundDate(round: TicketRoundModel, field: String): String? = when (field) {
        "application_start_at" -> round.applicationStartAt
        "application_end_at" -> round.applicationEndAt
        "results_date" -> round.resultsDate
        "payment_end_at" -> round.paymentEndAt
        "general_sale_date" -> round.generalSaleDate
        "trade_start_at" -> round.tradeStartAt
        "trade_end_at" -> round.tradeEndAt
        else -> null
    }

    fun firstISODate(text: String): String? {
        for (found in Engine.DATE_RE.finditer(text)) Extract.normalizedISODate(found.group(0))?.let { return it }
        return null
    }

    fun subscriptionOccasions(scope: String, location: String, roundKey: String, event: EventSummaryModel): List<Occasion> {
        val venues = event.venues.filter { it.isNotEmpty() }
        val occasions = ArrayList<Occasion>()
        fun base(where: String, label: String, field: String, date: String, subject: String, url: String, kind: String) =
            Occasion(event.id, event.title, where, label, field, date, subject, url.ifEmpty { event.officialUrl }, kind)
        for (round in event.rounds) {
            if (scope == Engine.NOTIFY_SCOPE_ROUND && round.roundKey != roundKey) continue
            val detected = detectRoundLocation(round.name, round.evidence, venues)
            val roundLocation = detected.ifEmpty { UNSPECIFIED_LOCATION }
            if (scope == Engine.NOTIFY_SCOPE_EVENT_LOCATION && location.isNotEmpty() && roundLocation != location) continue
            for ((field, label) in notifyDateFields) {
                val value = roundDate(round, field)
                if (value.isNullOrEmpty()) continue
                occasions.add(base(roundLocation, label, field, value, round.name.ifEmpty { "Ticket round" }, round.url, "lottery"))
            }
        }
        if (scope in listOf(Engine.NOTIFY_SCOPE_ARTIST_ALL, Engine.NOTIFY_SCOPE_EVENT_ALL, Engine.NOTIFY_SCOPE_EVENT_LOCATION)) {
            val stops = tourStops(venues, event.eventDates)
            if (stops.isNotEmpty()) {
                for (stop in stops) {
                    val stopLocation = stop.city.ifEmpty { stop.venue }
                    if (scope == Engine.NOTIFY_SCOPE_EVENT_LOCATION && location.isNotEmpty() && stopLocation != location) continue
                    firstISODate(stop.date)?.let { occasions.add(base(stopLocation, "Performance date", "show", it, stop.venue, "", "show")) }
                }
            } else {
                for (dateText in event.eventDates) {
                    firstISODate(dateText)?.let { occasions.add(base("", "Performance date", "show", it, event.title, "", "show")) }
                }
            }
        }
        return occasions
    }

    fun parseLeadDays(text: String): List<Int> {
        val days = ArrayList<Int>()
        for (part in text.split(",")) {
            val value = part.trim(' ', '\t')
            val number = if (value.isNotEmpty() && value.all { it in '0'..'9' }) value.toIntOrNull() else null
            if (number != null && number !in days) days.add(number)
        }
        return days.ifEmpty { listOf(0) }
    }

    fun notificationHeadline(label: String, subject: String, location: String, date: String, eventTitle: String?, leadDays: Int): Pair<String, String> {
        val whenText = if (leadDays == 0) "today" else "in $leadDays day${if (leadDays != 1) "s" else ""}"
        val suffix = if (location.isNotEmpty() && location != UNSPECIFIED_LOCATION) " ($location)" else ""
        // Python formats None as "None"; an event title is always present here.
        return "$label $whenText" to "$subject$suffix — $date · ${eventTitle ?: "None"}"
    }

    /** `str.lower()` of a comma list, cleaned, empties dropped. */
    fun commaValues(value: String): List<String> =
        value.split(",").map { EngineText.clean(it) }.filter { it.isNotEmpty() }.map { it.pyLower }
}
