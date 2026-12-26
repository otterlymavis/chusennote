package com.chusennote.engine

// Port of chusennote/extract.py. Function names follow the Python ones so the
// two can be read side by side; offsets are UTF-16 (see PyRegex).

typealias JSONPairs = List<Pair<String, JSONValue>>

object Extract {
    // MARK: - Shared helpers

    fun nearbyPhrases(text: String, labels: List<String>, width: Int = 90, limit: Int = 4): List<String> {
        val phrases = ArrayList<String>()
        val seen = HashSet<String>()
        val length = text.length
        for (label in labels) {
            for (found in PyRegex(PyRegex.escape(label), ignoreCase = true).finditer(text)) {
                val start = maxOf(0, found.start - width / 3)
                val end = minOf(length, found.end + width)
                val phrase = EngineText.clean(text.slice(start, end))
                if (seen.add(phrase)) phrases.add(phrase)
                if (phrases.size >= limit) return phrases
            }
        }
        return phrases
    }

    /** Python `len()` (code points). */
    fun pyLen(value: String): Int = value.pyLen

    private fun stripSpaces(value: String): String = value.replace(" ", "").replace("　", "")

    /** The UTF-8 bytes of `value` read as cp1252, as the Python source spells some labels. */
    private fun mojibake(value: String): String {
        val cp1252 = charArrayOf(
            '€', '\u0081', '‚', 'ƒ', '„', '…', '†', '‡', 'ˆ', '‰', 'Š',
            '‹', 'Œ', '\u008D', 'Ž', '\u008F', '\u0090', '‘', '’', '“', '”', '•',
            '–', '—', '˜', '™', 'š', '›', 'œ', '\u009D', 'ž', 'Ÿ',
        )
        val out = StringBuilder()
        for (byte in value.toByteArray(Charsets.UTF_8)) {
            val b = byte.toInt() and 0xFF
            out.append(if (b in 0x80..0x9F) cp1252[b - 0x80] else b.toChar())
        }
        return out.toString()
    }

    // MARK: - Event dates

    private const val PERIOD_DATE = """20\d{2}\s*年\s*\d{1,2}\s*月\s*\d{1,2}\s*日(?:\s*[(（][^)）]{1,5}[)）])?"""
    private const val PERIOD_DATE_END = """(?:20\d{2}\s*年\s*)?(?:\d{1,2}\s*月\s*)?\d{1,2}\s*日(?:\s*[(（][^)）]{1,5}[)）])?"""
    val performancePeriodRE = PyRegex(
        """期\s*間\s*[：:]?\s*(?P<range>""" + PERIOD_DATE + """(?:\s*[～~〜\-]\s*""" + PERIOD_DATE_END + """)?)""",
    )
    val slashPerformancePeriodRE = PyRegex(
        """(?P<range>20\d{2}/\d{1,2}/\d{1,2}\s*[～~〜\-]\s*20\d{2}/\d{1,2}/\d{1,2})\s*公演""",
    )
    val labeledSlashEventRangeRE = PyRegex(
        """(?:公演日|開催日|開催日時)\s*[：:]?\s*(?P<start>(?:20\d{2}/)?\d{1,2}/\d{1,2})\s*[～~〜\-]\s*(?P<end>(?:20\d{2}/)?\d{1,2}/\d{1,2})""",
    )
    private const val JOINED_DAY =
        """\s*[・、]\s*(?:20\d{2}\s*年\s*)?(?:\d{1,2}\s*月\s*)?\d{1,2}\s*日(?:\s*[(（][^)）]{1,5}[)）]|(?=[\s・、～~〜\-]|$))"""
    val labeledEventDateRE = PyRegex(
        """(?:公演日|開催日時|開催日)\s*[：:]?\s*(?P<range>(?:20\d{2}\s*年\s*)?\d{1,2}\s*月\s*\d{1,2}\s*日""" +
            """(?:\s*[(（][^)）]{1,5}[)）])?(?:\s*[～~〜\-]\s*""" + PERIOD_DATE_END + "|" + JOINED_DAY + ")*)",
    )
    val periodLeadNoise = listOf("受付", "申込", "抽選", "先行", "販売", "入金", "支払", "発売")
    val regionalPerformanceRE = PyRegex(
        """(?P<region>東京|大阪|名古屋|京都|福岡|札幌|仙台|静岡|広島|群馬|愛知|全国)\s*公演\s*""" +
            """(?P<range>(?:20\d{2}\s*年\s*)?\d{1,2}\s*月\s*\d{1,2}\s*日""" +
            """(?:\s*[(（][^)）]{1,5}[)）])?\s*[～~〜\-]\s*""" + PERIOD_DATE_END + ")",
    )
    val eventDateNoise = listOf("一般前売", "発売", "先行", "抽選", "料金", "消費税込", "備考", "小人", "追記", "各公演日", "公演日の前日")
    private val eventDateLabels = listOf("公演日", "公演期間", "開催日", "開催日時")
    private val yearSlashRE = PyRegex("""20\d{2}/""")
    private val yearRE = PyRegex("""20\d{2}""")
    private val yearKanjiRE = PyRegex("""20\d{2}\s*年""")

    fun extractEventDates(text: String): List<String> {
        val dates = ArrayList<String>()
        val seen = HashSet<String>()
        val pageYearHint = dominantYear(text)
        for (original in nearbyPhrases(text, eventDateLabels, limit = 5)) {
            var candidate = original
            labeledSlashEventRangeRE.search(candidate)?.let { slashRange ->
                var start = slashRange.group("start")
                var end = slashRange.group("end")
                if (pageYearHint != null) {
                    if (yearSlashRE.match(start) == null) start = "$pageYearHint/$start"
                    if (yearSlashRE.match(end) == null) end = "$pageYearHint/$end"
                }
                candidate = "$start～$end"
            }
            val performancePeriod = performancePeriodRE.search(candidate)
            val periodLead = performancePeriod?.let { stripSpaces(candidate.slice(maxOf(0, it.start - 12), it.start)) } ?: ""
            val usedPeriod = performancePeriod != null && periodLeadNoise.none { periodLead.pyContains(it) }
            if (usedPeriod && performancePeriod != null) {
                candidate = EngineText.clean(performancePeriod.group("range")).pyStrip(" ：:、。")
            }
            val dateMatch = Engine.DATE_RE.search(candidate)
            val lead = dateMatch?.let { candidate.slice(0, it.start) } ?: candidate
            val labelBeforeDate = eventDateLabels.any { lead.pyContains(it) }
            val noiseScope = if (labelBeforeDate) lead else candidate
            val keep = dateMatch != null && eventDateNoise.none { noiseScope.pyContains(it) }
            val labeledDates = if (keep && !usedPeriod) {
                labeledEventDateRE.finditer(candidate).map { EngineText.clean(it.group("range")) }
            } else {
                emptyList()
            }
            if (labeledDates.isNotEmpty()) {
                for (labeled in labeledDates) if (seen.add(labeled)) dates.add(labeled)
                continue
            }
            if (keep && seen.add(candidate)) dates.add(candidate)
        }
        for (found in slashPerformancePeriodRE.finditer(text)) {
            val lead = stripSpaces(text.slice(maxOf(0, found.start - 24), found.start))
            if (periodLeadNoise.any { lead.pyContains(it) }) continue
            val phrase = EngineText.clean(found.group("range")).pyStrip(" ：:、。")
            if (phrase.isNotEmpty() && seen.add(phrase)) dates.add(phrase)
        }
        for (found in performancePeriodRE.finditer(text)) {
            val lead = stripSpaces(text.slice(maxOf(0, found.start - 12), found.start))
            if (periodLeadNoise.any { lead.pyContains(it) }) continue
            val phrase = EngineText.clean(found.group("range")).pyStrip(" ：:、。")
            if (phrase.isNotEmpty() && seen.add(phrase)) dates.add(phrase)
        }
        val capturedYears = dates.flatMap { yearRE.findall(it) }.toSet()
        val pageYear = if (capturedYears.size == 1) capturedYears.first().toInt() else pageYearHint
        for (found in regionalPerformanceRE.finditer(text)) {
            var dateRange = EngineText.clean(found.group("range")).pyStrip(" ：:、。")
            if (pageYear != null && yearKanjiRE.search(dateRange) == null) dateRange = "${pageYear}年$dateRange"
            val phrase = "${found.group("region")}公演 $dateRange"
            if (seen.add(phrase)) dates.add(phrase)
        }
        return dates
    }

    // MARK: - Venues

