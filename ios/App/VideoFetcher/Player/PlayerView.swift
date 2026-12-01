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
    private var timeObs: Any?
    private var introAnswered = false
    private var cues: [Subtitles.Cue] = []

    init(item: LibraryItem) {
        self.item = item
        player = AVPlayer(url: item.url)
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

    private func load() async {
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
            if s.hasIntro, let a = s.introStartMs, let b = s.introEndMs, now >= a, now < b - 1_500, !introAnswered {
                if SettingsStore.shared.value.autoSkipIntro { seek(Double(b) / 1000); toast = "Giriş atlandı"; introAnswered = true }
                else { introPrompt = true }
            } else if introPrompt, let b = s.introEndMs, now >= b { introPrompt = false }
            showNext = s.creditsStartMs.map { now >= $0 } ?? false
        }
        if Int(t) % 10 == 0 { PlaybackStore.shared.setPosition(item.url, Int64(t * 1000), Int64(duration * 1000)) }
    }

    func togglePlay() { if player.timeControlStatus == .paused { player.play(); player.rate = rate } else { player.pause() } }
    func seek(_ s: Double) { player.seek(to: CMTime(seconds: max(0, min(s, max(0, duration - 0.5))), preferredTimescale: 600), toleranceBefore: .zero, toleranceAfter: .zero) }
    func jump(_ d: Double) { seek(position + d) }
    func setRate(_ r: Float) { rate = r; if player.timeControlStatus != .paused { player.rate = r } }

    func skipIntro() { if let b = skip?.introEndMs { seek(Double(b) / 1000) }; introPrompt = false; introAnswered = true }
    func declineIntro() { introPrompt = false; introAnswered = true }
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

    init(item: LibraryItem) { _model = StateObject(wrappedValue: PlayerModel(item: item)) }

    var body: some View {
        GeometryReader { geo in
            ZStack {
                Color.black.ignoresSafeArea()
                PlayerLayerView(player: model.player).ignoresSafeArea()
                doubleTapZones(geo.size).simultaneousGesture(dragGesture(geo.size))
                if let t = model.subtitleText {
                    VStack { Spacer()
                        Text(t).font(.system(size: geo.size.width > geo.size.height ? 22 : 17, weight: .semibold)).foregroundStyle(.white)
                            .multilineTextAlignment(.center).padding(.horizontal, 10).padding(.vertical, 4)
                            .background(.black.opacity(0.55), in: RoundedRectangle(cornerRadius: 6))
                            .padding(.bottom, controls ? 96 : 28).padding(.horizontal, 16)
                    }.allowsHitTesting(false)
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
                Menu {
                    Section("Hız") { ForEach([0.5, 0.75, 1, 1.25, 1.5, 2] as [Float], id: \.self) { r in Button("\(r == 1 ? "Normal" : String(format: "%.2g×", r))") { model.setRate(r) } } }
                    Section("Altyazı") {
                        Button("Kapalı") { model.selectTrack(nil) }
                        ForEach(model.tracks.indices, id: \.self) { i in Button(model.tracks[i].0) { model.selectTrack(i) } }
                        Button("Dosyadan ekle…") { importing = true }
                        Button("0,5 sn erken") { model.shiftSubtitle(-500) }
                        Button("0,5 sn geç") { model.shiftSubtitle(500) }
                        Button(model.syncing ? "Eşitleniyor…" : "Otomatik eşitle") { model.autoSync() }
                        Button("Zamanlamayı dosyaya kaydet") { model.saveSubtitleTiming() }
                    }
                    Section("Giriş") { Button(model.markStart == nil ? "Girişi işaretle (başlangıç)" : "Girişi işaretle (bitiş)") { model.markIntro() } }
                    Button("Başka uygulamada aç / Paylaş") { sharing = true }
                } label: { Image(systemName: "ellipsis.circle").font(.title2) }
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
                        HStack { Button("Atla") { model.skipIntro() }.buttonStyle(.borderedProminent); Button("Hayır") { model.declineIntro() }; Button("Hep atla") { model.alwaysSkip() } }
                    }.padding(12).background(.ultraThinMaterial, in: RoundedRectangle(cornerRadius: 12))
                }
                if model.showNext, let next = model.nextEpisode(in: app.library) {
                    Button { app.playing = next } label: { Label("Sonraki bölüm", systemImage: "forward.end.fill") }.buttonStyle(.borderedProminent)
                }
            }.padding(.trailing, 20).padding(.bottom, controls ? 110 : 40)
        } }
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
