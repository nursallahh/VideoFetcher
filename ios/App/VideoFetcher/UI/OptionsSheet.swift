import SwiftUI
import VideoFetcherCore

extension MediaCandidate: Identifiable {}
extension JobRecord {
    var progressText: String {
        var parts: [String] = []
        if downloadedBytes > 0 { parts.append(Format.bytes(downloadedBytes) + (totalBytes.map { " / " + Format.bytes($0) } ?? "")) }
        if speedBps > 0 && state == .Downloading { parts.append("\(Format.bytes(speedBps))/sn") }
        if let left = remainingSeconds, left.isFinite, left > 0, state == .Downloading { parts.append("kalan \(Clock.format(left))") }
        return parts.joined(separator: " · ")
    }
}

/// İndirme seçenekleri (E-A2): büyük ad, film şeridi içinde kalite seçimi, altyazı / görüntü / aralık satırları,
/// altta zamanla, sıraya ekle ve İndir.
struct OptionsScreen: View {
    @EnvironmentObject var app: AppModel
    @Environment(\.dismiss) var dismiss
    @State private var editingName = false
    @State private var customSchedule = false
    @State private var scheduleAt = Date().addingTimeInterval(3600)

    var body: some View {
        NavigationStack {
            VStack(spacing: 0) {
                ScrollView {
                    VStack(alignment: .leading, spacing: 0) {
                        header
                        qualityStrip
                        rows.padding(.horizontal, 20).padding(.top, 8)
                        if let e = app.draft.error {
                            Label(e, systemImage: "exclamationmark.circle").font(VF.body(13)).foregroundStyle(VF.red).padding(20)
                        }
                    }
                }
                actions
            }
            .background(VF.bg)
            .toolbar(.hidden, for: .navigationBar)
            .navigationDestination(for: OptionsRoute.self) { r in
                switch r {
                case .subtitle: SubtitlePickerView()
                case .effect: EffectPickerView()
                case .trim: TrimView()
                }
            }
        }
        .preferredColorScheme(.dark)
        .sheet(isPresented: $customSchedule) { scheduleSheet }
    }

    // MARK: Başlık

    private var header: some View {
        VStack(alignment: .leading, spacing: 0) {
            HStack {
                IconButton(system: "xmark", label: "Kapat") { dismiss() }
                Spacer()
                if let c = app.draftCandidate {
                    Text([Labels.format(c), c.durationSeconds > 0 ? Clock.format(c.durationSeconds) : nil].compactMap { $0 }.joined(separator: " · "))
                        .font(VF.mono(11)).foregroundStyle(VF.ink3).padding(.trailing, 12)
                }
            }
            .frame(height: 56).padding(.horizontal, 4)
            VStack(alignment: .leading, spacing: 4) {
                Text(Urls.hostOf(app.address) ?? Urls.hostOf(app.draftCandidate?.url ?? "") ?? "").font(VF.body(12)).foregroundStyle(VF.red)
                if editingName {
                    TextField("Dosya adı", text: $app.draft.name, axis: .vertical)
                        .font(VF.display(34)).foregroundStyle(VF.ink).submitLabel(.done)
                        .onSubmit { editingName = false }
                } else {
                    Button { editingName = true } label: {
                        Text(app.draft.name.ifBlank("Adsız video")).font(VF.display(40)).foregroundStyle(VF.ink)
                            .multilineTextAlignment(.leading).lineLimit(3).minimumScaleFactor(0.6)
                            .frame(maxWidth: .infinity, alignment: .leading)
                    }
                    .buttonStyle(.plain).accessibilityHint("Adı düzenlemek için dokunun")
                }
            }
            .padding(.horizontal, 20).padding(.bottom, 20)
        }
    }

    // MARK: Kalite

