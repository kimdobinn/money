import SwiftUI

extension Notification.Name {
    static let openDashboard = Notification.Name("BrokersOpenDashboard")
}

final class AppDelegate: NSObject, NSApplicationDelegate {
    func applicationDidFinishLaunching(_ notification: Notification) {
        MainActor.assumeIsolated { BundleMigration.run() }
    }

    /// Launching the app again (Spotlight, Finder, Dock) opens the dashboard.
    func applicationShouldHandleReopen(_ sender: NSApplication, hasVisibleWindows flag: Bool) -> Bool {
        NotificationCenter.default.post(name: .openDashboard, object: nil)
        return true
    }
}

@main
struct BrokersApp: App {
    @NSApplicationDelegateAdaptor(AppDelegate.self) private var delegate
    @StateObject private var model = AppModel()

    var body: some Scene {
        MenuBarExtra {
            MenuPopover()
                .environmentObject(model)
                .scaledFonts()
        } label: {
            MenuBarLabel()
                .environmentObject(model)
                .task { model.start(); Updater.shared.start() }
        }
        .menuBarExtraStyle(.window)

        Window("money", id: "dashboard") {
            DashboardView()
                .environmentObject(model)
                .scaledFonts()
                .frame(minWidth: 980, minHeight: 700)
                .onAppear { WindowPresence.show() }
                .onDisappear { WindowPresence.hideIfNoWindows() }
        }
        .defaultSize(width: 1180, height: 860)
        .commands { FontScaleCommands(); UpdateCommands() }

        Settings {
            SettingsView()
                .environmentObject(model)
                .scaledFonts()
                .onAppear { WindowPresence.show() }
                .onDisappear { WindowPresence.hideIfNoWindows() }
        }
    }
}

struct MenuBarLabel: View {
    @EnvironmentObject var model: AppModel
    @Environment(\.openWindow) private var openWindow

    var body: some View {
        label
            .onReceive(NotificationCenter.default.publisher(for: .openDashboard)) { _ in
                openWindow(id: "dashboard")
                WindowPresence.show()
            }
    }

    @AppStorage(MenuBarMode.key) private var mode = ""          // "" = follow the helper's setting
    @AppStorage(MenuBarMode.symbolsKey) private var symbols = "QLD"

    @ViewBuilder
    private var label: some View {
        if let p = model.portfolio {
            let m = model.money
            let total = m.compact(p.totals.netWorthUSD)
            let day = Fmt.arrowPct(p.totals.dayPLPct)
            switch mode.isEmpty ? p.menuBarStyle : mode {
            case "total": Text(total)
            case "day": Text(day)
            case "symbol": Text(quotes.isEmpty ? total : quotes)
            case "totalSymbol": Text(quotes.isEmpty ? total : "\(total) · \(quotes)")
            default: Text("\(total) \(day)")
            }
        } else {
            Image(systemName: model.helperReachable || model.cloud != nil ? "chart.line.uptrend.xyaxis" : "exclamationmark.triangle")
        }
    }

    /// "QLD $71.73 ▲0.97%  TQQQ $48.78 ▲1.20%" from the watchlist (live quotes), else holdings.
    private var quotes: String {
        MenuBarMode.parse(symbols).compactMap { sym -> String? in
            if let w = model.watchlist?.items.first(where: { $0.symbol == sym }), let price = w.price {
                return "\(sym) \(Fmt.price(price, currency: w.ccy)) \(Fmt.arrowPct(w.changePct))"
            }
            if let pos = model.portfolio?.positions.first(where: { $0.symbol == sym }), let price = pos.lastPrice {
                let pct = pos.prevClose.flatMap { $0 > 0 ? price / $0 - 1 : nil }
                return "\(sym) \(Fmt.price(price, currency: pos.currency)) \(Fmt.arrowPct(pct))"
            }
            return nil
        }.joined(separator: "  ")
    }
}

/// Menu bar text, chosen per Mac (Settings > 표시). Stored locally so a view-only Mac can pick its own.
enum MenuBarMode {
    static let key = "menuBarMode"
    static let symbolsKey = "menuBarSymbols"
    static let options: [(String, String)] = [
        ("both", "총자산 + 오늘 등락"), ("total", "총자산만"), ("day", "오늘 등락만"),
        ("symbol", "종목 시세"), ("totalSymbol", "총자산 + 종목 시세"),
    ]
    /// "qld, tqqq" → ["QLD", "TQQQ"] (at most 3, so the menu bar stays readable)
    static func parse(_ s: String) -> [String] {
        Array(s.uppercased().split(whereSeparator: { $0 == "," || $0 == " " }).map(String.init).prefix(3))
    }
}
