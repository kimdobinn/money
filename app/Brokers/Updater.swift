import AppKit
import ServiceManagement
import SwiftUI

/// Self-updater backed by GitHub Releases (kimdobinn/money).
///
/// Each release carries assets with fixed names, so the "latest" URLs never change and no
/// GitHub API call (rate-limited per IP) is needed:
///   latest.json  {"version": "1.2.0", "notes": "..."}
///   stonks.zip   the signed stonks.app
///   money.zip    the same app packed as money.app, for copies from before the rename (≤ 1.2.3),
///                whose updater looks for that name; BundleMigration renames it on first launch
/// A download is only installed if it is signed by the same Apple team as the running app.
@MainActor
final class Updater: ObservableObject {
    static let shared = Updater()

    static let base = URL(string: "https://github.com/kimdobinn/money/releases/latest/download/")!
    static let current = Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? "0"

    struct Latest: Decodable, Equatable {
        var version: String
        var notes: String?
    }

    enum Phase: Equatable { case idle, checking, downloading, installing, failed(String) }

    @Published var latest: Latest?
    @Published var phase: Phase = .idle
    @Published var lastCheck: Date?
    @AppStorage("autoCheckUpdates") var autoCheck = true

    var available: Bool { latest.map { Self.newer($0.version, than: Self.current) } ?? false }

    private var timer: Timer?

    func start() {
        guard timer == nil else { return }
        Task { await check() }
        timer = Timer.scheduledTimer(withTimeInterval: 6 * 3600, repeats: true) { _ in
            Task { @MainActor in if Updater.shared.autoCheck { await Updater.shared.check() } }
        }
    }

    func check() async {
        guard phase != .downloading, phase != .installing else { return }
        phase = .checking
        defer { if phase == .checking { phase = .idle } }
        var req = URLRequest(url: Self.base.appendingPathComponent("latest.json"))
        req.cachePolicy = .reloadIgnoringLocalCacheData
        req.timeoutInterval = 20
        do {
            let (data, resp) = try await URLSession.shared.data(for: req)
            guard (resp as? HTTPURLResponse)?.statusCode == 200 else { throw URLError(.badServerResponse) }
            latest = try JSONDecoder().decode(Latest.self, from: data)
            lastCheck = Date()
        } catch {
            phase = .failed("업데이트 확인 실패: \(error.localizedDescription)")
        }
    }

    /// Downloads stonks.zip, verifies the signature, swaps the bundle in place and relaunches.
    func install() async {
        guard available, phase != .downloading, phase != .installing else { return }
        phase = .downloading
        let fm = FileManager.default
        let work = fm.temporaryDirectory.appendingPathComponent("stonks-update-\(UUID().uuidString)")
        do {
            try fm.createDirectory(at: work, withIntermediateDirectories: true)
            let (tmp, resp) = try await URLSession.shared.download(from: Self.base.appendingPathComponent("stonks.zip"))
            guard (resp as? HTTPURLResponse)?.statusCode == 200 else { throw UpdateError("다운로드 실패") }
            let zip = work.appendingPathComponent("stonks.zip")
            try fm.moveItem(at: tmp, to: zip)
            phase = .installing
            try await Self.run("/usr/bin/ditto", ["-x", "-k", zip.path, work.path])
            let new = work.appendingPathComponent("stonks.app")
            guard fm.fileExists(atPath: new.path) else { throw UpdateError("압축 안에 stonks.app이 없어요") }
            try await Self.verify(new)
            try Self.relaunch(replacing: Bundle.main.bundleURL, with: new)
        } catch {
            phase = .failed((error as? UpdateError)?.message ?? error.localizedDescription)
        }
    }

    // MARK: - helpers

    struct UpdateError: Error { let message: String; init(_ m: String) { message = m } }

    /// "1.10.0" > "1.9.2"
    static func newer(_ a: String, than b: String) -> Bool {
        let x = a.split(separator: ".").map { Int($0) ?? 0 }, y = b.split(separator: ".").map { Int($0) ?? 0 }
        for i in 0..<max(x.count, y.count) {
            let p = i < x.count ? x[i] : 0, q = i < y.count ? y[i] : 0
            if p != q { return p > q }
        }
        return false
    }

