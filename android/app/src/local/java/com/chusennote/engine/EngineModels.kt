package com.chusennote.engine

// Port of chusennote/models.py: the engine's value types and constants.

object Engine {
    const val APP_VERSION = "0.1.0"
    const val USER_AGENT = "chusennote/$APP_VERSION (+https://github.com/otterlymavis/chusennote; ticket lottery monitor)"
    const val TIMEOUT_MILLIS = 20_000
    const val MAX_FETCH_RESPONSE_BYTES = 5 * 1024 * 1024
    const val MAX_KEYWORD_LENGTH = 200
    const val MAX_SOURCE_VALUE_LENGTH = 4096
    const val MAX_SOURCE_LABEL_LENGTH = 120
    const val MIN_KEYWORD_OVERLAP = 0.45
    const val WATCH_KIND_ARTIST = "artist"
    const val WATCH_KIND_EVENT = "event"
    val WATCH_KINDS = listOf(WATCH_KIND_ARTIST, WATCH_KIND_EVENT)

    val UPCOMING_STATUS_ORDER = mapOf(
        "closing_soon" to 0,
        "trade_closing_soon" to 1,
        "results_today" to 2,
        "payment_due" to 3,
        "general_sale_soon" to 4,
        "open" to 5,
        "trade_open" to 6,
        "upcoming" to 7,
        "unknown" to 8,
        "closed" to 9,
    )

    val DEFAULT_ALERT_PREFERENCES = listOf(
        "new_official_page",
        "new_ticket_link",
        "new_lottery_round",
        "ticket_field_changed",
        "lottery_opened",
        "lottery_closing_soon",
        "results_today",
        "payment_due_soon",
        "general_sale_soon",
        "trade_opened",
        "trade_closing_soon",
        "watch_failed",
    ).joinToString(",")

    /** Ordered like the Python dict, which `source_name_for_url` iterates. */
    val TICKET_DOMAINS: List<Pair<String, List<String>>> = listOf(
        "pia" to listOf("t.pia.jp", "ticket.pia.jp", "w.pia.jp"),
        "eplus" to listOf("eplus.jp"),
        "lawson" to listOf("l-tike.com"),
        "rakuten" to listOf("r-t.jp", "ticket.rakuten.co.jp"),
        "ticketboard" to listOf("ticketboard.jp", "tickebo.jp"),
        "cnplayguide" to listOf("cnplayguide.com"),
        "toho-navi" to listOf("toho-navi.com"),
        "e-get" to listOf("e-get.jp"),
        "tv-asahi-ticket" to listOf("ticket.tv-asahi.co.jp"),
    )
    val TICKET_PLATFORM_NAMES: Set<String> = TICKET_DOMAINS.map { it.first }.toSet()

    val SOCIAL_OR_NOISY_DOMAINS = listOf(
        "x.com", "twitter.com", "instagram.com", "facebook.com", "line.me", "youtube.com", "tiktok.com",
        "pornhub.com", "xvideos.com", "xnxx.com", "wikipedia.org",
        "music.apple.com", "open.spotify.com", "spotify.com", "fandom.com", "kprofiles.com", "bilibili.tv",
        "bilibili.com", "genius.com", "last.fm", "discogs.com", "imdb.com",
    )
    val OFFICIAL_HINTS = listOf("公式", "official", "オフィシャル", "公演", "ライブ", "ミュージカル")
    val OFFICIAL_HOST_HINTS = listOf(
        "tohostage.com", "umegei.com", "horipro-stage.jp", "horipro.co.jp", "stage.co.jp", "marv.jp", "tbs.co.jp",
        "parco-play.com",
    )
    val TICKET_LINK_HINTS = listOf(
        "ticket", "チケット", "券", "抽選", "先行", "受付", "申込", "発売", "pia", "eplus", "ローソン", "lawson", "l-tike",
        "rakuten", "ticketboard", "ticket board", "cnplayguide", "cnプレイガイド",
    )
    val ROUND_CONTEXT_HINTS = listOf(
        "受付期間", "申込期間", "申込み期間", "申込受付期間", "抽選申込期間", "抽選受付期間", "当落", "当選発表", "抽選結果", "結果発表",
        "入金", "支払", "支払い", "支払期限", "入金締切", "一般発売", "発売日", "発売開始",
    )
    val ROUND_LABEL_PATTERNS = listOf(
        """第?\s*([0-9０-９一二三四五六七八九十]+)\s*次\s*(?:抽選)?\s*先行""",
        """([0-9０-９]+)\s*次\s*プレ(?:オーダー|リクエスト)""",
        """(?:オフィシャル|公式|ファンクラブ|FC|ぴあ|e\+|ローソン)?\s*(?:抽選|先行|プレオーダー)""",
        """一般発売""",
        """(?:CN|Rakuten|Ticket\s*Board|楽天|チケットボード|CNプレイガイド)?\s*(?:抽選|先行|プレオーダー|プレリクエスト|先着先行)""",
        """先行先着販売""",
        """一般発売""",
    )
    const val DATE_TOKEN =
        """(?:20\d{2}[./-]\d{1,2}[./-]\d{1,2}|20\d{2}年\s*\d{1,2}月\s*\d{1,2}日|\d{1,2}[./-]\d{1,2}|\d{1,2}月\s*\d{1,2}日)"""
    val RANGE_RE = PyRegex(
        "(?P<start>$DATE_TOKEN)(?:(?!$DATE_TOKEN).){0,60}(?:[〜～~–—]|から)(?:(?!$DATE_TOKEN).){0,60}(?P<end>$DATE_TOKEN)",
    )
    val DATE_RE = PyRegex(DATE_TOKEN)

