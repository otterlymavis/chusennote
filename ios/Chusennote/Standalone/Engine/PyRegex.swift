import Foundation

/// A thin layer over NSRegularExpression that behaves like the parts of
/// Python's `re` the extraction engine uses. Offsets are UTF-16 code units
/// (NSString indexing) throughout the engine; for Japanese and Latin text that
/// matches Python's code-point offsets, and only differs inside emoji.
struct PyRegex {
    let regex: NSRegularExpression

    private static var cache: [String: NSRegularExpression] = [:]
    private static let cacheLock = NSLock()

    /// `pattern` uses Python syntax; `(?P<name>…)` groups are converted.
    init(_ pattern: String, ignoreCase: Bool = false, dotAll: Bool = false) {
        let converted = pattern.replacingOccurrences(of: "(?P<", with: "(?<")
        let key = "\(ignoreCase ? 1 : 0)\(dotAll ? 1 : 0)\(converted)"
        PyRegex.cacheLock.lock()
        defer { PyRegex.cacheLock.unlock() }
        if let cached = PyRegex.cache[key] {
            regex = cached
            return
        }
        var options: NSRegularExpression.Options = []
        if ignoreCase { options.insert(.caseInsensitive) }
        if dotAll { options.insert(.dotMatchesLineSeparators) }
        do {
            regex = try NSRegularExpression(pattern: converted, options: options)
        } catch {
            preconditionFailure("Invalid engine regex \(converted): \(error)")
        }
        PyRegex.cache[key] = regex
    }

    private init(compiled: NSRegularExpression) {
        regex = compiled
    }

    /// nil for a pattern ICU rejects (Python's `re.error` path).
    static func compile(_ pattern: String, ignoreCase: Bool = false) -> PyRegex? {
        let converted = pattern.replacingOccurrences(of: "(?P<", with: "(?<")
        let key = "\(ignoreCase ? 1 : 0)0\(converted)"
        cacheLock.lock()
        defer { cacheLock.unlock() }
        if let cached = cache[key] { return PyRegex(compiled: cached) }
        guard let compiled = try? NSRegularExpression(
            pattern: converted, options: ignoreCase ? [.caseInsensitive] : []
        ) else { return nil }
        cache[key] = compiled
        return PyRegex(compiled: compiled)
    }

    static func escape(_ value: String) -> String {
        NSRegularExpression.escapedPattern(for: value)
    }

    func search(_ text: String, from start: Int = 0) -> PyMatch? {
        let ns = text as NSString
        guard start <= ns.length else { return nil }
        let range = NSRange(location: start, length: ns.length - start)
        // Like Python's `pattern.search(text, pos)`, lookbehind and `^`/`\b`
        // still see the text before `pos`.
        return regex.firstMatch(in: text, options: [.withTransparentBounds, .withoutAnchoringBounds], range: range)
            .map { PyMatch(result: $0, text: ns) }
    }

    /// Python `re.match`: anchored at `start`.
    func match(_ text: String, from start: Int = 0) -> PyMatch? {
        let ns = text as NSString
        guard start <= ns.length else { return nil }
        let range = NSRange(location: start, length: ns.length - start)
        return regex.firstMatch(
            in: text, options: [.anchored, .withTransparentBounds, .withoutAnchoringBounds], range: range
        ).map { PyMatch(result: $0, text: ns) }
    }

    func fullMatch(_ text: String) -> Bool {
        guard let found = match(text) else { return false }
        return found.end == (text as NSString).length
    }

    func finditer(_ text: String) -> [PyMatch] {
        let ns = text as NSString
        return regex.matches(in: text, options: [], range: NSRange(location: 0, length: ns.length))
            .map { PyMatch(result: $0, text: ns) }
    }

    func findall(_ text: String) -> [String] {
        finditer(text).map { $0.group(0) }
    }

    func sub(_ text: String, _ replacement: (PyMatch) -> String) -> String {
        let ns = text as NSString
        var output = ""
        var last = 0
        for found in finditer(text) {
            output += ns.substring(with: NSRange(location: last, length: found.start - last))
            output += replacement(found)
            last = found.end
        }
        output += ns.substring(from: last)
        return output
    }

    func sub(_ text: String, with replacement: String) -> String {
        sub(text) { _ in replacement }
    }

    /// Python `re.split` for patterns without capture groups.
    func split(_ text: String) -> [String] {
        let ns = text as NSString
        var parts: [String] = []
        var last = 0
        // Python 3.7+ also splits on empty matches (e.g. a lookahead); callers
        // drop the empty pieces that produces.
        for found in finditer(text) where found.start >= last {
            parts.append(ns.substring(with: NSRange(location: last, length: found.start - last)))
            last = found.end
        }
        parts.append(ns.substring(from: last))
        return parts
    }
}

