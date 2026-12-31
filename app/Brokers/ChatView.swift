import SwiftUI

// MARK: - Model

struct ChatConversation: Codable, Identifiable, Equatable {
    var id: String
    var title: String
    var created: Int
    var updated: Int
}

struct ChatMessage: Codable, Identifiable, Equatable {
    var id: Int
    var role: String
    var text: String
    var tools: [String]
    var ts: Int
}

struct ChatMemory: Codable, Identifiable, Equatable {
    var id: Int
    var text: String
    var created: Int
    var updated: Int
}

private struct ChatEvent: Decodable {
    var type: String
    var delta: String?
    var name: String?
    var label: String?
    var conversationId: String?
    var title: String?
    var message: String?
}

/// Ready-made reports. The chat shows `title`; the helper turns `key` into the numbers and the writing
/// instructions (helper/brokerd/report.py).
struct ChatReport: Identifiable {
    let key: String
    let title: String
    let icon: String
    var id: String { key }

    /// January and February still offer last year's reports, the first days of a month the previous month's.
    static func available(_ now: Date = Date()) -> [ChatReport] {
        let cal = Calendar(identifier: .gregorian)
        let c = cal.dateComponents([.year, .month], from: now)
        let year = (c.month ?? 1) <= 2 ? (c.year ?? 0) - 1 : (c.year ?? 0)
        let m = cal.dateComponents([.year, .month], from: cal.date(byAdding: .day, value: -5, to: now) ?? now)
        let month = m.month ?? 1
        return [
            ChatReport(key: "year:\(year)", title: "\(year)년 연간 리포트 (쉬운 버전)", icon: "sparkles"),
            ChatReport(key: String(format: "month:%04d-%02d", m.year ?? 0, month), title: "\(month)월 리포트", icon: "calendar"),
            ChatReport(key: "grades:\(year)", title: "\(year)년 투자 성적표", icon: "graduationcap"),
            ChatReport(key: "trades:\(year)", title: "\(year)년 베스트 & 워스트 거래", icon: "trophy"),
        ]
    }
}

@MainActor
final class ChatModel: ObservableObject {
    /// One per app, not per view: switching tabs or closing the window destroys ChatView, and a reply
    /// in progress has to survive that (otherwise coming back shows no reply and sending says "busy").
    static let shared = ChatModel()

    @Published var conversations: [ChatConversation] = []
    @Published var currentId: String?
    @Published var messages: [ChatMessage] = []
    @Published var memories: [ChatMemory] = []
    @Published var streaming = false
    @Published var streamText = ""
    @Published var streamTools: [String] = []
    @Published var error: String?
    @Published var claudeAvailable = true
    /// Set on a viewer Mac (no helper): chat goes through Firestore to the Mac running the helper.
    var remote: CloudSession?

    private let api = APIClient()
    private var task: Task<Void, Never>?

    func load() async {
        if let r = remote { await loadRemote(r); return }
        struct Convs: Decodable { var conversations: [ChatConversation] }
        struct Status: Decodable { var claude: Bool }
        if let s: Status = try? await api.get("v1/chat/status") { claudeAvailable = s.claude }
        if let c: Convs = try? await api.get("v1/chat/conversations") { conversations = c.conversations }
        await loadMemories()
    }

    func loadMemories() async {
        if let r = remote { await loadRemote(r); return }
        struct Mems: Decodable { var memories: [ChatMemory] }
        if let m: Mems = try? await api.get("v1/chat/memory") { memories = m.memories }
    }

    func open(_ id: String?) async {
        guard !streaming else { return }
        currentId = id
        error = nil
        guard id != nil else { messages = []; return }
        await reloadMessages()
    }

    /// Fetch the open conversation again (it may have continued on another device). Keeps `error`.
    func reloadMessages() async {
        guard !streaming, let id = currentId else { return }
        var fresh: [ChatMessage]?
        if let r = remote {
            fresh = (try? await CloudClient.shared.get(r, "chatConv/\(id)"))?.decode([ChatMessage].self, "messages")
        } else {
            struct Conv: Decodable { var messages: [ChatMessage] }
            let c: Conv? = try? await api.get("v1/chat/conversations/\(id)")
            fresh = c?.messages
        }
        // Something was sent, or another conversation opened, while this was loading.
        guard !streaming, currentId == id, let fresh else { return }
        messages = fresh
    }

