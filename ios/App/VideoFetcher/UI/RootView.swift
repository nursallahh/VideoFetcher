import SwiftUI
import VideoFetcherCore

struct RootView: View {
    @EnvironmentObject var app: AppModel
    @ObservedObject var coordinator = DownloadCoordinator.shared

    var activeCount: Int { coordinator.jobs.countWhere { $0.isActive } }

    var body: some View {
        TabView(selection: $app.tab) {
            FindView().tabItem { Label("Bul", systemImage: "magnifyingglass") }.tag(AppTab.find)
            QueueView().tabItem { Label("Sıra", systemImage: "arrow.down.circle") }.tag(AppTab.queue)
                .badge(activeCount)
            FilesView().tabItem { Label("Dosyalarım", systemImage: "folder") }.tag(AppTab.files)
            VaultView().tabItem { Label("Kasa", systemImage: "lock.shield") }.tag(AppTab.vault)
            SettingsView().tabItem { Label("Ayarlar", systemImage: "gearshape") }.tag(AppTab.settings)
        }
        .overlay(alignment: .bottom) { MessageBar() }
        .overlay(alignment: .top) { TopBanners() }
        // Görünmez tarayıcı (toplu bölüm / bağlantı tazeleme): pencere hiyerarşisinde olmalı ki betikler çalışsın.
        .background(WebViewHost(controller: app.hidden).frame(width: 2, height: 2).opacity(0.01).allowsHitTesting(false))
        .fullScreenCover(item: $app.playing) { item in PlayerView(item: item).environmentObject(app) }
    }
}

/// Kısa bilgi mesajı (Android Snackbar).
struct MessageBar: View {
    @EnvironmentObject var app: AppModel
    var body: some View {
        if let m = app.message {
            Text(m).font(.callout).foregroundStyle(.white).padding(.horizontal, 16).padding(.vertical, 10)
                .background(.black.opacity(0.82), in: RoundedRectangle(cornerRadius: 12)).padding(.bottom, 64).padding(.horizontal, 16)
                .onTapGesture { app.message = nil }
                .task(id: m) { try? await Task.sleep(nanoseconds: 3_500_000_000); if app.message == m { app.message = nil } }
                .transition(.move(edge: .bottom).combined(with: .opacity))
        }
    }
}

/// Üst bilgi çubukları: panoda bağlantı, sonraki bölüm sorusu, toplu indirme ilerlemesi.
struct TopBanners: View {
    @EnvironmentObject var app: AppModel
    var body: some View {
        VStack(spacing: 8) {
            if let c = app.clip {
                Banner(icon: "doc.on.clipboard", text: c.label ?? "Panoda bağlantı") {
                    Button("Aç") { app.useClip(download: false) }
                    Button("Kapat") { app.clip = nil }
                }
            }
            if let p = app.nextPrompt {
                Banner(icon: "forward.end", text: "\(p.finishedTitle) bitti. Sonraki bölüm indirilsin mi?") {
                    Button("İndir") { app.acceptNextPrompt() }
                    Button("Hayır") { app.nextPrompt = nil }
                }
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
            Image(systemName: icon).foregroundStyle(.tint)
            Text(text).font(.subheadline).lineLimit(2)
            Spacer(minLength: 4)
            HStack(spacing: 10) { actions() }.font(.subheadline.bold())
        }
        .padding(12).background(.regularMaterial, in: RoundedRectangle(cornerRadius: 14)).shadow(radius: 4, y: 2)
    }
}

extension View {
    func card() -> some View { padding(12).background(Color(.secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 14)) }
}
