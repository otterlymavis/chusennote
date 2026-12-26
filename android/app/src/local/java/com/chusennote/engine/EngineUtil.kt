package com.chusennote.engine

import java.net.InetAddress
import java.security.MessageDigest
import java.util.Calendar
import java.util.TimeZone

// Port of chusennote/util.py plus the urllib.parse behaviour it relies on.

class EngineError(message: String) : Exception(message)

object EngineText {
    private val whitespaceRun = PyRegex("""[\s\x{1C}-\x{1F}\x{85}]+""")

    /** `re.sub(r"\s+", " ", value).strip()` */
    fun clean(value: String): String = whitespaceRun.sub(value, " ").pyTrim()

    fun validatedKeyword(value: String): String {
        val keyword = clean(value)
        if (keyword.isEmpty()) throw EngineError("keyword is required")
        if (keyword.pyLen > Engine.MAX_KEYWORD_LENGTH) {
            throw EngineError("keyword must be ${Engine.MAX_KEYWORD_LENGTH} characters or fewer")
        }
        return keyword
    }

    /** `hashlib.sha256(value.encode()).hexdigest()[:24]` */
    fun stableHash(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { String.format("%02x", it) }.substring(0, 24)
    }
}

/** Python's `urllib.parse.urlsplit`/`urlparse` result (3.9 semantics). */
data class PyURL(
    var scheme: String,
    var netloc: String,
    var path: String,
    var params: String,
    var query: String,
    var fragment: String,
) {
    fun unparse(): String {
        var url = path
        if (params.isNotEmpty()) url = "$url;$params"
        return unsplit(scheme, netloc, url, query, fragment)
    }

    private val hostInfo: Pair<String, String?>
        get() {
            val at = netloc.lastIndexOf('@')
            val hostinfo = if (at >= 0) netloc.substring(at + 1) else netloc
            val open = hostinfo.indexOf('[')
            if (open >= 0) {
                val bracketed = hostinfo.substring(open + 1)
                val close = bracketed.indexOf(']')
                val host = if (close >= 0) bracketed.substring(0, close) else bracketed
                val rest = if (close >= 0) bracketed.substring(close + 1) else ""
                val colon = rest.indexOf(':')
                val port = if (colon >= 0) rest.substring(colon + 1) else ""
                return host to port.ifEmpty { null }
            }
            val colon = hostinfo.indexOf(':')
            if (colon >= 0) {
                val port = hostinfo.substring(colon + 1)
                return hostinfo.substring(0, colon) to port.ifEmpty { null }
            }
            return hostinfo to null
        }

    /** `.hostname`: lowercased, without port or brackets; null when empty. */
    val hostname: String?
        get() {
            val host = hostInfo.first
            if (host.isEmpty()) return null
            val percent = host.indexOf('%')
            if (percent >= 0) return host.substring(0, percent).pyLower + "%" + host.substring(percent + 1)
            return host.pyLower
        }

    /** `.port`, throwing like Python for malformed or out-of-range ports. */
    fun port(): Int? {
        val raw = hostInfo.second ?: return null
        val trimmed = raw.trim(' ', '\t')
        val value = (if (trimmed.startsWith("+")) trimmed.substring(1) else trimmed).let { digits ->
            if (digits.isNotEmpty() && digits.all { it in '0'..'9' }) digits.toLongOrNull() else null
        } ?: throw EngineError("Port could not be cast to integer value")
        if (value !in 0..65535) throw EngineError("Port out of range 0-65535")
        return value.toInt()
    }

    val hasUserInfo: Boolean get() = netloc.contains("@")

    companion object {
        private const val SCHEME_CHARS = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789+-."
        val USES_RELATIVE = setOf(
            "", "ftp", "http", "gopher", "nntp", "imap", "wais", "file", "https", "shttp", "mms", "prospero", "rtsp",
            "rtspu", "sftp", "svn", "svn+ssh", "ws", "wss",
        )
        val USES_NETLOC = setOf(
            "", "ftp", "http", "gopher", "nntp", "telnet", "imap", "wais", "file", "mms", "https", "shttp", "snews",
            "prospero", "rtsp", "rtspu", "rsync", "svn", "svn+ssh", "sftp", "nfs", "git", "git+ssh", "ws", "wss",
        )
        val USES_PARAMS = setOf(
            "", "ftp", "hdl", "prospero", "http", "imap", "https", "shttp", "rtsp", "rtspu", "sip", "sips", "mms", "sftp",
            "tel",
        )

        /** `urlsplit` (params stay inside `path`). */
        fun split(raw: String, defaultScheme: String = ""): PyURL {
            var url = raw.replace("\t", "").replace("\r", "").replace("\n", "")
            var scheme = defaultScheme
            var netloc = ""
            var query = ""
            var fragment = ""
            val colon = url.pyFind(":")
            if (colon > 0) {
                val candidate = url.slice(0, colon)
                if (candidate.all { SCHEME_CHARS.indexOf(it) >= 0 }) {
                    scheme = candidate.lowercase()
                    url = url.slice(colon + 1)
                }
            }
            if (url.startsWith("//")) {
                var delimiter = url.length
                for (character in listOf("/", "?", "#")) {
                    val position = url.pyFind(character, 2)
                    if (position >= 0) delimiter = minOf(delimiter, position)
                }
                netloc = url.slice(2, delimiter)
                url = url.slice(delimiter)
                if ((netloc.contains("[") && !netloc.contains("]")) || (netloc.contains("]") && !netloc.contains("["))) {
                    throw EngineError("Invalid IPv6 URL")
                }
            }
            val hash = url.indexOf('#')
            if (hash >= 0) {
                fragment = url.substring(hash + 1)
                url = url.substring(0, hash)
            }
            val mark = url.indexOf('?')
            if (mark >= 0) {
                query = url.substring(mark + 1)
                url = url.substring(0, mark)
            }
            return PyURL(scheme, netloc, url, "", query, fragment)
        }

        /** `urlparse`: like `split`, then params split off the last path segment. */
        fun parse(raw: String, defaultScheme: String = ""): PyURL {
            val result = split(raw, defaultScheme)
            if (result.scheme in USES_PARAMS && result.path.contains(";")) {
                val path = result.path
                val index = if (path.contains("/")) path.pyFind(";", path.lastIndexOf('/')) else path.pyFind(";")
                if (index >= 0) {
                    result.params = path.slice(index + 1)
                    result.path = path.slice(0, index)
                }
            }
            return result
        }

        fun parseOrNull(raw: String): PyURL? = try { parse(raw) } catch (_: EngineError) { null }

        /** Lenient parse used where Python calls `urlparse` without guarding. */
        fun parseOrEmpty(raw: String): PyURL = parseOrNull(raw) ?: PyURL("", "", raw, "", "", "")

        fun unsplit(scheme: String, netloc: String, path: String, query: String, fragment: String): String {
            var url = path
            if (netloc.isNotEmpty() || (scheme.isNotEmpty() && scheme in USES_NETLOC && !url.startsWith("//"))) {
                if (url.isNotEmpty() && !url.startsWith("/")) url = "/$url"
                url = "//$netloc$url"
            }
            if (scheme.isNotEmpty()) url = "$scheme:$url"
            if (query.isNotEmpty()) url += "?$query"
            if (fragment.isNotEmpty()) url += "#$fragment"
            return url
        }

        /** `urljoin(base, url)`. */
        fun join(base: String, url: String): String {
            if (base.isEmpty()) return url
            if (url.isEmpty()) return base
            val b = parseOrNull(base) ?: return url
            val u = try { parse(url, b.scheme) } catch (_: EngineError) { return url }
            if (u.scheme != b.scheme || u.scheme !in USES_RELATIVE) return url
            if (u.scheme in USES_NETLOC) {
                if (u.netloc.isNotEmpty()) return u.unparse()
                u.netloc = b.netloc
            }
            if (u.path.isEmpty() && u.params.isEmpty()) {
                u.path = b.path
                u.params = b.params
                if (u.query.isEmpty()) u.query = b.query
                return u.unparse()
            }
            val baseParts = b.path.split("/").toMutableList()
            if (baseParts.last() != "") baseParts.removeAt(baseParts.size - 1)
            var segments: List<String>
            if (u.path.startsWith("/")) {
                segments = u.path.split("/")
            } else {
                segments = baseParts + u.path.split("/")
                if (segments.size > 2) {
                    val middle = segments.subList(1, segments.size - 1).filter { it.isNotEmpty() }
                    segments = listOf(segments[0]) + middle + listOf(segments[segments.size - 1])
                }
            }
            val resolved = ArrayList<String>()
            for (segment in segments) {
                when (segment) {
                    ".." -> if (resolved.isNotEmpty()) resolved.removeAt(resolved.size - 1)
                    "." -> {}
                    else -> resolved.add(segment)
                }
            }
            val last = segments.lastOrNull()
            if (last == "." || last == "..") resolved.add("")
            val joinedPath = resolved.joinToString("/")
            u.path = joinedPath.ifEmpty { "/" }
            return u.unparse()
        }
    }
}

