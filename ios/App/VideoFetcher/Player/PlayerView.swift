import SwiftUI
import UniformTypeIdentifiers
import AVKit
import AVFoundation
import MediaPlayer
import VideoFetcherCore

/// Oynatıcı durumu (Android `PlayerActivity` karşılığı).
@MainActor final class PlayerModel: ObservableObject {
    let item: LibraryItem
    let player: AVPlayer
    @Published var position: Double = 0
    @Published var duration: Double = 0
    @Published var playing = true
    @Published var rate: Float = 1
    @Published var subtitleText: String? = nil
    @Published var subtitleOffsetMs: Int64
    @Published var tracks: [(String, [Subtitles.Cue])] = []
    @Published var activeTrack: Int? = nil
    @Published var skip: SkipInfo? = nil
    @Published var introPrompt = false
    @Published var showNext = false
    @Published var toast: String? = nil
    @Published var syncing = false
    @Published var markStart: Int64? = nil
    @Published var onlineSubs: [SubtitleTrack] = []
    @Published var subSearching = false
    @Published var subStatus: String? = nil
    @Published var introLoading = false
    private let http = URLSessionFetcher()
    private var timeObs: Any?
    private var introAnswered = false
    private var recapAnswered = false
    /// Gösterilen soru özet için mi (giriş değil).
    @Published var promptRecap = false
    private var cues: [Subtitles.Cue] = []

    init(item: LibraryItem) {
        self.item = item
        player = AVPlayer(url: item.url)
        // Videonun içindeki altyazı izini AVPlayer kendisi de çizer; altyazıyı biz çizdiğimiz için ikisi üst üste biniyordu.
        player.appliesMediaSelectionCriteriaAutomatically = false
        subtitleOffsetMs = PlaybackStore.shared.get(item.url).subOffsetMs
        try? AVAudioSession.sharedInstance().setCategory(.playback, mode: .moviePlayback)
        try? AVAudioSession.sharedInstance().setActive(true)
        let rec = PlaybackStore.shared.get(item.url)
        if rec.posMs > 5_000 { player.seek(to: CMTime(value: rec.posMs, timescale: 1000)); toast = "Kaldığı yerden: \(Clock.format(Double(rec.posMs) / 1000))" }
        // Ses koruması: telefon sesi yüksekken oynatma başlarsa video sesi biraz kısılır.
        if SettingsStore.shared.value.volumeGuard && AVAudioSession.sharedInstance().outputVolume >= 0.9 { player.volume = 0.7 }
        timeObs = player.addPeriodicTimeObserver(forInterval: CMTime(value: 1, timescale: 4), queue: .main) { [weak self] t in
            Task { @MainActor in self?.tick(t.seconds) }
        }
        player.play()
        Task { await load() }
    }

    func close() {
        if let o = timeObs { player.removeTimeObserver(o) }
        PlaybackStore.shared.setPosition(item.url, Int64(position * 1000), Int64(duration * 1000))
        player.pause()
    }

    /// Oynatıcının kendi altyazı çizimini kapatır (gömülü mov_text izleri).
    private func disableNativeSubtitles() async {
        guard let pi = player.currentItem,
              let g = try? await pi.asset.loadMediaSelectionGroup(for: .legible) else { return }
        pi.select(nil, in: g)
    }

