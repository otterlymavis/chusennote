package com.chusennote.local

import com.chusennote.engine.EngineClock
import com.chusennote.engine.EngineError
import com.chusennote.engine.EngineGoldenTest
import com.chusennote.engine.EngineNetwork
import com.chusennote.engine.JSONValue
import com.chusennote.engine.SimpleDate
import com.chusennote.mobile.LocalRequests
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.net.URLEncoder

/** Golden replays for the store-side helpers (recorded from the Python server). */
class LocalStoreGoldenTest {
    @After
    fun tearDown() {
        EngineClock.override = null
    }

    private fun replay(function: String, check: (args: List<JSONValue>, result: JSONValue) -> String?) {
        val recorded = EngineGoldenTest.cases[function] ?: emptyList()
        assertFalse("no golden cases for $function", recorded.isEmpty())
        val failures = ArrayList<String>()
        for ((index, golden) in recorded.withIndex()) {
            EngineClock.override = SimpleDate.parseISO(golden["today"]?.stringValue)
            val difference = try {
                check(golden["args"]?.arrayValue ?: emptyList(), golden["result"] ?: JSONValue.Null)
            } catch (error: Exception) {
                "threw $error"
            }
            if (difference != null) failures.add("#$index: $difference")
        }
        EngineClock.override = null
        if (failures.isNotEmpty()) fail("$function: ${failures.size}/${recorded.size} cases differ\n" + failures.take(6).joinToString("\n"))
    }

    private fun text(value: JSONValue?): String? = when (value) {
        null, JSONValue.Null -> null
        is JSONValue.Str -> value.value
        else -> value.pyStr
    }

    private fun alertDicts(value: JSONValue): List<Map<String, String>> =
        (value.arrayValue ?: emptyList()).map { item -> (item.objectPairs ?: emptyList()).associate { it.first to (text(it.second) ?: "None") } }

    /** The recorded API dict of an event, as the store's model. */
    private fun eventModel(value: JSONValue): EventSummaryModel {
        fun list(key: String) = (value[key]?.arrayValue ?: emptyList()).mapNotNull { text(it) }
        val rounds = (value["rounds"]?.arrayValue ?: emptyList()).map { r ->
            TicketRoundModel(
                name = text(r["name"]) ?: "", platform = text(r["platform"]), url = text(r["url"]) ?: "",
                status = text(r["status"]) ?: "unknown", statusLabel = "", applicationStartAt = text(r["application_start_at"]),
                applicationEndAt = text(r["application_end_at"]), resultsDate = text(r["results_date"]),
                generalSaleDate = text(r["general_sale_date"]), paymentEndAt = text(r["payment_end_at"]),
                tradeStartAt = text(r["trade_start_at"]), tradeEndAt = text(r["trade_end_at"]), scheduleLabel = "",
                confidence = 0, roundType = "", roundTypeLabel = "", membershipRequired = "", membershipLabel = "",
                evidence = text(r["evidence"]) ?: "", roundKey = text(r["round_key"]) ?: "",
            )
        }
        return EventSummaryModel(
            id = EngineGoldenTest.int(value["id"]) ?: 0, watchId = EngineGoldenTest.int(value["watch_id"]) ?: 0,
            keyword = text(value["keyword"]) ?: "", watchKind = text(value["watch_kind"]) ?: "event", title = text(value["title"]) ?: "",
            status = "", statusLabel = "", officialUrl = text(value["official_url"]) ?: "", summary = text(value["summary"]),
            eventDates = list("event_dates"), venues = list("venues"), eventLocations = emptyList(), ticketRules = emptyList(),
            ticketPrices = emptyList(), organizers = emptyList(), lineup = emptyList(), updatedAt = "", venueLabel = "",
            matchReasons = emptyList(), relatedEvents = emptyList(), ticketLinks = emptyList(), manualSources = emptyList(), rounds = rounds,
        )
    }

    @Test
    fun lifecycleAlertsForRound() = replay("lifecycle_alerts_for_round") { args, result ->
        val got = LocalStore.lifecycleAlertsForRound(text(args[0]) ?: "", EngineGoldenTest.round(args[1]), EngineGoldenTest.date(args[2])!!)
        val want = alertDicts(result)
        if (got == want) null else "got $got want $want"
    }

