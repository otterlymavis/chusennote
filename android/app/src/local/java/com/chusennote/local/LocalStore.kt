package com.chusennote.local

import com.chusennote.engine.AppBlocks
import com.chusennote.engine.Engine
import com.chusennote.engine.EngineError
import com.chusennote.engine.EngineLink
import com.chusennote.engine.EngineRound
import com.chusennote.engine.EngineText
import com.chusennote.engine.EngineURL
import com.chusennote.engine.EventInfo
import com.chusennote.engine.Extract
import com.chusennote.engine.JSONValue
import com.chusennote.engine.SimpleDate
import com.chusennote.engine.orderedUnique
import com.chusennote.engine.pyCompare
import com.chusennote.engine.pyContains
import com.chusennote.engine.pyLen
import com.chusennote.engine.pyLower
import org.json.JSONArray
import org.json.JSONObject

// The standalone app's database: one JSON document holding what the server
// keeps in SQLite, with the write path (crud.py) and the API views
// (read_models.py, notifications.py) ported on top. It does no I/O;
// LocalBackend owns persistence, networking and notifications.

data class LocalWatch(
    val id: Int, var keyword: String, var kind: String, var tags: String, var preferredRegions: String,
    var preferredVenues: String, var alertPreferences: String, var muted: Boolean, var lastCheckedAt: String?,
    val createdAt: String, var updatedAt: String,
)

data class LocalWatchSource(
    val id: Int, val watchId: Int, val url: String, var label: String, var platform: String, var confidence: Int,
    var privateNote: Boolean, var muted: Boolean,
)

data class LocalEvent(
    val id: Int, val watchId: Int, var title: String, val officialURL: String, var summary: String?,
    var eventDates: List<String>, var venues: List<String>, var ticketRules: List<String>, var ticketPrices: List<String>,
    var organizers: List<String>, var lineup: List<String>, var status: String, var eventKey: String,
    val createdAt: String, var updatedAt: String,
)

/** A ticket link found on an event (the server's `sources` table). */
data class LocalTicketLink(val eventId: Int, val url: String, val label: String, val platform: String, val confidence: Int, val provenance: String)

data class LocalRound(val eventId: Int, val roundKey: String, var round: EngineRound, var updatedAt: String)

data class LocalAlert(val id: Int, val eventId: Int?, val key: String, val type: String, val payload: Map<String, String>, val createdAt: String)

data class LocalSubscription(
    val id: Int, val watchId: Int, val scope: String, val location: String, val roundKey: String, var channels: String,
    var leadDays: String, var enabled: Boolean,
)

data class LocalNotification(
    val id: Int, val key: String, val subscriptionId: Int, val eventId: Int?, val channels: String, val title: String,
    val body: String, val eventTitle: String?, val subject: String, val location: String, val label: String,
    val field: String, val date: String, val leadDays: Int, val url: String, val createdAt: String,
)

/** A reminder to show on a future day (a local notification). */
data class ScheduledReminder(val key: String, val fireDate: SimpleDate, val title: String, val body: String, val eventId: Int)

/** A 400-style failure the router reports with its message. */
class LocalStoreError(message: String) : Exception(message)

typealias AlertDict = Map<String, String>

class LocalState {
    var version = 1
    val lastIDs = HashMap<String, Int>()
    val watches = ArrayList<LocalWatch>()
    val watchSources = ArrayList<LocalWatchSource>()
    val events = ArrayList<LocalEvent>()
    val ticketLinks = ArrayList<LocalTicketLink>()
    val rounds = ArrayList<LocalRound>()
    val alerts = ArrayList<LocalAlert>()
    val subscriptions = ArrayList<LocalSubscription>()
    val notifications = ArrayList<LocalNotification>()

    fun toJSON(): JSONObject {
        val ids = JSONObject()
        lastIDs.forEach { (key, value) -> ids.put(key, value) }
        return JSONObject()
            .put("version", version)
            .put("last_ids", ids)
            .put("watches", jsonArray(watches) { w ->
                JSONObject().put("id", w.id).put("keyword", w.keyword).put("kind", w.kind).put("tags", w.tags)
                    .put("preferred_regions", w.preferredRegions).put("preferred_venues", w.preferredVenues)
                    .put("alert_preferences", w.alertPreferences).put("muted", w.muted).putOpt2("last_checked_at", w.lastCheckedAt)
                    .put("created_at", w.createdAt).put("updated_at", w.updatedAt)
            })
            .put("watch_sources", jsonArray(watchSources) { s ->
                JSONObject().put("id", s.id).put("watch_id", s.watchId).put("url", s.url).put("label", s.label)
                    .put("platform", s.platform).put("confidence", s.confidence).put("private_note", s.privateNote).put("muted", s.muted)
            })
            .put("events", jsonArray(events) { e ->
                JSONObject().put("id", e.id).put("watch_id", e.watchId).put("title", e.title).put("official_url", e.officialURL)
                    .putOpt2("summary", e.summary).put("event_dates", strings(e.eventDates)).put("venues", strings(e.venues))
                    .put("ticket_rules", strings(e.ticketRules)).put("ticket_prices", strings(e.ticketPrices))
                    .put("organizers", strings(e.organizers)).put("lineup", strings(e.lineup)).put("status", e.status)
                    .put("event_key", e.eventKey).put("created_at", e.createdAt).put("updated_at", e.updatedAt)
            })
            .put("ticket_links", jsonArray(ticketLinks) { l ->
                JSONObject().put("event_id", l.eventId).put("url", l.url).put("label", l.label).put("platform", l.platform)
                    .put("confidence", l.confidence).put("provenance", l.provenance)
            })
            .put("rounds", jsonArray(rounds) { r ->
                JSONObject().put("event_id", r.eventId).put("round_key", r.roundKey).put("round", roundToJSON(r.round))
                    .put("updated_at", r.updatedAt)
            })
            .put("alerts", jsonArray(alerts) { a ->
                val payload = JSONObject()
                a.payload.forEach { (key, value) -> payload.put(key, value) }
                JSONObject().put("id", a.id).putOpt2("event_id", a.eventId).put("key", a.key).put("type", a.type)
                    .put("payload", payload).put("created_at", a.createdAt)
            })
            .put("subscriptions", jsonArray(subscriptions) { s ->
                JSONObject().put("id", s.id).put("watch_id", s.watchId).put("scope", s.scope).put("location", s.location)
                    .put("round_key", s.roundKey).put("channels", s.channels).put("lead_days", s.leadDays).put("enabled", s.enabled)
            })
            .put("notifications", jsonArray(notifications) { n ->
                JSONObject().put("id", n.id).put("key", n.key).put("subscription_id", n.subscriptionId).putOpt2("event_id", n.eventId)
                    .put("channels", n.channels).put("title", n.title).put("body", n.body).putOpt2("event_title", n.eventTitle)
                    .put("subject", n.subject).put("location", n.location).put("label", n.label).put("field", n.field)
                    .put("date", n.date).put("lead_days", n.leadDays).put("url", n.url).put("created_at", n.createdAt)
            })
    }