    private func load() async {
        await disableNativeSubtitles()
        let d = await AudioDecode.durationMs(item.url)
        duration = Double(d) / 1000
        var list: [(String, [Subtitles.Cue])] = []
        if let srt = item.sidecarSrt, let t = FileIO.readText(srt) {
            let c = Subtitles.parse(t); if !c.isEmpty { list.append(("Yan dosya (.srt)", c)) }
        }
        for (lang, c) in await IOSEmbeddedSubtitles().readTracks(item.url) where list.count < 6 {
            list.append(("Videodaki: \(SubtitleLang.langName(SubtitleLang.normalize(lang)).ifBlank(lang))", c))
        }
        tracks = list
        if !list.isEmpty { selectTrack(0) }
        skip = await IntroAnalyzer.shared.lookup(item.url, item.name)
        // Topluluk veritabanı (AniSkip / SkipDB / IntroDB) yerel tahminden önce gelir.
        if skip.map({ !IntroAnalyzer.trustedSources.contains($0.source) }) ?? true {
            introLoading = true
            if let online = await IntroAnalyzer.shared.fetchOnline(item.url) { skip = online; toast = "Giriş/jenerik bilgisi: \(online.source)" }
            introLoading = false
        }
        if skip == nil, let c = list.first?.1 {
            let p = SkipPoints.find(c, d)
            if let s = p.introStartMs, let e = p.introEndMs { skip = SkipInfo(introStartMs: s, introEndMs: e, creditsStartMs: p.creditsStartMs, source: "Altyazı") }
            else if let cs = p.creditsStartMs { skip = SkipInfo(creditsStartMs: cs, source: "Altyazı") }
        }
    }

    func selectTrack(_ i: Int?) { activeTrack = i; cues = i.flatMap { tracks[safe: $0]?.1 } ?? []; subtitleText = nil }

    private func tick(_ t: Double) {
        guard t.isFinite else { return }
        position = t
        playing = player.timeControlStatus != .paused
        let ms = Int64(t * 1000) - subtitleOffsetMs
        subtitleText = cues.isEmpty ? nil : Subtitles.at(cues, ms)
        if let s = skip {
            let now = Int64(t * 1000)
            // Geri sarılıp girişin öncesine dönülürse yeniden sorulur.
            if let a = s.introStartMs, now < a - 3_000 { introAnswered = false }
            if let a = s.recapStartMs, now < a - 3_000 { recapAnswered = false }
            if let a = s.recapStartMs, let b = s.recapEndMs, now >= a, now < b - 1_500, !recapAnswered {
                if SettingsStore.shared.value.autoSkipIntro { seek(Double(b) / 1000); toast = "Özet atlandı"; recapAnswered = true }
                else { promptRecap = true; introPrompt = true }
            } else if s.hasIntro, let a = s.introStartMs, let b = s.introEndMs, now >= a, now < b - 1_500, !introAnswered {
                if SettingsStore.shared.value.autoSkipIntro { seek(Double(b) / 1000); toast = "Giriş atlandı"; introAnswered = true }
                else { promptRecap = false; introPrompt = true }
            } else if introPrompt { introPrompt = false }
            showNext = s.creditsStartMs.map { now >= $0 } ?? false
        }
        if Int(t) % 10 == 0 { PlaybackStore.shared.setPosition(item.url, Int64(t * 1000), Int64(duration * 1000)) }
    }

    func togglePlay() { if player.timeControlStatus == .paused { player.play(); player.rate = rate } else { player.pause() } }
    func seek(_ s: Double) { player.seek(to: CMTime(seconds: max(0, min(s, max(0, duration - 0.5))), preferredTimescale: 600), toleranceBefore: .zero, toleranceAfter: .zero) }
    func jump(_ d: Double) { seek(position + d) }
    func setRate(_ r: Float) { rate = r; if player.timeControlStatus != .paused { player.rate = r } }

    func skipIntro() {
        if promptRecap { if let b = skip?.recapEndMs { seek(Double(b) / 1000) }; recapAnswered = true }
        else { if let b = skip?.introEndMs { seek(Double(b) / 1000) }; introAnswered = true }
        introPrompt = false
    }
    func declineIntro() { introPrompt = false; if promptRecap { recapAnswered = true } else { introAnswered = true } }
    func alwaysSkip() { SettingsStore.shared.update { $0.autoSkipIntro = true }; skipIntro() }

    func shiftSubtitle(_ d: Int64) {
        subtitleOffsetMs += d
        PlaybackStore.shared.setSubtitleOffset(item.url, subtitleOffsetMs)
        toast = "Altyazı " + (subtitleOffsetMs >= 0 ? "+" : "−") + String(format: "%.1f sn", Double(abs(subtitleOffsetMs)) / 1000).replacingOccurrences(of: ".", with: ",")
    }

