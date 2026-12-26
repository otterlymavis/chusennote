package com.chusennote.engine

import java.util.concurrent.Callable
import java.util.concurrent.Executors

// Port of the discovery half of chusennote/pipeline.py: keyword -> search ->
// official pages -> event info + ticket rounds. Persistence lives in
// LocalStore; this file never touches it. Every call blocks, so run it off
// the main thread.

data class WatchSourceInput(val label: String, val url: String, val privateNote: Boolean)

class EnginePipeline(val network: EngineNetwork, val searchConfig: SearchAPIConfig?) {

    companion object {
        val SITE_DISCOVERY_HINTS = listOf(
            "ticket", "live", "tour", "schedule", "event", "news", "information",
            "チケット", "公演", "ライブ", "ツアー", "スケジュール", "先行", "抽選", "発売",
        )
        const val ARTIST_VENUE_LOOKUP_LIMIT = 6
        private val pool = Executors.newFixedThreadPool(4) { runnable ->
            Thread(runnable, "chusennote-fetch").apply { isDaemon = true }
        }

        fun samePublicSite(baseURL: String, candidateURL: String): Boolean {
            if (candidateURL.pyLen > Engine.MAX_SOURCE_VALUE_LENGTH || !EngineURL.isPublicFetch(candidateURL)) return false
            val base = PyURL.parseOrNull(baseURL) ?: return false
            val candidate = PyURL.parseOrNull(candidateURL) ?: return false
            return base.hostname == candidate.hostname
        }

        fun siteDiscoveryManifests(page: EnginePage, limit: Int = 4): List<String> {
            val links = page.discoveryLinks + page.links.filter { link ->
                val haystack = "${link.label} ${link.url}".pyLower
                listOf("sitemap", "rss", "atom", "/feed").any { haystack.pyContains(it) }
            }
            val manifests = ArrayList<String>()
            for (link in links) {
                if (link.url !in manifests && samePublicSite(page.url, link.url)) manifests.add(link.url)
                if (manifests.size >= limit) break
            }
            return manifests
        }

        fun artistShowBlock(keyword: String, scheduleURL: String, entry: Extract.TourEntry): AppBlocks {
            val hash = EngineText.stableHash("${entry.date}|${entry.title.ifEmpty { entry.venue }}")
            val fragment = "${entry.date.replace("-", "")}-${hash.take(6)}"
            val title = entry.title.ifEmpty { entry.venue.ifEmpty { "$keyword live" } }
            val info = EventInfo(
                keyword = keyword,
                officialPage = "$scheduleURL#$fragment",
                title = title,
                summary = listOf(entry.dateText, entry.title, entry.venue).filter { it.isNotEmpty() }.joinToString(" "),
                eventDates = listOf(entry.dateText.ifEmpty { entry.date }),
                venues = if (entry.venue.isEmpty()) emptyList() else listOf(entry.venue),
                ticketLinks = emptyList(),
            )
            return AppBlocks(info, emptyList())
        }

        fun tourDetailURL(page: EnginePage, title: String): String? {
            val titleKey = EngineText.clean(title)
            if (titleKey.pyLen < 4) return null
            for (link in page.links) {
                if (EngineURL.isNoisy(link.url) || link.url == page.url) continue
                val label = EngineText.clean(link.label)
                val loweredURL = link.url.pyLower
                if (label.pyLen < 4 || listOf("/news", "/profile", "/biography").any { loweredURL.pyContains(it) }) continue
                if (EngineSearch.keywordMatchesText(titleKey, label) || EngineSearch.keywordMatchesText(label, titleKey)) return link.url
            }
            return null
        }
    }

    private fun checkCancelled() {
        if (Thread.currentThread().isInterrupted) throw InterruptedException()
    }

    fun fetchPage(url: String): EnginePage {
        checkCancelled()
        return network.fetchPage(url)
    }

    private fun fetchPageOrNull(url: String): EnginePage? = try {
        fetchPage(url)
    } catch (error: InterruptedException) {
        throw error
    } catch (_: Exception) {
        null
    }

