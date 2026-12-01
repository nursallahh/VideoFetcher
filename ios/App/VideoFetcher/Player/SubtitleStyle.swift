import SwiftUI
import VideoFetcherCore

/// Altyazı görünümü: yazı boyutu, yazı rengi, arka plan rengi ve opaklığı, kenar gölgesi, kalınlık, yazı tipi ve konum.
/// Ayar dosyası anahtar zincirine de yedeklenir (silip yükleyince kalır).
struct SubtitleStyle: Codable, Equatable {
    var size: Double = 20
    var textColor: UInt32 = 0xFFFFFF
    var bgColor: UInt32 = 0x000000
    var bgOpacity: Double = 0.55
    var outline: Bool = true
    var bold: Bool = true
    var font: Int = 0            // 0 sistem, 1 yuvarlak, 2 tırnaklı (serif), 3 eş aralıklı
    var bottomPercent: Double = 6 // ekran yüksekliğinin yüzdesi (alt kenardan)
    var lineSpacing: Double = 2

    static let textColors: [(String, UInt32)] = [("Beyaz", 0xFFFFFF), ("Sarı", 0xFFE14D), ("Açık mavi", 0x8FD8FF), ("Yeşil", 0x9CF29C), ("Krem", 0xF2E9E4)]
    static let bgColors: [(String, UInt32)] = [("Siyah", 0x000000), ("Koyu gri", 0x2A2A2A), ("Lacivert", 0x101830), ("Kahve", 0x1D1816)]
    static let fonts = ["Sistem", "Yuvarlak", "Tırnaklı", "Eş aralıklı"]

    func swiftFont(landscape: Bool) -> Font {
        let sz = landscape ? size * 1.25 : size
        let design: Font.Design = [.default, .rounded, .serif, .monospaced][max(0, min(3, font))]
        return .system(size: sz, weight: bold ? .semibold : .regular, design: design)
    }
}

@MainActor final class SubtitleStyleStore: ObservableObject {
    static let shared = SubtitleStyleStore()
    @Published private(set) var value: SubtitleStyle
    private init() {
        value = StateFile.read("substyle.json").flatMap { try? JSONDecoder().decode(SubtitleStyle.self, from: $0) } ?? SubtitleStyle()
    }
    func update(_ f: (inout SubtitleStyle) -> Void) {
        var v = value; f(&v); value = v
        if let d = try? JSONEncoder().encode(v) { StateFile.write("substyle.json", d) }
    }
    func reset() { update { $0 = SubtitleStyle() } }
}

/// Oynatıcıdaki altyazı katmanı.
struct SubtitleOverlay: View {
    let text: String
    let style: SubtitleStyle
    let landscape: Bool
    let lift: CGFloat
    var body: some View {
        GeometryReader { g in
            VStack {
                Spacer()
                Text(text)
                    .font(style.swiftFont(landscape: landscape))
                    .foregroundStyle(Color(hex: style.textColor))
                    .lineSpacing(style.lineSpacing)
                    .multilineTextAlignment(.center)
                    .shadow(color: style.outline ? .black.opacity(0.9) : .clear, radius: style.outline ? 1.5 : 0)
                    .shadow(color: style.outline ? .black.opacity(0.9) : .clear, radius: style.outline ? 1.5 : 0)
                    .padding(.horizontal, style.bgOpacity > 0.01 ? 10 : 0).padding(.vertical, style.bgOpacity > 0.01 ? 4 : 0)
                    .background(Color(hex: style.bgColor).opacity(style.bgOpacity), in: RoundedRectangle(cornerRadius: 6))
                    .padding(.horizontal, 16)
                    .padding(.bottom, max(lift, g.size.height * style.bottomPercent / 100))
            }
            .frame(maxWidth: .infinity)
        }
        .allowsHitTesting(false)
    }
}

