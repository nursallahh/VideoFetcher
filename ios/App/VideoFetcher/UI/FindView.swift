import SwiftUI
import VideoFetcherCore

/// "Bul" sekmesi: adres çubuğu, sekmeler, tarayıcı ve bulunan videolar (Android `BrowserScreen` + `FindScreen`).
struct FindView: View {
    @EnvironmentObject var app: AppModel
    @ObservedObject var browser = AppModel.shared.browser
    @State private var showResults = false
    @State private var showTabs = false
    @State private var showBookmarks = false
    @FocusState private var addressFocused: Bool

    var body: some View {
        NavigationStack {
            VStack(spacing: 0) {
                addressBar
                if browser.loading { ProgressView(value: browser.progress).progressViewStyle(.linear).frame(height: 2) }
                ZStack(alignment: .bottom) {
                    if app.browserVisible { WebViewHost(controller: browser) }
                    else if app.hasResults { ResultsList().padding(.top, 4) }
                    else { StartPage(showBookmarks: $showBookmarks) }
                    if app.browserVisible && (app.hasResults || app.protectedSystem != nil || !app.episodes.isEmpty) { foundBar }
                }
            }
            .toolbar(.hidden, for: .navigationBar)
            .sheet(isPresented: $showResults) { NavigationStack { ResultsList().navigationTitle("Bulunan videolar").navigationBarTitleDisplayMode(.inline)
                .toolbar { ToolbarItem(placement: .confirmationAction) { Button("Kapat") { showResults = false } } } }.presentationDetents([.medium, .large]) }
            .sheet(isPresented: $app.optionsOpen) { OptionsSheet() }
            .sheet(isPresented: $showTabs) { TabsSheet() }
            .sheet(isPresented: $showBookmarks) { BookmarksSheet() }
        }
    }

    private var addressBar: some View {
        HStack(spacing: 8) {
            if app.browserVisible {
                Button { browser.webView.goBack() } label: { Image(systemName: "chevron.left") }.disabled(!browser.canGoBack)
            }
            HStack {
                Image(systemName: app.analyzing ? "hourglass" : "globe").foregroundStyle(.secondary)
                TextField("Sayfa ya da video bağlantısı, ya da arama", text: $app.address)
                    .textInputAutocapitalization(.never).autocorrectionDisabled().keyboardType(.webSearch)
                    .focused($addressFocused).submitLabel(.go).onSubmit { app.scan() }
                if !app.address.isEmpty && addressFocused { Button { app.address = "" } label: { Image(systemName: "xmark.circle.fill").foregroundStyle(.secondary) } }
            }
            .padding(.horizontal, 10).padding(.vertical, 8).background(Color(.secondarySystemBackground), in: RoundedRectangle(cornerRadius: 10))
            Menu {
                Button { app.scan() } label: { Label("Tara", systemImage: "magnifyingglass") }
                if app.browserVisible {
                    Button { browser.reload() } label: { Label("Yenile", systemImage: "arrow.clockwise") }
                    Button { app.toggleBookmark() } label: { Label("Yer imi ekle / çıkar", systemImage: "star") }
                    Button { app.browserVisible = false } label: { Label("Tarayıcıyı gizle", systemImage: "rectangle.slash") }
                }
                Button { showTabs = true } label: { Label("Sekmeler (\(app.browserTabs.count))", systemImage: "square.on.square") }
                Button { showBookmarks = true } label: { Label("Yer imleri ve geçmiş", systemImage: "book") }
                Button { app.checkClipboard() } label: { Label("Panodan yapıştır", systemImage: "doc.on.clipboard") }
            } label: { Image(systemName: "ellipsis.circle").font(.title3) }
        }
        .padding(.horizontal).padding(.vertical, 8)
    }

