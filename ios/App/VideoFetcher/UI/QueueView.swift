import SwiftUI
import VideoFetcherCore

/// "Kurgu" (indirmeler, E-A3): toplam hız ve bitiş saati, en öndeki işin parça haritası, altında sıradaki ve biten işler.
struct CutScreen: View {
    @EnvironmentObject var app: AppModel
    @ObservedObject var c = DownloadCoordinator.shared
    @ObservedObject var net = NetworkMonitor.shared
    @ObservedObject var settings = SettingsStore.shared

    var totalSpeed: Int64 { c.jobs.filter { $0.state == .Downloading }.reduce(0) { $0 + $1.speedBps } }
    var lead: JobRecord? { c.jobs.first { JobRecord.RUNNING.contains($0.state) } ?? c.jobs.first { $0.state == .Paused || $0.state == .Queued } }
    var finishAt: String? {
        let left = c.jobs.filter { $0.isActive }.compactMap { $0.remainingSeconds }.max()
        guard let left, left > 0, left < 86_400 * 2 else { return nil }
        return Date().addingTimeInterval(left).formatted(date: .omitted, time: .shortened)
    }

    var body: some View {
        NavigationStack {
            List {
                Section {
                    VStack(alignment: .leading, spacing: 20) {
                        ScreenTitle(text: "Kurgu") {
                            VStack(alignment: .trailing, spacing: 2) {
                                if totalSpeed > 0 { Text("\(Format.bytes(totalSpeed))/sn").font(VF.mono(16)).foregroundStyle(VF.amber) }
                                if let f = finishAt { Text("hepsi \(f)'de biter").font(VF.body(12)).foregroundStyle(VF.ink3) }
                                else if !net.connected { Text("Bağlantı yok").font(VF.body(12)).foregroundStyle(VF.red) }
                            }
                        }
                        if c.jobs.contains(where: { JobRecord.RUNNING.contains($0.state) }) {
                            Label("İndirme sürerken uygulamayı açık tutun: arka planda iOS indirmeyi durdurur.", systemImage: "iphone")
                                .font(VF.body(12)).foregroundStyle(VF.ink3)
                        }
                        if let j = lead { LeadJob(j: j) }
                        if c.jobs.isEmpty {
                            Text("Henüz indirme yok. Tarayıcıda bir video açın; yakalanan video şeride düşünce İndir'e dokunun.")
                                .font(VF.body(14)).foregroundStyle(VF.ink2)
                        }
                    }
                    .padding(.vertical, 8)
                }
                .listRowBackground(VF.bg).listRowSeparator(.hidden)
                .listRowInsets(EdgeInsets(top: 0, leading: 20, bottom: 0, trailing: 20))

                let rest = c.jobs.filter { $0.id != lead?.id && $0.state != .Done }
                if !rest.isEmpty {
                    Section { ForEach(rest) { j in JobRow(j: j) } }
                        .listRowBackground(VF.bg).listRowSeparatorTint(VF.hairline)
                }
                let done = c.jobs.filter { $0.state == .Done && $0.id != lead?.id }
                if !done.isEmpty {
                    Section { ForEach(Array(done.reversed())) { j in JobRow(j: j) } } header: { Text("Bitenler").font(VF.body(12)).foregroundStyle(VF.ink3) }
                        .listRowBackground(VF.bg).listRowSeparatorTint(VF.hairline)
                }
            }
            .listStyle(.plain)
            .scrollContentBackground(.hidden).background(VF.bg)
            .toolbar(.hidden, for: .navigationBar)
            .safeAreaInset(edge: .top) {
                HStack(spacing: 4) {
                    Spacer()
                    Toggle(isOn: Binding(get: { settings.value.wifiOnly }, set: { v in settings.update { $0.wifiOnly = v }; c.kick() })) {
                        Text("Yalnızca Wi-Fi").font(VF.body(12)).foregroundStyle(VF.ink3)
                    }.toggleStyle(.switch).tint(VF.red).fixedSize()
                    Menu {
                        Button { c.pauseAll() } label: { Label("Tümünü duraklat", systemImage: "pause") }
                        Button { c.resumeAll() } label: { Label("Tümünü sürdür", systemImage: "play") }
                        Button(role: .destructive) { c.clearFinished() } label: { Label("Bitenleri temizle", systemImage: "trash") }
                    } label: { Image(systemName: "ellipsis").font(.system(size: 17)).foregroundStyle(VF.ink2).frame(width: 44, height: 44) }
                    .accessibilityLabel("Diğer")
                }
                .padding(.horizontal, 12).background(VF.bg)
            }
        }
    }
}