    func delete(_ id: String) async {
        if let r = remote {
            await request(r, ["op": "delete", "conversationId": id])
            conversations.removeAll { $0.id == id }
            if currentId == id { currentId = nil; messages = [] }
            return
        }
        let _: EmptyOK? = try? await api.write("DELETE", "v1/chat/conversations/\(id)")
        if currentId == id { currentId = nil; messages = [] }
        await load()
    }

    func rename(_ id: String, _ title: String) async {
        let t = title.split(whereSeparator: \.isWhitespace).joined(separator: " ")
        guard !t.isEmpty, let i = conversations.firstIndex(where: { $0.id == id }), conversations[i].title != t else { return }
        conversations[i].title = t  // optimistic
        if let r = remote {
            await request(r, ["op": "rename", "conversationId": id, "title": t])
        } else {
            let _: EmptyOK? = try? await api.write("PUT", "v1/chat/conversations/\(id)", body: ["title": t])
        }
    }

    func deleteMemory(_ id: Int) async {
        if let r = remote {
            await request(r, ["op": "memory_delete", "memoryId": id])
            memories.removeAll { $0.id == id }
            return
        }
        let _: EmptyOK? = try? await api.write("DELETE", "v1/chat/memory/\(id)")
        await loadMemories()
    }

    func stop() {
        if let (r, rid) = remoteRequest {
            Task {
                await request(r, ["op": "cancel", "target": rid])
                try? await Task.sleep(for: .seconds(8))
                try? await CloudClient.shared.delete(r, "chatResp/\(rid)")
            }
        } else if let id = currentId {
            // the helper keeps answering if we merely disconnect, so ask it to stop
            Task { let _: EmptyOK? = try? await api.write("POST", "v1/chat/cancel", body: ["conversationId": id]) }
        }
        task?.cancel()
    }

    /// Each report gets its own conversation, so it's easy to find again and starts fresh.
    func start(_ report: ChatReport) {
        guard !streaming else { return }
        currentId = nil
        messages = []
        send(report.title, report: report.key)
    }

    func send(_ text: String, report: String? = nil) {
        let text = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.isEmpty, !streaming else { return }
        error = nil
        messages.append(ChatMessage(id: -Int.random(in: 1...1_000_000), role: "user", text: text, tools: [], ts: Int(Date().timeIntervalSince1970)))
        streaming = true
        streamText = ""
        streamTools = []
        task = Task { await self.stream(text, report) }
    }

    private func goalContext() -> [String: Any]? {
        let d = UserDefaults.standard
        let goals = Goals.load().items.filter { $0.value.amount > 0 }.sorted { $0.key < $1.key }
        guard d.object(forKey: Goal.enabledKey) as? Bool ?? true, !goals.isEmpty else { return nil }
        return ["goals": goals.map { ["name": Goal.title($0.value, $0.key), "amount": $0.value.amount, "currency": $0.key] as [String: Any] }]
    }