    private var foundBar: some View {
        HStack(spacing: 12) {
            if let p = app.protectedSystem {
                Label("Korumalı içerik (\(p)): indirilemez", systemImage: "lock.fill").font(.subheadline)
            } else {
                Label("\(app.all.count) video bulundu", systemImage: "film.stack").font(.subheadline.bold())
                Spacer()
                if !app.episodes.isEmpty {
                    Menu {
                        Button("Tüm bölümleri indir (\(app.episodes.count))") { app.downloadEpisodes(app.episodes) }
                        ForEach(app.episodes, id: \.url) { e in Button(e.title) { app.downloadEpisodes([e]) } }
                    } label: { Label("Bölümler", systemImage: "list.number") }
                }
                Button("Göster") { showResults = true }.buttonStyle(.bordered)
                if let first = app.selectedIds.first ?? app.primary.first?.id {
                    Button("İndir") { app.openOptions(first) }.buttonStyle(.borderedProminent)
                }
            }
        }
        .padding(12).background(.regularMaterial, in: RoundedRectangle(cornerRadius: 16)).padding(10).shadow(radius: 6, y: 2)
    }
}

/// Bulunan videolar listesi (onay kutulu; birincil ve "Diğer" adaylar).
struct ResultsList: View {
    @EnvironmentObject var app: AppModel
    var body: some View {
        let names = Labels.qualities(app.all)
        List {
            if !app.warnings.isEmpty { Section { ForEach(app.warnings, id: \.self) { Label($0, systemImage: "exclamationmark.triangle").font(.footnote) } } }
            Section {
                ForEach(app.primary) { c in CandidateRow(c: c, quality: names[c.id] ?? Labels.quality(c)) }
            } header: {
                HStack {
                    Text("Bulunan videolar")
                    Spacer()
                    if app.all.filter({ !$0.audioOnly }).count >= 2 { Button(app.racing ? "Ölçülüyor…" : "En hızlı kaynak") { app.raceSources() }.font(.caption).disabled(app.racing) }
                }
            }
            if !app.other.isEmpty {
                Section("Diğer (kısa ya da reklam olabilir)") { ForEach(app.other) { c in CandidateRow(c: c, quality: names[c.id] ?? Labels.quality(c)) } }
            }
            if !app.subtitles.isEmpty {
                Section("Sayfadaki altyazılar") { ForEach(Array(app.subtitles.enumerated()), id: \.element.url) { i, t in Label(Labels.subtitle(t, i), systemImage: "captions.bubble") } }
            }
            if app.selectedIds.count > 1 {
                Button { app.enqueueSelected() } label: { Label("Seçilenleri sıraya ekle (\(app.selectedIds.count))", systemImage: "text.badge.plus") }
            }
        }
        .listStyle(.insetGrouped)
    }
}

struct CandidateRow: View {
    @EnvironmentObject var app: AppModel
    let c: MediaCandidate
    let quality: String
    var body: some View {
        HStack(spacing: 12) {
            Button { app.toggleSelected(c.id) } label: { Image(systemName: app.selectedIds.contains(c.id) ? "checkmark.circle.fill" : "circle").font(.title3) }
                .buttonStyle(.plain).foregroundStyle(.tint)
            VStack(alignment: .leading, spacing: 3) {
                HStack(spacing: 6) {
                    Text(quality).font(.headline)
                    Text(Labels.format(c)).font(.caption).padding(.horizontal, 6).padding(.vertical, 2).background(.quaternary, in: Capsule())
                    if let sp = app.sourceSpeeds[c.id] { Text("\(Format.bytes(sp))/sn").font(.caption).foregroundStyle(.green) }
                }
                Text([Format.duration(c.durationSeconds), c.sizeBytes.map { "≈ " + Format.bytes($0) }, Urls.hostOf(c.url)].compactMap { $0 }.filter { !$0.isBlank }.joined(separator: " · "))
                    .font(.caption).foregroundStyle(.secondary).lineLimit(1)
                if let r = c.unsupportedReason { Text(r).font(.caption).foregroundStyle(.orange) }
            }
            Spacer()
            Menu {
                Button { app.quickDownload(c.id) } label: { Label("Şimdi indir", systemImage: "arrow.down") }
                Button { app.openOptions(c.id) } label: { Label("Seçenekler…", systemImage: "slider.horizontal.3") }
                Button { UIPasteboard.general.string = c.url } label: { Label("Bağlantıyı kopyala", systemImage: "link") }
            } label: { Image(systemName: "arrow.down.circle.fill").font(.title2) }
                .disabled(c.unsupportedReason != nil)
        }
        .contentShape(Rectangle())
        .onTapGesture { app.toggleSelected(c.id) }
    }
}