    @Test
    fun ticketRoundKey() = replay("ticket_round_key") { args, result ->
        val got = LocalStore.ticketRoundKey(EngineGoldenTest.round(args[0]))
        if (got == text(result)) null else "got $got"
    }

    @Test
    fun venueLabel() = replay("venue_label") { args, result ->
        val venues = (args[0]["venues"]?.arrayValue ?: emptyList()).map { text(it) ?: "" }
        val got = ReadModels.venueLabel(venues, text(args[0]["title"]))
        if (got == text(result)) null else "got $got want ${text(result)}"
    }

    @Test
    fun roundScheduleLabel() = replay("round_schedule_label") { args, result ->
        val round = args[0]
        val got = ReadModels.roundScheduleLabel(
            text(round["application_start_at"]), text(round["application_end_at"]), text(round["results_date"]),
            text(round["payment_end_at"]), text(round["general_sale_date"]), text(round["trade_start_at"]), text(round["trade_end_at"]),
        )
        if (got == text(result)) null else "got $got want ${text(result)}"
    }

    @Test
    fun detectRoundLocation() = replay("detect_round_location") { args, result ->
        val got = ReadModels.detectRoundLocation(
            args[0]["name"]?.stringValue, args[0]["evidence"]?.stringValue, (args[1].arrayValue ?: emptyList()).mapNotNull { it.stringValue },
        )
        if (got == text(result)) null else "got $got want ${text(result)}"
    }

    @Test
    fun subscriptionOccasions() = replay("subscription_occasions") { args, result ->
        val subscription = args[0]
        val got = ReadModels.subscriptionOccasions(
            text(subscription["scope"]) ?: "", text(subscription["location"]) ?: "", text(subscription["round_key"]) ?: "", eventModel(args[1]),
        )
        val want = (result.arrayValue ?: emptyList()).map {
            ReadModels.Occasion(
                EngineGoldenTest.int(it["event_id"]) ?: 0, text(it["event_title"]), text(it["location"]) ?: "", text(it["label"]) ?: "",
                text(it["field"]) ?: "", text(it["date"]) ?: "", text(it["subject"]) ?: "", text(it["url"]) ?: "", text(it["kind"]) ?: "",
            )
        }
        if (got == want) null else "got $got want $want"
    }
}

/**
 * Serves canned HTML by URL; anything else fails like an unreachable page.
 * `piaListing`, when set, answers Pia's search (web search stays unreachable).
 */
private class FakeNetwork(val pages: Map<String, String>, val piaListing: String? = null) : EngineNetwork {
    val piaQueries = ArrayList<String>()

    override fun requestHTML(url: String, params: List<Pair<String, String>>): String {
        if (url == com.chusennote.engine.Pia.SEARCH_URL && piaListing != null) {
            piaQueries.add(params.first { it.first == "kw" }.second)
            return piaListing
        }
        if (params.isNotEmpty()) throw EngineError("unreachable: $url")
        return pages[url] ?: throw EngineError("unreachable: $url")
    }

    override fun requestJSON(url: String, headers: Map<String, String>, jsonBody: JSONValue?): JSONValue =
        throw EngineError("no JSON in tests")
}

private class RecordingReminders : ReminderScheduling {
    @Volatile
    var scheduled: List<ScheduledReminder> = emptyList()
    val delivered = ArrayList<String>()

    override fun replaceScheduled(reminders: List<ScheduledReminder>) {
        scheduled = reminders
    }

    override fun deliverNow(title: String, body: String, identifier: String, eventId: Int?) {
        synchronized(delivered) { delivered.add(title) }
    }
}

/** The local backend end to end against canned pages (no network). */
class LocalBackendTest {
    companion object {
        const val OFFICIAL_URL = "https://official.example/stage"
        val OFFICIAL_HTML = """
            <html><head><title>Example Musical 2027 | Official</title></head><body>
            <h1>Example Musical 2027</h1>
            <p>公演期間：2027年3月1日（月）～2027年3月20日（土）</p>
            <p>会場 東京 Example Theatre</p>
            <p>【オフィシャル先行】受付期間：2027年1月5日（火）12:00～2027年1月12日（火）23:59 抽選結果：2027年1月15日（金）</p>
            <p>一般発売 2027年2月1日（月）</p>
            <a href="https://t.pia.jp/pia/event/event.do?eventCd=123">チケットぴあ</a>
            </body></html>
        """.trimIndent()
    }

