import Foundation

// Port of chusennote/models.py: the engine's value types and constants.

enum Engine {
    static let appVersion = "0.1.0"
    static let userAgent = "chusennote/\(appVersion) (+https://github.com/otterlymavis/chusennote; ticket lottery monitor)"
    static let timeoutSeconds: TimeInterval = 20
    static let maxFetchResponseBytes = 5 * 1024 * 1024
    static let maxKeywordLength = 200
    static let maxSourceValueLength = 4096
    static let maxSourceLabelLength = 120
    static let minKeywordOverlap = 0.45
    static let watchKindArtist = "artist"
    static let watchKindEvent = "event"
    static let watchKinds = [watchKindArtist, watchKindEvent]

    static let upcomingStatusOrder: [String: Int] = [
        "closing_soon": 0,
        "trade_closing_soon": 1,
        "results_today": 2,
        "payment_due": 3,
        "general_sale_soon": 4,
        "open": 5,
        "trade_open": 6,
        "upcoming": 7,
        "unknown": 8,
        "closed": 9,
    ]

    static let defaultAlertPreferences = [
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
    ].joined(separator: ",")

    /// Ordered like the Python dict, which `source_name_for_url` iterates.
    static let ticketDomains: [(String, [String])] = [
        ("pia", ["t.pia.jp", "ticket.pia.jp", "w.pia.jp"]),
        ("eplus", ["eplus.jp"]),
        ("lawson", ["l-tike.com"]),
        ("rakuten", ["r-t.jp", "ticket.rakuten.co.jp"]),
        ("ticketboard", ["ticketboard.jp", "tickebo.jp"]),
        ("cnplayguide", ["cnplayguide.com"]),
        ("toho-navi", ["toho-navi.com"]),
        ("e-get", ["e-get.jp"]),
        ("tv-asahi-ticket", ["ticket.tv-asahi.co.jp"]),
    ]
    static let ticketPlatformNames = Set(ticketDomains.map(\.0))

    static let socialOrNoisyDomains = [
        "x.com", "twitter.com", "instagram.com", "facebook.com", "line.me", "youtube.com", "tiktok.com",
        "pornhub.com", "xvideos.com", "xnxx.com", "wikipedia.org",
        "music.apple.com", "open.spotify.com", "spotify.com", "fandom.com", "kprofiles.com", "bilibili.tv",
        "bilibili.com", "genius.com", "last.fm", "discogs.com", "imdb.com",
    ]
    static let officialHints = ["公式", "official", "オフィシャル", "公演", "ライブ", "ミュージカル"]
    static let officialHostHints = [
        "tohostage.com", "umegei.com", "horipro-stage.jp", "horipro.co.jp", "stage.co.jp", "marv.jp", "tbs.co.jp",
        "parco-play.com",
    ]
    static let ticketLinkHints = [
        "ticket", "チケット", "券", "抽選", "先行", "受付", "申込", "発売", "pia", "eplus", "ローソン", "lawson", "l-tike",
        "rakuten", "ticketboard", "ticket board", "cnplayguide", "cnプレイガイド",
    ]
    static let roundContextHints = [
        "受付期間", "申込期間", "申込み期間", "申込受付期間", "抽選申込期間", "抽選受付期間", "当落", "当選発表", "抽選結果", "結果発表",
        "入金", "支払", "支払い", "支払期限", "入金締切", "一般発売", "発売日", "発売開始",
    ]
    static let roundLabelPatterns = [
        #"第?\s*([0-9０-９一二三四五六七八九十]+)\s*次\s*(?:抽選)?\s*先行"#,
        #"([0-9０-９]+)\s*次\s*プレ(?:オーダー|リクエスト)"#,
        #"(?:オフィシャル|公式|ファンクラブ|FC|ぴあ|e\+|ローソン)?\s*(?:抽選|先行|プレオーダー)"#,
        #"一般発売"#,
        #"(?:CN|Rakuten|Ticket\s*Board|楽天|チケットボード|CNプレイガイド)?\s*(?:抽選|先行|プレオーダー|プレリクエスト|先着先行)"#,
        #"先行先着販売"#,
        #"一般発売"#,
    ]
    static let dateToken = #"(?:20\d{2}[./-]\d{1,2}[./-]\d{1,2}|20\d{2}年\s*\d{1,2}月\s*\d{1,2}日|\d{1,2}[./-]\d{1,2}|\d{1,2}月\s*\d{1,2}日)"#
    static let rangeRE = PyRegex(
        "(?P<start>\(dateToken))(?:(?!\(dateToken)).){0,60}(?:[〜～~–—]|から)(?:(?!\(dateToken)).){0,60}(?P<end>\(dateToken))"
    )
    static let dateRE = PyRegex(dateToken)

