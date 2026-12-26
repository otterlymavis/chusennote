import Foundation

// Port of the discovery half of chusennote/pipeline.py: keyword -> search ->
// official pages -> event info + ticket rounds. Persistence lives in
// LocalStore; this file never touches it.

struct EnginePipeline: Sendable {
    var network: EngineNetwork
    var searchConfig: SearchAPIConfig?

    static let siteDiscoveryHints = [
        "ticket", "live", "tour", "schedule", "event", "news", "information",
        "チケット", "公演", "ライブ", "ツアー", "スケジュール", "先行", "抽選", "発売",
    ]
    static let artistVenueLookupLimit = 6

    func fetchPage(_ url: String) async throws -> EnginePage {
        try Task.checkCancellation()
        return try await network.fetchPage(url)
    }

    /// Fetches pages concurrently, keeping input order; failures are nil.
    func fetchPages(_ urls: [String]) async -> [EnginePage?] {
        await withTaskGroup(of: (Int, EnginePage?).self) { group in
            for (index, url) in urls.enumerated() {
                group.addTask { (index, try? await fetchPage(url)) }
            }
            var pages = [EnginePage?](repeating: nil, count: urls.count)
            for await (index, page) in group { pages[index] = page }
            return pages
        }
    }

    func searchWeb(_ keyword: String, limit: Int = 8) async throws -> [EngineSearchResult] {
        try await EngineSearch.searchWeb(keyword, limit: limit, config: searchConfig, network: network)
    }

    func searchPia(_ keyword: String) async -> [PiaEvent] {
        await Pia.search(keyword, network: network)
    }

    func searchCN(_ keyword: String) async -> [CnEvent] {
        await CnPlayguide.search(keyword, network: network)
    }

    /// Candidate event pages: web results first, then matching events from
    /// the ticket sites searched directly (Pia, CN Playguide), up to half the
    /// list. The ticket sites are asked even when the web search fails.
    func searchEvents(_ keyword: String, limit: Int = 6) async throws -> [EngineSearchResult] {
        let share = max(1, limit / 2)
        let portalResults = Array(Self.interleave([
            Pia.searchResults(Pia.matchingEvents(keyword, await searchPia(keyword), limit: share)),
            CnPlayguide.searchResults(CnPlayguide.matchingEvents(keyword, await searchCN(keyword), limit: share)),
        ]).prefix(share))
        let webResults: [EngineSearchResult]
        do {
            webResults = try await searchWeb(keyword, limit: max(1, limit - portalResults.count))
        } catch is CancellationError {
            throw CancellationError()
        } catch {
            if !portalResults.isEmpty { return Array(portalResults.prefix(limit)) }
            throw error
        }
        let seen = Set(webResults.map(\.url))
        return Array((webResults + portalResults.filter { !seen.contains($0.url) }).prefix(limit))
    }

    /// Takes one from each list in turn, so every site gets a share.
    static func interleave(_ lists: [[EngineSearchResult]]) -> [EngineSearchResult] {
        var out: [EngineSearchResult] = []
        for index in 0..<(lists.map(\.count).max() ?? 0) {
            for items in lists where index < items.count { out.append(items[index]) }
        }
        return out
    }

    /// Adds CN Playguide events as ticket links and returns their rounds.
    func withCNListings(_ info: inout EventInfo, _ events: [CnEvent]) async -> [EngineRound] {
        guard !events.isEmpty else { return [] }
        let seenCodes = Set(info.ticketLinks.compactMap { CnPlayguide.eventCode($0.url) })
        info.ticketLinks += events
            .filter { CnPlayguide.eventCode($0.url).map { !seenCodes.contains($0) } ?? true }
            .map { EngineLink(label: CnPlayguide.label, url: $0.url) }
        return await CnPlayguide.eventRounds(events, network: network)
    }

    /// The CN Playguide listing of the event page at `url`, found by searching its title.
    func cnListingForPage(_ keyword: String, url: String) async -> [CnEvent] {
        guard let code = CnPlayguide.eventCode(url), !keyword.isEmpty else { return [] }
        return await searchCN(keyword).filter { CnPlayguide.eventCode($0.url) == code }
    }

