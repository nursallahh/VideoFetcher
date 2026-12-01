import SwiftUI
import VideoFetcherCore

/// "E · Film şeridi" tasarım dili: sıcak siyah zemin, iki vurgu (perde kırmızısı: asıl eylem ve seçim;
/// lamba amberi: hareket halindeki her şey), dar başlıklar, sayılar eş aralıklı. İmza: film delikleri.
enum VF {
    static let bg = Color(hex: 0x120F0E)
    static let strip = Color(hex: 0x0B0908)
    static let surface = Color(hex: 0x1D1816)
    static let raised = Color(hex: 0x28211E)
    static let sprocket = Color(hex: 0x2E2622)
    static let ink = Color(hex: 0xF2E9E4)
    static let ink2 = Color(hex: 0xB0A49C)
    static let ink3 = Color(hex: 0x8D8079)
    static let red = Color(hex: 0xE0453A)
    static let redFill = Color(hex: 0xC7352B)
    static let amber = Color(hex: 0xE8A33D)
    static let doneCell = Color(hex: 0x6E5F57)
    static let hairline = Color(hex: 0xF2E9E4).opacity(0.08)

    /// Dar başlık yazısı (tasarımdaki Archivo %72 genişlik karşılığı: sistem yazısının dar biçimi).
    static func display(_ size: CGFloat) -> Font { .system(size: size, weight: .semibold).width(.condensed) }
    static func mono(_ size: CGFloat) -> Font { .system(size: size, design: .monospaced) }
    static func body(_ size: CGFloat = 14, _ weight: Font.Weight = .regular) -> Font { .system(size: size, weight: weight) }
}

extension Color {
    init(hex: UInt32) {
        self.init(red: Double((hex >> 16) & 0xFF) / 255, green: Double((hex >> 8) & 0xFF) / 255, blue: Double(hex & 0xFF) / 255)
    }
}

/// Film deliği sırası (yatay): şeridin üstünde ve altında.
struct Sprockets: View {
    var body: some View {
        GeometryReader { g in
            let n = max(1, Int(g.size.width / 16))
            HStack(spacing: 8) {
                ForEach(0..<n, id: \.self) { _ in RoundedRectangle(cornerRadius: 1).fill(VF.sprocket).frame(width: 8, height: 5) }
            }
        }
        .frame(height: 5).padding(.horizontal, 6).accessibilityHidden(true)
    }
}

/// İçeriği delikli film şeridi arasına alır.
struct FilmStrip<Content: View>: View {
    var vertical: CGFloat = 6
    @ViewBuilder var content: () -> Content
    var body: some View {
        VStack(spacing: 6) { Sprockets(); content(); Sprockets() }
            .padding(.vertical, vertical)
            .background(VF.strip)
    }
}

/// Birincil eylem: perde kırmızısı dolgu.
struct PrimaryButtonStyle: ButtonStyle {
    var height: CGFloat = 44
    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .font(VF.body(15, .medium)).foregroundStyle(.white)
            .frame(maxWidth: .infinity, minHeight: height)
            .padding(.horizontal, 14)
            .background(VF.redFill.opacity(configuration.isPressed ? 0.8 : 1), in: RoundedRectangle(cornerRadius: 6))
    }
}

/// İkincil eylem: yükseltilmiş yüzey.
struct SecondaryButtonStyle: ButtonStyle {
    var height: CGFloat = 44
    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .font(VF.body(14)).foregroundStyle(VF.ink)
            .frame(minHeight: height).padding(.horizontal, 12)
            .background(VF.raised.opacity(configuration.isPressed ? 0.7 : 1), in: RoundedRectangle(cornerRadius: 6))
    }
}

/// Simgeli kare düğme (44 pt dokunma alanı).
struct IconButton: View {
    let system: String
    let label: String
    var size: CGFloat = 44
    var filled = false
    let action: () -> Void
    var body: some View {
        Button(action: action) {
            Image(systemName: system).font(.system(size: 17, weight: .regular))
                .frame(width: size, height: size)
                .foregroundStyle(VF.ink2)
                .background(filled ? VF.raised : .clear, in: RoundedRectangle(cornerRadius: 6))
        }
        .buttonStyle(.plain).accessibilityLabel(label)
    }
}

