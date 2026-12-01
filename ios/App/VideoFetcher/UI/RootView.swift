import SwiftUI
import VideoFetcherCore

/// Dört bölüm: Tarayıcı · Kurgu (indirmeler) · Raf (kütüphane) · Ayarlar. Bölümler canlı tutulur (tarayıcı sayfası,
/// kaydırma konumları sekme değişince kaybolmaz); alt gezinme tasarımdaki gibi üstte kırmızı çizgiyle seçili bölümü gösterir.
struct RootView: View {
    @EnvironmentObject var app: AppModel
    @ObservedObject var coordinator = DownloadCoordinator.shared

    var section: AppTab { app.tab == .vault ? .settings : app.tab }

    var body: some View {
        VStack(spacing: 0) {
            ZStack {
                page(.find) { BrowserScreen() }
                page(.queue) { CutScreen() }
                page(.files) { ShelfScreen() }
                page(.settings) { SettingsView() }
            }
            NavBar(section: section, activeCount: coordinator.jobs.countWhere { JobRecord.RUNNING.contains($0.state) }) { app.tab = $0 }
        }
        .background(VF.bg.ignoresSafeArea())
        .overlay(alignment: .bottom) { MessageBar().padding(.bottom, 72) }
        .overlay(alignment: .top) { TopBanners() }
        // Görünmez tarayıcı (toplu bölüm / bağlantı tazeleme): pencere hiyerarşisinde olmalı ki betikler çalışsın.
        .background(WebViewHost(controller: app.hidden).frame(width: 2, height: 2).opacity(0.01).allowsHitTesting(false))
        .background(WebViewHost(controller: app.prober).frame(width: 2, height: 2).opacity(0.01).allowsHitTesting(false))
        .fullScreenCover(item: $app.playing) { item in PlayerView(item: item).environmentObject(app) }
        .preferredColorScheme(.dark)
        .tint(VF.red)
    }

    @ViewBuilder private func page<V: View>(_ t: AppTab, @ViewBuilder _ v: () -> V) -> some View {
        v().opacity(section == t ? 1 : 0).allowsHitTesting(section == t).accessibilityHidden(section != t)
    }
}