    private const val SALE_LABEL_RE = """(?:チケット|抽選|先行|受付|申込|発売)"""
    private const val SALE_QUALIFIER_RE = """(?:FC|ファンクラブ|オフィシャル\S*|\S*最速|一般|会員|プレイガイド|\S*次)"""
    private const val VENUE_BOUNDARY =
        """(?=〒|MAP|座席表|【|チケット|抽選|先行|受付|申込|発売|公演日|出演|料金|開場|開演|主催|お問い?合せ|お問い合わせ|TEL|$)"""
    private val venuePatterns: List<PyRegex> = listOf(
        PyRegex("""(?:東京|大阪|名古屋|京都|福岡|札幌|仙台|静岡|広島|群馬|愛知)\s*公演\s+.{0,100}?\s+(?P<venue>[^\s。]{1,30}(?:座|劇場|ホール|アリーナ|ドーム|会館))(?=\s|$)""", ignoreCase = true),
        PyRegex("""会\s*場のご案内\s*(?P<venue>[^。【\n\r]{2,80}?)""" + VENUE_BOUNDARY, ignoreCase = true),
        PyRegex("""会\s*場\s*(?P<venue>[^。【\n\r]{2,80}?)""" + VENUE_BOUNDARY, ignoreCase = true),
        PyRegex("""(?:東京|大阪|名古屋|京都|福岡|札幌|仙台|静岡|広島|全国)\s+(?P<venue>[^\s。]{2,40}(?:劇場|ホール|アリーナ|ドーム|会館)(?:［[^］]+］)?(?:（[^）]+）)?)""", ignoreCase = true),
        PyRegex("""(?P<venue>(?-i:[A-Z][A-Z.-]*(?:\s+[A-Z][A-Z.-]*){0,2}\s+DOME))""", ignoreCase = true),
        PyRegex("""(?P<venue>[A-Za-z一-龥ぁ-んァ-ヶー・.\-]+(?:\s+[A-Za-z一-龥ぁ-んァ-ヶー・.\-]+){1,5}\s+(?:HALL|THEATRE|THEATER))""", ignoreCase = true),
        PyRegex("""(?P<venue>[\w一-龥ぁ-んァ-ヶー・（）() ]{2,40}(?:劇場|ホール|アリーナ|ドーム|会館|大劇場|小劇場))""", ignoreCase = true),
    )
    private val venueLeadRE = PyRegex("""^(?:のご案内|会場のご案内)\s*""")

    fun extractVenues(text: String): List<String> {
        val venues = ArrayList<String>()
        val seen = ArrayList<String>()
        val length = text.length
        for ((patternIndex, pattern) in venuePatterns.withIndex()) {
            for (found in pattern.finditer(text)) {
                val rawVenue = found.group("venue")
                var venue = EngineText.clean(rawVenue).pyStrip(" ：:、。")
                venue = venueLeadRE.sub(venue, "").pyTrim()
                val lastSpace = venue.lastIndexOf(' ')
                if (lastSpace >= 0 && rawVenue.isNotEmpty() && !pyIsSpace(rawVenue.codePointBefore(rawVenue.length))) {
                    val tail = venue.substring(lastSpace + 1)
                    if (PyRegex(SALE_QUALIFIER_RE).fullMatch(tail) &&
                        PyRegex(SALE_LABEL_RE).match(text.slice(found.end("venue"))) != null
                    ) {
                        venue = venue.substring(0, lastSpace).pyTrim()
                    }
                }
                if (venue.isEmpty() || venue in seen) continue
                val context = EngineText.clean(text.slice(maxOf(0, found.start - 24), minOf(length, found.end + 80)))
                if (venueLooksNoisy(venue, context)) continue
                if (seen.any { it.pyContains(venue) || venue.pyContains(it) }) continue
                venues.add(venue)
                seen.add(venue)
                if (venues.size >= 5) return venues
            }
            if (venues.isNotEmpty() && patternIndex == 5) return venues
        }
        return venues
    }

    private val postalRE = PyRegex("""〒\s*\d{3}-\d{4}""")
    private val venueLabelRE = PyRegex("""^(?:会場|場所|日程|開場|開演)(?:\s|[：:]|$)""")

    fun venueLooksNoisy(rawVenue: String, rawContext: String = ""): Boolean {
        val venue = EngineText.clean(rawVenue)
        val context = EngineText.clean(rawContext)
        if (postalRE.search(venue) != null) return true
        if (venueLabelRE.match(venue) != null) return true
        if (listOf("交通アクセス", "駐車場", "公演スケジュール情報はありません").any { context.pyContains(it) }) return true
        return listOf(
            "チケット", "ご購入", "ご予約", "販売", "受付", "お問い合わせ", "お問合せ", "主催", "電話", "ぜひ", "グループ観劇", "座席料金",
            "座席図", "アクセス", "車いす", "現在", "スケジュール情報", "公演一覧", "Facebook", "LINE",
        ).any { venue.pyContains(it) }
    }

    // MARK: - Organizers and lineup

    val eventFactBoundaries = listOf(
        "公演日", "開催日", "会場", "料金", "チケット", "お問い合わせ", "主催", "共催", "協力", "後援", "企画・制作", "企画・製作", "企画制作",
        "企画製作", "制作", "製作", "出演者", "出演", "キャスト", "CAST", "STAFF", "Tickets & Schedule", "Tour", "Story", "News",
    )

    /** Python `sorted(values, key=len, reverse=True)` (stable). */
    private fun longestFirst(values: List<String>): List<String> = values.sortedByDescending { pyLen(it) }

    private const val FACT_SEPARATOR = """(?:\s*[：:]\s*|\s+)"""
    private val factSplitRE = PyRegex("""\s*(?:／|/|、|,|\||｜)\s*""")

    fun extractLabeledEventFacts(text: String, labels: List<String>, limit: Int = 8, allowColonless: Boolean = false): List<String> {
        val facts = ArrayList<String>()
        val seen = HashSet<String>()
        val boundaries = longestFirst(orderedUnique(eventFactBoundaries))
        val boundaryRE = PyRegex(
            "(?:" + boundaries.joinToString("|") { PyRegex.escape(it) } + ")" + FACT_SEPARATOR,
            ignoreCase = true,
        )
        val matches = ArrayList<Pair<Int, Int>>()
        for (label in longestFirst(labels)) {
            val pattern = PyRegex.escape(label) + (if (allowColonless) FACT_SEPARATOR else """\s*[：:]\s*""")
            for (found in PyRegex(pattern, ignoreCase = true).finditer(text)) matches.add(found.start to found.end)
        }
        matches.sortWith(compareBy({ it.first }, { it.second }))
        val length = text.length
        for ((_, valueStart) in matches) {
            val window = text.slice(valueStart, minOf(length, valueStart + 180))
            var value = boundaryRE.search(window)?.let { window.slice(0, it.start) } ?: window
            value = value.split("。")[0]
            for (rawItem in factSplitRE.split(value)) {
                val item = EngineText.clean(rawItem).pyStrip(" ・:：。")
                if (allowColonless && listOf("する", "した", "され", "の", "によ", "として", "は", "が").any { item.startsWith(it) }) continue
                if (item.isEmpty() || pyLen(item) > 80 || item in seen) continue
                facts.add(item)
                seen.add(item)
                if (facts.size >= limit) return facts
            }
        }
        return facts
    }

    fun extractOrganizers(text: String): List<String> =
        extractLabeledEventFacts(text, listOf("企画・制作", "企画・製作", "企画制作", "企画製作", "主催", "共催"), allowColonless = true)

    private val castSectionRE = PyRegex("""(?:^|\s)Cast\s+(.*?)(?=\s+Staff\s|\s+Tickets\s*&\s*Schedule\s|$)""", ignoreCase = true)
    private val trackPerformerRE = PyRegex("""(?:^|コメント\s)([\wぁ-んァ-ヶ一-龯々・.\-]+(?:\s+[\wぁ-んァ-ヶ一-龯々・.\-]+)?)\s*（トラック\d+）""")
    private val upperCastSectionRE = PyRegex("""(?:^|\s)CAST\s+(.*?)(?=\s+CREATIVES(?:\s|$)|$)""", ignoreCase = true)
    private val commentPerformerRE = PyRegex("""(?:^|\s)([^\s]{1,12}(?:\s+[^\s]{1,8})?)\s+COMMENT(?=\s|$)""")
    private val kanaRE = PyRegex("""[ぁ-ゖー]+""")

    fun extractLineup(text: String): List<String> {
        val lineup = ArrayList(extractLabeledEventFacts(text, listOf("出演者", "出演", "キャスト", "CAST")))
        val seen = HashSet(lineup)
        for (section in castSectionRE.finditer(text)) {
            val body = section.group(1)
            for (found in trackPerformerRE.finditer(body)) {
                val performer = EngineText.clean(found.group(1))
                if (performer.isNotEmpty() && seen.add(performer)) lineup.add(performer)
            }
        }
        for (section in upperCastSectionRE.finditer(text)) {
            val body = section.group(1)
            for (found in commentPerformerRE.finditer(body)) {
                var parts = EngineText.clean(found.group(1)).split(" ").filter { it.isNotEmpty() }
                if (parts.size == 2 && kanaRE.fullMatch(parts[0])) parts = parts.drop(1)
                val performer = parts.joinToString(" ")
                if (performer.isNotEmpty() && seen.add(performer)) lineup.add(performer)
            }
        }
        return lineup
    }

    fun extractTicketLinks(page: EnginePage): List<EngineLink> {
        val links = ArrayList<EngineLink>()
        val seen = HashSet<String>()
        for (link in page.links) {
            if (EngineURL.isActionableTicketLink(link.url, link.label) && seen.add(link.url)) links.add(link)
        }
        return links
    }

    // MARK: - Structured data (JSON-LD)

    val schemaEventTypes = setOf(
        "event", "eventseries", "musicevent", "theaterevent", "danceevent", "festival", "comedyevent", "screeningevent",
        "sportsevent", "exhibitionevent", "saleevent", "socialevent", "childrensevent", "visualartsevent",
        "performingartsevent",
    )

    /** Python dict view of an object: duplicate keys collapse to the last value, at the first key's position. */
    fun dictPairs(pairs: JSONPairs): JSONPairs {
        val seen = HashMap<String, Int>()
        val ordered = ArrayList<Pair<String, JSONValue>>()
        for ((key, value) in pairs) {
            val index = seen[key]
            if (index != null) ordered[index] = key to value else {
                seen[key] = ordered.size
                ordered.add(key to value)
            }
        }
        return ordered
    }