    companion object {
        private fun JSONObject.str(key: String): String = if (isNull(key)) "" else optString(key, "")
        private fun JSONObject.strOrNull(key: String): String? = if (isNull(key)) null else optString(key)
        private fun JSONObject.intOrNull(key: String): Int? = if (isNull(key)) null else optInt(key)
        private fun JSONObject.list(key: String): List<String> {
            val array = optJSONArray(key) ?: return emptyList()
            return (0 until array.length()).map { array.optString(it) }
        }
        private fun JSONObject.objects(key: String): List<JSONObject> {
            val array = optJSONArray(key) ?: return emptyList()
            return (0 until array.length()).mapNotNull { array.optJSONObject(it) }
        }

        fun roundToJSON(r: EngineRound): JSONObject = JSONObject()
            .put("source", r.source).put("url", r.url).put("name", r.name)
            .putOpt2("lottery_start", r.lotteryStart).putOpt2("lottery_end", r.lotteryEnd).putOpt2("results_date", r.resultsDate)
            .putOpt2("general_sale_date", r.generalSaleDate).putOpt2("payment_deadline", r.paymentDeadline)
            .put("evidence", r.evidence).putOpt2("round_number", r.roundNumber).putOpt2("platform", r.platform)
            .putOpt2("application_start_at", r.applicationStartAt).putOpt2("application_end_at", r.applicationEndAt)
            .putOpt2("payment_start_at", r.paymentStartAt).putOpt2("payment_end_at", r.paymentEndAt)
            .putOpt2("trade_start_at", r.tradeStartAt).putOpt2("trade_end_at", r.tradeEndAt)
            .put("confidence", r.confidence).put("status", r.status).put("round_type", r.roundType)
            .put("membership_required", r.membershipRequired)

        fun roundFromJSON(o: JSONObject) = EngineRound(
            source = o.str("source"), url = o.str("url"), name = o.str("name"),
            lotteryStart = o.strOrNull("lottery_start"), lotteryEnd = o.strOrNull("lottery_end"), resultsDate = o.strOrNull("results_date"),
            generalSaleDate = o.strOrNull("general_sale_date"), paymentDeadline = o.strOrNull("payment_deadline"),
            evidence = o.str("evidence"), roundNumber = o.intOrNull("round_number"), platform = o.strOrNull("platform"),
            applicationStartAt = o.strOrNull("application_start_at"), applicationEndAt = o.strOrNull("application_end_at"),
            paymentStartAt = o.strOrNull("payment_start_at"), paymentEndAt = o.strOrNull("payment_end_at"),
            tradeStartAt = o.strOrNull("trade_start_at"), tradeEndAt = o.strOrNull("trade_end_at"),
            confidence = o.optInt("confidence", 50), status = o.optString("status", "unknown"),
            roundType = o.optString("round_type", "unknown"), membershipRequired = o.optString("membership_required", "unknown"),
        )

        fun fromJSON(o: JSONObject): LocalState {
            val state = LocalState()
            state.version = o.optInt("version", 1)
            o.optJSONObject("last_ids")?.let { ids -> ids.keys().forEach { key -> state.lastIDs[key] = ids.optInt(key) } }
            o.objects("watches").mapTo(state.watches) { w ->
                LocalWatch(
                    w.optInt("id"), w.str("keyword"), w.optString("kind", Engine.WATCH_KIND_EVENT), w.str("tags"),
                    w.str("preferred_regions"), w.str("preferred_venues"), w.str("alert_preferences"), w.optBoolean("muted"),
                    w.strOrNull("last_checked_at"), w.str("created_at"), w.str("updated_at"),
                )
            }
            o.objects("watch_sources").mapTo(state.watchSources) { s ->
                LocalWatchSource(
                    s.optInt("id"), s.optInt("watch_id"), s.str("url"), s.str("label"), s.str("platform"), s.optInt("confidence"),
                    s.optBoolean("private_note"), s.optBoolean("muted"),
                )
            }
            o.objects("events").mapTo(state.events) { e ->
                LocalEvent(
                    e.optInt("id"), e.optInt("watch_id"), e.str("title"), e.str("official_url"), e.strOrNull("summary"),
                    e.list("event_dates"), e.list("venues"), e.list("ticket_rules"), e.list("ticket_prices"),
                    e.list("organizers"), e.list("lineup"), e.optString("status", "watching"), e.str("event_key"),
                    e.str("created_at"), e.str("updated_at"),
                )
            }
            o.objects("ticket_links").mapTo(state.ticketLinks) { l ->
                LocalTicketLink(l.optInt("event_id"), l.str("url"), l.str("label"), l.str("platform"), l.optInt("confidence"), l.str("provenance"))
            }
            o.objects("rounds").mapTo(state.rounds) { r ->
                LocalRound(r.optInt("event_id"), r.str("round_key"), roundFromJSON(r.optJSONObject("round") ?: JSONObject()), r.str("updated_at"))
            }
            o.objects("alerts").mapTo(state.alerts) { a ->
                val payload = LinkedHashMap<String, String>()
                a.optJSONObject("payload")?.let { p -> p.keys().forEach { key -> payload[key] = p.optString(key) } }
                LocalAlert(a.optInt("id"), a.intOrNull("event_id"), a.str("key"), a.str("type"), payload, a.str("created_at"))
            }
            o.objects("subscriptions").mapTo(state.subscriptions) { s ->
                LocalSubscription(
                    s.optInt("id"), s.optInt("watch_id"), s.str("scope"), s.str("location"), s.str("round_key"), s.str("channels"),
                    s.str("lead_days"), s.optBoolean("enabled", true),
                )
            }
            o.objects("notifications").mapTo(state.notifications) { n ->
                LocalNotification(
                    n.optInt("id"), n.str("key"), n.optInt("subscription_id"), n.intOrNull("event_id"), n.str("channels"),
                    n.str("title"), n.str("body"), n.strOrNull("event_title"), n.str("subject"), n.str("location"),
                    n.str("label"), n.str("field"), n.str("date"), n.optInt("lead_days"), n.str("url"), n.str("created_at"),
                )
            }
            return state
        }
    }
}