struct NavBar: View {
    let section: AppTab
    let activeCount: Int
    let select: (AppTab) -> Void
    struct Item: Identifiable { let tab: AppTab; let label: String; let icon: String; var id: String { label } }
    private let items: [Item] = [
        Item(tab: .find, label: "Tarayıcı", icon: "globe"), Item(tab: .queue, label: "Kurgu", icon: "arrow.down.to.line"),
        Item(tab: .files, label: "Raf", icon: "folder"), Item(tab: .settings, label: "Ayarlar", icon: "slider.horizontal.3"),
    ]
    var body: some View {
        HStack(spacing: 0) {
            ForEach(items) { it in
                let t = it.tab, label = it.label, icon = it.icon
                Button { select(t) } label: {
                    VStack(spacing: 4) {
                        ZStack(alignment: .topTrailing) {
                            Image(systemName: icon).font(.system(size: 19))
                            if t == .queue && activeCount > 0 {
                                Text("\(activeCount)").font(VF.mono(9)).foregroundStyle(VF.bg)
                                    .padding(.horizontal, 4).background(VF.amber, in: Capsule()).offset(x: 10, y: -6)
                            }
                        }
                        Text(label).font(VF.body(11))
                    }
                    .frame(maxWidth: .infinity, minHeight: 56)
                    .foregroundStyle(section == t ? VF.ink : VF.ink3)
                    .overlay(alignment: .top) { if section == t { Rectangle().fill(VF.red).frame(height: 2) } }
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .accessibilityAddTraits(section == t ? .isSelected : [])
            }
        }
        .background(VF.bg)
        .overlay(alignment: .top) { Rectangle().fill(VF.hairline).frame(height: 1) }
    }
}

/// Kısa bilgi mesajı.
struct MessageBar: View {
    @EnvironmentObject var app: AppModel
    var body: some View {
        if let m = app.message {
            Text(m).font(VF.body(14)).foregroundStyle(VF.ink).padding(.horizontal, 16).padding(.vertical, 12)
                .background(VF.raised, in: RoundedRectangle(cornerRadius: 6))
                .overlay(RoundedRectangle(cornerRadius: 6).strokeBorder(VF.hairline))
                .padding(.horizontal, 16)
                .onTapGesture { app.message = nil }
                .task(id: m) { try? await Task.sleep(nanoseconds: 3_500_000_000); if app.message == m { app.message = nil } }
                .transition(.move(edge: .bottom).combined(with: .opacity))
        }
    }
}

/// Üst bilgi çubukları: panoda bağlantı, sonraki bölüm sorusu, toplu indirme ilerlemesi.
struct TopBanners: View {
    @EnvironmentObject var app: AppModel
    @ObservedObject var location = LibraryLocation.shared
    @State private var reauthHidden = false
    var body: some View {
        VStack(spacing: 8) {
            // Öneri ve uyarılar kendiliğinden kaybolur (süre dolunca yanıt "hayır" sayılır).
            if location.needsReauthorization && app.tab != .settings && !reauthHidden {
                Banner(icon: "folder.badge.questionmark", text: "Kayıt klasörüne yeniden izin verin; dosyalarınız orada duruyor.") {
                    Button("Ayarlar") { app.tab = .settings }
                }
                .task { try? await Task.sleep(nanoseconds: 10_000_000_000); withAnimation { reauthHidden = true } }
            }
            if let r = app.readyToPlay {
                Banner(icon: "play.fill", text: "Hazır: \(r.name)") {
                    Button("Oynat") { app.readyToPlay = nil; app.playing = r }
                    Button("Kapat") { app.readyToPlay = nil }
                }
                .task(id: r.id) { try? await Task.sleep(nanoseconds: 15_000_000_000); if app.readyToPlay?.id == r.id { withAnimation { app.readyToPlay = nil } } }
            }
            if let c = app.clip {
                Banner(icon: "doc.on.clipboard", text: c.label ?? "Panoda bağlantı") {
                    Button("Aç") { app.useClip(download: false) }
                    Button("Kapat") { app.clip = nil }
                }
                .task(id: c.url) { try? await Task.sleep(nanoseconds: 8_000_000_000); if app.clip?.url == c.url { withAnimation { app.clip = nil } } }
            }
            if let p = app.nextPrompt {
                Banner(icon: "forward.end", text: "\(p.finishedTitle) bitti. Sonraki bölüm indirilsin mi?") {
                    Button("İndir") { app.acceptNextPrompt() }
                    Button("Hayır") { app.nextPrompt = nil }
                }
                .task(id: p.finishedTitle) { try? await Task.sleep(nanoseconds: 12_000_000_000); if app.nextPrompt?.finishedTitle == p.finishedTitle { withAnimation { app.nextPrompt = nil } } }
            }
            if let b = app.batch {
                Banner(icon: "square.stack.3d.down.right", text: "Bölümler aranıyor \(b.done + 1)/\(b.total): \(b.current?.title ?? "")") {
                    Button("Durdur") { app.cancelBatch() }
                }
            }
        }.padding(.horizontal).padding(.top, 4)
    }
}

struct Banner<Actions: View>: View {
    let icon: String
    let text: String
    @ViewBuilder var actions: () -> Actions
    var body: some View {
        HStack(spacing: 10) {
            Image(systemName: icon).foregroundStyle(VF.red)
            Text(text).font(VF.body(14)).foregroundStyle(VF.ink).lineLimit(2)
            Spacer(minLength: 4)
            HStack(spacing: 12) { actions() }.font(VF.body(14, .semibold)).foregroundStyle(VF.red)
        }
        .padding(12).background(VF.raised, in: RoundedRectangle(cornerRadius: 6))
        .overlay(RoundedRectangle(cornerRadius: 6).strokeBorder(VF.hairline))
    }
}