    @After
    fun tearDown() {
        EngineClock.override = null
    }

    private fun makeBackend(today: SimpleDate, file: File? = null, reminders: RecordingReminders = RecordingReminders()) =
        LocalBackend(
            file = file, network = FakeNetwork(mapOf(OFFICIAL_URL to OFFICIAL_HTML)), reminders = reminders,
            clock = { "${today.iso}T00:00:00+00:00" to today },
        ) to reminders

    private fun get(backend: LocalBackend, path: String): String = backend.respond("GET", path, "")

    private fun post(backend: LocalBackend, path: String, fields: Map<String, String>): String =
        backend.respond("POST", path, fields.entries.joinToString("&") { "${URLEncoder.encode(it.key, "UTF-8")}=${URLEncoder.encode(it.value, "UTF-8")}" })

    private fun objects(json: String): List<JSONObject> = JSONArray(json).let { array -> (0 until array.length()).map { array.getJSONObject(it) } }

    @Test
    fun watchWithSourceFindsRoundsAndSchedulesReminders() {
        val today = SimpleDate(2026, 12, 21)
        EngineClock.override = today
        val (backend, reminders) = makeBackend(today)

        val watch = JSONObject(post(backend, "/api/watchlist", mapOf("keyword" to "Example Musical", "kind" to "event")))
        assertEquals("Example Musical", watch.getString("keyword"))
        val watchId = watch.getInt("id").toString()
        val source = JSONObject(post(backend, "/api/sources", mapOf("watch" to watchId, "url" to OFFICIAL_URL, "label" to "Official")))
        assertEquals("official.example", source.getString("platform"))

        val alerts = objects(post(backend, "/api/run", mapOf("kind" to "event")))
        assertTrue("alerts: ${alerts.map { it.getString("type") }}", alerts.any { it.getString("type") == "new_lottery_round" })

        val events = objects(get(backend, "/api/events"))
        val event = events.first()
        assertEquals("Example Musical 2027 | Official", event.getString("title"))
        assertEquals("lottery_found", event.getString("status"))
        assertEquals(OFFICIAL_URL, event.getJSONArray("manual_sources").getJSONObject(0).getString("url"))
        val rounds = event.getJSONArray("rounds").let { array -> (0 until array.length()).map { array.getJSONObject(it) } }
        val presale = rounds.firstOrNull { it.getString("name") == "オフィシャル先行" }
        assertNotNull("rounds: ${rounds.map { it.getString("name") }}", presale)
        assertEquals("2027-01-05", presale!!.getString("application_start_at"))
        assertEquals("2027-01-12", presale.getString("application_end_at"))
        assertEquals("2027-01-15", presale.getString("results_date"))
        assertEquals("upcoming", presale.getString("status"))
        assertEquals("Apply 2027-01-05 – 2027-01-12 · Results 2027-01-15 · Sale 2027-02-01", presale.getString("schedule_label"))

        val upcoming = objects(get(backend, "/api/upcoming"))
        assertEquals("オフィシャル先行", upcoming.first().getString("round_name"))

        val feedAlerts = objects(get(backend, "/api/alerts"))
        assertTrue(feedAlerts.any { it.optString("type_label") == "New ticket round" && it.optString("watch_keyword") == "Example Musical" })

        // A reminder subscription schedules notifications for lead days ahead.
        val subscription = JSONObject(
            post(backend, "/api/subscriptions", mapOf("watch" to watchId, "scope" to "event_all", "channels" to "feed,push", "lead_days" to "7,1,0")),
        )
        assertEquals("7,1,0", subscription.getString("lead_days"))
        val opening = reminders.scheduled.firstOrNull { it.title == "Lottery application opens in 7 days" }
        assertNotNull("scheduled: ${reminders.scheduled.map { it.title }}", opening)
        assertEquals(SimpleDate(2026, 12, 29), opening!!.fireDate)
        assertTrue(opening.body, opening.body.startsWith("オフィシャル先行"))

        // Re-running finds nothing new.
        val second = objects(post(backend, "/api/run", mapOf("kind" to "event")))
        assertFalse(second.any { it.getString("type") == "new_lottery_round" })

        // Removing the watch hides its event and alerts; restoring brings them back.
        assertTrue(JSONObject(post(backend, "/api/watchlist/remove", mapOf("identifier" to watchId))).getBoolean("removed"))
        assertTrue(objects(get(backend, "/api/events")).isEmpty())
        assertEquals(listOf(true), objects(get(backend, "/api/watchlist?include_muted=1")).map { it.getBoolean("muted") })
        assertTrue(JSONObject(post(backend, "/api/watchlist/unmute", mapOf("identifier" to watchId))).getBoolean("unmuted"))
        assertEquals(1, objects(get(backend, "/api/events")).size)
    }

