import SwiftUI
import VideoFetcherCore

/// "Tarayıcı": adres çubuğu, altında yatay film şeridi (yakalanan videolar ve inenler kare kare), sayfa.
/// Şeritteki "İndir" doğrudan indirmeyi başlatır; karta dokunmak indirme seçeneklerini açar.
struct BrowserScreen: View {
    @EnvironmentObject var app: AppModel
    @ObservedObject var browser = AppModel.shared.browser
    @ObservedObject var coordinator = DownloadCoordinator.shared
    @FocusState private var addressFocused: Bool

    /// Şeritte gösterilen işler: çalışanlar, sıradakiler ve son 10 dakikada bitenler.
    var stripJobs: [JobRecord] {
        let recent = wallMs() - 10 * 60_000
        return coordinator.jobs.filter { j in
            j.isActive || j.state == .Paused || (j.state == .Failed) || (j.state == .Done && j.createdAtMs > recent)
        }
    }
    var queuedUrls: Set<String> { Set(coordinator.jobs.filter { $0.state != .Done && $0.state != .Cancelled }.map { $0.candidate.url }) }
    var showStrip: Bool { app.hasResults || app.protectedSystem != nil || !stripJobs.isEmpty || !app.episodes.isEmpty }

    var body: some View {
        VStack(spacing: 0) {
            addressBar
            if browser.loading { ProgressView(value: browser.progress).progressViewStyle(.linear).tint(VF.red).frame(height: 2) }
            if let b = browser.blockedRedirect {
                HStack(spacing: 8) {
                    Image(systemName: "hand.raised.fill").foregroundStyle(VF.red)
                    Text("Başka siteye yönlendirme engellendi: \(Urls.hostOf(b) ?? b)").font(VF.body(12)).foregroundStyle(VF.ink2).lineLimit(1)
                    Spacer(minLength: 4)
                    Button("Yine de aç") { browser.allowBlocked() }.font(VF.body(12, .semibold)).foregroundStyle(VF.ink3)
                    Button { browser.blockedRedirect = nil } label: { Image(systemName: "xmark").font(.caption) }.foregroundStyle(VF.ink3).accessibilityLabel("Kapat")
                }
                .padding(.horizontal, 12).frame(height: 32).background(VF.surface)
                .task(id: b) { try? await Task.sleep(nanoseconds: 6_000_000_000); if browser.blockedRedirect == b { browser.blockedRedirect = nil } }
            }
            if showStrip { strip }
            ZStack {
                if app.browserVisible { WebViewHost(controller: browser) }
                else { StartPage() }
            }
            .frame(maxHeight: .infinity)
        }
        .background(VF.bg)
        .sheet(item: $app.findSheet) { s in
            switch s {
            case .results: ResultsSheet()
            case .options: OptionsScreen()
            case .tabs: TabsSheet()
            case .bookmarks: BookmarksSheet()
            }
        }
    }

    // MARK: Adres çubuğu

