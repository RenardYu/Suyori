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
                    Text(store.folder.isDefault ? "这里只显示 Suyori 保存的文件。查找手机文件可选择文件夹，查找相册照片可直接在对话里说。" :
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
                } catch { text = "只能预览 32 KiB 以内的 UTF-8 文本，请检查文件和权限。" }
            }
    }
}

struct FileApproval: View {
    @ObservedObject var store: Workspace
    let prompt: FilePrompt
    @State private var review: LocalFolder.Review?
    @State private var destination: LocalFolder?
    @State private var picking = false
    @State private var error: String?

    @State private var allowedFolder: LocalFolder?

    private var accept: String {
        switch prompt.action {
        case .list: "发送列表"
        case .read: "发送正文"
        case .create: "新建文件"
        case .move: "移到这里"
        case .delete: "确认删除"
        case .overwrite: "覆盖文件"
        }
    }
    private var ready: Bool {
        (!prompt.action.existing || (review != nil && review?.source == store.folder)) &&
        (prompt.action != .move || destination != nil)
    }

    private func preview(_ text: String) -> some View {
        Text(text.isEmpty ? "（空文件）" : text).font(.callout).textSelection(.enabled)
            .frame(maxWidth: .infinity, alignment: .leading).padding(10)
            .background(mist, in: .rect(cornerRadius: 10))
    }

    var body: some View {
        if prompt.action == .delete && store.mode != .full && allowedFolder != store.folder {
            Text("允许查找「" + prompt.name + "」？").font(.headline)
            Text("仅在「" + store.folder.title + "」中查找，删除前会再问你。").font(.footnote)
            HStack {
                Button("允许查找") { allowedFolder = store.folder }.buttonStyle(.borderedProminent)
                Button("不查找") { store.resolve(prompt, allow: false) }
                FolderPicker(store: store)
            }.font(.subheadline)
        } else { confirmation }
    }

    private var confirmation: some View {
        VStack(alignment: .leading, spacing: 10) {
            Text(prompt.label + "？").font(.headline)
            Text("工作区  " + store.folder.title).font(.footnote).foregroundStyle(.secondary)
            if prompt.action.existing && review == nil {
                Text(error ?? "正在核对文件…").font(.footnote)
            }
            switch prompt.action {
            case .create:
                preview(prompt.content)
                Text("只新建文件，不覆盖同名文件。").font(.footnote)
            case .overwrite:
                if let original = review?.original {
                    Text("原文（仅本机预览）").font(.footnote)
                    preview(String(decoding: original, as: UTF8.self))
                }
                Text("覆盖后").font(.footnote)
                preview(prompt.content)
            case .delete:
                Text("删除后可能无法恢复。").font(.footnote).foregroundStyle(.red)
            case .move:
                if review != nil {
                    Button(destination.map { "移至  " + $0.title + "  ›" } ?? "选择目标文件夹") { picking = true }
                        .fileImporter(isPresented: $picking, allowedContentTypes: [.folder]) { result in
                            if case .success(let url) = result { destination = LocalFolder(root: url) }
                            else { store.error = "无法访问目标文件夹" }
                        }
                    Text("保留原文件名，遇到同名文件会停止。").font(.footnote)
                }
            case .list, .read:
                Text("将" + (prompt.action == .read ? "文件正文" : "最多 100 项名称及类型") +
                     "发送给 " + prompt.provider.label + " 继续回答。").font(.footnote)
            }
            HStack(spacing: 14) {
                Button(accept) { store.resolve(prompt, allow: true, review: review, destination: destination) }
                    .buttonStyle(.borderedProminent).disabled(!ready)
                    .tint(prompt.action == .delete || prompt.action == .overwrite ? .red : accent)
                Button(prompt.action.writes ? "不" + prompt.action.verb : "不发送") {
                    store.resolve(prompt, allow: false)
                }.foregroundStyle(.secondary)
                FolderPicker(store: store)
            }.font(.subheadline)
        }
        .task(id: store.folder) {
            review = nil
            destination = nil
            error = nil
            guard prompt.action.existing else { return }
            let folder = store.folder
            do {
                let snapshot = try await Task.detached { try folder.review(prompt) }.value
                if !Task.isCancelled { review = snapshot }
            } catch {
                if !Task.isCancelled {
                    self.error = prompt.action == .overwrite ? "请检查文件名和权限。仅支持 32 KiB 以内的 UTF-8 文本。" :
                        "没有找到可操作的文件，请检查文件夹和权限。"
                }
            }
        }
    }
}