    private static func teamID(_ url: URL) -> String? {
        var code: SecStaticCode?
        guard SecStaticCodeCreateWithPath(url as CFURL, [], &code) == errSecSuccess, let code else { return nil }
        var info: CFDictionary?
        guard SecCodeCopySigningInformation(code, SecCSFlags(rawValue: kSecCSSigningInformation), &info) == errSecSuccess,
              let dict = info as? [String: Any] else { return nil }
        return dict[kSecCodeInfoTeamIdentifier as String] as? String
    }

    private static func verify(_ new: URL) async throws {
        var code: SecStaticCode?
        guard SecStaticCodeCreateWithPath(new as CFURL, [], &code) == errSecSuccess, let code,
              SecStaticCodeCheckValidity(code, SecCSFlags(rawValue: kSecCSCheckAllArchitectures | kSecCSCheckNestedCode | kSecCSStrictValidate), nil) == errSecSuccess
        else { throw UpdateError("새 버전의 서명이 올바르지 않아요 — 설치하지 않았어요") }
        guard let mine = teamID(Bundle.main.bundleURL), teamID(new) == mine else {
            throw UpdateError("새 버전이 같은 개발자 서명이 아니에요 — 설치하지 않았어요")
        }
    }

    private static func run(_ tool: String, _ args: [String]) async throws {
        try await withCheckedThrowingContinuation { (cont: CheckedContinuation<Void, Error>) in
            let p = Process()
            p.executableURL = URL(fileURLWithPath: tool)
            p.arguments = args
            p.terminationHandler = { p in
                p.terminationStatus == 0 ? cont.resume() : cont.resume(throwing: UpdateError("\(tool) 실패 (\(p.terminationStatus))"))
            }
            do { try p.run() } catch { cont.resume(throwing: error) }
        }
    }

    /// A detached shell waits for this process to exit, swaps the bundle (installing it as stonks.app
    /// next to the old one, which also retires an old money.app), and opens the new one.
    private static func relaunch(replacing old: URL, with new: URL) throws {
        let pid = ProcessInfo.processInfo.processIdentifier
        let dst = old.deletingLastPathComponent().appendingPathComponent("stonks.app")
        let script = """
        while kill -0 \(pid) 2>/dev/null; do sleep 0.2; done
        old=$1 new=$2 dst=$3
        [[ "$dst" != "$old" ]] && rm -rf "$dst"
        rm -rf "$old.old"
        if mv "$old" "$old.old" && /usr/bin/ditto "$new" "$dst"; then rm -rf "$old.old"
        else rm -rf "$dst"; mv "$old.old" "$old"; dst=$old; fi
        /usr/bin/open "$dst"
        """
        let p = Process()
        p.executableURL = URL(fileURLWithPath: "/bin/zsh")
        p.arguments = ["-c", script, "updater", old.path, new.path, dst.path]
        try p.run()
        NSApp.terminate(nil)
    }
}

/// Settings > 업데이트 section, also used compactly in the menu bar popover.
struct UpdateSection: View {
    @ObservedObject var updater = Updater.shared

    var body: some View {
        Section("앱 업데이트") {
            HStack {
                VStack(alignment: .leading, spacing: 2) {
                    Text("현재 버전 \(Updater.current)")
                    status.font(.s(.caption)).foregroundStyle(.secondary)
                }
                Spacer()
                if updater.phase == .checking || updater.phase == .downloading || updater.phase == .installing {
                    ProgressView().controlSize(.small)
                }
                if updater.available {
                    Button("v\(updater.latest!.version) 설치") { Task { await updater.install() } }
                        .buttonStyle(.borderedProminent)
                } else {
                    Button("지금 확인") { Task { await updater.check() } }
                }
            }
            if updater.available, let notes = updater.latest?.notes, !notes.isEmpty {
                Text(notes).font(.s(.caption)).foregroundStyle(.secondary).textSelection(.enabled)
            }
            Toggle("자동으로 업데이트 확인 (6시간마다)", isOn: $updater.autoCheck)
        }
    }