    fun jsonLDNodes(value: JSONValue): List<JSONPairs> = when (value) {
        is JSONValue.Obj -> {
            val collapsed = dictPairs(value.pairs)
            listOf(collapsed) + collapsed.flatMap { jsonLDNodes(it.second) }
        }
        is JSONValue.Arr -> value.items.flatMap { jsonLDNodes(it) }
        else -> emptyList()
    }

    fun schemaTypes(value: JSONValue?): Set<String> {
        val values: List<JSONValue> = value?.arrayValue ?: listOf(value ?: JSONValue.Null)
        val types = HashSet<String>()
        for (item in values) {
            if (item is JSONValue.Str && item.value.pyTrim().isNotEmpty()) {
                types.add(item.value.split("/").last().pyLower)
            }
        }
        return types
    }

    fun get(node: JSONPairs, key: String): JSONValue? = node.firstOrNull { it.first == key }?.second

    /** `str(value or "")`. */
    fun strOrEmpty(value: JSONValue?): String = if (value == null || !value.isTruthy) "" else value.pyStr

    fun structuredEventObjects(page: EnginePage): List<JSONPairs> =
        page.structuredData.flatMap { jsonLDNodes(it) }.filter { node -> schemaTypes(get(node, "@type")).any { it in schemaEventTypes } }

    private fun listOfValue(value: JSONValue?): List<JSONValue> = value?.arrayValue ?: listOf(value ?: JSONValue.Null)

    fun structuredNames(value: JSONValue?): List<String> {
        val names = ArrayList<String>()
        for (item in listOfValue(value)) {
            val raw = if (item is JSONValue.Obj) get(dictPairs(item.pairs), "name") else item
            val name = EngineText.clean(strOrEmpty(raw))
            if (name.isNotEmpty() && pyLen(name) <= 120 && name !in names) names.add(name)
        }
        return names
    }

    private val isoPrefixRE = PyRegex("""^20\d{2}-\d{2}-\d{2}""")

    fun structuredEventDates(event: JSONPairs): List<String> {
        var start = EngineText.clean(strOrEmpty(get(event, "startDate")))
        var end = EngineText.clean(strOrEmpty(get(event, "endDate")))
        if (isoPrefixRE.match(start) == null) start = ""
        if (isoPrefixRE.match(end) == null) end = ""
        if (start.isNotEmpty() && end.isNotEmpty() && end != start) return listOf("$start – $end")
        if (start.isNotEmpty()) return listOf(start)
        return if (end.isEmpty()) emptyList() else listOf(end)
    }

    fun structuredEventVenues(event: JSONPairs): List<String> {
        val venues = ArrayList<String>()
        for (location in listOfValue(get(event, "location"))) {
            val name = when (location) {
                is JSONValue.Obj -> EngineText.clean(strOrEmpty(get(dictPairs(location.pairs), "name")))
                is JSONValue.Str -> EngineText.clean(location.value)
                else -> ""
            }
            if (name.isNotEmpty() && pyLen(name) <= 160 && name !in venues) venues.add(name)
        }
        return venues
    }

    fun structuredOfferLinks(page: EnginePage, event: JSONPairs): List<EngineLink> {
        val links = ArrayList<EngineLink>()
        for (offer in listOfValue(get(event, "offers"))) {
            if (offer !is JSONValue.Obj) continue
            val pairs = dictPairs(offer.pairs)
            val url = EngineURL.absolute(page.url, EngineText.clean(strOrEmpty(get(pairs, "url"))))
            val nameValue = get(pairs, "name")
            val label = EngineText.clean(if (nameValue?.isTruthy == true) nameValue.pyStr else "Tickets").pyPrefix(120)
            if (url.isNotEmpty() && EngineURL.isActionableTicketLink(url, label)) links.add(EngineLink(label, url))
        }
        return links
    }

    fun portalSearchLinks(keyword: String): List<EngineLink> {
        val plus = PyQuote.quotePlus(keyword)
        val path = PyQuote.quote(keyword)
        return listOf(
            EngineLink("Pia search", "https://t.pia.jp/pia/search_all.do?kw=$plus"),
            EngineLink("eplus search", "https://eplus.jp/sf/search?block=true&keyword=$plus"),
            EngineLink("Lawson Ticket search", "https://l-tike.com/search/?keyword=$path"),
        )
    }

    // MARK: - Event info

    fun buildEventInfo(keyword: String, officialPages: List<EnginePage>): EventInfo {
        val official = officialPages.firstOrNull()
        val ticketLinks = ArrayList<EngineLink>()
        val seen = HashSet<String>()
        val eventDates = ArrayList<String>()
        val venues = ArrayList<String>()
        val ticketRules = ArrayList<String>()
        val ticketPrices = ArrayList<String>()
        val organizers = ArrayList<String>()
        val lineup = ArrayList<String>()
        val structuredEvents = ArrayList<JSONPairs>()
        fun add(value: String, list: MutableList<String>) {
            if (value !in list) list.add(value)
        }
        for (page in officialPages) {
            val pageEvents = structuredEventObjects(page)
            structuredEvents.addAll(pageEvents)
            for (link in extractTicketLinks(page)) if (seen.add(link.url)) ticketLinks.add(link)
            for (event in pageEvents) {
                for (link in structuredOfferLinks(page, event)) if (seen.add(link.url)) ticketLinks.add(link)
                structuredEventDates(event).forEach { add(it, eventDates) }
                structuredEventVenues(event).forEach { add(it, venues) }
                structuredNames(get(event, "organizer")).forEach { add(it, organizers) }
                structuredNames(get(event, "performer")).forEach { add(it, lineup) }
            }
            extractEventDates(page.text).forEach { add(it, eventDates) }
            extractVenues(page.text).forEach { add(it, venues) }
            extractTicketRuleItems(page.text).forEach { add(it, ticketRules) }
            extractTicketPriceItems(page.text).forEach { add(it, ticketPrices) }
            extractOrganizers(page.text).forEach { add(it, organizers) }
            extractLineup(page.text).forEach { add(it, lineup) }
        }
        if (ticketLinks.isEmpty()) ticketLinks.addAll(portalSearchLinks(keyword))

        var summary: String? = null
        val structuredPrimary = if (structuredEvents.size == 1) structuredEvents[0] else null
        if (official != null) {
            val phrases = nearbyPhrases(official.text, listOf("公演概要", "ストーリー", "あらすじ"), width = 180, limit = 2)
            val joined = orderedUnique(phrases).joinToString(" ")
            summary = joined.ifEmpty { null }
        }
        if (structuredPrimary != null) {
            val structuredSummary = EngineText.clean(strOrEmpty(get(structuredPrimary, "description"))).pyPrefix(500)
            if (structuredSummary.isNotEmpty()) summary = structuredSummary
        }
        val structuredTitle = structuredPrimary?.let { EngineText.clean(strOrEmpty(get(it, "name"))).pyPrefix(240) } ?: ""
        val title = when {
            structuredTitle.isNotEmpty() -> structuredTitle
            official != null && official.title.isNotEmpty() -> official.title
            else -> keyword
        }
        return EventInfo(
            keyword = keyword,
            officialPage = official?.url,
            title = title,
            summary = summary,
            eventDates = eventDates,
            venues = venues,
            ticketLinks = ticketLinks,
            ticketRules = ticketRules,
            ticketPrices = ticketPrices,
            organizers = organizers,
            lineup = lineup,
        )
    }

    // MARK: - Dates

    fun dominantYear(text: String): Int? {
        val years = yearRE.findall(text).toSet()
        return if (years.size == 1) years.first().toInt() else null
    }

    fun inferYear(month: Int, day: Int, today: SimpleDate? = null, yearHint: Int? = null): Int {
        if (yearHint != null) return yearHint
        val now = today ?: EngineClock.today
        // Python raises for an impossible date such as 2月30日 (and the whole
        // extraction fails); keep the current year instead.
        val candidate = SimpleDate.of(now.year, month, day) ?: return now.year
        if (candidate < now.adding(-180)) return now.year + 1
        return now.year
    }

    fun isValidMonthDay(month: Int, day: Int): Boolean = month in 1..12 && day in 1..31

    private val jpDateRE = PyRegex("""(20\d{2})年\s*(\d{1,2})月\s*(\d{1,2})日""")
    private val westernDateRE = PyRegex("""(20\d{2})[./-](\d{1,2})[./-](\d{1,2})""")
    private val jpShortDateRE = PyRegex("""(\d{1,2})月\s*(\d{1,2})日""")
    private val shortDateRE = PyRegex("""(\d{1,2})[./-](\d{1,2})""")
    private val isoDateRE = PyRegex("""20\d{2}-\d{2}-\d{2}""")

    private fun iso(year: Int, month: Int, day: Int): String =
        String.format(java.util.Locale.ROOT, "%04d-%02d-%02d", year, month, day)

    fun normalizeDate(raw: String, yearHint: Int? = null): String {
        val value = EngineText.clean(raw)
        jpDateRE.search(value)?.let { jp ->
            val month = jp.group(2).pyInt!!
            val day = jp.group(3).pyInt!!
            return if (isValidMonthDay(month, day)) iso(jp.group(1).pyInt!!, month, day) else value
        }
        westernDateRE.search(value)?.let { western ->
            val month = western.group(2).pyInt!!
            val day = western.group(3).pyInt!!
            return if (isValidMonthDay(month, day)) iso(western.group(1).pyInt!!, month, day) else value
        }
        for (regex in listOf(jpShortDateRE, shortDateRE)) {
            regex.search(value)?.let { short ->
                val month = short.group(1).pyInt!!
                val day = short.group(2).pyInt!!
                return if (isValidMonthDay(month, day)) iso(inferYear(month, day, yearHint = yearHint), month, day) else value
            }
        }
        return value
    }