class LocalStore(val state: LocalState = LocalState()) {
    companion object {
        /** Keep the alert log bounded; the app shows the newest 50. */
        const val MAX_ALERTS = 1000
        const val MAX_NOTIFICATIONS = 500

        fun isAllDigits(value: String) = value.isNotEmpty() && value.all { Character.isDigit(it) }

        fun eventIdentityKey(info: EventInfo): String {
            val venue = com.chusennote.engine.RoundNaming.normalize(info.venues.take(2).joinToString(" "))
            val date = com.chusennote.engine.RoundNaming.normalize(info.eventDates.take(2).joinToString(" "))
            val title = if (info.title.isNullOrEmpty()) info.keyword else info.title!!
            return EngineText.stableHash(
                listOf(com.chusennote.engine.RoundNaming.normalize(title), venue, date, info.officialPage ?: "").joinToString("|"),
            )
        }

        fun ticketRoundKey(ticket: EngineRound, today: SimpleDate? = null): String {
            val normalized = Extract.normalizeTicketRound(ticket, today)
            return EngineText.stableHash(
                listOf(
                    Extract.nonEmpty(normalized.platform) ?: normalized.source,
                    normalized.url,
                    com.chusennote.engine.RoundNaming.normalize(normalized.name),
                    normalized.applicationStartAt ?: "",
                    normalized.generalSaleDate ?: "",
                    normalized.tradeStartAt ?: "",
                ).joinToString("|"),
            )
        }

        val ROUND_FIELD_NAMES = listOf(
            "lottery_start", "lottery_end", "results_date", "general_sale_date", "payment_deadline",
            "payment_start_at", "trade_start_at", "trade_end_at",
        )

        /** `ticket_round_fields`, in ROUND_FIELD_NAMES order. */
        fun ticketRoundFields(ticket: EngineRound, today: SimpleDate? = null): List<String?> {
            val n = Extract.normalizeTicketRound(ticket, today)
            return listOf(
                Extract.nonEmpty(n.applicationStartAt) ?: n.lotteryStart,
                Extract.nonEmpty(n.applicationEndAt) ?: n.lotteryEnd,
                n.resultsDate,
                n.generalSaleDate,
                Extract.nonEmpty(n.paymentEndAt) ?: n.paymentDeadline,
                n.paymentStartAt,
                n.tradeStartAt,
                n.tradeEndAt,
            )
        }

        val OPEN_STATUSES = setOf("open", "closing_soon", "trade_open", "trade_closing_soon")

        fun computeEventStatus(info: EventInfo, rounds: List<EngineRound>, today: SimpleDate): String {
            if (rounds.any { Extract.normalizeTicketRound(it, today).status in OPEN_STATUSES }) return "lottery_open"
            if (rounds.isNotEmpty()) return "lottery_found"
            if (info.ticketLinks.any { EngineURL.isActionableTicketLink(it.url, it.label) }) return "ticket_links_found"
            if (!info.officialPage.isNullOrEmpty()) return "official_found"
            return "watching"
        }

        fun lifecycleAlertsForRound(eventTitle: String, original: EngineRound, today: SimpleDate): List<AlertDict> {
            val ticket = Extract.normalizeTicketRound(original, today)
            fun alert(type: String, field: String, date: SimpleDate): AlertDict = linkedMapOf(
                "type" to type, "event" to eventTitle, "round" to ticket.name, "source" to ticket.source, "date" to date.iso,
                "days_until" to today.daysUntil(date).toString(), "url" to ticket.url, "field" to field,
            )
            fun within(date: SimpleDate?, days: IntRange): SimpleDate? = if (date != null && today.daysUntil(date) in days) date else null
            val alerts = ArrayList<AlertDict>()
            val lotteryStart = SimpleDate.parseISO(Extract.nonEmpty(ticket.applicationStartAt) ?: ticket.lotteryStart)
            val lotteryEnd = SimpleDate.parseISO(Extract.nonEmpty(ticket.applicationEndAt) ?: ticket.lotteryEnd)
            val results = SimpleDate.parseISO(ticket.resultsDate)
            val generalSale = SimpleDate.parseISO(ticket.generalSaleDate)
            val payment = SimpleDate.parseISO(Extract.nonEmpty(ticket.paymentEndAt) ?: ticket.paymentDeadline)
            val tradeStart = SimpleDate.parseISO(ticket.tradeStartAt)
            val tradeEnd = SimpleDate.parseISO(ticket.tradeEndAt)
            within(lotteryStart, 0..0)?.let { alerts.add(alert("lottery_opened", "lottery_start", it)) }
            within(lotteryEnd, 0..2)?.let { alerts.add(alert("lottery_closing_soon", "lottery_end", it)) }
            within(results, 0..0)?.let { alerts.add(alert("results_today", "results_date", it)) }
            within(payment, 0..1)?.let { alerts.add(alert("payment_due_soon", "payment_deadline", it)) }
            within(generalSale, 0..2)?.let { alerts.add(alert("general_sale_soon", "general_sale_date", it)) }
            within(tradeStart, 0..0)?.let { alerts.add(alert("trade_opened", "trade_start_at", it)) }
            within(tradeEnd, 0..2)?.let { alerts.add(alert("trade_closing_soon", "trade_end_at", it)) }
            return alerts
        }

        fun sortedPayload(payload: AlertDict): String =
            JSONValue.Obj(payload.entries.sortedWith { a, b -> pyCompare(a.key, b.key) }.map { it.key to JSONValue.Str(it.value) }).compactDump

        fun sourceConfidence(link: EngineLink): Int {
            if (EngineURL.isActionableTicketLink(link.url, link.label)) return 90
            val haystack = "${link.label} ${link.url}".pyLower
            if (Engine.TICKET_LINK_HINTS.any { haystack.pyContains(it.pyLower) }) return 60
            return 40
        }

        fun watchMatchesBlocks(watch: LocalWatch, blocks: AppBlocks): Boolean {
            val regions = ReadModels.commaValues(watch.preferredRegions)
            val venues = ReadModels.commaValues(watch.preferredVenues)
            if (regions.isEmpty() && venues.isEmpty()) return true
            val info = blocks.generalInfo
            val haystack = (info.eventDates + info.venues + listOf(info.summary ?: "")).joinToString(" ").pyLower
            return regions.any { haystack.pyContains(it) } || venues.any { haystack.pyContains(it) }
        }

        fun filterAlertsForWatch(watch: LocalWatch, blocks: AppBlocks, alerts: List<AlertDict>): List<AlertDict> {
            val allowed = ReadModels.commaValues(watch.alertPreferences.ifEmpty { Engine.DEFAULT_ALERT_PREFERENCES }).toSet()
            if (!watchMatchesBlocks(watch, blocks)) {
                return listOf(
                    linkedMapOf(
                        "type" to "watch_filtered", "watch_id" to watch.id.toString(), "keyword" to watch.keyword,
                        "reason" to "preferred region/venue did not match",
                    ),
                )
            }
            if (allowed.isEmpty()) return emptyList()
            return alerts.filter { (it["type"] ?: "").pyLower in allowed }
        }

        fun latestOrdinal(round: TicketRoundModel): Int =
            listOf(round.applicationStartAt, round.applicationEndAt, round.resultsDate, round.generalSaleDate, round.paymentEndAt,
                round.tradeStartAt, round.tradeEndAt).mapNotNull { SimpleDate.parseISO(it) }.maxOfOrNull { it.ordinal } ?: 0

        fun matchReasons(
            keyword: String, title: String, summary: String?, dates: List<String>, venues: List<String>,
            sources: List<WatchSourceModel>, rounds: List<TicketRoundModel>,
        ): List<String> {
            val reasons = ArrayList<String>()
            val cleanKeyword = EngineText.clean(keyword)
            val cleanDates = dates.map { EngineText.clean(it) }.filter { it.isNotEmpty() }
            val cleanVenues = venues.map { EngineText.clean(it) }.filter { it.isNotEmpty() }
            val haystack = listOf(EngineText.clean(title), EngineText.clean(summary ?: ""), cleanDates.joinToString(" "), cleanVenues.joinToString(" "))
                .joinToString(" ").pyLower
            if (cleanKeyword.isNotEmpty() && haystack.pyContains(cleanKeyword.pyLower)) reasons.add("keyword match: $cleanKeyword")
            else if (cleanKeyword.isNotEmpty()) reasons.add("tracked keyword: $cleanKeyword")
            cleanDates.firstOrNull()?.let { reasons.add("date clue: $it") }
            cleanVenues.firstOrNull()?.let { reasons.add("venue clue: $it") }
            val publicCount = sources.count { !it.privateNote }
            val privateCount = sources.count { it.privateNote }
            if (publicCount > 0) reasons.add("manual public source: $publicCount")
            if (privateCount > 0) reasons.add("private source note: $privateCount")
            if (rounds.isNotEmpty()) {
                val bestConfidence = rounds.maxOf { it.confidence }
                val platforms = rounds.mapNotNull { it.platform }.filter { it.isNotEmpty() }.toSet().sortedWith { a, b -> pyCompare(a, b) }
                val urgent = rounds.map { it.status }.filter { it in Engine.UPCOMING_STATUS_ORDER }
                if (platforms.isNotEmpty()) reasons.add("ticket platforms: ${platforms.take(3).joinToString(", ")}")
                if (bestConfidence > 0) reasons.add("source confidence: $bestConfidence")
                urgent.firstOrNull()?.let { reasons.add("ticket status: $it") }
            }
            if (reasons.isEmpty()) reasons.add("saved local event")
            return reasons
        }

        private fun factMap(values: List<String>): Map<String, String> {
            val map = LinkedHashMap<String, String>()
            for (value in values) {
                val clean = EngineText.clean(value)
                if (clean.isNotEmpty()) map[clean.lowercase()] = clean
            }
            return map
        }

        fun attachRelatedEvents(events: List<EventSummaryModel>, recommendable: Map<Int, Boolean>, limit: Int = 3): List<EventSummaryModel> =
            events.map { source ->
                data class Ranked(val score: Int, val updated: String, val candidate: EventSummaryModel, val reasons: List<String>)
                val ranked = ArrayList<Ranked>()
                if (recommendable[source.id] == true && source.watchKind == Engine.WATCH_KIND_EVENT) {
                    for (candidate in events) {
                        if (candidate.id == source.id || recommendable[candidate.id] != true) continue
                        var score = 0
                        val reasons = ArrayList<String>()
                        for ((sourceValues, candidateValues, label, weight) in listOf(
                            Quad(source.organizers, candidate.organizers, "Shared organizer", 4),
                            Quad(source.lineup, candidate.lineup, "Shared performer", 3),
                            Quad(source.venues, candidate.venues, "Shared venue", 2),
                        )) {
                            val sourceMap = factMap(sourceValues)
                            val candidateMap = factMap(candidateValues)
                            val shared = sourceMap.keys.intersect(candidateMap.keys).sortedWith { a, b -> pyCompare(a, b) }
                            if (shared.isNotEmpty()) {
                                score += weight * shared.size
                                reasons.add("$label: ${sourceMap[shared[0]]}")
                            }
                        }
                        val sourceKeyword = EngineText.clean(source.keyword).lowercase()
                        if (sourceKeyword.isNotEmpty() && sourceKeyword == EngineText.clean(candidate.keyword).lowercase()) {
                            score += 2
                            reasons.add("Same tracked event: ${source.keyword}")
                        }
                        if (score > 0) ranked.add(Ranked(score, candidate.updatedAt, candidate, reasons))
                    }
                }
                // Python: sort by (score, updated_at) descending, stable.
                val ordered = ranked.sortedWith { a, b ->
                    if (a.score != b.score) b.score.compareTo(a.score) else pyCompare(b.updated, a.updated)
                }
                val related = ordered.take(limit).map {
                    RelatedEventModel(
                        it.candidate.id, it.candidate.title, it.candidate.officialUrl, it.candidate.eventDates.firstOrNull() ?: "",
                        it.candidate.venueLabel, it.candidate.statusLabel, it.reasons.take(3),
                    )
                }
                source.copy(relatedEvents = related)
            }

        private data class Quad(val a: List<String>, val b: List<String>, val c: String, val d: Int)

        fun upcomingRelevantDate(round: TicketRoundModel): String {
            fun first(vararg values: String?) = values.firstOrNull { !it.isNullOrEmpty() } ?: ""
            return when (round.status) {
                "closing_soon", "open", "upcoming" -> first(round.applicationEndAt, round.applicationStartAt)
                "results_today" -> round.resultsDate ?: ""
                "payment_due" -> round.paymentEndAt ?: ""
                "general_sale_soon" -> round.generalSaleDate ?: ""
                else -> first(round.applicationStartAt, round.applicationEndAt, round.resultsDate, round.paymentEndAt, round.generalSaleDate)
            }
        }

        fun feedItem(record: LocalNotification) = FeedItemModel(
            record.title, record.body, record.eventId, record.eventTitle, record.subject, record.location, record.label,
            record.field, record.date, record.leadDays, record.url, record.channels, record.createdAt,
        )
    }