    /** Fetches pages concurrently, keeping input order; failures are null. */
    fun fetchPages(urls: List<String>): List<EnginePage?> {
        if (urls.isEmpty()) return emptyList()
        val futures = urls.map { url -> pool.submit(Callable { fetchPageOrNull(url) }) }
        return futures.map { future ->
            try {
                future.get()
            } catch (error: InterruptedException) {
                futures.forEach { it.cancel(true) }
                throw error
            } catch (_: Exception) {
                null
            }
        }
    }

    fun searchWeb(keyword: String, limit: Int = 8): List<EngineSearchResult> =
        EngineSearch.searchWeb(keyword, limit, searchConfig, network)

    fun searchPia(keyword: String): List<PiaEvent> = Pia.search(keyword, network)

    /**
     * Candidate event pages: web results first, then matching Pia events.
     * Pia is asked even when the web search fails, so there are results
     * whenever Pia sells the event.
     */
    fun searchCN(keyword: String): List<CnEvent> = CnPlayguide.search(keyword, network)

    /**
     * Candidate event pages: web results first, then matching events from
     * the ticket sites searched directly (Pia, CN Playguide), up to half the
     * list. The ticket sites are asked even when the web search fails.
     */
    fun searchEvents(keyword: String, limit: Int = 6): List<EngineSearchResult> {
        val share = maxOf(1, limit / 2)
        val portalResults = interleave(
            Pia.searchResults(Pia.matchingEvents(keyword, searchPia(keyword), share)),
            CnPlayguide.searchResults(CnPlayguide.matchingEvents(keyword, searchCN(keyword), share)),
        ).take(share)
        val webResults = try {
            searchWeb(keyword, maxOf(1, limit - portalResults.size))
        } catch (error: InterruptedException) {
            throw error
        } catch (error: Exception) {
            if (portalResults.isNotEmpty()) return portalResults.take(limit)
            throw error
        }
        val seen = webResults.map { it.url }.toSet()
        return (webResults + portalResults.filter { it.url !in seen }).take(limit)
    }

    /** Takes one from each list in turn, so every site gets a share. */
    private fun interleave(vararg lists: List<EngineSearchResult>): List<EngineSearchResult> {
        val out = ArrayList<EngineSearchResult>()
        for (index in 0 until (lists.maxOfOrNull { it.size } ?: 0)) {
            for (items in lists) if (index < items.size) out.add(items[index])
        }
        return out
    }

    /** Adds CN Playguide events as ticket links and their open lotteries as rounds. */
    fun withCNListings(info: EventInfo, events: List<CnEvent>): List<EngineRound> {
        if (events.isEmpty()) return emptyList()
        val seenCodes = info.ticketLinks.mapNotNull { CnPlayguide.eventCode(it.url) }.toSet()
        info.ticketLinks = info.ticketLinks + events
            .filter { CnPlayguide.eventCode(it.url) !in seenCodes }
            .map { EngineLink(CnPlayguide.LABEL, it.url) }
        return CnPlayguide.eventRounds(events, network)
    }

    /** The CN Playguide listing of the event page at `url`, found by searching its title. */
    fun cnListingForPage(keyword: String, url: String): List<CnEvent> {
        val code = CnPlayguide.eventCode(url) ?: return emptyList()
        if (keyword.isEmpty()) return emptyList()
        return searchCN(keyword).filter { CnPlayguide.eventCode(it.url) == code }
    }

    /** Adds Pia events as ticket links and their listed sale rounds. */
    fun withPiaListings(info: EventInfo, events: List<PiaEvent>): List<EngineRound> {
        if (events.isEmpty()) return emptyList()
        val seen = info.ticketLinks.map { it.url }.toSet()
        val seenCodes = info.ticketLinks.flatMap { Pia.eventCodes(it.url) }.toSet()
        info.ticketLinks = info.ticketLinks + events
            .filter { it.url !in seen && (Pia.eventCodes(it.url) intersect seenCodes).isEmpty() }
            .map { EngineLink("チケットぴあ", it.url) }
        return Pia.eventRounds(events)
    }

