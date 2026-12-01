import SwiftUI
import VideoFetcherCore

/// "Raf" (kütüphane, E-A4): kaldığın yerden devam kartı, dizi başına afiş oranında (2:3) bölüm kartları, filmler.
/// Basılı tutunca: paylaş, altyazı ekle, küçült, kasaya taşı, sil.
struct ShelfScreen: View {
    @EnvironmentObject var app: AppModel
    @ObservedObject var vault = Vault.shared
    @State private var share: URL? = nil
    @State private var confirmDelete: LibraryItem? = nil
    @State private var cleanup = false
    @State private var filter = ""
    @State private var searching = false

    struct Entry: Identifiable { let item: LibraryItem; let name: MediaNamer.Name; var id: String { item.id } }
    struct ShelfGroup: Identifiable { let id: String; let title: String; let seasons: [Int: [Entry]] }

    var items: [LibraryItem] { filter.isBlank ? app.library : app.library.filter { $0.name.localizedCaseInsensitiveContains(filter) } }

    /// Diziler ad + sezona göre gruplanır (bölüm sırasıyla); kalanlar "Filmler ve diğerleri".
    /// Diziler (ad → sezon → bölümler) ve diğerleri.
    var groups: [ShelfGroup] {
        var series: [String: [Int: [Entry]]] = [:]
        var titles: [String: String] = [:]
        var order: [String] = []
        var others: [Entry] = []
        for it in items {
            let n = MediaNamer.parse(IntroAnalyzer.stripExt(it.name))
            if n.episode != nil {
                let key = MediaNamer.fold(n.title)
                if series[key] == nil { order.append(key); titles[key] = n.title }
                series[key, default: [:]][n.season ?? 1, default: []].append(Entry(item: it, name: n))
            } else { others.append(Entry(item: it, name: n)) }
        }
        var out = order.map { k -> ShelfGroup in
            var seasons: [Int: [Entry]] = [:]
            for (sn, list) in series[k]! { seasons[sn] = list.sorted { ($0.name.episode ?? 0) < ($1.name.episode ?? 0) } }
            return ShelfGroup(id: k, title: titles[k] ?? k, seasons: seasons)
        }
        if !others.isEmpty { out.append(ShelfGroup(id: "#other", title: "Filmler ve diğerleri", seasons: [0: others])) }
        return out
    }