    private func stream(_ text: String, _ report: String?) async {
        if let r = remote { await streamRemote(r, text, report); return }
        defer {
            streaming = false
            task = nil
        }
        var req = URLRequest(url: APIClient.base.appendingPathComponent("v1/chat"))
        req.httpMethod = "POST"
        req.timeoutInterval = 900
        req.setValue("application/json", forHTTPHeaderField: "Content-Type")
        if let tok = APIClient.writeToken() { req.setValue(tok, forHTTPHeaderField: "X-Brokers-Token") }
        var body: [String: Any] = ["message": text, "model": UserDefaults.standard.string(forKey: "chatModel") ?? "sonnet"]
        if let id = currentId { body["conversationId"] = id }
        if let g = goalContext() { body["goal"] = g }
        if let report { body["report"] = report }
        req.httpBody = try? JSONSerialization.data(withJSONObject: body)
        do {
            let (bytes, resp) = try await URLSession.shared.bytes(for: req)
            guard (resp as? HTTPURLResponse)?.statusCode == 200 else {
                error = "헬퍼 오류 \((resp as? HTTPURLResponse)?.statusCode ?? 0)"
                return
            }
            for try await line in bytes.lines {
                guard let ev = try? JSONDecoder().decode(ChatEvent.self, from: Data(line.utf8)) else { continue }
                switch ev.type {
                case "start":
                    if currentId == nil, let id = ev.conversationId {
                        currentId = id
                        conversations.insert(ChatConversation(id: id, title: ev.title ?? "", created: 0, updated: Int(Date().timeIntervalSince1970)), at: 0)
                    }
                case "text": streamText += ev.delta ?? ""
                case "tool": if let l = ev.label { streamTools.append(l) }
                case "error": error = ev.message ?? "오류"
                default: break
                }
            }
        } catch is CancellationError {
        } catch let e as URLError where e.code == .cancelled {
        } catch {
            self.error = error.localizedDescription
        }
        let reply = streamText.trimmingCharacters(in: .whitespacesAndNewlines)
        if !reply.isEmpty {
            messages.append(ChatMessage(id: -Int.random(in: 1...1_000_000), role: "assistant", text: reply, tools: Array(NSOrderedSet(array: streamTools)) as? [String] ?? streamTools, ts: Int(Date().timeIntervalSince1970)))
        }
        streamText = ""
        streamTools = []
        await load()
    }

    // MARK: Remote (viewer Mac → Firestore → helper Mac; see helper/brokerd/chat_relay.py)

    private var remoteRequest: (CloudSession, String)?  // reply in progress through Firestore

    private func loadRemote(_ r: CloudSession) async {
        struct Index: Decodable { var conversations: [ChatConversation]; var memories: [ChatMemory]; var claude: Bool? }
        do {
            guard let doc = try await CloudClient.shared.get(r, "chat/index") else {
                error = "아직 대화 목록이 없어요 — 헬퍼가 실행 중인 Mac(Mac mini)이 켜져 있어야 해요"
                return
            }
            guard let i = doc.decode(Index.self, "data") else { return }
            var convs = i.conversations
            // Keep a conversation that was just created here but isn't mirrored yet.
            if let id = currentId, !convs.contains(where: { $0.id == id }),
               let mine = conversations.first(where: { $0.id == id }) { convs.insert(mine, at: 0) }
            conversations = convs
            memories = i.memories
            claudeAvailable = i.claude ?? true
            if error?.hasPrefix("아직 대화 목록") == true { error = nil }
        } catch {
            self.error = error.localizedDescription
        }
    }

    /// Heartbeat so the helper polls fast while this chat is open. Runs until the view goes away.
    func keepAlive() async {
        guard let r = remote else { return }
        while !Task.isCancelled {
            try? await CloudClient.shared.put(r, "chatReq/presence", fields: ["until": Date().timeIntervalSince1970 + 180])
            try? await Task.sleep(for: .seconds(60))
        }
    }

    private func request(_ r: CloudSession, _ fields: [String: Any]) async {
        var f = fields
        f["created"] = Date().timeIntervalSince1970
        do { try await CloudClient.shared.put(r, "chatReq/\(UUID().uuidString)", fields: f) }
        catch { self.error = error.localizedDescription }
    }

