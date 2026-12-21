#if STANDALONE
import SwiftUI

/// Optional search API for finding official pages by keyword. Without a key
/// the app reads public search result pages, which can be throttled; adding
/// an official page as a source always works.
struct SearchSettingsScreen: View {
    @State private var provider = SearchSettings.provider
    @State private var apiKey = SearchSettings.apiKey

    private static let providerNames = [
        "tavily": "Tavily",
        "brave": "Brave Search",
        "bing": "Bing Web Search",
        "serpapi": "SerpApi (Google)",
    ]

    var body: some View {
        Form {
            Section {
                Picker(selection: $provider) {
                    ForEach(SearchAPIConfig.providers, id: \.self) { name in
                        Text(Self.providerNames[name] ?? name).tag(name)
                    }
                } label: {
                    Label("Provider", systemImage: "server.rack")
                }
                SecureField("API key (optional)", text: $apiKey)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                    .textContentType(.password)
            } header: {
                Text("Search API")
            } footer: {
                Text("With a key, keyword watches search through this provider. Without one, the app reads public search result pages, which may be slow or blocked. The key is stored in this iPhone's Keychain and sent only to the provider.")
            }

            Section {
                Label("Adding an official page under Your Sources always works, with or without search.", systemImage: "link")
                    .font(.footnote)
                    .foregroundStyle(.secondary)
            }

            if !apiKey.isEmpty {
                Section {
                    Button(role: .destructive) {
                        apiKey = ""
                    } label: {
                        Label("Remove Key", systemImage: "trash")
                    }
                }
            }
        }
        .navigationTitle("Search")
        .navigationBarTitleDisplayMode(.inline)
        .onChange(of: provider) { _, value in SearchSettings.provider = value }
        .onChange(of: apiKey) { _, value in SearchSettings.apiKey = value }
    }
}
#endif
