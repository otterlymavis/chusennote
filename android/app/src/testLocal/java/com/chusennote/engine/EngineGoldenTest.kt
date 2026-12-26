package com.chusennote.engine

import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.fail
import org.junit.Test

/**
 * Replays inputs/outputs recorded from the Python engine while its test suite
 * ran (ios/Tests/Standalone/golden_recorder.py), so the Kotlin port is checked
 * against the real implementation rather than against hand-written expectations.
 * The iOS port replays the same file.
 */
class EngineGoldenTest {
    companion object {
        val cases: Map<String, List<JSONValue>> by lazy {
            // Gradle copies the file in as a test resource (see copyGoldenCases),
            // so the same load works on the JVM and on a device.
            val stream = EngineGoldenTest::class.java.classLoader!!.getResourceAsStream("golden_cases.json")
                ?: error("golden_cases.json is not on the test classpath")
            val text = stream.use { it.readBytes().toString(Charsets.UTF_8) }
            val root = JSONValue.parse(text) as? JSONValue.Obj ?: error("golden_cases.json did not parse")
            root.pairs.associate { it.first to (it.second.arrayValue ?: emptyList()) }
        }

        fun str(value: JSONValue?): String? = value?.stringValue
        fun strings(value: JSONValue?): List<String> = value?.arrayValue?.mapNotNull { it.stringValue } ?: emptyList()
        fun int(value: JSONValue?): Int? = when (value) {
            is JSONValue.IntV -> value.value.toInt()
            is JSONValue.DoubleV -> value.value.toInt()
            else -> null
        }
        fun double(value: JSONValue?): Double? = when (value) {
            is JSONValue.IntV -> value.value.toDouble()
            is JSONValue.DoubleV -> value.value
            else -> null
        }
        fun bool(value: JSONValue?): Boolean? = (value as? JSONValue.Bool)?.value

        fun link(value: JSONValue) = EngineLink(str(value["label"]) ?: "", str(value["url"]) ?: "")

        fun page(value: JSONValue) = EnginePage(
            url = str(value["url"]) ?: "",
            title = str(value["title"]) ?: "",
            text = str(value["text"]) ?: "",
            links = (value["links"]?.arrayValue ?: emptyList()).map { link(it) },
            structuredData = value["structured_data"]?.arrayValue ?: emptyList(),
            discoveryLinks = (value["discovery_links"]?.arrayValue ?: emptyList()).map { link(it) },
        )

        fun round(value: JSONValue) = EngineRound(
            source = str(value["source"]) ?: "",
            url = str(value["url"]) ?: "",
            name = str(value["name"]) ?: "",
            lotteryStart = str(value["lottery_start"]),
            lotteryEnd = str(value["lottery_end"]),
            resultsDate = str(value["results_date"]),
            generalSaleDate = str(value["general_sale_date"]),
            paymentDeadline = str(value["payment_deadline"]),
            evidence = str(value["evidence"]) ?: "",
            roundNumber = int(value["round_number"]),
            platform = str(value["platform"]),
            applicationStartAt = str(value["application_start_at"]),
            applicationEndAt = str(value["application_end_at"]),
            paymentStartAt = str(value["payment_start_at"]),
            paymentEndAt = str(value["payment_end_at"]),
            tradeStartAt = str(value["trade_start_at"]),
            tradeEndAt = str(value["trade_end_at"]),
            confidence = int(value["confidence"]) ?: 50,
            status = str(value["status"]) ?: "unknown",
            roundType = str(value["round_type"]) ?: "unknown",
            membershipRequired = str(value["membership_required"]) ?: "unknown",
        )

        fun date(value: JSONValue?): SimpleDate? =
            if (value != null && str(value["__type"]) == "date") SimpleDate.parseISO(str(value["value"])) else null

        /** Positional or keyword argument. */
        fun arg(args: List<JSONValue>, kwargs: JSONValue, index: Int, name: String): JSONValue? =
            if (index < args.size) args[index] else kwargs[name]

        fun describe(round: EngineRound): String =
            "${round.name} [${round.platform ?: round.source}] app=${round.applicationStartAt}…${round.applicationEndAt} " +
                "lot=${round.lotteryStart}…${round.lotteryEnd} res=${round.resultsDate} sale=${round.generalSaleDate} " +
                "pay=${round.paymentDeadline}/${round.paymentEndAt} trade=${round.tradeStartAt}…${round.tradeEndAt} " +
                "status=${round.status} type=${round.roundType} member=${round.membershipRequired} conf=${round.confidence} " +
                "num=${round.roundNumber} ev=${round.evidence.take(80)}"

        fun compareRounds(actual: List<EngineRound>, expected: JSONValue): String? {
            val want = (expected.arrayValue ?: emptyList()).map { round(it) }
            if (actual == want) return null
            if (actual.size != want.size) {
                return "count ${actual.size} != ${want.size}\n  got: ${actual.map { describe(it) }}\n  want: ${want.map { describe(it) }}"
            }
            for ((got, expectedRound) in actual.zip(want)) {
                if (got != expectedRound) return "\n  got:  ${describe(got)}\n  want: ${describe(expectedRound)}"
            }
            return null
        }

        fun compareStrings(actual: List<String>, expected: JSONValue): String? {
            val want = strings(expected)
            return if (actual == want) null else "got $actual want $want"
        }

        fun searchResult(value: JSONValue) =
            EngineSearchResult(str(value["title"]) ?: "", str(value["url"]) ?: "", str(value["snippet"]) ?: "")

        fun piaSale(value: JSONValue) = PiaSale(
            str(value["title"]) ?: "", str(value["url"]) ?: "", str(value["status"]) ?: "", str(value["period"]) ?: "",
            str(value["start_date"]), str(value["end_date"]), strings(value["venues"]),
        )

        fun piaEvent(value: JSONValue) =
            PiaEvent(str(value["title"]) ?: "", str(value["url"]) ?: "", (value["sales"]?.arrayValue ?: emptyList()).map { piaSale(it) })

        fun piaEvents(value: JSONValue?): List<PiaEvent> = (value?.arrayValue ?: emptyList()).map { piaEvent(it) }
    }