    private var qualityStrip: some View {
        let list = app.all.filter { $0.unsupportedReason == nil }
        let names = Labels.qualities(app.all)
        let best = QualityPreset.pick(app.all, SettingsStore.shared.value.preset)?.id
        return FilmStrip(vertical: 8) {
            VStack(spacing: 2) {
                ForEach(list) { c in
                    let on = app.draft.qualityId == c.id
                    Button { app.draft.qualityId = c.id } label: {
                        HStack(spacing: 12) {
                            Text(names[c.id] ?? Labels.quality(c)).font(VF.display(22)).frame(width: 120, alignment: .leading).lineLimit(1).minimumScaleFactor(0.7)
                            Spacer()
                            Text([c.audioOnly ? "Ses" : Labels.format(c), c.sizeBytes.map { Format.bytes($0) }, c.id == best ? "önerilen" : nil].compactMap { $0 }.joined(separator: " · "))
                                .font(VF.mono(12)).foregroundStyle(VF.ink3)
                        }
                        .foregroundStyle(on ? VF.ink : VF.ink2)
                        .padding(.horizontal, 16).frame(height: 56)
                        .background(on ? VF.raised : .clear, in: RoundedRectangle(cornerRadius: 4))
                        .overlay(alignment: .leading) { if on { Rectangle().fill(VF.red).frame(width: 3) } }
                        .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                    .accessibilityAddTraits(on ? .isSelected : [])
                }
            }
            .padding(.horizontal, 12)
        }
    }

    // MARK: Satırlar

    private var rows: some View {
        VStack(spacing: 0) {
            audioRow
            NavigationLink(value: OptionsRoute.subtitle) { DisclosureRow(label: "Altyazı", value: subtitleSummary) }.buttonStyle(.plain)
            NavigationLink(value: OptionsRoute.effect) { DisclosureRow(label: "Görüntü", value: Self.effectName(app.draft.effect)) }.buttonStyle(.plain)
            NavigationLink(value: OptionsRoute.trim) { DisclosureRow(label: "Aralık", value: trimSummary) }.buttonStyle(.plain)
        }
    }

    /// Ses dili: akışta birden çok dil varsa seçilir, yoksa bulunan dil gösterilir.
    @ViewBuilder private var audioRow: some View {
        if let c = app.draftCandidate, let rs = c.audioRenditions, rs.count > 1 {
            HStack(spacing: 12) {
                Text("Ses").foregroundStyle(VF.ink2)
                Spacer()
                Picker("Ses", selection: Binding(get: { app.draft.audioUrl ?? c.separateAudioUrl ?? "" }, set: { app.draft.audioUrl = $0.isEmpty ? nil : $0 })) {
                    ForEach(rs.filter { $0.url != nil }, id: \.url) { r in Text("\(AudioLanguage.label(r.language)) · \(r.name)").tag(r.url ?? "") }
                }
                .pickerStyle(.menu).tint(VF.ink)
            }
            .font(VF.body(15)).frame(minHeight: 52)
            .overlay(alignment: .top) { Rectangle().fill(VF.hairline).frame(height: 1) }
        } else {
            HStack(spacing: 12) {
                Text("Ses").foregroundStyle(VF.ink2)
                Spacer()
                Text(AudioLanguage.label(app.draftCandidate?.audioLanguage)).foregroundStyle(app.draftCandidate?.audioLanguage == nil ? VF.ink3 : VF.ink)
            }
            .font(VF.body(15)).frame(minHeight: 52)
            .overlay(alignment: .top) { Rectangle().fill(VF.hairline).frame(height: 1) }
        }
    }

    var subtitleSummary: String {
        if let u = app.draft.subtitleUrl, let t = (app.subtitles + app.onlineSubs).first(where: { $0.url == u }) {
            return t.format == "online" ? "İnternetten · " + SubtitleLang.langName(t.language) : "Sayfadan · " + SubtitleLang.langName(t.language)
        }
        guard let l = app.draft.subtitleLang else { return "Yok" }
        return l == "tr,en" ? "Türkçe, yoksa İngilizce" : SubtitleLang.langName(l)
    }
    var trimSummary: String {
        if app.draft.trimStart.isBlank && app.draft.trimEnd.isBlank { return "Tamamı" }
        return "\(app.draft.trimStart.ifBlank("0:00")) – \(app.draft.trimEnd.ifBlank("son"))"
    }
    static func effectName(_ e: VideoEffect) -> String {
        switch e { case .None: return "Orijinal"; case .HdrToSdr: return "HDR → SDR"; case .Cinema: return "Sinema"; case .Shrink: return "Küçült (H.265)" }
    }

    // MARK: Eylemler

    private var actions: some View {
        HStack(spacing: 8) {
            Menu {
                Button("30 dakika sonra") { schedule(Date().addingTimeInterval(1800)) }
                Button("1 saat sonra") { schedule(Date().addingTimeInterval(3600)) }
                Button("Gece 02:00") { schedule(Self.next2am()) }
                Button("Saat seç…") { customSchedule = true }
            } label: {
                Image(systemName: "clock").font(.system(size: 17)).foregroundStyle(VF.ink2).frame(width: 52, height: 52)
                    .background(VF.raised, in: RoundedRectangle(cornerRadius: 6))
            }.accessibilityLabel("Zamanla")
            Button { app.submitOptions(now: false) } label: {
                Image(systemName: "text.badge.plus").font(.system(size: 17)).foregroundStyle(VF.ink2).frame(width: 52, height: 52)
                    .background(VF.raised, in: RoundedRectangle(cornerRadius: 6))
            }.buttonStyle(.plain).accessibilityLabel("Sıraya ekle")
            Button { app.submitOptions(now: true) } label: { Label("İndir", systemImage: "arrow.down.to.line") }
                .buttonStyle(PrimaryButtonStyle(height: 52))
        }
        .padding(.horizontal, 16).padding(.top, 12).padding(.bottom, 16)
        .background(VF.bg)
        .overlay(alignment: .top) { Rectangle().fill(VF.hairline).frame(height: 1) }
    }

    private func schedule(_ d: Date) { app.submitOptions(now: false, atMs: Int64(d.timeIntervalSince1970 * 1000)) }

    private var scheduleSheet: some View {
        NavigationStack {
            VStack(spacing: 20) {
                DatePicker("Başlama zamanı", selection: $scheduleAt, in: Date()...).datePickerStyle(.graphical).tint(VF.red)
                Button("Bu zamanda başlat") { customSchedule = false; schedule(scheduleAt) }.buttonStyle(PrimaryButtonStyle(height: 48))
                Spacer()
            }
            .padding(20).background(VF.bg)
            .navigationTitle("Zamanla").navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Vazgeç") { customSchedule = false } } }
        }
        .preferredColorScheme(.dark)
    }

    static func next2am() -> Date {
        let cal = Calendar.current
        var d = cal.date(bySettingHour: 2, minute: 0, second: 0, of: Date())!
        if d < Date() { d = cal.date(byAdding: .day, value: 1, to: d)! }
        return d
    }
}

enum OptionsRoute: Hashable { case subtitle, effect, trim }

/// Altyazı: dil, kaynak (otomatik / sayfadaki / internetten bulunan) ve düzenlenebilir sorguyla internette arama.
/// Arama sonucu ya da "bulunamadı" bilgisi burada, aramanın hemen altında gösterilir.
struct SubtitlePickerView: View {
    @EnvironmentObject var app: AppModel
    @FocusState private var queryFocused: Bool

