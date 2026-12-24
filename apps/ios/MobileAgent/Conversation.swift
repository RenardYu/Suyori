import SwiftUI
import UIKit

struct Conversation: View {
    @ObservedObject var store: Workspace
    let job: Job
    @State private var previous = [Job]()
    @State private var loading = false
    private var first: Int { previous.first?.id ?? job.id }

    private func load(before: Int, reset: Bool) async {
        loading = true
        defer { loading = false }
        do {
            let rows = try await store.earlier(thread: job.thread, before: before)
            guard !Task.isCancelled else { return }
            previous = reset ? rows : rows + previous
        } catch {
            if !Task.isCancelled { store.error = "无法读取较早的消息" }
        }
    }

    var body: some View {
        ScrollViewReader { proxy in
            ScrollView {
                LazyVStack(alignment: .leading, spacing: 28) {
                    if first != job.thread {
                        Button(loading ? "读取中…" : "查看更早的消息") {
                            Task { await load(before: first, reset: false) }
                        }.disabled(loading).font(.footnote).frame(maxWidth: .infinity)
                    }
                    ForEach(previous) { row in
                        Turn(store: store, job: row).id(row.id)
                    }
                    Turn(store: store, job: job).id(job.id)
                    Color.clear.frame(height: 1).id("bottom")
                }.padding(.horizontal, 22).padding(.top, 22)
            }.scrollDismissesKeyboard(.interactively)
                .task(id: job.id) {
                    if job.thread != job.id {
                        await load(before: job.id, reset: true)
                    }
                }
                // 等列表更新后再定位，避免在旧布局上滚到底部。
                .onChange(of: previous.map(\.id)) { old, new in
                    if old.last != new.last {
                        proxy.scrollTo("bottom", anchor: .bottom)
                    } else if let anchor = old.first {
                        proxy.scrollTo(anchor, anchor: .top)
                    }
                }
                .onChange(of: store.preview) { _, _ in
                    if store.playing == job.id { proxy.scrollTo("bottom", anchor: .bottom) }
                }
                .onChange(of: store.prompt?.id) { _, _ in proxy.scrollTo("bottom", anchor: .bottom) }
                .onChange(of: job.status) { _, _ in
                    proxy.scrollTo("bottom", anchor: .bottom)
                }
        }
    }
}

private struct Turn: View {
    @ObservedObject var store: Workspace
    let job: Job
    private var live: Bool { job.status == "planning" && store.waiting }
    private var playing: Bool { store.playing == job.id }
    private var text: String { playing ? store.preview : job.text }
    private var lines: [ActivityLine] { job.status == "planning" && playing ? store.activity : job.activity }
    private var timelineNodes: [TimelineNode] {
        job.status == "planning" && (live || playing) ? store.liveTimeline : store.timeline(for: job.id)
    }
    private var planSteps: [PlanStep] { job.status == "planning" && playing ? store.livePlan : job.plan }
    @State private var planExpanded = true