    @After
    fun tearDown() {
        EngineClock.override = null
    }

    /** Runs every recorded case of `function`; `check` returns null on a match or a description of the difference. */
    private fun replay(function: String, check: (args: List<JSONValue>, kwargs: JSONValue, result: JSONValue) -> String?) {
        val recorded = cases[function] ?: emptyList()
        assertFalse("no golden cases for $function", recorded.isEmpty())
        val failures = ArrayList<String>()
        for ((index, golden) in recorded.withIndex()) {
            EngineClock.override = SimpleDate.parseISO(str(golden["today"]))
            val args = golden["args"]?.arrayValue ?: emptyList()
            val kwargs = golden["kwargs"] ?: JSONValue.Obj(emptyList())
            val difference = try {
                check(args, kwargs, golden["result"] ?: JSONValue.Null)
            } catch (error: Exception) {
                "threw $error"
            }
            if (difference != null) failures.add("#$index: $difference")
        }
        EngineClock.override = null
        if (failures.isNotEmpty()) {
            fail("$function: ${failures.size}/${recorded.size} cases differ\n" + failures.take(6).joinToString("\n"))
        }
    }

    // MARK: Parsing

    @Test
    fun parsePage() = replay("parse_page") { args, _, result ->
        val page = EngineHTML.parsePage(str(args[0]) ?: "", str(args[1]) ?: "")
        val want = page(result)
        when {
            page.title != want.title -> "title '${page.title}' != '${want.title}'"
            page.text != want.text -> "text\n  got:  ${page.text.take(300)}\n  want: ${want.text.take(300)}"
            page.links != want.links -> "links got ${page.links.take(5)} want ${want.links.take(5)}"
            page.discoveryLinks != want.discoveryLinks -> "discovery got ${page.discoveryLinks} want ${want.discoveryLinks}"
            page.structuredData != want.structuredData ->
                "structured got ${page.structuredData.map { it.compactDump }} want ${want.structuredData.map { it.compactDump }}"
            else -> null
        }
    }

