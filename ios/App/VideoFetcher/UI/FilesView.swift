import SwiftUI
import VideoFetcherCore

/// "Dosyalarım" (Android `FilesScreen`): küçük resim ve süre, oynat, paylaş, sil, küçült, altyazı ekle,
/// giriş/jenerik taraması, depolama temizliği, kasaya taşı.
struct FilesView: View {
    @EnvironmentObject var app: AppModel
    @ObservedObject var vault = Vault.shared
    @State private var share: URL? = nil
    @State private var confirmDelete: LibraryItem? = nil
    @State private var cleanup = false
    @State private var filter = ""

    var items: [LibraryItem] { filter.isBlank ? app.library : app.library.filter { $0.name.localizedCaseInsensitiveContains(filter) } }

    var body: some View {
        NavigationStack {
            List {
                if let s = app.shrinking {
                    Section { HStack { ProgressView(value: s.progress); Button("Durdur") { app.cancelShrink() } }; Text("Küçültülüyor: \(s.name)").font(.caption) }
                }
                if let n = app.subAdding { Section { Label("Altyazı aranıyor: \(n)", systemImage: "captions.bubble") } }
                if let s = app.introScan { Section { Label("Giriş/jenerik taranıyor \(s)", systemImage: "forward.end") } }
                if app.library.isEmpty {
                    Section { Text("Henüz indirilen dosya yok. İndirilenler Dosyalar uygulamasında da görünür: iPhone'umda › VideoFetcher.").foregroundStyle(.secondary) }
                }
                ForEach(items) { it in FileRow(item: it, intro: app.introLabels[it.id])
                    .contentShape(Rectangle())
                    .onTapGesture { app.playing = it }
                    .swipeActions { Button(role: .destructive) { confirmDelete = it } label: { Label("Sil", systemImage: "trash") } }
                    .contextMenu { menu(it) }
                }
            }
            .searchable(text: $filter, prompt: "Dosyalarda ara")
            .refreshable { app.refreshLibrary() }
            .navigationTitle("Dosyalarım")
            .toolbar {
                ToolbarItem(placement: .primaryAction) {
                    Menu {
                        Button { app.scanIntros() } label: { Label("Girişleri ve jenerikleri bul", systemImage: "forward.end") }
                        Button { cleanup = true } label: { Label("Depolama temizliği", systemImage: "sparkles") }
                        Button { app.refreshLibrary() } label: { Label("Yenile", systemImage: "arrow.clockwise") }
                    } label: { Image(systemName: "ellipsis.circle") }
                }
            }
            .sheet(item: $share) { u in ShareSheet(items: [u]) }
            .sheet(isPresented: $cleanup) { CleanupSheet() }
            .confirmationDialog("Silinsin mi?", isPresented: Binding(get: { confirmDelete != nil }, set: { if !$0 { confirmDelete = nil } }), presenting: confirmDelete) { it in
                Button("\(it.name) silinsin", role: .destructive) { app.delete([it]) }
            }
            .onAppear { app.refreshLibrary() }
        }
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
