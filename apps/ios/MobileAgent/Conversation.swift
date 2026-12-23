import SwiftUI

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
            Text(job.goal).textSelection(.enabled).padding(.horizontal, 16).padding(.vertical, 12)
                .background(mist, in: .rect(cornerRadius: 22))
                .padding(.leading, 40).frame(maxWidth: .infinity, alignment: .trailing)
            HStack(spacing: 8) {
                if live { ProgressView().controlSize(.small) }
                Text(job.model.isEmpty ? "历史记录" : job.model)
                Text("·")
                Text(job.status == "planning" && !live ? "已中断" : job.label)
            }.font(.footnote).foregroundStyle(.secondary)
            ForEach(Array(lines.enumerated()), id: \.offset) { _, line in
                if !line.text.isEmpty { Text(line.text).lineSpacing(6).textSelection(.enabled) }
                Label(line.label, systemImage: "terminal").font(.subheadline).foregroundStyle(.secondary)
            }
            if !text.isEmpty { reply }
            if live, let prompt = store.prompt { FileApproval(store: store, prompt: prompt) }
            if job.status == "failed" {
                Text(job.failure ?? "旧版未记录具体失败原因。").foregroundStyle(amber)
            }
            if !live && !playing { actions }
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
        if job.active {
            if job.status == "review" {
                Text(store.cloud ? "可直接输入修改意见，确认后保存到本机" : "确认后保存到本机").font(.footnote).foregroundStyle(.secondary)
            } else {
                Text("仅保留已收到的预览。取消后可重新使用输入。").font(.subheadline).foregroundStyle(.secondary)
            }
            HStack(spacing: 20) {
                if job.status == "review" {
                    Button("确认保存") { Task { await store.approve(job.id) } }
                        .buttonStyle(.borderedProminent).buttonBorderShape(.capsule).controlSize(.large)
                        .accessibilityIdentifier("approve")
                }
                Button("取消任务") { Task { await store.cancel(job.id) } }
                    .foregroundStyle(.secondary).accessibilityIdentifier("cancel")
            }.disabled(store.busy)
        } else {
            HStack(spacing: 18) {
                if job.status != "saved" && job.text.isEmpty {
                    Button("重新使用输入") {
                        store.input = job.goal
                    }.disabled(store.active != nil || !store.input.isEmpty)
                }
                if store.sharing && job.status == "saved" {
                    ShareLink(item: job.text) { Label("分享", systemImage: "square.and.arrow.up") }
                }
            }.font(.subheadline)
        }
    }
}