    /// Altyazıyı sese göre eşitler (ffsubsync yaklaşımı) ve sonucu yan .srt'ye yazar.
    func autoSync() {
        guard !cues.isEmpty else { toast = "Önce bir altyazı seçin"; return }
        syncing = true
        let file = item.url, c = cues, dur = Int64(duration * 1000)
        Task {
            defer { syncing = false }
            guard let r = try? await SubtitleSync.estimateAdaptive(c, dur, { span in try await IOSSpeechProbe().windows(file, spanMs: span) }) else { toast = "Eşitleme için yeterli konuşma bulunamadı"; return }
            if !r.changes { toast = "Altyazı zaten sesle uyumlu"; return }
            let fixed = SubtitleSync.apply(c, r)
            cues = fixed
            if let i = activeTrack { tracks[i].1 = fixed }
            subtitleOffsetMs = 0; PlaybackStore.shared.setSubtitleOffset(file, 0)
            try? FileIO.writeText(file.deletingPathExtension().appendingPathExtension("srt"), Subtitles.toSrt(fixed))
            toast = "Eşitlendi: \(r.describe())"
        }
    }

    /// Kaydırmayı dosyaya uygular (yan .srt güncellenir).
    func saveSubtitleTiming() {
        guard !cues.isEmpty else { return }
        let shifted = Subtitles.offset(cues, subtitleOffsetMs)
        try? FileIO.writeText(item.url.deletingPathExtension().appendingPathExtension("srt"), Subtitles.toSrt(shifted))
        cues = shifted; subtitleOffsetMs = 0; PlaybackStore.shared.setSubtitleOffset(item.url, 0)
        toast = "Altyazı zamanlaması dosyaya kaydedildi"
    }

    func addSubtitleFile(_ url: URL) {
        let ok = url.startAccessingSecurityScopedResource(); defer { if ok { url.stopAccessingSecurityScopedResource() } }
        guard let d = try? Data(contentsOf: url) else { return }
        let c = Subtitles.parse(OnlineSubtitles.decode([UInt8](d), "tr"))
        guard !c.isEmpty else { toast = "Altyazı okunamadı"; return }
        tracks.append((url.lastPathComponent, c)); selectTrack(tracks.count - 1)
    }

    /// Girişi elle işaretleme: ilk dokunuş başlangıç, ikincisi bitiş; aynı dizinin diğer bölümlerine de uygulanır.
    func markIntro() {
        let now = Int64(position * 1000)
        guard let s = markStart else { markStart = now; toast = "Giriş başlangıcı işaretlendi; bitişte yeniden dokunun"; return }
        markStart = nil
        let (a, b) = (min(s, now), max(s, now))
        Task {
            let n = await IntroAnalyzer.shared.mark(item.url, a, b)
            skip = await IntroAnalyzer.shared.lookup(item.url, item.name)
            toast = n > 0 ? "Giriş kaydedildi; \(n) bölüme daha uygulandı" : "Giriş kaydedildi"
        }
    }

    /// Veritabanından yeniden getirir (elle işaretleme dışında var olanın üzerine yazar).
    func refetchIntro() {
        introLoading = true
        Task {
            defer { introLoading = false }
            if let online = await IntroAnalyzer.shared.fetchOnline(item.url, force: true) { skip = online; toast = "Giriş/jenerik: \(online.source)" }
            else { toast = "Veritabanında bu bölüm için kayıt yok" }
        }
    }

    /// İnternette altyazı: dosya adından dizi/film, sezon, bölüm ve OpenSubtitles karması (birebir sürüm eşleşmesi).
    func searchSubtitles(_ lang: String) {
        let q = MediaNamer.parse(IntroAnalyzer.stripExt(item.name))
        let query = q.display()
        subSearching = true; subStatus = "Aranıyor: \(query)…"
        Task {
            defer { subSearching = false }
            var found: [SubtitleTrack] = []
            for l in lang.components(separatedBy: ",") where found.isEmpty {
                found = await OnlineSubtitles(http).search(query, lang: l.trimmed, limit: 20, file: item.url)
            }
            onlineSubs = found
            subStatus = found.isEmpty ? "\(query) için \(SubtitleLang.langName(lang)) altyazı bulunamadı" : "\(found.count) altyazı bulundu (✓ birebir: bu dosyayla aynı sürüm)"
        }
    }