/// "Altyazı görünümü" sayfası: canlı önizlemeli.
struct SubtitleStylePage: View {
    @ObservedObject var store = SubtitleStyleStore.shared
    var body: some View {
        List {
            Section {
                ZStack {
                    LinearGradient(colors: [Color(hex: 0x3A4A5A), Color(hex: 0x1A1410)], startPoint: .top, endPoint: .bottom)
                    SubtitleOverlay(text: "Bu bir altyazı önizlemesidir.\nİkinci satır böyle görünür.", style: store.value, landscape: false, lift: 0)
                }
                .frame(height: 190).clipShape(RoundedRectangle(cornerRadius: 6))
                .listRowInsets(EdgeInsets()).listRowBackground(Color.clear)
            }
            Section("Yazı") {
                slider("Boyut", value: store.value.size, range: 12...40, step: 1, format: { "\(Int($0)) pt" }) { v in store.update { $0.size = v } }
                colorRow("Renk", SubtitleStyle.textColors, store.value.textColor) { c in store.update { $0.textColor = c } }
                Picker("Yazı tipi", selection: Binding(get: { store.value.font }, set: { v in store.update { $0.font = v } })) {
                    ForEach(SubtitleStyle.fonts.indices, id: \.self) { Text(SubtitleStyle.fonts[$0]).tag($0) }
                }
                Toggle("Kalın", isOn: Binding(get: { store.value.bold }, set: { v in store.update { $0.bold = v } }))
                Toggle("Kenar gölgesi", isOn: Binding(get: { store.value.outline }, set: { v in store.update { $0.outline = v } }))
            }
            .listRowBackground(VF.surface)
            Section("Arka plan") {
                colorRow("Renk", SubtitleStyle.bgColors, store.value.bgColor) { c in store.update { $0.bgColor = c } }
                slider("Opaklık", value: store.value.bgOpacity, range: 0...1, step: 0.05, format: { "%\(Int($0 * 100))" }) { v in store.update { $0.bgOpacity = v } }
            }
            .listRowBackground(VF.surface)
            Section("Konum") {
                slider("Alttan uzaklık", value: store.value.bottomPercent, range: 2...40, step: 1, format: { "%\(Int($0))" }) { v in store.update { $0.bottomPercent = v } }
                slider("Satır aralığı", value: store.value.lineSpacing, range: 0...12, step: 1, format: { "\(Int($0))" }) { v in store.update { $0.lineSpacing = v } }
            }
            .listRowBackground(VF.surface)
            Section { Button("Varsayılana dön", role: .destructive) { store.reset() } }.listRowBackground(VF.surface)
        }
        .scrollContentBackground(.hidden).background(VF.bg).tint(VF.red)
        .navigationTitle("Altyazı görünümü").navigationBarTitleDisplayMode(.inline)
    }

    @ViewBuilder private func slider(_ title: String, value: Double, range: ClosedRange<Double>, step: Double,
                                     format: @escaping (Double) -> String, _ set: @escaping (Double) -> Void) -> some View {
        VStack(alignment: .leading, spacing: 4) {
            HStack { Text(title).foregroundStyle(VF.ink2); Spacer(); Text(format(value)).font(VF.mono(13)).foregroundStyle(VF.ink) }
            Slider(value: Binding(get: { value }, set: set), in: range, step: step)
        }
    }

    @ViewBuilder private func colorRow(_ title: String, _ colors: [(String, UInt32)], _ selected: UInt32, _ set: @escaping (UInt32) -> Void) -> some View {
        HStack(spacing: 10) {
            Text(title).foregroundStyle(VF.ink2)
            Spacer()
            ForEach(colors.indices, id: \.self) { i in
                let name = colors[i].0, c = colors[i].1
                Button { set(c) } label: {
                    Circle().fill(Color(hex: c)).frame(width: 28, height: 28)
                        .overlay(Circle().strokeBorder(selected == c ? VF.red : VF.hairline, lineWidth: selected == c ? 3 : 1))
                }
                .buttonStyle(.plain).accessibilityLabel(name).accessibilityAddTraits(selected == c ? .isSelected : [])
            }
        }
    }
}