    val EMPTY_STATE_MARKERS = listOf("情報はありません", "情報がありません", "ただいま準備中", "準備中です", "coming soon")
    const val SEARCH_URL = "https://duckduckgo.com/html/"
    const val BING_SEARCH_URL = "https://www.bing.com/search"

    const val NOTIFY_SCOPE_ARTIST_ALL = "artist_all"
    const val NOTIFY_SCOPE_EVENT_ALL = "event_all"
    const val NOTIFY_SCOPE_EVENT_LOCATION = "event_location"
    const val NOTIFY_SCOPE_ROUND = "round"
    val NOTIFY_SCOPES = listOf(NOTIFY_SCOPE_ARTIST_ALL, NOTIFY_SCOPE_EVENT_ALL, NOTIFY_SCOPE_EVENT_LOCATION, NOTIFY_SCOPE_ROUND)
    val NOTIFY_CHANNELS = listOf("feed", "email", "push", "slack", "discord", "line")
    const val DEFAULT_NOTIFY_CHANNELS = "feed"
    val DEFAULT_LEAD_DAYS = listOf(7, 1, 0)
}

data class EngineSearchResult(val title: String, val url: String, val snippet: String = "")

data class EngineLink(val label: String, val url: String)

data class EnginePage(
    val url: String,
    val title: String,
    val text: String,
    val links: List<EngineLink>,
    val structuredData: List<JSONValue> = emptyList(),
    val discoveryLinks: List<EngineLink> = emptyList(),
)

data class EventInfo(
    var keyword: String,
    var officialPage: String?,
    var title: String?,
    var summary: String?,
    var eventDates: List<String>,
    var venues: List<String>,
    var ticketLinks: List<EngineLink>,
    var ticketRules: List<String> = emptyList(),
    var ticketPrices: List<String> = emptyList(),
    var organizers: List<String> = emptyList(),
    var lineup: List<String> = emptyList(),
)

/** Port of the Python `TicketRound` dataclass. */
data class EngineRound(
    var source: String,
    var url: String,
    var name: String,
    var lotteryStart: String? = null,
    var lotteryEnd: String? = null,
    var resultsDate: String? = null,
    var generalSaleDate: String? = null,
    var paymentDeadline: String? = null,
    var evidence: String = "",
    var roundNumber: Int? = null,
    var platform: String? = null,
    var applicationStartAt: String? = null,
    var applicationEndAt: String? = null,
    var paymentStartAt: String? = null,
    var paymentEndAt: String? = null,
    var tradeStartAt: String? = null,
    var tradeEndAt: String? = null,
    var confidence: Int = 50,
    var status: String = "unknown",
    var roundType: String = "unknown",
    var membershipRequired: String = "unknown",
)

data class AppBlocks(val generalInfo: EventInfo, val ticketInfo: List<EngineRound>)

// MARK: - Ordered JSON

/**
 * A parsed JSON value that keeps object key order, so dumping it again and
 * Python-style `str()` give the same text as the Python engine.
 */
sealed class JSONValue {
    object Null : JSONValue()
    data class Bool(val value: Boolean) : JSONValue()
    data class IntV(val value: Long) : JSONValue()
    data class DoubleV(val value: Double) : JSONValue()
    data class Str(val value: String) : JSONValue()
    data class Arr(val items: List<JSONValue>) : JSONValue()
    data class Obj(val pairs: List<Pair<String, JSONValue>>) : JSONValue()