    /// Kaldığın yer: yarıda bırakılmış en yeni dosya.
    var resume: (LibraryItem, PlaybackStore.Rec)? {
        app.library.lazy.compactMap { it -> (LibraryItem, PlaybackStore.Rec)? in
            let r = PlaybackStore.shared.get(it.url)
            return r.posMs > 5_000 && r.watchedAt == nil ? (it, r) : nil
        }.first
    }

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 20) {
                    ScreenTitle(text: "Raf") {
                        HStack(spacing: 0) {
                            IconButton(system: "magnifyingglass", label: "Ara") { withAnimation { searching.toggle() }; if !searching { filter = "" } }
                            Menu {
                                Button { app.scanIntros() } label: { Label("Girişleri ve jenerikleri bul", systemImage: "forward.end") }
                                Button { cleanup = true } label: { Label("Depolama temizliği", systemImage: "sparkles") }
                                Button { app.refreshLibrary() } label: { Label("Yenile", systemImage: "arrow.clockwise") }
                            } label: { Image(systemName: "ellipsis").font(.system(size: 17)).foregroundStyle(VF.ink2).frame(width: 44, height: 44) }
                            .accessibilityLabel("Diğer")
                        }
                    }
                    if searching {
                        TextField("", text: $filter, prompt: Text("Rafta ara").foregroundColor(VF.ink3))
                            .font(VF.body(15)).foregroundStyle(VF.ink).padding(.horizontal, 12).frame(height: 40)
                            .background(VF.surface, in: RoundedRectangle(cornerRadius: 6))
                    }
                    status
                    if let res = resume, filter.isBlank { ResumeCard(item: res.0, rec: res.1) }
                    if app.library.isEmpty {
                        Text("Raf boş. İndirilenler burada ve Dosyalar uygulamasında (iPhone'umda › VideoFetcher) görünür.")
                            .font(VF.body(14)).foregroundStyle(VF.ink2)
                    }
                    ForEach(groups) { g in
                        SeriesShelf(group: g, menu: { AnyView(menu($0)) })
                    }
                }
                .padding(.horizontal, 20).padding(.top, 20).padding(.bottom, 24)
            }
            .background(VF.bg)
            .refreshable { app.refreshLibrary() }
            .toolbar(.hidden, for: .navigationBar)
            .sheet(item: $share) { u in ShareSheet(items: [u]) }
            .sheet(isPresented: $cleanup) { CleanupSheet().preferredColorScheme(.dark) }
            .confirmationDialog("Silinsin mi?", isPresented: Binding(get: { confirmDelete != nil }, set: { if !$0 { confirmDelete = nil } }), presenting: confirmDelete) { it in
                Button("\(it.name) silinsin", role: .destructive) { app.delete([it]) }
            }
            .onAppear { app.refreshLibrary() }
        }
    }

    @ViewBuilder private var status: some View {
        if let s = app.shrinking {
            VStack(alignment: .leading, spacing: 6) {
                HStack { Text("Küçültülüyor: \(s.name)").font(VF.body(12)).foregroundStyle(VF.ink2).lineLimit(1); Spacer(); Button("Durdur") { app.cancelShrink() }.font(VF.body(12)) }
                ProgressView(value: s.progress).tint(VF.amber)
            }.card()
        }
        if let n = app.subAdding { Label("Altyazı aranıyor: \(n)", systemImage: "captions.bubble").font(VF.body(12)).foregroundStyle(VF.amber) }
        if let s = app.introScan { Label("Giriş/jenerik taranıyor \(s)", systemImage: "forward.end").font(VF.body(12)).foregroundStyle(VF.amber) }
    }

    @ViewBuilder func menu(_ it: LibraryItem) -> some View {
        Button { app.playing = it } label: { Label("Oynat", systemImage: "play") }
        Button { share = it.url } label: { Label("Paylaş / Başka uygulamada aç", systemImage: "square.and.arrow.up") }
        if !it.isAudio {
            Menu { Button("Türkçe") { app.addSubtitle(it, lang: "tr") }; Button("İngilizce") { app.addSubtitle(it, lang: "en") } } label: { Label("Altyazı ekle", systemImage: "captions.bubble") }
            Button { app.shrink(it) } label: { Label("Küçült (H.265)", systemImage: "arrow.down.right.and.arrow.up.left") }
        }
        Button {
            Task {
                if !vault.unlocked, let e = await vault.unlock() { app.message = e; return }
                do { try await vault.add(it.url); app.message = "Kasaya taşındı"; app.refreshLibrary() } catch { app.message = "Kasaya taşınamadı" }
            }
        } label: { Label("Kasaya taşı", systemImage: "lock") }
        Button(role: .destructive) { confirmDelete = it } label: { Label("Sil", systemImage: "trash") }
    }
}

/// Bir dizi: başlık, sezon seçimi, sezondaki bölümler dönme dolap biçiminde (ortadaki önde, yanlar dönerek arkada),
/// altında seçili bölümün ayrıntısı ve eylemleri. Yandaki karta dokunmak onu öne getirir, öndekine dokunmak oynatır.
struct SeriesShelf: View {
    @EnvironmentObject var app: AppModel
    let group: ShelfScreen.ShelfGroup
    let menu: (LibraryItem) -> AnyView
    @State private var season: Int? = nil
    @State private var index: Int = 0

