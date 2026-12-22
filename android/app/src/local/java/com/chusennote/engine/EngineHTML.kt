package com.chusennote.engine

import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.StringReader
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import org.xml.sax.InputSource

// Port of chusennote/netio.py's parsing half: Python 3.9 html.parser
// tokenization (convert_charrefs=True, feed() without close()) driving the
// EventHTMLParser handlers, plus RSS/Atom/sitemap discovery parsing.

/** Python 3.9 html.entities.html5 and html._invalid_charrefs, loaded from a resource. */
object HTMLEntities {
    val named: Map<String, String>
    val invalidCharrefs: Map<Int, String>
    val invalidCodepoints: Set<Int>

    init {
        val namedMap = HashMap<String, String>(4096)
        val invalid = HashMap<Int, String>()
        val codepoints = HashSet<Int>()
        fun decode(hex: String): String {
            val out = StringBuilder()
            for (part in hex.split(" ")) if (part.isNotEmpty()) out.appendCodePoint(part.toInt(16))
            return out.toString()
        }
        val stream = HTMLEntities::class.java.getResourceAsStream("html5_entities.tsv")
            ?: error("html5_entities.tsv is missing")
        stream.bufferedReader(Charsets.UTF_8).useLines { lines ->
            for (line in lines) {
                when {
                    line.startsWith("#invalid ") -> for (entry in line.removePrefix("#invalid ").split(" ")) {
                        val (key, value) = entry.split("=")
                        invalid[key.toInt(16)] = decode(value)
                    }
                    line.startsWith("#codepoints ") ->
                        line.removePrefix("#codepoints ").split(" ").forEach { codepoints.add(it.toInt(16)) }
                    line.isNotEmpty() -> {
                        val tab = line.indexOf('\t')
                        namedMap[line.substring(0, tab)] = decode(line.substring(tab + 1))
                    }
                }
            }
        }
        named = namedMap
        invalidCharrefs = invalid
        invalidCodepoints = codepoints
    }
}

object HTMLUnescape {
    private val charref = PyRegex("""&(#[0-9]+;?|#[xX][0-9a-fA-F]+;?|[^\t\n\f <&#;]{1,32};?)""")

    /** `html.unescape`. */
    fun unescape(value: String): String {
        if (!value.contains("&")) return value
        return charref.sub(value) { replace(it.group(1)) }
    }

    private fun replace(reference: String): String {
        if (reference.startsWith("#")) {
            val body = reference.substring(1)
            val number: Long? = if (body.startsWith("x") || body.startsWith("X")) {
                val digits = body.substring(1).pyRStrip(";")
                if (digits.isEmpty()) null else digits.take(16).toULongOrNull(16)?.let { minOf(it, Long.MAX_VALUE.toULong()).toLong() }
                    ?: Long.MAX_VALUE
            } else {
                val digits = body.pyRStrip(";")
                if (digits.isEmpty()) null else digits.take(18).toLongOrNull() ?: Long.MAX_VALUE
            }
            val num = number ?: return "&$reference"
            if (num <= Int.MAX_VALUE) HTMLEntities.invalidCharrefs[num.toInt()]?.let { return it }
            if (num in 0xD800..0xDFFF || num > 0x10FFFF) return "�"
            if (num.toInt() in HTMLEntities.invalidCodepoints) return ""
            return String(Character.toChars(num.toInt()))
        }
        HTMLEntities.named[reference]?.let { return it }
        val points = reference.codePoints().toArray()
        var length = points.size - 1
        while (length > 1) {
            val prefix = String(points, 0, length)
            HTMLEntities.named[prefix]?.let { return it + String(points, length, points.size - length) }
            length -= 1
        }
        return "&$reference"
    }
}

/** Collects what the engine reads from a page (Python `ExtractedHTML`). */
private class EventHTMLCollector(val baseURL: String) {
    var title = ""
    var ogTitle = ""
    val textParts = ArrayList<String>()
    val links = ArrayList<EngineLink>()
    val discoveryLinks = ArrayList<EngineLink>()
    val structuredData = ArrayList<JSONValue>()
    val tagStack = ArrayList<String>()
    var currentHref: String? = null
    var currentLabel = ArrayList<String>()
    var titleParts = ArrayList<String>()
    var jsonLDParts: ArrayList<String>? = null