struct PyMatch {
    let result: NSTextCheckingResult
    let text: NSString

    var start: Int { result.range.location }
    var end: Int { result.range.location + result.range.length }

    func group(_ index: Int = 0) -> String {
        let range = result.range(at: index)
        guard range.location != NSNotFound else { return "" }
        return text.substring(with: range)
    }

    func group(_ name: String) -> String {
        let range = result.range(withName: name)
        guard range.location != NSNotFound else { return "" }
        return text.substring(with: range)
    }

    func hasGroup(_ name: String) -> Bool {
        result.range(withName: name).location != NSNotFound
    }

    func start(_ name: String) -> Int { result.range(withName: name).location }
    func end(_ name: String) -> Int {
        let range = result.range(withName: name)
        return range.location + range.length
    }
}

// MARK: - Python-style string helpers on UTF-16 offsets

extension String {
    var u16Count: Int { (self as NSString).length }

    /// Python slice `self[start:end]` with clamping, on UTF-16 offsets.
    func slice(_ start: Int, _ end: Int? = nil) -> String {
        let ns = self as NSString
        let length = ns.length
        let lower = Swift.max(0, Swift.min(start < 0 ? length + start : start, length))
        let upperRaw = end ?? length
        let upper = Swift.max(lower, Swift.min(upperRaw < 0 ? length + upperRaw : upperRaw, length))
        return ns.substring(with: NSRange(location: lower, length: upper - lower))
    }

    /// Python `str.find`: UTF-16 offset or -1.
    func pyFind(_ needle: String, from start: Int = 0) -> Int {
        let ns = self as NSString
        guard start <= ns.length else { return -1 }
        if needle.isEmpty { return start }
        let range = ns.range(of: needle, options: [.literal], range: NSRange(location: start, length: ns.length - start))
        return range.location == NSNotFound ? -1 : range.location
    }

    func pyContains(_ needle: String) -> Bool {
        needle.isEmpty || (self as NSString).range(of: needle, options: .literal).location != NSNotFound
    }

    /// Python `str.strip(chars)`.
    func pyStrip(_ characters: String) -> String {
        let set = Set(characters.unicodeScalars)
        var scalars = Array(unicodeScalars)
        while let first = scalars.first, set.contains(first) { scalars.removeFirst() }
        while let last = scalars.last, set.contains(last) { scalars.removeLast() }
        return String(String.UnicodeScalarView(scalars))
    }

    func pyRStrip(_ characters: String) -> String {
        let set = Set(characters.unicodeScalars)
        var scalars = Array(unicodeScalars)
        while let last = scalars.last, set.contains(last) { scalars.removeLast() }
        return String(String.UnicodeScalarView(scalars))
    }

    /// Python `str.lower()` (close enough for the ASCII/CJK text handled here).
    var pyLower: String { lowercased() }

    /// `value[:count]`: Python slices count code points, so an emoji is
    /// never cut in half the way a UTF-16 slice could.
    func pyPrefix(_ count: Int) -> String {
        String(String.UnicodeScalarView(unicodeScalars.prefix(max(0, count))))
    }

    /// Python `str.isdigit()` for a non-empty string.
    var pyIsDigit: Bool {
        !isEmpty && unicodeScalars.allSatisfy { $0.properties.numericType == .decimal || $0.properties.numericType == .digit }
    }

    /// Python `int()` of a digit string, including full-width digits.
    var pyInt: Int? {
        guard pyIsDigit else { return nil }
        var value = 0
        for character in self {
            guard let digit = character.wholeNumberValue else { return nil }
            value = value * 10 + digit
        }
        return value
    }

    func pyStartsWith(_ prefixes: [String]) -> Bool {
        prefixes.contains { hasPrefix($0) }
    }

    func removingPrefix(_ prefix: String) -> String {
        hasPrefix(prefix) ? String(dropFirst(prefix.count)) : self
    }
}

/// Python's `str.isspace()` for one scalar.
func pyIsSpace(_ scalar: Unicode.Scalar) -> Bool {
    switch scalar.value {
    case 0x09...0x0D, 0x1C...0x20, 0x85, 0xA0, 0x1680, 0x2000...0x200A, 0x2028, 0x2029, 0x202F, 0x205F, 0x3000:
        return true
    default:
        return false
    }
}

/// Ordered de-duplication, like `dict.fromkeys(values)`.
func orderedUnique<T: Hashable>(_ values: [T]) -> [T] {
    var seen = Set<T>()
    return values.filter { seen.insert($0).inserted }
}