    /** Python dicts keep the last duplicate key. */
    operator fun get(key: String): JSONValue? = (this as? Obj)?.pairs?.lastOrNull { it.first == key }?.second

    val objectPairs: List<Pair<String, JSONValue>>? get() = (this as? Obj)?.pairs
    val arrayValue: List<JSONValue>? get() = (this as? Arr)?.items
    val stringValue: String? get() = (this as? Str)?.value

    /** Python truthiness. */
    val isTruthy: Boolean
        get() = when (this) {
            Null -> false
            is Bool -> value
            is IntV -> value != 0L
            is DoubleV -> value != 0.0
            is Str -> value.isNotEmpty()
            is Arr -> items.isNotEmpty()
            is Obj -> pairs.isNotEmpty()
        }

    /** Python `str(value)` for a JSON-decoded value. */
    val pyStr: String get() = if (this is Str) value else pyRepr

    /** Python `repr(value)` for a JSON-decoded value. */
    val pyRepr: String
        get() = when (this) {
            Null -> "None"
            is Bool -> if (value) "True" else "False"
            is IntV -> value.toString()
            is DoubleV -> pyFloatRepr(value)
            is Str -> pyStringRepr(value)
            is Arr -> items.joinToString(", ", "[", "]") { it.pyRepr }
            is Obj -> dedupe(pairs).joinToString(", ", "{", "}") { "${pyStringRepr(it.first)}: ${it.second.pyRepr}" }
        }

    /** `json.dumps(value, ensure_ascii=False, separators=(",", ":"))`. */
    val compactDump: String
        get() = when (this) {
            Null -> "null"
            is Bool -> if (value) "true" else "false"
            is IntV -> value.toString()
            is DoubleV -> pyFloatRepr(value)
            is Str -> jsonQuote(value)
            is Arr -> items.joinToString(",", "[", "]") { it.compactDump }
            is Obj -> dedupe(pairs).joinToString(",", "{", "}") { jsonQuote(it.first) + ":" + it.second.compactDump }
        }

    companion object {
        private fun dedupe(pairs: List<Pair<String, JSONValue>>): List<Pair<String, JSONValue>> {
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

        fun pyFloatRepr(value: Double): String {
            if (value.isNaN()) return "NaN"
            if (value.isInfinite()) return if (value < 0) "-Infinity" else "Infinity"
            if (value == Math.rint(value) && Math.abs(value) < 1e16) return String.format(java.util.Locale.ROOT, "%.1f", value)
            return value.toString()
        }

        fun jsonQuote(value: String): String {
            val out = StringBuilder("\"")
            for (ch in value) {
                when (ch) {
                    '"' -> out.append("\\\"")
                    '\\' -> out.append("\\\\")
                    '\n' -> out.append("\\n")
                    '\r' -> out.append("\\r")
                    '\t' -> out.append("\\t")
                    '\b' -> out.append("\\b")
                    '\u000C' -> out.append("\\f")
                    else -> if (ch.code < 0x20) out.append(String.format("\\u%04x", ch.code)) else out.append(ch)
                }
            }
            return out.append('"').toString()
        }

        fun pyStringRepr(value: String): String {
            val useDouble = value.contains("'") && !value.contains("\"")
            val quote = if (useDouble) '"' else '\''
            val out = StringBuilder().append(quote)
            for (ch in value) {
                when {
                    ch == '\\' -> out.append("\\\\")
                    ch == '\n' -> out.append("\\n")
                    ch == '\r' -> out.append("\\r")
                    ch == '\t' -> out.append("\\t")
                    ch == quote -> out.append('\\').append(quote)
                    ch.code < 0x20 || ch.code == 0x7F -> out.append(String.format("\\x%02x", ch.code))
                    else -> out.append(ch)
                }
            }
            return out.append(quote).toString()
        }

        /** A small JSON parser that keeps object key order. */
        fun parse(text: String): JSONValue? = OrderedJSONParser(text).parseDocument()
    }
}

private class OrderedJSONParser(private val s: String) {
    private var i = 0
    private val current: Char? get() = if (i < s.length) s[i] else null

    fun parseDocument(): JSONValue? {
        skipWhitespace()
        val value = parseValue() ?: return null
        skipWhitespace()
        return if (i == s.length) value else null
    }

    private fun skipWhitespace() {
        while (true) {
            val c = current ?: return
            if (c == ' ' || c == '\n' || c == '\r' || c == '\t') i++ else return
        }
    }

