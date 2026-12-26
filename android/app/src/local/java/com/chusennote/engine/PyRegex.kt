package com.chusennote.engine

import java.util.concurrent.ConcurrentHashMap
import java.util.regex.Matcher
import java.util.regex.Pattern
import java.util.regex.PatternSyntaxException

/**
 * A thin layer over java.util.regex that behaves like the parts of Python's
 * `re` the extraction engine uses. Offsets are UTF-16 code units throughout
 * the engine; for Japanese and Latin text that matches Python's code-point
 * offsets, and only differs inside emoji.
 */
class PyRegex private constructor(val pattern: Pattern) {

    constructor(source: String, ignoreCase: Boolean = false, dotAll: Boolean = false) :
        this(compilePattern(source, ignoreCase, dotAll) ?: error("Invalid engine regex $source"))

    fun search(text: String, from: Int = 0): PyMatch? {
        if (from > text.length) return null
        val matcher = region(text, from)
        return if (matcher.find()) PyMatch(matcher.toMatchResult(), text, names) else null
    }

    /** Python `re.match`: anchored at `from`. */
    fun match(text: String, from: Int = 0): PyMatch? {
        if (from > text.length) return null
        val matcher = region(text, from)
        return if (matcher.lookingAt()) PyMatch(matcher.toMatchResult(), text, names) else null
    }

    fun fullMatch(text: String): Boolean {
        val found = match(text) ?: return false
        return found.end == text.length
    }

    fun finditer(text: String): List<PyMatch> {
        val matcher = pattern.matcher(text)
        val out = ArrayList<PyMatch>()
        while (matcher.find()) out.add(PyMatch(matcher.toMatchResult(), text, names))
        return out
    }

    fun findall(text: String): List<String> = finditer(text).map { it.group(0) }

    fun sub(text: String, replacement: (PyMatch) -> String): String {
        val out = StringBuilder()
        var last = 0
        for (found in finditer(text)) {
            out.append(text, last, found.start)
            out.append(replacement(found))
            last = found.end
        }
        out.append(text, last, text.length)
        return out.toString()
    }

    fun sub(text: String, with: String): String = sub(text) { with }

    /** Python `re.split` for patterns without capture groups. */
    fun split(text: String): List<String> {
        val parts = ArrayList<String>()
        var last = 0
        for (found in finditer(text)) {
            if (found.start < last) continue
            parts.add(text.substring(last, found.start))
            last = found.end
        }
        parts.add(text.substring(last))
        return parts
    }

    private val names: Map<String, Int> by lazy { namedGroups(pattern) }

    private fun region(text: String, from: Int): Matcher {
        // Like Python's `pattern.search(text, pos)`, lookbehind and `^`/`\b`
        // still see the text before `pos`.
        return pattern.matcher(text).region(from, text.length)
            .useTransparentBounds(true).useAnchoringBounds(false)
    }