    /** The Pia listing of the event page at `url`, found by searching its title. */
    fun piaListingForPage(keyword: String, url: String): List<PiaEvent> {
        // The page may name the event by either code, so any code the listing uses counts.
        if (Pia.eventKey(url) == null || keyword.isEmpty()) return emptyList()
        val codes = Pia.eventCodes(url)
        return searchPia(keyword).filter { (codes intersect Pia.listedCodes(it)).isNotEmpty() }
    }

    // MARK: Site discovery (RSS/Atom/sitemap)

    fun fetchSiteDiscoveryPages(page: EnginePage, keyword: String, limit: Int = 4): List<EnginePage> {
        val queue = ArrayDeque(siteDiscoveryManifests(page))
        val seenManifests = HashSet<String>()
        val candidates = ArrayList<EngineLink>()
        while (queue.isNotEmpty() && seenManifests.size < 6) {
            checkCancelled()
            val manifestURL = queue.removeFirst()
            if (!seenManifests.add(manifestURL)) continue
            val xml = try {
                network.requestHTML(manifestURL)
            } catch (error: InterruptedException) {
                throw error
            } catch (_: Exception) {
                continue
            }
            val (pages, nested) = EngineHTML.parseDiscoveryDocument(manifestURL, xml, 1000)
            candidates += pages.filter { samePublicSite(page.url, it.url) }
            queue.addAll(nested.filter { it !in seenManifests && samePublicSite(page.url, it) })
        }

        val ranked = ArrayList<Pair<Int, EngineLink>>()
        val seenURLs = hashSetOf(page.url)
        for (link in candidates) {
            if (!seenURLs.add(link.url)) continue
            val haystack = "${link.label} ${PyQuote.unquote(link.url)}"
            val lowered = haystack.pyLower
            val score = (if (EngineSearch.keywordMatchesText(keyword, haystack)) 10 else 0) +
                SITE_DISCOVERY_HINTS.count { lowered.pyContains(it) }
            if (score > 0) ranked.add(score to link)
        }
        val ordered = ranked.sortedByDescending { it.first }

        val discovered = ArrayList<EnginePage>()
        for ((_, link) in ordered) {
            checkCancelled()
            val candidate = fetchPageOrNull(link.url) ?: continue
            if (EngineSearch.pageMatchesKeyword(keyword, candidate)) discovered.add(candidate)
            if (discovered.size >= limit) break
        }
        return discovered
    }

    // MARK: Event blocks

    private fun officialPages(keyword: String, results: List<EngineSearchResult>): List<EnginePage> {
        val chosen = EngineSearch.chooseOfficialResults(results, keyword)
        val pages = ArrayList(fetchPages(chosen.map { it.url }).filterNotNull().filter { EngineSearch.pageMatchesKeyword(keyword, it) })
        for (page in pages.toList()) pages += fetchSiteDiscoveryPages(page, keyword)
        return pages
    }

    fun buildBlocks(keyword: String, searchResults: List<EngineSearchResult>? = null): AppBlocks {
        // Search engines often refuse automated requests; Pia can still find
        // the event, so a failed web search only fails the watch when Pia has nothing.
        var searchError: Exception? = null
        val results = searchResults ?: try {
            searchWeb(keyword)
        } catch (error: InterruptedException) {
            throw error
        } catch (error: Exception) {
            searchError = error
            emptyList()
        }
        val pages = officialPages(keyword, results)
        val piaEvents = Pia.matchingEvents(keyword, searchPia(keyword), strict = true)
        val cnEvents = CnPlayguide.matchingEvents(keyword, searchCN(keyword), strict = true)
        searchError?.let { if (piaEvents.isEmpty() && cnEvents.isEmpty()) throw it }
        // Pages of a listed event are not read: the listing states its
        // rounds' dates, and Pia's pages put show dates next to sale names.
        val listed = piaEvents.flatMap { Pia.listedCodes(it) }.toSet()
        val cnListed = cnEvents.mapNotNull { CnPlayguide.eventCode(it.url) }.toSet()
        fun unlisted(url: String) = (Pia.eventCodes(url) intersect listed).isEmpty() && CnPlayguide.eventCode(url) !in cnListed
        val info = Extract.buildEventInfo(keyword, pages)
        var rounds = pages.filter { unlisted(it.url) }.flatMap { Extract.extractTicketRoundsForPage(it) } +
            fetchTicketLinkRounds(info.ticketLinks.filter { unlisted(it.url) })
        rounds = rounds + withPiaListings(info, piaEvents)
        rounds = rounds + withCNListings(info, cnEvents)
        rounds = Extract.clearPerformanceWindowRounds(rounds, info.eventDates)
        return AppBlocks(info, Extract.dedupeTicketRounds(rounds))
    }

