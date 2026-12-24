import SwiftUI

struct Settings: View {
    @ObservedObject var store: Workspace
    @Environment(\.dismiss) private var dismiss
    @State private var path = [Provider]()

    var body: some View {
        NavigationStack(path: $path) {
            ScrollView {
                VStack(alignment: .leading, spacing: 20) {
                    Text("首次添加只需 API Key，之后点名称即可切换。")
                        .font(.subheadline).foregroundStyle(.secondary)
                    VStack(spacing: 0) {
                        ForEach(Provider.allCases) { provider in
                            providerRow(provider)
                            if provider != Provider.allCases.last { Divider().padding(.leading, 68) }
                        }
                    }.background(.white, in: .rect(cornerRadius: 22))
                }.padding(20)
            }
            .background(paper)
            .navigationTitle("选择模型").navigationBarTitleDisplayMode(.inline)
            .toolbar { Button("完成") { dismiss() } }
            .navigationDestination(for: Provider.self) { provider in
                ProfileEditor(store: store, provider: provider) { dismiss() }
            }
        }
        .presentationDetents([.height(path.isEmpty ? 320 : 510), .large])
        .presentationDragIndicator(.visible)
    }

    private func providerRow(_ provider: Provider) -> some View {
        let saved = store.configured.contains(provider)
        return HStack(spacing: 0) {
            Button {
                if saved {
                    store.select(provider)
                    dismiss()
                } else {
                    path.append(provider)
                }
            } label: {
                HStack {
                    let letter = provider == .openai ? "C" : (provider == .deepseek ? "D" : "自")
                    let color: Color = provider == .openai ? accent : (provider == .deepseek ? .blue : .green)
                    let fallbackDesc = provider == .openai ? "OpenAI API" : (provider == .deepseek ? "DeepSeek API" : "OpenAI 兼容 HTTPS 端点")
                    badge(letter, color)
                    description(provider.label, saved ? provider.model : fallbackDesc)
                    if saved {
                        status(store.selected == provider)
                    } else {
                        Label("添加", systemImage: "plus").font(.subheadline.weight(.medium))
                            .padding(.horizontal, 12).padding(.vertical, 8)
                            .foregroundStyle(accent).background(accent.opacity(0.08), in: Capsule())
                    }
                }.padding(.vertical, 16).contentShape(Rectangle())
            }.buttonStyle(.plain).accessibilityIdentifier("choose-" + provider.id)
            if saved {
                Button { path.append(provider) } label: {
                    Image(systemName: "slider.horizontal.3").frame(width: 44, height: 44)
                }.accessibilityLabel("管理" + provider.label).accessibilityIdentifier("edit-" + provider.id)
            }
        }.padding(.leading, 16).padding(.trailing, saved ? 4 : 16)
    }

    private func badge(_ letter: String, _ color: Color) -> some View {
        Text(letter).font(.headline.bold()).foregroundStyle(.white)
            .frame(width: 40, height: 40).background(color, in: .rect(cornerRadius: 13))
    }

    private func description(_ name: String, _ detail: String) -> some View {
        VStack(alignment: .leading, spacing: 4) {
            Text(name).font(.headline)
            Text(detail).font(.caption).foregroundStyle(.secondary)
        }.frame(maxWidth: .infinity, alignment: .leading)
    }

    private func status(_ selected: Bool) -> some View {
        Text(selected ? "✓ 使用中" : "切换").font(.footnote.weight(.medium)).foregroundStyle(accent)
    }
}

private struct ProfileEditor: View {
    @ObservedObject var store: Workspace
    let provider: Provider
    let close: () -> Void
    @State private var draft = ""
    @State private var customURL = Provider.customBaseURL
    @State private var manualModel = ""
    @State private var choice: String?
    @State private var choosing = false
    @FocusState private var enteringKey: Bool
    private var model: String {
        let m = manualModel.trimmingCharacters(in: .whitespacesAndNewlines)
        if provider == .custom, !m.isEmpty { return m }
        return choice ?? provider.model
    }
    private var urlValid: Bool {
        provider != .custom || customURL.trimmingCharacters(in: .whitespacesAndNewlines).hasPrefix("https://")
    }
    private var usable: Bool {
        urlValid && (token.isEmpty ? saved : token.utf8.allSatisfy { (33...126).contains($0) })
    }
    @State private var deleting = false
    @State private var failed = false
    private var saved: Bool { store.configured.contains(provider) }
    private var token: String { draft.trimmingCharacters(in: .whitespacesAndNewlines) }

