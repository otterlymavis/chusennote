import SwiftUI

struct EventDetailView: View {
    let store: ChusennoteStore
    let event: EventSummary
    @Environment(\.openURL) private var openURL

    var body: some View {
        List {
            ErrorSection(store: store)

            Section {
                TextRow(title: event.title ?? "Untitled event", subtitle: eventRowText(event))
            }

            Section("Ticket Rounds") {
                if event.rounds.isEmpty {
                    EmptyRow("No ticket rounds found yet.")
                } else {
                    ForEach(sortTicketRoundsNewestFirst(event.rounds)) { round in
                        TicketRoundRow(round: round) { round in
                            subscribe(to: round)
                        }
                    }
                }
            }

            let facts = detailFacts
            if !facts.isEmpty {
                Section("Details") {
                    ForEach(facts, id: \.label) { fact in
                        LabeledContent {
                            Text(fact.value)
                                .multilineTextAlignment(.trailing)
                        } label: {
                            Label(fact.label, systemImage: fact.systemImage)
                        }
                    }
                }
            }

            if let links = event.ticketLinks, !links.isEmpty {
                Section("Ticket Links") {
                    ForEach(links) { link in
                        LinkRow(
                            title: link.label?.isEmpty == false ? link.label! : (link.platform ?? "Ticket link"),
                            subtitle: ticketLinkText(link),
                            url: chusennoteWebURL(link.url)
                        )
                    }
                }
            }

            if let sources = event.manualSources, !sources.isEmpty {
                Section("Your Sources") {
                    ForEach(sources) { source in
                        LinkRow(
                            title: source.label.isEmpty ? source.url : source.label,
                            subtitle: sourceText(source),
                            url: chusennoteWebURL(source.url)
                        )
                    }
                }
            }

            if let relatedEvents = event.relatedEvents, !relatedEvents.isEmpty {
                Section("Related Events") {
                    ForEach(relatedEvents) { related in
                        LinkRow(
                            title: related.title ?? "Related event",
                            subtitle: relatedEventText(related),
                            url: chusennoteWebURL(related.officialUrl)
                        )
                    }
                }
            }
        }
        .navigationTitle("Event")
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            if let url = chusennoteWebURL(event.officialUrl) {
                ToolbarItem(placement: .topBarTrailing) {
                    Button {
                        openURL(url)
                    } label: {
                        Label("Official Page", systemImage: "safari")
                    }
                }
            }
            ToolbarItem(placement: .topBarTrailing) {
                notifyMenu
            }
        }
    }

    /// One bell for every way to subscribe to this event: all rounds, or one location of a tour.
    private var notifyMenu: some View {
        Menu {
            Button {
                Task { await store.addSubscription(watch: "\(event.watchId)", scope: "event_all") }
            } label: {
                Label("All Rounds", systemImage: "bell")
            }
            if let locations = event.eventLocations, locations.count > 1 {
                Section("One Location") {
                    ForEach(locations) { location in
                        Button {
                            Task {
                                await store.addSubscription(
                                    watch: "\(event.watchId)",
                                    scope: "event_location",
                                    location: location.location
                                )
                            }
                        } label: {
                            Label(eventLocationTitle(location), systemImage: "mappin.and.ellipse")
                        }
                    }
                }
            }
        } label: {
            Label("Notify Me", systemImage: "bell")
        }
    }

    /// Facts the event page actually published; unknown ones are left out.
    private var detailFacts: [(label: String, systemImage: String, value: String)] {
        // Typed step by step: one literal of tuples is too slow for older type checkers.
        let dates: [String] = (event.eventDates ?? []).prefix(3).map { friendlyDate($0) }
        let venues: [String] = Array((event.venues ?? []).prefix(3))
        let facts: [(String, String, [String])] = [
            ("Dates", "calendar", dates),
            ("Venue", "mappin.and.ellipse", venues),
            ("Organizer", "building.2", event.organizers ?? []),
            ("Cast & lineup", "person.2", event.lineup ?? []),
            ("Prices", "yensign.circle", event.ticketPrices ?? []),
            ("Rules", "list.bullet.clipboard", event.ticketRules ?? [])
        ]
        return facts
            .filter { !$0.2.isEmpty }
            .map { (label: $0.0, systemImage: $0.1, value: $0.2.joined(separator: "\n")) }
    }

    private func subscribe(to round: TicketRound) {
        guard let roundKey = round.roundKey, !roundKey.isEmpty else { return }
        Task {
            await store.addSubscription(watch: "\(event.watchId)", scope: "round", roundKey: roundKey)
        }
    }
}