    private fun nextID(table: String): Int {
        val next = (state.lastIDs[table] ?: 0) + 1
        state.lastIDs[table] = next
        return next
    }

    // MARK: Watches

    fun watchModel(w: LocalWatch) = WatchModel(
        w.id, w.keyword, w.kind, w.tags, w.preferredRegions, w.preferredVenues, w.alertPreferences, w.muted, w.lastCheckedAt,
    )

    fun listWatches(includeMuted: Boolean = false, kind: String? = null): List<WatchModel> =
        state.watches.filter { (includeMuted || !it.muted) && (kind == null || it.kind == kind) }.sortedBy { it.id }.map { watchModel(it) }

    fun activeWatches(kind: String? = null): List<LocalWatch> =
        state.watches.filter { !it.muted && (kind == null || it.kind == kind) }.sortedBy { it.id }

    /** `resolve_watch`: all digits means an id, anything else a keyword. */
    fun resolveWatch(identifier: String): LocalWatch? {
        if (isAllDigits(identifier)) {
            val id = identifier.toIntOrNull() ?: return null
            return state.watches.firstOrNull { it.id == id }
        }
        return state.watches.firstOrNull { it.keyword == identifier }
    }

    fun addWatch(
        keyword: String, kind: String = Engine.WATCH_KIND_EVENT, tags: String = "", regions: String = "",
        venues: String = "", alerts: String = Engine.DEFAULT_ALERT_PREFERENCES, now: String,
    ): WatchModel {
        val clean = try {
            EngineText.validatedKeyword(keyword)
        } catch (error: EngineError) {
            throw LocalStoreError(error.message ?: "keyword is required")
        }
        if (kind !in Engine.WATCH_KINDS) throw LocalStoreError("kind must be one of: ${Engine.WATCH_KINDS.joinToString(", ")}")
        state.watches.firstOrNull { it.keyword == clean }?.let { existing ->
            existing.kind = kind
            existing.tags = tags
            existing.preferredRegions = regions
            existing.preferredVenues = venues
            existing.alertPreferences = alerts
            existing.muted = false
            existing.updatedAt = now
            return watchModel(existing)
        }
        val watch = LocalWatch(nextID("watches"), clean, kind, tags, regions, venues, alerts, false, null, now, now)
        state.watches.add(watch)
        return watchModel(watch)
    }

