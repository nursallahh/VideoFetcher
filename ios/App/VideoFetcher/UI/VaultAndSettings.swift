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

/// Ayarlar (Android `SettingsScreen`).
struct SettingsView: View {
    @ObservedObject var s = SettingsStore.shared
    @EnvironmentObject var app: AppModel
    @State private var showVault = false
    @State private var pickFolder = false
    @State private var moveExisting = true
    @ObservedObject var location = LibraryLocation.shared

    func bind<T>(_ kp: WritableKeyPath<AppSettings, T>) -> Binding<T> {
        Binding(get: { s.value[keyPath: kp] }, set: { v in s.update { $0[keyPath: kp] = v } })
    }

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    Button { showVault = true } label: {
                        HStack {
                            Label("Şifreli kasa", systemImage: "lock.shield").foregroundStyle(VF.ink)
                            Spacer()
                            Image(systemName: "chevron.right").font(.footnote).foregroundStyle(VF.ink3)
                        }
                    }
                }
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
                    Toggle("Mevcut dosyaları yeni yere taşı", isOn: $moveExisting).tint(VF.red)
                    Button(location.displayName == nil ? "Uygulama dışında bir klasör seç…" : "Başka klasör seç…") { pickFolder = true }
                    if location.displayName != nil { Button("Uygulama içine dön", role: .destructive) { location.reset(); app.refreshLibrary() } }
                } header: { Text("Dosyalar") } footer: {
                    Text("iOS uygulamayı silince uygulamanın içindeki her şeyi siler. Dosyalar uygulamasında \"iPhone'umda\" altında (ya da iCloud Drive'da) bir klasör seçerseniz videolar uygulama silinse de orada kalır. Ayarlar, yer imleri, izleme konumları ve giriş bilgileri ayrıca cihazın anahtar zincirine yedeklenir ve yeniden yüklemede geri gelir.")
                }
                Section("Kalite") {
                    Picker("Wi-Fi'da", selection: bind(\.preset)) { ForEach(QualityPreset.allCases, id: \.self) { Text($0.label).tag($0) } }
                    Picker("Mobil veride", selection: bind(\.mobilePreset)) { ForEach(QualityPreset.allCases, id: \.self) { Text($0.label).tag($0) } }
                }
                Section {
                    Toggle("Yalnızca Wi-Fi'da indir", isOn: bind(\.wifiOnly))
                    Stepper("Aynı anda \(s.value.maxConcurrent) indirme", value: bind(\.maxConcurrent), in: 1...3)
                    Picker("Hız sınırı", selection: bind(\.speedLimitKBps)) {
                        Text("Sınırsız").tag(0); Text("512 KB/sn").tag(512); Text("1 MB/sn").tag(1024); Text("2 MB/sn").tag(2048); Text("5 MB/sn").tag(5120); Text("10 MB/sn").tag(10240)
                    }
                    Toggle("Ağ gelince otomatik yeniden dene", isOn: bind(\.autoRetryOnNetwork))
                    Picker("Sonraki bölüm", selection: bind(\.nextEpisode)) { ForEach(NextEpisodeMode.allCases, id: \.self) { Text($0.label).tag($0) } }
                } header: { Text("İndirme") } footer: { Text("İndirme tam hızda yalnızca uygulama öndeyken sürer: indirme boyunca ekran kararmaz. Arka plana alınırsa iOS indirmeyi yaklaşık 30 sn içinde durdurur, uygulama açılınca kaldığı yerden devam eder.") }
                Section("Kayıt") {
                    TextField("Dosya adı şablonu", text: bind(\.fileNameTemplate)).textInputAutocapitalization(.never)
                    Text("Alanlar: {başlık} {kalite} {tarih} {saat} {site}").font(.caption).foregroundStyle(.secondary)
                    Toggle("Dizileri \"Dizi/Sezon 01\" klasörlerine ayır", isOn: bind(\.seriesFolders))
                    Toggle("Dizi/film adını internetten doğrula", isOn: bind(\.onlineNames))
                    Toggle("Ayrıca Fotoğraflar'a kaydet", isOn: bind(\.saveToPhotos))
                }
                Section {
                    Toggle("Altyazı indir", isOn: bind(\.saveSubtitles))
                    Picker("Altyazı dili", selection: bind(\.preferredSubtitleLanguage)) { Text("Türkçe").tag("tr"); Text("İngilizce").tag("en"); Text("Türkçe, yoksa İngilizce").tag("tr,en") }
                    Toggle("Sitede yoksa internetten bul", isOn: bind(\.onlineSubtitles))
                    TextField("SubDL anahtarı (isteğe bağlı)", text: bind(\.subdlKey)).textInputAutocapitalization(.never).autocorrectionDisabled()
                    TextField("Wyzie Subs anahtarı (isteğe bağlı)", text: bind(\.wyzieKey)).textInputAutocapitalization(.never).autocorrectionDisabled()
                } header: { Text("Altyazı") } footer: { Text("Anahtarlar yalnızca bu cihazda saklanır; uygulamaya gömülü anahtar yoktur.") }
                Section("Oynatıcı") {
                    Toggle("İndirme bitince oynatıcıyı aç", isOn: bind(\.autoPlayWhenDone))
                    Toggle("Girişi sormadan atla", isOn: bind(\.autoSkipIntro))
                    Toggle("Ses koruması (yüksek seste kıs)", isOn: bind(\.volumeGuard))
                    Toggle("Sitelerdeki ses düzeyini hatırla", isOn: bind(\.rememberSiteVolume))
                }
                Section("Tarayıcı") {
                    Toggle("Reklam ve açılır pencere engelleyici", isOn: bind(\.adBlock))
                    Toggle("Panodaki bağlantıyı öner", isOn: bind(\.clipboardWatch))
                }
                Section("Hakkında") {
                    LabeledContent("Sürüm", value: (Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String ?? "?") + " (iOS)")
                    Link("Kaynak kodu (GitHub)", destination: URL(string: "https://github.com/nursallahh/videofetcher")!)
                    Text("DRM ile korunan içerik indirilemez. Yalnızca indirme hakkınız olan içerikleri indirin.").font(.caption).foregroundStyle(.secondary)
                }
            }
            .vfListStyle()
            .tint(VF.red)
            .navigationTitle("Ayarlar")
            .sheet(isPresented: $showVault) { VaultView().preferredColorScheme(.dark) }
            .fileImporter(isPresented: $pickFolder, allowedContentTypes: [.folder]) { r in
                guard case .success(let u) = r else { return }
                if let e = location.choose(u, moveExisting: moveExisting) { app.message = e } else { app.message = "Kayıt yeri: \(u.lastPathComponent) › VideoFetcher"; app.refreshLibrary() }
            }
        }
    }
}