object EngineURL {
    fun absolute(base: String, href: String): String = PyURL.join(base, href)

    /** `urlparse(url).netloc.lower().removeprefix("www.")` */
    fun hostname(url: String): String = PyURL.parseOrEmpty(url).netloc.pyLower.removingPrefix("www.")

    fun isNoisy(url: String?): Boolean {
        val host = hostname(url ?: "")
        return Engine.SOCIAL_OR_NOISY_DOMAINS.any { host.pyContains(it) }
    }

    fun isTicket(url: String): Boolean {
        val host = hostname(url)
        return Engine.TICKET_DOMAINS.any { (_, domains) -> domains.any { host.pyContains(it) } }
    }

    fun isActionableTicketLink(url: String, label: String = ""): Boolean {
        if (isNoisy(url) || isGenericTicketInfo(url)) return false
        val parsed = PyURL.parseOrEmpty(url)
        val host = parsed.netloc.pyLower.removingPrefix("www.")
        val path = parsed.path.pyLower
        val fragment = parsed.fragment.pyLower
        val haystack = "$label $url".pyLower
        if (haystack.pyContains("hoken") || haystack.pyContains("insurance")) return false
        if (host in Engine.OFFICIAL_HOST_HINTS &&
            (fragment in listOf("schedule", "ticket", "tickets") || path.pyContains("/stage/"))
        ) {
            return false
        }
        return isTicket(url)
    }