    var seasons: [Int] { group.seasons.keys.sorted() }
    var current: Int { season ?? seasons.first ?? 0 }
    var entries: [ShelfScreen.Entry] { group.seasons[current] ?? [] }

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text(group.title).font(VF.display(26)).foregroundStyle(VF.ink).lineLimit(1)
            if seasons.count > 1 || (seasons.first ?? 0) > 0 {
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 6) {
                        ForEach(seasons, id: \.self) { sn in
                            Button { withAnimation(.easeInOut(duration: 0.2)) { season = sn; index = startIndex(group.seasons[sn] ?? []) } } label: {
                                Text("\(sn). Sezon").font(VF.body(13, current == sn ? .semibold : .regular))
                                    .foregroundStyle(current == sn ? VF.ink : VF.ink3)
                                    .padding(.horizontal, 12).frame(height: 32)
                                    .background(current == sn ? VF.raised : .clear, in: Capsule())
                                    .overlay(Capsule().strokeBorder(current == sn ? VF.red : VF.hairline, lineWidth: 1))
                            }
                            .buttonStyle(.plain).accessibilityAddTraits(current == sn ? .isSelected : [])
                        }
                    }
                }
            }
            if !entries.isEmpty {
                EpisodeCarousel(entries: entries, index: Binding(get: { min(index, entries.count - 1) }, set: { index = $0 }),
                                play: { app.playing = $0 }, intro: { app.introLabels[$0.id] })
                detail(entries[min(index, entries.count - 1)])
            }
        }
        .onAppear { if season == nil { season = seasons.first; index = startIndex(entries) } }
    }

    /// Başlangıçta öne gelen bölüm: yarıda kalan ya da izlenmemiş ilk bölüm.
    func startIndex(_ list: [ShelfScreen.Entry]) -> Int {
        if let i = list.firstIndex(where: { let r = PlaybackStore.shared.get($0.item.url); return r.posMs > 5_000 && r.watchedAt == nil }) { return i }
        return list.firstIndex(where: { PlaybackStore.shared.get($0.item.url).watchedAt == nil }) ?? 0
    }

    @ViewBuilder func detail(_ e: ShelfScreen.Entry) -> some View {
        let rec = PlaybackStore.shared.get(e.item.url)
        HStack(spacing: 10) {
            VStack(alignment: .leading, spacing: 3) {
                Text(e.name.episode.map { "\(e.name.season ?? 1). Sezon \($0). Bölüm" } ?? e.item.name).font(VF.body(15, .medium)).foregroundStyle(VF.ink).lineLimit(1)
                Text([rec.posMs > 5_000 && rec.watchedAt == nil ? "kaldığın yer " + Clock.format(Double(rec.posMs) / 1000) : nil,
                      rec.watchedAt != nil ? "izlendi" : nil, Format.bytes(e.item.size), app.introLabels[e.item.id]].compactMap { $0 }.joined(separator: " · "))
                    .font(VF.mono(11)).foregroundStyle(VF.ink3).lineLimit(1)
            }
            Spacer(minLength: 4)
            Menu { menu(e.item) } label: {
                Image(systemName: "ellipsis").font(.system(size: 17)).foregroundStyle(VF.ink2).frame(width: 44, height: 44)
                    .background(VF.raised, in: RoundedRectangle(cornerRadius: 6))
            }.accessibilityLabel("Diğer")
            Button { app.playing = e.item } label: { Label(rec.posMs > 5_000 && rec.watchedAt == nil ? "Devam" : "Oynat", systemImage: "play.fill") }
                .buttonStyle(PrimaryButtonStyle(height: 44)).fixedSize()
        }
    }
}

/// Dönme dolap: kartlar üst üste biner, ortadaki önde ve düz, yanlar küçülüp dönerek arkaya gider.
/// Sürükleyerek çevrilir, bırakınca en yakın karta oturur.
struct EpisodeCarousel: View {
    let entries: [ShelfScreen.Entry]
    @Binding var index: Int
    let play: (LibraryItem) -> Void
    let intro: (LibraryItem) -> String?
    @GestureState private var drag: CGFloat = 0
    private let step: CGFloat = 86
    private let cardW: CGFloat = 128

    var body: some View {
        GeometryReader { g in
            let pos = Double(index) - Double(drag / step)
            ZStack {
                ForEach(entries.indices, id: \.self) { i in
                    let d = Double(i) - pos
                    if abs(d) < 4.5 {
                        let e = entries[i]
                        PosterCard(item: e.item, name: e.name, intro: nil)
                            .frame(width: cardW)
                            .overlay(RoundedRectangle(cornerRadius: 4).strokeBorder(i == index && drag == 0 ? VF.red : .clear, lineWidth: 2).padding(.bottom, 22))
                            .scaleEffect(1 - min(abs(d), 3) * 0.13)
                            .rotation3DEffect(.degrees(-d * 30), axis: (x: 0, y: 1, z: 0), perspective: 0.55)
                            .brightness(-min(abs(d), 3) * 0.12)
                            .offset(x: CGFloat(d) * step)
                            .zIndex(-abs(d))
                            .opacity(abs(d) > 3.6 ? 0 : 1)
                            .onTapGesture {
                                if i == index { play(e.item) }
                                else { withAnimation(.spring(response: 0.38, dampingFraction: 0.86)) { index = i } }
                            }
                            .accessibilityElement(children: .combine)
                            .accessibilityLabel(e.name.episode.map { "\($0). Bölüm" } ?? e.item.name)
                            .accessibilityHint(i == index ? "Oynatmak için dokunun" : "Öne getirmek için dokunun")
                    }
                }
            }
            .frame(width: g.size.width, height: g.size.height)
            .contentShape(Rectangle())
            .gesture(
                DragGesture(minimumDistance: 8)
                    .updating($drag) { v, s, _ in s = v.translation.width }
                    .onEnded { v in
                        let target = Double(index) - Double(v.predictedEndTranslation.width / step)
                        withAnimation(.spring(response: 0.42, dampingFraction: 0.86)) {
                            index = max(0, min(entries.count - 1, Int(target.rounded())))
                        }
                    }
            )
        }
        .frame(height: 232)
        .accessibilityAdjustableAction { dir in
            switch dir { case .increment: index = min(entries.count - 1, index + 1); case .decrement: index = max(0, index - 1); default: break }
        }
    }
}