    var body: some View {
        VStack(alignment: .leading, spacing: 18) {
            // 参考 ChatGPT 样式：用户气泡支持长按菜单与下方紧凑复制按钮。
            VStack(alignment: .trailing, spacing: 6) {
                Text(job.goal).textSelection(.enabled).padding(.horizontal, 16).padding(.vertical, 12)
                    .background(mist, in: .rect(cornerRadius: 22))
                    .contextMenu {
                        Button { UIPasteboard.general.string = job.goal } label: {
                            Label("复制", systemImage: "doc.on.doc")
                        }
                    }
                CopyIcon(text: job.goal, label: "复制问题")
            }.padding(.leading, 40).frame(maxWidth: .infinity, alignment: .trailing)
            HStack(spacing: 8) {
                if live { ProgressView().controlSize(.small) }
                Text(job.model.isEmpty ? "历史记录" : job.model)
                Text("·")
                Text(job.status == "planning" && !live ? "已中断" : (live && (store.prompt != nil || store.searchPrompt != nil) ? "等你选择" : job.label))
            }.font(.footnote).foregroundStyle(.secondary)
            if !planSteps.isEmpty {
                let doneCount = planSteps.filter { $0.status == "done" }.count
                VStack(alignment: .leading, spacing: 6) {
                    Button { planExpanded.toggle() } label: {
                        HStack {
                            Text("执行计划（\(doneCount)/\(planSteps.count)）").font(.footnote.weight(.semibold)).foregroundStyle(ink)
                            Spacer()
                            Text(planExpanded ? "收起" : "展开").font(.caption).foregroundStyle(.secondary)
                        }
                    }.buttonStyle(.plain)
                    if planExpanded {
                        ForEach(Array(planSteps.enumerated()), id: \.offset) { _, s in
                            HStack(alignment: .top, spacing: 8) {
                                Text(s.status == "done" ? "✓" : s.status == "in_progress" ? "▶" : s.status == "skipped" ? "–" : "○")
                                    .font(.caption.bold())
                                    .foregroundStyle(s.status == "done" ? .green : s.status == "in_progress" ? accent : .secondary)
                                Text(s.title).font(.footnote).foregroundStyle(s.status == "done" ? .secondary : ink)
                            }
                        }
                    }
                }.padding(12).background(Color(white: 0.965), in: .rect(cornerRadius: 12))
            }
            if !timelineNodes.isEmpty {
                LiveTimelineList(nodes: timelineNodes, live: live)
            } else {
                ForEach(Array(lines.enumerated()), id: \.offset) { _, line in
                    if !line.text.isEmpty { MarkdownView(content: line.text) }
                    HStack(spacing: 8) {
                        Circle().fill(line.label.hasPrefix("已完成") ? Color.green : Color.secondary).frame(width: 7, height: 7)
                        Text(line.label).font(.subheadline).foregroundStyle(.secondary)
                    }
                }
            }
            if !text.isEmpty { reply }
            if !live && !playing && job.status == "saved" && !job.text.isEmpty {
                let cited = Self.extractCitedPaths(job.text)
                if !cited.isEmpty {
                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: 8) {
                            ForEach(cited, id: \.self) { rel in
                                Button { store.openPathFromReply(rel) } label: {
                                    Label((rel as NSString).lastPathComponent, systemImage: "doc")
                                        .font(.caption).lineLimit(1)
                                        .padding(.horizontal, 10).padding(.vertical, 6)
                                        .background(mist, in: Capsule())
                                }.buttonStyle(.plain)
                            }
                        }
                    }
                }
            }
            if job.status == "failed" {
                Text(job.failure ?? "未能完成这次请求。").foregroundStyle(amber)
            }
            if !live && !playing && !job.active { actions }
        }
    }

    @ViewBuilder private var reply: some View {
        if job.status != "saved" && job.kind == .work && text.hasPrefix("# ") {
            let lines = text.split(separator: "\n").map(String.init)
            Text(String(lines[0].dropFirst(2))).font(.title2.bold()).textSelection(.enabled)
            ForEach(Array(lines.dropFirst().enumerated()), id: \.offset) { _, line in
                HStack(alignment: .firstTextBaseline, spacing: 11) {
                    Image(systemName: "circle").font(.subheadline).foregroundStyle(.secondary)
                    Text(line.hasPrefix("- [ ] ") ? String(line.dropFirst(6)) : line).textSelection(.enabled)
                }
            }
        } else {
            MarkdownView(content: text)
        }
    }

    @ViewBuilder private var actions: some View {
        HStack(spacing: 16) {
            if !job.text.isEmpty {
                CopyIcon(text: job.text, label: "复制回复")
            }
            if job.status == "saved" && !job.text.isEmpty {
                ShareLink(item: job.text) {
                    Image(systemName: "square.and.arrow.up").font(.subheadline).foregroundStyle(.secondary)
                        .accessibilityLabel("分享")
                }
            }
            if job.status != "saved" && job.text.isEmpty {
                Button("重新使用输入") {
                    store.input = job.goal
                }.disabled(store.active != nil || !store.input.isEmpty)
            }
        }.font(.subheadline)
    }

    private static func extractCitedPaths(_ text: String) -> [String] {
        guard let rx = try? NSRegularExpression(pattern: "`([^`\\n]{2,240})`") else { return [] }
        let ns = text as NSString
        var found = [String]()
        for m in rx.matches(in: text, range: NSRange(location: 0, length: ns.length)) {
            let raw = ns.substring(with: m.range(at: 1)).trimmingCharacters(in: .whitespacesAndNewlines)
                .trimmingCharacters(in: CharacterSet(charactersIn: "/"))
            guard !raw.isEmpty, !raw.contains("://"), !raw.hasPrefix(".") else { continue }
            let ext = (raw as NSString).pathExtension
            if !ext.isEmpty && ext.count <= 10 && LocalFolder.segments(raw, root: false) != nil && !found.contains(raw) {
                found.append(raw)
                if found.count >= 6 { break }
            }
        }
        return found
    }
}