    private var addressBar: some View {
        HStack(spacing: 4) {
            if app.browserVisible && browser.canGoBack {
                IconButton(system: "chevron.left", label: "Geri") { browser.webView.goBack() }
            }
            HStack(spacing: 8) {
                Image(systemName: app.analyzing ? "hourglass" : (app.address.hasPrefix("https") ? "lock" : "globe"))
                    .font(.system(size: 13)).foregroundStyle(VF.ink3)
                TextField("", text: $app.address, prompt: Text("Adres, video bağlantısı ya da arama").foregroundColor(VF.ink3))
                    .font(VF.body(15)).foregroundStyle(VF.ink)
                    .textInputAutocapitalization(.never).autocorrectionDisabled().keyboardType(.webSearch)
                    .focused($addressFocused).submitLabel(.go).onSubmit { app.scan() }
                if !app.address.isEmpty && addressFocused {
                    Button { app.address = "" } label: { Image(systemName: "xmark.circle.fill").foregroundStyle(VF.ink3) }.accessibilityLabel("Temizle")
                } else if !app.all.isEmpty {
                    Text("\(app.all.count)").font(VF.mono(11)).foregroundStyle(VF.ink3).accessibilityLabel("\(app.all.count) video yakalandı")
                }
            }
            .padding(.horizontal, 12).frame(height: 40)
            .background(VF.surface, in: RoundedRectangle(cornerRadius: 6))
            Button { app.findSheet = .tabs } label: {
                Text("\(max(1, app.browserTabs.count))").font(VF.mono(11)).foregroundStyle(VF.ink2)
                    .frame(width: 22, height: 22).overlay(RoundedRectangle(cornerRadius: 4).strokeBorder(VF.ink2, lineWidth: 1.5))
                    .frame(width: 44, height: 44)
            }.buttonStyle(.plain).accessibilityLabel("\(app.browserTabs.count) sekme")
            Menu {
                Button { app.scan() } label: { Label("Tara", systemImage: "magnifyingglass") }
                if app.browserVisible {
                    Button { browser.reload() } label: { Label("Yenile", systemImage: "arrow.clockwise") }
                    Button { app.toggleBookmark() } label: { Label("Yer imi ekle / çıkar", systemImage: "star") }
                    Button { app.browserVisible = false } label: { Label("Başlangıç sayfası", systemImage: "house") }
                }
                Button { app.findSheet = .bookmarks } label: { Label("Yer imleri ve geçmiş", systemImage: "book") }
                Button { app.checkClipboard() } label: { Label("Panodan yapıştır", systemImage: "doc.on.clipboard") }
            } label: { Image(systemName: "ellipsis").font(.system(size: 17)).foregroundStyle(VF.ink2).frame(width: 40, height: 44) }
            .accessibilityLabel("Diğer")
        }
        .padding(.leading, 12).padding(.trailing, 2).frame(height: 56)
    }

    // MARK: Film şeridi