    /// Adds Pia events as ticket links and returns their listed sale rounds.
    func withPiaListings(_ info: inout EventInfo, _ events: [PiaEvent]) -> [EngineRound] {
        guard !events.isEmpty else { return [] }
        let seen = Set(info.ticketLinks.map(\.url))
        let seenCodes = info.ticketLinks.reduce(into: Set<[String]>()) { $0.formUnion(Pia.eventCodes($1.url)) }
        info.ticketLinks += events
            .filter { !seen.contains($0.url) && Pia.eventCodes($0.url).isDisjoint(with: seenCodes) }
            .map { EngineLink(label: "チケットぴあ", url: $0.url) }
        return Pia.eventRounds(events)
    }

    /// The Pia listing of the event page at `url`, found by searching its title.
    func piaListingForPage(_ keyword: String, url: String) async -> [PiaEvent] {
        // The page may name the event by either code, so any code the listing uses counts.
        guard Pia.eventKey(url) != nil, !keyword.isEmpty else { return [] }
        let codes = Pia.eventCodes(url)
        return await searchPia(keyword).filter { !codes.isDisjoint(with: Pia.listedCodes($0)) }
    }

    // MARK: Site discovery (RSS/Atom/sitemap)

    static func samePublicSite(_ baseURL: String, _ candidateURL: String) -> Bool {
        guard candidateURL.unicodeScalars.count <= Engine.maxSourceValueLength, EngineURL.isPublicFetch(candidateURL),
              let base = try? PyURL.parse(baseURL), let candidate = try? PyURL.parse(candidateURL) else {
            return false
        }
        return base.hostname == candidate.hostname
    }

    static func siteDiscoveryManifests(_ page: EnginePage, limit: Int = 4) -> [String] {
        var links = page.discoveryLinks
        links += page.links.filter { link in
            let haystack = "\(link.label) \(link.url)".pyLower
            return ["sitemap", "rss", "atom", "/feed"].contains { haystack.pyContains($0) }
        }
        var manifests: [String] = []
        for link in links {
            if !manifests.contains(link.url) && samePublicSite(page.url, link.url) { manifests.append(link.url) }
            if manifests.count >= limit { break }
        }
        return manifests
    }

    func fetchSiteDiscoveryPages(_ page: EnginePage, keyword: String, limit: Int = 4) async -> [EnginePage] {
        var queue = Self.siteDiscoveryManifests(page)
        var seenManifests = Set<String>()
        var candidates: [EngineLink] = []
        while !queue.isEmpty && seenManifests.count < 6 && !Task.isCancelled {
            let manifestURL = queue.removeFirst()
            if !seenManifests.insert(manifestURL).inserted { continue }
            guard let xml = try? await network.requestHTML(manifestURL) else { continue }
            let (pages, nested) = EngineHTML.parseDiscoveryDocument(baseURL: manifestURL, xml: xml, limit: 1000)
            candidates += pages.filter { Self.samePublicSite(page.url, $0.url) }
            queue += nested.filter { !seenManifests.contains($0) && Self.samePublicSite(page.url, $0) }
        }

        var ranked: [(score: Int, index: Int, link: EngineLink)] = []
        var seenURLs: Set<String> = [page.url]
        for (index, link) in candidates.enumerated() where seenURLs.insert(link.url).inserted {
            let haystack = "\(link.label) \(PyQuote.unquote(link.url))"
            let lowered = haystack.pyLower
            let score = (EngineSearch.keywordMatchesText(keyword, haystack) ? 10 : 0)
                + Self.siteDiscoveryHints.filter { lowered.pyContains($0) }.count
            if score > 0 { ranked.append((score, index, link)) }
        }
        ranked.sort { $0.score != $1.score ? $0.score > $1.score : $0.index < $1.index }

        var discovered: [EnginePage] = []
        for item in ranked {
            if Task.isCancelled { break }
            guard let candidate = try? await fetchPage(item.link.url) else { continue }
            if EngineSearch.pageMatchesKeyword(keyword, candidate) { discovered.append(candidate) }
            if discovered.count >= limit { break }
        }
        return discovered
    }