private struct CopyIcon: View {
    let text: String
    let label: String
    @State private var copied = false

    var body: some View {
        Button {
            UIPasteboard.general.string = text
            copied = true
            Task {
                try? await Task.sleep(for: .seconds(1.5))
                copied = false
            }
        } label: {
            HStack(spacing: 4) {
                Image(systemName: copied ? "checkmark" : "doc.on.doc")
                if copied { Text("已复制").font(.caption) }
            }.font(.subheadline).foregroundStyle(.secondary)
        }.buttonStyle(.plain).accessibilityLabel(label)
    }
}

private enum MarkdownBlock: Identifiable {
    case heading(Int, String)
    case paragraph(String)
    case code(String, String)
    case table([String], [[String]])
    case list([(String, String)])
    case quote(String)
    case divider

    var id: String {
        switch self {
        case .heading(let l, let t): "h\(l):\(t)"
        case .paragraph(let t): "p:\(t)"
        case .code(let l, let c): "c:\(l):\(c)"
        case .table(let h, let r): "t:\(h.joined()):\(r.count)"
        case .list(let items): "l:\(items.map(\.1).joined())"
        case .quote(let q): "q:\(q)"
        case .divider: "div"
        }
    }
}

struct MarkdownView: View {
    let content: String

    private static func isTableSeparator(_ line: String) -> Bool {
        let stripped = line.trimmingCharacters(in: .whitespaces).trimmingCharacters(in: CharacterSet(charactersIn: "|"))
        guard stripped.contains("-") else { return false }
        let parts = stripped.split(separator: "|", omittingEmptySubsequences: false)
        return !parts.isEmpty && parts.allSatisfy { cell in
            let t = cell.trimmingCharacters(in: .whitespaces)
            return !t.isEmpty && t.contains("-") && t.allSatisfy { $0 == "-" || $0 == ":" }
        }
    }

    private static func splitRow(_ line: String) -> [String] {
        var t = line.trimmingCharacters(in: .whitespaces)
        if t.hasPrefix("|") { t.removeFirst() }
        if t.hasSuffix("|") { t.removeLast() }
        return t.split(separator: "|", omittingEmptySubsequences: false).map { $0.trimmingCharacters(in: .whitespaces) }
    }

    private static func listItem(_ trimmed: String) -> (String, String)? {
        if trimmed.hasPrefix("- [ ] ") { return ("○", String(trimmed.dropFirst(6))) }
        if trimmed.hasPrefix("- [x] ") || trimmed.hasPrefix("- [X] ") { return ("✓", String(trimmed.dropFirst(6))) }
        if trimmed.hasPrefix("- ") || trimmed.hasPrefix("* ") || trimmed.hasPrefix("• ") {
            return ("•", String(trimmed.dropFirst(2)))
        }
        if let dot = trimmed.firstIndex(of: "."), dot > trimmed.startIndex,
           trimmed[..<dot].allSatisfy(\.isNumber) {
            let after = trimmed.index(after: dot)
            if after < trimmed.endIndex, trimmed[after] == " " {
                return (String(trimmed[...dot]), String(trimmed[trimmed.index(after: after)...]))
            }
        }
        return nil
    }