    static let emptyStateMarkers = ["情報はありません", "情報がありません", "ただいま準備中", "準備中です", "coming soon"]
    static let searchURL = "https://duckduckgo.com/html/"
    static let bingSearchURL = "https://www.bing.com/search"

    static let notifyScopeArtistAll = "artist_all"
    static let notifyScopeEventAll = "event_all"
    static let notifyScopeEventLocation = "event_location"
    static let notifyScopeRound = "round"
    static let notifyScopes = [notifyScopeArtistAll, notifyScopeEventAll, notifyScopeEventLocation, notifyScopeRound]
    static let notifyChannels = ["feed", "email", "push", "slack", "discord", "line"]
    static let defaultNotifyChannels = "feed"
    static let defaultLeadDays = [7, 1, 0]
}

struct EngineSearchResult: Equatable {
    var title: String
    var url: String
    var snippet: String = ""
}

struct EngineLink: Equatable, Hashable {
    var label: String
    var url: String
}

struct EnginePage {
    var url: String
    var title: String
    var text: String
    var links: [EngineLink]
    var structuredData: [JSONValue] = []
    var discoveryLinks: [EngineLink] = []
}

struct EventInfo: Equatable {
    var keyword: String
    var officialPage: String?
    var title: String?
    var summary: String?
    var eventDates: [String]
    var venues: [String]
    var ticketLinks: [EngineLink]
    var ticketRules: [String] = []
    var ticketPrices: [String] = []
    var organizers: [String] = []
    var lineup: [String] = []
}

/// Port of the Python `TicketRound` dataclass (named to avoid clashing with
/// the app's API model of the same name).
struct EngineRound: Equatable, Codable {
    var source: String
    var url: String
    var name: String
    var lotteryStart: String? = nil
    var lotteryEnd: String? = nil
    var resultsDate: String? = nil
    var generalSaleDate: String? = nil
    var paymentDeadline: String? = nil
    var evidence: String = ""
    var roundNumber: Int? = nil
    var platform: String? = nil
    var applicationStartAt: String? = nil
    var applicationEndAt: String? = nil
    var paymentStartAt: String? = nil
    var paymentEndAt: String? = nil
    var tradeStartAt: String? = nil
    var tradeEndAt: String? = nil
    var confidence: Int = 50
    var status: String = "unknown"
    var roundType: String = "unknown"
    var membershipRequired: String = "unknown"
}

struct AppBlocks {
    var generalInfo: EventInfo
    var ticketInfo: [EngineRound]
}

// MARK: - Ordered JSON