    @Test
    fun parseDiscoveryDocument() = replay("parse_discovery_document") { args, kwargs, result ->
        val limit = int(arg(args, kwargs, 2, "limit")) ?: 1000
        val (pages, manifests) = EngineHTML.parseDiscoveryDocument(str(args[0]) ?: "", str(args[1]) ?: "", limit)
        val parts = result.arrayValue ?: emptyList()
        val wantPages = (parts.firstOrNull()?.arrayValue ?: emptyList()).map { link(it) }
        val wantManifests = strings(parts.getOrNull(1))
        if (pages == wantPages && manifests == wantManifests) null else "got $pages $manifests want $wantPages $wantManifests"
    }

    // MARK: Text extraction

    @Test
    fun extractEventDates() = replay("extract_event_dates") { args, _, result ->
        compareStrings(Extract.extractEventDates(str(args[0]) ?: ""), result)
    }

    @Test
    fun extractVenues() = replay("extract_venues") { args, _, result -> compareStrings(Extract.extractVenues(str(args[0]) ?: ""), result) }

    @Test
    fun extractOrganizers() = replay("extract_organizers") { args, _, result ->
        compareStrings(Extract.extractOrganizers(str(args[0]) ?: ""), result)
    }

    @Test
    fun extractLineup() = replay("extract_lineup") { args, _, result -> compareStrings(Extract.extractLineup(str(args[0]) ?: ""), result) }

    @Test
    fun extractTicketRuleItems() = replay("extract_ticket_rule_items") { args, kwargs, result ->
        val limit = int(arg(args, kwargs, 1, "limit")) ?: 6
        compareStrings(Extract.extractTicketRuleItems(str(args[0]) ?: "", limit), result)
    }

    @Test
    fun extractTicketPriceItems() = replay("extract_ticket_price_items") { args, kwargs, result ->
        val limit = int(arg(args, kwargs, 1, "limit")) ?: 6
        compareStrings(Extract.extractTicketPriceItems(str(args[0]) ?: "", limit), result)
    }

    @Test
    fun extractTicketLinks() = replay("extract_ticket_links") { args, _, result ->
        val got = Extract.extractTicketLinks(page(args[0]))
        val want = (result.arrayValue ?: emptyList()).map { link(it) }
        if (got == want) null else "got $got want $want"
    }

    @Test
    fun tourVenueFromWindow() = replay("tour_venue_from_window") { args, _, result ->
        val got = Extract.tourVenueFromWindow(str(args[0]) ?: "")
        if (got == str(result)) null else "got $got want ${str(result)}"
    }

    @Test
    fun extractTourDates() = replay("extract_tour_dates") { args, _, result ->
        val got = Extract.extractTourDates(page(args[0]))
        val want = (result.arrayValue ?: emptyList()).map {
            Extract.TourEntry(
                str(it["date"]) ?: "", str(it["date_text"]) ?: "", str(it["title"]) ?: "", str(it["venue"]) ?: "",
                (str(it["ended"]) ?: "") == "1",
            )
        }
        if (got == want) null else "got $got want $want"
    }

    // MARK: Event info and rounds

    @Test
    fun buildEventInfo() = replay("build_event_info") { args, _, result ->
        val info = Extract.buildEventInfo(str(args[0]) ?: "", (args[1].arrayValue ?: emptyList()).map { page(it) })
        val differences = ArrayList<String>()
        fun check(name: String, got: List<String>, key: String) {
            val want = strings(result[key])
            if (got != want) differences.add("$name got $got want $want")
        }
        if (info.officialPage != str(result["official_page"])) differences.add("official_page")
        if (info.title != str(result["title"])) differences.add("title ${info.title} != ${str(result["title"])}")
        if (info.summary != str(result["summary"])) differences.add("summary ${info.summary} != ${str(result["summary"])}")
        check("dates", info.eventDates, "event_dates")
        check("venues", info.venues, "venues")
        check("rules", info.ticketRules, "ticket_rules")
        check("prices", info.ticketPrices, "ticket_prices")
        check("organizers", info.organizers, "organizers")
        check("lineup", info.lineup, "lineup")
        val wantLinks = (result["ticket_links"]?.arrayValue ?: emptyList()).map { link(it) }
        if (info.ticketLinks != wantLinks) differences.add("links got ${info.ticketLinks} want $wantLinks")
        if (differences.isEmpty()) null else differences.joinToString("; ")
    }

