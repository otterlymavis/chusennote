package com.chusennote.engine

// Port of chusennote/cnplayguide.py: CN Playguide (CNプレイガイド) search.
// Its keyword search is a plain server-rendered page that robots.txt allows;
// each result lists one event with its current sale, show dates and venue.
// The page and its query are Shift_JIS (Windows-31J). Show dates carry no
// year, so they are only shown as text. An event page lists every sale
// ("発売一覧") with its period, also without a year: the weekday fixes it.
// When the page cannot be read, the listing's open lottery stands in,
// closing on the next such day from today.

/** A row of an event page's sales list; `start` and `end` as written. */
data class CnSale(val name: String, val start: String, val end: String)

data class CnEvent(
    val title: String,
    val url: String,
    val status: String,
    val state: String,
    val dates: String,
    val venue: String,
)

object CnPlayguide {
    const val SEARCH_URL = "https://www.cnplayguide.com/evt/cttop.aspx"
    const val EVENT_BASE = "https://www.cnplayguide.com/evt/"
    const val MAX_EVENTS = 3
    const val CONFIDENCE = 80
    const val LABEL = "CNプレイガイド"

    private val rowRE = PyRegex("""<a id="[^"]*kouenNameHyperLink" href="([^"]+)">(.*?)</a>""", dotAll = true)
    private val statusRE = PyRegex("""<span class="uketukejoukyou">(.*?)</span>""", dotAll = true)
    private val stateRE = PyRegex("""<span class="HatubaiIcon">(.*?)</span>""", dotAll = true)
    private val datesRE = PyRegex("""jouenDateLabel">(.*?)</span>""", dotAll = true)
    private val venueRE = PyRegex("""kaijoNameLabel">(.*?)</span>""", dotAll = true)
    private val openRE = PyRegex("""^(\d{1,2})/(\d{1,2})\([^)]*\)\s*\d{1,2}:\d{2}まで(.+?)受付中$""")
    private val tagRE = PyRegex("<[^>]+>")
    private val saleNameRE = PyRegex("""lblYoyakuKbnNm">(.*?)</span>""", dotAll = true)
    private val saleFromRE = PyRegex("""lblKikanFrom">(.*?)</span>""", dotAll = true)
    private val saleToRE = PyRegex("""lblKikanTo">(.*?)</span>""", dotAll = true)
    private val dayRE = PyRegex("""(\d{1,2})/(\d{1,2})(?:\(([月火水木金土日])\))?""")
    private const val WEEKDAYS = "月火水木金土日"
    private val windows31J = java.nio.charset.Charset.forName("windows-31j")
    private const val UNRESERVED = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789_.-~"

    fun text(value: String): String = EngineText.clean(HTMLUnescape.unescape(tagRE.sub(value, " ")))

    /** Percent-encodes `keyword` as Windows-31J, dropping characters it lacks. */
    fun quote(keyword: String): String {
        val encoder = windows31J.newEncoder()
        val out = StringBuilder()
        var index = 0
        while (index < keyword.length) {
            val codePoint = keyword.codePointAt(index)
            val character = String(Character.toChars(codePoint))
            index += character.length
            if (!encoder.canEncode(character)) continue
            for (byte in character.toByteArray(windows31J)) {
                val value = byte.toInt() and 0xFF
                if (value < 0x80 && value.toChar() in UNRESERVED) out.append(value.toChar())
                else out.append('%').append(String.format(java.util.Locale.ROOT, "%02X", value))
            }
        }
        return out.toString()
    }

    fun searchURL(keyword: String): String = "$SEARCH_URL?pgt=Search&Keyword=${quote(keyword)}&rNum=1"