    @Test
    fun remindersAreRecordedOnTheirDayAcrossARestart() {
        val firstDay = SimpleDate(2026, 12, 21)
        EngineClock.override = firstDay
        val file = File.createTempFile("local-", ".json").also { it.delete() }
        try {
            val (backend, _) = makeBackend(firstDay, file)
            val watchId = JSONObject(post(backend, "/api/watchlist", mapOf("keyword" to "Example Musical"))).getInt("id").toString()
            post(backend, "/api/sources", mapOf("watch" to watchId, "url" to OFFICIAL_URL, "label" to ""))
            post(backend, "/api/run", mapOf("kind" to "event"))
            post(backend, "/api/subscriptions", mapOf("watch" to watchId, "scope" to "event_all"))
            assertTrue(objects(post(backend, "/api/notifications/run", emptyMap())).isEmpty())

            // A new backend reads the saved file; on the day before results it records the reminder once.
            val resultsEve = SimpleDate(2027, 1, 14)
            EngineClock.override = resultsEve
            val (reopened, _) = makeBackend(resultsEve, file)
            val due = objects(post(reopened, "/api/notifications/run", emptyMap()))
            assertTrue("due: ${due.map { it.getString("title") }}", due.any { it.getString("title") == "Lottery results announced in 1 day" })
            assertFalse("closed windows are past", due.any { it.getString("field") == "application_end_at" })
            assertTrue(objects(post(reopened, "/api/notifications/run", emptyMap())).isEmpty())
            assertEquals(due.size, objects(get(reopened, "/api/notifications?limit=100")).size)
        } finally {
            file.delete()
        }
    }

    @Test
    fun dueRemindersAreShownOnlyForThePushChannel() {
        val firstDay = SimpleDate(2026, 12, 21)
        EngineClock.override = firstDay
        val file = File.createTempFile("local-", ".json").also { it.delete() }
        try {
            val (backend, _) = makeBackend(firstDay, file)
            val watchId = JSONObject(post(backend, "/api/watchlist", mapOf("keyword" to "Example Musical"))).getInt("id").toString()
            post(backend, "/api/sources", mapOf("watch" to watchId, "url" to OFFICIAL_URL, "label" to ""))
            post(backend, "/api/run", mapOf("kind" to "event"))
            post(backend, "/api/subscriptions", mapOf("watch" to watchId, "scope" to "event_all", "channels" to "feed,push"))

            val resultsDay = SimpleDate(2027, 1, 15)
            EngineClock.override = resultsDay
            val reminders = RecordingReminders()
            val (reopened, _) = makeBackend(resultsDay, file, reminders)
            reopened.deliverDueReminders()
            assertTrue("delivered: ${reminders.delivered}", reminders.delivered.contains("Lottery results announced today"))
            assertTrue("next reminder is scheduled", reminders.scheduled.isNotEmpty())
        } finally {
            file.delete()
        }
    }

    @Test
    fun pastedPageURLBecomesAWatchNamedAfterThePage() {
        val today = SimpleDate(2026, 12, 21)
        EngineClock.override = today
        val (backend, _) = makeBackend(today)
        val response = JSONObject(post(backend, "/api/event/add", mapOf("keyword" to "", "title" to "", "url" to OFFICIAL_URL, "snippet" to "")))
        assertTrue(response.getBoolean("added"))
        val watches = objects(get(backend, "/api/watchlist"))
        assertEquals(listOf("Example Musical 2027 | Official"), watches.map { it.getString("keyword") })
        val events = objects(get(backend, "/api/events"))
        assertEquals(OFFICIAL_URL, events.first().getString("official_url"))
        assertTrue(events.first().getJSONArray("rounds").length() > 0)
        assertFalse(watches.first().isNull("last_checked_at"))
    }