    @Test
    fun extractTicketRounds() = replay("extract_ticket_rounds") { args, _, result ->
        compareRounds(Extract.extractTicketRounds(page(args[0])), result)
    }

    @Test
    fun extractTicketRoundsForPage() = replay("extract_ticket_rounds_for_page") { args, _, result ->
        compareRounds(Extract.extractTicketRoundsForPage(page(args[0])), result)
    }

    @Test
    fun clearPerformanceWindowRounds() = replay("clear_performance_window_rounds") { args, kwargs, result ->
        val rounds = (args[0].arrayValue ?: emptyList()).map { round(it) }
        val dates = strings(arg(args, kwargs, 1, "event_dates"))
        compareRounds(Extract.clearPerformanceWindowRounds(rounds, dates), result)
    }

    @Test
    fun dedupeTicketRounds() = replay("dedupe_ticket_rounds") { args, kwargs, result ->
        val rounds = (args[0].arrayValue ?: emptyList()).map { round(it) }
        compareRounds(Extract.dedupeTicketRounds(rounds, date(arg(args, kwargs, 1, "today"))), result)
    }

    @Test
    fun normalizeTicketRound() = replay("normalize_ticket_round") { args, kwargs, result ->
        val today = date(arg(args, kwargs, 1, "today"))
        compareRounds(listOf(Extract.normalizeTicketRound(round(args[0]), today)), JSONValue.Arr(listOf(result)))
    }

    @Test
    fun computeTicketStatus() = replay("compute_ticket_status") { args, kwargs, result ->
        val got = Extract.computeTicketStatus(round(args[0]), date(arg(args, kwargs, 1, "today")))
        if (got == str(result)) null else "got $got want ${str(result)} for ${describe(round(args[0]))}"
    }

    @Test
    fun normalizeDate() = replay("normalize_date") { args, kwargs, result ->
        val got = Extract.normalizeDate(str(args[0]) ?: "", int(arg(args, kwargs, 1, "year_hint")))
        if (got == str(result)) null else "${str(args[0])} got $got want ${str(result)}"
    }

    // MARK: Search

    @Test
    fun decodeBingURL() = replay("decode_bing_url") { args, _, result ->
        val got = EngineSearch.decodeBingURL(str(args[0]) ?: "")
        if (got == str(result)) null else "got $got want ${str(result)}"
    }

    @Test
    fun keywordOverlap() = replay("keyword_overlap") { args, _, result ->
        val got = EngineSearch.keywordOverlap(str(args[0]) ?: "", str(args[1]) ?: "")
        if (Math.abs(got - (double(result) ?: Double.NaN)) < 1e-9) null else "${args[0].pyRepr} got $got want ${result.pyRepr}"
    }

    @Test
    fun keywordMatchesText() = replay("keyword_matches_text") { args, _, result ->
        val got = EngineSearch.keywordMatchesText(str(args[0]) ?: "", str(args[1]) ?: "")
        if (got == bool(result)) null else "${args[0].pyRepr} in ${(str(args[1]) ?: "").take(80)} got $got"
    }

    @Test
    fun officialScore() = replay("official_score") { args, _, result ->
        val got = EngineSearch.officialScore(searchResult(args[0]), str(args[1]) ?: "")
        if (Math.abs(got - (double(result) ?: Double.NaN)) < 1e-9) null else "${args[0].compactDump} got $got want ${result.pyRepr}"
    }

    @Test
    fun chooseOfficialResults() = replay("choose_official_results") { args, kwargs, result ->
        val limit = int(arg(args, kwargs, 2, "limit")) ?: 3
        val got = EngineSearch.chooseOfficialResults((args[0].arrayValue ?: emptyList()).map { searchResult(it) }, str(args[1]) ?: "", limit)
        val want = (result.arrayValue ?: emptyList()).map { searchResult(it) }
        if (got == want) null else "got ${got.map { it.url }} want ${want.map { it.url }}"
    }

    @Test
    fun pageMatchesKeyword() = replay("page_matches_keyword") { args, _, result ->
        val got = EngineSearch.pageMatchesKeyword(str(args[0]) ?: "", page(args[1]))
        if (got == bool(result)) null else "got $got"
    }