    /** Soft remove/restore. With `onlyIfChanged`, reports whether it changed. */
    fun setWatchMuted(identifier: String, muted: Boolean, onlyIfChanged: Boolean = false, now: String): Boolean {
        val watch = resolveWatch(identifier) ?: return false
        if (onlyIfChanged && watch.muted == muted) return false
        watch.muted = muted
        watch.updatedAt = now
        return true
    }

    fun markWatchChecked(id: Int, now: String) {
        val watch = state.watches.firstOrNull { it.id == id } ?: return
        watch.lastCheckedAt = now
        watch.updatedAt = now
    }

    // MARK: Manual sources

    fun sourceModel(s: LocalWatchSource) = WatchSourceModel(s.id, s.watchId, s.url, s.label, s.platform, s.privateNote, s.muted)

    private fun watchIsMuted(id: Int): Boolean = state.watches.firstOrNull { it.id == id }?.muted ?: true

    fun listWatchSources(watchId: Int? = null, includeMuted: Boolean = false): List<LocalWatchSource> =
        state.watchSources
            .filter { source ->
                state.watches.any { it.id == source.watchId } &&
                    (watchId == null || source.watchId == watchId) &&
                    (includeMuted || (!source.muted && !watchIsMuted(source.watchId)))
            }
            .sortedWith(compareBy({ it.watchId }, { it.id }))

    fun addWatchSource(watch: String, url: String, label: String, privateNote: Boolean): WatchSourceModel {
        val cleanURL = EngineText.clean(url)
        if (cleanURL.isEmpty()) throw LocalStoreError("Source URL or private note is required")
        if (cleanURL.pyLen > Engine.MAX_SOURCE_VALUE_LENGTH) {
            throw LocalStoreError("Source URL or private note must be ${Engine.MAX_SOURCE_VALUE_LENGTH} characters or fewer")
        }
        if (!privateNote && !EngineURL.isPublicFetch(cleanURL)) {
            throw LocalStoreError("Public source must be a credential-free public HTTP(S) URL")
        }
        val cleanLabel = EngineText.clean(label)
        if (cleanLabel.pyLen > Engine.MAX_SOURCE_LABEL_LENGTH) {
            throw LocalStoreError("Source label must be ${Engine.MAX_SOURCE_LABEL_LENGTH} characters or fewer")
        }
        val owner = resolveWatch(watch) ?: throw LocalStoreError("Watch not found: $watch")
        val platform = if (privateNote) "manual" else EngineURL.sourceName(cleanURL)
        val confidence = if (privateNote) 40 else EngineURL.platformConfidence(platform)
        state.watchSources.firstOrNull { it.watchId == owner.id && it.url == cleanURL }?.let { existing ->
            existing.label = cleanLabel.ifEmpty { cleanURL }
            existing.platform = platform
            existing.confidence = confidence
            existing.privateNote = privateNote
            existing.muted = false
            return sourceModel(existing)
        }
        val source = LocalWatchSource(nextID("watch_sources"), owner.id, cleanURL, cleanLabel.ifEmpty { cleanURL }, platform, confidence, privateNote, false)
        state.watchSources.add(source)
        return sourceModel(source)
    }

    fun setSourceMuted(identifier: String, muted: Boolean, onlyIfChanged: Boolean = false): Boolean {
        val byID = isAllDigits(identifier)
        val source = state.watchSources.firstOrNull { if (byID) it.id.toString() == identifier else it.url == identifier } ?: return false
        if (onlyIfChanged && source.muted == muted) return false
        source.muted = muted
        return true
    }

    // MARK: Saving discovery results (crud.save_blocks)

    private fun deleteEvent(id: Int) {
        state.events.removeAll { it.id == id }
        state.ticketLinks.removeAll { it.eventId == id }
        state.rounds.removeAll { it.eventId == id }
        state.alerts.removeAll { it.eventId == id }
    }

    /** Appends to the alert log unless an alert with `key` exists; returns whether it was added. */
    private fun logAlert(eventId: Int, key: String, payload: AlertDict, now: String): Boolean {
        if (state.alerts.any { it.key == key }) return false
        state.alerts.add(LocalAlert(nextID("alerts"), eventId, key, payload["type"] ?: "", payload, now))
        if (state.alerts.size > MAX_ALERTS) state.alerts.subList(0, state.alerts.size - MAX_ALERTS).clear()
        return true
    }

    fun saveBlocks(blocks: AppBlocks, watchId: Int, now: String, today: SimpleDate): List<AlertDict> {
        val info = blocks.generalInfo
        val rounds = Extract.dedupeTicketRounds(blocks.ticketInfo, today)

        // upsert_event
        val officialURL = info.officialPage ?: "keyword:${info.keyword}"
        val eventTitle = if (info.title.isNullOrEmpty()) info.keyword else info.title!!
        val status = computeEventStatus(info, rounds, today)
        val existing = state.events.firstOrNull { it.watchId == watchId && it.officialURL == officialURL }
        val eventId: Int
        val isNewEvent: Boolean
        if (existing != null) {
            eventId = existing.id
            isNewEvent = false
            existing.title = eventTitle
            existing.summary = info.summary
            existing.eventDates = info.eventDates
            existing.venues = info.venues
            existing.ticketRules = info.ticketRules
            existing.ticketPrices = info.ticketPrices
            existing.organizers = info.organizers
            existing.lineup = info.lineup
            existing.status = status
            existing.eventKey = eventIdentityKey(info)
            existing.updatedAt = now
        } else {
            eventId = nextID("events")
            isNewEvent = true
            state.events.add(
                LocalEvent(
                    eventId, watchId, eventTitle, officialURL, info.summary, info.eventDates, info.venues, info.ticketRules,
                    info.ticketPrices, info.organizers, info.lineup, status, eventIdentityKey(info), now, now,
                ),
            )
        }
        val official = info.officialPage
        if (official != null && EngineURL.isWeb(official)) {
            state.events.filter { it.watchId == watchId && it.id != eventId && it.officialURL.lowercase().startsWith("keyword:") }
                .forEach { deleteEvent(it.id) }
            if (!EngineURL.isPortalSearch(official)) {
                state.events.filter { it.watchId == watchId && it.id != eventId && EngineURL.isPortalSearch(it.officialURL) }
                    .forEach { deleteEvent(it.id) }
            }
        }

        val alerts = ArrayList<AlertDict>()
        if (isNewEvent && !official.isNullOrEmpty()) {
            alerts.add(linkedMapOf("type" to "new_official_page", "event" to eventTitle, "url" to official))
        }
        alerts += upsertTicketLinks(eventId, info.ticketLinks)
        alerts += upsertRounds(eventId, eventTitle, rounds, now, today)
        for (alert in alerts.toList()) {
            logAlert(eventId, EngineText.stableHash("change|$now|${sortedPayload(alert)}"), alert, now)
        }
        for (ticket in rounds) {
            for (alert in lifecycleAlertsForRound(eventTitle, ticket, today)) {
                val key = EngineText.stableHash(
                    listOf(alert["type"]!!, ticketRoundKey(ticket, today), alert["field"]!!, alert["date"]!!).joinToString("|"),
                )
                if (logAlert(eventId, key, alert, now)) alerts.add(alert)
            }
        }
        return alerts
    }

