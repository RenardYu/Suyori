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
            ForEach(Array(lines.enumerated()), id: \.offset) { _, line in
                if !line.text.isEmpty { Text(line.text).lineSpacing(6).textSelection(.enabled) }
                Label(line.label, systemImage: "terminal").font(.subheadline).foregroundStyle(.secondary)
            }
            if !text.isEmpty { reply }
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
            Text(text).lineSpacing(6).textSelection(.enabled)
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