    private func streamRemote(_ r: CloudSession, _ text: String, _ report: String?) async {
        let rid = UUID().uuidString
        remoteRequest = (r, rid)
        defer { streaming = false; task = nil; remoteRequest = nil }
        var f: [String: Any] = ["op": "send", "message": text, "created": Date().timeIntervalSince1970,
                                "model": UserDefaults.standard.string(forKey: "chatModel") ?? "sonnet"]
        if let id = currentId { f["conversationId"] = id }
        if let report { f["report"] = report }
        if let g = goalContext(), let d = try? JSONSerialization.data(withJSONObject: g) { f["goal"] = String(decoding: d, as: UTF8.self) }
        do {
            try await CloudClient.shared.put(r, "chatReq/presence", fields: ["until": Date().timeIntervalSince1970 + 180])
            try await CloudClient.shared.put(r, "chatReq/\(rid)", fields: f)
            let started = Date()
            var acked = false
            while true {
                try await Task.sleep(for: .milliseconds(acked ? 600 : 1000))
                guard let doc = try await CloudClient.shared.get(r, "chatResp/\(rid)") else {
                    if Date().timeIntervalSince(started) > 40 {
                        error = "Mac mini가 응답하지 않아요 — Mac mini가 켜져 있고 헬퍼가 실행 중인지 확인해주세요"
                        try? await CloudClient.shared.delete(r, "chatReq/\(rid)")
                        return
                    }
                    continue
                }
                acked = true
                if currentId == nil, let id = doc.string("conversationId"), !id.isEmpty {
                    currentId = id
                    conversations.insert(ChatConversation(id: id, title: doc.string("title") ?? "", created: 0,
                                                          updated: Int(Date().timeIntervalSince1970)), at: 0)
                }
                streamText = doc.string("text") ?? ""
                streamTools = doc.decode([String].self, "tools") ?? []
                let status = doc.string("status") ?? "streaming"
                if status == "error" { error = doc.string("error") ?? "오류" }
                if status == "done" || status == "error" {
                    try? await CloudClient.shared.delete(r, "chatResp/\(rid)")
                    break
                }
                if Date().timeIntervalSince(started) > 900 { error = "답변이 너무 오래 걸려요"; break }
            }
        } catch is CancellationError {
        } catch {
            self.error = error.localizedDescription
        }
        let reply = streamText.trimmingCharacters(in: .whitespacesAndNewlines)
        if !reply.isEmpty {
            messages.append(ChatMessage(id: -Int.random(in: 1...1_000_000), role: "assistant", text: reply,
                                        tools: Array(NSOrderedSet(array: streamTools)) as? [String] ?? streamTools,
                                        ts: Int(Date().timeIntervalSince1970)))
        }
        streamText = ""
        streamTools = []
        try? await Task.sleep(for: .seconds(1))
        await loadRemote(r)
    }
}

// MARK: - Views

struct ChatView: View {
    var remote: CloudSession? = nil
    @ObservedObject private var chat = ChatModel.shared
    @State private var input = ""
    @State private var showMemory = false
    @AppStorage("chatModel") private var modelChoice = "sonnet"
    @FocusState private var inputFocused: Bool
    @State private var renaming: String?
    @State private var renameText = ""
    @FocusState private var renameFocused: Bool

    var body: some View {
        HStack(spacing: 0) {
            sidebar
                .frame(width: 230)
            Divider()
            VStack(spacing: 0) {
                transcript
                Divider()
                composer
            }
        }
        .task {
            chat.remote = remote
            await chat.load()
            // Land on the latest conversation instead of an empty chat.
            if chat.currentId != nil {
                await chat.reloadMessages()
            } else if let last = chat.conversations.max(by: { $0.updated < $1.updated }) {
                await chat.open(last.id)
            }
            await chat.keepAlive()
        }
        .sheet(isPresented: $showMemory) { MemorySheet(chat: chat) }
    }