    fun fetchTicketLinkRounds(links: List<EngineLink>): List<EngineRound> {
        val urls = links.map { it.url }.filter { !EngineURL.isPortalSearch(it) }
        // A dead or unreachable link contributes no rounds.
        return fetchPages(urls).filterNotNull().flatMap { Extract.extractTicketRoundsForPage(it) }
    }

    fun buildExactEventBlocks(keyword: String, title: String, url: String, snippet: String = ""): AppBlocks {
        val page = fetchPage(url)
        val eventKeyword = keyword.ifEmpty { title.ifEmpty { page.title } }
        val pages = listOf(page) + fetchSiteDiscoveryPages(page, eventKeyword)
        val info = Extract.buildEventInfo(eventKeyword, pages)
        if (info.title.isNullOrEmpty()) info.title = title.ifEmpty { page.title }
        // A Pia event page: its search listing states each round's dates,
        // which reading the event page itself gets wrong.
        val piaListing = piaListingForPage(eventKeyword, url)
        // Not found by its title, a CN page's own sales list still dates its rounds.
        val cnListing = cnListingForPage(eventKeyword, url).ifEmpty {
            if (CnPlayguide.eventCode(url) != null) listOf(CnEvent(info.title ?: page.title, url, "", "", "", "")) else emptyList()
        }
        fun unlisted(url: String) =
            (piaListing.isEmpty() || Pia.eventKey(url) == null) && (cnListing.isEmpty() || CnPlayguide.eventCode(url) == null)
        var rounds = pages
            .filter { unlisted(it.url) }
            .flatMap { Extract.extractTicketRoundsForPage(it) } +
            fetchTicketLinkRounds(info.ticketLinks.filter { unlisted(it.url) }) +
            Pia.eventRounds(piaListing) + CnPlayguide.eventRounds(cnListing, network)
        if (snippet.isNotEmpty() && info.summary.isNullOrEmpty()) info.summary = snippet
        rounds = Extract.clearPerformanceWindowRounds(rounds, info.eventDates)
        return AppBlocks(info, Extract.dedupeTicketRounds(rounds))
    }

    fun buildArtistBlocks(keyword: String): AppBlocks {
        val pages = officialPages(keyword, searchWeb(keyword))
        val info = Extract.buildEventInfo(keyword, pages)
        info.ticketLinks = emptyList()
        return AppBlocks(info, emptyList())
    }

    // MARK: Artists

    fun fetchSchedulePages(page: EnginePage, limit: Int = 3): List<EnginePage> {
        val pages = ArrayList<EnginePage>()
        val seen = HashSet<String>()
        for (link in page.links) {
            if (pages.size >= limit) break
            val haystack = "${link.label} ${link.url}".pyLower
            if (Extract.scheduleLinkHints.none { haystack.pyContains(it) }) continue
            if (link.url == page.url || link.url in seen || EngineURL.isNoisy(link.url)) continue
            seen.add(link.url)
            fetchPageOrNull(link.url)?.let { pages.add(it) }
        }
        return pages
    }

    fun venueFromDetailPage(url: String): String {
        val page = fetchPageOrNull(url) ?: return ""
        Extract.extractVenues(page.text).firstOrNull()?.let { return EngineText.clean(it) }
        return Extract.tourVenueFromWindow(page.text.pyPrefix(400))
    }

