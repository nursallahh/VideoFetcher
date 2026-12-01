import SwiftUI
import UniformTypeIdentifiers
import VideoFetcherCore

/// Şifreli kasa ekranı.
struct VaultView: View {
    @EnvironmentObject var app: AppModel
    @ObservedObject var vault = Vault.shared
    @State private var busy = false

    var body: some View {
        NavigationStack {
            Group {
                if !vault.unlocked {
                    VStack(spacing: 16) {
                        Image(systemName: "lock.shield").font(.system(size: 56)).foregroundStyle(.tint)
                        Text("Şifreli kasa").font(.title2.bold())
                        Text("Dosyalar AES-256 ile şifrelenir; anahtar yalnızca bu cihazda, Face ID / parola ile açılır. Uygulama arka plana geçince kasa kilitlenir.")
                            .multilineTextAlignment(.center).foregroundStyle(.secondary).padding(.horizontal)
                        Button { Task { if let e = await vault.unlock() { app.message = e } } } label: { Label("Kilidi aç", systemImage: "faceid") }.buttonStyle(.borderedProminent)
                    }.frame(maxWidth: .infinity, maxHeight: .infinity)
                } else {
                    List {
                        if vault.items.isEmpty { Text("Kasa boş. Dosyalarım'da bir dosyaya basılı tutup \"Kasaya taşı\"yı seçin.").foregroundStyle(.secondary) }
                        ForEach(vault.items) { it in
                            HStack {
                                Image(systemName: "lock.doc").foregroundStyle(.tint)
                                VStack(alignment: .leading) { Text(it.name).lineLimit(1); Text(Format.bytes(it.size)).font(.caption).foregroundStyle(.secondary) }
                            }
                            .contentShape(Rectangle())
                            .onTapGesture { open(it) }
                            .swipeActions { Button(role: .destructive) { vault.delete(it) } label: { Label("Sil", systemImage: "trash") } }
                            .contextMenu {
                                Button { open(it) } label: { Label("Aç", systemImage: "play") }
                                Button { Task { if let u = try? await vault.export(it) { app.message = "Kasadan çıkarıldı: \(u.lastPathComponent)"; app.refreshLibrary() } } } label: { Label("Kasadan çıkar", systemImage: "lock.open") }
                                Button(role: .destructive) { vault.delete(it) } label: { Label("Sil", systemImage: "trash") }
                            }
                        }
                    }
                    .toolbar { ToolbarItem(placement: .primaryAction) { Button { vault.lock() } label: { Label("Kilitle", systemImage: "lock") } } }
                    .overlay { if busy { ProgressView("Açılıyor…").padding().background(.regularMaterial, in: RoundedRectangle(cornerRadius: 12)) } }
                }
            }
            .background(VF.bg)
            .scrollContentBackground(.hidden)
            .navigationTitle("Kasa")
        }
    }

    private func open(_ it: VaultItem) {
        busy = true
        Task {
            defer { busy = false }
            guard let u = try? await vault.open(it) else { app.message = "Açılamadı"; return }
            app.playing = LibraryItem(url: u, name: it.name, size: it.size, modified: Date(), isAudio: LibraryStore.audioExt.contains(u.pathExtension.lowercased()))
        }
    }
}

/// Ayarlar: E düzeninde büyük başlık ve konu satırları; her konu kendi sayfasında (iç içe menü yok).
struct SettingsView: View {
    @ObservedObject var s = SettingsStore.shared
    @EnvironmentObject var app: AppModel
    @ObservedObject var location = LibraryLocation.shared
    @ObservedObject var subStyle = SubtitleStyleStore.shared
    @State private var showVault = false