    @Test
    fun validationMessagesMatchTheServer() {
        val (backend, _) = makeBackend(SimpleDate(2026, 12, 21))
        assertHTTP400(backend, "/api/watchlist", mapOf("keyword" to "  "), "keyword is required")
        assertHTTP400(backend, "/api/sources", mapOf("watch" to "nope", "url" to "https://official.example/", "label" to ""), "Watch not found: nope")
        assertHTTP400(
            backend, "/api/sources", mapOf("watch" to "1", "url" to "http://localhost/x", "label" to ""),
            "Public source must be a credential-free public HTTP(S) URL",
        )
        assertHTTP400(backend, "/api/event/add", mapOf("url" to "ftp://example.com"), "Pick a public credential-free HTTP(S) event page.")
        post(backend, "/api/watchlist", mapOf("keyword" to "A"))
        assertHTTP400(backend, "/api/subscriptions", mapOf("watch" to "1", "scope" to "everything"), "Unknown notification scope: everything")
    }

    @Test
    fun runReportsWhenNothingCouldBeChecked() {
        val (backend, _) = makeBackend(SimpleDate(2026, 12, 21))
        post(backend, "/api/watchlist", mapOf("keyword" to "Unreachable Show"))
        try {
            post(backend, "/api/run", mapOf("kind" to "event"))
            fail("expected an error")
        } catch (error: LocalRequests.LocalHttpException) {
            assertEquals(502, error.statusCode)
            assertTrue(error.message, error.message!!.startsWith("Could not check watches."))
        }
        assertFalse(objects(get(backend, "/api/watchlist")).first().isNull("last_checked_at"))
    }

    @Test
    fun anUnreadableStateFileIsSetAsideNotOverwritten() {
        val folder = File(System.getProperty("java.io.tmpdir"), "local-${System.nanoTime()}").also { it.mkdirs() }
        try {
            val file = File(folder, "local.json")
            file.writeText("{\"watches\": [", Charsets.UTF_8)
            val (backend, _) = makeBackend(SimpleDate(2026, 12, 21), file)
            post(backend, "/api/watchlist", mapOf("keyword" to "After"))
            val kept = folder.listFiles()!!.filter { it.name.startsWith("local.json.unreadable-") }
            assertEquals(1, kept.size)
            assertEquals("{\"watches\": [", kept[0].readText(Charsets.UTF_8))
            assertEquals(listOf("After"), objects(get(makeBackend(SimpleDate(2026, 12, 21), file).first, "/api/watchlist")).map { it.getString("keyword") })
        } finally {
            folder.deleteRecursively()
        }
    }

    @Test
    fun cnPlayguideListingsAnswerEventSearchAndGiveKeywordWatchesLotteries() {
        val today = SimpleDate(2026, 12, 25)
        EngineClock.override = today
        val listing = """
            <table><tr><td><a id="SearchResult_CategoryListDataGrid__ctl2_CategoryListDataGridkouenNameHyperLink" href="evtdtl.aspx?ecd=CNW00001">ミュージカル『星の劇場』</a></td>
            <td><span class="uketukejoukyou">1/12(火) 23:59まで先行抽選予約受付中</span></td>
            <td><span class="HatubaiIcon"><p class='acceptingIcon'>受付中</p></span></td>
            <td><span id="x_CategoryListDataGridjouenDateLabel">2/10（水）～2/28（日）</span></td>
            <td><span id="x_CategoryListDataGridkaijoNameLabel">会場名－博多星の劇場</span></td></tr></table>
        """.trimIndent()
        val searchURL = com.chusennote.engine.CnPlayguide.searchURL("星の劇場")
        val network = FakeNetwork(mapOf(searchURL to listing))
        val backend = LocalBackend(file = null, network = network, reminders = RecordingReminders(), clock = { "2026-12-25T00:00:00+00:00" to today })

        val found = objects(get(backend, "/api/event/search?keyword=" + URLEncoder.encode("星の劇場", "UTF-8")))
        assertEquals(listOf("https://www.cnplayguide.com/evt/evtdtl.aspx?ecd=CNW00001"), found.map { it.getString("url") })
        assertEquals("CNプレイガイド · 1/12(火) 23:59まで先行抽選予約受付中 · 2/10（水）～2/28（日） · 博多星の劇場", found[0].getString("snippet"))

        post(backend, "/api/watchlist", mapOf("keyword" to "星の劇場"))
        post(backend, "/api/run", mapOf("kind" to "event"))
        val round = objects(get(backend, "/api/events")).first().getJSONArray("rounds").getJSONObject(0)
        assertEquals("先行抽選予約", round.getString("name"))
        assertEquals("2027-01-12", round.getString("application_end_at"))
        assertEquals("CNプレイガイド", round.getString("platform_label"))
    }