    fun normalizedISODate(value: String, yearHint: Int? = null): String? {
        val normalized = normalizeDate(value, yearHint)
        return if (isoDateRE.fullMatch(normalized)) normalized else null
    }

    fun contextWindows(text: String, patterns: List<String>, width: Int = 220): List<String> {
        val windows = ArrayList<String>()
        val seen = HashSet<String>()
        val length = text.length
        for (pattern in patterns) {
            val regex = PyRegex.compile(pattern, ignoreCase = true) ?: PyRegex(PyRegex.escape(pattern), ignoreCase = true)
            for (found in regex.finditer(text)) {
                val window = EngineText.clean(text.slice(maxOf(0, found.start - 60), minOf(length, found.end + width)))
                if (seen.add(window)) windows.add(window)
            }
        }
        return windows
    }

    fun labelForwardContexts(text: String, labels: List<String>, lead: Int = 12, width: Int = 180): List<String> {
        val windows = ArrayList<String>()
        val seen = HashSet<String>()
        val length = text.length
        for (label in labels) {
            for (found in PyRegex(PyRegex.escape(label), ignoreCase = true).finditer(text)) {
                val window = EngineText.clean(text.slice(maxOf(0, found.start - lead), minOf(length, found.end + width)))
                if (seen.add(window)) windows.add(window)
            }
        }
        return windows
    }

    private fun firstDateAfter(text: String, labels: List<String>, yearHint: Int?, span: Int): String? {
        val length = text.length
        for (label in labels) {
            for (found in PyRegex(PyRegex.escape(label), ignoreCase = true).finditer(text)) {
                val window = text.slice(found.start, minOf(length, found.end + span))
                val date = Engine.DATE_RE.search(window) ?: continue
                normalizedISODate(date.group(0), dominantYear(window) ?: yearHint)?.let { return it }
            }
        }
        return null
    }

    fun extractFirstDate(text: String, labels: List<String>, yearHint: Int? = null): String? =
        firstDateAfter(text, labels, yearHint, 100)

    fun extractFirstDateAfterLabel(text: String, labels: List<String>, yearHint: Int? = null): String? =
        firstDateAfter(text, labels, yearHint, 40)

    fun extractLastDateBeforeLabel(text: String, labels: List<String>, yearHint: Int? = null, width: Int = 60): String? {
        for (label in labels) {
            for (found in PyRegex(PyRegex.escape(label), ignoreCase = true).finditer(text)) {
                val window = text.slice(maxOf(0, found.start - width), found.start)
                val hint = dominantYear(window) ?: yearHint
                val dates = Engine.DATE_RE.finditer(window).mapNotNull { normalizedISODate(it.group(0), hint) }
                dates.lastOrNull()?.let { return it }
            }
        }
        return null
    }

    fun extractRange(text: String, yearHint: Int? = null): Pair<String?, String?> {
        val hint = dominantYear(text) ?: yearHint
        val found = Engine.RANGE_RE.search(text)
        if (found == null) {
            val dates = Engine.DATE_RE.finditer(text).mapNotNull { normalizedISODate(it.group(0), hint) }
            if (dates.size >= 2) return dates[0] to dates[1]
            if (dates.size == 1) return dates[0] to null
            return null to null
        }
        return normalizedISODate(found.group("start"), hint) to normalizedISODate(found.group("end"), hint)
    }

    fun extractRangeAfterLabel(text: String, labels: List<String>, yearHint: Int? = null): Pair<String?, String?> {
        val length = text.length
        for (label in labels) {
            for (found in PyRegex(PyRegex.escape(label), ignoreCase = true).finditer(text)) {
                val window = text.slice(found.start, minOf(length, found.end + 140))
                val range = extractRange(window, yearHint)
                if (range.first != null || range.second != null) return range
            }
        }
        return null to null
    }

    // MARK: - Ticket rounds

    val advanceRangeLabels = listOf(
        "受付期間", "申込期間", "申込み期間", "申込受付期間", "抽選申込期間", "抽選受付期間", "抽選先行", "先行抽選エントリー", "先着先行",
        "先行先着販売", "ゴールド会員", "レギュラー会員", mojibake("先着先行"), mojibake("先行先着販売"), mojibake("ゴールド会員"),
        mojibake("レギュラー会員"),
    )
    val paymentRangeLabels = listOf("入金期間", "支払期間", "支払い期間", "払込期間", "決済期間")
    val tradeRangeLabels = listOf(
        "定価リセール受付期間", "公式リセール受付期間", "チケットトレード受付期間", "リセール申込期間", "リセール受付期間", "トレード受付期間",
        "公式リセール期間", "リセール期間", "トレード期間", "公式トレード期間", "チケットトレード期間",
    )
    val membershipRangeLabels = listOf(
        "ゴールド会員", "レギュラー会員", "シルバー会員", "プレミアム会員", "FC会員", "ファンクラブ会員", "有料会員", "無料会員", "非会員",
        "会員登録なし", "会員登録不要",
    )

    fun membershipRoundsFromContext(
        context: String,
        baseName: String,
        source: String,
        url: String,
        resultsDate: String? = null,
        generalSaleDate: String? = null,
        paymentDeadline: String? = null,
        paymentStartAt: String? = null,
        paymentEndAt: String? = null,
        tradeStartAt: String? = null,
        tradeEndAt: String? = null,
        yearHint: Int? = null,
    ): List<EngineRound> {
        val token = Engine.DATE_TOKEN
        val labelPattern = membershipRangeLabels.joinToString("|") { PyRegex.escape(it) }
        val rangePattern = PyRegex(
            "(?P<label>$labelPattern)[：:]\\s*(?P<range>$token(?:(?!$token).){0,60}[〜～~–—](?:(?!$token).){0,60}$token)",
        )
        val contextYear = dominantYear(context) ?: yearHint
        val rounds = ArrayList<EngineRound>()
        val seen = HashSet<Triple<String, String?, String?>>()
        for (found in rangePattern.finditer(context)) {
            val label = EngineText.clean(found.group("label"))
            val (start, end) = extractRange(found.group("range"), contextYear)
            val name = if (baseName.isNotEmpty() && !baseName.pyContains(label)) "$baseName / $label" else label
            if (!seen.add(Triple(name, start, end))) continue
            rounds.add(
                EngineRound(
                    source = source, url = url, name = name, lotteryStart = start, lotteryEnd = end, resultsDate = resultsDate,
                    generalSaleDate = generalSaleDate, paymentDeadline = paymentDeadline, evidence = context.pyPrefix(260),
                    paymentStartAt = paymentStartAt, paymentEndAt = paymentEndAt, tradeStartAt = tradeStartAt, tradeEndAt = tradeEndAt,
                ),
            )
        }
        return rounds
    }

    val roundNameLabels = listOf(
        "追加公演・抽選先行", "追加公演・先着先行", "追加公演・一般発売", "追加公演・一般前売", "座席選択先行受付", "座席選択先行", "先行抽選エントリー",
        "先行抽選", "抽選先行", "先行先着販売", "先着先行受付", "先着先行", "先行先着", "会員先行予約", "四季の会会員先行", "オフィシャル先行",
        "オフィシャル抽選", "ファンクラブ先行", "プレリザーブ", "プレオーダー", "先行予約", "先行受付", "一般前売", "一般発売",
    )
    val providerRoundLabels: Map<String, List<String>> = mapOf(
        "pia" to listOf("いち早プレリザーブ", "セブン-イレブンWEB抽選先行", "ぴあ抽選先行"),
        "eplus" to listOf("プレオーダー（抽選）", "プレオーダー(抽選)"),
        "lawson" to listOf("プレリク先行", "LEncore先行", "エルアンコール先行"),
        "rakuten" to listOf("抽選先行受付", "先行抽選受付"),
        "ticketboard" to listOf("先行抽選受付", "抽選販売"),
        "cnplayguide" to listOf("先行抽選予約"),
        "shiki.jp" to listOf("「四季の会」会員先行予約", "事前抽選販売"),
        "horipro-stage.jp" to listOf("最速抽選先行", "最終抽選先行"),
        "tohostage.com" to listOf("東宝ナビザーブ 先行抽選エントリー"),
    )
    val providerRoundPatterns: Map<String, List<String>> = mapOf(
        "cnplayguide" to listOf("""(?:[0-9０-９一二三四五六七八九十]+\s*次\s*)?(?:公式(?:最速|最終)?\s*)?先行抽選予約"""),
        "horipro-stage.jp" to listOf("""(?:最速|最終)?抽選先行"""),
        "tohostage.com" to listOf("""東宝ナビザーブ\s*先行抽選エントリー"""),
        "ticketboard" to listOf("""ファンクラブ(?:[0-9０-９]+次)?先行[（(]抽選[）)]""", """[A-Z][A-Z0-9 ]{1,40}先行[（(]抽選[）)]"""),
    )
    val providerApplicationLabels: Map<String, List<String>> = mapOf(
        "pia" to listOf("申込受付期間", "公開日時"),
        "eplus" to listOf("プレオーダー（抽選）申込期間", "プレオーダー(抽選)申込期間"),
        "lawson" to emptyList(),
        "rakuten" to listOf("受付期間"),
        "ticketboard" to listOf("申込期間", "受付期間"),
        "cnplayguide" to listOf("抽選予約受付期間"),
        "shiki.jp" to emptyList(),
        "horipro-stage.jp" to emptyList(),
        "tohostage.com" to listOf("申込受付期間"),
    )
    val providerResultsLabels: Map<String, List<String>> = mapOf(
        "pia" to listOf("抽選結果発表日時", "抽選結果発表"),
        "eplus" to listOf("抽選結果確認期間", "結果確認期間"),
        "lawson" to listOf("抽選結果発表日時", "抽選当落発表", "当落発表"),
        "rakuten" to listOf("結果発表日時", "結果発表"),
        "ticketboard" to listOf("当選発表日", "当選発表", "抽選結果発表"),
        "cnplayguide" to emptyList(),
        "shiki.jp" to listOf("抽選結果発表"),
        "horipro-stage.jp" to listOf("結果発表日", "当落発表日"),
        "tohostage.com" to listOf("抽選結果発表", "結果発表"),
    )
    val providerPaymentLabels: Map<String, List<String>> = mapOf(
        "pia" to listOf("お支払い期限", "支払期限"),
        "eplus" to listOf("支払期限", "入金期間"),
        "lawson" to listOf("店頭入金期間", "入金期間"),
        "rakuten" to listOf("入金期間", "支払期限"),
        "ticketboard" to listOf("入金期間", "支払期限"),
        "cnplayguide" to listOf("入金期間", "支払期限"),
        "shiki.jp" to emptyList(),
        "horipro-stage.jp" to emptyList(),
        "tohostage.com" to listOf("入金期間", "支払期限"),
    )