    /// Seçilen internet altyazısını indirir, iz olarak ekler, sese göre eşitler ve yan .srt'ye yazar.
    func useOnline(_ t: SubtitleTrack) {
        subStatus = "İndiriliyor: \(t.name.take(40))…"
        Task {
            guard let text = try? await OnlineSubtitles(http).download(t) else { subStatus = "Altyazı indirilemedi"; return }
            let c = Subtitles.parse(text)
            guard !c.isEmpty else { subStatus = "Altyazı okunamadı"; return }
            tracks.append(("İnternet: \(t.name.take(40))", c)); selectTrack(tracks.count - 1)
            try? FileIO.writeText(item.url.deletingPathExtension().appendingPathExtension("srt"), Subtitles.toSrt(c))
            subStatus = "Eklendi; sese göre eşitleniyor…"
            autoSync()
        }
    }

    /// Aynı klasörde bir sonraki bölüm (ad: "Dizi - S01E04 …").
    func nextEpisode(in library: [LibraryItem]) -> LibraryItem? {
        let me = MediaNamer.parse(IntroAnalyzer.stripExt(item.name))
        guard let ep = me.episode else { return nil }
        return library.filter { $0.url.deletingLastPathComponent() == item.url.deletingLastPathComponent() }
            .compactMap { i -> (Int, LibraryItem)? in
                let n = MediaNamer.parse(IntroAnalyzer.stripExt(i.name))
                guard MediaNamer.fold(n.title) == MediaNamer.fold(me.title), (n.season ?? 1) == (me.season ?? 1), let e = n.episode, e > ep else { return nil }
                return (e, i)
            }.min { $0.0 < $1.0 }?.1
    }
}

/// AVPlayerLayer görünümü.
struct PlayerLayerView: UIViewRepresentable {
    let player: AVPlayer
    final class V: UIView { override class var layerClass: AnyClass { AVPlayerLayer.self }; var pl: AVPlayerLayer { layer as! AVPlayerLayer } }
    func makeUIView(context: Context) -> V { let v = V(); v.pl.player = player; v.pl.videoGravity = .resizeAspect; v.backgroundColor = .black; return v }
    func updateUIView(_ uiView: V, context: Context) {}
}

/// AirPlay (TV'ye yansıtma) düğmesi.
struct RoutePicker: UIViewRepresentable {
    func makeUIView(context: Context) -> AVRoutePickerView { let v = AVRoutePickerView(); v.tintColor = .white; v.activeTintColor = .systemBlue; v.prioritizesVideoDevices = true; return v }
    func updateUIView(_ uiView: AVRoutePickerView, context: Context) {}
}

struct PlayerView: View {
    @StateObject var model: PlayerModel
    @EnvironmentObject var app: AppModel
    @Environment(\.dismiss) var dismiss
    @State private var controls = true
    @State private var dragStart: CGPoint? = nil
    @State private var dragMode = 0 // 1 parlaklık, 2 ses, 3 sarma
    @State private var seekPreview: Double? = nil
    @State private var importing = false
    @State private var sharing = false
    @State private var showMenu = false
    @ObservedObject private var subStyle = SubtitleStyleStore.shared

    init(item: LibraryItem) { _model = StateObject(wrappedValue: PlayerModel(item: item)) }

