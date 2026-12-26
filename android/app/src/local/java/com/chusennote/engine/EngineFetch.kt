package com.chusennote.engine

import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.Charset

// Port of the fetching half of chusennote/netio.py.

/** What the engine needs from the network; tests substitute canned pages. Calls block. */
interface EngineNetwork {
    /** GET `url` (plus urlencoded `params`) and decode the body as text. */
    fun requestHTML(url: String, params: List<Pair<String, String>> = emptyList()): String

    /** GET, or POST when `jsonBody` is given, and parse the JSON reply. */
    fun requestJSON(url: String, headers: Map<String, String>, jsonBody: JSONValue?): JSONValue

    fun fetchPage(url: String): EnginePage = EngineHTML.parsePage(url, requestHTML(url))
}

/**
 * HttpURLConnection-backed fetching with the server's safety rules: only
 * public, credential-free HTTP(S) targets (checked again on every redirect
 * hop), API keys never forwarded to another origin, and a 5 MB response cap.
 */
class HttpEngineNetwork : EngineNetwork {
    override fun requestHTML(url: String, params: List<Pair<String, String>>): String {
        var target = url
        if (params.isNotEmpty()) {
            val separator = if (PyURL.parseOrEmpty(url).query.isEmpty()) "?" else "&"
            target = url + separator + PyQuote.urlencode(params)
        }
        val headers = mapOf("User-Agent" to Engine.USER_AGENT, "Accept-Language" to "ja,en;q=0.8")
        val (body, contentType) = perform(target, "GET", headers, null)
        return decode(body, contentType, sniffMeta = true)
    }

    override fun requestJSON(url: String, headers: Map<String, String>, jsonBody: JSONValue?): JSONValue {
        val all = LinkedHashMap<String, String>()
        all["User-Agent"] = Engine.USER_AGENT
        all["Accept"] = "application/json"
        all.putAll(headers)
        if (jsonBody != null && all.keys.none { it.equals("Content-Type", ignoreCase = true) }) {
            all["Content-Type"] = "application/json"
        }
        val payload = jsonBody?.compactDump?.toByteArray(Charsets.UTF_8)
        val (body, contentType) = perform(url, if (payload != null) "POST" else "GET", all, payload)
        return JSONValue.parse(decode(body, contentType, sniffMeta = false))
            ?: throw EngineError("Response from ${PyURL.parseOrEmpty(url).netloc} was not JSON")
    }