    fun providerRoundNames(text: String, platform: String): List<String> {
        val names = ArrayList<String>()
        for (pattern in providerRoundPatterns[platform] ?: emptyList()) {
            for (found in PyRegex(pattern, ignoreCase = true).finditer(text)) {
                val name = EngineText.clean(found.group(0))
                if (name.isNotEmpty() && name !in names) names.add(name)
            }
        }
        return names
    }

    val applicationSignalLabels = listOf("受付期間", "申込期間", "申込受付", "エントリー", "受付開始", "お申し込み", "申込開始")
    val generalSaleSignalLabels = listOf("発売日", "一般発売", "一般前売", "発売開始", "販売開始")

    fun applicationRoundName(context: String): String? {
        if (tradeRangeLabels.any { context.pyContains(it) }) return null
        if (applicationSignalLabels.any { context.pyContains(it) }) return "先行受付"
        if (generalSaleSignalLabels.any { context.pyContains(it) }) return "一般発売"
        return null
    }

    private val numberedRoundRE = PyRegex("""第\s*[0-9０-９一二三四五六七八九十]+\s*次\s*(?:抽選)?\s*先行""")

    fun roundNameFromContext(context: String, fallback: String? = null, labels: List<String> = roundNameLabels): String? {
        val datePosition = Engine.DATE_RE.search(context)?.start ?: context.length
        val spans = ArrayList<Triple<Int, Int, String>>()
        numberedRoundRE.search(context)?.let { spans.add(Triple(it.start, it.end, EngineText.clean(it.group(0)))) }
        for (label in labels) {
            val position = context.pyFind(label)
            if (position != -1) spans.add(Triple(position, position + label.length, label))
        }
        if (spans.isEmpty()) return fallback
        val candidates = spans.filter { (start, end, _) ->
            spans.none { (otherStart, otherEnd, _) ->
                otherStart <= start && end <= otherEnd && (otherStart != start || otherEnd != end)
            }
        }.map { it.first to it.third }
        val order = Comparator<Pair<Int, String>> { a, b -> if (a.first != b.first) a.first.compareTo(b.first) else pyCompare(a.second, b.second) }
        val before = candidates.filter { it.first <= datePosition }.map { (datePosition - it.first) to it.second }
        before.minWithOrNull(order)?.let { return it.second }
        return candidates.map { (it.first - datePosition) to it.second }.minWithOrNull(order)?.second
    }

    fun roundSectionFromContext(context: String, name: String, labels: List<String> = roundNameLabels): String {
        val start = context.pyFind(name)
        if (start < 0) return context
        val previous = if (start > 0) context.slice(start - 1, start) else ""
        val sectionStart = if (start > 0 && (previous == "【" || previous == "[")) start - 1 else start
        var end = context.length
        val searchStart = start + name.length
        for (label in labels) {
            val position = context.pyFind(label, searchStart)
            if (position >= 0) end = minOf(end, position)
        }
        return context.slice(sectionStart, end).pyRStrip(" \t\r\n【[")
    }

    fun extractStandaloneTradeRounds(page: EnginePage, yearHint: Int? = null): List<EngineRound> {
        val labels = longestFirst(tradeRangeLabels)
        val labelPattern = PyRegex(labels.joinToString("|") { PyRegex.escape(it) }, ignoreCase = true)
        val rounds = ArrayList<EngineRound>()
        val seen = HashSet<Pair<String?, String?>>()
        val length = page.text.length
        for (found in labelPattern.finditer(page.text)) {
            val label = EngineText.clean(found.group(0))
            val context = EngineText.clean(page.text.slice(maxOf(0, found.start - 60), minOf(length, found.end + 180)))
            val (start, end) = extractRangeAfterLabel(context, listOf(label), yearHint)
            if ((start == null && end == null) || !seen.add(start to end)) continue
            var name = label
            for (suffix in listOf("申込期間", "受付期間", "期間")) {
                if (name.endsWith(suffix)) {
                    name = name.substring(0, name.length - suffix.length)
                    break
                }
            }
            rounds.add(
                EngineRound(
                    source = EngineURL.sourceName(page.url), url = page.url, name = name, evidence = context.pyPrefix(260),
                    tradeStartAt = start, tradeEndAt = end, roundType = "trade",
                ),
            )
        }
        return rounds
    }

    fun removeContainedNameShadows(rounds: List<EngineRound>): List<EngineRound> {
        val kept = ArrayList<EngineRound>()
        for ((index, ticket) in rounds.withIndex()) {
            val name = RoundNaming.normalize(ticket.name)
            val windowStart = ticket.applicationStartAt ?: ticket.lotteryStart
            val windowEnd = ticket.applicationEndAt ?: ticket.lotteryEnd
            val shadowed = rounds.withIndex().any { (otherIndex, other) ->
                val otherName = RoundNaming.normalize(other.name)
                otherIndex != index &&
                    other.url == ticket.url &&
                    (windowStart != null || windowEnd != null) &&
                    windowStart == (other.applicationStartAt ?: other.lotteryStart) &&
                    windowEnd == (other.applicationEndAt ?: other.lotteryEnd) &&
                    name.isNotEmpty() &&
                    otherName.pyContains(name) &&
                    pyLen(name) < pyLen(otherName)
            }
            if (!shadowed) kept.add(ticket)
        }
        return kept
    }

    fun mergeTicketRoundObservations(first: EngineRound, later: EngineRound): EngineRound {
        val merged = first.copy()
        fun fill(current: String?, next: String?): String? = if (current.isNullOrEmpty() && !next.isNullOrEmpty()) next else current
        merged.lotteryStart = fill(merged.lotteryStart, later.lotteryStart)
        merged.lotteryEnd = fill(merged.lotteryEnd, later.lotteryEnd)
        merged.resultsDate = fill(merged.resultsDate, later.resultsDate)
        merged.generalSaleDate = fill(merged.generalSaleDate, later.generalSaleDate)
        merged.paymentDeadline = fill(merged.paymentDeadline, later.paymentDeadline)
        merged.applicationStartAt = fill(merged.applicationStartAt, later.applicationStartAt)
        merged.applicationEndAt = fill(merged.applicationEndAt, later.applicationEndAt)
        merged.paymentStartAt = fill(merged.paymentStartAt, later.paymentStartAt)
        merged.paymentEndAt = fill(merged.paymentEndAt, later.paymentEndAt)
        merged.tradeStartAt = fill(merged.tradeStartAt, later.tradeStartAt)
        merged.tradeEndAt = fill(merged.tradeEndAt, later.tradeEndAt)
        val number = later.roundNumber
        if ((merged.roundNumber ?: 0) == 0 && number != null && number != 0) merged.roundNumber = number
        merged.platform = fill(merged.platform, later.platform)
        if (pyLen(later.evidence) > pyLen(first.evidence)) merged.evidence = later.evidence
        return merged
    }

    private val acceptingNowRE = PyRegex("""受付中\s*[～~〜\-]""")