    fun startTag(tag: String, attrs: List<Pair<String, String?>>) {
        val attrMap = HashMap<String, String>()
        for ((key, value) in attrs) attrMap[key.pyLower] = value ?: ""
        tagStack.add(tag)
        val linkHref = attrMap["href"]
        if (tag == "link" && !linkHref.isNullOrEmpty()) {
            val rel = splitWhitespace(attrMap["rel"] ?: "").map { it.pyLower }.toSet()
            val contentType = EngineText.clean((attrMap["type"] ?: "").split(";", limit = 2)[0]).pyLower
            if ("sitemap" in rel ||
                ("alternate" in rel && contentType in listOf("application/rss+xml", "application/atom+xml"))
            ) {
                discoveryLinks.add(EngineLink(contentType.ifEmpty { "sitemap" }, EngineURL.absolute(baseURL, linkHref)))
            }
        }
        if (tag == "img") {
            val alt = EngineText.clean(attrMap["alt"] ?: "")
            if (alt.isNotEmpty()) {
                textParts.add(alt)
                if (currentHref != null) currentLabel.add(alt)
            }
        }
        if (tag == "script") {
            val type = (attrMap["type"] ?: "").split(";", limit = 2)[0]
            if (type.pyTrim().pyLower == "application/ld+json") jsonLDParts = ArrayList()
        }
        if (tag == "meta" && (attrMap["property"] ?: "").pyLower == "og:title") {
            ogTitle = EngineText.clean(attrMap["content"] ?: "")
        }
        val href = attrMap["href"]
        if (tag == "a" && !href.isNullOrEmpty()) {
            currentHref = EngineURL.absolute(baseURL, href)
            currentLabel = ArrayList()
        }
    }

    fun endTag(tag: String) {
        val parts = jsonLDParts
        if (tag == "script" && parts != null) {
            val raw = parts.joinToString("").pyTrim()
            if (raw.isNotEmpty() && raw.pyLen <= 262_144 && structuredData.size < 20) {
                JSONValue.parse(raw)?.let { structuredData.add(it) }
            }
            jsonLDParts = null
        }
        if (tag == "title" && titleParts.isNotEmpty()) {
            title = EngineText.clean(titleParts.joinToString(" "))
            titleParts = ArrayList()
        }
        val href = currentHref
        if (tag == "a" && href != null) {
            val cleaned = EngineText.clean(currentLabel.joinToString(" "))
            val label = cleaned.ifEmpty { href }
            if (!listOf("mailto:", "tel:", "javascript:").any { href.startsWith(it) }) {
                links.add(EngineLink(label.pyPrefix(120), href))
            }
            currentHref = null
            currentLabel = ArrayList()
        }
        if (tagStack.isNotEmpty()) tagStack.removeAt(tagStack.size - 1)
    }

    fun data(value: String) {
        jsonLDParts?.let {
            it.add(value)
            return
        }
        val current = tagStack.lastOrNull() ?: ""
        if (current in listOf("script", "style", "noscript")) return
        if (current == "title") titleParts.add(value)
        if (currentHref != null) currentLabel.add(value)
        textParts.add(value)
    }

    private fun splitWhitespace(value: String): List<String> {
        val out = ArrayList<String>()
        val current = StringBuilder()
        var index = 0
        while (index < value.length) {
            val point = value.codePointAt(index)
            if (pyIsSpace(point)) {
                if (current.isNotEmpty()) out.add(current.toString())
                current.setLength(0)
            } else {
                current.appendCodePoint(point)
            }
            index += Character.charCount(point)
        }
        if (current.isNotEmpty()) out.add(current.toString())
        return out
    }
}

/**
 * Python 3.9 `html.parser.HTMLParser.goahead(end=False)` with
 * convert_charrefs=True, dispatching to `EventHTMLCollector`.
 */
private class HTMLTokenizer(val raw: String, val collector: EventHTMLCollector) {
    private var cdataElem: String? = null
    private var cdataInteresting: PyRegex? = null

