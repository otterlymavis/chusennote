import Foundation

/// A calendar date without time or zone, like Python's `datetime.date`.
struct SimpleDate: Comparable, Hashable, CustomStringConvertible {
    let year: Int
    let month: Int
    let day: Int

    /// Returns nil for impossible dates, like Python raising ValueError.
    init?(year: Int, month: Int, day: Int) {
        guard (1...9999).contains(year), (1...12).contains(month),
              (1...SimpleDate.daysIn(month: month, year: year)).contains(day) else { return nil }
        self.year = year
        self.month = month
        self.day = day
    }

    static func isLeap(_ year: Int) -> Bool {
        year % 4 == 0 && (year % 100 != 0 || year % 400 == 0)
    }

    static func daysIn(month: Int, year: Int) -> Int {
        switch month {
        case 2: return isLeap(year) ? 29 : 28
        case 4, 6, 9, 11: return 30
        default: return 31
        }
    }

    /// Python `date.toordinal()` (0001-01-01 is day 1).
    var ordinal: Int {
        let y = year - 1
        var days = y * 365 + y / 4 - y / 100 + y / 400
        for m in 1..<month { days += SimpleDate.daysIn(month: m, year: year) }
        return days + day
    }

    init(ordinal: Int) {
        var remaining = ordinal
        var year = 1
        // 400-year cycles of 146097 days.
        let cycles = (remaining - 1) / 146_097
        year += cycles * 400
        remaining -= cycles * 146_097
        while true {
            let length = SimpleDate.isLeap(year) ? 366 : 365
            if remaining <= length { break }
            remaining -= length
            year += 1
        }
        var month = 1
        while remaining > SimpleDate.daysIn(month: month, year: year) {
            remaining -= SimpleDate.daysIn(month: month, year: year)
            month += 1
        }
        self.year = year
        self.month = month
        self.day = remaining
    }

    func adding(days: Int) -> SimpleDate { SimpleDate(ordinal: ordinal + days) }

    func days(until other: SimpleDate) -> Int { other.ordinal - ordinal }

    var iso: String { String(format: "%04d-%02d-%02d", year, month, day) }
    var description: String { iso }

    /// `date.fromisoformat(value[:10])` (strict YYYY-MM-DD, as in Python 3.9).
    static func parseISO(_ value: String?) -> SimpleDate? {
        guard let value, !value.isEmpty else { return nil }
        let head = value.slice(0, 10)
        let parts = head.split(separator: "-", omittingEmptySubsequences: false)
        guard head.u16Count == 10, parts.count == 3, parts[0].count == 4, parts[1].count == 2, parts[2].count == 2,
              parts.allSatisfy({ $0.allSatisfy { $0.isASCII && $0.isNumber } }),
              let year = Int(parts[0]), let month = Int(parts[1]), let day = Int(parts[2]) else { return nil }
        return SimpleDate(year: year, month: month, day: day)
    }

    static func < (lhs: SimpleDate, rhs: SimpleDate) -> Bool { lhs.ordinal < rhs.ordinal }
}

/// The engine's notion of "today"; tests pin it to the day goldens were recorded.
enum EngineClock {
    nonisolated(unsafe) static var override: SimpleDate?

    static var today: SimpleDate {
        if let override { return override }
        let components = Calendar.current.dateComponents([.year, .month, .day], from: Date())
        return SimpleDate(year: components.year!, month: components.month!, day: components.day!)!
    }

    /// Today in Japan (no daylight saving), for days that ticket sites state in Japan time.
    static var todayInJapan: SimpleDate {
        if let override { return override }
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = TimeZone(secondsFromGMT: 9 * 3600)!
        let components = calendar.dateComponents([.year, .month, .day], from: Date())
        return SimpleDate(year: components.year!, month: components.month!, day: components.day!)!
    }

    /// UTC timestamp like Python `utc_now_iso()`.
    static func nowISO() -> String {
        let formatter = ISO8601DateFormatter()
        formatter.formatOptions = [.withInternetDateTime]
        formatter.timeZone = TimeZone(identifier: "UTC")
        return formatter.string(from: Date()).replacingOccurrences(of: "Z", with: "+00:00")
    }
}

/// Python's default string ordering: by code point.
func pyLess(_ lhs: String, _ rhs: String) -> Bool {
    lhs.unicodeScalars.lexicographicallyPrecedes(rhs.unicodeScalars)
}