    var body: some View {
        GeometryReader { geo in
            ZStack {
                Color.black.ignoresSafeArea()
                PlayerLayerView(player: model.player).ignoresSafeArea()
                doubleTapZones(geo.size).simultaneousGesture(dragGesture(geo.size))
                if let t = model.subtitleText {
                    SubtitleOverlay(text: t, style: subStyle.value, landscape: geo.size.width > geo.size.height, lift: controls ? 96 : 0)
                }
                if controls { controlsOverlay }
                if let p = seekPreview { Text(Clock.format(p)).font(.title.monospacedDigit().bold()).foregroundStyle(.white).padding(12).background(.black.opacity(0.6), in: Capsule()) }
                prompts
                if let t = model.toast {
                    VStack { Text(t).font(.callout).foregroundStyle(.white).padding(.horizontal, 14).padding(.vertical, 8).background(.black.opacity(0.7), in: Capsule()).padding(.top, 60); Spacer() }
                        .task(id: t) { try? await Task.sleep(nanoseconds: 2_500_000_000); if model.toast == t { model.toast = nil } }
                }
            }
        }
        .statusBarHidden(!controls)
        .onDisappear { model.close() }
        .fileImporter(isPresented: $importing, allowedContentTypes: [.plainText, .text, .data]) { r in if case .success(let u) = r { model.addSubtitleFile(u) } }
        .sheet(isPresented: $sharing) { ShareSheet(items: [model.item.url]) }
        .sheet(isPresented: $showMenu) {
            PlayerMenuSheet(model: model, importFile: { showMenu = false; DispatchQueue.main.asyncAfter(deadline: .now() + 0.4) { importing = true } },
                            share: { showMenu = false; DispatchQueue.main.asyncAfter(deadline: .now() + 0.4) { sharing = true } })
                .presentationDetents([.medium, .large])
                .preferredColorScheme(.dark)
        }
    }

    private func doubleTapZones(_ size: CGSize) -> some View {
        HStack(spacing: 0) {
            Color.clear.contentShape(Rectangle())
                .onTapGesture(count: 2) { model.jump(-10); model.toast = "−10 sn" }
                .onTapGesture { withAnimation { controls.toggle() } }
            Color.clear.contentShape(Rectangle())
                .onTapGesture(count: 2) { model.jump(10); model.toast = "+10 sn" }
                .onTapGesture { withAnimation { controls.toggle() } }
        }
    }

    /// Sol dikey: parlaklık, sağ dikey: ses, yatay: sarma.
    private func dragGesture(_ size: CGSize) -> some Gesture {
        DragGesture(minimumDistance: 12)
            .onChanged { v in
                if dragStart == nil { dragStart = v.startLocation; dragMode = abs(v.translation.width) > abs(v.translation.height) ? 3 : (v.startLocation.x < size.width / 2 ? 1 : 2) }
                switch dragMode {
                case 1: UIScreen.main.brightness = max(0, min(1, UIScreen.main.brightness - v.translation.height / size.height / 8))
                case 2: VolumeControl.shift(-Float(v.translation.height / size.height / 8))
                default: seekPreview = max(0, min(model.duration, model.position + Double(v.translation.width / size.width) * 120))
                }
            }
            .onEnded { _ in
                if dragMode == 3, let p = seekPreview { model.seek(p) }
                dragStart = nil; dragMode = 0; seekPreview = nil
            }
    }

    private var controlsOverlay: some View {
        VStack {
            HStack(spacing: 14) {
                Button { dismiss() } label: { Image(systemName: "chevron.down").font(.title2) }
                Text(model.item.name).lineLimit(1).font(.subheadline.bold())
                Spacer()
                RoutePicker().frame(width: 32, height: 32)
                // Menü yerine sayfa: oynatma sürerken saniyede birkaç kez yenilenen ekranda açılır menü kapanıyordu.
                Button { showMenu = true } label: { Image(systemName: "ellipsis.circle").font(.title2) }
                    .accessibilityLabel("Oynatıcı seçenekleri")
            }
            .padding().foregroundStyle(.white)
            .background(LinearGradient(colors: [.black.opacity(0.7), .clear], startPoint: .top, endPoint: .bottom))
            Spacer()
            HStack(spacing: 44) {
                Button { model.jump(-10) } label: { Image(systemName: "gobackward.10").font(.title) }
                Button { model.togglePlay() } label: { Image(systemName: model.playing ? "pause.fill" : "play.fill").font(.system(size: 44)) }
                Button { model.jump(10) } label: { Image(systemName: "goforward.10").font(.title) }
            }.foregroundStyle(.white)
            Spacer()
            VStack(spacing: 4) {
                Slider(value: Binding(get: { model.position }, set: { model.seek($0) }), in: 0...max(1, model.duration))
                HStack { Text(Clock.format(model.position)); Spacer(); if model.rate != 1 { Text(String(format: "%.2g×", model.rate)) }; Text(Clock.format(model.duration)) }
                    .font(.caption.monospacedDigit()).foregroundStyle(.white.opacity(0.85))
            }
            .padding().background(LinearGradient(colors: [.clear, .black.opacity(0.7)], startPoint: .top, endPoint: .bottom))
        }
        .background(VolumeControl.Host().frame(width: 1, height: 1).opacity(0.01))
    }