    fun extractTicketRounds(page: EnginePage): List<EngineRound> {
        val platform = EngineURL.sourceName(page.url)
        val providerLabels = orderedUnique(providerRoundNames(page.text, platform) + (providerRoundLabels[platform] ?: emptyList()))
        val roundLabels = orderedUnique(providerLabels + roundNameLabels)
        val providerApplication = providerApplicationLabels[platform] ?: emptyList()
        val applicationLabels = orderedUnique(providerApplication + advanceRangeLabels)
        val resultsLabels = orderedUnique((providerResultsLabels[platform] ?: emptyList()) + listOf("抽選結果", "結果発表", "当落", "当選発表"))
        val providerPayment = providerPaymentLabels[platform] ?: emptyList()
        val paymentLabels = orderedUnique(providerPayment + paymentRangeLabels)
        val paymentRangeOnly = paymentLabels.filter { it.pyContains("期間") }
        val deadlineLabels = orderedUnique(providerPayment + listOf("お支払い期限", "支払期限", "入金締切", "決済期限"))

        val contexts = ArrayList(
            contextWindows(
                page.text,
                Engine.ROUND_LABEL_PATTERNS + roundLabels + applicationLabels + resultsLabels + paymentLabels + listOf("受付期間", "申込期間", "一般発売"),
            ),
        )
        contexts += labelForwardContexts(page.text, providerLabels, lead = 4, width = 140)
        if (platform == "cnplayguide") contexts += labelForwardContexts(page.text, listOf("一般発売", "一般前売"), lead = 4, width = 180)
        contexts += labelForwardContexts(page.text, listOf("先行先着販売", "先着先行"))
        contexts += contextWindows(page.text, Engine.ROUND_CONTEXT_HINTS)
        val pageYear = dominantYear(page.text)

        var rounds = ArrayList<EngineRound>()
        val seen = HashMap<Triple<String, String?, String?>, Int>()
        fun store(ticket: EngineRound, key: Triple<String, String?, String?>) {
            val existing = seen[key]
            if (existing != null) {
                rounds[existing] = mergeTicketRoundObservations(rounds[existing], ticket)
            } else {
                seen[key] = rounds.size
                rounds.add(ticket)
            }
        }

        for (context in contexts) {
            val name = roundNameFromContext(context, labels = roundLabels) ?: applicationRoundName(context) ?: continue
            val roundContext = roundSectionFromContext(context, name, roundLabels)
            var (start, end) = extractRangeAfterLabel(roundContext, providerApplication, pageYear)
            if (start == null && end == null) extractRangeAfterLabel(roundContext, listOf(name), pageYear).let { start = it.first; end = it.second }
            if (start == null && end == null) extractRangeAfterLabel(roundContext, applicationLabels, pageYear).let { start = it.first; end = it.second }
            if (start != null && end == null && acceptingNowRE.search(roundContext) != null) {
                end = start
                start = null
            }
            var resultsDate = extractFirstDate(roundContext, resultsLabels, pageYear)
            var generalSaleDate = extractFirstDateAfterLabel(context, listOf("一般発売", "一般前売"), pageYear)
            generalSaleDate = generalSaleDate ?: extractLastDateBeforeLabel(context, listOf("一般発売", "一般前売", "発売開始"), pageYear)
            generalSaleDate = generalSaleDate ?: extractFirstDate(context, listOf("発売日"), pageYear)
            val (paymentStart, paymentEnd) = extractRangeAfterLabel(roundContext, paymentRangeOnly, pageYear)
            var paymentDeadline = paymentEnd ?: paymentStart ?: extractFirstDate(roundContext, deadlineLabels, pageYear)
            val (tradeStart, tradeEnd) = extractRangeAfterLabel(roundContext, tradeRangeLabels, pageYear)
            if (listOf("会員先行予約", "先行予約").any { name.pyContains(it) }) {
                start = extractLastDateBeforeLabel(context, listOf("会員先行予約", "先行予約"), pageYear) ?: start
            }
            start = start ?: extractLastDateBeforeLabel(context, listOf("会員先行予約", "先行予約", "先着先行"), pageYear)
            start = start ?: extractFirstDateAfterLabel(context, listOf("先行先着販売", "先着先行"), pageYear)
            resultsDate = resultsDate ?: extractFirstDate(roundContext, resultsLabels, pageYear)
            generalSaleDate = generalSaleDate ?: extractFirstDateAfterLabel(context, listOf("一般発売", "発売開始"), pageYear)
            paymentDeadline = paymentDeadline ?: extractFirstDate(roundContext, deadlineLabels, pageYear)
            val anyDate = listOf(start, end, resultsDate, generalSaleDate, paymentDeadline, tradeStart, tradeEnd).any { it != null }
            if (!anyDate) continue
            if (listOf("抽選", "エントリー").any { name.pyContains(it) } &&
                listOf(start, end, resultsDate, paymentDeadline, tradeStart, tradeEnd).none { it != null }
            ) {
                continue
            }
            val isGeneral = name.pyContains("一般発売") || name.pyContains("一般前売")
            var membershipRounds: List<EngineRound> = emptyList()
            if (isGeneral) {
                start = null
                end = null
            } else {
                membershipRounds = membershipRoundsFromContext(
                    roundContext, baseName = name, source = EngineURL.sourceName(page.url), url = page.url,
                    resultsDate = resultsDate, generalSaleDate = generalSaleDate, paymentDeadline = paymentDeadline,
                    paymentStartAt = paymentStart, paymentEndAt = paymentEnd, tradeStartAt = tradeStart, tradeEndAt = tradeEnd,
                    yearHint = pageYear,
                )
            }
            if (membershipRounds.isNotEmpty()) {
                for (ticket in membershipRounds) store(ticket, Triple(ticket.name, ticket.lotteryStart, ticket.lotteryEnd))
                continue
            }
            val ticket = EngineRound(
                source = EngineURL.sourceName(page.url), url = page.url, name = name, lotteryStart = start, lotteryEnd = end,
                resultsDate = resultsDate, generalSaleDate = generalSaleDate, paymentDeadline = paymentDeadline,
                evidence = roundContext.pyPrefix(260), paymentStartAt = paymentStart, paymentEndAt = paymentEnd,
                tradeStartAt = tradeStart, tradeEndAt = tradeEnd,
            )
            var key = Triple(name, start, end)
            if (isGeneral && generalSaleDate != null) key = Triple(name, generalSaleDate, null)
            store(ticket, key)
        }
        rounds = ArrayList(removeContainedNameShadows(rounds))
        val applicationRounds = rounds.filter { it.lotteryStart != null || it.lotteryEnd != null }
        if (applicationRounds.size == 1) {
            val target = applicationRounds[0]
            val index = rounds.indexOf(target)
            if (index >= 0) {
                val enriched = target.copy()
                enriched.resultsDate = target.resultsDate ?: extractFirstDate(page.text, resultsLabels, pageYear)
                enriched.paymentDeadline = target.paymentDeadline ?: extractFirstDate(page.text, providerPayment, pageYear)
                rounds[index] = enriched
            }
        }
        val existingTradeWindows = rounds.map { it.tradeStartAt to it.tradeEndAt }
        rounds.addAll(extractStandaloneTradeRounds(page, pageYear).filter { (it.tradeStartAt to it.tradeEndAt) !in existingTradeWindows })
        return rounds
    }

    fun ticketYearHint(ticket: EngineRound): Int? {
        val known = listOf(
            ticket.lotteryStart, ticket.lotteryEnd, ticket.resultsDate, ticket.generalSaleDate, ticket.paymentStartAt, ticket.paymentEndAt,
        ).firstNotNullOfOrNull { SimpleDate.parseISO(it) }
        return dominantYear(ticket.evidence) ?: known?.year
    }

    fun adaptTicketRounds(page: EnginePage, platform: String): List<EngineRound> {
        val rounds = extractTicketRounds(page).map { ticket ->
            val adapted = ticket.copy(source = platform, platform = platform, confidence = EngineURL.platformConfidence(platform))
            normalizeTicketRound(adapted)
        }
        return dedupeTicketRounds(rounds)
    }

    fun extractTicketRoundsForPage(page: EnginePage): List<EngineRound> {
        val platform = EngineURL.sourceName(page.url)
        if (platform in Engine.TICKET_PLATFORM_NAMES) return adaptTicketRounds(page, platform)
        return dedupeTicketRounds(extractTicketRounds(page))
    }

    // MARK: - Performance-window clean-up

    val performancePeriodCutLabels = listOf("受付", "申込", "抽選", "先行", "発売", "販売", "入金", "支払", "エントリー")
    private const val EVIDENCE_DATE_TOKEN =
        """(?:20\d{2}年\s*\d{1,2}月\s*\d{1,2}日|20\d{2}[./-]\d{1,2}[./-]\d{1,2}|\d{1,2}月\s*\d{1,2}日)(?:\s*[(（][^()（）]{1,5}[)）])?"""
    val evidenceRangeRE = PyRegex(EVIDENCE_DATE_TOKEN + """(?:[^0-9]{0,14})?[〜～~–—](?:[^0-9]{0,14})?""" + EVIDENCE_DATE_TOKEN)
    val prefectureLocationRE = PyRegex("""[（(]\s*(?:北海道|東京都|大阪府|京都府|.{2,3}県)\s*[）)]""")
    val venueLocationRE = PyRegex(
        """(?:劇場|ホール|アリーナ|ドーム|会館|スタジアム|シアター|THEATER|ARENA|HALL|ＴＨＥＡＴＥＲ|ＡＲＥＮＡ|ＨＡＬＬ)""",
        ignoreCase = true,
    )
    val applicationWindowSignals = listOf("受付期間", "申込期間", "申込み期間", "申込受付期間", "抽選申込期間", "抽選受付期間", "エントリー期間", "受付開始", "申込開始")

    data class Period(val start: String, val end: String)

    fun performancePeriods(eventDates: List<String>): Set<Period> {
        val periods = HashSet<Period>()
        for (text in eventDates) {
            val cut = performancePeriodCutLabels.filter { text.pyContains(it) }.map { text.pyFind(it) }.minOrNull() ?: text.length
            val (start, end) = extractRange(text.slice(0, cut))
            if (start != null && end != null) periods.add(Period(start, end))
        }
        return periods
    }

    fun evidenceRangePeriods(evidence: String): Set<Period> {
        val periods = HashSet<Period>()
        for (found in evidenceRangeRE.finditer(evidence)) {
            val (start, end) = extractRange(found.group(0))
            if (start != null && end != null) periods.add(Period(start, end))
        }
        return periods
    }

    fun looksLikePerformanceListing(evidence: String): Boolean {
        val hasLocation = prefectureLocationRE.search(evidence) != null || venueLocationRE.search(evidence) != null
        return hasLocation && applicationWindowSignals.none { evidence.pyContains(it) }
    }