    fun buildArtistEventBlocks(keyword: String, limit: Int = 8): List<AppBlocks> {
        val blocks = ArrayList<AppBlocks>()
        val seenShows = HashSet<Pair<String, String>>()
        val seenURLs = HashSet<String>()
        var venueLookups = 0
        val results = EngineSearch.chooseOfficialResults(searchWeb(keyword, limit), keyword, limit)
        for (result in results) {
            checkCancelled()
            if (result.url in seenURLs || EngineURL.isNoisy(result.url)) continue
            seenURLs.add(result.url)
            val page = fetchPageOrNull(result.url) ?: continue
            if (!EngineSearch.pageMatchesKeyword(keyword, page)) continue
            var schedulePages = fetchSchedulePages(page)
            if (schedulePages.isEmpty()) schedulePages = fetchSiteDiscoveryPages(page, keyword)
            for (schedulePage in schedulePages.ifEmpty { listOf(page) }) {
                for (original in Extract.extractTourDates(schedulePage)) {
                    var entry = original
                    if (entry.ended) continue
                    if (!seenShows.add(entry.date to entry.title)) continue
                    if (entry.venue.isEmpty() && venueLookups < ARTIST_VENUE_LOOKUP_LIMIT) {
                        val detailURL = tourDetailURL(schedulePage, entry.title)
                        if (detailURL != null) {
                            venueLookups += 1
                            val venue = venueFromDetailPage(detailURL)
                            if (venue.isNotEmpty()) entry = entry.copy(venue = venue)
                        }
                    }
                    blocks.add(artistShowBlock(keyword, schedulePage.url, entry))
                }
            }
        }
        if (blocks.isEmpty()) {
            val ticketLinks = Extract.portalSearchLinks(keyword)
            val info = EventInfo(
                keyword = keyword,
                officialPage = ticketLinks.firstOrNull()?.url,
                title = "$keyword ticket search",
                summary = "No upcoming shows found yet; trusted ticket portal searches for this artist.",
                eventDates = emptyList(),
                venues = emptyList(),
                ticketLinks = ticketLinks,
            )
            blocks.add(AppBlocks(info, emptyList()))
        }
        return blocks
    }

    // MARK: Watches

    /** `build_blocks_for_watch`; `sources` are the watch's active manual sources. */
    fun buildBlocksForWatch(keyword: String, kind: String, sources: List<WatchSourceInput>): AppBlocks {
        if (kind == Engine.WATCH_KIND_ARTIST) return buildArtistBlocks(keyword)
        val manualLinks = sources.map { EngineLink(it.label, it.url) }
        val sourcePages = ArrayList<EnginePage>()
        val extraRounds = ArrayList<EngineRound>()
        for (source in sources) {
            if (source.privateNote) continue
            checkCancelled()
            val page = fetchPageOrNull(source.url) ?: continue
            sourcePages.add(page)
            extraRounds += Extract.extractTicketRoundsForPage(page)
            for (discovered in fetchSiteDiscoveryPages(page, keyword)) {
                sourcePages.add(discovered)
                extraRounds += Extract.extractTicketRoundsForPage(discovered)
            }
            for (link in page.links) {
                if (!EngineURL.isShikiStageSchedule(link.url)) continue
                val linked = fetchPageOrNull(link.url) ?: continue
                sourcePages.add(linked)
                extraRounds += Extract.extractTicketRoundsForPage(linked)
            }
        }

        val info: EventInfo
        var baseRounds: List<EngineRound> = emptyList()
        if (sourcePages.isNotEmpty()) {
            // A curated official source is authoritative: skip web discovery.
            info = Extract.buildEventInfo(keyword, sourcePages)
        } else {
            val blocks = buildBlocks(keyword)
            info = blocks.generalInfo
            baseRounds = blocks.ticketInfo
        }
        val existingURLs = info.ticketLinks.map { it.url }.toSet()
        val mergedInfo = info.copy(ticketLinks = info.ticketLinks + manualLinks.filter { it.url !in existingURLs })
        val ticketLinkRounds = if (sourcePages.isEmpty()) emptyList() else fetchTicketLinkRounds(info.ticketLinks)
        val allRounds = Extract.clearPerformanceWindowRounds(baseRounds + extraRounds + ticketLinkRounds, mergedInfo.eventDates)
        return AppBlocks(mergedInfo, Extract.dedupeTicketRounds(allRounds))
    }
}
