package com.chusennote.engine

// Port of chusennote/search.py: search backends and official-page ranking.

/**
 * A managed search API the user can configure in Settings. Without one,
 * search scrapes DuckDuckGo/Bing HTML, which those sites may throttle.
 */
data class SearchAPIConfig(val provider: String, val apiKey: String) {
    val isUsable: Boolean get() = provider.pyLower.pyTrim() in PROVIDERS && apiKey.pyTrim().isNotEmpty()

    companion object {
        val PROVIDERS = listOf("tavily", "brave", "bing", "serpapi")
    }
}

object EngineSearch {
    fun searchQuery(keyword: String): String = "$keyword 公式 チケット 抽選 先行"

    fun searchAPI(keyword: String, limit: Int = 8, config: SearchAPIConfig?, network: EngineNetwork): List<EngineSearchResult> {
        if (config == null || !config.isUsable) return emptyList()
        val provider = config.provider.pyTrim().pyLower
        val apiKey = config.apiKey.pyTrim()
        val query = searchQuery(keyword)
        return try {
            when (provider) {
                "tavily" -> {
                    val body = JSONValue.Obj(
                        listOf(
                            "query" to JSONValue.Str(query),
                            "search_depth" to JSONValue.Str("basic"),
                            "max_results" to JSONValue.IntV(limit.toLong()),
                            "include_answer" to JSONValue.Bool(false),
                            "include_raw_content" to JSONValue.Bool(false),
                            "include_images" to JSONValue.Bool(false),
                            "country" to JSONValue.Str("japan"),
                        ),
                    )
                    val data = network.requestJSON("https://api.tavily.com/search", mapOf("Authorization" to "Bearer $apiKey"), body)
                    parseAPIResults(data["results"], "title", "url", "content", limit)
                }
                "brave" -> {
                    val url = "https://api.search.brave.com/res/v1/web/search?" + PyQuote.urlencode(
                        listOf("q" to query, "count" to limit.toString(), "search_lang" to "jp", "country" to "jp"),
                    )
                    val data = network.requestJSON(url, mapOf("X-Subscription-Token" to apiKey), null)
                    parseAPIResults(data["web"]?.get("results"), "title", "url", "description", limit)
                }
                "bing" -> {
                    val url = "https://api.bing.microsoft.com/v7.0/search?" + PyQuote.urlencode(
                        listOf("q" to query, "count" to limit.toString(), "mkt" to "ja-JP"),
                    )
                    val data = network.requestJSON(url, mapOf("Ocp-Apim-Subscription-Key" to apiKey), null)
                    parseAPIResults(data["webPages"]?.get("value"), "name", "url", "snippet", limit)
                }
                "serpapi" -> {
                    val url = "https://serpapi.com/search.json?" + PyQuote.urlencode(
                        listOf(
                            "engine" to "google", "q" to query, "num" to limit.toString(), "hl" to "ja", "gl" to "jp",
                            "api_key" to apiKey,
                        ),
                    )
                    val data = network.requestJSON(url, emptyMap(), null)
                    parseAPIResults(data["organic_results"], "title", "link", "snippet", limit)
                }
                else -> emptyList()
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun parseAPIResults(rows: JSONValue?, titleKey: String, urlKey: String, snippetKey: String, limit: Int): List<EngineSearchResult> {
        val items = rows?.arrayValue ?: return emptyList()
        val results = ArrayList<EngineSearchResult>()
        for (row in items) {
            if (row !is JSONValue.Obj) continue
            val url = row[urlKey]?.stringValue ?: continue
            if (!EngineURL.isWeb(url)) continue
            results.add(
                EngineSearchResult(
                    title = EngineText.clean(row[titleKey]?.pyStr ?: ""),
                    url = url,
                    snippet = EngineText.clean(row[snippetKey]?.pyStr ?: ""),
                ),
            )
            if (results.size >= limit) break
        }
        return results
    }

    fun searchWeb(keyword: String, limit: Int = 8, config: SearchAPIConfig?, network: EngineNetwork): List<EngineSearchResult> {
        val apiResults = searchAPI(keyword, limit, config, network)
        if (apiResults.isNotEmpty()) return apiResults
        val query = searchQuery(keyword)
        val html = network.requestHTML(Engine.SEARCH_URL, listOf("q" to query))
        val page = EngineHTML.parsePage(Engine.SEARCH_URL, html)
        val results = ArrayList<EngineSearchResult>()
        for (link in page.links) {
            if (!link.url.pyContains("duckduckgo.com/l/") && !link.url.pyContains("uddg=")) continue
            val parsed = PyURL.parseOrEmpty(link.url)
            val href = PyQuote.parseQS(parsed.query)["uddg"]?.firstOrNull() ?: link.url
            if (!href.startsWith("http")) continue
            results.add(EngineSearchResult(link.label, href, ""))
            if (results.size >= limit) break
        }
        if (results.isNotEmpty()) return results
        return searchBing(keyword, limit, network)
    }

    fun decodeBingURL(url: String): String {
        val parsed = PyURL.parseOrEmpty(HTMLUnescape.unescape(url))
        val encoded = PyQuote.parseQS(parsed.query)["u"]?.firstOrNull() ?: ""
        if (!encoded.startsWith("a1")) return url
        // base64.urlsafe_b64decode: non-alphabet characters are discarded.
        val payload = StringBuilder()
        val body = encoded.substring(2)
        for (ch in body) {
            when {
                ch == '-' -> payload.append('+')
                ch == '_' -> payload.append('/')
                ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch == '+' || ch == '/' -> payload.append(ch)
            }
        }
        val originalLength = body.pyLen
        repeat((4 - originalLength % 4) % 4) { payload.append('=') }
        if (payload.length % 4 != 0) return url
        val decoded = base64Decode(payload.toString()) ?: return url
        return String(decoded, Charsets.UTF_8)
    }

    /** Standard base64 with padding (java.util.Base64 needs API 26). */
    private fun base64Decode(value: String): ByteArray? {
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
        val out = java.io.ByteArrayOutputStream()
        var index = 0
        while (index < value.length) {
            val quad = value.substring(index, index + 4)
            val pad = quad.count { it == '=' }
            if (pad > 2 || quad.dropLast(pad).contains('=')) return null
            if (pad > 0 && index + 4 != value.length) return null
            var bits = 0
            for (ch in quad) bits = (bits shl 6) or (if (ch == '=') 0 else alphabet.indexOf(ch))
            out.write((bits shr 16) and 0xFF)
            if (pad < 2) out.write((bits shr 8) and 0xFF)
            if (pad < 1) out.write(bits and 0xFF)
            index += 4
        }
        return out.toByteArray()
    }

    private val tagRE = PyRegex("<[^>]+>")

    fun stripTags(value: String): String = EngineText.clean(tagRE.sub(HTMLUnescape.unescape(value), " "))

    private val bingBlockRE = PyRegex("""<li class="b_algo".*?</li>""", dotAll = true)
    private val bingAnchorRE = PyRegex("""<h2[^>]*>\s*<a[^>]+href="([^"]+)"[^>]*>(.*?)</a>""", dotAll = true)
    private val bingSnippetRE = PyRegex("""<p[^>]*>(.*?)</p>""", dotAll = true)

    fun searchBing(keyword: String, limit: Int = 8, network: EngineNetwork): List<EngineSearchResult> {
        val html = network.requestHTML(Engine.BING_SEARCH_URL, listOf("q" to searchQuery(keyword)))
        return parseBingResults(html, limit)
    }

    fun parseBingResults(html: String, limit: Int = 8): List<EngineSearchResult> {
        val results = ArrayList<EngineSearchResult>()
        val seen = HashSet<String>()
        for (block in bingBlockRE.findall(html)) {
            val anchor = bingAnchorRE.search(block) ?: continue
            val url = decodeBingURL(anchor.group(1))
            val title = stripTags(anchor.group(2))
            val snippet = bingSnippetRE.search(block)?.let { stripTags(it.group(1)) } ?: ""
            if (title.isEmpty() || !EngineURL.isWeb(url)) continue
            if (PyURL.parseOrEmpty(url).netloc.endsWith("bing.com")) continue
            if (!seen.add(url)) continue
            results.add(EngineSearchResult(title, url, snippet))
            if (results.size >= limit) break
        }
        return results
    }

    // MARK: Keyword matching

    private val bigramNoise = PyRegex("""[\s　〜～・！？、。「」『』【】（）()"'’”|/\\-]+""")

    fun textBigrams(value: String): Set<String> {
        val points = bigramNoise.sub(value.pyLower, "").codePoints().toArray()
        if (points.size < 2) return emptySet()
        val grams = HashSet<String>()
        for (index in 0 until points.size - 1) grams.add(String(points, index, 2))
        return grams
    }

    fun keywordOverlap(keyword: String, text: String): Double {
        val keywordGrams = textBigrams(keyword)
        if (keywordGrams.isEmpty()) return 0.0
        return keywordGrams.intersect(textBigrams(text)).size.toDouble() / keywordGrams.size.toDouble()
    }

    private val latinKeywordRE = PyRegex("""[a-z0-9 ._'-]+""")
    private val whitespaceRE = PyRegex("""\s+""")

    fun keywordMatchesText(keyword: String, text: String): Boolean {
        val normalizedKeyword = EngineText.clean(keyword).pyLower
        val haystack = EngineText.clean(text).pyLower
        if (normalizedKeyword.isEmpty()) return false
        if (haystack.pyContains(normalizedKeyword)) return true
        val tokens = whitespaceRE.split(normalizedKeyword).filter { it.pyLen >= 3 }
        if (tokens.isNotEmpty() && tokens.any { haystack.pyContains(it) }) return true
        if (latinKeywordRE.fullMatch(normalizedKeyword)) return false
        return keywordOverlap(keyword, text) >= Engine.MIN_KEYWORD_OVERLAP
    }

    /** Python `str.split()` with no separator. */
    fun pySplitWhitespace(value: String): List<String> {
        val parts = ArrayList<String>()
        val current = StringBuilder()
        var index = 0
        while (index < value.length) {
            val point = value.codePointAt(index)
            if (pyIsSpace(point)) {
                if (current.isNotEmpty()) {
                    parts.add(current.toString())
                    current.setLength(0)
                }
            } else {
                current.appendCodePoint(point)
            }
            index += Character.charCount(point)
        }
        if (current.isNotEmpty()) parts.add(current.toString())
        return parts
    }

    fun officialScore(result: EngineSearchResult, keyword: String): Double {
        val host = EngineURL.hostname(result.url)
        val text = "${result.title} ${result.snippet} ${result.url}".pyLower
        val titleSnippet = "${result.title} ${result.snippet}"
        val overlap = keywordOverlap(keyword, titleSnippet)
        val tokenScore = pySplitWhitespace(keyword.pyLower).count { it.pyLen >= 3 && text.pyContains(it) } * 2
        val trustedHost = Engine.OFFICIAL_HOST_HINTS.any { host.pyContains(it) }
        val noisy = Engine.SOCIAL_OR_NOISY_DOMAINS.any { host.pyContains(it) }
        val hasKeywordRelevance = keywordMatchesText(keyword, titleSnippet) || tokenScore > 0
        if (!trustedHost && !hasKeywordRelevance) return if (noisy) -20.0 else 0.0

        var score = 0.0
        if (noisy) score -= 20
        if (EngineURL.isTicket(result.url)) score -= 5
        if (Engine.OFFICIAL_HINTS.any { text.pyContains(it.pyLower) }) score += 10
        score += 30 * overlap
        score += tokenScore.toDouble()
        if (trustedHost) score += 6
        if (host.endsWith(".co.jp") || host.endsWith(".or.jp")) score += 4
        if (result.url.pyContains("news") || result.url.pyContains("live") || result.url.pyContains("stage")) score += 3
        return score
    }

    fun chooseOfficialResults(results: List<EngineSearchResult>, keyword: String, limit: Int = 3): List<EngineSearchResult> =
        results.map { officialScore(it, keyword) to it }
            .sortedByDescending { it.first }
            .filter { it.first > 0 }
            .take(limit)
            .map { it.second }

    fun pageMatchesKeyword(keyword: String, page: EnginePage): Boolean {
        var structuredIntro = ""
        if (page.structuredData.isNotEmpty()) structuredIntro = JSONValue.Arr(page.structuredData).compactDump.pyPrefix(4000)
        val titleAndIntro = "${page.title} ${page.text.pyPrefix(1200)} $structuredIntro"
        return keywordMatchesText(keyword, titleAndIntro)
    }
}

/** `urllib.parse.urlencode` for string pairs (quote_plus on both sides). */
fun PyQuote.urlencode(pairs: List<Pair<String, String>>): String =
    pairs.joinToString("&") { "${quotePlus(it.first)}=${quotePlus(it.second)}" }

/** `urllib.parse.unquote` (UTF-8, invalid sequences replaced). */
fun PyQuote.unquote(value: String): String {
    if (!value.contains("%")) return value
    val bytes = value.toByteArray(Charsets.UTF_8)
    val output = java.io.ByteArrayOutputStream(bytes.size)
    var index = 0
    while (index < bytes.size) {
        val high = if (index + 2 < bytes.size) Character.digit(bytes[index + 1].toInt().toChar(), 16) else -1
        val low = if (index + 2 < bytes.size) Character.digit(bytes[index + 2].toInt().toChar(), 16) else -1
        if (bytes[index] == '%'.code.toByte() && high >= 0 && low >= 0 && bytes[index + 1] >= 0 && bytes[index + 2] >= 0) {
            output.write(high * 16 + low)
            index += 3
        } else {
            output.write(bytes[index].toInt())
            index += 1
        }
    }
    return String(output.toByteArray(), Charsets.UTF_8)
}

/** `urllib.parse.parse_qs` (3.9.2+: "&" separator, blank values dropped). */
fun PyQuote.parseQS(query: String): Map<String, List<String>> {
    val result = LinkedHashMap<String, MutableList<String>>()
    for (field in query.split("&")) {
        if (field.isEmpty()) continue
        val equals = field.indexOf('=')
        if (equals < 0) continue
        val name = unquote(field.substring(0, equals).replace("+", " "))
        val value = unquote(field.substring(equals + 1).replace("+", " "))
        if (value.isEmpty()) continue
        result.getOrPut(name) { ArrayList() }.add(value)
    }
    return result
}
