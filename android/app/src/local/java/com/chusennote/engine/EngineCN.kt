package com.chusennote.engine

// Port of chusennote/cnplayguide.py: CN Playguide (CNプレイガイド) search.
// Its keyword search is a plain server-rendered page that robots.txt allows;
// each result lists one event with its current sale, show dates and venue.
// The page and its query are Shift_JIS (Windows-31J). Show dates carry no
// year, so they are only shown as text; an open lottery closes on the next
// such day from today.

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

    fun eventRounds(events: List<CnEvent>, today: SimpleDate? = null): List<EngineRound> =
        events.mapNotNull { saleRound(it, today) }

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