    // MARK: Event blocks

    private func officialPages(_ keyword: String, results: [EngineSearchResult]) async -> [EnginePage] {
        let chosen = EngineSearch.chooseOfficialResults(results, keyword: keyword)
        var pages = await fetchPages(chosen.map(\.url)).compactMap { $0 }
            .filter { EngineSearch.pageMatchesKeyword(keyword, $0) }
        for page in pages {
            pages += await fetchSiteDiscoveryPages(page, keyword: keyword)
        }
        return pages
    }

    func buildBlocks(_ keyword: String, searchResults: [EngineSearchResult]? = nil) async throws -> AppBlocks {
        // Search engines often refuse automated requests; Pia can still find
        // the event, so a failed web search only fails the watch when Pia has nothing.
        var results: [EngineSearchResult] = []
        var searchError: Error?
        if let searchResults {
            results = searchResults
        } else {
            do {
                results = try await searchWeb(keyword)
            } catch is CancellationError {
                throw CancellationError()
            } catch {
                searchError = error
            }
        }
        let pages = await officialPages(keyword, results: results)
        let piaEvents = Pia.matchingEvents(keyword, await searchPia(keyword), strict: true)
        let cnEvents = CnPlayguide.matchingEvents(keyword, await searchCN(keyword), strict: true)
        if let searchError, piaEvents.isEmpty, cnEvents.isEmpty { throw searchError }
        // Pages of a listed event are not read: the listing states its
        // rounds' dates, and Pia's pages put show dates next to sale names.
        let listed = piaEvents.reduce(into: Set<[String]>()) { $0.formUnion(Pia.listedCodes($1)) }
        let cnListed = Set(cnEvents.compactMap { CnPlayguide.eventCode($0.url) })
        let unlisted = { (url: String) -> Bool in
            Pia.eventCodes(url).isDisjoint(with: listed) && !(CnPlayguide.eventCode(url).map(cnListed.contains) ?? false)
        }
        var info = Extract.buildEventInfo(keyword, pages)
        var rounds = pages.filter { unlisted($0.url) }.flatMap(Extract.extractTicketRoundsForPage)
        rounds += await fetchTicketLinkRounds(info.ticketLinks.filter { unlisted($0.url) })
        rounds += withPiaListings(&info, piaEvents)
        rounds += await withCNListings(&info, cnEvents)
        rounds = Extract.clearPerformanceWindowRounds(rounds, eventDates: info.eventDates)
        return AppBlocks(generalInfo: info, ticketInfo: Extract.dedupeTicketRounds(rounds))
    }

    func fetchTicketLinkRounds(_ links: [EngineLink]) async -> [EngineRound] {
        let urls = links.map(\.url).filter { !EngineURL.isPortalSearch($0) }
        // A dead or unreachable link contributes no rounds.
        return await fetchPages(urls).compactMap { $0 }.flatMap(Extract.extractTicketRoundsForPage)
    }

    func buildExactEventBlocks(keyword: String, title: String, url: String, snippet: String = "") async throws -> AppBlocks {
        let page = try await fetchPage(url)
        let eventKeyword = !keyword.isEmpty ? keyword : !title.isEmpty ? title : page.title
        let pages = [page] + (await fetchSiteDiscoveryPages(page, keyword: eventKeyword))
        var info = Extract.buildEventInfo(eventKeyword, pages)
        if (info.title ?? "").isEmpty { info.title = !title.isEmpty ? title : page.title }
        // A Pia event page: its search listing states each round's dates,
        // which reading the event page itself gets wrong.
        let piaListing = await piaListingForPage(eventKeyword, url: url)
        var cnListing = await cnListingForPage(eventKeyword, url: url)
        if cnListing.isEmpty && CnPlayguide.eventCode(url) != nil {
            // Not found by its title, a CN page's own sales list still dates its rounds.
            cnListing = [CnEvent(title: info.title ?? page.title, url: url, status: "", state: "", dates: "", venue: "")]
        }
        let unlisted = { (url: String) -> Bool in
            (piaListing.isEmpty || Pia.eventKey(url) == nil) && (cnListing.isEmpty || CnPlayguide.eventCode(url) == nil)
        }
        var rounds = pages
            .filter { unlisted($0.url) }
            .flatMap(Extract.extractTicketRoundsForPage)
        rounds += await fetchTicketLinkRounds(info.ticketLinks.filter { unlisted($0.url) })
        rounds += Pia.eventRounds(piaListing)
        rounds += await CnPlayguide.eventRounds(cnListing, network: network)
        if !snippet.isEmpty && (info.summary ?? "").isEmpty { info.summary = snippet }
        rounds = Extract.clearPerformanceWindowRounds(rounds, eventDates: info.eventDates)
        return AppBlocks(generalInfo: info, ticketInfo: Extract.dedupeTicketRounds(rounds))
    }