    private fun periodOf(match: PyMatch): Period? {
        val (start, end) = extractRange(match.group(0))
        return if (start != null && end != null) Period(start, end) else null
    }

    fun dateOccursOutsideRanges(date: String, evidence: String, ranges: Set<Period>): Boolean {
        val withoutRanges = evidenceRangeRE.sub(evidence) { found ->
            val period = periodOf(found)
            if (period != null && period in ranges) " " else found.group(0)
        }
        return Engine.DATE_RE.finditer(withoutRanges).any { normalizedISODate(it.group(0)) == date }
    }

    fun clearPerformanceWindowRounds(rounds: List<EngineRound>, eventDates: List<String>): List<EngineRound> {
        val periods = performancePeriods(eventDates)
        return rounds.map { original ->
            val ticket = original.copy()
            val allEvidencePeriods = evidenceRangePeriods(ticket.evidence)
            val evidencePeriods = HashSet(allEvidencePeriods.intersect(periods))
            if (looksLikePerformanceListing(ticket.evidence)) evidencePeriods.addAll(allEvidencePeriods)
            val performanceDates = (periods + evidencePeriods).flatMap { listOf(it.start, it.end) }.toSet()
            fun pair(start: String?, end: String?): Period? = if (start != null && end != null) Period(start, end) else null
            val lotteryPeriod = pair(ticket.lotteryStart, ticket.lotteryEnd)
            val applicationPeriod = pair(ticket.applicationStartAt, ticket.applicationEndAt)
            val lotteryMatchesRun = lotteryPeriod?.let { it in evidencePeriods || it in periods } ?: false
            val applicationMatchesRun = applicationPeriod?.let { it in evidencePeriods || it in periods } ?: false
            val evidenceMatchesRun = evidencePeriods.isNotEmpty()
            val applicationDates = listOfNotNull(ticket.lotteryStart, ticket.lotteryEnd, ticket.applicationStartAt, ticket.applicationEndAt)
                .filter { it.isNotEmpty() }
            val isolatedBoundary = applicationDates.size == 1 &&
                applicationDates[0] in performanceDates &&
                looksLikePerformanceListing(ticket.evidence)
            val sale = ticket.generalSaleDate
            val saleMatchesRun = evidenceMatchesRun && sale != null && sale in performanceDates &&
                !dateOccursOutsideRanges(sale, ticket.evidence, evidencePeriods)
            if (!(lotteryMatchesRun || applicationMatchesRun || evidenceMatchesRun || isolatedBoundary)) return@map ticket
            var evidence = EngineText.clean(
                evidenceRangeRE.sub(ticket.evidence) { found ->
                    val period = periodOf(found)
                    if (period != null && period in evidencePeriods) " " else found.group(0)
                },
            )
            val rejected = listOfNotNull(ticket.lotteryStart, ticket.lotteryEnd, ticket.applicationStartAt, ticket.applicationEndAt)
                .filter { it.isNotEmpty() && it in performanceDates && (lotteryMatchesRun || applicationMatchesRun || isolatedBoundary) }
                .toSet()
            if (rejected.isNotEmpty()) {
                evidence = EngineText.clean(
                    Engine.DATE_RE.sub(evidence) { found ->
                        val normalized = normalizedISODate(found.group(0))
                        if (normalized != null && normalized in rejected) " " else found.group(0)
                    },
                )
            }
            if (lotteryMatchesRun || isolatedBoundary) {
                ticket.lotteryStart = null
                ticket.lotteryEnd = null
            }
            if (applicationMatchesRun || isolatedBoundary) {
                ticket.applicationStartAt = null
                ticket.applicationEndAt = null
            }
            if (saleMatchesRun) ticket.generalSaleDate = null
            ticket.evidence = evidence
            ticket
        }
    }

    // MARK: - Artist tour dates

    val jpPrefectures = listOf(
        "北海道", "青森", "岩手", "宮城", "秋田", "山形", "福島", "茨城", "栃木", "群馬", "埼玉", "千葉", "東京", "神奈川", "新潟", "富山", "石川",
        "福井", "山梨", "長野", "岐阜", "静岡", "愛知", "三重", "滋賀", "京都", "大阪", "兵庫", "奈良", "和歌山", "鳥取", "島根", "岡山", "広島",
        "山口", "徳島", "香川", "愛媛", "高知", "福岡", "佐賀", "長崎", "熊本", "大分", "宮崎", "鹿児島", "沖縄",
    )
    val venueSuffixHints = listOf(
        "アリーナ", "ホール", "ドーム", "スタジアム", "スタジオ", "劇場", "会館", "公会堂", "体育館", "メッセ", "フォーラム", "ガーデン", "センター",
        "Zepp", "国際展示場", "サンプラザ", "ベイホール", "プラザ", "ピット", "ラウンジ",
    )
    val scheduleLinkHints = listOf(
        "live", "tour", "schedule", "concert", "event", "公演", "ライブ", "ツアー", "スケジュール", "コンサート", "live-information", "liveinfo",
    )
    private val venueSuffixPattern = venueSuffixHints.joinToString("|") { PyRegex.escape(it) }
    private val prefecturePattern = jpPrefectures.joinToString("|") { PyRegex.escape(it) }
    private val titleLocationRE = PyRegex("""\b(?:AT|IN)\s+(?P<loc>[A-Z][A-Za-z'’.]+(?:\s+(?:&\s+)?[A-Z][A-Za-z'’.]+){0,3})""")
    private val prefectureVenueRE = PyRegex("(?:$prefecturePattern)\\s*[・:：]?\\s*[^\\s、,，。]{0,24}?(?:$venueSuffixPattern)")
    private val bareVenueRE = PyRegex("[^\\s、,，。]{1,24}?(?:$venueSuffixPattern)")
    private val prefectureOnlyRE = PyRegex("(?:$prefecturePattern)")

    fun tourVenueFromWindow(raw: String): String {
        val window = EngineText.clean(raw)
        prefectureVenueRE.search(window)?.let { return EngineText.clean(it.group(0)) }
        bareVenueRE.search(window)?.let { return EngineText.clean(it.group(0)) }
        titleLocationRE.search(window)?.let { return EngineText.clean(it.group("loc")) }
        return prefectureOnlyRE.search(window)?.group(0) ?: ""
    }

    private val dayMarkerRE = PyRegex("""^[\[\(（][^\]\)）]{1,12}[\]\)）]\s*""")
    private val endedPrefixRE = PyRegex("""^[\[【]?\s*終了\s*[\]】]?\s*""")

    data class TourEntry(val date: String, val dateText: String, val title: String, val venue: String, val ended: Boolean)

    fun extractTourDates(page: EnginePage): List<TourEntry> {
        val text = page.text
        val pageYear = dominantYear(text)
        val matches = Engine.DATE_RE.finditer(text).filter { normalizedISODate(it.group(0), pageYear) != null }
        val entries = ArrayList<TourEntry>()
        val seen = HashSet<Pair<String, String>>()
        val length = text.length
        for ((index, found) in matches.withIndex()) {
            val isoDate = normalizedISODate(found.group(0), pageYear)!!
            val boundary = if (index + 1 < matches.size) matches[index + 1].start else minOf(length, found.end + 80)
            var chunk = EngineText.clean(text.slice(found.end, boundary))
            chunk = dayMarkerRE.sub(chunk, "")
            val ended = endedPrefixRE.match(chunk) != null || chunk.startsWith("終了")
            chunk = endedPrefixRE.sub(chunk, "")
            val title = chunk.pyPrefix(60).pyStrip(" 　・-—:：")
            if (title.isEmpty()) continue
            if (!seen.add(isoDate to title)) continue
            entries.add(TourEntry(isoDate, EngineText.clean(found.group(0)), title, tourVenueFromWindow(chunk), ended))
        }
        return entries
    }

    // MARK: - Rules and prices

    private val noteSplitRE = PyRegex("""(?=※)|[。\n\r]+""")

    fun splitEventNotes(text: String): List<String> {
        val normalized = EngineText.clean(text)
        return noteSplitRE.split(normalized).map { it.pyStrip(" ・:：。") }.filter { it.isNotEmpty() }
    }

    private val urlNoteRE = PyRegex("""https?://\S+""")
    private val schemelessNoteRE = PyRegex("""(?<!:)//\S+""")
    private val trailingAgreeRE = PyRegex("""(?:^|\s)(?:同意|注意)$""")

    fun sanitizeTicketNote(raw: String): String {
        var value = urlNoteRE.sub(raw, " ")
        value = schemelessNoteRE.sub(value, " ")
        value = trailingAgreeRE.sub(value, " ")
        return EngineText.clean(value).pyStrip(" ・:：。")
    }

    fun extractTicketRuleItems(text: String, limit: Int = 6): List<String> {
        val hints = listOf("未就学", "入場", "有償譲渡", "転売", "車椅子", "身分証", "本人確認", "禁止", "注意", "同意")
        val items = ArrayList<String>()
        val seen = HashSet<String>()
        for (rawNote in splitEventNotes(text)) {
            val note = sanitizeTicketNote(rawNote)
            if (note.isEmpty() || note in listOf("同意", "注意", "禁止", "入場")) continue
            if (note.pyContains("重要なお知らせ") || note.pyContains("＞＞") || note.pyContains(">>") || note.pyContains("クッキー") ||
                note.pyLower.pyContains("cookie")
            ) {
                continue
            }
            if (items.isNotEmpty() && (note.startsWith("なお、") || note.startsWith("なお "))) {
                if (items.last().pyContains(note)) continue
                val merged = "${items.last()} $note"
                items[items.size - 1] = merged
                seen.add(merged)
                continue
            }
            if (items.any { it.pyContains(note) || note.pyContains(it) }) continue
            if (hints.any { note.pyContains(it) } && note !in seen) {
                items.add(note)
                seen.add(note)
            }
            if (items.size >= limit) break
        }
        return items
    }