    private static func heading(_ trimmed: String) -> (Int, String)? {
        var level = 0
        for ch in trimmed {
            if ch == "#" { level += 1 } else { break }
        }
        guard (1...4).contains(level) else { return nil }
        let rest = trimmed.dropFirst(level)
        guard rest.first == " " else { return nil }
        return (level, String(rest.dropFirst()))
    }

    private static func parse(_ source: String) -> [MarkdownBlock] {
        let lines = source.replacingOccurrences(of: "\r\n", with: "\n").components(separatedBy: "\n")
        var blocks = [MarkdownBlock]()
        var i = 0
        while i < lines.count {
            let trimmed = lines[i].trimmingCharacters(in: .whitespaces)
            if trimmed.isEmpty { i += 1; continue }
            if trimmed.hasPrefix("```") {
                let lang = String(trimmed.dropFirst(3)).trimmingCharacters(in: .whitespaces)
                i += 1
                var buf = [String]()
                while i < lines.count && !lines[i].trimmingCharacters(in: .whitespaces).hasPrefix("```") {
                    buf.append(lines[i]); i += 1
                }
                if i < lines.count { i += 1 }
                blocks.append(.code(lang, buf.joined(separator: "\n")))
                continue
            }
            if trimmed == "---" || trimmed == "***" || trimmed == "___" {
                blocks.append(.divider); i += 1; continue
            }
            if let (lvl, text) = heading(trimmed) {
                blocks.append(.heading(lvl, text)); i += 1; continue
            }
            if trimmed.contains("|"), i + 1 < lines.count, isTableSeparator(lines[i + 1]) {
                let headers = splitRow(trimmed)
                i += 2
                var rows = [[String]]()
                while i < lines.count {
                    let r = lines[i].trimmingCharacters(in: .whitespaces)
                    if r.isEmpty || !r.contains("|") { break }
                    let cells = splitRow(r)
                    rows.append((0..<headers.count).map { $0 < cells.count ? cells[$0] : "" })
                    i += 1
                }
                blocks.append(.table(headers, rows))
                continue
            }
            if trimmed.hasPrefix(">") {
                var q = [String]()
                while i < lines.count && lines[i].trimmingCharacters(in: .whitespaces).hasPrefix(">") {
                    q.append(String(lines[i].trimmingCharacters(in: .whitespaces).dropFirst()).trimmingCharacters(in: .whitespaces))
                    i += 1
                }
                blocks.append(.quote(q.joined(separator: "\n")))
                continue
            }
            if listItem(trimmed) != nil {
                var items = [(String, String)]()
                while i < lines.count, let item = listItem(lines[i].trimmingCharacters(in: .whitespaces)) {
                    items.append(item); i += 1
                }
                blocks.append(.list(items))
                continue
            }
            var para = [String]()
            while i < lines.count {
                let l = lines[i].trimmingCharacters(in: .whitespaces)
                if l.isEmpty || l.hasPrefix("```") || l.hasPrefix(">") || heading(l) != nil ||
                    listItem(l) != nil || l == "---" || l == "***" || l == "___" ||
                    (l.contains("|") && i + 1 < lines.count && isTableSeparator(lines[i + 1])) {
                    break
                }
                para.append(lines[i]); i += 1
            }
            if !para.isEmpty { blocks.append(.paragraph(para.joined(separator: "\n"))) } else { i += 1 }
        }
        return blocks
    }

    private func inline(_ raw: String) -> Text {
        if let attr = try? AttributedString(
            markdown: raw,
            options: AttributedString.MarkdownParsingOptions(interpretedSyntax: .inlineOnlyPreservingWhitespace)
        ) {
            return Text(attr)
        }
        return Text(raw)
    }