/// İndirmenin parça haritası: her hücre bir parça; inenler koyu, inmekte olanlar amber, kalanlar sönük.
struct CellMap: View {
    let fraction: Double
    var cells = 180
    var active = true
    var body: some View {
        let done = Int((fraction.clamped(0, 1) * Double(cells)).rounded(.down))
        let flying = active ? min(cells - done, max(1, cells / 8)) : 0
        LazyVGrid(columns: Array(repeating: GridItem(.flexible(minimum: 6), spacing: 2), count: 18), spacing: 2) {
            ForEach(0..<cells, id: \.self) { k in
                RoundedRectangle(cornerRadius: 2)
                    .fill(k < done ? VF.doneCell : (k < done + flying ? VF.amber : VF.raised))
                    .frame(height: 11)
            }
        }
        .accessibilityElement().accessibilityLabel("İndirmenin yüzde \(Int(fraction * 100))'i tamamlandı")
    }
}

/// Ekran başlığı: büyük dar yazı, sağda isteğe bağlı ayrıntı.
struct ScreenTitle<Trailing: View>: View {
    let text: String
    @ViewBuilder var trailing: () -> Trailing
    var body: some View {
        HStack(alignment: .bottom) {
            Text(text).font(VF.display(48)).foregroundStyle(VF.ink).lineLimit(1).minimumScaleFactor(0.6)
            Spacer(minLength: 8)
            trailing()
        }
    }
}

/// Ayar/seçenek satırı: solda soluk etiket, sağda değer ve ok.
struct DisclosureRow: View {
    let label: String
    let value: String
    var body: some View {
        HStack(spacing: 12) {
            Text(label).foregroundStyle(VF.ink2)
            Spacer()
            Text(value).foregroundStyle(VF.ink).lineLimit(1)
            Image(systemName: "chevron.right").font(.footnote).foregroundStyle(VF.ink3)
        }
        .font(VF.body(15))
        .frame(minHeight: 52)
        .overlay(alignment: .top) { Rectangle().fill(VF.hairline).frame(height: 1) }
        .contentShape(Rectangle())
    }
}

extension View {
    /// Liste ve formları temaya uydurur.
    func vfListStyle() -> some View {
        scrollContentBackground(.hidden).background(VF.bg).listRowBackground(VF.surface)
    }
    func card() -> some View {
        padding(12).background(VF.surface, in: RoundedRectangle(cornerRadius: 6))
            .overlay(RoundedRectangle(cornerRadius: 6).strokeBorder(VF.hairline))
    }
}

extension JobRecord {
    /// Durumun kısa adı ve rengi (Kurgu ekranı ve film şeridi).
    var statusText: String {
        switch state {
        case .Downloading: return "İniyor" + (fraction.map { " · \(Int($0 * 100))%" } ?? "")
        case .Preparing: return "Hazırlanıyor"
        case .Merging: return "Birleştiriliyor"
        case .Saving: return "Kaydediliyor"
        case .Queued: return (notBeforeMs ?? 0) > wallMs() ? "Zamanlandı" : "Sırada"
        case .Paused: return userPaused ? "Duraklatıldı" : message.ifBlank("Bekliyor")
        case .Failed: return "Başarısız" + (errorKind.map { " · " + Self.kindName($0) } ?? "")
        case .Cancelled: return "İptal edildi"
        case .Done: return "Tamamlandı"
        }
    }
    static func kindName(_ k: ErrorKind) -> String {
        switch k {
        case .Network: return "bağlantı"; case .Timeout: return "zaman aşımı"; case .Http: return "sunucu"; case .NotFound: return "bulunamadı"
        case .Drm: return "DRM"; case .Storage: return "depolama"; case .Remux: return "birleştirme"; case .Unsupported: return "desteklenmiyor"
        case .InvalidInput: return "geçersiz adres"; case .Cancelled: return "iptal"
        }
    }
    var statusColor: Color {
        switch state {
        case .Downloading, .Preparing, .Merging, .Saving: return VF.amber
        case .Failed: return VF.red
        default: return VF.ink3
        }
    }
    var remainingSeconds: Double? {
        guard let t = totalBytes, t > 0, speedBps > 0, downloadedBytes < t else { return nil }
        return Double(t - downloadedBytes) / Double(speedBps)
    }
}