    private val yenRE = PyRegex("""\d[\d,]*\s*円""")
    private val tierRE = PyRegex("""(?:チケット\s*)?(S席|A席|Yシート(?:（[^）]+）)?|U-25(?:（[^）]+）)?)[：:]""")
    private val tierCutRE = PyRegex("""(?=＊＝|※|チケット販売|Tickets|News|Tour|Cast)""")
    private val pricePatternRE = PyRegex("""(?:チケット\s*)?(?:S席|A席|Yシート|U-25)[^。※\n\r]{0,260}?\d[\d,]*\s*円[^。※\n\r]{0,260}""")
    private val priceLeadRE = PyRegex("""^.*?(?=(?:チケット|料金|S席|A席|Yシート|U-25))""")

    fun extractTicketPriceItems(text: String, limit: Int = 6): List<String> {
        val items = ArrayList<String>()
        val seen = HashSet<String>()
        val normalized = EngineText.clean(text)
        val tierMatches = tierRE.finditer(normalized)
        for ((index, found) in tierMatches.withIndex()) {
            val start = found.startOf(1)
            val end = if (index + 1 < tierMatches.size) tierMatches[index + 1].startOf(1) else normalized.length
            var note = normalized.slice(start, end)
            note = tierCutRE.split(note).first().pyStrip(" ・:：。＊*")
            if (note.isNotEmpty() && yenRE.search(note) != null && seen.add(note)) items.add(note)
            if (items.size >= limit) return items
        }
        if (items.isNotEmpty()) return items
        for (found in pricePatternRE.finditer(normalized)) {
            val note = found.group(0).pyStrip(" ・:：。")
            if (note.isNotEmpty() && seen.add(note)) items.add(note)
            if (items.size >= limit) return items
        }
        if (items.isNotEmpty()) return items
        for (rawNote in splitEventNotes(text)) {
            if (yenRE.search(rawNote) == null) continue
            val note = priceLeadRE.sub(rawNote, "").pyTrim()
            if (note.isNotEmpty() && seen.add(note)) items.add(note)
            if (items.size >= limit) break
        }
        return items
    }

    // MARK: - Status and normalization

    fun computeTicketStatus(ticket: EngineRound, today: SimpleDate? = null): String {
        val now = today ?: EngineClock.today
        val applicationStart = SimpleDate.parseISO(nonEmpty(ticket.applicationStartAt) ?: ticket.lotteryStart)
        val applicationEnd = SimpleDate.parseISO(nonEmpty(ticket.applicationEndAt) ?: ticket.lotteryEnd)
        val resultsDate = SimpleDate.parseISO(ticket.resultsDate)
        val paymentEnd = SimpleDate.parseISO(nonEmpty(ticket.paymentEndAt) ?: ticket.paymentDeadline)
        val generalSale = SimpleDate.parseISO(ticket.generalSaleDate)
        val tradeStart = SimpleDate.parseISO(ticket.tradeStartAt)
        val tradeEnd = SimpleDate.parseISO(ticket.tradeEndAt)

        val isTradeRound = ticket.roundType == "trade" || RoundNaming.inferRoundType(ticket.name) == "trade"
        if (isTradeRound) {
            if (tradeEnd != null && now > tradeEnd) return "closed"
            if (tradeEnd != null && now.daysUntil(tradeEnd) in 0..2 && (tradeStart == null || tradeStart <= now)) return "trade_closing_soon"
            if (tradeStart != null && now < tradeStart) return "upcoming"
            if (tradeStart != null && (tradeEnd == null || now <= tradeEnd)) return "trade_open"
            if (tradeEnd != null && now <= tradeEnd) return "trade_open"
        }
        if (resultsDate == now) return "results_today"
        if (paymentEnd != null && now.daysUntil(paymentEnd) in 0..1) return "payment_due"
        if (generalSale != null && now.daysUntil(generalSale) in 0..2) return "general_sale_soon"
        if (generalSale != null && now > generalSale) return "closed"
        if (applicationStart != null && applicationEnd != null && applicationStart <= now && now <= applicationEnd) {
            return if (now.daysUntil(applicationEnd) <= 2) "closing_soon" else "open"
        }
        if (applicationStart != null && now < applicationStart) return "upcoming"
        if (applicationEnd != null && now > applicationEnd) return "closed"
        return "unknown"
    }

    fun normalizeTicketRound(ticket: EngineRound, today: SimpleDate? = null): EngineRound {
        val platform = nonEmpty(ticket.platform) ?: nonEmpty(ticket.source) ?: EngineURL.sourceName(ticket.url)
        var applicationStart = nonEmpty(ticket.applicationStartAt) ?: nonEmpty(ticket.lotteryStart)
        var applicationEnd = nonEmpty(ticket.applicationEndAt) ?: nonEmpty(ticket.lotteryEnd)
        if (ticket.evidence.isNotEmpty() && (applicationStart == null || applicationEnd == null)) {
            val (evidenceStart, evidenceEnd) = extractRangeAfterLabel(ticket.evidence, advanceRangeLabels, dominantYear(ticket.evidence))
            applicationStart = applicationStart ?: evidenceStart
            applicationEnd = applicationEnd ?: evidenceEnd
        }
        if (ticket.name.pyContains("一般発売") || ticket.name.pyContains("一般前売")) {
            applicationStart = null
            applicationEnd = null
        }
        val normalized = ticket.copy()
        normalized.roundNumber = ticket.roundNumber ?: RoundNaming.parseRoundNumber(ticket.name)
        normalized.platform = platform
        normalized.applicationStartAt = applicationStart
        normalized.applicationEndAt = applicationEnd
        normalized.paymentEndAt = nonEmpty(ticket.paymentEndAt) ?: ticket.paymentDeadline
        normalized.confidence = if (ticket.confidence != 0) ticket.confidence else EngineURL.platformConfidence(platform)
        normalized.roundType = if (ticket.roundType != "unknown") ticket.roundType else RoundNaming.inferRoundType(ticket.name)
        normalized.membershipRequired = if (ticket.membershipRequired != "unknown") {
            ticket.membershipRequired
        } else {
            RoundNaming.inferMembershipRequired(ticket.name, ticket.evidence)
        }
        normalized.status = computeTicketStatus(normalized, today)
        return normalized
    }

    /** Python `a or b` for optional strings: empty counts as missing. */
    fun nonEmpty(value: String?): String? = if (value.isNullOrEmpty()) null else value

    fun ticketRoundLatestOrdinal(ticket: EngineRound): Int {
        val candidates = listOf(
            nonEmpty(ticket.applicationStartAt) ?: ticket.lotteryStart,
            nonEmpty(ticket.applicationEndAt) ?: ticket.lotteryEnd,
            ticket.resultsDate,
            ticket.generalSaleDate,
            nonEmpty(ticket.paymentEndAt) ?: ticket.paymentDeadline,
            ticket.tradeStartAt,
            ticket.tradeEndAt,
        )
        return candidates.mapNotNull { SimpleDate.parseISO(it) }.maxOfOrNull { it.ordinal } ?: 0
    }

    fun dedupeTicketRounds(rounds: List<EngineRound>, today: SimpleDate? = null): List<EngineRound> {
        val deduped = ArrayList<EngineRound>()
        val seen = HashSet<List<String?>>()
        for (ticket in rounds) {
            val normalized = normalizeTicketRound(ticket, today)
            val key = listOf(
                nonEmpty(normalized.platform) ?: normalized.source,
                normalized.url,
                RoundNaming.normalize(normalized.name),
                normalized.applicationStartAt,
                normalized.applicationEndAt,
                normalized.resultsDate,
                normalized.generalSaleDate,
                normalized.tradeStartAt,
                normalized.tradeEndAt,
            )
            if (seen.add(key)) deduped.add(normalized)
        }
        // sortedWith is stable, like Python's sort.
        return deduped.sortedWith { left, right ->
            val leftOrdinal = ticketRoundLatestOrdinal(left)
            val rightOrdinal = ticketRoundLatestOrdinal(right)
            if (leftOrdinal != rightOrdinal) return@sortedWith rightOrdinal.compareTo(leftOrdinal)
            val leftPlatform = nonEmpty(left.platform) ?: left.source
            val rightPlatform = nonEmpty(right.platform) ?: right.source
            if (leftPlatform != rightPlatform) return@sortedWith pyCompare(leftPlatform, rightPlatform)
            pyCompare(left.name, right.name)
        }
    }
}

/** `urllib.parse.quote` / `quote_plus` and friends. */
object PyQuote {
    private const val UNRESERVED = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789_.-~"

    fun quote(value: String, safe: String = "/"): String {
        val out = StringBuilder()
        for (byte in value.toByteArray(Charsets.UTF_8)) {
            val b = byte.toInt() and 0xFF
            val ch = b.toChar()
            if (b < 128 && (UNRESERVED.indexOf(ch) >= 0 || safe.indexOf(ch) >= 0)) out.append(ch)
            else out.append(String.format("%%%02X", b))
        }
        return out.toString()
    }

    fun quotePlus(value: String): String {
        if (!value.contains(" ")) return quote(value, safe = "")
        return quote(value, safe = " ").replace(" ", "+")
    }
}