    func buildArtistBlocks(_ keyword: String) async throws -> AppBlocks {
        let pages = await officialPages(keyword, results: try await searchWeb(keyword))
        var info = Extract.buildEventInfo(keyword, pages)
        info.ticketLinks = []
        return AppBlocks(generalInfo: info, ticketInfo: [])
    }

    // MARK: Artists

    func fetchSchedulePages(_ page: EnginePage, limit: Int = 3) async -> [EnginePage] {
        var pages: [EnginePage] = []
        var seen = Set<String>()
        for link in page.links {
            if pages.count >= limit { break }
            let haystack = "\(link.label) \(link.url)".pyLower
            if !Extract.scheduleLinkHints.contains(where: { haystack.pyContains($0) }) { continue }
            if link.url == page.url || seen.contains(link.url) || EngineURL.isNoisy(link.url) { continue }
            seen.insert(link.url)
            if let schedule = try? await fetchPage(link.url) { pages.append(schedule) }
        }
        return pages
    }

    static func artistShowBlock(keyword: String, scheduleURL: String, entry: Extract.TourEntry) -> AppBlocks {
        let hash = EngineText.stableHash("\(entry.date)|\(!entry.title.isEmpty ? entry.title : entry.venue)")
        let fragment = "\(entry.date.replacingOccurrences(of: "-", with: ""))-\(hash.prefix(6))"
        let title = !entry.title.isEmpty ? entry.title : !entry.venue.isEmpty ? entry.venue : "\(keyword) live"
        let info = EventInfo(
            keyword: keyword,
            officialPage: "\(scheduleURL)#\(fragment)",
            title: title,
            summary: [entry.dateText, entry.title, entry.venue].filter { !$0.isEmpty }.joined(separator: " "),
            eventDates: [!entry.dateText.isEmpty ? entry.dateText : entry.date],
            venues: entry.venue.isEmpty ? [] : [entry.venue],
            ticketLinks: []
        )
        return AppBlocks(generalInfo: info, ticketInfo: [])
    }

    static func tourDetailURL(_ page: EnginePage, title: String) -> String? {
        let titleKey = EngineText.clean(title)
        if titleKey.unicodeScalars.count < 4 { return nil }
        for link in page.links {
            if EngineURL.isNoisy(link.url) || link.url == page.url { continue }
            let label = EngineText.clean(link.label)
            let loweredURL = link.url.pyLower
            if label.unicodeScalars.count < 4 || ["/news", "/profile", "/biography"].contains(where: { loweredURL.pyContains($0) }) {
                continue
            }
            if EngineSearch.keywordMatchesText(titleKey, label) || EngineSearch.keywordMatchesText(label, titleKey) {
                return link.url
            }
        }
        return nil
    }

    func venueFromDetailPage(_ url: String) async -> String {
        guard let page = try? await fetchPage(url) else { return "" }
        if let venue = Extract.extractVenues(page.text).first { return EngineText.clean(venue) }
        return Extract.tourVenueFromWindow(page.text.pyPrefix(400))
    }