    @ViewBuilder private var status: some View {
        switch updater.phase {
        case .checking: Text("확인 중…")
        case .downloading: Text("다운로드 중…")
        case .installing: Text("설치 중… 앱이 다시 시작돼요")
        case .failed(let m): Text(m).foregroundStyle(.orange)
        case .idle:
            if updater.available { Text("새 버전 v\(updater.latest!.version)이 있어요") }
            else if let t = updater.lastCheck { Text("최신 버전이에요 · \(Fmt.relative(t)) 확인") }
            else { Text("아직 확인하지 않음") }
        }
    }
}

/// Always-visible update button (popover footer, dashboard header): one click checks GitHub and,
/// if there is a newer version, installs it and relaunches. Highlighted when an update is waiting.
struct UpdatePill: View {
    @EnvironmentObject var model: AppModel
    @ObservedObject var updater = Updater.shared

    var body: some View {
        let busy = [.checking, .downloading, .installing].contains(updater.phase)
        Button {
            Task { await Updater.checkAndInstall(flash: model.flash) }
        } label: {
            if busy {
                HStack(spacing: 4) {
                    ProgressView().controlSize(.small).scaleEffect(0.7).frame(width: 12, height: 12)
                    Text(updater.phase == .checking ? "확인 중…" : "업데이트 중…")
                }
            } else if updater.available, let v = updater.latest?.version {
                Label("v\(v) 업데이트", systemImage: "arrow.down.circle.fill").foregroundStyle(Color.accentColor)
            } else {
                Image(systemName: "arrow.down.circle")
            }
        }
        .buttonStyle(.borderless)
        .disabled(busy)
        .help(updater.available ? (updater.latest?.notes ?? "새 버전 설치 후 다시 시작") : "업데이트 확인 (현재 v\(Updater.current))")
    }
}

/// App menu: stonks > 업데이트 확인…
struct UpdateCommands: Commands {
    var body: some Commands {
        CommandGroup(after: .appInfo) {
            Button("업데이트 확인…") {
                Task { @MainActor in
                    await Updater.checkAndInstall { msg in
                        let a = NSAlert(); a.messageText = msg; a.runModal()
                    }
                }
            }
        }
    }
}

extension Updater {
    static func checkAndInstall(flash: @escaping (String) -> Void) async {
        let u = Updater.shared
        await u.check()
        if case .failed(let m) = u.phase { flash(m); return }
        if u.available {
            await u.install()
            if case .failed(let m) = u.phase { flash(m) }
        } else {
            flash("최신 버전이에요 (v\(Updater.current))")
        }
    }
}

/// The app was renamed money → stonks in 1.3.0. Copies from before that update through their own
/// updater, which installs the new build as money.app; on first launch it renames itself to
/// stonks.app and relaunches. Also keeps the login item pointing at the current bundle path.
enum BundleMigration {
    private static let loginKey = "loginItemPath"  // bundle path the login item was registered for

    @MainActor static func run() {
        let fm = FileManager.default, url = Bundle.main.bundleURL
        if url.lastPathComponent == "money.app" {
            let dst = url.deletingLastPathComponent().appendingPathComponent("stonks.app")
            if SMAppService.mainApp.status == .enabled { UserDefaults.standard.set(url.path, forKey: loginKey) }
            if !fm.fileExists(atPath: dst.path), (try? fm.moveItem(at: url, to: dst)) != nil {
                let p = Process()
                p.executableURL = URL(fileURLWithPath: "/bin/zsh")
                p.arguments = ["-c", "while kill -0 \(ProcessInfo.processInfo.processIdentifier) 2>/dev/null; do sleep 0.2; done; /usr/bin/open \"$1\"",
                               "migrate", dst.path]
                if (try? p.run()) != nil { NSApp.terminate(nil); return }
            }
        }
        loginItemFollowsPath()
    }

    /// Re-registers the login item when the bundle moved since it was registered.
    @MainActor static func loginItemFollowsPath() {
        let d = UserDefaults.standard, path = Bundle.main.bundleURL.path
        let svc = SMAppService.mainApp
        if let old = d.string(forKey: loginKey) {
            guard old != path else { return }
            try? svc.unregister()
            try? svc.register()
        }
        d.set(svc.status == .enabled ? path : nil, forKey: loginKey)
    }
}