/// A parsed JSON value that keeps object key order, so dumping it again and
/// Python-style `str()` give the same text as the Python engine.
indirect enum JSONValue: Equatable {
    case null
    case bool(Bool)
    case int(Int)
    case double(Double)
    case string(String)
    case array([JSONValue])
    case object([(String, JSONValue)])

    static func == (lhs: JSONValue, rhs: JSONValue) -> Bool {
        switch (lhs, rhs) {
        case (.null, .null): return true
        case let (.bool(a), .bool(b)): return a == b
        case let (.int(a), .int(b)): return a == b
        case let (.double(a), .double(b)): return a == b
        case let (.string(a), .string(b)): return a == b
        case let (.array(a), .array(b)): return a == b
        case let (.object(a), .object(b)):
            return a.count == b.count && zip(a, b).allSatisfy { $0.0 == $1.0 && $0.1 == $1.1 }
        default: return false
        }
    }

    subscript(key: String) -> JSONValue? {
        if case let .object(pairs) = self {
            // Python dicts keep the last duplicate key.
            return pairs.last(where: { $0.0 == key })?.1
        }
        return nil
    }

    var objectPairs: [(String, JSONValue)]? {
        if case let .object(pairs) = self { return pairs }
        return nil
    }

    var arrayValue: [JSONValue]? {
        if case let .array(items) = self { return items }
        return nil
    }

    /// Python truthiness.
    var isTruthy: Bool {
        switch self {
        case .null: return false
        case let .bool(value): return value
        case let .int(value): return value != 0
        case let .double(value): return value != 0
        case let .string(value): return !value.isEmpty
        case let .array(items): return !items.isEmpty
        case let .object(pairs): return !pairs.isEmpty
        }
    }

    /// Python `str(value)` for a JSON-decoded value.
    var pyStr: String {
        switch self {
        case let .string(value): return value
        default: return pyRepr
        }
    }

    /// Python `repr(value)` for a JSON-decoded value.
    var pyRepr: String {
        switch self {
        case .null: return "None"
        case let .bool(value): return value ? "True" : "False"
        case let .int(value): return String(value)
        case let .double(value): return JSONValue.pyFloatRepr(value)
        case let .string(value): return JSONValue.pyStringRepr(value)
        case let .array(items): return "[" + items.map(\.pyRepr).joined(separator: ", ") + "]"
        case let .object(pairs):
            var seen: [String: Int] = [:]
            var ordered: [(String, JSONValue)] = []
            for (key, value) in pairs {
                if let index = seen[key] { ordered[index].1 = value } else { seen[key] = ordered.count; ordered.append((key, value)) }
            }
            return "{" + ordered.map { "\(JSONValue.pyStringRepr($0.0)): \($0.1.pyRepr)" }.joined(separator: ", ") + "}"
        }
    }

    /// `json.dumps(value, ensure_ascii=False, separators=(",", ":"))`.
    var compactDump: String {
        switch self {
        case .null: return "null"
        case let .bool(value): return value ? "true" : "false"
        case let .int(value): return String(value)
        case let .double(value): return JSONValue.pyFloatRepr(value)
        case let .string(value): return JSONValue.jsonQuote(value)
        case let .array(items): return "[" + items.map(\.compactDump).joined(separator: ",") + "]"
        case let .object(pairs):
            var seen: [String: Int] = [:]
            var ordered: [(String, JSONValue)] = []
            for (key, value) in pairs {
                if let index = seen[key] { ordered[index].1 = value } else { seen[key] = ordered.count; ordered.append((key, value)) }
            }
            return "{" + ordered.map { JSONValue.jsonQuote($0.0) + ":" + $0.1.compactDump }.joined(separator: ",") + "}"
        }
    }

    static func pyFloatRepr(_ value: Double) -> String {
        if value.isNaN { return "NaN" }
        if value.isInfinite { return value < 0 ? "-Infinity" : "Infinity" }
        if value == value.rounded(), abs(value) < 1e16 { return String(format: "%.1f", value) }
        return "\(value)"
    }

    static func jsonQuote(_ value: String) -> String {
        var out = "\""
        for scalar in value.unicodeScalars {
            switch scalar {
            case "\"": out += "\\\""
            case "\\": out += "\\\\"
            case "\n": out += "\\n"
            case "\r": out += "\\r"
            case "\t": out += "\\t"
            case "\u{08}": out += "\\b"
            case "\u{0C}": out += "\\f"
            default:
                if scalar.value < 0x20 {
                    out += String(format: "\\u%04x", scalar.value)
                } else {
                    out.unicodeScalars.append(scalar)
                }
            }
        }
        return out + "\""
    }

    static func pyStringRepr(_ value: String) -> String {
        let useDouble = value.contains("'") && !value.contains("\"")
        let quote: Character = useDouble ? "\"" : "'"
        var out = String(quote)
        for scalar in value.unicodeScalars {
            switch scalar {
            case "\\": out += "\\\\"
            case "\n": out += "\\n"
            case "\r": out += "\\r"
            case "\t": out += "\\t"
            default:
                if Character(scalar) == quote {
                    out += "\\\(quote)"
                } else if scalar.value < 0x20 || scalar.value == 0x7F {
                    out += String(format: "\\x%02x", scalar.value)
                } else {
                    out.unicodeScalars.append(scalar)
                }
            }
        }
        out.append(quote)
        return out
    }
}

/// A small JSON parser that keeps object key order (JSONSerialization does not).
struct OrderedJSONParser {
    private let scalars: [Unicode.Scalar]
    private var index = 0

    static func parse(_ text: String) -> JSONValue? {
        var parser = OrderedJSONParser(scalars: Array(text.unicodeScalars))
        parser.skipWhitespace()
        guard let value = parser.parseValue() else { return nil }
        parser.skipWhitespace()
        return parser.index == parser.scalars.count ? value : nil
    }

    private init(scalars: [Unicode.Scalar]) {
        self.scalars = scalars
    }

    private var current: Unicode.Scalar? { index < scalars.count ? scalars[index] : nil }

    private mutating func skipWhitespace() {
        while let scalar = current, scalar == " " || scalar == "\n" || scalar == "\r" || scalar == "\t" { index += 1 }
    }

    private mutating func parseValue() -> JSONValue? {
        guard let scalar = current else { return nil }
        switch scalar {
        case "{": return parseObject()
        case "[": return parseArray()
        case "\"": return parseString().map(JSONValue.string)
        case "t": return consume("true") ? .bool(true) : nil
        case "f": return consume("false") ? .bool(false) : nil
        case "n": return consume("null") ? .null : nil
        case "N": return consume("NaN") ? .double(.nan) : nil
        case "I": return consume("Infinity") ? .double(.infinity) : nil
        default: return parseNumber()
        }
    }