/// Kaldığın yerden devam: 16:9 kart, büyük S/E kodu, kırmızı ilerleme çizgisi.
struct ResumeCard: View {
    @EnvironmentObject var app: AppModel
    let item: LibraryItem
    let rec: PlaybackStore.Rec
    @State private var thumb: UIImage? = nil
    var body: some View {
        let n = MediaNamer.parse(IntroAnalyzer.stripExt(item.name))
        let frac = rec.durMs > 0 ? Double(rec.posMs) / Double(rec.durMs) : 0
        ZStack(alignment: .bottomLeading) {
            if let t = thumb { Image(uiImage: t).resizable().scaledToFill().overlay(VF.bg.opacity(0.55)) }
            VStack(alignment: .leading) {
                (Text("\(n.title) · kaldığın yer ").font(VF.body(12)) + Text(Clock.format(Double(rec.posMs) / 1000)).font(VF.mono(12))).foregroundColor(VF.ink2).lineLimit(1)
                Spacer()
                HStack(alignment: .bottom) {
                    Text(n.episode.map { "S" + pad2(n.season ?? 1) + "\nE" + pad2($0) } ?? n.title).font(VF.display(n.episode != nil ? 56 : 30)).foregroundStyle(VF.ink).lineLimit(2)
                    Spacer()
                    Button { app.playing = item } label: { Label("Devam et", systemImage: "play.fill") }.buttonStyle(PrimaryButtonStyle(height: 44)).fixedSize()
                }
            }
            .padding(20)
            GeometryReader { g in
                VStack { Spacer(); ZStack(alignment: .leading) { Rectangle().fill(VF.raised); Rectangle().fill(VF.red).frame(width: g.size.width * frac) }.frame(height: 4) }
            }
        }
        .aspectRatio(16 / 9, contentMode: .fit)
        .background(VF.surface)
        .clipShape(RoundedRectangle(cornerRadius: 6))
        .overlay(RoundedRectangle(cornerRadius: 6).strokeBorder(VF.hairline))
        .task(id: item.id) { if !item.isAudio { thumb = await Thumbnails.image(item.url, at: max(3, Double(rec.posMs) / 1000)) } }
    }
}

/// Afiş oranında (2:3) bölüm/film kartı.
struct PosterCard: View {
    let item: LibraryItem
    let name: MediaNamer.Name
    let intro: String?
    @State private var thumb: UIImage? = nil
    var body: some View {
        let rec = PlaybackStore.shared.get(item.url)
        let frac: Double = rec.watchedAt != nil ? 1 : (rec.durMs > 0 ? Double(rec.posMs) / Double(rec.durMs) : 0)
        VStack(alignment: .leading, spacing: 6) {
            ZStack(alignment: .bottomLeading) {
                Color.clear
                if let t = thumb { Image(uiImage: t).resizable().scaledToFill().overlay(VF.bg.opacity(0.45)) }
                Text(name.episode.map { "E" + pad2($0) } ?? (item.isAudio ? "♪" : "")).font(VF.display(26)).foregroundStyle(VF.ink).padding(10)
                if frac > 0 {
                    GeometryReader { g in
                        VStack { Spacer(); ZStack(alignment: .leading) { Rectangle().fill(VF.raised); Rectangle().fill(VF.red).frame(width: g.size.width * frac) }.frame(height: 3) }
                    }
                }
            }
            .aspectRatio(2 / 3, contentMode: .fit)
            .background(VF.surface)
            .clipShape(RoundedRectangle(cornerRadius: 4))
            .overlay(RoundedRectangle(cornerRadius: 4).strokeBorder(VF.hairline))
            Text(name.episode.map { "\($0). Bölüm" } ?? name.title).font(VF.body(12)).foregroundStyle(VF.ink2).lineLimit(2)
            if let intro { Text(intro).font(VF.mono(9)).foregroundStyle(VF.amber).lineLimit(1) }
        }
        .contentShape(Rectangle())
        .accessibilityElement(children: .combine)
        .accessibilityAddTraits(.isButton)
        .task(id: item.id) { if !item.isAudio { thumb = await Thumbnails.image(item.url, at: 60) } }
    }
}