    // sidebar: conversations + memory
    private var sidebar: some View {
        VStack(alignment: .leading, spacing: 0) {
            Button {
                Task { await chat.open(nil) }
                inputFocused = true
            } label: {
                Label("새 대화", systemImage: "square.and.pencil").frame(maxWidth: .infinity, alignment: .leading)
            }
            .buttonStyle(.bordered)
            .controlSize(.large)
            .padding(12)
            .disabled(chat.streaming)
            .keyboardShortcut("n", modifiers: .command)

            List(selection: Binding(get: { chat.currentId }, set: { id in Task { await chat.open(id) } })) {
                ForEach(chat.conversations) { c in
                    VStack(alignment: .leading, spacing: 2) {
                        if renaming == c.id {
                            TextField("대화 이름", text: $renameText)
                                .textFieldStyle(.plain).font(.s(.callout))
                                .focused($renameFocused)
                                .onSubmit(commitRename)
                                .onExitCommand { renaming = nil }
                                .onChange(of: renameFocused) { _, f in if !f { commitRename() } }
                        } else {
                            Text(c.title.isEmpty ? "새 대화" : c.title).lineLimit(1).font(.s(.callout))
                        }
                        Text(Fmt.relative(Date(timeIntervalSince1970: TimeInterval(c.updated))))
                            .font(.s(.caption2)).foregroundStyle(.secondary)
                    }
                    .tag(c.id as String?)
                    .contentShape(Rectangle())
                    .simultaneousGesture(TapGesture(count: 2).onEnded { startRename(c) })
                    .contextMenu {
                        Button("이름 바꾸기") { startRename(c) }
                        Button("대화 삭제", role: .destructive) { Task { await chat.delete(c.id) } }
                    }
                }
            }
            .listStyle(.sidebar)

            Divider()
            Button { showMemory = true } label: {
                HStack {
                    Image(systemName: "brain")
                    Text("기억")
                    Spacer()
                    Text("\(chat.memories.count)").foregroundStyle(.secondary).monospacedDigit()
                }
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .padding(12)
            .help("대화에서 기억한 내용 — 모든 대화에서 사용돼요")
        }
        .background(Color(nsColor: .controlBackgroundColor).opacity(0.5))
    }

    private func startRename(_ c: ChatConversation) {
        renameText = c.title
        renaming = c.id
        DispatchQueue.main.async { renameFocused = true }
    }

    private func commitRename() {
        guard let id = renaming else { return }
        renaming = nil
        let t = renameText
        Task { await chat.rename(id, t) }
    }

    private var transcript: some View {
        ScrollViewReader { proxy in
            ScrollView {
                VStack(alignment: .leading, spacing: 18) {
                    if chat.messages.isEmpty && !chat.streaming {
                        EmptyChat(available: chat.claudeAvailable, report: chat.start) { q in chat.send(q) }
                    }
                    ForEach(chat.messages) { m in
                        MessageRow(message: m)
                    }
                    if chat.streaming {
                        StreamingRow(text: chat.streamText, tools: chat.streamTools)
                    }
                    if let e = chat.error {
                        Label(e, systemImage: "exclamationmark.triangle").font(.s(.callout)).foregroundStyle(.red)
                    }
                }
                .padding(.horizontal, 28).padding(.vertical, 20)
                .frame(maxWidth: 860)
                .frame(maxWidth: .infinity)
                // Below the padding, so "scroll to bottom" really reaches the end.
                Color.clear.frame(height: 1).id("bottom")
            }
            .defaultScrollAnchor(.bottom, for: .initialOffset)
            .defaultScrollAnchor(.bottom, for: .sizeChanges)
            .onChange(of: chat.messages.count) { old, new in
                // A message or two added → glide down; a conversation (re)loaded → jump straight to the bottom.
                if old > 0 && new > old && new - old <= 2 {
                    withAnimation { proxy.scrollTo("bottom", anchor: .bottom) }
                } else {
                    settle(proxy)
                }
            }
            .onChange(of: chat.streamText) { _, _ in jump(proxy) }
            .onChange(of: chat.currentId) { _, _ in settle(proxy) }
            .onAppear { settle(proxy) }
        }
    }

    /// Long messages (markdown, tables) finish laying out a moment after they appear, so jump again
    /// once they have; otherwise the view stops a little short of the end.
    private func settle(_ proxy: ScrollViewProxy) {
        jump(proxy)
        for delay in [0.05, 0.2, 0.5] {
            DispatchQueue.main.asyncAfter(deadline: .now() + delay) { jump(proxy) }
        }
    }

    private func jump(_ proxy: ScrollViewProxy) {
        var t = Transaction()
        t.disablesAnimations = true
        withTransaction(t) { proxy.scrollTo("bottom", anchor: .bottom) }
    }

    private var composer: some View {
        HStack(alignment: .bottom, spacing: 10) {
            Picker("", selection: $modelChoice) {
                Text("Haiku").tag("haiku")
                Text("Sonnet").tag("sonnet")
                Text("Opus").tag("opus")
            }
            .pickerStyle(.menu)
            .labelsHidden()
            .fixedSize()
            .padding(.bottom, 6)
            .help("모델 — Haiku: 가장 빠름 · Sonnet: 기본 · Opus: 복잡한 분석용 (Max 사용량을 더 씀)")
            Menu {
                ForEach(ChatReport.available()) { rep in
                    Button { chat.start(rep) } label: { Label(rep.title, systemImage: rep.icon) }
                }
            } label: {
                Label("리포트", systemImage: "doc.text.image")
            }
            .fixedSize()
            .padding(.bottom, 6)
            .disabled(chat.streaming || !chat.claudeAvailable)
            .help("새 대화에 리포트를 만들어요")
            TextField("포트폴리오에 대해 물어보세요…", text: $input, axis: .vertical)
                .textFieldStyle(.plain)
                .font(.s(.body))
                .lineLimit(1...8)
                .focused($inputFocused)
                .onSubmit(submit)
                .padding(10)
                .background(Color(nsColor: .textBackgroundColor), in: RoundedRectangle(cornerRadius: 10))
                .overlay(RoundedRectangle(cornerRadius: 10).strokeBorder(.separator))
            if chat.streaming {
                Button { chat.stop() } label: { Image(systemName: "stop.circle.fill").font(.system(size: 26)) }
                    .buttonStyle(.plain).help("답변 중지")
            } else {
                Button(action: submit) { Image(systemName: "arrow.up.circle.fill").font(.system(size: 26)) }
                    .buttonStyle(.plain)
                    .foregroundStyle(input.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? Color.secondary : Color.accentColor)
                    .disabled(input.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                    .help("보내기 (Return) · 줄바꿈 (⌥Return)")
            }
        }
        .padding(14)
        .frame(maxWidth: 860)
        .frame(maxWidth: .infinity)
        .onAppear { inputFocused = true }
    }

    private func submit() {
        let t = input
        guard !t.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty, !chat.streaming else { return }
        input = ""
        chat.send(t)
    }
}

private struct EmptyChat: View {
    let available: Bool
    let report: (ChatReport) -> Void
    let ask: (String) -> Void
    private let suggestions = [
        "내 포트폴리오 요약해줘",
        "이번 달 수익률이랑 손익 원인 알려줘",
        "레버리지 ETF 비중이 너무 높은지 봐줘",
        "QLD 매수 내역 정리해줘",
    ]

    var body: some View {
        VStack(alignment: .leading, spacing: 14) {
            Text("money 어시스턴트").font(.s(.title2).weight(.semibold))
            Text("토스·IBKR 보유 종목, 거래 내역, 자산 추이를 직접 확인하고 답해요. 알려준 목표나 성향은 기억해두고 다음 대화에서도 써요.")
                .font(.s(.callout)).foregroundStyle(.secondary)
            if !available {
                Label("Claude Code CLI(claude)를 찾을 수 없어요. 설치하고 터미널에서 `claude`로 로그인해주세요.", systemImage: "exclamationmark.triangle")
                    .font(.s(.callout)).foregroundStyle(.orange)
            }
            Text("리포트 만들기").font(.s(.headline)).padding(.top, 4)
            LazyVGrid(columns: [GridItem(.adaptive(minimum: 240), spacing: 8)], alignment: .leading, spacing: 8) {
                ForEach(ChatReport.available()) { rep in
                    Button { report(rep) } label: {
                        Label(rep.title, systemImage: rep.icon)
                            .padding(.vertical, 4)
                            .frame(maxWidth: .infinity, alignment: .leading)
                    }
                    .buttonStyle(.bordered).controlSize(.large)
                    .disabled(!available)
                }
            }
            Text("물어보기").font(.s(.headline)).padding(.top, 4)
            FlowRow(items: suggestions) { s in
                Button(s) { ask(s) }.buttonStyle(.bordered).controlSize(.regular)
            }
        }
        .padding(.top, 40)
    }
}

private struct FlowRow<Content: View>: View {
    let items: [String]
    let content: (String) -> Content
    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            ForEach(stride(from: 0, to: items.count, by: 2).map { $0 }, id: \.self) { i in
                HStack(spacing: 8) {
                    ForEach(items[i..<min(i + 2, items.count)], id: \.self) { content($0) }
                }
            }
        }
    }
}

