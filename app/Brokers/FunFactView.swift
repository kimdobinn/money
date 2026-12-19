import SwiftUI

/// One card of "재미있는 사실": numbers from the helper, wording by Claude (helper/brokerd/funfacts.py).
struct FunFact: Codable, Identifiable, Equatable {
    var id: String
    var kind: String
    var label: String
    var emoji: String
    var text: String
    var labelEn: String?
    var textEn: String?

    func text(_ lang: String) -> String { lang == "en" ? textEn ?? text : text }
    func label(_ lang: String) -> String { lang == "en" ? labelEn ?? label : label }
}

struct FunFacts: Codable, Equatable {
    static let enabledKey = "funFactsEnabled"
    static let languageKey = "funFactsLanguage"  // "ko" | "en"
    var items: [FunFact]
    var busy: Bool
    var writtenAt: Double?
}

/// A slim strip that shows one fact at a time and moves on every few seconds; hovering pauses, clicking goes to
/// the next one.
struct FunFactCard: View {
    let facts: FunFacts
    var compact = false
    /// nil on Macs that only view (the wording is made on the Mac running the helper).
    var rewrite: (() -> Void)?
    @AppStorage(FunFacts.enabledKey) private var enabled = true
    @AppStorage(FunFacts.languageKey) private var lang = "ko"
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var current: String?
    @State private var hovering = false
    static let seconds = 12.0

    private var index: Int { facts.items.firstIndex { $0.id == current } ?? 0 }

    var body: some View {
        if enabled, !facts.items.isEmpty {
            let f = facts.items[index]
            HStack(spacing: 10) {
                ZStack(alignment: .leading) {
                    // reserves room for the longest fact, so the page below never jumps when a line wraps
                    line(facts.items.max { $0.text(lang).count < $1.text(lang).count } ?? f).hidden().accessibilityHidden(true)
                    line(f)
                        .id(f.id + lang)
                        .transition(reduceMotion ? .opacity : .asymmetric(
                            insertion: .offset(y: 8).combined(with: .opacity), removal: .offset(y: -8).combined(with: .opacity)))
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                .contentShape(Rectangle())
                .onTapGesture { step(1) }
                .help("\(f.label(lang)) · " + (lang == "en" ? "click for the next one" : "클릭하면 다음 이야기"))
                if !compact { controls }
            }
            .padding(.horizontal, compact ? 8 : 12).padding(.vertical, compact ? 5 : 6)
            .background(.quaternary.opacity(0.35), in: RoundedRectangle(cornerRadius: 8))
            .clipShape(RoundedRectangle(cornerRadius: 8))
            .onHover { hovering = $0 }
            .contextMenu {
                Picker("언어", selection: $lang) {
                    Text("한국어").tag("ko"); Text("English").tag("en")
                }
                .pickerStyle(.inline)
                if let rewrite { Button("새로 쓰기", action: rewrite).disabled(facts.busy) }
                Button("재미있는 사실 숨기기") { enabled = false }
            }
            .task(id: "\(f.id)|\(hovering)") {
                guard !hovering else { return }
                try? await Task.sleep(for: .seconds(Self.seconds))
                if !Task.isCancelled { step(1) }
            }
        }
    }

    private func line(_ f: FunFact) -> some View {
        HStack(alignment: .firstTextBaseline, spacing: 7) {
            Text(f.emoji)
            Text(f.text(lang)).foregroundStyle(.secondary).fixedSize(horizontal: false, vertical: true)
        }
        .font(.s(.caption))
    }

    private var controls: some View {
        HStack(spacing: 9) {
            Button(lang == "en" ? "한" : "EN") { withAnimation(.snappy(duration: 0.25)) { lang = lang == "en" ? "ko" : "en" } }
                .font(.s(.caption2).weight(.semibold))
                .help(lang == "en" ? "한국어로 보기" : "Switch to English")
            Button { step(-1) } label: { Image(systemName: "chevron.left") }.help("이전")
            Button { step(1) } label: { Image(systemName: "chevron.right") }.help("다음")
            if let rewrite {
                Button(action: rewrite) {
                    // same box for both, so the strip keeps its size while Claude is writing
                    Image(systemName: "sparkles").opacity(facts.busy ? 0 : 1)
                        .overlay { if facts.busy { ProgressView().controlSize(.mini) } }
                }
                .disabled(facts.busy)
                .help(facts.busy ? "Claude가 새로 쓰는 중이에요…" : "Claude가 새로 써요 (30초쯤 걸려요)")
            }
        }
        .buttonStyle(.borderless)
        .font(.s(.caption2))
        .foregroundStyle(.secondary)
        .opacity(hovering || facts.busy ? 1 : 0.45)
    }

    private func step(_ n: Int) {
        let c = facts.items.count
        guard c > 1 else { return }
        withAnimation(.snappy(duration: 0.35)) { current = facts.items[(index + n + c) % c].id }
    }
}