    private mutating func consume(_ literal: String) -> Bool {
        let literalScalars = Array(literal.unicodeScalars)
        guard index + literalScalars.count <= scalars.count,
              Array(scalars[index..<index + literalScalars.count]) == literalScalars else { return false }
        index += literalScalars.count
        return true
    }

    private mutating func parseObject() -> JSONValue? {
        index += 1
        var pairs: [(String, JSONValue)] = []
        skipWhitespace()
        if current == "}" { index += 1; return .object(pairs) }
        while true {
            skipWhitespace()
            guard current == "\"", let key = parseString() else { return nil }
            skipWhitespace()
            guard current == ":" else { return nil }
            index += 1
            skipWhitespace()
            guard let value = parseValue() else { return nil }
            pairs.append((key, value))
            skipWhitespace()
            if current == "," { index += 1; continue }
            if current == "}" { index += 1; return .object(pairs) }
            return nil
        }
    }

    private mutating func parseArray() -> JSONValue? {
        index += 1
        var items: [JSONValue] = []
        skipWhitespace()
        if current == "]" { index += 1; return .array(items) }
        while true {
            skipWhitespace()
            guard let value = parseValue() else { return nil }
            items.append(value)
            skipWhitespace()
            if current == "," { index += 1; continue }
            if current == "]" { index += 1; return .array(items) }
            return nil
        }
    }

    private mutating func parseString() -> String? {
        index += 1
        var out = String.UnicodeScalarView()
        while let scalar = current {
            index += 1
            if scalar == "\"" { return String(out) }
            if scalar == "\\" {
                guard let escaped = current else { return nil }
                index += 1
                switch escaped {
                case "\"": out.append("\"")
                case "\\": out.append("\\")
                case "/": out.append("/")
                case "b": out.append("\u{08}")
                case "f": out.append("\u{0C}")
                case "n": out.append("\n")
                case "r": out.append("\r")
                case "t": out.append("\t")
                case "u":
                    guard let high = parseHex4() else { return nil }
                    if (0xD800...0xDBFF).contains(high), current == "\\", index + 1 < scalars.count, scalars[index + 1] == "u" {
                        let saved = index
                        index += 2
                        if let low = parseHex4(), (0xDC00...0xDFFF).contains(low) {
                            let combined = 0x10000 + ((high - 0xD800) << 10) + (low - 0xDC00)
                            if let value = Unicode.Scalar(combined) { out.append(value) }
                            continue
                        }
                        index = saved
                    }
                    // Python keeps lone surrogates; Swift cannot, so use U+FFFD.
                    out.append(Unicode.Scalar(high) ?? "\u{FFFD}")
                default:
                    return nil
                }
            } else {
                // Python's json (strict) rejects raw control characters.
                if scalar.value < 0x20 { return nil }
                out.append(scalar)
            }
        }
        return nil
    }

    private mutating func parseHex4() -> UInt32? {
        guard index + 4 <= scalars.count else { return nil }
        var value: UInt32 = 0
        for _ in 0..<4 {
            guard let digit = UInt32(String(scalars[index]), radix: 16) else { return nil }
            value = value * 16 + digit
            index += 1
        }
        return value
    }

    private mutating func parseNumber() -> JSONValue? {
        let start = index
        if current == "-" { index += 1 }
        if current == "I" { return consume("Infinity") ? .double(-.infinity) : nil }
        guard let first = current, ("0"..."9").contains(first) else { return nil }
        if first == "0" {
            index += 1
        } else {
            while let scalar = current, ("0"..."9").contains(scalar) { index += 1 }
        }
        var isFloat = false
        if current == "." {
            let dot = index
            index += 1
            guard let next = current, ("0"..."9").contains(next) else { index = dot; return finishNumber(start, isFloat) }
            isFloat = true
            while let scalar = current, ("0"..."9").contains(scalar) { index += 1 }
        }
        if current == "e" || current == "E" {
            let mark = index
            index += 1
            if current == "+" || current == "-" { index += 1 }
            if let next = current, ("0"..."9").contains(next) {
                isFloat = true
                while let scalar = current, ("0"..."9").contains(scalar) { index += 1 }
            } else {
                index = mark
            }
        }
        return finishNumber(start, isFloat)
    }

    private func finishNumber(_ start: Int, _ isFloat: Bool) -> JSONValue? {
        let text = String(String.UnicodeScalarView(scalars[start..<index]))
        if !isFloat, let value = Int(text) { return .int(value) }
        return Double(text).map(JSONValue.double)
    }
}