    private fun upsertTicketLinks(eventId: Int, links: List<EngineLink>): List<AlertDict> {
        val alerts = ArrayList<AlertDict>()
        for (link in links) {
            if (!EngineURL.isActionableTicketLink(link.url, link.label)) continue
            val stored = LocalTicketLink(
                eventId, link.url, link.label, EngineURL.sourceName(link.url), sourceConfidence(link), EngineURL.provenance(link.url, link.label),
            )
            val index = state.ticketLinks.indexOfFirst { it.eventId == eventId && it.url == link.url }
            if (index >= 0) {
                state.ticketLinks[index] = stored
            } else {
                state.ticketLinks.add(stored)
                alerts.add(linkedMapOf("type" to "new_ticket_link", "label" to link.label, "url" to link.url))
            }
        }
        return alerts
    }

    private fun upsertRounds(eventId: Int, eventTitle: String, rounds: List<EngineRound>, now: String, today: SimpleDate): List<AlertDict> {
        val alerts = ArrayList<AlertDict>()
        val currentKeys = HashSet<String>()
        val currentPlatforms = HashSet<String>()
        for (original in Extract.dedupeTicketRounds(rounds, today)) {
            val ticket = Extract.normalizeTicketRound(original, today)
            val key = ticketRoundKey(ticket, today)
            currentKeys.add(key)
            currentPlatforms.add(Extract.nonEmpty(ticket.platform) ?: ticket.source)
            val fields = ticketRoundFields(ticket, today)
            val stored = state.rounds.firstOrNull { it.eventId == eventId && it.roundKey == key }
            if (stored != null) {
                // The server compares the stored raw columns; comparing the
                // same normalized fields on both sides avoids reporting a
                // change when only the fallback column was filled in.
                val previous = ticketRoundFields(stored.round, today)
                stored.round = ticket
                stored.updatedAt = now
                for ((index, name) in ROUND_FIELD_NAMES.withIndex()) {
                    if (previous[index] != fields[index]) {
                        alerts.add(
                            linkedMapOf(
                                "type" to "ticket_field_changed", "event" to eventTitle, "round" to ticket.name, "field" to name,
                                "old" to (previous[index] ?: ""), "new" to (fields[index] ?: ""), "url" to ticket.url,
                            ),
                        )
                    }
                }
            } else {
                state.rounds.add(LocalRound(eventId, key, ticket, now))
                alerts.add(linkedMapOf("type" to "new_lottery_round", "event" to eventTitle, "round" to ticket.name, "url" to ticket.url))
            }
        }
        // Prune rounds that vanished, only for platforms seen in this save so a
        // failed fetch cannot wipe a platform's earlier rounds.
        if (currentKeys.isNotEmpty() && currentPlatforms.isNotEmpty()) {
            state.rounds.removeAll { stored ->
                stored.eventId == eventId &&
                    (Extract.nonEmpty(stored.round.platform) ?: stored.round.source) in currentPlatforms &&
                    stored.roundKey !in currentKeys
            }
        }
        return alerts
    }

    // MARK: API views (read_models.py)

    /** Ticket rounds of an event as the API shows them, statuses as of `today`. */
    fun roundModels(eventId: Int, today: SimpleDate): List<TicketRoundModel> {
        val stored = state.rounds.filter { it.eventId == eventId && !EngineURL.isNoisy(it.round.url) }
        // SQL "ORDER BY platform, round_number, name" (NULLs first) ...
        val ordered = stored.sortedWith { lhs, rhs ->
            val left = lhs.round
            val right = rhs.round
            val leftPlatform = left.platform ?: ""
            val rightPlatform = right.platform ?: ""
            if (leftPlatform != rightPlatform) return@sortedWith pyCompare(leftPlatform, rightPlatform)
            if (left.roundNumber != right.roundNumber) {
                val leftNumber = left.roundNumber ?: return@sortedWith -1
                val rightNumber = right.roundNumber ?: return@sortedWith 1
                return@sortedWith leftNumber.compareTo(rightNumber)
            }
            pyCompare(left.name, right.name)
        }
        val models = ordered.map { stored ->
            val round = stored.round
            val status = Extract.computeTicketStatus(round, today)
            TicketRoundModel(
                name = round.name, platform = round.platform, platformLabel = ReadModels.platformLabel(round.platform), url = round.url, status = status, statusLabel = ReadModels.humanStatus(status),
                applicationStartAt = round.applicationStartAt, applicationEndAt = round.applicationEndAt, resultsDate = round.resultsDate,
                generalSaleDate = round.generalSaleDate, paymentEndAt = round.paymentEndAt, tradeStartAt = round.tradeStartAt,
                tradeEndAt = round.tradeEndAt,
                scheduleLabel = ReadModels.roundScheduleLabel(
                    round.applicationStartAt, round.applicationEndAt, round.resultsDate, round.paymentEndAt,
                    round.generalSaleDate, round.tradeStartAt, round.tradeEndAt,
                ),
                confidence = round.confidence, roundType = round.roundType, roundTypeLabel = ReadModels.roundTypeLabel(round.roundType),
                membershipRequired = round.membershipRequired, membershipLabel = ReadModels.membershipLabel(round.membershipRequired),
                evidence = round.evidence, roundKey = stored.roundKey,
            )
        }
        // ... then Python's stable sort by latest date, platform, name.
        return models.sortedWith { lhs, rhs ->
            val left = latestOrdinal(lhs)
            val right = latestOrdinal(rhs)
            if (left != right) return@sortedWith right.compareTo(left)
            val leftPlatform = lhs.platform ?: ""
            val rightPlatform = rhs.platform ?: ""
            if (leftPlatform != rightPlatform) return@sortedWith pyCompare(leftPlatform, rightPlatform)
            pyCompare(lhs.name, rhs.name)
        }
    }

