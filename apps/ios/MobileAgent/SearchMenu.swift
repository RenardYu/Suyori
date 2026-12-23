import Photos
import SwiftUI

struct SearchMenu: View {
    @ObservedObject var store: Workspace
    let request: SearchPrompt
    @State private var selected = Set<Int>()
    @State private var file: Int?

    var body: some View {
        if let hits = request.hits {
            if request.action.photos { photos(hits) }
            else { files(hits) }
        } else {
            Text("允许" + request.action.label + "？").font(.headline)
            Text(request.action.photos ? "按创建日期 · " + request.action.dates :
                    store.folder.title + "及其子文件夹").font(.subheadline)
            Text("结果只在本机显示，删除前会再问你。").font(.footnote).foregroundStyle(.secondary)
            HStack {
                Button("允许查找") { store.resolveSearch(request, allow: true) }.buttonStyle(.borderedProminent)
                Button("不查找") { dismiss() }
                if !request.action.photos { FolderPicker(store: store) }
            }.font(.subheadline)
        }
    }

    private func dismiss() { store.resolveSearch(request, allow: false) }

    @ViewBuilder private func files(_ hits: SearchHits) -> some View {
        if let index = file {
            let item = hits.files[index]
            Text("删除「" + item.name + "」？").font(.headline)
            Text(item.source.location).font(.footnote)
            Text("此操作可能无法恢复。").font(.footnote).foregroundStyle(.red)
            HStack {
                Button("确认删除", role: .destructive) {
                    store.resolveSearch(request, allow: true, selected: [index])
                }.buttonStyle(.borderedProminent)
                Button("返回") { file = nil }
                Button("不删除") { dismiss() }
            }
        } else {
            Text(hits.count == 0 ? "在「" + request.folder.title + "」中没找到匹配文件" :
                    "找到 \(hits.count) 个文件" + (hits.partial ? " · 部分结果" : "")).font(.headline)
            if request.folder.isDefault {
                Text("要找手机里的其他文件，请选择所在文件夹。").font(.footnote).foregroundStyle(.secondary)
            }
            if !hits.files.isEmpty {
                ScrollView {
                    LazyVStack(spacing: 12) {
                        ForEach(hits.files.indices, id: \.self) { index in
                            let item = hits.files[index]
                            HStack {
                                VStack(alignment: .leading) {
                                    Text(item.name).font(.subheadline)
                                    Text(item.source.location).font(.caption).foregroundStyle(.secondary)
                                }
                                Spacer()
                                Button("删除…") { file = index }
                            }
                        }
                    }
                }.frame(maxHeight: 158).fixedSize(horizontal: false, vertical: true)
            }
            HStack {
                FolderPicker(store: store)
                Button("完成") { dismiss() }
            }
        }
    }

    @ViewBuilder private func photos(_ hits: SearchHits) -> some View {
        let available = Set(hits.photos.indices.filter { hits.photos[$0].canPerform(.delete) })
        Text(request.action.dates + " · \(hits.count) 张").font(.headline)
        Text("按创建日期" + (hits.limited ? " · 仅获授权的照片" : "") +
             (hits.more ? " · 仅显示最新 100 张" : "") + " · 删除可能同步到 iCloud")
            .foregroundStyle(.secondary).font(.footnote)
        ScrollView {
            LazyVGrid(columns: Array(repeating: GridItem(.flexible(), spacing: 4), count: 4), spacing: 4) {
                ForEach(hits.photos.indices, id: \.self) { index in
                    Button {
                        if !selected.insert(index).inserted { selected.remove(index) }
                    } label: {
                        PhotoTile(asset: hits.photos[index])
                            .overlay(alignment: .topTrailing) {
                                Image(systemName: !available.contains(index) ? "lock.fill" :
                                        selected.contains(index) ? "checkmark.circle.fill" : "circle")
                                    .foregroundStyle(.white, accent).background(.black.opacity(0.3), in: Circle())
                                    .padding(4)
                            }
                    }.buttonStyle(.plain).disabled(!available.contains(index))
                        .accessibilityLabel("照片 \(index + 1)").accessibilityValue(selected.contains(index) ? "已选" : "未选")
                }
            }
        }.frame(maxHeight: 150).fixedSize(horizontal: false, vertical: true)
        HStack {
            Button(selected == available ? "全不选" : "全选") {
                selected = selected == available ? [] : available
            }.disabled(available.isEmpty)
            Spacer()
            Button("删除所选 (\(selected.count))", role: .destructive) {
                store.resolveSearch(request, allow: true, selected: selected)
            }.buttonStyle(.borderedProminent).disabled(selected.isEmpty)
            Spacer()
            Button(selected.isEmpty ? "完成" : "不删除") { dismiss() }
        }.font(.subheadline)
    }
}

private struct PhotoTile: View {
    let asset: PHAsset
    @State private var image: UIImage?
    @State private var handle: PHImageRequestID?

    var body: some View {
        Color.secondary.opacity(0.12).aspectRatio(1, contentMode: .fit)
            .overlay {
                if let image { Image(uiImage: image).resizable().scaledToFill() }
                else { Image(systemName: "photo").foregroundStyle(.secondary) }
            }.clipShape(.rect(cornerRadius: 8))
            .onAppear {
                let options = PHImageRequestOptions()
                options.isNetworkAccessAllowed = false
                handle = PHImageManager.default().requestImage(for: asset, targetSize: CGSize(width: 240, height: 240),
                    contentMode: .aspectFill, options: options) { preview, _ in
                    if let preview { Task { @MainActor in image = preview } }
                }
            }.onDisappear {
                if let handle { PHImageManager.default().cancelImageRequest(handle) }
            }
    }
}