    /// Tek satırlık yakalama çubuğu: kaç video yakalandığı, en iyi kalite ve ses dili, inen işler. Dokununca panel açılır.
    private var strip: some View {
        let names = Labels.qualities(app.all)
        let best = app.primary.first
        let active = stripJobs.filter { $0.isActive }
        return Button { app.findSheet = .results } label: {
            HStack(spacing: 10) {
                if app.protectedSystem != nil {
                    Image(systemName: "lock.fill").foregroundStyle(VF.red)
                    Text("Korumalı içerik: indirilemez").font(VF.body(13)).foregroundStyle(VF.ink2)
                } else if !app.all.isEmpty {
                    Circle().fill(VF.red).frame(width: 7, height: 7)
                    Text("\(max(app.primary.count, 1)) video yakalandı").font(VF.display(17)).foregroundStyle(VF.ink)
                    if let b = best {
                        AudioChip(code: b.audioLanguage)
                        Text(names[b.id] ?? Labels.quality(b)).font(VF.mono(11)).foregroundStyle(VF.ink2)
                    }
                } else {
                    Text("Henüz video yakalanmadı").font(VF.body(13)).foregroundStyle(VF.ink3)
                }
                Spacer(minLength: 4)
                if let j = active.first {
                    Text(active.count > 1 ? "\(active.count) iniyor" : "%\(Int((j.fraction ?? 0) * 100)) iniyor").font(VF.mono(11)).foregroundStyle(VF.amber)
                }
                Image(systemName: "chevron.up").font(.system(size: 13, weight: .semibold)).foregroundStyle(VF.ink3)
            }
            .padding(.horizontal, 14).frame(height: 44)
            .background(VF.strip)
            .overlay(alignment: .top) { Sprockets().opacity(0.8) }
            .overlay(alignment: .bottom) { Rectangle().fill(VF.hairline).frame(height: 1) }
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel("\(app.primary.count) video yakalandı. Listeyi aç")
    }

    @ViewBuilder private func stripCard<C: View>(width: CGFloat, highlight: Bool, @ViewBuilder _ c: () -> C) -> some View {
        VStack(alignment: .leading, spacing: 2) { c() }
            .padding(.horizontal, 10).frame(width: width, height: 56, alignment: .leading)
            .background(VF.surface, in: RoundedRectangle(cornerRadius: 4))
            .overlay(RoundedRectangle(cornerRadius: 4).strokeBorder(highlight ? VF.red : VF.hairline, lineWidth: highlight ? 1.5 : 1))
    }
}

/// Yakalanan video karesi (kompakt): kırmızı çerçeve, sağda İndir (hemen başlatır); karta dokunmak seçenekleri açar.
struct CaptureCard: View {
    @EnvironmentObject var app: AppModel
    let c: MediaCandidate
    let quality: String
    var body: some View {
        HStack(spacing: 10) {
            VStack(alignment: .leading, spacing: 3) {
                HStack(spacing: 5) {
                    Circle().fill(VF.red).frame(width: 5, height: 5)
                    AudioChip(code: c.audioLanguage)
                    Text([quality, c.sizeBytes.map { Format.bytes($0) }, c.durationSeconds > 0 ? Clock.format(c.durationSeconds) : nil].compactMap { $0 }.joined(separator: " · "))
                        .font(VF.mono(10)).foregroundStyle(VF.ink2).lineLimit(1)
                }
                Text(app.named(c).display()).font(VF.display(16)).foregroundStyle(VF.ink).lineLimit(1)
                if let r = c.unsupportedReason { Text(r).font(VF.body(10)).foregroundStyle(VF.amber).lineLimit(1) }
            }
            Spacer(minLength: 0)
            if c.unsupportedReason == nil {
                Button { app.quickDownload(c.id) } label: {
                    Image(systemName: "arrow.down.to.line").font(.system(size: 15, weight: .semibold)).foregroundStyle(.white)
                        .frame(width: 40, height: 40).background(VF.redFill, in: RoundedRectangle(cornerRadius: 6))
                }
                .buttonStyle(.plain).accessibilityLabel("İndir")
            }
        }
        .padding(.leading, 10).padding(.trailing, 6).padding(.vertical, 6)
        .frame(width: 236, height: 56)
        .background(VF.surface, in: RoundedRectangle(cornerRadius: 4))
        .overlay(RoundedRectangle(cornerRadius: 4).strokeBorder(VF.red, lineWidth: 1.5))
        .contentShape(Rectangle())
        .onTapGesture { app.openOptions(c.id) }
        .contextMenu {
            Button { app.quickDownload(c.id) } label: { Label("Şimdi indir", systemImage: "arrow.down") }
            Button { app.openOptions(c.id) } label: { Label("Seçenekler…", systemImage: "slider.horizontal.3") }
            Button { UIPasteboard.general.string = c.url } label: { Label("Bağlantıyı kopyala", systemImage: "link") }
        }
    }
}

/// İnen/sıradaki iş karesi (kompakt): ad, ince amber çizgi, yüzde ve hız.
struct JobCard: View {
    @EnvironmentObject var app: AppModel
    let j: JobRecord
    var body: some View {
        VStack(alignment: .leading, spacing: 5) {
            Text(j.title).font(VF.body(13)).foregroundStyle(j.state == .Queued ? VF.ink2 : VF.ink).lineLimit(1)
            if j.isActive || j.state == .Paused {
                GeometryReader { g in
                    ZStack(alignment: .leading) {
                        Capsule().fill(VF.raised)
                        Capsule().fill(VF.amber).frame(width: g.size.width * (j.fraction ?? 0))
                    }
                }.frame(height: 3)
            }
            HStack(spacing: 6) {
                Text(j.state == .Downloading ? "\(Int((j.fraction ?? 0) * 100))%" : j.statusText).foregroundStyle(j.statusColor)
                if j.speedBps > 0 && j.state == .Downloading { Text("\(Format.bytes(j.speedBps))/sn").foregroundStyle(VF.ink3) }
            }
            .font(VF.mono(10)).lineLimit(1)
        }
        .padding(.horizontal, 10).padding(.vertical, 6)
        .frame(width: 176, height: 56, alignment: .leading)
        .background(VF.surface, in: RoundedRectangle(cornerRadius: 4))
        .overlay(RoundedRectangle(cornerRadius: 4).strokeBorder(VF.hairline))
        .contentShape(Rectangle())
        .onTapGesture { app.tab = .queue }
    }
}

/// Yakalananların tamamı: diğer adaylar, sayfadaki altyazılar, bölümler, çoklu seçim.
struct ResultsSheet: View {
    @EnvironmentObject var app: AppModel
    @ObservedObject var coordinator = DownloadCoordinator.shared
    @Environment(\.dismiss) var dismiss
    var coordinatorJobs: [JobRecord] { coordinator.jobs.filter { $0.isActive || $0.state == .Paused } }
    var body: some View {
        let names = Labels.qualities(app.all)
        NavigationStack {
            List {
                if !app.warnings.isEmpty {
                    Section { ForEach(app.warnings, id: \.self) { Label($0, systemImage: "exclamationmark.triangle").font(VF.body(13)).foregroundStyle(VF.amber) } }
                }
                if !coordinatorJobs.isEmpty {
                    Section("İnenler") { ForEach(coordinatorJobs) { j in JobCard(j: j).frame(maxWidth: .infinity, alignment: .leading).listRowBackground(VF.surface) } }
                }
                Section {
                    ForEach(app.primary) { c in CandidateRow(c: c, quality: names[c.id] ?? Labels.quality(c)) }
                } header: {
                    HStack {
                        Text("Yakalanan videolar")
                        Spacer()
                        if app.all.filter({ !$0.audioOnly }).count >= 2 {
                            Button(app.racing ? "Ölçülüyor…" : "En hızlı kaynak") { app.raceSources() }.font(VF.body(12)).disabled(app.racing)
                        }
                    }
                }
                if !app.other.isEmpty {
                    Section("Yalnızca ses ve diğerleri (kısa ya da reklam olabilir)") { ForEach(app.other) { c in CandidateRow(c: c, quality: names[c.id] ?? Labels.quality(c)) } }
                }
                if !app.episodes.isEmpty {
                    Section {
                        EpisodeGrid(dismiss: { dismiss() })
                    } header: { Text("Bölümler (\(app.episodes.count))") } footer: {
                        Text("Bir bölüme dokunun: sayfasını açın ya da indirin. Toplu indirmede her bölümün sayfası arka planda açılıp video yakalanır.")
                    }
                }
                if !app.subtitles.isEmpty {
                    Section("Sayfadaki altyazılar") {
                        ForEach(Array(app.subtitles.enumerated()), id: \.element.url) { i, t in Label(Labels.subtitle(t, i), systemImage: "captions.bubble").foregroundStyle(VF.ink2) }
                    }
                }
                if app.selectedIds.count > 1 {
                    Button { app.enqueueSelected(); dismiss() } label: { Label("Seçilenleri sıraya ekle (\(app.selectedIds.count))", systemImage: "text.badge.plus") }
                }
            }
            .vfListStyle()
            .navigationTitle("Yakalanan videolar").navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .confirmationAction) { Button("Kapat") { dismiss() } } }
        }
        .presentationDetents([.medium, .large])
        .preferredColorScheme(.dark)
    }
}