    fun isPortalSearch(url: String): Boolean {
        val parsed = PyURL.parseOrEmpty(url)
        val host = parsed.netloc.pyLower.removingPrefix("www.")
        val path = parsed.path.pyLower
        return (host == "t.pia.jp" && path.endsWith("/search_all.do")) ||
            (host == "eplus.jp" && path.startsWith("/sf/search")) ||
            (host == "l-tike.com" && path.startsWith("/search/"))
    }

    fun isShikiStageSchedule(url: String): Boolean {
        val parsed = PyURL.parseOrEmpty(url)
        return parsed.netloc.pyLower.removingPrefix("www.") == "shiki.jp" && parsed.path == "/stage_schedule/"
    }

    fun isGenericTicketInfo(url: String): Boolean {
        val parsed = PyURL.parseOrEmpty(url)
        val host = parsed.netloc.pyLower.removingPrefix("www.")
        val path = parsed.path.pyRStrip("/")
        return host == "shiki.jp" &&
            (path in listOf("/tickets", "/tickets_guide", "/door", "/special/info/warning") || path.startsWith("/tickets_guide/"))
    }

    fun sourceName(url: String): String {
        val host = hostname(url)
        for ((name, domains) in Engine.TICKET_DOMAINS) {
            if (domains.any { host.pyContains(it) }) return name
        }
        return host.ifEmpty { "unknown" }
    }

    fun provenance(url: String, label: String = ""): String {
        val platform = sourceName(url)
        val haystack = "$label $url".pyLower
        if (platform in Engine.TICKET_PLATFORM_NAMES) return "ticket_primary"
        if (Engine.OFFICIAL_HINTS.any { haystack.pyContains(it.pyLower) }) return "official"
        if (platform == "unknown") return "low_confidence"
        return "manual_public"
    }

    fun isWeb(url: String?): Boolean {
        val parsed = PyURL.parseOrNull(url ?: "") ?: return false
        return parsed.scheme in listOf("http", "https") && parsed.netloc.isNotEmpty()
    }

    /** `is_public_fetch_url`: http(s), no credentials, not localhost or a non-global IP literal. */
    fun isPublicFetch(url: String?): Boolean {
        val parsed = PyURL.parseOrNull(url ?: "") ?: return false
        val host = (parsed.hostname ?: "").pyRStrip(".")
        try { parsed.port() } catch (_: EngineError) { return false }
        if (parsed.scheme !in listOf("http", "https") || host.isEmpty()) return false
        if (parsed.hasUserInfo) return false
        if (host == "localhost" || host.endsWith(".localhost")) return false
        IPAddressPolicy.isGlobal(host)?.let { return it }
        return true
    }

    fun platformConfidence(platform: String): Int = when {
        platform in Engine.TICKET_PLATFORM_NAMES -> 90
        platform == "official" || platform == "manual" -> 70
        else -> 50
    }
}

