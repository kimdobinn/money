import SwiftUI

/// Segmented picker that redraws only when its selection or labels change. Use it instead of
/// `.pickerStyle(.segmented)`: macOS 26's native control leaks observation records on every SwiftUI update,
/// and with a refresh every 3 s the dashboard grew to ~400k of them and froze for over a second each time.
struct SegmentedPicker<Value: Hashable>: View {
    let selection: Binding<Value>
    let options: [(value: Value, label: String)]

    init(selection: Binding<Value>, options: [(value: Value, label: String)]) {
        self.selection = selection
        self.options = options
    }

    init(selection: Binding<Value>, options: [Value]) where Value == String {
        self.init(selection: selection, options: options.map { ($0, $0) })
    }

    var body: some View {
        Content(selection: selection, current: selection.wrappedValue, options: options).equatable()
    }

    private struct Content: View, Equatable {
        let selection: Binding<Value>
        let current: Value
        let options: [(value: Value, label: String)]

        static func == (a: Content, b: Content) -> Bool {
            a.current == b.current && a.options.elementsEqual(b.options) { $0.value == $1.value && $0.label == $1.label }
        }

        var body: some View {
            Picker("", selection: selection) {
                ForEach(options, id: \.value) { Text($0.label).tag($0.value) }
            }
            .pickerStyle(.segmented).labelsHidden()
        }
    }
}