    @ViewBuilder private var prompts: some View {
        VStack { Spacer(); HStack { Spacer()
            VStack(alignment: .trailing, spacing: 10) {
                if model.introPrompt {
                    VStack(alignment: .leading, spacing: 8) {
                        Text("Giriş atlansın mı?").font(.headline)
                        HStack { Button(model.promptRecap ? "Özeti atla" : "Girişi atla") { model.skipIntro() }.buttonStyle(.borderedProminent); Button("Hayır") { model.declineIntro() }; Button("Hep atla") { model.alwaysSkip() } }
                    }.padding(12).background(.ultraThinMaterial, in: RoundedRectangle(cornerRadius: 12))
                }
                if model.showNext, let next = model.nextEpisode(in: app.library) {
                    Button { app.playing = next } label: { Label("Sonraki bölüm", systemImage: "forward.end.fill") }.buttonStyle(.borderedProminent)
                }
            }.padding(.trailing, 20).padding(.bottom, controls ? 110 : 40)
        } }
    }
}

/// Oynatıcı seçenekleri: üst düzeyde yalnızca hız ve bölümlere giden satırlar; her konu kendi sayfasında.
struct PlayerMenuSheet: View {
    @ObservedObject var model: PlayerModel
    let importFile: () -> Void
    let share: () -> Void

    var body: some View {
        NavigationStack {
            List {
                Section {
                    VStack(alignment: .leading, spacing: 8) {
                        Text("Hız").font(VF.body(13)).foregroundStyle(VF.ink2)
                        Picker("Hız", selection: Binding(get: { model.rate }, set: { model.setRate($0) })) {
                            ForEach([0.5, 0.75, 1, 1.25, 1.5, 2] as [Float], id: \.self) { r in Text(r == 1 ? "1×" : String(format: "%.2g×", r)).tag(r) }
                        }.pickerStyle(.segmented)
                    }
                }
                .listRowBackground(VF.surface)
                Section {
                    NavigationLink { PlayerSubtitlesPage(model: model, importFile: importFile) } label: {
                        row("captions.bubble", "Altyazı", model.activeTrack.flatMap { model.tracks[safe: $0]?.0 } ?? "Kapalı")
                    }
                    NavigationLink { SubtitleStylePage() } label: { row("textformat.size", "Altyazı görünümü", "Boyut, renk, arka plan") }
                    NavigationLink { PlayerTimingPage(model: model) } label: {
                        row("timer", "Altyazı zamanlaması", String(format: "%+.1f sn", Double(model.subtitleOffsetMs) / 1000).replacingOccurrences(of: ".", with: ","))
                    }
                    NavigationLink { PlayerIntroPage(model: model) } label: {
                        row("forward.end", "Giriş ve jenerik", model.skip.map { PlayerIntroPage.describe($0) } ?? (model.introLoading ? "Aranıyor…" : "Bilgi yok"))
                    }
                }
                .listRowBackground(VF.surface)
                Section {
                    Button(action: share) { row("square.and.arrow.up", "Başka uygulamada aç / Paylaş", nil) }
                }
                .listRowBackground(VF.surface)
            }
            .scrollContentBackground(.hidden).background(VF.bg)
            .tint(VF.red)
            .navigationTitle("Oynatıcı").navigationBarTitleDisplayMode(.inline)
        }
    }