    fun eventModels(limit: Int = 50, includeMuted: Boolean = false, today: SimpleDate): List<EventSummaryModel> {
        val watchesByID = state.watches.associateBy { it.id }
        val rows = state.events
            .filter { event -> watchesByID[event.watchId]?.let { includeMuted || !it.muted } ?: false }
            .sortedWith { a, b -> b.updatedAt.compareTo(a.updatedAt) }
            .take(limit)

        val summaries = ArrayList<EventSummaryModel>()
        val recommendable = HashMap<Int, Boolean>()
        for (event in rows) {
            val watch = watchesByID[event.watchId]!!
            val sources = state.watchSources
                .filter { it.watchId == event.watchId && (includeMuted || !it.muted) }
                .sortedBy { it.id }
                .map { sourceModel(it) }
            val rounds = roundModels(event.id, today)
            val links = state.ticketLinks
                .filter { it.eventId == event.id && EngineURL.isActionableTicketLink(it.url, it.label) }
                .sortedWith { a, b -> if (a.confidence != b.confidence) b.confidence.compareTo(a.confidence) else pyCompare(a.label, b.label) }
                .map { TicketLinkModel(it.label, it.url, it.platform, it.confidence, it.provenance) }
            // The stored status is from the last check; re-derive the
            // round-dependent part so an open window shows up without a re-check.
            var status = event.status
            if (rounds.any { it.status in OPEN_STATUSES }) status = "lottery_open"
            else if (rounds.isNotEmpty()) status = "lottery_found"
            val cleanVenues = event.venues.map { EngineText.clean(it) }.filter { it.isNotEmpty() }
            val cleanDates = event.eventDates.map { EngineText.clean(it) }.filter { it.isNotEmpty() }
            val locations = ReadModels.tourStops(cleanVenues, cleanDates)
                .filter { it.city.isNotEmpty() || it.venue.isNotEmpty() }
                .map { EventLocationModel(it.city.ifEmpty { it.venue }, it.city, it.venue, it.date) }
            summaries.add(
                EventSummaryModel(
                    id = event.id, watchId = event.watchId, keyword = watch.keyword, watchKind = watch.kind, title = event.title,
                    status = status, statusLabel = ReadModels.humanEventStatus(status), officialUrl = event.officialURL,
                    summary = event.summary, eventDates = event.eventDates, venues = event.venues, eventLocations = locations,
                    ticketRules = event.ticketRules, ticketPrices = event.ticketPrices, organizers = event.organizers,
                    lineup = event.lineup, updatedAt = event.updatedAt,
                    venueLabel = ReadModels.venueLabel(event.venues, event.title),
                    matchReasons = matchReasons(watch.keyword, event.title, event.summary, event.eventDates, event.venues, sources, rounds),
                    relatedEvents = emptyList(), ticketLinks = links, manualSources = sources, rounds = rounds,
                ),
            )
            val hasSchedule = cleanDates.isNotEmpty() || rounds.any { round ->
                listOf(round.applicationStartAt, round.applicationEndAt, round.resultsDate, round.paymentEndAt,
                    round.generalSaleDate, round.tradeStartAt, round.tradeEndAt).any { EngineText.clean(it ?: "").isNotEmpty() }
            }
            recommendable[event.id] = !watch.muted && EngineURL.isPublicFetch(event.officialURL) && hasSchedule
        }
        return attachRelatedEvents(summaries, recommendable)
    }

    fun upcomingModels(limit: Int = 50, today: SimpleDate): List<UpcomingModel> {
        val rows = ArrayList<UpcomingModel>()
        for (event in eventModels(500, today = today)) {
            if (event.watchKind != Engine.WATCH_KIND_EVENT) continue
            for (round in event.rounds) {
                val status = round.status
                if (status !in Engine.UPCOMING_STATUS_ORDER || status == "closed" || status == "unknown") continue
                rows.add(
                    UpcomingModel(
                        event.id, event.title, event.watchId, event.watchKind, round.platform, round.name, status,
                        ReadModels.humanStatus(status), upcomingRelevantDate(round), round.url, event.matchReasons,
                    ),
                )
            }
        }
        return rows.sortedWith { left, right ->
            val leftOrder = Engine.UPCOMING_STATUS_ORDER[left.status] ?: 99
            val rightOrder = Engine.UPCOMING_STATUS_ORDER[right.status] ?: 99
            if (leftOrder != rightOrder) return@sortedWith leftOrder.compareTo(rightOrder)
            val leftDate = left.relevantDate.ifEmpty { "9999-12-31" }
            val rightDate = right.relevantDate.ifEmpty { "9999-12-31" }
            if (leftDate != rightDate) return@sortedWith pyCompare(leftDate, rightDate)
            pyCompare(left.eventTitle, right.eventTitle)
        }.take(limit)
    }

    fun alertModel(payload: AlertDict, alertId: Int? = null, eventId: Int? = null, createdAt: String? = null): JSONObject {
        val event = state.events.firstOrNull { it.id == eventId }
        val watch = event?.let { e -> state.watches.firstOrNull { it.id == e.watchId } }
        val type = payload["type"] ?: ""
        return JSONObject()
            .putOpt2("alert_id", alertId).putOpt2("event_id", eventId).putOpt2("event_title", event?.title)
            .putOpt2("watch_id", watch?.id).putOpt2("watch_keyword", watch?.keyword).putOpt2("watch_kind", watch?.kind)
            .putOpt2("watch_muted", watch?.muted).put("type", type).put("type_label", ReadModels.humanAlertType(type))
            .putOpt2("event", payload["event"]).putOpt2("keyword", payload["keyword"]).putOpt2("round", payload["round"])
            .putOpt2("label", payload["label"]).putOpt2("url", payload["url"]).putOpt2("created_at", createdAt)
    }

    fun recentAlerts(limit: Int = 50): JSONArray {
        if (limit <= 0) return JSONArray()
        val watchesByID = state.watches.associateBy { it.id }
        val eventsByID = state.events.associateBy { it.id }
        val rows = state.alerts
            .filter { alert ->
                val event = alert.eventId?.let { eventsByID[it] } ?: return@filter false
                val watch = watchesByID[event.watchId] ?: return@filter false
                !watch.muted
            }
            .sortedWith { a, b -> if (a.createdAt != b.createdAt) b.createdAt.compareTo(a.createdAt) else b.id.compareTo(a.id) }
            .take(limit)
        return jsonArray(rows) { alertModel(it.payload, it.id, it.eventId, it.createdAt) }
    }

    fun health(version: String?, build: Int?): JSONObject {
        val active = state.watches.filter { !it.muted }
        return JSONObject()
            .put("app", "chusennote").putOpt2("version", version).putOpt2("build", build).put("status", "ok")
            .put("schema_version", state.version)
            .put("tracked_artists", active.count { it.kind == Engine.WATCH_KIND_ARTIST })
            .put("tracked_events", active.count { it.kind == Engine.WATCH_KIND_EVENT })
            .put("saved_events", state.events.size)
            .put("manual_sources", listWatchSources().size)
            .put("alerts", state.alerts.size)
    }