    private let langs: [(String?, String)] = [(nil, "Yok"), ("tr", "Türkçe"), ("en", "İngilizce"), ("tr,en", "Türkçe, yoksa İngilizce")]

    var body: some View {
        List {
            Section("Dil") {
                ForEach(langs.indices, id: \.self) { i in
                    let (code, name) = langs[i]
                    choice(name, selected: app.draft.subtitleLang == code) {
                        app.draft.subtitleLang = code
                        if code == nil { app.draft.subtitleUrl = nil }
                    }
                }
            }
            if app.draft.subtitleLang != nil {
                Section {
                    choice("Otomatik", detail: "site → video → internet", selected: app.draft.subtitleUrl == nil) { app.draft.subtitleUrl = nil }
                    ForEach(Array(app.subtitles.enumerated()), id: \.element.url) { i, t in
                        choice(Labels.subtitle(t, i), detail: "sayfadan", selected: app.draft.subtitleUrl == t.url) { app.draft.subtitleUrl = t.url }
                    }
                    ForEach(app.onlineSubs, id: \.url) { t in
                        choice(t.name, detail: SubtitleLang.langName(t.language), selected: app.draft.subtitleUrl == t.url) { app.draft.subtitleUrl = t.url }
                    }
                } header: { Text("Kaynak") }

                Section {
                    HStack(spacing: 8) {
                        TextField("Dizi ya da film adı", text: $app.subtitleQuery)
                            .font(VF.body(15)).foregroundStyle(VF.ink).focused($queryFocused)
                            .submitLabel(.search).onSubmit { search() }
                            .textInputAutocapitalization(.words).autocorrectionDisabled()
                        if app.onlineSearching { ProgressView().tint(VF.amber) }
                        else { Button("Ara") { search() }.font(VF.body(15, .semibold)).foregroundStyle(VF.red).buttonStyle(.plain) }
                    }
                    if let s = app.onlineStatus {
                        Text(s).font(VF.body(13)).foregroundStyle(app.onlineSubs.isEmpty && !app.onlineSearching ? VF.amber : VF.ink2)
                    }
                } header: { Text("İnternette ara") } footer: {
                    Text("OpenSubtitles, Podnapisi (ve ayarlardaki anahtarlarla SubDL, Wyzie). Ad sezon/bölüm içerebilir: \"Dark S01E03\" ya da \"Dark 1. Sezon 3. Bölüm\". İnternetten gelen altyazı sese göre otomatik eşitlenir.")
                }

                Section {
                    Toggle("Altyazıyı görüntüye yaz (yeniden kodlar)", isOn: $app.draft.burnSubtitles).tint(VF.red)
                    Button { app.downloadSubtitleOnly() } label: {
                        HStack { Text(app.subOnlyBusy ? "Altyazı indiriliyor…" : "Yalnızca altyazıyı indir (.srt)"); Spacer(); if app.subOnlyBusy { ProgressView() } }
                    }.disabled(app.subOnlyBusy)
                } footer: { Text("Bulunan altyazı MP4'ün içine açılıp kapatılabilir iz olarak eklenir ve yanına .srt kaydedilir.") }
            }
        }
        .vfListStyle()
        .navigationTitle("Altyazı").navigationBarTitleDisplayMode(.inline)
        .toolbar(.visible, for: .navigationBar)
        .onAppear { if app.subtitleQuery.isBlank { app.subtitleQuery = app.draft.name } }
    }