    companion object {
        val startTagOpen = PyRegex("<[a-zA-Z]")
        val tagFindTolerant = PyRegex("""([a-zA-Z][^\t\n\r\f />\x00]*)(?:\s|/(?!>))*""")
        val attrFindTolerant = PyRegex(
            """((?<=['"\s/])[^\s/>][^\s/=>]*)(\s*=+\s*('[^']*'|"[^"]*"|(?!['"])[^>\s]*))?(?:\s|/(?!>))*""",
        )
        val locateStartTagEndTolerant = PyRegex(
            """<[a-zA-Z][^\t\n\r\f />\x00]*(?:[\s/]*(?:(?<=['"\s/])[^\s/>][^\s/=>]*(?:\s*=+\s*(?:'[^']*'|"[^"]*"|(?!['"])[^>\s]*)\s*)?(?:\s|/(?!>))*)*)?\s*""",
        )
        val endEndTag = PyRegex(">")
        val endTagFind = PyRegex("""</\s*([a-zA-Z][-.a-zA-Z0-9:_]*)\s*>""")
        val commentClose = PyRegex("""--\s*>""")
        val markedSectionClose = PyRegex("""]\s*]\s*>""")
        val msMarkedSectionClose = PyRegex("""]\s*>""")
        val ampTail = PyRegex("""[\s;]""")
        val markedName = PyRegex("""[a-zA-Z][-_.a-zA-Z0-9]*""")
    }

    private fun character(index: Int): String = if (index < raw.length) raw.substring(index, index + 1) else ""

    private fun startsWith(prefix: String, index: Int): Boolean = raw.startsWith(prefix, index)

    fun run() {
        var i = 0
        val n = raw.length
        while (i < n) {
            var j: Int
            if (cdataElem == null) {
                j = raw.pyFind("<", i)
                if (j < 0) {
                    val ampFrom = maxOf(i, n - 34)
                    val amp = raw.lastIndexOf('&')
                    if (amp >= ampFrom && ampTail.search(raw, amp) == null) break
                    j = n
                }
            } else {
                val found = cdataInteresting?.search(raw, i) ?: break
                j = found.start
            }
            if (i < j) {
                val chunk = raw.substring(i, j)
                collector.data(if (cdataElem == null) HTMLUnescape.unescape(chunk) else chunk)
            }
            i = j
            if (i == n) break
            if (!startsWith("<", i)) break
            val k: Int = when {
                startTagOpen.match(raw, i) != null -> parseStartTag(i)
                startsWith("</", i) -> parseEndTag(i)
                startsWith("<!--", i) -> parseComment(i)
                startsWith("<?", i) -> parsePI(i)
                startsWith("<!", i) -> parseHTMLDeclaration(i)
                i + 1 < n -> {
                    collector.data("<")
                    i + 1
                }
                else -> break
            }
            if (k < 0) break
            i = k
        }
    }

    private fun parseStartTag(i: Int): Int {
        val endpos = checkForWholeStartTag(i)
        if (endpos < 0) return endpos
        val tagMatch = tagFindTolerant.match(raw, i + 1) ?: return i + 1
        var k = tagMatch.end
        val tag = tagMatch.group(1).pyLower
        val attrs = ArrayList<Pair<String, String?>>()
        while (k < endpos) {
            val attr = attrFindTolerant.match(raw, k) ?: break
            val name = attr.group(1)
            val rest = attr.group(2)
            var value: String? = attr.group(3)
            if (rest.isEmpty()) {
                value = null
            } else if (value != null &&
                ((value.startsWith("'") && value.endsWith("'")) || (value.startsWith("\"") && value.endsWith("\"")))
            ) {
                value = value.slice(1, -1)
            }
            if (!value.isNullOrEmpty()) value = HTMLUnescape.unescape(value)
            attrs.add(name.pyLower to value)
            if (attr.end == k) break
            k = attr.end
        }
        val end = raw.substring(k, maxOf(k, endpos)).pyTrim()
        if (end != ">" && end != "/>") {
            collector.data(raw.substring(i, endpos))
            return endpos
        }
        if (end.endsWith("/>")) {
            collector.startTag(tag, attrs)
            collector.endTag(tag)
        } else {
            collector.startTag(tag, attrs)
            if (tag == "script" || tag == "style") {
                cdataElem = tag
                cdataInteresting = PyRegex("""</\s*$tag\s*>""", ignoreCase = true)
            }
        }
        return endpos
    }