    @Test
    fun piaListingsAnswerEventSearchAndGiveKeywordWatchesRounds() {
        val today = SimpleDate(2027, 1, 10)
        EngineClock.override = today
        val listing = """
            <section class="sales_data"><header><h3 class="sales_data_title">
              <a href="http://t.pia.jp/pia/event/event.do?eventBundleCd=b0000001">ミュージカル「星の劇場」</a></h3></header>
              <div class="event_link"><a href="https://ticket.pia.jp/pia/ticketInformation.do?eventCd=&amp;lotRlsCd=11111"><ul>
                <li class="is_title">ミュージカル「星の劇場」★2次受付〔東京〕</li>
                <li class="is_date"><span class="dt"><time itemprop="startDate" datetime="2027-02-10T00:00:00+09:00"></time></span></li>
                <li class="is_place"><span itemprop="name">星の劇場ホール</span>
                  (<span itemprop="address"><span itemprop="addressRegion">東京都</span></span>)</li>
                <li class="is_status"><span class="is_red">抽選受付中</span> ～2027/1/12(火) 23:59</li>
              </ul></a></div>
            </section>
            <section class="sales_data"><header><h3 class="sales_data_title">
              <a href="http://t.pia.jp/pia/event/event.do?eventCd=3000001">月夜のコンサート</a></h3></header>
            </section>
        """.trimIndent()
        val network = FakeNetwork(emptyMap(), listing)
        val backend = LocalBackend(file = null, network = network, reminders = RecordingReminders(), clock = { "2027-01-10T00:00:00+00:00" to today })

        // Web search is unreachable, yet Find Event Page answers from Pia.
        val found = objects(get(backend, "/api/event/search?keyword=" + URLEncoder.encode("星の劇場", "UTF-8")))
        assertEquals(listOf("ミュージカル「星の劇場」"), found.map { it.getString("title") })
        assertEquals("チケットぴあ · 抽選受付中 ～2027/1/12(火) 23:59 · 2027-02-10 · 星の劇場ホール(東京都)", found[0].getString("snippet"))

        // A keyword watch gets the listing's round, with its closing reminder.
        post(backend, "/api/watchlist", mapOf("keyword" to "星の劇場"))
        val alerts = objects(post(backend, "/api/run", mapOf("kind" to "event")))
        assertTrue("alerts: ${alerts.map { it.getString("type") }}", alerts.any { it.getString("type") == "new_lottery_round" })
        val event = objects(get(backend, "/api/events")).first()
        val round = event.getJSONArray("rounds").getJSONObject(0)
        assertEquals("2次受付〔東京〕", round.getString("name"))
        assertEquals("2027-01-12", round.getString("application_end_at"))
        assertEquals("pia", round.getString("platform"))
        assertEquals("チケットぴあ", round.getString("platform_label"))
        assertTrue(
            event.getJSONArray("ticket_links").let { links -> (0 until links.length()).any { links.getJSONObject(it).getString("url").endsWith("eventBundleCd=b0000001") } },
        )
        assertTrue(network.piaQueries.all { it == "星の劇場" })
    }

    @Test
    fun unknownPathsAre404() {
        val (backend, _) = makeBackend(SimpleDate(2026, 12, 21))
        try {
            get(backend, "/api/auth/me")
            fail("expected 404")
        } catch (error: LocalRequests.LocalHttpException) {
            assertEquals(404, error.statusCode)
        }
    }

    private fun assertHTTP400(backend: LocalBackend, path: String, fields: Map<String, String>, message: String) {
        try {
            post(backend, path, fields)
            fail("expected HTTP 400 for $path")
        } catch (error: LocalRequests.LocalHttpException) {
            assertEquals(400, error.statusCode)
            assertEquals(message, error.message)
        }
    }
}