    var body: some View {
        NavigationStack {
            List {
                Section {
                    ScreenTitle(text: "Ayarlar") { EmptyView() }
                        .listRowBackground(VF.bg).listRowSeparator(.hidden)
                        .listRowInsets(EdgeInsets(top: 12, leading: 20, bottom: 8, trailing: 20))
                }
                Section {
                    link("arrow.down.to.line", "İndirme", (s.value.audioPreference == "tr" ? "Türkçe önce" : s.value.audioPreference == "orig" ? "Orijinal önce" : "Dil fark etmez") + (s.value.wifiOnly ? " · Yalnızca Wi-Fi" : "")) { SettingsDownloadPage() }
                    link("4k.tv", "Kalite", s.value.preset.label) { SettingsQualityPage() }
                    link("folder", "Kayıt ve dosyalar", location.displayName.map { "\($0) › VideoFetcher" } ?? "Uygulama içi") { SettingsFilesPage() }
                }
                .listRowBackground(VF.surface)
                Section {
                    link("captions.bubble", "Altyazı", s.value.saveSubtitles ? SubtitleLang.langName(s.value.preferredSubtitleLanguage) : "Kapalı") { SettingsSubtitlePage() }
                    link("textformat.size", "Altyazı görünümü", "\(Int(subStyle.value.size)) pt · arka plan %\(Int(subStyle.value.bgOpacity * 100))") { SubtitleStylePage() }
                    link("play.rectangle", "Oynatıcı", s.value.autoSkipIntro ? "Girişi otomatik atla" : "Girişi sor") { SettingsPlayerPage() }
                }
                .listRowBackground(VF.surface)
                Section {
                    link("globe", "Tarayıcı", s.value.adBlock ? "Reklam engelleyici açık" : "Reklam engelleyici kapalı") { SettingsBrowserPage() }
                    Button { showVault = true } label: { rowLabel("lock.shield", "Şifreli kasa", nil) }
                    link("info.circle", "Hakkında", nil) { SettingsAboutPage() }
                }
                .listRowBackground(VF.surface)
            }
            .scrollContentBackground(.hidden).background(VF.bg)
            .tint(VF.red)
            .toolbar(.hidden, for: .navigationBar)
            .sheet(isPresented: $showVault) { VaultView().preferredColorScheme(.dark) }
        }
    }

    @ViewBuilder private func link<D: View>(_ icon: String, _ title: String, _ value: String?, @ViewBuilder _ dest: @escaping () -> D) -> some View {
        NavigationLink { dest().environmentObject(app) } label: { rowLabel(icon, title, value) }
    }

    @ViewBuilder private func rowLabel(_ icon: String, _ title: String, _ value: String?) -> some View {
        HStack(spacing: 12) {
            Image(systemName: icon).foregroundStyle(VF.red).frame(width: 24)
            Text(title).font(VF.body(16)).foregroundStyle(VF.ink)
            Spacer()
            if let value { Text(value).font(VF.body(13)).foregroundStyle(VF.ink3).lineLimit(1) }
        }
        .frame(minHeight: 44)
    }
}

/// Ayar sayfalarının ortak kalıbı.
struct SettingsPage<Content: View>: View {
    let title: String
    @ViewBuilder var content: () -> Content
    var body: some View {
        Form { content() }
            .scrollContentBackground(.hidden).background(VF.bg)
            .tint(VF.red)
            .navigationTitle(title).navigationBarTitleDisplayMode(.inline)
            .toolbar(.visible, for: .navigationBar)
    }
}

extension SettingsStore {
    func bind<T>(_ kp: WritableKeyPath<AppSettings, T>) -> Binding<T> {
        Binding(get: { self.value[keyPath: kp] }, set: { v in self.update { $0[keyPath: kp] = v } })
    }
}