    var body: some View {
        let blocks = Self.parse(content)
        VStack(alignment: .leading, spacing: 10) {
            ForEach(Array(blocks.enumerated()), id: \.offset) { _, block in
                switch block {
                case .heading(let level, let text):
                    inline(text)
                        .font(level == 1 ? .title3.bold() : (level == 2 ? .headline : .subheadline.bold()))
                        .textSelection(.enabled)
                        .padding(.top, 4)
                case .paragraph(let text):
                    inline(text).lineSpacing(6).textSelection(.enabled)
                case .list(let items):
                    VStack(alignment: .leading, spacing: 6) {
                        ForEach(Array(items.enumerated()), id: \.offset) { _, item in
                            HStack(alignment: .firstTextBaseline, spacing: 8) {
                                Text(item.0).foregroundStyle(.secondary).frame(minWidth: 18, alignment: .leading)
                                inline(item.1).lineSpacing(5).textSelection(.enabled)
                            }
                        }
                    }
                case .quote(let text):
                    HStack(alignment: .top, spacing: 10) {
                        RoundedRectangle(cornerRadius: 2).fill(mist).frame(width: 3)
                        inline(text).foregroundStyle(.secondary).lineSpacing(5).textSelection(.enabled)
                    }
                case .divider:
                    Divider()
                case .code(let lang, let code):
                    VStack(alignment: .leading, spacing: 0) {
                        HStack {
                            Text(lang.isEmpty ? "text" : lang).font(.caption.monospaced()).foregroundStyle(.secondary)
                            Spacer()
                            Button("复制") { UIPasteboard.general.string = code }
                                .font(.caption).foregroundStyle(accent)
                        }.padding(.horizontal, 12).padding(.vertical, 6)
                        Divider()
                        ScrollView(.horizontal, showsIndicators: false) {
                            Text(code).font(.footnote.monospaced()).textSelection(.enabled).padding(12)
                        }
                    }.background(mist.opacity(0.65), in: .rect(cornerRadius: 12))
                case .table(let headers, let rows):
                    let widths: [CGFloat] = headers.indices.map { col in
                        let maxLen = max(headers[col].count, rows.map { $0[col].count }.max() ?? 0)
                        if maxLen <= 3 { return 48 }
                        if maxLen <= 8 { return 90 }
                        if maxLen <= 16 { return 140 }
                        if maxLen <= 28 { return 200 }
                        return 250
                    }
                    ScrollView(.horizontal, showsIndicators: true) {
                        VStack(alignment: .leading, spacing: 0) {
                            HStack(spacing: 0) {
                                ForEach(headers.indices, id: \.self) { col in
                                    inline(headers[col]).font(.footnote.bold())
                                        .frame(width: widths[col], alignment: .leading)
                                        .padding(.horizontal, 10).padding(.vertical, 8)
                                }
                            }.background(mist.opacity(0.75))
                            ForEach(rows.indices, id: \.self) { r in
                                Divider()
                                HStack(spacing: 0) {
                                    ForEach(headers.indices, id: \.self) { col in
                                        inline(rows[r][col]).font(.footnote).textSelection(.enabled)
                                            .frame(width: widths[col], alignment: .leading)
                                            .padding(.horizontal, 10).padding(.vertical, 8)
                                    }
                                }
                            }
                        }
                    }.overlay(RoundedRectangle(cornerRadius: 12).stroke(mist, lineWidth: 1))
                        .clipShape(.rect(cornerRadius: 12))
                }
            }
        }
    }
}

private struct LiveTimelineList: View {
    let nodes: [TimelineNode]
    let live: Bool

    var body: some View {
        TimelineView(.periodic(from: .now, by: 1)) { context in
            VStack(alignment: .leading, spacing: 8) {
                ForEach(nodes) { node in
                    switch node.kind {
                    case .message:
                        if !node.title.isEmpty { MarkdownView(content: node.title) }
                    case .thought:
                        let ms = node.elapsedMs ?? max(1000, Int(context.date.timeIntervalSince(node.startedAt) * 1000))
                        HStack(spacing: 8) {
                            if node.status == .running && live {
                                ProgressView().controlSize(.mini)
                            } else {
                                Circle().fill(Color.secondary.opacity(0.6)).frame(width: 7, height: 7)
                            }
                            Text(node.status == .running && live ? "思考中 · \(max(1, ms / 1000))s" : "已思考 \(Self.formatMs(ms))")
                                .font(.footnote).foregroundStyle(.secondary)
                        }
                    case .tool:
                        TimelineToolRow(node: node, live: live, now: context.date)
                    }
                }
            }
        }
    }