    companion object {
        private val cache = ConcurrentHashMap<String, Pattern>()
        private val namedGroup = Regex("""\(\?P<([A-Za-z_][A-Za-z0-9_]*)>""")
        private val namedBackref = Regex("""\(\?P=([A-Za-z_][A-Za-z0-9_]*)\)""")

        /** Java group names allow only letters and digits. */
        fun javaName(name: String): String = name.replace("_", "")

        private fun compilePattern(source: String, ignoreCase: Boolean, dotAll: Boolean): Pattern? {
            val named = namedBackref.replace(namedGroup.replace(source) { "(?<${javaName(it.groupValues[1])}>" }) {
                "\\k<${javaName(it.groupValues[1])}>"
            }
            val converted = pythonClasses(named)
            val key = "${if (ignoreCase) 1 else 0}${if (dotAll) 1 else 0}$converted"
            cache[key]?.let { return it }
            // UNIX_LINES: only "\n" ends a line, as in Python. (Android's ICU
            // regex rejects UNICODE_CHARACTER_CLASS; pythonClasses spells the
            // Unicode classes out instead.)
            var flags = Pattern.UNIX_LINES
            if (ignoreCase) flags = flags or Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE
            if (dotAll) flags = flags or Pattern.DOTALL
            val compiled = try {
                Pattern.compile(converted, flags)
            } catch (_: PatternSyntaxException) {
                return null
            }
            cache[key] = compiled
            return compiled
        }

        // Python 3 str classes, spelled with properties both the JVM and
        // Android's ICU engine read the same way: \w is str.isalnum() or "_"
        // (no combining marks), \s is str.isspace(), \d is a decimal digit.
        private const val WORD = """\p{L}\p{N}_"""
        private const val SPACE = """\t\n\x{0B}\f\r\x{1C}-\x{1F}\x{85}\p{Z}"""
        private const val DIGIT = """\p{Nd}"""

        /** Rewrites \d \w \s \b (and their negations) so they match as in Python. */
        fun pythonClasses(source: String): String {
            val out = StringBuilder()
            var index = 0
            var classDepth = 0
            while (index < source.length) {
                val ch = source[index]
                if (ch == '\\' && index + 1 < source.length) {
                    val next = source[index + 1]
                    val inClass = classDepth > 0
                    val replacement = when (next) {
                        'd' -> if (inClass) DIGIT else "[$DIGIT]"
                        'D' -> "\\P{Nd}"
                        'w' -> if (inClass) WORD else "[$WORD]"
                        'W' -> "[^$WORD]"
                        's' -> if (inClass) SPACE else "[$SPACE]"
                        'S' -> "[^$SPACE]"
                        'b' -> if (inClass) "\\x{08}" else "(?:(?<=[$WORD])(?![$WORD])|(?<![$WORD])(?=[$WORD]))"
                        'B' -> "(?:(?<=[$WORD])(?=[$WORD])|(?<![$WORD])(?![$WORD]))"
                        else -> null
                    }
                    if (replacement != null) out.append(replacement) else out.append(ch).append(next)
                    index += 2
                    continue
                }
                when {
                    // Python classes do not nest, and "&&" is not intersection.
                    classDepth > 0 && ch == '[' -> out.append("\\[")
                    classDepth > 0 && ch == '&' -> out.append("\\&")
                    ch == '[' -> {
                        classDepth += 1
                        out.append(ch)
                        // A "]" first in a class (after an optional "^") is literal.
                        if (index + 1 < source.length && source[index + 1] == '^') {
                            out.append('^')
                            index += 1
                        }
                        if (index + 1 < source.length && source[index + 1] == ']') {
                            out.append("\\]")
                            index += 1
                        }
                    }
                    ch == ']' -> {
                        if (classDepth > 0) classDepth -= 1
                        out.append(ch)
                    }
                    else -> out.append(ch)
                }
                index += 1
            }
            return out.toString()
        }

        /** null for a pattern Java rejects (Python's `re.error` path). */
        fun compile(source: String, ignoreCase: Boolean = false): PyRegex? =
            compilePattern(source, ignoreCase, false)?.let { PyRegex(it) }

        /** Python `re.escape`. */
        fun escape(value: String): String {
            val out = StringBuilder()
            for (ch in value) {
                if (ch.isLetterOrDigit() && ch.code < 128 || ch == '_' || ch.code >= 128) out.append(ch)
                else out.append('\\').append(ch)
            }
            return out.toString()
        }

        private fun namedGroups(pattern: Pattern): Map<String, Int> {
            // Pattern.namedGroups() is Java 20+ only; parse the source instead.
            val map = HashMap<String, Int>()
            val source = pattern.pattern()
            var index = 0
            var group = 0
            var inClass = false
            while (index < source.length) {
                val ch = source[index]
                when {
                    ch == '\\' -> { index += 2; continue }
                    inClass -> if (ch == ']') inClass = false
                    ch == '[' -> inClass = true
                    ch == '(' -> {
                        if (index + 1 < source.length && source[index + 1] == '?') {
                            if (index + 2 < source.length && source[index + 2] == '<' &&
                                index + 3 < source.length && source[index + 3] != '=' && source[index + 3] != '!'
                            ) {
                                group += 1
                                val close = source.indexOf('>', index)
                                map[source.substring(index + 3, close)] = group
                            }
                        } else {
                            group += 1
                        }
                    }
                }
                index += 1
            }
            return map
        }
    }
}

class PyMatch(private val result: java.util.regex.MatchResult, val text: String, private val names: Map<String, Int>) {
    val start: Int get() = result.start()
    val end: Int get() = result.end()

    fun group(index: Int = 0): String = result.group(index) ?: ""

    fun startOf(index: Int): Int = result.start(index)

    fun group(name: String): String {
        val index = names[PyRegex.javaName(name)] ?: return ""
        return result.group(index) ?: ""
    }

    fun hasGroup(name: String): Boolean {
        val index = names[PyRegex.javaName(name)] ?: return false
        return result.start(index) >= 0
    }

    fun start(name: String): Int = names[PyRegex.javaName(name)]?.let { result.start(it) } ?: -1
    fun end(name: String): Int = names[PyRegex.javaName(name)]?.let { result.end(it) } ?: -1
}

// MARK: - Python-style string helpers on UTF-16 offsets

/** Python slice `this[start:end]` with clamping. */
fun String.slice(start: Int, end: Int? = null): String {
    val length = this.length
    val lower = maxOf(0, minOf(if (start < 0) length + start else start, length))
    val upperRaw = end ?: length
    val upper = maxOf(lower, minOf(if (upperRaw < 0) length + upperRaw else upperRaw, length))
    return substring(lower, upper)
}

