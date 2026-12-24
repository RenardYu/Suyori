import SwiftUI

struct Sidebar: View {
    @ObservedObject var store: Workspace
    let show: (Panel) -> Void
    let close: () -> Void
    @State private var searching = false
    @State private var query = ""
    @State private var clearing = false
    @FocusState private var focused: Bool
    private var version: String { Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? "–" }
    private var build: String { Bundle.main.object(forInfoDictionaryKey: "CFBundleVersion") as? String ?? "–" }
    private var matches: [Job] {
        store.tasks.filter { query.isEmpty || $0.title.localizedCaseInsensitiveContains(query)
                || $0.goal.localizedCaseInsensitiveContains(query) || $0.text.localizedCaseInsensitiveContains(query) }
    }

    var body: some View {
        VStack(spacing: 16) {
            HStack {
                Link(destination: URL(string: "https://github.com/RenardYu/Suyori/releases")!) {
                    HStack(spacing: 10) {
                        Image("Suyori").resizable().scaledToFit().frame(width: 46, height: 46)
                            .clipShape(.rect(cornerRadius: 12)).accessibilityHidden(true)
                        VStack(alignment: .leading, spacing: 4) {
                            Text("Suyori").font(.title3.bold()).lineLimit(1).minimumScaleFactor(0.8)
                            Text("v\(version) · 构建 \(build)  ↗").font(.footnote).foregroundStyle(.secondary)
                        }
                    }
                }.accessibilityLabel("Suyori，查看 GitHub 发布页")
                Spacer()
                Button {
                    query = ""
                    searching.toggle()
                    focused = searching
                } label: {
                    Image(systemName: searching ? "xmark" : "magnifyingglass")
                        .font(.system(size: 20, weight: .medium)).frame(width: 46, height: 46)
                        .background(.white, in: Circle()).shadow(color: .black.opacity(0.09), radius: 16, y: 4)
                }.accessibilityLabel(searching ? "关闭搜索" : "搜索").accessibilityIdentifier("search")
            }
            if searching {
                TextField("搜索最近 30 条", text: $query).focused($focused)
                    .padding(12).background(mist, in: Capsule())
            }
            ScrollView {
                LazyVStack(alignment: .leading, spacing: 0) {
                    if !searching {
                        entry(.models, "slider.horizontal.3", "模型配置", store.effective?.label ?? "选择模型")
                        entry(.access, "checkmark.shield", "操作权限", store.mode.label)
                        entry(.logs, "doc.text.magnifyingglass", "诊断日志", "导出")
                        Divider().padding(.vertical, 18)
                    }
                    Text(searching ? "搜索结果" : "最近记录").font(.footnote).foregroundStyle(.secondary).padding(.bottom, 6)
                    if matches.isEmpty {
                        Text(searching ? "没有匹配的记录" : "暂无记录").foregroundStyle(.secondary).padding(.vertical)
                    }
                    ForEach(matches, id: \.thread) { task in
                        Button {
                            store.open(task)
                            close()
                        } label: {
                            HStack {
                                Text(task.title).lineLimit(1)
                                    .foregroundStyle(store.current == task.thread ? accent : ink)
                                Spacer()
                                if task.active { Text(task.label).font(.caption).foregroundStyle(accent) }
                            }.frame(minHeight: 51).contentShape(Rectangle())
                        }.accessibilityIdentifier("job-" + task.status)
                    }
                    if !searching && store.tasks.contains(where: { !$0.active }) {
                        Button("清空历史") { clearing = true }.font(.footnote).foregroundStyle(.secondary)
                            .padding(.vertical, 14).disabled(store.waiting || store.busy)
                            .confirmationDialog("清空全部历史？", isPresented: $clearing, titleVisibility: .visible) {
                                Button("清空历史", role: .destructive) { Task { await store.clearHistory() } }
                            } message: {
                                Text("所有已结束的对话记录都会从本机删除，包括最近 30 条以外的记录。")
                            }
                    }
                }
            }.scrollDismissesKeyboard(.interactively)
            Button {
                store.open(store.active)
                close()
            } label: {
                Label(store.active == nil ? "新建" : "当前任务", systemImage: store.active == nil ? "square.and.pencil" : "list.bullet.rectangle")
                    .font(.headline).foregroundStyle(.white).padding(.horizontal, 23).frame(height: 52)
                    .background(accent, in: Capsule()).shadow(color: accent.opacity(0.18), radius: 12, y: 6)
            }.frame(maxWidth: .infinity, alignment: .leading)
        }.padding(.horizontal, 24).padding(.vertical, 12).foregroundStyle(ink).buttonStyle(.plain)
    }

    private func entry(_ panel: Panel, _ icon: String, _ label: String, _ value: String) -> some View {
        Button { show(panel) } label: {
            HStack(spacing: 14) {
                Image(systemName: icon).font(.system(size: 21, weight: .medium)).frame(width: 26)
                Text(label).font(.body.weight(.medium))
                Spacer()
                Text(value).font(.footnote).foregroundStyle(.secondary)
            }.frame(minHeight: 56).contentShape(Rectangle())
        }
    }
}

struct DiagnosticsSheet: View {
    @ObservedObject var store: Workspace
    @Environment(\.dismiss) private var dismiss
    @State private var currentOnly: Bool
    @State private var report = "正在读取日志…"
    @State private var loading = true
    @State private var copied = false

    init(store: Workspace) {
        self.store = store
        _currentOnly = State(initialValue: store.current != nil)
    }

    var body: some View {
        NavigationStack {
            VStack(alignment: .leading, spacing: 14) {
                Text("仅包含上下文装配、工具调用与错误分类，已自动剔除 API Key、鉴权头和文件正文，可直接导出排查问题。")
                    .font(.footnote).foregroundStyle(.secondary)
                if store.current != nil {
                    Picker("范围", selection: $currentOnly) {
                        Text("当前对话").tag(true)
                        Text("全部记录").tag(false)
                    }.pickerStyle(.segmented)
                }
                ScrollView {
                    Text(report).font(.caption.monospaced()).textSelection(.enabled)
                        .frame(maxWidth: .infinity, alignment: .leading).padding(12)
                }.background(mist.opacity(0.6), in: .rect(cornerRadius: 12))
                HStack(spacing: 12) {
                    ShareLink(item: report, subject: Text("Suyori 诊断日志")) {
                        Label("导出分享日志", systemImage: "square.and.arrow.up")
                            .frame(maxWidth: .infinity)
                    }.buttonStyle(.borderedProminent).disabled(loading)
                    Button(copied ? "已复制" : "复制") {
                        UIPasteboard.general.string = report
                        copied = true
                    }.buttonStyle(.bordered).disabled(loading)
                }
            }.padding(20)
                .navigationTitle("诊断日志").navigationBarTitleDisplayMode(.inline)
                .toolbar { ToolbarItem(placement: .topBarTrailing) { Button("完成") { dismiss() } } }
                .task(id: currentOnly) {
                    loading = true
                    copied = false
                    do {
                        report = try await store.exportDiagnosticLogs(currentOnly: currentOnly)
                    } catch {
                        report = "无法读取诊断日志，请稍后重试。"
                    }
                    loading = false
                }
        }
    }
}