    // MARK: Small helpers

    @Test
    fun isPublicFetchURL() = replay("is_public_fetch_url") { args, _, result ->
        val got = EngineURL.isPublicFetch(str(args[0]))
        if (got == bool(result)) null else "${args[0].pyRepr} got $got"
    }

    @Test
    fun isActionableTicketLink() = replay("is_actionable_ticket_link") { args, kwargs, result ->
        val got = EngineURL.isActionableTicketLink(str(args[0]) ?: "", str(arg(args, kwargs, 1, "label")) ?: "")
        if (got == bool(result)) null else "${str(args[0])} got $got"
    }

    @Test
    fun parseRoundNumber() = replay("parse_round_number") { args, _, result ->
        val got = RoundNaming.parseRoundNumber(str(args[0]) ?: "")
        if (got == int(result)) null else "${str(args[0])} got $got"
    }

    @Test
    fun stableHash() = replay("stable_hash") { args, _, result ->
        val got = EngineText.stableHash(str(args[0]) ?: "")
        if (got == str(result)) null else "got $got"
    }

    @Test
    fun parsePiaListings() = replay("parse_pia_listings") { args, _, result ->
        val got = Pia.parseListings(str(args[0]) ?: "")
        val want = piaEvents(result)
        if (got == want) null else "got $got\nwant $want"
    }

    @Test
    fun parsePiaVenues() = replay("parse_pia_venues") { args, _, result ->
        val got = Pia.parseVenues(str(args[0]) ?: "")
        if (got == strings(result)) null else "got $got want ${result.pyRepr}"
    }

    @Test
    fun piaRoundName() = replay("pia_round_name") { args, _, result ->
        val got = Pia.roundName(piaSale(args[0]))
        if (got == str(result)) null else "got $got want ${str(result)}"
    }

    @Test
    fun piaSaleRound() = replay("pia_sale_round") { args, _, result ->
        val got = Pia.saleRound(piaSale(args[0]))
        if (result == JSONValue.Null) {
            if (got == null) null else "got ${describe(got)} want None"
        } else {
            compareRounds(listOfNotNull(got), JSONValue.Arr(listOf(result)))
        }
    }

    @Test
    fun piaEventSummary() = replay("pia_event_summary") { args, _, result ->
        val got = Pia.eventSummary(piaEvent(args[0]))
        if (got == str(result)) null else "got $got want ${str(result)}"
    }

    @Test
    fun piaMatchingEvents() = replay("pia_matching_events") { args, kwargs, result ->
        val limit = int(arg(args, kwargs, 2, "limit")) ?: Pia.MAX_EVENTS
        val strict = arg(args, kwargs, 3, "strict")?.let { bool(it) } ?: false
        val got = Pia.matchingEvents(str(args[0]) ?: "", piaEvents(args[1]), limit, strict)
        if (got == piaEvents(result)) null else "got ${got.map { it.title }} want ${piaEvents(result).map { it.title }}"
    }

    @Test
    fun piaKeywordMatches() = replay("pia_keyword_matches") { args, _, result ->
        val got = Pia.keywordMatches(str(args[0]) ?: "", str(args[1]) ?: "")
        if (got == bool(result)) null else "${args[0].pyRepr} in ${args[1].pyRepr} got $got"
    }

    private fun codePairs(value: JSONValue): Set<Pair<String, String>> =
        (value.arrayValue ?: emptyList()).mapNotNull { it.arrayValue }.map { (str(it[0]) ?: "") to (str(it[1]) ?: "") }.toSet()

    @Test
    fun piaEventCodes() = replay("pia_event_codes") { args, _, result ->
        val got = Pia.eventCodes(str(args[0]) ?: "")
        if (got == codePairs(result)) null else "${args[0].pyRepr} got $got want ${result.pyRepr}"
    }

    @Test
    fun piaListedCodes() = replay("pia_listed_codes") { args, _, result ->
        val got = Pia.listedCodes(piaEvent(args[0]))
        if (got == codePairs(result)) null else "got $got want ${result.pyRepr}"
    }

