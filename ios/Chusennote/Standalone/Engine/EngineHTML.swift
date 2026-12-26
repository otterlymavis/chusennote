import Foundation

// Port of chusennote/netio.py's parsing half: Python 3.9 html.parser
// tokenization (convert_charrefs=True, feed() without close()) driving the
// EventHTMLParser handlers, plus RSS/Atom/sitemap discovery parsing.

enum HTMLUnescape {
    private static let charref = PyRegex(#"&(#[0-9]+;?|#[xX][0-9a-fA-F]+;?|[^\t\n\f <&#;]{1,32};?)"#)

    /// `html.unescape`.
    static func unescape(_ value: String) -> String {
        guard value.contains("&") else { return value }
        return charref.sub(value) { found in replace(found.group(1)) }
    }

    private static func replace(_ reference: String) -> String {
        if reference.hasPrefix("#") {
            let body = reference.dropFirst()
            let number: UInt64?
            if body.first == "x" || body.first == "X" {
                number = UInt64(String(body.dropFirst()).pyRStrip(";").prefix(16), radix: 16)
                    ?? (String(body.dropFirst()).pyRStrip(";").isEmpty ? nil : UInt64.max)
            } else {
                let digits = String(body).pyRStrip(";")
                number = UInt64(digits.prefix(18)) ?? (digits.isEmpty ? nil : UInt64.max)
            }
            guard let num = number else { return "&" + reference }
            if num <= UInt64(UInt32.max), let replacement = HTMLEntities.invalidCharrefs[UInt32(num)] {
                return replacement
            }
            if (0xD800...0xDFFF).contains(num) || num > 0x10FFFF { return "\u{FFFD}" }
            if HTMLEntities.invalidCodepoints.contains(UInt32(num)) { return "" }
            return Unicode.Scalar(UInt32(num)).map { String(Character($0)) } ?? "\u{FFFD}"
        }
        if let named = HTMLEntities.named[reference] { return named }
        let scalars = Array(reference.unicodeScalars)
        var length = scalars.count - 1
        while length > 1 {
            let prefix = String(String.UnicodeScalarView(scalars[0..<length]))
            if let named = HTMLEntities.named[prefix] {
                return named + String(String.UnicodeScalarView(scalars[length...]))
            }
            length -= 1
        }
        return "&" + reference
    }
}

/// Collects what the engine reads from a page (Python `ExtractedHTML`).
private final class EventHTMLCollector {
    let baseURL: String
    var title = ""
    var ogTitle = ""
    var textParts: [String] = []
    var links: [EngineLink] = []
    var discoveryLinks: [EngineLink] = []
    var structuredData: [JSONValue] = []
    var tagStack: [String] = []
    var currentHref: String?
    var currentLabel: [String] = []
    var titleParts: [String] = []
    var jsonLDParts: [String]?

    init(baseURL: String) {
        self.baseURL = baseURL
    }

    func startTag(_ tag: String, _ attrs: [(String, String?)]) {
        var attrMap: [String: String] = [:]
        for (key, value) in attrs { attrMap[key.lowercased()] = value ?? "" }
        tagStack.append(tag)
        if tag == "link", let href = attrMap["href"], !href.isEmpty {
            let rel = Set((attrMap["rel"] ?? "").split(whereSeparator: { pyIsSpace($0.unicodeScalars.first!) }).map { $0.lowercased() })
            let contentType = EngineText.clean(String((attrMap["type"] ?? "").split(separator: ";", maxSplits: 1, omittingEmptySubsequences: false).first ?? "")).lowercased()
            if rel.contains("sitemap")
                || (rel.contains("alternate") && ["application/rss+xml", "application/atom+xml"].contains(contentType)) {
                discoveryLinks.append(EngineLink(
                    label: contentType.isEmpty ? "sitemap" : contentType,
                    url: EngineURL.absolute(baseURL, href)
                ))
            }
        }
        if tag == "img" {
            let alt = EngineText.clean(attrMap["alt"] ?? "")
            if !alt.isEmpty {
                textParts.append(alt)
                if currentHref != nil { currentLabel.append(alt) }
            }
        }
        if tag == "script" {
            let type = String((attrMap["type"] ?? "").split(separator: ";", maxSplits: 1, omittingEmptySubsequences: false).first ?? "")
            if type.trimmingCharacters(in: .whitespacesAndNewlines).lowercased() == "application/ld+json" {
                jsonLDParts = []
            }
        }
        if tag == "meta", (attrMap["property"] ?? "").lowercased() == "og:title" {
            ogTitle = EngineText.clean(attrMap["content"] ?? "")
        }
        if tag == "a", let href = attrMap["href"], !href.isEmpty {
            currentHref = EngineURL.absolute(baseURL, href)
            currentLabel = []
        }
    }