    private func search() {
        queryFocused = false
        app.searchOnlineSubtitles()
    }

    @ViewBuilder private func choice(_ title: String, detail: String? = nil, selected: Bool, _ action: @escaping () -> Void) -> some View {
        Button(action: action) {
            HStack(spacing: 12) {
                VStack(alignment: .leading, spacing: 2) {
                    Text(title).font(VF.body(15)).foregroundStyle(VF.ink).lineLimit(2)
                    if let detail { Text(detail).font(VF.mono(11)).foregroundStyle(VF.ink3) }
                }
                Spacer()
                if selected { Image(systemName: "checkmark").foregroundStyle(VF.red) }
            }
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityAddTraits(selected ? .isSelected : [])
        .listRowBackground(VF.surface)
    }
}

struct EffectPickerView: View {
    @EnvironmentObject var app: AppModel
    var body: some View {
        List {
            ForEach([VideoEffect.None, .HdrToSdr, .Cinema, .Shrink], id: \.self) { e in
                Button { app.draft.effect = e } label: {
                    HStack {
                        VStack(alignment: .leading, spacing: 2) {
                            Text(OptionsScreen.effectName(e)).font(VF.body(15)).foregroundStyle(VF.ink)
                            Text(Self.detail(e)).font(VF.body(12)).foregroundStyle(VF.ink3)
                        }
                        Spacer()
                        if app.draft.effect == e { Image(systemName: "checkmark").foregroundStyle(VF.red) }
                    }.contentShape(Rectangle())
                }
                .buttonStyle(.plain).listRowBackground(VF.surface)
            }
        }
        .vfListStyle()
        .navigationTitle("Görüntü").navigationBarTitleDisplayMode(.inline)
        .toolbar(.visible, for: .navigationBar)
    }
    static func detail(_ e: VideoEffect) -> String {
        switch e {
        case .None: return "Kayıpsız: yeniden kodlanmaz, en hızlısı"
        case .HdrToSdr: return "HDR videoyu normal ekranlar için çevirir"
        case .Cinema: return "Kontrast ve keskinlik"
        case .Shrink: return "H.265 ile yaklaşık yarı boyut"
        }
    }
}

struct TrimView: View {
    @EnvironmentObject var app: AppModel
    var body: some View {
        List {
            Section {
                HStack { Text("Başlangıç").foregroundStyle(VF.ink2); TextField("0:00", text: $app.draft.trimStart).keyboardType(.numbersAndPunctuation).multilineTextAlignment(.trailing).font(VF.mono(15)) }
                HStack { Text("Bitiş").foregroundStyle(VF.ink2); TextField("sona kadar", text: $app.draft.trimEnd).keyboardType(.numbersAndPunctuation).multilineTextAlignment(.trailing).font(VF.mono(15)) }
                if !app.draft.trimStart.isBlank || !app.draft.trimEnd.isBlank {
                    Button("Tamamını indir") { app.draft.trimStart = ""; app.draft.trimEnd = "" }.foregroundStyle(VF.red)
                }
            } footer: { Text("Örnek: 1:23 ya da 01:02:03. Kırpma anahtar kareden başlar (kayıpsız).") }
            .listRowBackground(VF.surface)
        }
        .vfListStyle()
        .navigationTitle("Aralık").navigationBarTitleDisplayMode(.inline)
        .toolbar(.visible, for: .navigationBar)
    }
}