private struct MessageRow: View {
    let message: ChatMessage

    var body: some View {
        if message.role == "user" {
            HStack {
                Spacer(minLength: 80)
                Text(message.text)
                    .font(.s(.body))
                    .textSelection(.enabled)
                    .padding(.horizontal, 14).padding(.vertical, 9)
                    .background(Color.accentColor.opacity(0.15), in: RoundedRectangle(cornerRadius: 14))
            }
        } else {
            VStack(alignment: .leading, spacing: 6) {
                if !message.tools.isEmpty {
                    ToolChips(tools: Array(NSOrderedSet(array: message.tools)) as? [String] ?? message.tools, live: false)
                }
                MarkdownText(text: message.text)
            }
        }
    }
}

private struct StreamingRow: View {
    let text: String
    let tools: [String]

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            if !tools.isEmpty {
                ToolChips(tools: Array(NSOrderedSet(array: tools)) as? [String] ?? tools, live: text.isEmpty)
            }
            if text.isEmpty {
                HStack(spacing: 8) {
                    ProgressView().controlSize(.small)
                    Text(tools.last.map { "\($0) 중…" } ?? "생각 중…").font(.s(.callout)).foregroundStyle(.secondary)
                }
            } else {
                MarkdownText(text: text)
                ProgressView().controlSize(.mini)
            }
        }
    }
}