struct CandidateRow: View {
    @EnvironmentObject var app: AppModel
    @Environment(\.dismiss) var dismiss
    let c: MediaCandidate
    let quality: String
    var body: some View {
        HStack(spacing: 12) {
            Button { app.toggleSelected(c.id) } label: {
                Image(systemName: app.selectedIds.contains(c.id) ? "checkmark.circle.fill" : "circle").font(.title3).foregroundStyle(VF.red)
            }.buttonStyle(.plain).accessibilityLabel(app.selectedIds.contains(c.id) ? "Seçili" : "Seç")
            VStack(alignment: .leading, spacing: 3) {
                HStack(spacing: 6) {
                    Text(quality).font(VF.display(20)).foregroundStyle(VF.ink)
                    Text(Labels.format(c)).font(VF.mono(10)).foregroundStyle(VF.ink2).padding(.horizontal, 6).padding(.vertical, 2).background(VF.raised, in: Capsule())
                    AudioChip(code: c.audioLanguage)
                    if let sp = app.sourceSpeeds[c.id] { Text("\(Format.bytes(sp))/sn").font(VF.mono(10)).foregroundStyle(VF.amber) }
                }
                Text([Format.duration(c.durationSeconds), c.sizeBytes.map { "≈ " + Format.bytes($0) }, Urls.hostOf(c.url)].compactMap { $0 }.filter { !$0.isBlank }.joined(separator: " · "))
                    .font(VF.mono(11)).foregroundStyle(VF.ink3).lineLimit(1)
                if let r = c.unsupportedReason { Text(r).font(VF.body(12)).foregroundStyle(VF.amber) }
            }
            Spacer()
            Button { app.quickDownload(c.id); dismiss() } label: {
                Image(systemName: "arrow.down.to.line").font(.system(size: 15, weight: .semibold)).foregroundStyle(.white)
                    .frame(width: 40, height: 40).background(VF.redFill, in: RoundedRectangle(cornerRadius: 6))
            }
            .buttonStyle(.plain)
            .disabled(c.unsupportedReason != nil).accessibilityLabel("İndir")
        }
        .contentShape(Rectangle())
        .onTapGesture { if c.unsupportedReason == nil { app.openOptions(c.id) } }
        .contextMenu { Button { UIPasteboard.general.string = c.url } label: { Label("Bağlantıyı kopyala", systemImage: "link") } }
        .listRowBackground(VF.surface)
    }
}