/** Python `str.find`: offset or -1. */
fun String.pyFind(needle: String, from: Int = 0): Int {
    if (from > length) return -1
    if (needle.isEmpty()) return from
    return indexOf(needle, from)
}

fun String.pyContains(needle: String): Boolean = needle.isEmpty() || contains(needle)

/** Python `str.strip(chars)`. */
fun String.pyStrip(chars: String): String {
    val set = chars.codePoints().toArray().toSet()
    val points = codePoints().toArray()
    var lo = 0
    var hi = points.size
    while (lo < hi && points[lo] in set) lo++
    while (hi > lo && points[hi - 1] in set) hi--
    return String(points, lo, hi - lo)
}

fun String.pyRStrip(chars: String): String {
    val set = chars.codePoints().toArray().toSet()
    val points = codePoints().toArray()
    var hi = points.size
    while (hi > 0 && points[hi - 1] in set) hi--
    return String(points, 0, hi)
}

/** Python `str.lower()` (close enough for the ASCII/CJK text handled here). */
val String.pyLower: String get() = lowercase(java.util.Locale.ROOT)

/** `value[:count]` counting code points. */
fun String.pyPrefix(count: Int): String {
    if (count <= 0) return ""
    val points = codePointCount(0, length)
    if (points <= count) return this
    return substring(0, offsetByCodePoints(0, count))
}

/** Number of code points, like Python `len()`. */
val String.pyLen: Int get() = codePointCount(0, length)

/** Python `str.isdigit()` for a non-empty string. */
val String.pyIsDigit: Boolean
    get() = isNotEmpty() && codePoints().allMatch { Character.getType(it) == Character.DECIMAL_DIGIT_NUMBER.toInt() || isDigitOther(it) }

private fun isDigitOther(codePoint: Int): Boolean =
    // Superscripts and circled digits count as digits in Python.
    codePoint == 0xB2 || codePoint == 0xB3 || codePoint == 0xB9 ||
        (codePoint in 0x2070..0x2079 && codePoint != 0x2071 && codePoint != 0x2072 && codePoint != 0x2073) ||
        codePoint in 0x2080..0x2089 || codePoint in 0x2460..0x2468 || codePoint in 0x2474..0x247C ||
        codePoint in 0x2488..0x2490 || codePoint == 0x24EA || codePoint in 0x24F5..0x24FD || codePoint == 0x24FF ||
        codePoint in 0x2776..0x277E || codePoint in 0x2780..0x2788 || codePoint in 0x278A..0x2792

/** Python `int()` of a decimal digit string, including full-width digits. */
val String.pyInt: Int?
    get() {
        if (isEmpty()) return null
        var value = 0L
        for (point in codePoints().toArray()) {
            if (Character.getType(point) != Character.DECIMAL_DIGIT_NUMBER.toInt()) return null
            value = value * 10 + Character.digit(point, 10)
            if (value > Int.MAX_VALUE) return null
        }
        return value.toInt()
    }

fun String.removingPrefix(prefix: String): String = if (startsWith(prefix)) substring(prefix.length) else this

/** Python's `str.isspace()` for one code point. */
fun pyIsSpace(point: Int): Boolean = when (point) {
    in 0x09..0x0D, in 0x1C..0x20, 0x85, 0xA0, 0x1680, in 0x2000..0x200A, 0x2028, 0x2029, 0x202F, 0x205F, 0x3000 -> true
    else -> false
}

/** Python `str.strip()`. */
fun String.pyTrim(): String {
    val points = codePoints().toArray()
    var lo = 0
    var hi = points.size
    while (lo < hi && pyIsSpace(points[lo])) lo++
    while (hi > lo && pyIsSpace(points[hi - 1])) hi--
    return String(points, lo, hi - lo)
}

/** Ordered de-duplication, like `dict.fromkeys(values)`. */
fun <T> orderedUnique(values: List<T>): List<T> = LinkedHashSet(values).toList()

/** Python's default string ordering: by code point. */
fun pyCompare(lhs: String, rhs: String): Int {
    var i = 0
    var j = 0
    while (i < lhs.length && j < rhs.length) {
        val a = lhs.codePointAt(i)
        val b = rhs.codePointAt(j)
        if (a != b) return a.compareTo(b)
        i += Character.charCount(a)
        j += Character.charCount(b)
    }
    return (lhs.length - i).compareTo(rhs.length - j)
}

fun pyLess(lhs: String, rhs: String): Boolean = pyCompare(lhs, rhs) < 0

val PyStringComparator: Comparator<String> = Comparator { a, b -> pyCompare(a, b) }