/** `ipaddress.ip_address(host).is_global` (Python 3.9); null when `host` is not an IP literal. */
object IPAddressPolicy {
    private val v4Private = listOf(
        "0.0.0.0" to 8, "10.0.0.0" to 8, "127.0.0.0" to 8, "169.254.0.0" to 16, "172.16.0.0" to 12,
        "192.0.0.0" to 29, "192.0.0.170" to 31, "192.0.2.0" to 24, "192.168.0.0" to 16, "198.18.0.0" to 15,
        "198.51.100.0" to 24, "203.0.113.0" to 24, "240.0.0.0" to 4, "255.255.255.255" to 32,
    )
    private val v6Private = listOf(
        "::1" to 128, "::" to 128, "::ffff:0:0" to 96, "100::" to 64, "2001::" to 23, "2001:2::" to 48,
        "2001:db8::" to 32, "2001:10::" to 28, "fc00::" to 7, "fe80::" to 10,
    )

    fun isGlobal(host: String): Boolean? {
        ipv4(host)?.let { octets ->
            if (prefixMatches(octets, ipv4("100.64.0.0")!!, 10)) return false
            return v4Private.none { (network, prefix) -> prefixMatches(octets, ipv4(network)!!, prefix) }
        }
        ipv6(host)?.let { bytes ->
            return v6Private.none { (network, prefix) -> prefixMatches(bytes, ipv6(network)!!, prefix) }
        }
        return null
    }

    /** Strict dotted-quad like Python 3.9.5+: four decimal octets, no leading zeros. */
    fun ipv4(host: String): ByteArray? {
        val parts = host.split(".")
        if (parts.size != 4) return null
        val out = ByteArray(4)
        for ((index, part) in parts.withIndex()) {
            if (part.isEmpty() || part.length > 3 || !part.all { it in '0'..'9' }) return null
            if (part.length > 1 && part.startsWith("0")) return null
            val value = part.toInt()
            if (value > 255) return null
            out[index] = value.toByte()
        }
        return out
    }

