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
                        entry(.memory, "brain", "记忆与规则", "管理")
                        entry(.skills, "puzzlepiece.extension", "技能与 MCP", "扩展")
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

struct MemorySheet: View {
    @ObservedObject var store: Workspace
    @Environment(\.dismiss) private var dismiss
    @State private var items = [[String: Any]]()
    @State private var key = ""
    @State private var content = ""
    @State private var kind = "user_rule"
    @State private var status: String?

    var body: some View {
        NavigationStack {
            Form {
                if store.current != nil {
                    Section("当前会话上下文") {
                        Button("手动压缩早期轮次上下文") {
                            Task { status = await store.compactCurrentThread() }
                        }
                    }
                }
                Section("新增记忆或规则") {
                    TextField("简短标识（如 music_dir）", text: $key)
                    TextField("规则或习惯内容", text: $content, axis: .vertical).lineLimit(2...4)
                    Picker("类型", selection: $kind) {
                        Text("用户规则").tag("user_rule")
                        Text("设备记忆").tag("auto_memory")
                    }.pickerStyle(.segmented)
                    Button("保存") {
                        let k = key.trimmingCharacters(in: .whitespacesAndNewlines)
                        let c = content.trimmingCharacters(in: .whitespacesAndNewlines)
                        guard !k.isEmpty, !c.isEmpty else { return }
                        Task {
                            items = await store.saveMemory(key: k, content: c, kind: kind)
                            key = ""; content = ""; status = "已保存"
                        }
                    }.disabled(key.trimmingCharacters(in: .whitespaces).isEmpty || content.trimmingCharacters(in: .whitespaces).isEmpty)
                }
                if let status { Section { Text(status).foregroundStyle(accent) } }
                Section("已保存（\(items.count)）") {
                    ForEach(Array(items.enumerated()), id: \.offset) { _, item in
                        let k = item["key"] as? String ?? ""
                        let c = item["content"] as? String ?? ""
                        HStack {
                            VStack(alignment: .leading, spacing: 4) {
                                Text(k).font(.subheadline.bold())
                                Text(c).font(.footnote).foregroundStyle(.secondary)
                            }
                            Spacer()
                            Button("删除", role: .destructive) {
                                Task { items = await store.deleteMemory(key: k) }
                            }.font(.footnote)
                        }
                    }
                }
            }
            .navigationTitle("记忆与规则").navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .topBarTrailing) { Button("完成") { dismiss() } } }
            .task { items = await store.listMemories() }
        }
    }
}

struct SkillsMcpSheet: View {
    @ObservedObject var store: Workspace
    @Environment(\.dismiss) private var dismiss
    @State private var tab = 0
    @State private var skills = [[String: Any]]()
    @State private var servers = [[String: Any]]()
    @State private var skillName = ""
    @State private var skillDesc = ""
    @State private var skillBody = ""
    @State private var mcpName = ""
    @State private var mcpUrl = ""
    @State private var mcpToken = ""
    @State private var status: String?

    var body: some View {
        NavigationStack {
            Form {
                Picker("分类", selection: $tab) {
                    Text("Skills (\(skills.count))").tag(0)
                    Text("Remote MCP (\(servers.count))").tag(1)
                }.pickerStyle(.segmented)
                if let status { Section { Text(status).foregroundStyle(accent) } }
                if tab == 0 {
                    Section("已安装技能") {
                        ForEach(Array(skills.enumerated()), id: \.offset) { _, s in
                            let name = s["name"] as? String ?? ""
                            let builtin = s["builtin"] as? Bool ?? false
                            HStack {
                                VStack(alignment: .leading, spacing: 3) {
                                    Text(name + (builtin ? " · 内置" : "")).font(.subheadline.bold())
                                    Text(s["description"] as? String ?? "").font(.caption).foregroundStyle(.secondary)
                                }
                                Spacer()
                                if !builtin {
                                    Button("删除", role: .destructive) {
                                        Task { skills = await store.deleteSkill(name: name) }
                                    }.font(.caption)
                                }
                            }
                        }
                    }
                    Section("新建技能") {
                        TextField("英文标识（如 daily-note）", text: $skillName)
                        TextField("一句话说明", text: $skillDesc)
                        TextField("步骤说明（Markdown）", text: $skillBody, axis: .vertical).lineLimit(3...6)
                        Button("保存技能") {
                            Task {
                                skills = await store.saveSkill(name: skillName, description: skillDesc, body: skillBody)
                                skillName = ""; skillDesc = ""; skillBody = ""; status = "已保存技能"
                            }
                        }.disabled(skillName.isEmpty || skillDesc.isEmpty || skillBody.isEmpty)
                    }
                } else {
                    Section("添加公网 HTTPS MCP 服务") {
                        TextField("服务名称（如 notion）", text: $mcpName)
                        TextField("https://...", text: $mcpUrl).textInputAutocapitalization(.never).autocorrectionDisabled()
                        SecureField("可选 Bearer Token", text: $mcpToken)
                        Button("添加并拉取工具") {
                            Task {
                                let (ok, msg, updated) = await store.saveMcpServer(name: mcpName, url: mcpUrl, token: mcpToken)
                                servers = updated; status = msg
                                if ok { mcpName = ""; mcpUrl = ""; mcpToken = "" }
                            }
                        }.disabled(mcpName.isEmpty || mcpUrl.isEmpty)
                    }
                    Section("已连接服务") {
                        ForEach(Array(servers.enumerated()), id: \.offset) { _, s in
                            let name = s["name"] as? String ?? ""
                            let count = (s["tools"] as? [[String: Any]])?.count ?? 0
                            HStack {
                                VStack(alignment: .leading, spacing: 3) {
                                    Text("\(name) · \(count) 个工具").font(.subheadline.bold())
                                    Text(s["url"] as? String ?? "").font(.caption).foregroundStyle(.secondary)
                                }
                                Spacer()
                                Button("移除", role: .destructive) {
                                    Task { servers = await store.deleteMcpServer(name: name) }
                                }.font(.caption)
                            }
                        }
                    }
                }
            }
            .navigationTitle("技能与 MCP").navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .topBarTrailing) { Button("完成") { dismiss() } } }
            .task {
                skills = await store.listSkills()
                servers = await store.listMcpServers()
            }
        }
    }
}
