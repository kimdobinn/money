import SwiftUI

/// Left-to-right order of the USD / SGD / KRW buttons, saved on this Mac as "USD,SGD,KRW".
enum CurrencyOrder {
    static let key = "currencyOrder"
    static let standard = string(DisplayCurrency.allCases)

    static func string(_ o: [DisplayCurrency]) -> String { o.map(\.rawValue).joined(separator: ",") }

    /// Always every currency exactly once, even if the saved text is incomplete.
    static func parse(_ s: String) -> [DisplayCurrency] {
        var out: [DisplayCurrency] = []
        for c in s.split(separator: ",").compactMap({ DisplayCurrency(rawValue: String($0)) }) + DisplayCurrency.allCases
        where !out.contains(c) { out.append(c) }
        return out
    }

    /// All six arrangements.
    static let options: [[DisplayCurrency]] = {
        let all = DisplayCurrency.allCases
        return all.flatMap { a in all.filter { $0 != a }.map { b in [a, b] + all.filter { $0 != a && $0 != b } } }
    }()
}

/// Menu with the six arrangements: in 설정 > 표시 and on right-click of the currency buttons.
struct CurrencyOrderPicker: View {
    @Binding var order: String

    var body: some View {
        Picker("통화 버튼 순서", selection: Binding(get: { CurrencyOrder.string(CurrencyOrder.parse(order)) }, set: { order = $0 })) {
            ForEach(CurrencyOrder.options.map(CurrencyOrder.string), id: \.self) {
                Text($0.replacingOccurrences(of: ",", with: " · ")).tag($0)
            }
        }
    }
}

/// USD / SGD / KRW buttons in the dashboard header and the menu bar popover.
struct CurrencyPicker: View {
    let selection: String
    let onChange: (DisplayCurrency) -> Void
    @AppStorage(CurrencyOrder.key) private var order = CurrencyOrder.standard

    var body: some View {
        SegmentedPicker(selection: Binding(
            get: { DisplayCurrency(rawValue: selection) ?? .SGD },
            set: { onChange($0) }
        ), options: CurrencyOrder.parse(order).map { ($0, $0.label) })
        .contextMenu { CurrencyOrderPicker(order: $order).pickerStyle(.inline) }
        .help("오른쪽 클릭하면 순서를 바꿀 수 있어요")
    }
}