    private fun checkForWholeStartTag(i: Int): Int {
        val found = locateStartTagEndTolerant.match(raw, i) ?: return i + 1
        val j = found.end
        val next = character(j)
        if (next == ">") return j + 1
        if (next == "/") {
            if (startsWith("/>", j)) return j + 2
            if (startsWith("/", j)) return -1
            return if (j > i) j else i + 1
        }
        if (next.isEmpty()) return -1
        if ("abcdefghijklmnopqrstuvwxyz=/ABCDEFGHIJKLMNOPQRSTUVWXYZ".contains(next)) return -1
        return if (j > i) j else i + 1
    }

    private fun parseEndTag(i: Int): Int {
        val gt = endEndTag.search(raw, i + 1) ?: return -1
        val gtpos = gt.end
        val found = endTagFind.match(raw, i)
        if (found == null) {
            if (cdataElem != null) {
                collector.data(raw.substring(i, gtpos))
                return gtpos
            }
            val name = tagFindTolerant.match(raw, i + 2)
            if (name == null) {
                if (startsWith("</>", i)) return i + 3
                return parseBogusComment(i)
            }
            val tagName = name.group(1).pyLower
            val close = raw.pyFind(">", name.end)
            collector.endTag(tagName)
            return close + 1
        }
        val elem = found.group(1).pyLower
        val cdata = cdataElem
        if (cdata != null && elem != cdata) {
            collector.data(raw.substring(i, gtpos))
            return gtpos
        }
        collector.endTag(elem)
        cdataElem = null
        cdataInteresting = null
        return gtpos
    }

    private fun parseBogusComment(i: Int): Int {
        val position = raw.pyFind(">", i + 2)
        return if (position == -1) -1 else position + 1
    }

    private fun parseHTMLDeclaration(i: Int): Int {
        if (startsWith("<!--", i)) return parseComment(i)
        if (startsWith("<![", i)) return parseMarkedSection(i)
        if (raw.length >= i + 9 && raw.substring(i, i + 9).pyLower == "<!doctype") {
            val gtpos = raw.pyFind(">", i + 9)
            return if (gtpos == -1) -1 else gtpos + 1
        }
        return parseBogusComment(i)
    }

    private fun parseMarkedSection(i: Int): Int {
        // _markupbase: CDATA/temp/ignore/include/rcdata close on "]]>", the
        // conditional-comment keywords on "]>".
        val name = markedName.match(raw, i + 3)?.group(0)?.pyLower ?: ""
        val close = when (name) {
            "temp", "cdata", "ignore", "include", "rcdata" -> markedSectionClose
            "if", "else", "endif" -> msMarkedSectionClose
            else -> return -1
        }
        return close.search(raw, i + 3)?.end ?: -1
    }

    private fun parsePI(i: Int): Int {
        val position = raw.pyFind(">", i + 2)
        return if (position == -1) -1 else position + 1
    }

    private fun parseComment(i: Int): Int = commentClose.search(raw, i + 4)?.end ?: -1
}

object EngineHTML {
    /** `parse_page(url, html)`. */
    fun parsePage(url: String, html: String): EnginePage {
        val collector = EventHTMLCollector(url)
        HTMLTokenizer(html, collector).run()
        val seen = HashSet<String>()
        val links = collector.links.filter { seen.add(it.url) }
        return EnginePage(
            url = url,
            title = collector.ogTitle.ifEmpty { collector.title },
            text = EngineText.clean(collector.textParts.joinToString(" ")),
            links = links,
            structuredData = collector.structuredData,
            discoveryLinks = collector.discoveryLinks,
        )
    }