/// En öndeki iş: dar başlık, kalan süre, parça haritası (film şeridi arasında), boyut · hız · bağlantı, Duraklat / İptal.
struct LeadJob: View {
    @EnvironmentObject var app: AppModel
    @ObservedObject var c = DownloadCoordinator.shared
    let j: JobRecord
    @State private var details = false

    var connections: String? {
        guard let r = j.message.range(of: #"(\d+) bağlantı"#, options: .regularExpression) else { return nil }
        return String(j.message[r]).replacingOccurrences(of: " bağlantı", with: " bağ.")
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack(alignment: .firstTextBaseline) {
                Text(j.title).font(VF.display(24)).foregroundStyle(VF.ink).lineLimit(2)
                Spacer()
                if let r = j.remainingSeconds { Text(Clock.format(r)).font(VF.mono(12)).foregroundStyle(VF.ink2) }
            }
            FilmStrip {
                CellMap(fraction: j.fraction ?? 0, active: j.state == .Downloading).padding(.horizontal, 20)
            }
            .padding(.horizontal, -20)
            HStack(spacing: 16) {
                if j.downloadedBytes > 0 { Text(Format.bytes(j.downloadedBytes) + (j.totalBytes.map { " / " + Format.bytes($0) } ?? "")) }
                if j.speedBps > 0 && j.state == .Downloading { Text("\(Format.bytes(j.speedBps))/sn").foregroundStyle(VF.amber) }
                if let cn = connections { Text(cn) }
            }
            .font(VF.mono(12)).foregroundStyle(VF.ink2)
            Text(j.message.ifBlank(j.statusText)).font(VF.body(12)).foregroundStyle(j.statusColor).lineLimit(2)
            if let e = j.error { Text(e).font(VF.body(12)).foregroundStyle(VF.red) }
            HStack(spacing: 8) {
                if j.isActive {
                    Button { c.pause(j.id) } label: { Label("Duraklat", systemImage: "pause.fill").frame(maxWidth: .infinity) }.buttonStyle(SecondaryButtonStyle())
                } else if j.state == .Paused || j.state == .Failed {
                    Button { c.resume(j.id) } label: { Label(j.state == .Failed ? "Yeniden dene" : "Sürdür", systemImage: "play.fill").frame(maxWidth: .infinity) }.buttonStyle(SecondaryButtonStyle())
                }
                Button { c.cancel(j.id) } label: { Text("İptal").frame(maxWidth: .infinity) }.buttonStyle(SecondaryButtonStyle())
                Button { details = true } label: { Image(systemName: "info.circle") }.buttonStyle(SecondaryButtonStyle()).accessibilityLabel("Ayrıntılar")
            }
        }
        .sheet(isPresented: $details) { JobDetailsSheet(j: j, stats: c.stats[j.id]).preferredColorScheme(.dark) }
    }
}