struct SettingsDownloadPage: View {
    @ObservedObject var s = SettingsStore.shared
    var body: some View {
        SettingsPage(title: "İndirme") {
            Section {
                Toggle("Yalnızca Wi-Fi'da indir", isOn: s.bind(\.wifiOnly))
                Stepper("Aynı anda \(s.value.maxConcurrent) indirme", value: s.bind(\.maxConcurrent), in: 1...3)
                Toggle("Ağ gelince otomatik yeniden dene", isOn: s.bind(\.autoRetryOnNetwork))
            } footer: { Text("İndirme tam hızda yalnızca uygulama öndeyken sürer; indirme boyunca ekran kararmaz.") }
            .listRowBackground(VF.surface)
            Section {
                Picker("Hız sınırı", selection: s.bind(\.speedLimitKBps)) {
                    Text("Sınırsız").tag(0); Text("512 KB/sn").tag(512); Text("1 MB/sn").tag(1024); Text("2 MB/sn").tag(2048); Text("5 MB/sn").tag(5120); Text("10 MB/sn").tag(10240)
                }
                Picker("Sonraki bölüm", selection: s.bind(\.nextEpisode)) { ForEach(NextEpisodeMode.allCases, id: \.self) { Text($0.label).tag($0) } }
            }
            .listRowBackground(VF.surface)
            Section {
                Picker("Ses dili önceliği", selection: s.bind(\.audioPreference)) {
                    Text("Türkçe (dublaj) önce").tag("tr"); Text("Orijinal / İngilizce önce").tag("orig"); Text("Fark etmez").tag("any")
                }
            } footer: { Text("Sitede dublaj ve altyazılı seçenekleri varsa uygulama ikisini de arka planda yoklar; yakalananlar bu sıraya göre dizilir, toplu indirmede bu dil seçilir.") }
            .listRowBackground(VF.surface)
        }
    }
}

struct SettingsQualityPage: View {
    @ObservedObject var s = SettingsStore.shared
    var body: some View {
        SettingsPage(title: "Kalite") {
            Section {
                Picker("Wi-Fi'da", selection: s.bind(\.preset)) { ForEach(QualityPreset.allCases, id: \.self) { Text($0.label).tag($0) } }
                Picker("Mobil veride", selection: s.bind(\.mobilePreset)) { ForEach(QualityPreset.allCases, id: \.self) { Text($0.label).tag($0) } }
            }
            .listRowBackground(VF.surface)
        }
    }
}

struct SettingsFilesPage: View {
    @ObservedObject var s = SettingsStore.shared
    @ObservedObject var location = LibraryLocation.shared
    @EnvironmentObject var app: AppModel
    @State private var pickFolder = false
    @State private var moveExisting = true
    var body: some View {
        SettingsPage(title: "Kayıt ve dosyalar") {
            Section {
                HStack {
                    Text("Kayıt yeri").foregroundStyle(VF.ink2)
                    Spacer()
                    Text(location.displayName.map { "\($0) › VideoFetcher" } ?? "Uygulama içi").foregroundStyle(location.displayName == nil ? VF.amber : VF.ink).lineLimit(1)
                }
                if location.needsReauthorization {
                    Text("Uygulama yeniden yüklendi: dosyalarınız seçtiğiniz klasörde duruyor. Görünmeleri için aynı klasörü bir kez daha seçin.")
                        .font(VF.body(12)).foregroundStyle(VF.amber)
                }
                Toggle("Mevcut dosyaları yeni yere taşı", isOn: $moveExisting)
                Button(location.displayName == nil ? "Uygulama dışında bir klasör seç…" : "Başka klasör seç…") { pickFolder = true }
                if location.displayName != nil { Button("Uygulama içine dön", role: .destructive) { location.reset(); app.refreshLibrary() } }
            } footer: {
                Text("iOS uygulamayı silince uygulamanın içindeki her şeyi siler. Dosyalar uygulamasında \"iPhone'umda\" altında (ya da iCloud Drive'da) bir klasör seçerseniz videolar uygulama silinse de orada kalır. Ayarlar ve geçmiş anahtar zincirine yedeklenir.")
            }
            .listRowBackground(VF.surface)
            Section("Dosya adı") {
                TextField("Dosya adı şablonu", text: s.bind(\.fileNameTemplate)).textInputAutocapitalization(.never)
                Text("Alanlar: {başlık} {kalite} {tarih} {saat} {site}").font(.caption).foregroundStyle(VF.ink3)
                Toggle("Dizileri \"Dizi/Sezon 01\" klasörlerine ayır", isOn: s.bind(\.seriesFolders))
                Toggle("Dizi/film adını internetten doğrula", isOn: s.bind(\.onlineNames))
                Toggle("Ayrıca Fotoğraflar'a kaydet", isOn: s.bind(\.saveToPhotos))
            }
            .listRowBackground(VF.surface)
        }
        .fileImporter(isPresented: $pickFolder, allowedContentTypes: [.folder]) { r in
            guard case .success(let u) = r else { return }
            if let e = location.choose(u, moveExisting: moveExisting) { app.message = e } else { app.message = "Kayıt yeri: \(u.lastPathComponent) › VideoFetcher"; app.refreshLibrary() }
        }
    }
}

