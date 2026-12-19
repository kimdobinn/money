import SwiftUI

/// One card of "재미있는 사실": numbers from the helper, wording by Claude (helper/brokerd/funfacts.py).
struct FunFact: Codable, Identifiable, Equatable {
    var id: String
    var kind: String
    var label: String
    var emoji: String
    var text: String
}

struct FunFacts: Codable, Equatable {
    static let enabledKey = "funFactsEnabled"
    var items: [FunFact]
    var busy: Bool
    var writtenAt: Double?
}

/// Shows one fact at a time and moves on every few seconds; hovering pauses, clicking goes to the next one.
struct FunFactCard: View {
    let facts: FunFacts
    var compact = false
    /// nil on Macs that only view (the wording is made on the Mac running the helper).
    var rewrite: (() -> Void)?
    @AppStorage(FunFacts.enabledKey) private var enabled = true
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var current: String?
    @State private var hovering = false
    static let seconds = 12.0

    private var index: Int { facts.items.firstIndex { $0.id == current } ?? 0 }

    var body: some View {
        if enabled, !facts.items.isEmpty {
            let f = facts.items[index]
            HStack(spacing: compact ? 8 : 14) {
                ZStack(alignment: .leading) {
                    content(f)
                        .id(f.id)
                        .transition(reduceMotion ? .opacity : .asymmetric(
                            insertion: .offset(y: 14).combined(with: .opacity), removal: .offset(y: -14).combined(with: .opacity)))
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                .contentShape(Rectangle())
                .onTapGesture { step(1) }
                if !compact { controls }
            }
            .padding(.horizontal, compact ? 10 : 16).padding(.vertical, compact ? 8 : 10)
            .background(tint(f.kind).opacity(f.kind == "milestone" ? 0.16 : 0.08), in: RoundedRectangle(cornerRadius: 12))
            .overlay(RoundedRectangle(cornerRadius: 12).strokeBorder(tint(f.kind).opacity(0.25)))
            .clipShape(RoundedRectangle(cornerRadius: 12))
            .onHover { hovering = $0 }
            .contextMenu {
                if let rewrite { Button("새로 쓰기", action: rewrite).disabled(facts.busy) }
                Button("재미있는 사실 숨기기") { enabled = false }
            }
            .help(compact ? "클릭하면 다음 이야기" : "클릭하면 다음 이야기 · 설정 > 표시에서 끌 수 있어요")
            .task(id: "\(f.id)|\(hovering)") {
                guard !hovering else { return }
                try? await Task.sleep(for: .seconds(Self.seconds))
                if !Task.isCancelled { step(1) }
            }
        }
    }

    private func content(_ f: FunFact) -> some View {
        HStack(spacing: compact ? 8 : 12) {
            Text(f.emoji).font(.system(size: UIScale.pt(compact ? 18 : 26)))
            VStack(alignment: .leading, spacing: 2) {
                Text(f.label).font(.s(.caption2).weight(.semibold)).foregroundStyle(tint(f.kind))
                Text(f.text).font(.s(compact ? .caption : .callout).weight(.medium))
                    .lineLimit(compact ? 3 : 2).minimumScaleFactor(0.85)
                    .fixedSize(horizontal: false, vertical: true)
            }
        }
        // same height for one- and two-line facts, so the page below does not jump
        .frame(minHeight: UIScale.pt(compact ? 46 : 48), alignment: .leading)
    }

    private var controls: some View {
        HStack(spacing: 10) {
            Button { step(-1) } label: { Image(systemName: "chevron.left") }.help("이전")
            Button { step(1) } label: { Image(systemName: "chevron.right") }.help("다음")
            if let rewrite {
                Button(action: rewrite) {
                    if facts.busy { ProgressView().controlSize(.mini) } else { Image(systemName: "sparkles") }
                }
                .disabled(facts.busy)
                .help(facts.busy ? "Claude가 새로 쓰는 중이에요…" : "Claude가 새로 써요 (30초쯤 걸려요)")
            }
        }
        .buttonStyle(.borderless)
        .font(.s(.caption))
        .foregroundStyle(.secondary)
        .opacity(hovering || facts.busy ? 1 : 0.35)
    }

    private func step(_ n: Int) {
        let c = facts.items.count
        guard c > 1 else { return }
        withAnimation(.snappy(duration: 0.35)) { current = facts.items[(index + n + c) % c].id }
    }

    private func tint(_ kind: String) -> Color {
        switch kind {
        case "milestone": return .orange
        case "next": return .green
        case "whatif": return .purple
        case "world": return .teal
        case "record": return .blue
        default: return .pink
        }
    }
}