/// İndirme ayrıntıları: bağlantı/hata sayıları ve son olaylar; sorun bildirmek için kopyalanabilir.
struct JobDetailsSheet: View {
    let j: JobRecord
    let stats: JobStats?
    @Environment(\.dismiss) var dismiss
    var text: String {
        var lines = [j.title, j.qualityLabel, "Durum: \(j.statusText) · \(j.message)"]
        if let e = j.error { lines.append("Hata: \(e)") }
        if let s = stats { lines.append(s.summary()); lines += s.events.get }
        else { lines.append("Bu oturumda ayrıntı yok (uygulama yeniden açıldıysa iş yeniden başlayınca dolar).") }
        return lines.joined(separator: "\n")
    }
    var body: some View {
        NavigationStack {
            ScrollView {
                Text(text).font(VF.mono(11)).foregroundStyle(VF.ink2).textSelection(.enabled)
                    .frame(maxWidth: .infinity, alignment: .leading).padding(16)
            }
            .background(VF.bg)
            .navigationTitle("Ayrıntılar").navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Kapat") { dismiss() } }
                ToolbarItem(placement: .primaryAction) { Button("Kopyala") { UIPasteboard.general.string = text } }
            }
        }
    }
}

struct JobRow: View {
    @EnvironmentObject var app: AppModel
    @ObservedObject var c = DownloadCoordinator.shared
    let j: JobRecord

    var body: some View {
        HStack(spacing: 12) {
            VStack(alignment: .leading, spacing: 3) {
                Text(j.title).font(VF.body(15)).foregroundStyle(VF.ink).lineLimit(2)
                Text(j.statusText).font(VF.mono(11)).foregroundStyle(j.statusColor).lineLimit(1)
                if let e = j.error, j.state == .Failed { Text(e).font(VF.body(12)).foregroundStyle(VF.ink3).lineLimit(2) }
                if j.state == .Done, let loc = j.savedLocation { Text(loc).font(VF.mono(10)).foregroundStyle(VF.ink3).lineLimit(1) }
                if let nb = j.notBeforeMs, j.state == .Queued, nb > wallMs() {
                    Text("Başlama: " + Date(timeIntervalSince1970: Double(nb) / 1000).formatted(date: .omitted, time: .shortened)).font(VF.mono(10)).foregroundStyle(VF.ink3)
                }
            }
            Spacer()
            Text(Format.bytes(j.totalBytes ?? (j.downloadedBytes > 0 ? j.downloadedBytes : nil))).font(VF.mono(11)).foregroundStyle(VF.ink3)
            if j.state == .Failed || j.state == .Paused {
                Button { c.resume(j.id) } label: { Image(systemName: "arrow.clockwise").foregroundStyle(VF.ink2).frame(width: 36, height: 36) }
                    .buttonStyle(.plain).accessibilityLabel(j.state == .Failed ? "Yeniden dene" : "Sürdür")
            } else if j.state == .Done {
                Image(systemName: "play.fill").foregroundStyle(VF.red).frame(width: 36, height: 36)
            }
        }
        .frame(minHeight: 56)
        .contentShape(Rectangle())
        .swipeActions(edge: .trailing) {
            if j.isActive || j.state == .Paused { Button(role: .destructive) { c.cancel(j.id) } label: { Label("İptal", systemImage: "xmark") } }
            else { Button(role: .destructive) { c.remove(j.id) } label: { Label("Kaldır", systemImage: "trash") } }
        }
        .swipeActions(edge: .leading) {
            if j.isActive { Button { c.pause(j.id) } label: { Label("Duraklat", systemImage: "pause") }.tint(VF.amber) }
            if j.state == .Paused || j.state == .Failed { Button { c.resume(j.id) } label: { Label(j.state == .Failed ? "Yeniden dene" : "Sürdür", systemImage: "play") }.tint(VF.redFill) }
        }
        .contextMenu {
            Button { c.move(j.id, -1) } label: { Label("Yukarı taşı", systemImage: "arrow.up") }
            Button { c.move(j.id, 1) } label: { Label("Aşağı taşı", systemImage: "arrow.down") }
            if j.state == .Done { Button { play() } label: { Label("Oynat", systemImage: "play.rectangle") } }
        }
        .onTapGesture { if j.state == .Done { play() } }
    }

    private func play() {
        guard let p = j.savedPath else { return }
        if let it = app.library.first(where: { $0.relative == p }) { app.playing = it } else { app.refreshLibrary() }
    }
}