private struct ToolChips: View {
    let tools: [String]
    let live: Bool
    var body: some View {
        HStack(spacing: 6) {
            ForEach(tools, id: \.self) { t in
                Label(t, systemImage: t.contains("기억") ? "brain" : t.contains("웹") ? "globe" : "chart.bar.doc.horizontal")
                    .font(.s(.caption2))
                    .padding(.horizontal, 7).padding(.vertical, 3)
                    .background(.quaternary.opacity(0.6), in: Capsule())
                    .foregroundStyle(.secondary)
            }
        }
    }
}

private struct MemorySheet: View {
    @ObservedObject var chat: ChatModel
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack {
                Text("기억").font(.s(.title3).weight(.semibold))
                Spacer()
                Button("닫기") { dismiss() }.keyboardShortcut(.cancelAction)
            }
            Text("대화 중에 어시스턴트가 저장한 내용이에요. 모든 새 대화에서 참고해요. 바꾸고 싶으면 채팅으로 말하거나 여기서 지우세요.")
                .font(.s(.caption)).foregroundStyle(.secondary)
            if chat.memories.isEmpty {
                Text("아직 기억한 내용이 없어요.").foregroundStyle(.secondary).padding(.vertical, 20)
            } else {
                List {
                    ForEach(chat.memories) { m in
                        HStack(alignment: .top) {
                            Text(m.text).textSelection(.enabled)
                            Spacer()
                            Button(role: .destructive) { Task { await chat.deleteMemory(m.id) } } label: {
                                Image(systemName: "trash")
                            }
                            .buttonStyle(.borderless)
                            .help("이 기억 삭제")
                        }
                    }
                }
                .frame(minHeight: 260)
            }
        }
        .padding(20)
        .frame(width: 520)
        .task { await chat.loadMemories() }
    }
}

// MARK: - Minimal markdown (paragraphs, headings, lists, tables, code blocks)

struct MarkdownText: View {
    let text: String