/// Başlangıç: kısa kullanım, yer imleri ve son ziyaretler.
struct StartPage: View {
    @EnvironmentObject var app: AppModel
    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 16) {
                if let e = app.error { Label(e, systemImage: "exclamationmark.circle").font(VF.body(14)).foregroundStyle(VF.red).card() }
                VStack(alignment: .leading, spacing: 8) {
                    Text("Nasıl kullanılır").font(VF.display(26)).foregroundStyle(VF.ink)
                    Text("1. Video sayfasının adresini yazın ya da Safari'de Paylaş → VideoFetcher'a dokunun.\n2. Videoyu oynatın; yakalanan video yukarıdaki şeride düşer.\n3. İndir'e dokunun. Dosyalar uygulamasında iPhone'umda › VideoFetcher klasörüne kaydedilir.")
                        .font(VF.body(14)).foregroundStyle(VF.ink2)
                }.card()
                let bm = app.browserStore.bookmarks()
                if !bm.isEmpty {
                    Text("Yer imleri").font(VF.display(22)).foregroundStyle(VF.ink)
                    ForEach(bm.prefix(8), id: \.url) { p in Button { app.openInBrowser(p.url) } label: { PageRow(p: p, icon: "star.fill") }.buttonStyle(.plain) }
                }
                let h = app.browserStore.history()
                if !h.isEmpty {
                    HStack { Text("Son ziyaretler").font(VF.display(22)).foregroundStyle(VF.ink); Spacer(); Button("Tümü") { app.findSheet = .bookmarks }.font(VF.body(14)) }
                    ForEach(h.prefix(10), id: \.url) { p in Button { app.openInBrowser(p.url) } label: { PageRow(p: p, icon: "clock") }.buttonStyle(.plain) }
                }
            }.padding(16)
        }
        .background(VF.bg)
    }
}

struct PageRow: View {
    let p: PageRef
    let icon: String
    var body: some View {
        HStack(spacing: 12) {
            Image(systemName: icon).foregroundStyle(VF.ink3)
            VStack(alignment: .leading, spacing: 2) {
                Text(p.title.ifBlank(Urls.hostOf(p.url) ?? p.url)).font(VF.body(15)).lineLimit(1).foregroundStyle(VF.ink)
                Text(Urls.hostOf(p.url) ?? "").font(VF.mono(11)).foregroundStyle(VF.ink3)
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
                            Image(systemName: t.id == app.activeTabId ? "checkmark.square.fill" : "square").foregroundStyle(VF.red)
                            VStack(alignment: .leading) {
                                Text(t.title.ifBlank("Yeni sekme")).lineLimit(1).foregroundStyle(VF.ink)
                                Text(Urls.hostOf(t.url) ?? "").font(VF.mono(11)).foregroundStyle(VF.ink3)
                            }
                        }
                    }
                }.onDelete { idx in for i in idx { app.closeTab(app.browserTabs[i].id) } }
            }
            .vfListStyle()
            .navigationTitle("Sekmeler").navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .primaryAction) { Button { app.newTab(); dismiss() } label: { Image(systemName: "plus") }.accessibilityLabel("Yeni sekme") }
                ToolbarItem(placement: .cancellationAction) { Button("Kapat") { dismiss() } }
            }
        }
        .preferredColorScheme(.dark)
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
                        VStack(alignment: .leading) {
                            Text(p.title.ifBlank(p.url)).lineLimit(1).foregroundStyle(VF.ink)
                            Text(p.url).font(VF.mono(11)).foregroundStyle(VF.ink3).lineLimit(1)
                        }
                    }
                }
                if mode == 1 && !list.isEmpty { Button("Geçmişi temizle", role: .destructive) { app.clearHistory() } }
            }
            .vfListStyle()
            .navigationTitle(mode == 0 ? "Yer imleri" : "Geçmiş").navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Kapat") { dismiss() } } }
        }
        .preferredColorScheme(.dark)
    }
}