    // MARK: Reminders (notifications.py)

    fun subscriptionModel(s: LocalSubscription) = SubscriptionModel(s.id, s.watchId, s.scope, s.location, s.roundKey, s.channels, s.leadDays, s.enabled)

    fun listSubscriptions(): List<SubscriptionModel> = state.subscriptions.sortedBy { it.id }.map { subscriptionModel(it) }

    fun addSubscription(
        watch: String, scope: String, location: String = "", roundKey: String = "",
        channels: String = Engine.DEFAULT_NOTIFY_CHANNELS, leadDays: String = "7,1,0",
    ): SubscriptionModel {
        if (scope !in Engine.NOTIFY_SCOPES) throw LocalStoreError("Unknown notification scope: $scope")
        val requested = orderedUnique(channels.split(",").map { EngineText.clean(it).pyLower }.filter { it.isNotEmpty() })
        requested.firstOrNull { it !in Engine.NOTIFY_CHANNELS }?.let { throw LocalStoreError("Unknown notification channel: $it") }
        val channelText = if (requested.isEmpty()) Engine.DEFAULT_NOTIFY_CHANNELS else requested.joinToString(",")
        val leads = leadDays.split(",").map { EngineText.clean(it) }
        if (leads.any { it.isNotEmpty() && !isAllDigits(it) }) {
            throw LocalStoreError("Reminder lead days must be comma-separated non-negative integers")
        }
        val normalizedLeads = orderedUnique(leads.filter { it.isNotEmpty() }.mapNotNull { it.toIntOrNull()?.toString() })
        val leadText = if (normalizedLeads.isEmpty()) Engine.DEFAULT_LEAD_DAYS.joinToString(",") else normalizedLeads.joinToString(",")
        val owner = resolveWatch(watch) ?: throw LocalStoreError("Watch not found: $watch")
        state.subscriptions.firstOrNull {
            it.watchId == owner.id && it.scope == scope && it.location == location && it.roundKey == roundKey
        }?.let { existing ->
            existing.channels = channelText
            existing.leadDays = leadText
            existing.enabled = true
            return subscriptionModel(existing)
        }
        val subscription = LocalSubscription(nextID("subscriptions"), owner.id, scope, location, roundKey, channelText, leadText, true)
        state.subscriptions.add(subscription)
        return subscriptionModel(subscription)
    }

    fun removeSubscription(id: Int): Boolean = state.subscriptions.removeAll { it.id == id }

    data class DueOccasion(val subscription: LocalSubscription, val occasion: ReadModels.Occasion, val lead: Int, val daysUntil: Int, val key: String)

    /** Every (subscription, occasion, lead day) still ahead of `today`, keyed like the server's notification log. */
    fun reminderOccasions(today: SimpleDate): List<DueOccasion> {
        val subscriptions = state.subscriptions.filter { it.enabled }
        if (subscriptions.isEmpty()) return emptyList()
        val events = eventModels(500, today = today).groupBy { it.watchId }
        val due = ArrayList<DueOccasion>()
        for (subscription in subscriptions) {
            val leads = ReadModels.parseLeadDays(subscription.leadDays)
            for (event in events[subscription.watchId] ?: emptyList()) {
                for (occasion in ReadModels.subscriptionOccasions(subscription.scope, subscription.location, subscription.roundKey, event)) {
                    val date = SimpleDate.parseISO(occasion.date) ?: continue
                    if (date < today) continue
                    val daysUntil = today.daysUntil(date)
                    for (lead in leads) {
                        val key = EngineText.stableHash(
                            listOf(subscription.id.toString(), occasion.field, occasion.subject, occasion.location, occasion.date, lead.toString())
                                .joinToString("|"),
                        )
                        due.add(DueOccasion(subscription, occasion, lead, daysUntil, key))
                    }
                }
            }
        }
        return due
    }

    /**
     * Records reminders that are due and returns them (`run_notifications`).
     * Unlike the server, which only runs on the exact day, a reminder whose
     * day passed while the app was closed is still recorded once (with the
     * days actually left), as long as its date has not gone by.
     */
    fun runNotifications(now: String, today: SimpleDate): List<LocalNotification> {
        val recorded = state.notifications.map { it.key }.toSet()
        // For each occasion, only the latest lead whose day has arrived.
        val best = LinkedHashMap<String, DueOccasion>()
        for (item in reminderOccasions(today)) {
            if (item.lead < item.daysUntil) continue
            val o = item.occasion
            val occasionID = "${item.subscription.id}|${o.field}|${o.subject}|${o.location}|${o.date}"
            val existing = best[occasionID]
            if (existing != null && existing.lead <= item.lead) continue
            best[occasionID] = item
        }
        val delivered = ArrayList<LocalNotification>()
        val ordered = best.values.sortedWith { a, b ->
            if (a.occasion.date != b.occasion.date) pyCompare(a.occasion.date, b.occasion.date) else pyCompare(a.key, b.key)
        }
        for (item in ordered) {
            if (item.key in recorded) continue
            val o = item.occasion
            val (title, body) = ReadModels.notificationHeadline(o.label, o.subject, o.location, o.date, o.eventTitle, item.daysUntil)
            val record = LocalNotification(
                nextID("notifications"), item.key, item.subscription.id, o.eventId, item.subscription.channels, title, body,
                o.eventTitle, o.subject, o.location, o.label, o.field, o.date, item.daysUntil, o.url, now,
            )
            state.notifications.add(record)
            delivered.add(record)
        }
        if (state.notifications.size > MAX_NOTIFICATIONS) {
            state.notifications.subList(0, state.notifications.size - MAX_NOTIFICATIONS).clear()
        }
        return delivered
    }

    /** Reminders to schedule as notifications: lead days still ahead, push channel only. */
    fun futureReminders(today: SimpleDate): List<ScheduledReminder> {
        val recorded = state.notifications.map { it.key }.toSet()
        return reminderOccasions(today)
            .filter { it.lead < it.daysUntil && "push" in it.subscription.channels.split(",") && it.key !in recorded }
            .mapNotNull { item ->
                val date = SimpleDate.parseISO(item.occasion.date) ?: return@mapNotNull null
                val o = item.occasion
                val (title, body) = ReadModels.notificationHeadline(o.label, o.subject, o.location, o.date, o.eventTitle, item.lead)
                ScheduledReminder(item.key, date.adding(-item.lead), title, body, o.eventId)
            }
            .sortedWith { a, b -> if (a.fireDate != b.fireDate) a.fireDate.compareTo(b.fireDate) else pyCompare(a.key, b.key) }
    }

    fun notificationFeed(limit: Int = 100): List<FeedItemModel> =
        state.notifications.sortedByDescending { it.id }.take(limit).map { feedItem(it) }
}