    fun ipv6(host: String): ByteArray? {
        if (!host.contains(":")) return null
        // Only hex digits, colons, dots (embedded IPv4) and a zone are valid;
        // checking first keeps InetAddress from ever doing a DNS lookup.
        val address = host.substringBefore('%')
        if (address.isEmpty() || !address.all { it.isDigit() && it.code < 128 || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }) {
            return null
        }
        return try {
            val bytes = InetAddress.getByName(address).address
            when (bytes.size) {
                16 -> bytes
                // Java folds "::ffff:a.b.c.d" to IPv4; rebuild the mapped form.
                4 -> ByteArray(16).also { mapped ->
                    mapped[10] = 0xFF.toByte()
                    mapped[11] = 0xFF.toByte()
                    System.arraycopy(bytes, 0, mapped, 12, 4)
                }
                else -> null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun prefixMatches(a: ByteArray, b: ByteArray, prefix: Int): Boolean {
        var remaining = prefix
        for (index in a.indices) {
            if (remaining <= 0) break
            val bits = minOf(8, remaining)
            val mask = (0xFF shl (8 - bits)) and 0xFF
            if ((a[index].toInt() and mask) != (b[index].toInt() and mask)) return false
            remaining -= bits
        }
        return true
    }
}

object RoundNaming {
    fun inferRoundType(name: String): String {
        val text = name.pyLower
        if (text.pyContains("fc") || text.pyContains("ファンクラブ")) return "fc"
        if (name.pyContains("一般発売")) return "general"
        if (name.pyContains("トレード") || name.pyContains("リセール")) return "trade"
        if (name.pyContains("公式") || name.pyContains("オフィシャル")) return "official"
        if (listOf("pia", "ぴあ", "e+", "ローソン", "lawson").any { text.pyContains(it) }) return "platform"
        if (listOf("抽選", "先行", "プレオーダー").any { name.pyContains(it) }) return "platform"
        return "unknown"
    }

    fun inferMembershipRequired(name: String, evidence: String = ""): String {
        val text = "$name $evidence".pyLower
        if (text.pyContains("fc") || text.pyContains("ファンクラブ") || text.pyContains("会員")) return "yes"
        if (name.pyContains("一般発売")) return "no"
        return "unknown"
    }

    fun normalize(name: String): String = EngineText.clean(name).pyLower

    private val numerals = mapOf(
        '一' to 1, '二' to 2, '三' to 3, '四' to 4, '五' to 5, '六' to 6, '七' to 7, '八' to 8, '九' to 9, '十' to 10,
    )
    private val roundNumberRE = PyRegex("""([0-9０-９一二三四五六七八九十]+)\s*次""")

    fun parseRoundNumber(value: String): Int? {
        val found = roundNumberRE.search(value) ?: return null
        val raw = found.group(1).map { character ->
            if (character !in numerals && Character.isDigit(character)) Character.forDigit(Character.digit(character, 10), 10) else character
        }.joinToString("")
        raw.pyInt?.let { return it }
        val chars = raw.toList()
        if (raw == "十") return 10
        if (chars.size == 2 && chars[0] == '十') return 10 + (numerals[chars[1]] ?: 0)
        if (chars.size == 2 && chars[1] == '十') return (numerals[chars[0]] ?: 0) * 10
        if (chars.contains('十') && chars.size == 3) return (numerals[chars[0]] ?: 0) * 10 + (numerals[chars[2]] ?: 0)
        return if (chars.size == 1) numerals[chars[0]] else null
    }
}

/** A calendar date without time or zone, like Python's `datetime.date`. */
data class SimpleDate(val year: Int, val month: Int, val day: Int) : Comparable<SimpleDate> {

    /** Python `date.toordinal()` (0001-01-01 is day 1). */
    val ordinal: Int
        get() {
            val y = year - 1
            var days = y * 365 + y / 4 - y / 100 + y / 400
            for (m in 1 until month) days += daysIn(m, year)
            return days + day
        }

    fun adding(days: Int): SimpleDate = fromOrdinal(ordinal + days)

    fun daysUntil(other: SimpleDate): Int = other.ordinal - ordinal

    val iso: String get() = String.format(java.util.Locale.ROOT, "%04d-%02d-%02d", year, month, day)

    override fun toString(): String = iso

    override fun compareTo(other: SimpleDate): Int = ordinal.compareTo(other.ordinal)

    companion object {
        /** null for impossible dates, like Python raising ValueError. */
        fun of(year: Int, month: Int, day: Int): SimpleDate? {
            if (year !in 1..9999 || month !in 1..12 || day !in 1..daysIn(month, year)) return null
            return SimpleDate(year, month, day)
        }

        fun isLeap(year: Int): Boolean = year % 4 == 0 && (year % 100 != 0 || year % 400 == 0)

        fun daysIn(month: Int, year: Int): Int = when (month) {
            2 -> if (isLeap(year)) 29 else 28
            4, 6, 9, 11 -> 30
            else -> 31
        }

        fun fromOrdinal(ordinal: Int): SimpleDate {
            var remaining = ordinal
            var year = 1
            val cycles = (remaining - 1) / 146_097
            year += cycles * 400
            remaining -= cycles * 146_097
            while (true) {
                val length = if (isLeap(year)) 366 else 365
                if (remaining <= length) break
                remaining -= length
                year += 1
            }
            var month = 1
            while (remaining > daysIn(month, year)) {
                remaining -= daysIn(month, year)
                month += 1
            }
            return SimpleDate(year, month, remaining)
        }

        /** `date.fromisoformat(value[:10])` (strict YYYY-MM-DD, as in Python 3.9). */
        fun parseISO(value: String?): SimpleDate? {
            if (value.isNullOrEmpty()) return null
            val head = value.slice(0, 10)
            val parts = head.split("-")
            if (head.length != 10 || parts.size != 3 || parts[0].length != 4 || parts[1].length != 2 || parts[2].length != 2) return null
            if (!parts.all { part -> part.all { it in '0'..'9' } }) return null
            return of(parts[0].toInt(), parts[1].toInt(), parts[2].toInt())
        }
    }
}

/** The engine's notion of "today"; tests pin it to the day goldens were recorded. */
object EngineClock {
    @Volatile
    var override: SimpleDate? = null

    val today: SimpleDate
        get() {
            override?.let { return it }
            val calendar = Calendar.getInstance()
            return SimpleDate(calendar.get(Calendar.YEAR), calendar.get(Calendar.MONTH) + 1, calendar.get(Calendar.DAY_OF_MONTH))
        }

    /** Today in Japan (no daylight saving), for days that ticket sites state in Japan time. */
    val todayInJapan: SimpleDate
        get() {
            override?.let { return it }
            val calendar = Calendar.getInstance(TimeZone.getTimeZone("GMT+09:00"))
            return SimpleDate(calendar.get(Calendar.YEAR), calendar.get(Calendar.MONTH) + 1, calendar.get(Calendar.DAY_OF_MONTH))
        }

    /** UTC timestamp like Python `utc_now_iso()`. */
    fun nowISO(): String {
        val format = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", java.util.Locale.ROOT)
        format.timeZone = TimeZone.getTimeZone("UTC")
        return format.format(java.util.Date()) + "+00:00"
    }
}