/// Ses dili etiketi: TR (dublaj), ORİJ (altyazılı / orijinal ses), EN…, bilinmiyorsa "?".
struct AudioChip: View {
    let code: String?
    var body: some View {
        if code != nil { chip }
    }
    private var chip: some View {
        Text(AudioLanguage.short(code)).font(VF.mono(9)).foregroundStyle(code == nil ? VF.ink3 : VF.bg)
            .padding(.horizontal, 4).padding(.vertical, 1)
            .background(code == nil ? VF.raised : (code == "tr" ? VF.amber : VF.ink2), in: RoundedRectangle(cornerRadius: 3))
            .accessibilityLabel(AudioLanguage.label(code))
    }
}

/// Bölüm ızgarası: numara kareleri, şu anki bölüm kırmızı çerçeveli, sıradaki/inmiş olan amber nokta.
struct EpisodeGrid: View {
    @EnvironmentObject var app: AppModel
    @ObservedObject var coordinator = DownloadCoordinator.shared
    let dismiss: () -> Void
    var current: Int? { Episodes.numberOf(app.address) }
    var queued: Set<String> { Set(coordinator.jobs.compactMap { $0.pageUrl }) }
    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack(spacing: 8) {
                Button { app.downloadEpisodes(app.episodes); dismiss() } label: { Text("Tümünü indir").frame(maxWidth: .infinity) }
                    .buttonStyle(SecondaryButtonStyle(height: 40))
                if let c = current, app.episodes.contains(where: { $0.number > c }) {
                    Button { app.downloadEpisodes(app.episodes.filter { $0.number > c }); dismiss() } label: { Text("Sonrakileri indir").frame(maxWidth: .infinity) }
                        .buttonStyle(SecondaryButtonStyle(height: 40))
                }
            }
            LazyVGrid(columns: Array(repeating: GridItem(.flexible(), spacing: 6), count: 6), spacing: 6) {
                ForEach(app.episodes, id: \.url) { e in
                    Menu {
                        Text(Self.cleanTitle(e))
                        Button { app.openInBrowser(e.url); dismiss() } label: { Label("Sayfasını aç", systemImage: "globe") }
                        Button { app.downloadEpisodes([e]); dismiss() } label: { Label("İndir", systemImage: "arrow.down.to.line") }
                    } label: {
                        Text("\(e.number)").font(VF.display(20)).foregroundStyle(VF.ink)
                            .frame(maxWidth: .infinity, minHeight: 44)
                            .background(VF.raised, in: RoundedRectangle(cornerRadius: 4))
                            .overlay(RoundedRectangle(cornerRadius: 4).strokeBorder(e.number == current ? VF.red : .clear, lineWidth: 1.5))
                            .overlay(alignment: .topTrailing) { if queued.contains(e.url) { Circle().fill(VF.amber).frame(width: 6, height: 6).padding(4) } }
                    }
                    .accessibilityLabel(Self.cleanTitle(e))
                }
            }
        }
        .padding(.vertical, 6)
        .listRowBackground(VF.surface)
    }

    /// Bağlantı metni çoğu zaman "İzle", tarih ya da kapak yazısıdır: yalnızca anlamlıysa numaranın yanına eklenir.
    static func cleanTitle(_ e: Episodes.Episode) -> String {
        let t = e.title.trimmed
        let junk = t.isBlank || t.count < 3 || Rx(#"(?i)^(izle|watch|play|oynat|yeni|new|\d+|bölüm \d+|\d+\.? ?bölüm)$"#).contains(t)
        return junk ? "\(e.number). Bölüm" : "\(e.number). Bölüm · \(t.take(50))"
    }
}
