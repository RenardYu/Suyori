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
        case .ask: "查找照片，查找、读取或更改文件前都问我。"
        case .assisted: "自动查找和列出工作区文件，读取和更改前先问我。"
        case .full: "自动查找照片，自动查找、读取、新建和移动工作区文件。覆盖和删除仍要确认。"
        }
    }

    // 查找和列表可帮我批准；读取、新建、建文件夹和移动仅完全访问自动；覆盖、编辑、删除、批量和打开文件始终确认。
    func allows(_ action: FileAction) -> Bool {
        switch action {
        case .list, .search, .grep, .metadata, .duplicates, .breakdown: self != .ask
        case .read, .readDoc, .create, .folder, .move, .open: self == .full
        case .overwrite, .edit, .delete, .batch: false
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
                Text("仅限已授权的相册和工作区。覆盖和删除始终要你确认。切换对话、工作区或重启后恢复逐次询问。")
                    .font(.footnote).foregroundStyle(.secondary).padding(12)
            }.padding(16)
        }.presentationDetents([.height(420), .large]).presentationDragIndicator(.visible)
            .alert("允许自动读写？", isPresented: $confirmFull) {
                Button("取消", role: .cancel) {}
                Button("允许", role: .destructive) { store.setAccess(.full); dismiss() }
            } message: {
                Text("可自动查找和读取工作区文件并发给模型，也可自动新建文件、建文件夹和移动。覆盖和删除始终单独确认，照片只在本机预览。")
            }
    }
}