    private fun parseValue(): JSONValue? = when (current) {
        null -> null
        '{' -> parseObject()
        '[' -> parseArray()
        '"' -> parseString()?.let { JSONValue.Str(it) }
        't' -> if (consume("true")) JSONValue.Bool(true) else null
        'f' -> if (consume("false")) JSONValue.Bool(false) else null
        'n' -> if (consume("null")) JSONValue.Null else null
        'N' -> if (consume("NaN")) JSONValue.DoubleV(Double.NaN) else null
        'I' -> if (consume("Infinity")) JSONValue.DoubleV(Double.POSITIVE_INFINITY) else null
        else -> parseNumber()
    }

    private fun consume(literal: String): Boolean {
        if (!s.startsWith(literal, i)) return false
        i += literal.length
        return true
    }

    private fun parseObject(): JSONValue? {
        i++
        val pairs = ArrayList<Pair<String, JSONValue>>()
        skipWhitespace()
        if (current == '}') { i++; return JSONValue.Obj(pairs) }
        while (true) {
            skipWhitespace()
            if (current != '"') return null
            val key = parseString() ?: return null
            skipWhitespace()
            if (current != ':') return null
            i++
            skipWhitespace()
            val value = parseValue() ?: return null
            pairs.add(key to value)
            skipWhitespace()
            when (current) {
                ',' -> i++
                '}' -> { i++; return JSONValue.Obj(pairs) }
                else -> return null
            }
        }
    }

    private fun parseArray(): JSONValue? {
        i++
        val items = ArrayList<JSONValue>()
        skipWhitespace()
        if (current == ']') { i++; return JSONValue.Arr(items) }
        while (true) {
            skipWhitespace()
            items.add(parseValue() ?: return null)
            skipWhitespace()
            when (current) {
                ',' -> i++
                ']' -> { i++; return JSONValue.Arr(items) }
                else -> return null
            }
        }
    }

    private fun parseString(): String? {
        i++
        val out = StringBuilder()
        while (i < s.length) {
            val c = s[i++]
            if (c == '"') return out.toString()
            if (c == '\\') {
                val e = current ?: return null
                i++
                when (e) {
                    '"' -> out.append('"')
                    '\\' -> out.append('\\')
                    '/' -> out.append('/')
                    'b' -> out.append('\b')
                    'f' -> out.append('\u000C')
                    'n' -> out.append('\n')
                    'r' -> out.append('\r')
                    't' -> out.append('\t')
                    'u' -> {
                        val high = parseHex4() ?: return null
                        if (high in 0xD800..0xDBFF && current == '\\' && i + 1 < s.length && s[i + 1] == 'u') {
                            val saved = i
                            i += 2
                            val low = parseHex4()
                            if (low != null && low in 0xDC00..0xDFFF) {
                                out.append(high.toChar()).append(low.toChar())
                                continue
                            }
                            i = saved
                        }
                        // Match the Swift port, which cannot keep lone surrogates.
                        out.append(if (high in 0xD800..0xDFFF) '�' else high.toChar())
                    }
                    else -> return null
                }
            } else {
                if (c.code < 0x20) return null
                out.append(c)
            }
        }
        return null
    }

    private fun parseHex4(): Int? {
        if (i + 4 > s.length) return null
        var value = 0
        repeat(4) {
            val digit = Character.digit(s[i], 16)
            if (digit < 0) return null
            value = value * 16 + digit
            i++
        }
        return value
    }

    private fun isDigit(c: Char?) = c != null && c in '0'..'9'

    private fun parseNumber(): JSONValue? {
        val start = i
        if (current == '-') i++
        if (current == 'I') return if (consume("Infinity")) JSONValue.DoubleV(Double.NEGATIVE_INFINITY) else null
        if (!isDigit(current)) return null
        if (current == '0') i++ else while (isDigit(current)) i++
        var isFloat = false
        if (current == '.') {
            val dot = i
            i++
            if (!isDigit(current)) { i = dot; return finish(start, isFloat) }
            isFloat = true
            while (isDigit(current)) i++
        }
        if (current == 'e' || current == 'E') {
            val mark = i
            i++
            if (current == '+' || current == '-') i++
            if (isDigit(current)) {
                isFloat = true
                while (isDigit(current)) i++
            } else {
                i = mark
            }
        }
        return finish(start, isFloat)
    }

    private fun finish(start: Int, isFloat: Boolean): JSONValue? {
        val text = s.substring(start, i)
        if (!isFloat) text.toLongOrNull()?.let { return JSONValue.IntV(it) }
        return text.toDoubleOrNull()?.let { JSONValue.DoubleV(it) }
    }
}
