import SwiftUI
import UniformTypeIdentifiers

struct FolderPicker: View {
    @ObservedObject var store: Workspace
    @State private var presented = false
    var body: some View {
        Button(store.folder.isDefault ? "选择文件夹" : "更换文件夹") { presented = true }
            .fileImporter(isPresented: $presented, allowedContentTypes: [.folder]) { result in
                if case .success(let url) = result { store.folder = LocalFolder(root: url) }
                else { store.error = "无法访问这个文件夹，请重新选择" }
            }
    }
}

struct FilesView: View {
    @ObservedObject var store: Workspace
    @Environment(\.dismiss) private var dismiss
    @State private var entries = [LocalFolder.Entry]()
    @State private var message = ""
    @State private var preview: LocalFolder.Entry?

    var body: some View {
        NavigationStack {
            List {
                Section {
                    FolderPicker(store: store)
                    if !store.folder.isDefault { Button("恢复默认") { store.resetFolder() } }
                } footer: {
                    Text(store.folder.isDefault ? "Suyori 的私有工作区，模型可在这里查找、读取和整理文件。处理手机里的其他文件请选择所在文件夹，查找相册照片可直接在对话里说。" :
                         "此文件夹仅用于这段对话，重启后恢复默认工作区。")
                }
                if !message.isEmpty { Text(message).foregroundStyle(.secondary) }
                ForEach(entries) { item in
                    Button {
                        if item.directory { store.folder.components.append(item.name) }
                        else { preview = item }
                    } label: {
                        Label(item.name, systemImage: item.directory ? "folder" : "doc.text").foregroundStyle(ink)
                    }
                }
            }
            .navigationDestination(item: $preview) { item in
                TextPreview(folder: store.folder, name: item.name)
            }
            .navigationTitle(store.folder.title).navigationBarTitleDisplayMode(.inline)
            .toolbar {
                if !store.folder.components.isEmpty {
                    ToolbarItem(placement: .topBarLeading) {
                        Button("返回") { store.folder.components.removeLast() }
                    }
                }
                ToolbarItem(placement: .topBarTrailing) { Button("完成") { dismiss() } }
            }
            .task(id: store.folder) {
                entries = []
                message = ""
                let folder = store.folder
                do {
                    let files = try await Task.detached { try folder.entries() }.value
                    guard !Task.isCancelled else { return }
                    entries = files
                    message = entries.isEmpty ? "文件夹为空" : ""
                } catch { if !Task.isCancelled { message = "无法读取，请重新选择文件夹。" } }
            }
        }
    }
}

private struct TextPreview: View {
    let folder: LocalFolder
    let name: String
    @State private var text = "读取中…"
    var body: some View {
        ScrollView {
            Text(text).textSelection(.enabled).frame(maxWidth: .infinity, alignment: .leading).padding()
        }.navigationTitle(name).navigationBarTitleDisplayMode(.inline)
            .task {
                do {
                    let content = try await Task.detached { try folder.read(name) }.value
                    text = content.isEmpty ? "空文件" : content
                } catch { text = "只能预览 64 KiB 以内的 UTF-8 文本，请检查文件和权限。" }
            }
    }
}

struct FileApproval: View {
    @ObservedObject var store: Workspace
    let prompt: FilePrompt

    private var accept: String {
        switch prompt.action {
        case .list, .search, .grep, .metadata, .duplicates, .breakdown: "发送结果"
        case .read, .readDoc: "发送正文"
        case .create: "新建文件"
        case .folder: "新建文件夹"
        case .move: "确认移动"
        case .edit: "应用修改"
        case .overwrite: "覆盖文件"
        case .delete: "确认删除"
        case .batch: "批量执行"
        case .open: "打开文件"
        }
    }

    private func preview(_ text: String) -> some View {
        Text(text.isEmpty ? "（空文件）" : text).font(.callout).textSelection(.enabled)
            .frame(maxWidth: .infinity, alignment: .leading).padding(10)
            .background(mist, in: .rect(cornerRadius: 10))
    }

    private func line(_ title: String, _ value: String) -> some View {
        Text(title + "  " + value).font(.footnote).textSelection(.enabled)
    }

    // 根目录在调用开始时固定，确认内容只展示这次调用的目标，不提供更换文件夹。
    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            Text(prompt.label + "？").font(.headline)
            Text("工作区  " + prompt.folder.location).font(.footnote).foregroundStyle(.secondary)
            switch prompt.action {
            case .list, .search, .grep, .read, .readDoc, .metadata, .duplicates, .breakdown:
                if !prompt.path.isEmpty { line("位置", prompt.path) }
                Text("将" + (prompt.action == .read || prompt.action == .readDoc ? "文件正文/解析文字" : "检索或元数据汇总") +
                     "发送给 " + prompt.provider.label + " 继续处理。").font(.footnote)
            case .batch:
                Text("将依次执行 \(prompt.batchOps.count) 项文件操作：").font(.footnote)
                preview(prompt.batchOps.prefix(10).map { "• \($0.op) \($0.path)" + ($0.to.isEmpty ? "" : " → \($0.to)") }.joined(separator: "\n"))
            case .create:
                line("新建", prompt.path)
                preview(prompt.content)
                Text("只新建文件，不覆盖同名文件。").font(.footnote)
            case .folder:
                line("新建", prompt.path)
                Text("上级文件夹必须已存在。").font(.footnote)
            case .edit:
                line("编辑", prompt.path)
                Text("替换前").font(.footnote)
                preview(prompt.oldText)
                Text("替换后").font(.footnote)
                preview(prompt.newText)
            case .overwrite:
                line("覆盖", prompt.path)
                if let original = prompt.review?.original {
                    Text("原文（仅本机预览）").font(.footnote)
                    preview(String(decoding: original, as: UTF8.self))
                }
                Text("覆盖后").font(.footnote)
                preview(prompt.content)
            case .open:
                line("打开", prompt.path)
                Text("使用系统预览打开或播放此文件，不会把文件内容发送给 " + prompt.provider.label + "。").font(.footnote)
            case .move:
                line("从", prompt.path)
                line("到", prompt.to)
                Text("遇到同名项目会停止，不会覆盖。").font(.footnote)
            case .delete:
                line("删除", prompt.path)
                Text(prompt.review?.directory == true ? "将删除这个空文件夹，可能无法恢复。" : "删除后可能无法恢复。")
                    .font(.footnote).foregroundStyle(.red)
            }
            HStack(spacing: 12) {
                Button(accept) { store.resolve(prompt, allow: true) }
                    .buttonStyle(.borderedProminent)
                    .tint(prompt.action == .delete || prompt.action == .overwrite || prompt.action == .edit || prompt.action == .batch ? .red : accent)
                if !prompt.action.alwaysConfirm {
                    Button("本会话允许") { store.resolve(prompt, allow: true, rememberSession: true) }
                        .foregroundStyle(accent)
                }
                Button(prompt.action == .open ? "不打开" : (prompt.action.writes ? "不" + prompt.action.verb : "不发送")) {
                    store.resolve(prompt, allow: false)
                }.foregroundStyle(.secondary)
            }.font(.subheadline)
        }
    }
}