    var body: some View {
        Form {
            Section {
                if provider == .custom {
                    TextField("Base URL（https://...）", text: $customURL)
                        .textInputAutocapitalization(.never).autocorrectionDisabled()
                }
                SecureField(saved ? "已保存 API Key，留空沿用" : "粘贴 API Key", text: $draft)
                    .textInputAutocapitalization(.never).autocorrectionDisabled()
                    .focused($enteringKey).submitLabel(.done)
                    .onChange(of: token) { _, _ in choice = nil }
                    .accessibilityIdentifier("token")
                if provider == .custom {
                    TextField("模型 ID（留空使用已选模型）", text: $manualModel)
                        .textInputAutocapitalization(.never).autocorrectionDisabled()
                }
                Link(destination: provider.keyPage) {
                    Label("获取 API Key", systemImage: "arrow.up.right.square")
                }
            }
            Section {
                Button {
                    enteringKey = false
                    choosing = true
                } label: {
                    HStack {
                        VStack(alignment: .leading, spacing: 4) {
                            Text("任务模型").font(.caption).foregroundStyle(.secondary)
                            Text(model).font(.subheadline.weight(.medium)).foregroundStyle(.primary)
                        }.foregroundStyle(Color.primary)
                        Spacer()
                        Text("获取可用模型").font(.subheadline).fixedSize()
                        Image(systemName: "chevron.right").font(.caption)
                    }.contentShape(Rectangle())
                }.disabled(!usable).accessibilityIdentifier("fetch-models")
            } footer: {
                VStack(alignment: .leading, spacing: 4) {
                    Text(provider == .openai ? "使用 OpenAI API，费用与 ChatGPT 订阅分开计算。" :
                         "使用 DeepSeek API，按用量计费。")
                    Text("密钥保存在本机钥匙串，用于获取模型和提交任务。")
                }
            }
            if saved {
                Button("移除配置", role: .destructive) { deleting = true }
                    .confirmationDialog("移除 \(provider.label) 配置？", isPresented: $deleting, titleVisibility: .visible) {
                        Button("移除", role: .destructive) {
                            if store.remove(provider) { close() } else { failed = true }
                        }
                    } message: { Text("本机密钥会被删除，任务历史会保留。") }
            }
        }
        .scrollDismissesKeyboard(.interactively)
        .scrollContentBackground(.hidden).background(paper)
        .navigationTitle(provider.label).navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .confirmationAction) {
                Button("保存并使用") {
                    if provider == .custom {
                        UserDefaults.standard.set(customURL.trimmingCharacters(in: .whitespacesAndNewlines), forKey: Provider.customBaseURLKey)
                    }
                    if store.save(token, model: model, for: provider) { close() } else { failed = true }
                }
                .disabled(!usable || (token.isEmpty && model == provider.model && (provider != .custom || customURL == Provider.customBaseURL)))
                .accessibilityIdentifier("save-profile")
            }
        }
        .sheet(isPresented: $choosing) {
            ModelPicker(provider: provider, token: token, selected: model) { choice = $0 }
        }
        .alert("无法更新本机配置，请重试。", isPresented: $failed) { Button("知道了") {} }
    }
}

private struct ModelPicker: View {
    let provider: Provider
    let token: String
    let selected: String
    let choose: (String) -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var query = ""
    @State private var models: [String]?
    @State private var message: String?
    @State private var refresh = 0

    var body: some View {
        NavigationStack {
            Group {
                if let message {
                    ContentUnavailableView {
                        Label("获取失败", systemImage: "exclamationmark.circle")
                    } description: {
                        Text(message)
                    } actions: {
                        Button("重试") { refresh += 1 }
                    }
                } else if let models {
                    if models.isEmpty {
                        ContentUnavailableView("没有找到可选的文本模型", systemImage: "tray",
                                               description: Text("请检查账号权限。"))
                    } else {
                        let matches = models.filter { query.isEmpty || $0.localizedCaseInsensitiveContains(query) }
                        List {
                            Section {
                                ForEach(matches, id: \.self) { id in
                                    Button {
                                        choose(id)
                                        dismiss()
                                    } label: {
                                        HStack {
                                            Text(id).foregroundStyle(Color.primary)
                                            Spacer()
                                            if id == selected { Image(systemName: "checkmark") }
                                        }.contentShape(Rectangle())
                                    }
                                }
                            } header: {
                                Text("来自 \(provider.label)，部分模型可能不支持工具调用。").textCase(nil)
                            }
                        }
                        .overlay { if matches.isEmpty { ContentUnavailableView.search(text: query) } }
                        .searchable(text: $query, placement: .navigationBarDrawer(displayMode: .always), prompt: "搜索模型")
                    }
                } else {
                    ProgressView("正在获取模型…")
                }
            }
            .navigationTitle("可用模型").navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("取消") { dismiss() } }
                ToolbarItem(placement: .primaryAction) {
                    Button("刷新", systemImage: "arrow.clockwise") { refresh += 1 }
                        .disabled(models == nil && message == nil)
                }
            }
            .task(id: refresh) {
                models = nil
                message = nil
                do {
                    let fetched = try await ModelCatalog.load(provider, draft: token)
                    guard !Task.isCancelled else { return }
                    models = fetched.sorted { $0 == selected && $1 != selected }
                } catch {
                    guard !Task.isCancelled else { return }
                    message = (error as? ServiceError)?.errorDescription ?? "无法获取模型，请检查网络后重试。"
                }
            }
        }.tint(accent)
    }
}
