import SwiftUI

enum ActivityKind: String, Codable, CaseIterable {
    case chat, work
    var label: String { self == .chat ? "聊天" : "工作" }
}

enum AccessMode: String, CaseIterable {
    case ask, assisted, full

    var label: String {
        switch self {
        case .ask: "请求批准"
        case .assisted: "帮我批准"
        case .full: "完全访问权限"
        }
    }
    var detail: String {
        switch self {
        case .ask: "每次查看或更改文件前都问我。"
        case .assisted: "自动把文件名和类型发给模型，其他操作先问我。"
        case .full: "可把文件名和文本发给模型，也可自动新建 TXT。"
        }
    }

    func allows(_ action: FileAction) -> Bool {
        switch action {
        case .list: self != .ask
        case .read, .create: self == .full
        case .move, .delete, .overwrite: false
        }
    }
}

struct AccessSheet: View {
    @ObservedObject var store: Workspace
    @Environment(\.dismiss) private var dismiss
    @State private var confirmFull = false
    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 4) {
                Text("何时需要你批准？").font(.title3.bold()).padding(12)
                if store.waiting { Text("停止接收后可更改权限。").font(.footnote).padding() }
                ForEach(AccessMode.allCases, id: \.self) { mode in
                    Button {
                        if mode == .full && store.mode != .full { confirmFull = true }
                        else { store.setAccess(mode); dismiss() }
                    } label: {
                        HStack {
                            VStack(alignment: .leading, spacing: 5) {
                                Text(mode.label).font(.headline).foregroundStyle(mode == .full ? amber : ink)
                                Text(mode.detail).font(.subheadline).foregroundStyle(.secondary)
                                    .fixedSize(horizontal: false, vertical: true)
                            }
                            Spacer()
                            if store.mode == mode {
                                Image(systemName: "checkmark").bold().foregroundStyle(mode == .full ? amber : accent)
                            }
                        }.padding(14).background(store.mode == mode ? mist : .clear, in: .rect(cornerRadius: 17))
                            .contentShape(Rectangle())
                    }.buttonStyle(.plain).disabled(store.waiting || store.busy).accessibilityIdentifier("mode-" + mode.rawValue)
                }
                Text("仅限当前工作区。删除、移动和覆盖始终要你确认。切换对话、工作区或重启后恢复逐次询问。")
                    .font(.footnote).foregroundStyle(.secondary).padding(12)
            }.padding(16)
        }.presentationDetents([.height(420), .large]).presentationDragIndicator(.visible)
            .alert("允许自动读写？", isPresented: $confirmFull) {
                Button("取消", role: .cancel) {}
                Button("允许", role: .destructive) { store.setAccess(.full); dismiss() }
            } message: {
                Text("当前工作区里的名称和文本可直接发给模型，也可新建 TXT。切换对话、工作区或重启后恢复逐次询问。")
            }
    }
}
