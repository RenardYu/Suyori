import SwiftUI
import UniformTypeIdentifiers

struct FolderPicker: View {
    @ObservedObject var store: Workspace
    @State private var presented = false
    var body: some View {
        Button(store.folder == nil ? "选择文件夹" : "更换文件夹") { presented = true }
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
                    if store.folder != nil { Button("断开") { store.folder = nil } }
                } footer: {
                    Text("工作时可在所选文件夹里查文件、读文本或新建 TXT。每次操作前都会询问你。")
                }
                if !message.isEmpty { Text(message).foregroundStyle(.secondary) }
                if store.folder != nil {
                    ForEach(entries) { item in
                        Button {
                            if item.directory { store.folder?.components.append(item.name) }
                            else { preview = item }
                        } label: {
                            Label(item.name, systemImage: item.directory ? "folder" : "doc.text").foregroundStyle(ink)
                        }
                    }
                }
            }
            .navigationDestination(item: $preview) { item in
                if let folder = store.folder { TextPreview(folder: folder, name: item.name) }
            }
            .navigationTitle(store.folder?.title ?? "本机文件").navigationBarTitleDisplayMode(.inline)
            .toolbar {
                if store.folder?.components.isEmpty == false {
                    ToolbarItem(placement: .topBarLeading) {
                        Button("返回") { store.folder?.components.removeLast() }
                    }
                }
                ToolbarItem(placement: .topBarTrailing) { Button("完成") { dismiss() } }
            }
            .task(id: store.folder) {
                entries = []
                message = ""
                guard let folder = store.folder else { return }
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
                } catch { text = "只能预览 32 KiB 以内的 UTF-8 文本，请检查文件和权限。" }
            }
    }
}

struct FileApproval: View {
    @ObservedObject var store: Workspace
    let prompt: FilePrompt
    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text(prompt.label).font(.headline)
            if let folder = store.folder { Text("所在文件夹  " + folder.title).foregroundStyle(.secondary) }
            if prompt.create {
                ScrollView { Text(prompt.content.isEmpty ? "（空文件）" : prompt.content).textSelection(.enabled) }
                    .frame(maxHeight: 200)
                Text("只新建文件，不覆盖同名文件。").font(.footnote)
            } else {
                Text("将" + (prompt.action == "read_text_file" ? "文件正文" : "最多 100 项名称及类型") +
                     "发送给 " + prompt.provider.label + " 继续回答。").font(.footnote)
            }
            HStack(spacing: 16) {
                if store.folder != nil {
                    Button(prompt.create ? "确认新建" : "允许一次") { store.resolve(prompt, allow: true) }
                        .buttonStyle(.borderedProminent)
                }
                FolderPicker(store: store)
                Button("拒绝") { store.resolve(prompt, allow: false) }.foregroundStyle(.secondary)
            }.font(.subheadline)
        }
    }
}