    private enum Block: Hashable {
        case heading(Int, String)
        case paragraph(String)
        case bullet(String, Int)
        case numbered(String, String)
        case table([[String]])
        case code(String)
        case rule
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            ForEach(Array(blocks.enumerated()), id: \.offset) { _, b in
                view(b)
            }
        }
        .textSelection(.enabled)
    }

    @ViewBuilder
    private func view(_ b: Block) -> some View {
        switch b {
        case let .heading(level, s):
            inline(s).font(.s(level <= 2 ? .title3 : .headline).weight(.semibold)).padding(.top, 4)
        case let .paragraph(s):
            inline(s).font(.s(.body)).fixedSize(horizontal: false, vertical: true)
        case let .bullet(s, indent):
            HStack(alignment: .firstTextBaseline, spacing: 6) {
                Text("•").foregroundStyle(.secondary)
                inline(s).font(.s(.body)).fixedSize(horizontal: false, vertical: true)
            }
            .padding(.leading, CGFloat(indent) * 16)
        case let .numbered(n, s):
            HStack(alignment: .firstTextBaseline, spacing: 6) {
                Text(n).foregroundStyle(.secondary).monospacedDigit()
                inline(s).font(.s(.body)).fixedSize(horizontal: false, vertical: true)
            }
        case let .table(rows):
            Grid(alignment: .leading, horizontalSpacing: 16, verticalSpacing: 6) {
                ForEach(Array(rows.enumerated()), id: \.offset) { i, r in
                    GridRow {
                        ForEach(Array(r.enumerated()), id: \.offset) { _, c in
                            inline(c).font(.s(.callout).monospacedDigit().weight(i == 0 ? .semibold : .regular))
                        }
                    }
                    if i == 0 { Divider().gridCellUnsizedAxes(.horizontal) }
                }
            }
            .padding(12)
            .background(.quaternary.opacity(0.35), in: RoundedRectangle(cornerRadius: 8))
        case let .code(s):
            Text(s).font(.system(.callout, design: .monospaced))
                .padding(10).frame(maxWidth: .infinity, alignment: .leading)
                .background(.quaternary.opacity(0.4), in: RoundedRectangle(cornerRadius: 8))
        case .rule:
            Divider()
        }
    }

    private func inline(_ s: String) -> Text {
        let opts = AttributedString.MarkdownParsingOptions(interpretedSyntax: .inlineOnlyPreservingWhitespace)
        if let a = try? AttributedString(markdown: s, options: opts) { return Text(a) }
        return Text(s)
    }

    private var blocks: [Block] {
        var out: [Block] = []
        var para: [String] = []
        var table: [[String]] = []
        var code: [String]? = nil
        func flushPara() {
            if !para.isEmpty { out.append(.paragraph(para.joined(separator: "\n"))); para = [] }
        }
        func flushTable() {
            if !table.isEmpty { out.append(.table(table)); table = [] }
        }
        for raw in text.components(separatedBy: "\n") {
            let line = raw.trimmingCharacters(in: .whitespaces)
            if line.hasPrefix("```") {
                if let c = code { out.append(.code(c.joined(separator: "\n"))); code = nil } else { flushPara(); flushTable(); code = [] }
                continue
            }
            if code != nil { code!.append(raw); continue }
            if line.hasPrefix("|") {
                flushPara()
                let cells = line.trimmingCharacters(in: CharacterSet(charactersIn: "|")).components(separatedBy: "|").map { $0.trimmingCharacters(in: .whitespaces) }
                if cells.allSatisfy({ !$0.isEmpty && $0.allSatisfy { "-:".contains($0) } }) { continue }
                table.append(cells)
                continue
            }
            flushTable()
            if line.isEmpty { flushPara(); continue }
            if line == "---" || line == "***" { flushPara(); out.append(.rule); continue }
            if let m = line.firstMatch(of: /^(#{1,6})\s+(.*)$/) {
                flushPara(); out.append(.heading(m.1.count, String(m.2))); continue
            }
            if let m = raw.firstMatch(of: /^(\s*)[-*•]\s+(.*)$/) {
                flushPara(); out.append(.bullet(String(m.2), m.1.count / 2)); continue
            }
            if let m = line.firstMatch(of: /^(\d+[.)])\s+(.*)$/) {
                flushPara(); out.append(.numbered(String(m.1), String(m.2))); continue
            }
            para.append(line)
        }
        if let c = code { out.append(.code(c.joined(separator: "\n"))) }
        flushPara()
        flushTable()
        return out
    }
}