    static func formatMs(_ ms: Int) -> String {
        if ms < 1000 { return "\(ms)ms" }
        if ms < 10_000 { return String(format: "%.1fs", Double(ms) / 1000.0) }
        return "\(ms / 1000)s"
    }
}

private struct TimelineToolRow: View {
    let node: TimelineNode
    let live: Bool
    let now: Date
    @State private var expanded: Bool

    init(node: TimelineNode, live: Bool, now: Date) {
        self.node = node
        self.live = live
        self.now = now
        _expanded = State(initialValue: node.status != .done)
    }

    var body: some View {
        let ms = node.elapsedMs ?? max(1000, Int(now.timeIntervalSince(node.startedAt) * 1000))
        let dotColor: Color = switch node.status {
        case .done: .green
        case .waitingConfirm: .orange
        case .error: .red
        case .skipped: .secondary
        case .running: accent
        }
        VStack(alignment: .leading, spacing: 6) {
            Button { expanded.toggle() } label: {
                HStack(spacing: 6) {
                    if node.status == .running && live {
                        ProgressView().controlSize(.mini)
                    } else {
                        Circle().fill(dotColor).frame(width: 7, height: 7)
                    }
                    if !node.toolTag.isEmpty {
                        Text(node.toolTag)
                            .font(.caption2.monospaced().weight(.semibold))
                            .foregroundStyle(ink)
                            .padding(.horizontal, 6).padding(.vertical, 2)
                            .background(mist, in: .rect(cornerRadius: 5))
                    }
                    Text(node.title).font(.footnote).foregroundStyle(node.status == .running ? ink : .secondary).lineLimit(1)
                    Spacer()
                    let note = node.status == .running && live ? "\(max(1, ms / 1000))s" : ([node.badge, LiveTimelineList.formatMs(ms)].filter { !$0.isEmpty }.joined(separator: " · "))
                    Text(note).font(.caption2).foregroundStyle(.secondary)
                }
            }.buttonStyle(.plain)
            if expanded && (!node.inputPreview.isEmpty || !node.outputPreview.isEmpty) {
                VStack(alignment: .leading, spacing: 6) {
                    if !node.inputPreview.isEmpty {
                        HStack(alignment: .top, spacing: 8) {
                            Text("IN").font(.caption2.monospaced().bold()).foregroundStyle(.secondary).frame(width: 26, alignment: .leading)
                            Text(node.inputPreview).font(.caption.monospaced()).foregroundStyle(ink).lineLimit(3)
                        }
                    }
                    if !node.outputPreview.isEmpty {
                        if !node.inputPreview.isEmpty { Divider() }
                        HStack(alignment: .top, spacing: 8) {
                            Text("OUT").font(.caption2.monospaced().bold()).foregroundStyle(.secondary).frame(width: 26, alignment: .leading)
                            Text(node.outputPreview).font(.caption.monospaced()).foregroundStyle(.secondary).lineLimit(6)
                        }
                    } else if node.status == .running && live {
                        if !node.inputPreview.isEmpty { Divider() }
                        HStack(spacing: 8) {
                            Text("OUT").font(.caption2.monospaced().bold()).foregroundStyle(.secondary).frame(width: 26, alignment: .leading)
                            Text("正在执行…").font(.caption.monospaced()).foregroundStyle(.secondary)
                        }
                    }
                }.padding(.horizontal, 10).padding(.vertical, 8)
                    .background(Color(white: 0.97), in: .rect(cornerRadius: 10))
                    .overlay(RoundedRectangle(cornerRadius: 10).stroke(mist, lineWidth: 1))
                    .padding(.leading, 14)
            }
        }
    }
}