extension URL: Identifiable { public var id: String { absoluteString } }

struct FileRow: View {
    let item: LibraryItem
    let intro: String?
    @State private var thumb: UIImage? = nil
    @State private var duration: Double = 0

    var body: some View {
        HStack(spacing: 12) {
            ZStack(alignment: .bottomTrailing) {
                Group {
                    if let t = thumb { Image(uiImage: t).resizable().scaledToFill() }
                    else { Image(systemName: item.isAudio ? "music.note" : "film").font(.title2).foregroundStyle(.secondary).frame(maxWidth: .infinity, maxHeight: .infinity).background(.quaternary) }
                }.frame(width: 96, height: 56).clipShape(RoundedRectangle(cornerRadius: 8))
                if duration > 0 { Text(Clock.format(duration)).font(.caption2.monospacedDigit()).padding(3).background(.black.opacity(0.7), in: RoundedRectangle(cornerRadius: 4)).foregroundStyle(.white).padding(3) }
            }
            VStack(alignment: .leading, spacing: 3) {
                Text(item.name).font(.subheadline).lineLimit(2)
                HStack(spacing: 6) {
                    Text(Format.bytes(item.size))
                    if item.sidecarSrt != nil { Image(systemName: "captions.bubble") }
                    if PlaybackStore.shared.watched(item.url) { Image(systemName: "eye") }
                }.font(.caption).foregroundStyle(.secondary)
                if let intro { Text(intro).font(.caption2).foregroundStyle(.tint) }
            }
        }
        .task(id: item.id) {
            if !item.isAudio { thumb = await Thumbnails.image(item.url) }
            duration = Double(await AudioDecode.durationMs(item.url)) / 1000
        }
    }
}

/// Depolama temizliği: izlenmiş (%90) ya da 30 günden eski dosyalar, en büyükler önde; yan .srt'ler birlikte silinir.
struct CleanupSheet: View {
    @EnvironmentObject var app: AppModel
    @Environment(\.dismiss) var dismiss
    @State private var selected = Set<String>()
    var body: some View {
        let list = app.cleanupCandidates().sorted { $0.size > $1.size }
        let total = list.filter { selected.contains($0.id) }.reduce(Int64(0)) { $0 + $1.size }
        NavigationStack {
            List {
                if list.isEmpty { Text("Temizlenecek dosya yok (izlenmiş ya da 30 günden eski).").foregroundStyle(.secondary) }
                ForEach(list) { it in
                    Button { if selected.contains(it.id) { selected.remove(it.id) } else { selected.insert(it.id) } } label: {
                        HStack {
                            Image(systemName: selected.contains(it.id) ? "checkmark.circle.fill" : "circle").foregroundStyle(.tint)
                            VStack(alignment: .leading) {
                                Text(it.name).lineLimit(1).foregroundStyle(.primary)
                                Text("\(Format.bytes(it.size)) · \(PlaybackStore.shared.watched(it.url) ? "izlendi" : "30 günden eski")").font(.caption).foregroundStyle(.secondary)
                            }
                        }
                    }
                }
            }
            .navigationTitle("Depolama temizliği").navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Kapat") { dismiss() } }
                ToolbarItem(placement: .primaryAction) { Button("Tümü") { selected = Set(list.map { $0.id }) } }
                ToolbarItem(placement: .bottomBar) {
                    Button(role: .destructive) { app.delete(list.filter { selected.contains($0.id) }); app.message = "\(Format.bytes(total)) yer açıldı"; dismiss() } label: {
                        Text("Seçilenleri sil (\(Format.bytes(total)))")
                    }.disabled(selected.isEmpty)
                }
            }
        }
    }
}
