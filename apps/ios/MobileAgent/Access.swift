import SwiftUI

enum ActivityKind: String, Codable, CaseIterable {
    case chat, work
    var label: String { self == .chat ? "聊天" : "工作" }
}

enum AccessMode: String, CaseIterable {
    case standard, local

    // 旧版两种联网选项统一使用标准权限，离线选项保持不变。
    static func restore(_ value: String?) -> AccessMode {
        value == AccessMode.local.rawValue ? .local : .standard
    }

    var label: String { self == .local ? "仅本机" : "标准权限" }
    var detail: String {
        switch self {
        case .standard: "追问会携带本会话最近的完整问答，保存清单前需确认。"
        case .local: "离线整理清单，暂停聊天和模型查询。"
        }
    }
}

struct AccessSheet: View {
    @ObservedObject var store: Workspace
    @Environment(\.dismiss) private var dismiss
    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 5) {
                    if store.waiting { Text("停止接收后可更改权限。").font(.footnote).padding() }
                    ForEach(AccessMode.allCases, id: \.self) { mode in
                        Button { store.setAccess(mode) } label: {
                            HStack {
                                VStack(alignment: .leading, spacing: 6) {
                                    Text(mode.label).font(.headline).foregroundStyle(ink)
                                    Text(mode.detail).font(.subheadline).foregroundStyle(.secondary)
                                        .fixedSize(horizontal: false, vertical: true)
                                }
                                Spacer()
                                if store.mode == mode { Image(systemName: "checkmark").bold().foregroundStyle(accent) }
                            }.padding(14).background(store.mode == mode ? mist : .clear, in: .rect(cornerRadius: 17))
                                .contentShape(Rectangle())
                        }.buttonStyle(.plain).disabled(store.waiting || store.busy).accessibilityIdentifier("mode-" + mode.rawValue)
                    }
                    Divider().padding(.vertical, 10)
                    Toggle("显示系统分享入口", isOn: $store.sharing).padding(.horizontal, 14).accessibilityIdentifier("sharing")
                    Text("聊天记录和清单草稿保存在本机。分享时由你选择接收方。")
                        .font(.footnote).foregroundStyle(.secondary).padding(14)
                }.padding(16)
            }
            .navigationTitle("权限管理").navigationBarTitleDisplayMode(.inline)
            .toolbar { Button("完成") { dismiss() }.accessibilityIdentifier("done-access") }
        }.presentationDetents([.height(405), .large]).presentationDragIndicator(.visible)
    }
}
