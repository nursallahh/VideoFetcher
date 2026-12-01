import SwiftUI
import VideoFetcherCore

/// "Sıra" sekmesi (Android `DownloadsScreen`): duraklat, sürdür, yeniden dene, iptal, sıralama, toplam hız.
struct QueueView: View {
    @EnvironmentObject var app: AppModel
    @ObservedObject var c = DownloadCoordinator.shared
    @ObservedObject var net = NetworkMonitor.shared
    @ObservedObject var settings = SettingsStore.shared

    var totalSpeed: Int64 { c.jobs.filter { $0.state == .Downloading }.reduce(0) { $0 + $1.speedBps } }

    var body: some View {
        NavigationStack {
            List {
                Section {
                    HStack {
                        Label(net.connected ? (net.unmetered ? "Wi-Fi" : "Mobil veri") : "Bağlantı yok", systemImage: net.connected ? (net.unmetered ? "wifi" : "antenna.radiowaves.left.and.right") : "wifi.slash")
                        Spacer()
                        if totalSpeed > 0 { Text("\(Format.bytes(totalSpeed))/sn").monospacedDigit().foregroundStyle(.green) }
                    }
                    Toggle("Yalnızca Wi-Fi", isOn: Binding(get: { settings.value.wifiOnly }, set: { v in settings.update { $0.wifiOnly = v }; c.kick() }))
                }
                let active = c.jobs.filter { $0.state != .Done }
                let done = c.jobs.filter { $0.state == .Done }
                if c.jobs.isEmpty {
                    Section { Text("Sıra boş. Bul sekmesinde bir video bulup İndir'e dokunun.").foregroundStyle(.secondary) }
                }
                if !active.isEmpty {
                    Section("İndirilenler") { ForEach(active) { j in JobRow(j: j) } }
                }
                if !done.isEmpty {
                    Section("Bitenler") { ForEach(Array(done.reversed())) { j in JobRow(j: j) } }
                }
            }
            .navigationTitle("Sıra")
            .toolbar {
                ToolbarItemGroup(placement: .primaryAction) {
                    Menu {
                        Button { c.pauseAll() } label: { Label("Tümünü duraklat", systemImage: "pause") }
                        Button { c.resumeAll() } label: { Label("Tümünü sürdür", systemImage: "play") }
                        Button(role: .destructive) { c.clearFinished() } label: { Label("Bitenleri temizle", systemImage: "trash") }
                    } label: { Image(systemName: "ellipsis.circle") }
                }
            }
        }
    }
}

struct JobRow: View {
    @EnvironmentObject var app: AppModel
    @ObservedObject var c = DownloadCoordinator.shared
    let j: JobRecord

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack(alignment: .top) {
                VStack(alignment: .leading, spacing: 2) {
                    Text(j.title).font(.subheadline.bold()).lineLimit(2)
                    Text(j.qualityLabel).font(.caption).foregroundStyle(.secondary)
                }
                Spacer()
                stateIcon
            }
            if j.isActive || j.state == .Paused {
                if let f = j.fraction { ProgressView(value: f) } else if JobRecord.RUNNING.contains(j.state) { ProgressView().progressViewStyle(.linear) }
                HStack {
                    Text(j.message).font(.caption).foregroundStyle(.secondary).lineLimit(1)
                    Spacer()
                    Text(j.progressText).font(.caption.monospacedDigit()).foregroundStyle(.secondary)
                }
            }
            if let e = j.error { Text(e).font(.caption).foregroundStyle(.red) }
            if j.state == .Done {
                if let loc = j.savedLocation { Text(loc).font(.caption).foregroundStyle(.secondary) }
                ForEach(j.warnings, id: \.self) { w in Text(w).font(.caption).foregroundStyle(.secondary) }
            }
            if let nb = j.notBeforeMs, j.state == .Queued, nb > wallMs() {
                Label("Başlama: " + Date(timeIntervalSince1970: Double(nb) / 1000).formatted(date: .omitted, time: .shortened), systemImage: "clock").font(.caption)
            }
        }
        .padding(.vertical, 4)
        .swipeActions(edge: .trailing) {
            if j.isActive || j.state == .Paused { Button(role: .destructive) { c.cancel(j.id) } label: { Label("İptal", systemImage: "xmark") } }
            else { Button(role: .destructive) { c.remove(j.id) } label: { Label("Kaldır", systemImage: "trash") } }
        }
        .swipeActions(edge: .leading) {
            if j.isActive { Button { c.pause(j.id) } label: { Label("Duraklat", systemImage: "pause") }.tint(.orange) }
            if j.state == .Paused || j.state == .Failed { Button { c.resume(j.id) } label: { Label(j.state == .Failed ? "Yeniden dene" : "Sürdür", systemImage: "play") }.tint(.green) }
        }
        .contextMenu {
            Button { c.move(j.id, -1) } label: { Label("Yukarı taşı", systemImage: "arrow.up") }
            Button { c.move(j.id, 1) } label: { Label("Aşağı taşı", systemImage: "arrow.down") }
            if j.state == .Done, let p = j.savedPath {
                Button { if let it = app.library.first(where: { $0.relative == p }) { app.playing = it } else { app.refreshLibrary() } } label: { Label("Oynat", systemImage: "play.rectangle") }
            }
        }
        .onTapGesture {
            if j.state == .Done, let p = j.savedPath, let it = app.library.first(where: { $0.relative == p }) { app.playing = it }
        }
    }

    @ViewBuilder var stateIcon: some View {
        switch j.state {
        case .Done: Image(systemName: "checkmark.circle.fill").foregroundStyle(.green)
        case .Failed: Button { c.resume(j.id) } label: { Image(systemName: "arrow.clockwise.circle.fill").foregroundStyle(.red) }.buttonStyle(.plain)
        case .Paused: Button { c.resume(j.id) } label: { Image(systemName: "play.circle.fill") }.buttonStyle(.plain)
        case .Cancelled: Image(systemName: "xmark.circle").foregroundStyle(.secondary)
        case .Queued: Image(systemName: "clock").foregroundStyle(.secondary)
        default: Button { c.pause(j.id) } label: { Image(systemName: "pause.circle.fill") }.buttonStyle(.plain)
        }
    }
}