    func endTag(_ tag: String) {
        if tag == "script", let parts = jsonLDParts {
            let raw = parts.joined().trimmingCharacters(in: .whitespacesAndNewlines)
            if !raw.isEmpty, raw.unicodeScalars.count <= 262_144, structuredData.count < 20,
               let value = OrderedJSONParser.parse(raw) {
                structuredData.append(value)
            }
            jsonLDParts = nil
        }
        if tag == "title", !titleParts.isEmpty {
            title = EngineText.clean(titleParts.joined(separator: " "))
            titleParts = []
        }
        if tag == "a", let href = currentHref {
            let cleaned = EngineText.clean(currentLabel.joined(separator: " "))
            let label = cleaned.isEmpty ? href : cleaned
            if !href.pyStartsWith(["mailto:", "tel:", "javascript:"]) {
                links.append(EngineLink(label: label.pyPrefix(120), url: href))
            }
            currentHref = nil
            currentLabel = []
        }
        if !tagStack.isEmpty { tagStack.removeLast() }
    }

    func data(_ value: String) {
        if jsonLDParts != nil {
            jsonLDParts?.append(value)
            return
        }
        let current = tagStack.last ?? ""
        if ["script", "style", "noscript"].contains(current) { return }
        if current == "title" { titleParts.append(value) }
        if currentHref != nil { currentLabel.append(value) }
        textParts.append(value)
    }
}

/// Python 3.9 `html.parser.HTMLParser.goahead(end=False)` with
/// convert_charrefs=True, dispatching to `EventHTMLCollector`.
private struct HTMLTokenizer {
    private static let startTagOpen = PyRegex("<[a-zA-Z]")
    private static let tagFindTolerant = PyRegex(#"([a-zA-Z][^\t\n\r\f />\x00]*)(?:\s|/(?!>))*"#)
    private static let attrFindTolerant = PyRegex(
        #"((?<=['"\s/])[^\s/>][^\s/=>]*)(\s*=+\s*('[^']*'|"[^"]*"|(?!['"])[^>\s]*))?(?:\s|/(?!>))*"#
    )
    private static let locateStartTagEndTolerant = PyRegex(
        #"<[a-zA-Z][^\t\n\r\f />\x00]*(?:[\s/]*(?:(?<=['"\s/])[^\s/>][^\s/=>]*(?:\s*=+\s*(?:'[^']*'|"[^"]*"|(?!['"])[^>\s]*)\s*)?(?:\s|/(?!>))*)*)?\s*"#
    )
    private static let endEndTag = PyRegex(">")
    private static let endTagFind = PyRegex(#"</\s*([a-zA-Z][-.a-zA-Z0-9:_]*)\s*>"#)
    private static let commentClose = PyRegex(#"--\s*>"#)
    private static let markedSectionClose = PyRegex(#"]\s*]\s*>"#)
    private static let msMarkedSectionClose = PyRegex(#"]\s*>"#)
    private static let ampTail = PyRegex(#"[\s;]"#)

    let raw: String
    let ns: NSString
    let collector: EventHTMLCollector
    var cdataElem: String?
    var cdataInteresting: PyRegex?

    init(raw: String, collector: EventHTMLCollector) {
        self.raw = raw
        self.ns = raw as NSString
        self.collector = collector
    }

    private func character(at index: Int) -> String {
        index < ns.length ? ns.substring(with: NSRange(location: index, length: 1)) : ""
    }

    private func startsWith(_ prefix: String, at index: Int) -> Bool {
        let length = (prefix as NSString).length
        guard index + length <= ns.length else { return false }
        return ns.substring(with: NSRange(location: index, length: length)) == prefix
    }

    mutating func run() {
        var i = 0
        let n = ns.length
        while i < n {
            var j: Int
            if cdataElem == nil {
                j = raw.pyFind("<", from: i)
                if j < 0 {
                    let ampFrom = max(i, n - 34)
                    let ampRange = ns.range(of: "&", options: .backwards, range: NSRange(location: ampFrom, length: n - ampFrom))
                    if ampRange.location != NSNotFound && HTMLTokenizer.ampTail.search(raw, from: ampRange.location) == nil {
                        break
                    }
                    j = n
                }
            } else {
                guard let found = cdataInteresting?.search(raw, from: i) else { break }
                j = found.start
            }
            if i < j {
                let chunk = ns.substring(with: NSRange(location: i, length: j - i))
                collector.data(cdataElem == nil ? HTMLUnescape.unescape(chunk) : chunk)
            }
            i = j
            if i == n { break }
            guard startsWith("<", at: i) else { break }
            var k: Int
            if HTMLTokenizer.startTagOpen.match(raw, from: i) != nil {
                k = parseStartTag(i)
            } else if startsWith("</", at: i) {
                k = parseEndTag(i)
            } else if startsWith("<!--", at: i) {
                k = parseComment(i)
            } else if startsWith("<?", at: i) {
                k = parsePI(i)
            } else if startsWith("<!", at: i) {
                k = parseHTMLDeclaration(i)
            } else if i + 1 < n {
                collector.data("<")
                k = i + 1
            } else {
                break
            }
            if k < 0 { break }
            i = k
        }
    }

    private mutating func parseStartTag(_ i: Int) -> Int {
        let endpos = checkForWholeStartTag(i)
        if endpos < 0 { return endpos }
        guard let tagMatch = HTMLTokenizer.tagFindTolerant.match(raw, from: i + 1) else { return i + 1 }
        var k = tagMatch.end
        let tag = tagMatch.group(1).lowercased()
        var attrs: [(String, String?)] = []
        while k < endpos {
            guard let attr = HTMLTokenizer.attrFindTolerant.match(raw, from: k), attr.end > k || attr.end == k else { break }
            let name = attr.group(1)
            let rest = attr.group(2)
            var value: String? = attr.group(3)
            if rest.isEmpty {
                value = nil
            } else if let current = value,
                      (current.hasPrefix("'") && current.hasSuffix("'")) || (current.hasPrefix("\"") && current.hasSuffix("\"")) {
                value = current.slice(1, -1)
            }
            if let current = value, !current.isEmpty { value = HTMLUnescape.unescape(current) }
            attrs.append((name.lowercased(), value))
            if attr.end == k { break }
            k = attr.end
        }
        let end = ns.substring(with: NSRange(location: k, length: max(0, endpos - k))).trimmingCharacters(in: .whitespacesAndNewlines)
        if end != ">" && end != "/>" {
            collector.data(ns.substring(with: NSRange(location: i, length: endpos - i)))
            return endpos
        }
        if end.hasSuffix("/>") {
            collector.startTag(tag, attrs)
            collector.endTag(tag)
        } else {
            collector.startTag(tag, attrs)
            if tag == "script" || tag == "style" {
                cdataElem = tag
                cdataInteresting = PyRegex(#"</\s*\#(tag)\s*>"#, ignoreCase: true)
            }
        }
        return endpos
    }

    private func checkForWholeStartTag(_ i: Int) -> Int {
        guard let found = HTMLTokenizer.locateStartTagEndTolerant.match(raw, from: i) else { return i + 1 }
        let j = found.end
        let next = character(at: j)
        if next == ">" { return j + 1 }
        if next == "/" {
            if startsWith("/>", at: j) { return j + 2 }
            if startsWith("/", at: j) { return -1 }
            return j > i ? j : i + 1
        }
        if next.isEmpty { return -1 }
        if "abcdefghijklmnopqrstuvwxyz=/ABCDEFGHIJKLMNOPQRSTUVWXYZ".contains(next) { return -1 }
        return j > i ? j : i + 1
    }

    private mutating func parseEndTag(_ i: Int) -> Int {
        guard let gt = HTMLTokenizer.endEndTag.search(raw, from: i + 1) else { return -1 }
        let gtpos = gt.end
        guard let found = HTMLTokenizer.endTagFind.match(raw, from: i) else {
            if cdataElem != nil {
                collector.data(ns.substring(with: NSRange(location: i, length: gtpos - i)))
                return gtpos
            }
            guard let name = HTMLTokenizer.tagFindTolerant.match(raw, from: i + 2) else {
                if startsWith("</>", at: i) { return i + 3 }
                return parseBogusComment(i)
            }
            let tagName = name.group(1).lowercased()
            let close = raw.pyFind(">", from: name.end)
            collector.endTag(tagName)
            return close + 1
        }
        let elem = found.group(1).lowercased()
        if let cdata = cdataElem, elem != cdata {
            collector.data(ns.substring(with: NSRange(location: i, length: gtpos - i)))
            return gtpos
        }
        collector.endTag(elem)
        cdataElem = nil
        cdataInteresting = nil
        return gtpos
    }

    private func parseBogusComment(_ i: Int) -> Int {
        let position = raw.pyFind(">", from: i + 2)
        return position == -1 ? -1 : position + 1
    }

    private func parseHTMLDeclaration(_ i: Int) -> Int {
        if startsWith("<!--", at: i) { return parseComment(i) }
        if startsWith("<![", at: i) { return parseMarkedSection(i) }
        if ns.length >= i + 9, ns.substring(with: NSRange(location: i, length: 9)).lowercased() == "<!doctype" {
            let gtpos = raw.pyFind(">", from: i + 9)
            return gtpos == -1 ? -1 : gtpos + 1
        }
        return parseBogusComment(i)
    }

    private func parseMarkedSection(_ i: Int) -> Int {
        // _markupbase: CDATA/temp/ignore/include/rcdata close on "]]>", the
        // conditional-comment keywords on "]>".
        let name = PyRegex(#"[a-zA-Z][-_.a-zA-Z0-9]*"#).match(raw, from: i + 3)?.group(0).lowercased() ?? ""
        let close: PyRegex
        if ["temp", "cdata", "ignore", "include", "rcdata"].contains(name) {
            close = HTMLTokenizer.markedSectionClose
        } else if ["if", "else", "endif"].contains(name) {
            close = HTMLTokenizer.msMarkedSectionClose
        } else {
            return -1
        }
        return close.search(raw, from: i + 3)?.end ?? -1
    }

    private func parsePI(_ i: Int) -> Int {
        let position = raw.pyFind(">", from: i + 2)
        return position == -1 ? -1 : position + 1
    }

    private func parseComment(_ i: Int) -> Int {
        HTMLTokenizer.commentClose.search(raw, from: i + 4)?.end ?? -1
    }
}

enum EngineHTML {
    /// `parse_page(url, html)`.
    static func parsePage(url: String, html: String) -> EnginePage {
        let collector = EventHTMLCollector(baseURL: url)
        var tokenizer = HTMLTokenizer(raw: html, collector: collector)
        tokenizer.run()
        var seen = Set<String>()
        var links: [EngineLink] = []
        for link in collector.links where seen.insert(link.url).inserted {
            links.append(link)
        }
        return EnginePage(
            url: url,
            title: collector.ogTitle.isEmpty ? collector.title : collector.ogTitle,
            text: EngineText.clean(collector.textParts.joined(separator: " ")),
            links: links,
            structuredData: collector.structuredData,
            discoveryLinks: collector.discoveryLinks
        )
    }

    /// `parse_discovery_document`: page and nested-manifest URLs from RSS,
    /// Atom, or sitemap XML. Malformed XML yields nothing.
    static func parseDiscoveryDocument(baseURL: String, xml: String, limit: Int = 1000) -> (pages: [EngineLink], manifests: [String]) {
        guard let root = XMLTree.parse(xml) else { return ([], []) }
        var pages: [EngineLink] = []
        var manifests: [String] = []
        let rootName = root.localName
        if rootName == "urlset" || rootName == "sitemapindex" {
            let childName = rootName == "urlset" ? "url" : "sitemap"
            for child in root.children where child.localName == childName {
                let location = child.children.first(where: { $0.localName == "loc" }).map { EngineText.clean($0.text) } ?? ""
                if location.isEmpty { continue }
                let resolved = EngineURL.absolute(baseURL, location)
                if rootName == "sitemapindex" {
                    manifests.append(resolved)
                } else {
                    pages.append(EngineLink(label: resolved, url: resolved))
                }
                if pages.count + manifests.count >= limit { break }
            }
        } else {
            let entries = root.descendantsAndSelf().filter { $0.localName == "item" || $0.localName == "entry" }
            for entry in entries.prefix(limit) {
                let title = entry.children.first(where: { $0.localName == "title" }).map { EngineText.clean($0.text) } ?? ""
                var url = ""
                var fallback = ""
                for item in entry.children where item.localName == "link" {
                    let href = item.attributes["href"] ?? ""
                    let candidate = EngineText.clean(href.isEmpty ? item.text : href)
                    if candidate.isEmpty { continue }
                    if fallback.isEmpty { fallback = candidate }
                    if ["", "alternate"].contains((item.attributes["rel"] ?? "alternate").lowercased()) {
                        url = candidate
                        break
                    }
                }
                if url.isEmpty { url = fallback }
                if !url.isEmpty {
                    let resolved = EngineURL.absolute(baseURL, url)
                    pages.append(EngineLink(label: title.isEmpty ? resolved : title, url: resolved))
                }
            }
        }
        return (pages, manifests)
    }
}

/// A minimal ElementTree stand-in over Foundation's XMLParser.
final class XMLTree: NSObject, XMLParserDelegate {
    final class Node {
        let name: String
        let attributes: [String: String]
        var children: [Node] = []
        /// Text before the first child element (ElementTree's `.text`).
        var text = ""
        fileprivate var sawChild = false

        init(name: String, attributes: [String: String]) {
            self.name = name
            self.attributes = attributes
        }

        var localName: String {
            let afterBrace = name.split(separator: "}").last.map(String.init) ?? name
            let afterPrefix = afterBrace.split(separator: ":").last.map(String.init) ?? afterBrace
            return afterPrefix.lowercased()
        }

        func descendantsAndSelf() -> [Node] {
            [self] + children.flatMap { $0.descendantsAndSelf() }
        }
    }

    private var stack: [Node] = []
    private var root: Node?

    static func parse(_ xml: String) -> Node? {
        // ElementTree parses an already-decoded str; drop a declared encoding
        // so XMLParser reads these UTF-8 bytes as UTF-8.
        let normalized = PyRegex(#"^(\s*<\?xml[^>]*?)\sencoding\s*=\s*(['"])[^'"]*\2"#).sub(xml) { found in
            found.group(1)
        }
        guard let data = normalized.data(using: .utf8) else { return nil }
        let parser = XMLParser(data: data)
        let delegate = XMLTree()
        parser.delegate = delegate
        parser.shouldProcessNamespaces = false
        parser.shouldResolveExternalEntities = false
        guard parser.parse() else { return nil }
        return delegate.root
    }

    func parser(_ parser: XMLParser, didStartElement elementName: String, namespaceURI: String?,
                qualifiedName qName: String?, attributes attributeDict: [String: String] = [:]) {
        let node = Node(name: elementName, attributes: attributeDict)
        if let parent = stack.last {
            parent.children.append(node)
            parent.sawChild = true
        } else {
            root = node
        }
        stack.append(node)
    }

    func parser(_ parser: XMLParser, didEndElement elementName: String, namespaceURI: String?, qualifiedName qName: String?) {
        stack.removeLast()
    }

    func parser(_ parser: XMLParser, foundCharacters string: String) {
        if let current = stack.last, !current.sawChild { current.text += string }
    }

    func parser(_ parser: XMLParser, foundCDATA CDATABlock: Data) {
        if let current = stack.last, !current.sawChild, let string = String(data: CDATABlock, encoding: .utf8) {
            current.text += string
        }
    }
}