    /**
     * `parse_discovery_document`: page and nested-manifest URLs from RSS,
     * Atom, or sitemap XML. Malformed XML yields nothing.
     */
    fun parseDiscoveryDocument(baseURL: String, xml: String, limit: Int = 1000): Pair<List<EngineLink>, List<String>> {
        val root = XMLTree.parse(xml) ?: return emptyList<EngineLink>() to emptyList()
        val pages = ArrayList<EngineLink>()
        val manifests = ArrayList<String>()
        val rootName = root.localName
        if (rootName == "urlset" || rootName == "sitemapindex") {
            val childName = if (rootName == "urlset") "url" else "sitemap"
            for (child in root.children) {
                if (child.localName != childName) continue
                val location = child.children.firstOrNull { it.localName == "loc" }?.let { EngineText.clean(it.text) } ?: ""
                if (location.isEmpty()) continue
                val resolved = EngineURL.absolute(baseURL, location)
                if (rootName == "sitemapindex") manifests.add(resolved) else pages.add(EngineLink(resolved, resolved))
                if (pages.size + manifests.size >= limit) break
            }
        } else {
            val entries = root.descendantsAndSelf().filter { it.localName == "item" || it.localName == "entry" }
            for (entry in entries.take(limit)) {
                val title = entry.children.firstOrNull { it.localName == "title" }?.let { EngineText.clean(it.text) } ?: ""
                var url = ""
                var fallback = ""
                for (item in entry.children) {
                    if (item.localName != "link") continue
                    val href = item.attributes["href"] ?: ""
                    val candidate = EngineText.clean(href.ifEmpty { item.text })
                    if (candidate.isEmpty()) continue
                    if (fallback.isEmpty()) fallback = candidate
                    if ((item.attributes["rel"] ?: "alternate").pyLower in listOf("", "alternate")) {
                        url = candidate
                        break
                    }
                }
                if (url.isEmpty()) url = fallback
                if (url.isNotEmpty()) {
                    val resolved = EngineURL.absolute(baseURL, url)
                    pages.add(EngineLink(title.ifEmpty { resolved }, resolved))
                }
            }
        }
        return pages to manifests
    }
}

/** A minimal ElementTree stand-in over the platform DOM parser. */
object XMLTree {
    class XNode(val name: String, val attributes: Map<String, String>) {
        val children = ArrayList<XNode>()

        /** Text before the first child element (ElementTree's `.text`). */
        var text = ""

        val localName: String
            get() = name.substringAfterLast('}').substringAfterLast(':').pyLower

        fun descendantsAndSelf(): List<XNode> = listOf(this) + children.flatMap { it.descendantsAndSelf() }
    }

    fun parse(xml: String): XNode? {
        return try {
            val factory = DocumentBuilderFactory.newInstance()
            factory.isNamespaceAware = false
            factory.isExpandEntityReferences = false
            trySet { factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            trySet { factory.setFeature("http://xml.org/sax/features/external-general-entities", false) }
            trySet { factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
            trySet { factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true) }
            val builder = factory.newDocumentBuilder()
            builder.setErrorHandler(null)
            // A character stream: any declared encoding is ignored, as when
            // ElementTree parses an already-decoded str.
            val document = builder.parse(InputSource(StringReader(xml)))
            convert(document.documentElement)
        } catch (_: Exception) {
            null
        }
    }

    private inline fun trySet(block: () -> Unit) {
        try { block() } catch (_: Exception) {}
    }

    private fun convert(element: Element): XNode {
        val attributes = HashMap<String, String>()
        val attrs = element.attributes
        for (index in 0 until attrs.length) {
            val attr = attrs.item(index)
            attributes[attr.nodeName] = attr.nodeValue
        }
        val node = XNode(element.tagName, attributes)
        val text = StringBuilder()
        var sawChild = false
        val children = element.childNodes
        for (index in 0 until children.length) {
            val child = children.item(index)
            when (child.nodeType) {
                Node.ELEMENT_NODE -> {
                    sawChild = true
                    node.children.add(convert(child as Element))
                }
                Node.TEXT_NODE, Node.CDATA_SECTION_NODE -> if (!sawChild) text.append(child.nodeValue)
            }
        }
        node.text = text.toString()
        return node
    }
}