    private fun perform(url: String, method: String, headers: Map<String, String>, payload: ByteArray?): Pair<ByteArray, String?> {
        var current = url
        var currentMethod = method
        var currentPayload = payload
        var currentHeaders = headers
        val credentialed = headers.keys.any { it.lowercase() in CREDENTIAL_HEADERS }
        val originalOrigin = origin(url)
        repeat(MAX_REDIRECTS + 1) {
            if (!EngineURL.isPublicFetch(current)) throw EngineError("Fetch target must be a credential-free public HTTP(S) URL")
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            val connection = URL(encodeNonASCII(current)).openConnection() as HttpURLConnection
            try {
                connection.instanceFollowRedirects = false
                connection.useCaches = false
                connection.connectTimeout = Engine.TIMEOUT_MILLIS
                connection.readTimeout = Engine.TIMEOUT_MILLIS
                connection.requestMethod = currentMethod
                for ((name, value) in currentHeaders) connection.setRequestProperty(name, value)
                if (currentPayload != null) {
                    connection.doOutput = true
                    connection.outputStream.use { it.write(currentPayload) }
                }
                val status = connection.responseCode
                if (status in 300..399 && status != 304) {
                    val location = connection.getHeaderField("Location") ?: throw EngineError("HTTP $status without a Location")
                    val next = PyURL.join(current, location)
                    if (!EngineURL.isPublicFetch(next)) throw EngineError("Fetch response URL is not a public HTTP(S) URL")
                    // Never carry an API key to a different origin.
                    if (credentialed && origin(next) != originalOrigin) throw EngineError("Redirect to another origin refused")
                    if (status == 303 || ((status == 301 || status == 302) && currentMethod == "POST")) {
                        currentMethod = "GET"
                        currentPayload = null
                        currentHeaders = currentHeaders.filterKeys { !it.equals("Content-Type", ignoreCase = true) }
                    }
                    current = next
                    return@repeat
                }
                if (status !in 200..299) throw EngineError("HTTP $status from ${PyURL.parseOrEmpty(current).hostname ?: "server"}")
                if (connection.contentLengthLong > Engine.MAX_FETCH_RESPONSE_BYTES) {
                    throw EngineError("Fetch response exceeds ${Engine.MAX_FETCH_RESPONSE_BYTES} bytes")
                }
                val body = ByteArrayOutputStream()
                connection.inputStream.use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        body.write(buffer, 0, read)
                        if (body.size() > Engine.MAX_FETCH_RESPONSE_BYTES) {
                            throw EngineError("Fetch response exceeds ${Engine.MAX_FETCH_RESPONSE_BYTES} bytes")
                        }
                    }
                }
                return body.toByteArray() to connection.contentType
            } finally {
                connection.disconnect()
            }
        }
        throw EngineError("Too many redirects")
    }

    companion object {
        private const val MAX_REDIRECTS = 10
        private val CREDENTIAL_HEADERS = setOf("authorization", "ocp-apim-subscription-key", "x-subscription-token")
        private val contentTypeCharset = PyRegex("""charset\s*=\s*["']?([^"';\s]+)""", ignoreCase = true)
        private val metaCharsetRE = PyRegex("""<meta[^>]+charset\s*=\s*["']?\s*([A-Za-z0-9_\-:.]+)""", ignoreCase = true)

        private fun origin(url: String): String {
            val parsed = PyURL.parseOrEmpty(url)
            val scheme = parsed.scheme.lowercase()
            val port = try { parsed.port() } catch (_: EngineError) { null } ?: if (scheme == "https") 443 else if (scheme == "http") 80 else -1
            return "$scheme://${parsed.hostname ?: ""}:$port"
        }

        /**
         * Decodes with the charset from Content-Type, else (unlike the Python
         * engine, which assumes UTF-8) a `<meta charset>` near the top, so
         * Shift_JIS and EUC-JP pages read correctly. Invalid bytes are replaced.
         */
        fun decode(body: ByteArray, contentType: String?, sniffMeta: Boolean = true): String {
            var charset = contentType?.let { contentTypeCharset.search(it)?.group(1) }
            if (charset == null && sniffMeta) {
                val head = String(body, 0, minOf(body.size, 4096), Charsets.UTF_8)
                charset = metaCharsetRE.search(head)?.group(1)
            }
            val resolved = charset?.let { charsetFor(it) }
            return String(body, resolved ?: Charsets.UTF_8)
        }

        fun charsetFor(name: String): Charset? {
            val normalized = name.trim('"', '\'', ' ').lowercase()
            val candidates = when (normalized) {
                "utf-8", "utf8" -> listOf("UTF-8")
                // Windows-31J is the superset Japanese sites actually serve as Shift_JIS.
                "shift_jis", "shift-jis", "sjis", "x-sjis", "ms_kanji", "csshiftjis", "windows-31j", "cp932", "ms932" ->
                    listOf("windows-31j", "Shift_JIS")
                "euc-jp", "eucjp", "x-euc-jp" -> listOf("EUC-JP")
                "iso-2022-jp", "csiso2022jp" -> listOf("ISO-2022-JP")
                else -> listOf(normalized)
            }
            for (candidate in candidates) {
                try {
                    return Charset.forName(candidate)
                } catch (_: Exception) {
                }
            }
            return null
        }

        /** Percent-encodes raw non-ASCII and spaces, which URL would otherwise send as-is. */
        fun encodeNonASCII(url: String): String {
            if (url.all { it.code in 0x21..0x7E }) return url
            val out = StringBuilder()
            for (point in url.codePoints().toArray()) {
                if (point in 0x21..0x7E) out.append(point.toChar())
                else for (byte in String(Character.toChars(point)).toByteArray(Charsets.UTF_8)) out.append(String.format("%%%02X", byte.toInt() and 0xFF))
            }
            return out.toString()
        }
    }
}