/// Başlangıç sayfası: kısa kullanım ve son ziyaret edilenler.
struct StartPage: View {
    @EnvironmentObject var app: AppModel
    @Binding var showBookmarks: Bool
    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 16) {
                if let e = app.error { Label(e, systemImage: "exclamationmark.circle").foregroundStyle(.red).card() }
                VStack(alignment: .leading, spacing: 8) {
                    Text("Nasıl kullanılır?").font(.headline)
                    Text("1. Video sayfasının adresini yazın ya da Safari'de **Paylaş → VideoFetcher**'a dokunun.\n2. Sayfadaki videoyu oynatın; bulunan videolar altta görünür.\n3. **İndir**'e dokunun. Videolar Dosyalar uygulamasında **iPhone'umda › VideoFetcher** klasörüne kaydedilir.")
                        .font(.subheadline).foregroundStyle(.secondary)
                }.card()
                let bm = app.browserStore.bookmarks()
                if !bm.isEmpty {
                    Text("Yer imleri").font(.headline)
                    ForEach(bm.prefix(8), id: \.url) { p in Button { app.openInBrowser(p.url) } label: { PageRow(p: p, icon: "star.fill") } }
                }
                let h = app.browserStore.history()
                if !h.isEmpty {
                    HStack { Text("Son ziyaretler").font(.headline); Spacer(); Button("Tümü") { showBookmarks = true }.font(.subheadline) }
                    ForEach(h.prefix(10), id: \.url) { p in Button { app.openInBrowser(p.url) } label: { PageRow(p: p, icon: "clock") } }
                }
            }.padding()
        }
    }
}

struct PageRow: View {
    let p: PageRef
    let icon: String
    var body: some View {
        HStack {
            Image(systemName: icon).foregroundStyle(.secondary)
            VStack(alignment: .leading) {
                Text(p.title.ifBlank(Urls.hostOf(p.url) ?? p.url)).lineLimit(1).foregroundStyle(.primary)
                Text(Urls.hostOf(p.url) ?? "").font(.caption).foregroundStyle(.secondary)
            }
            Spacer()
        }.card()
    }
}

struct TabsSheet: View {
    @EnvironmentObject var app: AppModel
    @Environment(\.dismiss) var dismiss
    var body: some View {
        NavigationStack {
            List {
                ForEach(app.browserTabs) { t in
                    Button { app.switchTab(t.id); dismiss() } label: {
                        HStack {
                            Image(systemName: t.id == app.activeTabId ? "checkmark.square.fill" : "square").foregroundStyle(.tint)
                            VStack(alignment: .leading) { Text(t.title.ifBlank("Yeni sekme")).lineLimit(1); Text(Urls.hostOf(t.url) ?? "").font(.caption).foregroundStyle(.secondary) }
                        }
                    }
                }.onDelete { idx in for i in idx { app.closeTab(app.browserTabs[i].id) } }
            }
            .navigationTitle("Sekmeler").navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .primaryAction) { Button { app.newTab(); dismiss() } label: { Image(systemName: "plus") } }
                ToolbarItem(placement: .cancellationAction) { Button("Kapat") { dismiss() } }
            }
        }
    }
}

struct BookmarksSheet: View {
    @EnvironmentObject var app: AppModel
    @Environment(\.dismiss) var dismiss
    @State private var mode = 0
    var body: some View {
        NavigationStack {
            List {
                Picker("", selection: $mode) { Text("Yer imleri").tag(0); Text("Geçmiş").tag(1) }.pickerStyle(.segmented)
                let list = mode == 0 ? app.browserStore.bookmarks() : app.browserStore.history()
                ForEach(list, id: \.url) { p in
                    Button { app.openInBrowser(p.url); dismiss() } label: {
                        VStack(alignment: .leading) { Text(p.title.ifBlank(p.url)).lineLimit(1); Text(p.url).font(.caption).foregroundStyle(.secondary).lineLimit(1) }
                    }
                }
                if mode == 1 && !list.isEmpty { Button("Geçmişi temizle", role: .destructive) { app.clearHistory() } }
            }
            .navigationTitle(mode == 0 ? "Yer imleri" : "Geçmiş").navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Kapat") { dismiss() } } }
        }
    }
}
