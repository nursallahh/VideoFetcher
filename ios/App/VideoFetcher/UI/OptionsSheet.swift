import SwiftUI
import VideoFetcherCore

extension MediaCandidate: Identifiable {}
extension JobRecord {
    var progressText: String {
        var parts: [String] = []
        if downloadedBytes > 0 { parts.append(Format.bytes(downloadedBytes) + (totalBytes.map { " / " + Format.bytes($0) } ?? "")) }
        if speedBps > 0 && state == .Downloading { parts.append("\(Format.bytes(speedBps))/sn") }
        if let f = fraction, speedBps > 0, let t = totalBytes, t > 0, f < 1 {
            let left = Double(t - downloadedBytes) / Double(speedBps)
            if left.isFinite && left > 0 { parts.append("kalan \(Clock.format(left))") }
        }
        return parts.joined(separator: " · ")
    }
}

/// İndirme seçenekleri (Android `DownloadOptionsScreen`): kalite, ad, kırpma, altyazı dili/kaynağı, efekt, zamanlama.
struct OptionsSheet: View {
    @EnvironmentObject var app: AppModel
    @Environment(\.dismiss) var dismiss
    @State private var scheduleAt = Date().addingTimeInterval(3600)
    @State private var showSchedule = false

    var body: some View {
        NavigationStack {
            Form {
                if let e = app.draft.error { Section { Label(e, systemImage: "exclamationmark.circle").foregroundStyle(.red) } }
                Section("Ad") { TextField("Dosya adı", text: $app.draft.name) }
                Section("Kalite") {
                    let names = Labels.qualities(app.all)
                    Picker("Kalite", selection: Binding(get: { app.draft.qualityId ?? "" }, set: { app.draft.qualityId = $0 })) {
                        ForEach(app.all.filter { $0.unsupportedReason == nil }) { c in
                            Text("\(names[c.id] ?? Labels.quality(c)) · \(Labels.format(c))" + (c.sizeBytes.map { " · ≈ " + Format.bytes($0) } ?? "")).tag(c.id)
                        }
                    }.pickerStyle(.inline).labelsHidden()
                }
                Section {
                    Picker("Dil", selection: Binding(get: { app.draft.subtitleLang ?? "" }, set: { app.draft.subtitleLang = $0.isEmpty ? nil : $0 })) {
                        Text("Yok").tag(""); Text("Türkçe").tag("tr"); Text("İngilizce").tag("en"); Text("Türkçe, yoksa İngilizce").tag("tr,en")
                    }
                    if !app.subtitles.isEmpty || !app.onlineSubs.isEmpty {
                        Picker("Kaynak", selection: Binding(get: { app.draft.subtitleUrl ?? "" }, set: { app.draft.subtitleUrl = $0.isEmpty ? nil : $0 })) {
                            Text("Otomatik (site → video → internet)").tag("")
                            ForEach(Array(app.subtitles.enumerated()), id: \.element.url) { i, t in Text(Labels.subtitle(t, i)).tag(t.url) }
                            ForEach(app.onlineSubs, id: \.url) { t in Text(t.name).tag(t.url) }
                        }
                    }
                    Button(app.onlineSearching ? "Aranıyor…" : "İnternette ara (OpenSubtitles, Podnapisi…)") { app.searchOnlineSubtitles(app.draft.subtitleLang?.substringBefore(",") ?? "tr") }
                        .disabled(app.onlineSearching)
                    Toggle("Altyazıyı görüntüye yaz (yeniden kodlar)", isOn: $app.draft.burnSubtitles)
                    Button(app.subOnlyBusy ? "Altyazı indiriliyor…" : "Yalnızca altyazıyı indir (.srt)") { app.downloadSubtitleOnly() }.disabled(app.subOnlyBusy)
                } header: { Text("Altyazı") } footer: { Text("Bulunan altyazı MP4'ün içine açılıp kapatılabilir iz olarak eklenir ve yanına .srt kaydedilir. İnternetten gelen altyazı sese göre otomatik eşitlenir.") }
                Section {
                    HStack { Text("Başlangıç"); TextField("0:00", text: $app.draft.trimStart).keyboardType(.numbersAndPunctuation).multilineTextAlignment(.trailing) }
                    HStack { Text("Bitiş"); TextField("sona kadar", text: $app.draft.trimEnd).keyboardType(.numbersAndPunctuation).multilineTextAlignment(.trailing) }
                } header: { Text("Kırp") } footer: { Text("Örnek: 1:23 ya da 01:02:03. Kırpma anahtar kareden başlar (kayıpsız).") }
                Section("Görüntü") {
                    Picker("Efekt", selection: $app.draft.effect) {
                        Text("Yok").tag(VideoEffect.None); Text("HDR → SDR").tag(VideoEffect.HdrToSdr); Text("Sinema (kontrast, keskinlik)").tag(VideoEffect.Cinema); Text("Küçült (H.265)").tag(VideoEffect.Shrink)
                    }
                }
                Section {
                    Button { app.submitOptions(now: true) } label: { Label("Şimdi indir", systemImage: "arrow.down.circle.fill") }
                    Button { app.submitOptions(now: false) } label: { Label("Sıraya ekle", systemImage: "text.badge.plus") }
                    Button { showSchedule.toggle() } label: { Label("Zamanla…", systemImage: "clock") }
                    if showSchedule {
                        DatePicker("Başlama zamanı", selection: $scheduleAt, in: Date()...)
                        HStack {
                            Button("30 dk") { scheduleAt = Date().addingTimeInterval(1800) }
                            Button("1 saat") { scheduleAt = Date().addingTimeInterval(3600) }
                            Button("Gece 02:00") { scheduleAt = Self.next2am() }
                        }.buttonStyle(.bordered)
                        Button("Bu zamanda başlat") { app.submitOptions(now: false, atMs: Int64(scheduleAt.timeIntervalSince1970 * 1000)) }
                    }
                }
            }
            .navigationTitle("İndirme seçenekleri").navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Vazgeç") { dismiss() } } }
        }
    }

    static func next2am() -> Date {
        let cal = Calendar.current
        var d = cal.date(bySettingHour: 2, minute: 0, second: 0, of: Date())!
        if d < Date() { d = cal.date(byAdding: .day, value: 1, to: d)! }
        return d
    }
}