    @Test
    fun piaEventKey() = replay("pia_event_key") { args, _, result ->
        val got = Pia.eventKey(str(args[0]) ?: "")
        val want = result.arrayValue?.let { (str(it[0]) ?: "") to (str(it[1]) ?: "") }
        if (got == want) null else "got $got want ${result.pyRepr}"
    }

    @Test
    fun platformLabel() = replay("platform_label") { args, _, result ->
        val got = com.chusennote.local.ReadModels.platformLabel(str(args.getOrNull(0)))
        if (got == str(result)) null else "${args.getOrNull(0)?.pyRepr} got $got want ${str(result)}"
    }

    // MARK: CN Playguide

    private fun cnEvent(value: JSONValue) = CnEvent(
        str(value["title"]) ?: "", str(value["url"]) ?: "", str(value["status"]) ?: "",
        str(value["state"]) ?: "", str(value["dates"]) ?: "", str(value["venue"]) ?: "",
    )

    private fun cnEvents(value: JSONValue?) = (value?.arrayValue ?: emptyList()).map { cnEvent(it) }

    @Test
    fun parseCnListings() = replay("parse_cn_listings") { args, _, result ->
        val got = CnPlayguide.parseListings(str(args[0]) ?: "")
        if (got == cnEvents(result)) null else "got $got\nwant ${cnEvents(result)}"
    }

    @Test
    fun cnQuote() = replay("cn_quote") { args, _, result ->
        val got = CnPlayguide.quote(str(args[0]) ?: "")
        if (got == str(result)) null else "${args[0].pyRepr} got $got want ${str(result)}"
    }

    @Test
    fun cnNextDate() = replay("cn_next_date") { args, kwargs, result ->
        val got = CnPlayguide.nextDate(int(args[0]) ?: 0, int(args[1]) ?: 0, date(arg(args, kwargs, 2, "today"))!!)
        if (got == str(result)) null else "${args.map { it.pyRepr }} got $got want ${str(result)}"
    }

    @Test
    fun cnSaleRound() = replay("cn_sale_round") { args, kwargs, result ->
        val got = CnPlayguide.saleRound(cnEvent(args[0]), date(arg(args, kwargs, 1, "today")))
        if (result == JSONValue.Null) {
            if (got == null) null else "got ${describe(got)} want None"
        } else {
            compareRounds(listOfNotNull(got), JSONValue.Arr(listOf(result)))
        }
    }

    @Test
    fun cnEventSummary() = replay("cn_event_summary") { args, _, result ->
        val got = CnPlayguide.eventSummary(cnEvent(args[0]))
        if (got == str(result)) null else "got $got want ${str(result)}"
    }

    @Test
    fun cnEventCode() = replay("cn_event_code") { args, _, result ->
        val got = CnPlayguide.eventCode(str(args[0]) ?: "")
        if (got == str(result)) null else "${args[0].pyRepr} got $got want ${result.pyRepr}"
    }

    @Test
    fun cnSaleDate() = replay("cn_sale_date") { args, kwargs, result ->
        val got = CnPlayguide.saleDate(str(args[0]) ?: "", date(arg(args, kwargs, 1, "today"))!!)
        if (got == str(result)) null else "${args[0].pyRepr} got $got want ${result.pyRepr}"
    }

    @Test
    fun cnPageRounds() = replay("cn_page_rounds") { args, kwargs, result ->
        val got = CnPlayguide.pageRounds(str(args[0]) ?: "", str(args[1]) ?: "", date(arg(args, kwargs, 2, "today")))
        if (result == JSONValue.Null) {
            if (got == null) null else "got ${got.map { describe(it) }} want None"
        } else {
            compareRounds(got ?: emptyList(), result)
        }
    }

    @Test
    fun cnMatchingEvents() = replay("cn_matching_events") { args, kwargs, result ->
        val limit = int(arg(args, kwargs, 2, "limit")) ?: CnPlayguide.MAX_EVENTS
        val strict = arg(args, kwargs, 3, "strict")?.let { bool(it) } ?: false
        val got = CnPlayguide.matchingEvents(str(args[0]) ?: "", cnEvents(args[1]), limit, strict)
        if (got == cnEvents(result)) null else "got ${got.map { it.title }} want ${cnEvents(result).map { it.title }}"
    }
}