    @ViewBuilder private func row(_ icon: String, _ title: String, _ value: String?) -> some View {
        HStack(spacing: 12) {
            Image(systemName: icon).foregroundStyle(VF.red).frame(width: 22)
            Text(title).foregroundStyle(VF.ink)
            Spacer()
            if let value { Text(value).font(VF.body(13)).foregroundStyle(VF.ink3).lineLimit(1) }
        }
    }
}

/// Altyazı izleri ve internetten arama.
struct PlayerSubtitlesPage: View {
    @ObservedObject var model: PlayerModel
    let importFile: () -> Void
    @State private var lang = SettingsStore.shared.value.preferredSubtitleLanguage
    var body: some View {
        List {
            Section("İz") {
                check("Kapalı", model.activeTrack == nil) { model.selectTrack(nil) }
                ForEach(model.tracks.indices, id: \.self) { i in check(model.tracks[i].0, model.activeTrack == i) { model.selectTrack(i) } }
                Button("Dosyadan ekle…", action: importFile)
            }
            .listRowBackground(VF.surface)
            Section {
                Picker("Dil", selection: $lang) { Text("Türkçe").tag("tr"); Text("İngilizce").tag("en"); Text("TR, yoksa EN").tag("tr,en") }.pickerStyle(.segmented)
                Button { model.searchSubtitles(lang) } label: {
                    HStack { Text(model.subSearching ? "Aranıyor…" : "İnternette ara"); Spacer(); if model.subSearching { ProgressView() } }
                }.disabled(model.subSearching)
                if let s = model.subStatus { Text(s).font(VF.body(12)).foregroundStyle(VF.ink2) }
                ForEach(model.onlineSubs, id: \.url) { t in
                    Button { model.useOnline(t) } label: {
                        VStack(alignment: .leading, spacing: 2) {
                            Text(t.name).font(VF.body(14)).foregroundStyle(VF.ink).lineLimit(2)
                            Text(SubtitleLang.langName(t.language)).font(VF.mono(10)).foregroundStyle(VF.ink3)
                        }
                    }
                }
            } header: { Text("İnternetten") } footer: { Text("Dosya adından dizi/bölüm ve dosya karması ile aranır; seçilen altyazı sese göre eşitlenip yanına .srt olarak kaydedilir.") }
            .listRowBackground(VF.surface)
        }
        .scrollContentBackground(.hidden).background(VF.bg).tint(VF.red)
        .navigationTitle("Altyazı").navigationBarTitleDisplayMode(.inline)
    }
    @ViewBuilder private func check(_ title: String, _ on: Bool, _ action: @escaping () -> Void) -> some View {
        Button(action: action) {
            HStack { Text(title).foregroundStyle(VF.ink).lineLimit(1); Spacer(); if on { Image(systemName: "checkmark").foregroundStyle(VF.red) } }
        }
    }
}

/// Altyazı kaydırma ve sese göre eşitleme.
struct PlayerTimingPage: View {
    @ObservedObject var model: PlayerModel
    var body: some View {
        List {
            Section {
                HStack {
                    Button { model.shiftSubtitle(-500) } label: { Image(systemName: "minus").frame(width: 44, height: 36) }.buttonStyle(.bordered)
                    Spacer()
                    Text(String(format: "%+.1f sn", Double(model.subtitleOffsetMs) / 1000).replacingOccurrences(of: ".", with: ",")).font(VF.mono(20))
                    Spacer()
                    Button { model.shiftSubtitle(500) } label: { Image(systemName: "plus").frame(width: 44, height: 36) }.buttonStyle(.bordered)
                }
                HStack {
                    Button("−0,1") { model.shiftSubtitle(-100) }.buttonStyle(.bordered)
                    Spacer()
                    Button("Sıfırla") { model.shiftSubtitle(-model.subtitleOffsetMs) }.buttonStyle(.bordered)
                    Spacer()
                    Button("+0,1") { model.shiftSubtitle(100) }.buttonStyle(.bordered)
                }
            } footer: { Text("Altyazı sesten önce geliyorsa + yönünde, geç geliyorsa − yönünde kaydırın.") }
            .listRowBackground(VF.surface)
            Section {
                Button(model.syncing ? "Eşitleniyor…" : "Sese göre otomatik eşitle") { model.autoSync() }.disabled(model.syncing)
                Button("Zamanlamayı dosyaya kaydet") { model.saveSubtitleTiming() }
            }
            .listRowBackground(VF.surface)
        }
        .scrollContentBackground(.hidden).background(VF.bg).tint(VF.red)
        .navigationTitle("Zamanlama").navigationBarTitleDisplayMode(.inline)
    }
}