    func buildArtistEventBlocks(_ keyword: String, limit: Int = 8) async throws -> [AppBlocks] {
        var blocks: [AppBlocks] = []
        var seenShows = Set<[String]>()
        var seenURLs = Set<String>()
        var venueLookups = 0
        let results = EngineSearch.chooseOfficialResults(try await searchWeb(keyword, limit: limit), keyword: keyword, limit: limit)
        for result in results {
            try Task.checkCancellation()
            if seenURLs.contains(result.url) || EngineURL.isNoisy(result.url) { continue }
            seenURLs.insert(result.url)
            guard let page = try? await fetchPage(result.url), EngineSearch.pageMatchesKeyword(keyword, page) else { continue }
            var schedulePages = await fetchSchedulePages(page)
            if schedulePages.isEmpty { schedulePages = await fetchSiteDiscoveryPages(page, keyword: keyword) }
            for schedulePage in (schedulePages.isEmpty ? [page] : schedulePages) {
                for original in Extract.extractTourDates(schedulePage) {
                    var entry = original
                    if entry.ended { continue }
                    if !seenShows.insert([entry.date, entry.title]).inserted { continue }
                    if entry.venue.isEmpty && venueLookups < Self.artistVenueLookupLimit,
                       let detailURL = Self.tourDetailURL(schedulePage, title: entry.title) {
                        venueLookups += 1
                        let venue = await venueFromDetailPage(detailURL)
                        if !venue.isEmpty { entry.venue = venue }
                    }
                    blocks.append(Self.artistShowBlock(keyword: keyword, scheduleURL: schedulePage.url, entry: entry))
                }
            }
        }
        if blocks.isEmpty {
            let ticketLinks = Extract.portalSearchLinks(keyword)
            let info = EventInfo(
                keyword: keyword,
                officialPage: ticketLinks.first?.url,
                title: "\(keyword) ticket search",
                summary: "No upcoming shows found yet; trusted ticket portal searches for this artist.",
                eventDates: [],
                venues: [],
                ticketLinks: ticketLinks
            )
            blocks.append(AppBlocks(generalInfo: info, ticketInfo: []))
        }
        return blocks
    }

    // MARK: Watches

    /// `build_blocks_for_watch`; `sources` are the watch's active manual sources.
    func buildBlocksForWatch(keyword: String, kind: String, sources: [(label: String, url: String, privateNote: Bool)]) async throws -> AppBlocks {
        if kind == Engine.watchKindArtist { return try await buildArtistBlocks(keyword) }
        let manualLinks = sources.map { EngineLink(label: $0.label, url: $0.url) }
        var sourcePages: [EnginePage] = []
        var extraRounds: [EngineRound] = []
        for source in sources where !source.privateNote {
            try Task.checkCancellation()
            guard let page = try? await fetchPage(source.url) else { continue }
            sourcePages.append(page)
            extraRounds += Extract.extractTicketRoundsForPage(page)
            for discovered in await fetchSiteDiscoveryPages(page, keyword: keyword) {
                sourcePages.append(discovered)
                extraRounds += Extract.extractTicketRoundsForPage(discovered)
            }
            for link in page.links where EngineURL.isShikiStageSchedule(link.url) {
                guard let linked = try? await fetchPage(link.url) else { continue }
                sourcePages.append(linked)
                extraRounds += Extract.extractTicketRoundsForPage(linked)
            }
        }

        let info: EventInfo
        var baseRounds: [EngineRound] = []
        if !sourcePages.isEmpty {
            // A curated official source is authoritative: skip web discovery.
            info = Extract.buildEventInfo(keyword, sourcePages)
        } else {
            let blocks = try await buildBlocks(keyword)
            info = blocks.generalInfo
            baseRounds = blocks.ticketInfo
        }
        let existingURLs = Set(info.ticketLinks.map(\.url))
        var mergedInfo = info
        mergedInfo.ticketLinks = info.ticketLinks + manualLinks.filter { !existingURLs.contains($0.url) }
        let ticketLinkRounds = sourcePages.isEmpty ? [] : await fetchTicketLinkRounds(info.ticketLinks)
        let allRounds = Extract.clearPerformanceWindowRounds(baseRounds + extraRounds + ticketLinkRounds, eventDates: mergedInfo.eventDates)
        return AppBlocks(generalInfo: mergedInfo, ticketInfo: Extract.dedupeTicketRounds(allRounds))
    }
}
