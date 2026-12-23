package com.chusennote.engine

// Port of chusennote/pia.py: Pia (チケットぴあ) ticket search. Pia's search
// page loads its result list from /pia/rlsInfo.do, a plain HTML fragment that
// Pia's robots.txt does not restrict; each event lists its sale rounds with
// their status and dates. eplus (robots.txt disallows its search) and Lawson
// Ticket (refuses non-browser clients) stay as plain search links.

data class PiaSale(
    val title: String,
    val url: String,
    val status: String,
    val period: String,
    val startDate: String?,
    val endDate: String?,
    val venues: List<String>,
)

data class PiaEvent(val title: String, val url: String, val sales: List<PiaSale>)

object Pia {
    const val SEARCH_URL = "https://t.pia.jp/pia/rlsInfo.do"
    const val MAX_EVENTS = 3
    const val CONFIDENCE = 80
    const val LOTTERY_OPEN = "抽選受付中"
    const val SALE_UPCOMING = "発売前"
    val LOTTERY_UPCOMING = listOf("抽選受付前", "受付前")

    private val tagRE = PyRegex("<[^>]+>")
    private val dateRE = PyRegex("""(\d{4})/(\d{1,2})/(\d{1,2})""")
    private val venueRE = PyRegex(
        """<span itemprop="name"([^>]*)>([^<]*)</span>\s*\(?\s*""" +
            """(?:<span itemprop="address"[^>]*>\s*<span\s+itemprop="addressRegion">([^<]*)</span>)?""",
    )
    private val titleRE = PyRegex("""<li class="is_title">(.*?)</li>""", dotAll = true)
    private val statusRE = PyRegex("""<li class="is_status">(.*?)</li>""", dotAll = true)
    private val labelRE = PyRegex("""<span[^>]*>(.*?)</span>""", dotAll = true)
    private val linkRE = PyRegex("""<a href="([^"]+)"""")
    private val startRE = PyRegex("""itemprop="startDate" datetime="(\d{4}-\d{2}-\d{2})""")
    private val endRE = PyRegex("""itemprop="endDate" datetime="(\d{4}-\d{2}-\d{2})""")
    private val placeRE = PyRegex("""<li class="is_place"[^>]*>(.*?)</li>""", dotAll = true)
    private val sectionRE = PyRegex("""<section class="sales_data">""")
    private val headingRE = PyRegex("""<h3 class="sales_data_title">\s*<a href="([^"]+)"[^>]*>(.*?)</a>""", dotAll = true)
    private val rowRE = PyRegex("""<div class="event_link"(.*?)</div>""", dotAll = true)

    /** The query Pia's own search page sends for its result list. */
    fun searchParams(keyword: String): List<Pair<String, String>> = listOf(
        "kw" to keyword,
        "cAsgnFlg" to "false",
        "bAsgnFlg" to "false",
        "includeSaleEnd" to "false",
        "page" to "1",
        "responsive" to "true",
        "noConvert" to "true",
        "searchMode" to "1",
        "mode" to "2",
        "dispMode" to "1",
    )

    fun text(value: String): String = EngineText.clean(HTMLUnescape.unescape(tagRE.sub(value, " ")))

    fun isoDate(value: String): String? {
        val match = dateRE.search(value) ?: return null
        val year = match.group(1).toInt()
        val month = match.group(2).toInt()
        val day = match.group(3).toInt()
        return String.format(java.util.Locale.ROOT, "%04d-%02d-%02d", year, month, day)
    }

    /** Venue names with their prefecture; an event at several venues drops its summary. */
    fun parseVenues(place: String): List<String> {
        var entries = venueRE.finditer(place).map { match ->
            Triple(match.group(1).pyContains("display: none"), text(match.group(2)), text(match.group(3)))
        }
        if (entries.any { it.first }) entries = entries.filter { it.first }
        val venues = ArrayList<String>()
        for ((_, name, region) in entries) {
            if (name.isEmpty()) continue
            val venue = if (region.isNotEmpty() && region != name) "$name($region)" else name
            if (venue !in venues) venues.add(venue)
        }
        return venues
    }

    fun parseSale(row: String, eventURL: String): PiaSale? {
        val titleMatch = titleRE.search(row) ?: return null
        val statusMatch = statusRE.search(row) ?: return null
        val statusHTML = statusMatch.group(1)
        val labelMatch = labelRE.search(statusHTML)
        val status = labelMatch?.let { text(it.group(1)) } ?: ""
        val period = text(if (labelMatch != null) statusHTML.substring(labelMatch.end) else statusHTML)
        var url = linkRE.search(row)?.let { HTMLUnescape.unescape(it.group(1)) } ?: eventURL
        if (!EngineURL.isWeb(url)) url = eventURL
        val start = startRE.search(row)?.group(1)
        val end = endRE.search(row)?.group(1)
        val place = placeRE.search(row)
        return PiaSale(
            title = text(titleMatch.group(1)),
            url = url,
            status = status,
            period = period,
            startDate = start,
            endDate = end ?: start,
            venues = place?.let { parseVenues(it.group(1)) } ?: emptyList(),
        )
    }

    /** Events and their sale rounds from a Pia rlsInfo.do result page. */
    fun parseListings(html: String): List<PiaEvent> {
        val events = ArrayList<PiaEvent>()
        for (chunk in sectionRE.split(html).drop(1)) {
            val heading = headingRE.search(chunk) ?: continue
            val url = HTMLUnescape.unescape(heading.group(1))
            val title = text(heading.group(2))
            if (title.isEmpty() || !EngineURL.isWeb(url)) continue
            val sales = rowRE.finditer(chunk).mapNotNull { parseSale(it.group(1), url) }
            events.add(PiaEvent(title, url, sales))
        }
        return events
    }

    /** Pia's listings for `keyword`; empty when Pia cannot be reached. */
    fun search(keyword: String, network: EngineNetwork): List<PiaEvent> {
        val clean = EngineText.clean(keyword)
        if (clean.isEmpty()) return emptyList()
        return try {
            parseListings(network.requestHTML(SEARCH_URL, searchParams(clean)))
        } catch (error: InterruptedException) {
            throw error
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** The round part of a listing title: `<event>★2次受付〔東京〕` or `一般発売／<event>`. */
    fun roundName(sale: PiaSale): String {
        var name = sale.title
        if (name.pyContains("★")) {
            name = name.substringAfter("★")
        } else if (name.pyContains("／")) {
            name = name.substringBefore("／")
        }
        name = EngineText.clean(name.pyStrip("★☆／ 　"))
        if (name.isNotEmpty() && name != sale.title) return name
        return if (sale.status.pyContains("抽選")) "先行抽選" else "一般発売"
    }

    /** A ticket round for a sale with dates still ahead, or null. An open lottery's opening date is not guessed. */
    fun saleRound(sale: PiaSale): EngineRound? {
        var applicationStart: String? = null
        var applicationEnd: String? = null
        var generalSale: String? = null
        when {
            sale.status == LOTTERY_OPEN -> {
                if (!sale.period.pyContains("～")) return null
                applicationEnd = isoDate(sale.period.substringAfter("～"))
            }
            sale.status in LOTTERY_UPCOMING -> {
                val hasRange = sale.period.pyContains("～")
                applicationStart = isoDate(if (hasRange) sale.period.substringBefore("～") else sale.period)
                applicationEnd = if (hasRange) {
                    val after = sale.period.substringAfter("～")
                    if (after.isNotEmpty()) isoDate(after) else null
                } else {
                    null
                }
            }
            sale.status == SALE_UPCOMING -> generalSale = isoDate(sale.period)
            else -> return null
        }
        if (applicationStart == null && applicationEnd == null && generalSale == null) return null
        val name = roundName(sale)
        val evidence = EngineText.clean("${sale.status} ${sale.period}")
        var roundType = RoundNaming.inferRoundType(name)
        if (roundType == "unknown") {
            roundType = if (generalSale != null && applicationStart == null && applicationEnd == null) "general" else "platform"
        }
        return EngineRound(
            source = "pia",
            url = sale.url,
            name = name,
            generalSaleDate = generalSale,
            evidence = evidence,
            roundNumber = RoundNaming.parseRoundNumber(name),
            platform = "pia",
            applicationStartAt = applicationStart,
            applicationEndAt = applicationEnd,
            confidence = CONFIDENCE,
            roundType = roundType,
            membershipRequired = RoundNaming.inferMembershipRequired(name, evidence),
        )
    }

    fun eventRounds(events: List<PiaEvent>): List<EngineRound> =
        events.flatMap { event -> event.sales.mapNotNull { saleRound(it) } }

    /** A one-line description for search results: status, dates and venue. */
    fun eventSummary(event: PiaEvent): String {
        val parts = arrayListOf("チケットぴあ")
        val sale = event.sales.firstOrNull()
        if (sale != null) {
            parts.add(EngineText.clean("${sale.status} ${sale.period}"))
            if (!sale.startDate.isNullOrEmpty()) {
                val dates = if (sale.endDate == null || sale.endDate == sale.startDate) sale.startDate else "${sale.startDate}～${sale.endDate}"
                parts.add(dates)
            }
            if (sale.venues.isNotEmpty()) parts.add(sale.venues.take(2).joinToString("、"))
        }
        return parts.filter { it.isNotEmpty() }.joinToString(" · ")
    }

    /** Pia events whose title or round titles match `keyword`. */
    fun matchingEvents(keyword: String, events: List<PiaEvent>, limit: Int = MAX_EVENTS, strict: Boolean = false): List<PiaEvent> {
        val matched = ArrayList<PiaEvent>()
        for (event in events) {
            val haystack = (listOf(event.title) + event.sales.map { it.title }).joinToString(" ")
            val matches = if (strict) keywordMatches(keyword, haystack) else EngineSearch.keywordMatchesText(keyword, haystack)
            if (matches) matched.add(event)
            if (matched.size >= limit) break
        }
        return matched
    }

    fun searchResults(events: List<PiaEvent>): List<EngineSearchResult> =
        events.map { EngineSearchResult(it.title, it.url, eventSummary(it)) }

    /** Lower case, full-width forms folded (Pia writes `２０２７`). */
    fun normalize(value: String): String =
        EngineText.clean(java.text.Normalizer.normalize(value, java.text.Normalizer.Form.NFKC)).pyLower

    /** Strict match for watches: the whole keyword, or every word of it. */
    fun keywordMatches(keyword: String, text: String): Boolean {
        val normalizedKeyword = normalize(keyword)
        val haystack = normalize(text)
        if (normalizedKeyword.isEmpty()) return false
        if (haystack.pyContains(normalizedKeyword)) return true
        return normalizedKeyword.split(" ").filter { it.isNotEmpty() }.all { haystack.pyContains(it) }
    }

    /** The Pia event codes (`eventBundleCd`/`eventCd`) a Pia URL names. */
    fun eventCodes(url: String): Set<Pair<String, String>> {
        val parsed = PyURL.parseOrEmpty(url)
        val host = parsed.netloc.pyLower.removingPrefix("www.")
        if (host !in setOf("t.pia.jp", "ticket.pia.jp")) return emptySet()
        val query = PyQuote.parseQS(parsed.query)
        return listOf("eventBundleCd", "eventCd").flatMap { name ->
            (query[name] ?: emptyList()).filter { it.isNotEmpty() }.map { name to it }
        }.toSet()
    }

    /** Every event code an event's listing uses: its page and its sale rows. */
    fun listedCodes(event: PiaEvent): Set<Pair<String, String>> =
        eventCodes(event.url) + event.sales.flatMap { eventCodes(it.url) }

    /** Identifies a Pia event page by its event code, whatever the host or scheme. */
    fun eventKey(url: String): Pair<String, String>? {
        val parsed = PyURL.parseOrEmpty(url)
        val host = parsed.netloc.pyLower.removingPrefix("www.")
        if (host !in setOf("t.pia.jp", "ticket.pia.jp") || !parsed.path.endsWith("event.do")) return null
        val query = PyQuote.parseQS(parsed.query)
        for (name in listOf("eventBundleCd", "eventCd")) {
            val value = query[name]?.firstOrNull() ?: ""
            if (value.isNotEmpty()) return name to value
        }
        return null
    }
}