struct SettingsSubtitlePage: View {
    @ObservedObject var s = SettingsStore.shared
    var body: some View {
        SettingsPage(title: "Altyazı") {
            Section {
                Toggle("Altyazı indir", isOn: s.bind(\.saveSubtitles))
                Picker("Dil", selection: s.bind(\.preferredSubtitleLanguage)) { Text("Türkçe").tag("tr"); Text("İngilizce").tag("en"); Text("Türkçe, yoksa İngilizce").tag("tr,en") }
                Toggle("Sitede yoksa internetten bul", isOn: s.bind(\.onlineSubtitles))
            }
            .listRowBackground(VF.surface)
            Section {
                TextField("SubDL anahtarı (isteğe bağlı)", text: s.bind(\.subdlKey)).textInputAutocapitalization(.never).autocorrectionDisabled()
                TextField("Wyzie Subs anahtarı (isteğe bağlı)", text: s.bind(\.wyzieKey)).textInputAutocapitalization(.never).autocorrectionDisabled()
            } header: { Text("Ek kaynaklar") } footer: { Text("Anahtarlar yalnızca bu cihazda saklanır.") }
            .listRowBackground(VF.surface)
            Section { NavigationLink("Altyazı görünümü") { SubtitleStylePage() } }.listRowBackground(VF.surface)
        }
    }
}

struct SettingsPlayerPage: View {
    @ObservedObject var s = SettingsStore.shared
    var body: some View {
        SettingsPage(title: "Oynatıcı") {
            Section {
                Toggle("İndirme bitince oynatıcıyı aç", isOn: s.bind(\.autoPlayWhenDone))
                Toggle("Girişi ve özeti sormadan atla", isOn: s.bind(\.autoSkipIntro))
                Toggle("Ses koruması (yüksek seste kıs)", isOn: s.bind(\.volumeGuard))
                Toggle("Sitelerdeki ses düzeyini hatırla", isOn: s.bind(\.rememberSiteVolume))
            }
            .listRowBackground(VF.surface)
        }
    }
}

struct SettingsBrowserPage: View {
    @ObservedObject var s = SettingsStore.shared
    var body: some View {
        SettingsPage(title: "Tarayıcı") {
            Section {
                Toggle("Reklam ve açılır pencere engelleyici", isOn: s.bind(\.adBlock))
                Toggle("Panodaki bağlantıyı öner", isOn: s.bind(\.clipboardWatch))
            } footer: { Text("Arama motoru: Brave Search.") }
            .listRowBackground(VF.surface)
        }
    }
}

struct SettingsAboutPage: View {
    var body: some View {
        SettingsPage(title: "Hakkında") {
            Section {
                LabeledContent("Sürüm", value: (Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String ?? "?") + " (iOS)")
                Link("Kaynak kodu (GitHub)", destination: URL(string: "https://github.com/nursallahh/videofetcher")!)
                Text("DRM ile korunan içerik indirilemez. Yalnızca indirme hakkınız olan içerikleri indirin.").font(.caption).foregroundStyle(VF.ink3)
            }
            .listRowBackground(VF.surface)
        }
    }
}
