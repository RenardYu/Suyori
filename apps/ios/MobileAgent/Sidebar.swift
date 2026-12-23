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
                        entry(.models, "slider.horizontal.3", "模型配置", store.effective?.label ?? "离线整理")
                        entry(.access, "checkmark.shield", "权限管理", store.mode.label)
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
                                Text("所有已结束的聊天和工作记录都会从本机删除，包括最近 30 条以外的记录。")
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