/// Giriş/jenerik bilgisi, veritabanı ve elle işaretleme.
struct PlayerIntroPage: View {
    @ObservedObject var model: PlayerModel
    @ObservedObject var settings = SettingsStore.shared
    var body: some View {
        List {
            Section {
                if let s = model.skip { Text(Self.describe(s)).font(VF.body(14)).foregroundStyle(VF.ink) }
                else { Text(model.introLoading ? "Veritabanında aranıyor…" : "Bu bölüm için giriş bilgisi yok").font(VF.body(14)).foregroundStyle(VF.ink3) }
            } footer: { Text("Öncelik: elle işaretleme > bölümler arası ses karşılaştırması > AniSkip / SkipDB / IntroDB > altyazıdan tahmin. Veritabanı kaydı bu dosyanın süresine uymuyorsa kullanılmaz.") }
            .listRowBackground(VF.surface)
            Section {
                Button { model.refetchIntro() } label: {
                    HStack { Text("Veritabanından yeniden getir"); Spacer(); if model.introLoading { ProgressView() } }
                }.disabled(model.introLoading)
                Button(model.markStart == nil ? "Girişi elle işaretle: başlangıç (şu an)" : "Girişi elle işaretle: bitiş (şu an)") { model.markIntro() }
                Toggle("Girişi sormadan atla", isOn: Binding(get: { settings.value.autoSkipIntro }, set: { v in settings.update { $0.autoSkipIntro = v } }))
            }
            .listRowBackground(VF.surface)
        }
        .scrollContentBackground(.hidden).background(VF.bg).tint(VF.red)
        .navigationTitle("Giriş ve jenerik").navigationBarTitleDisplayMode(.inline)
    }

    static func describe(_ s: SkipInfo) -> String {
        func t(_ ms: Int64) -> String { Clock.format(Double(ms) / 1000) }
        var parts: [String] = []
        if let a = s.recapStartMs, let b = s.recapEndMs { parts.append("Özet \(t(a))–\(t(b))") }
        if s.hasIntro, let a = s.introStartMs, let b = s.introEndMs { parts.append("Giriş \(t(a))–\(t(b))") }
        if let c = s.creditsStartMs { parts.append("Jenerik \(t(c))") }
        return parts.joined(separator: " · ") + (s.source.isBlank ? "" : " · \(s.source)")
    }
}

/// UIActivityViewController sarmalayıcısı.
struct ShareSheet: UIViewControllerRepresentable {
    let items: [Any]
    func makeUIViewController(context: Context) -> UIActivityViewController { UIActivityViewController(activityItems: items, applicationActivities: nil) }
    func updateUIViewController(_ vc: UIActivityViewController, context: Context) {}
}

/// Sistem sesi: iOS'ta yalnızca MPVolumeView'in kaydırıcısı üzerinden değiştirilebilir.
@MainActor enum VolumeControl {
    static let view = MPVolumeView(frame: CGRect(x: -100, y: -100, width: 1, height: 1))
    static func shift(_ d: Float) {
        guard let s = view.subviews.compactMap({ $0 as? UISlider }).first else { return }
        s.value = max(0, min(1, s.value + d))
        s.sendActions(for: .valueChanged)
    }
    struct Host: UIViewRepresentable {
        func makeUIView(context: Context) -> UIView { let c = UIView(); c.addSubview(VolumeControl.view); return c }
        func updateUIView(_ uiView: UIView, context: Context) {}
    }
}