    /** Events from a CN Playguide search result page. */
    fun parseListings(page: String): List<CnEvent> {
        val matches = rowRE.finditer(page)
        val events = ArrayList<CnEvent>()
        for ((index, match) in matches.withIndex()) {
            val end = if (index + 1 < matches.size) matches[index + 1].start else page.length
            val row = page.substring(match.end, end)
            val title = text(match.group(2))
            val url = PyURL.join(EVENT_BASE, HTMLUnescape.unescape(match.group(1)))
            if (title.isEmpty() || !EngineURL.isWeb(url)) continue
            fun field(pattern: PyRegex): String = pattern.search(row)?.let { text(it.group(1)) } ?: ""
            events.add(
                CnEvent(
                    title = title,
                    url = url,
                    status = field(statusRE),
                    state = field(stateRE),
                    dates = field(datesRE),
                    venue = field(venueRE).removingPrefix("会場名－").trim(),
                ),
            )
        }
        return events
    }

    /** CN Playguide's listings for `keyword`; empty when it cannot be read. */
    fun search(keyword: String, network: EngineNetwork): List<CnEvent> {
        val clean = EngineText.clean(keyword)
        if (clean.isEmpty() || quote(clean).isEmpty()) return emptyList()
        return try {
            parseListings(network.requestHTML(searchURL(clean)))
        } catch (error: InterruptedException) {
            throw error
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** The next `month`/`day` on or after `today`, as an ISO date. */
    fun nextDate(month: Int, day: Int, today: SimpleDate): String? {
        for (year in listOf(today.year, today.year + 1)) {
            val candidate = SimpleDate.of(year, month, day) ?: continue
            if (candidate >= today) return candidate.iso
        }
        return null
    }

    /** A round for an open lottery, closing on its stated day; else null. */
    fun saleRound(event: CnEvent, today: SimpleDate? = null): EngineRound? {
        val found = openRE.match(event.status) ?: return null
        if (!found.group(3).pyContains("抽選")) return null
        val applicationEnd = nextDate(found.group(1).toInt(), found.group(2).toInt(), today ?: EngineClock.todayInJapan) ?: return null
        val name = EngineText.clean(found.group(3))
        val roundType = RoundNaming.inferRoundType(name)
        return EngineRound(
            source = "cnplayguide",
            url = event.url,
            name = name,
            evidence = event.status,
            roundNumber = RoundNaming.parseRoundNumber(name),
            platform = "cnplayguide",
            applicationEndAt = applicationEnd,
            confidence = CONFIDENCE,
            roundType = if (roundType != "unknown") roundType else "platform",
            membershipRequired = RoundNaming.inferMembershipRequired(name, event.status),
        )
    }

    /** The sales list ("発売一覧") of a CN Playguide event page. */
    fun parseSales(page: String): List<CnSale> {
        val matches = saleNameRE.finditer(page)
        val sales = ArrayList<CnSale>()
        for ((index, match) in matches.withIndex()) {
            val end = if (index + 1 < matches.size) matches[index + 1].start else page.length
            val row = page.substring(match.end, end)
            val name = text(match.group(1))
            if (name.isEmpty()) continue
            fun field(pattern: PyRegex): String = pattern.search(row)?.let { text(it.group(1)) } ?: ""
            sales.add(CnSale(name, field(saleFromRE), field(saleToRE)))
        }
        return sales
    }

    /**
     * The ISO date of a period end such as "12/21(月)23:59", year from its
     * weekday: of last, this and next year, one alone puts a day on a given
     * weekday. With no weekday, the date nearest today is taken.
     */
    fun saleDate(text: String, today: SimpleDate): String? {
        val found = dayRE.match(text) ?: return null
        val month = found.group(1).toInt()
        val day = found.group(2).toInt()
        val weekday = found.group(3)
        val candidates = listOf(today.year - 1, today.year, today.year + 1).mapNotNull { SimpleDate.of(it, month, day) }
        if (weekday.isNotEmpty()) {
            val matching = candidates.filter { WEEKDAYS[(it.ordinal + 6) % 7].toString() == weekday }
            if (matching.size == 1) return matching[0].iso
        }
        return candidates.minByOrNull { kotlin.math.abs(today.daysUntil(it)) }?.iso
    }

    /**
     * A round for a sale with a date still ahead, or null. A lottery ("抽選")
     * is an application period, kept until it closes; any other sale is its
     * opening, kept until it opens (as for Pia).
     */
    fun pageSaleRound(sale: CnSale, url: String, today: SimpleDate): EngineRound? {
        val start = saleDate(sale.start, today)
        val end = saleDate(sale.end, today)
        val now = today.iso
        var applicationStart: String? = null
        var applicationEnd: String? = null
        var generalSale: String? = null
        if (sale.name.pyContains("抽選")) {
            val ahead = if (end != null) end >= now else start != null && start >= now
            if (!ahead) return null
            applicationStart = start
            applicationEnd = end
        } else if (start != null && start >= now) {
            generalSale = start
        } else {
            return null
        }
        val evidence = EngineText.clean("${sale.name} ${sale.start} ${sale.end}")
        val roundType = RoundNaming.inferRoundType(sale.name)
        return EngineRound(
            source = "cnplayguide",
            url = url,
            name = sale.name,
            generalSaleDate = generalSale,
            evidence = evidence,
            roundNumber = RoundNaming.parseRoundNumber(sale.name),
            platform = "cnplayguide",
            applicationStartAt = applicationStart,
            applicationEndAt = applicationEnd,
            confidence = CONFIDENCE,
            roundType = if (roundType != "unknown") roundType else if (generalSale != null) "general" else "platform",
            membershipRequired = RoundNaming.inferMembershipRequired(sale.name, evidence),
        )
    }

    /** Rounds from an event page's sales list; null when it has none. */
    fun pageRounds(page: String, url: String, today: SimpleDate? = null): List<EngineRound>? {
        val sales = parseSales(page)
        if (sales.isEmpty()) return null
        val day = today ?: EngineClock.todayInJapan
        return sales.mapNotNull { pageSaleRound(it, url, day) }
    }

    /** Rounds read from the event page at `url`; null when it cannot be read. */
    fun eventPageRounds(url: String, network: EngineNetwork, today: SimpleDate? = null): List<EngineRound>? =
        try {
            pageRounds(network.requestHTML(url), url, today)
        } catch (error: InterruptedException) {
            throw error
        } catch (_: Exception) {
            null
        }

    /** Each event's rounds from its page, else its listing's open lottery. */
    fun eventRounds(events: List<CnEvent>, network: EngineNetwork, today: SimpleDate? = null): List<EngineRound> =
        events.flatMap { eventPageRounds(it.url, network, today) ?: listOfNotNull(saleRound(it, today)) }

    /** A one-line description for search results: sale, show dates and venue. */
    fun eventSummary(event: CnEvent): String =
        listOf(LABEL, event.status.ifEmpty { event.state }, event.dates, event.venue).filter { it.isNotEmpty() }.joinToString(" · ")

    /** The `ecd` event code of a CN Playguide event page. */
    fun eventCode(url: String): String? {
        val parsed = PyURL.parseOrEmpty(url)
        if (parsed.netloc.pyLower.removingPrefix("www.") != "cnplayguide.com") return null
        val value = PyQuote.parseQS(parsed.query)["ecd"]?.firstOrNull() ?: return null
        return if (value.isNotEmpty()) value.uppercase(java.util.Locale.ROOT) else null
    }

    /** Events whose title matches `keyword`; `strict` as for Pia. */
    fun matchingEvents(keyword: String, events: List<CnEvent>, limit: Int = MAX_EVENTS, strict: Boolean = false): List<CnEvent> =
        events.filter { if (strict) Pia.keywordMatches(keyword, it.title) else EngineSearch.keywordMatchesText(keyword, it.title) }.take(limit)

    fun searchResults(events: List<CnEvent>): List<EngineSearchResult> =
        events.map { EngineSearchResult(it.title, it.url, eventSummary(it)) }
}
