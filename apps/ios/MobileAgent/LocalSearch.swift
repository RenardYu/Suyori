import Foundation
import Photos

enum LocalSearch: Equatable {
    case files(String)
    case photos(DateInterval)

    init?(tool: String, args: [String: Any], now: Date = Date(), calendar: Calendar = .current) {
        switch tool {
        case "search_files":
            guard let query = args["query"] as? String, args.count == 1 else { return nil }
            self = .files(query)
        case "search_photos":
            guard let days = args["days"] as? Int, (1...31).contains(days),
                  let offset = args["offset"] as? Int, (0...3650).contains(offset), args.count == 2,
                  let end = calendar.date(byAdding: .day, value: 1 - offset, to: calendar.startOfDay(for: now)),
                  let start = calendar.date(byAdding: .day, value: -days, to: end) else { return nil }
            self = .photos(DateInterval(start: start, end: end))
        default: return nil
        }
    }

    var photos: Bool {
        if case .photos = self { return true }
        return false
    }

    var label: String {
        if case .files(let query) = self {
            return query.isEmpty ? "查找文件" : "查找名称包含「" + query + "」的文件"
        }
        return "查找相册中的照片"
    }

    var dates: String {
        guard case .photos(let period) = self else { return "" }
        let format = DateFormatter()
        format.dateFormat = "yyyy-MM-dd"
        let start = format.string(from: period.start), end = format.string(from: period.end.addingTimeInterval(-1))
        return start == end ? start : start + " 至 " + end
    }

    func find(in folder: LocalFolder, provider: Provider) async throws -> SearchHits {
        switch self {
        case .files(let query):
            let scan = Task.detached { try folder.findFiles(query, provider: provider) }
            return try await withTaskCancellationHandler {
                try await scan.value
            } onCancel: {
                scan.cancel()
            }
        case .photos(let period):
            let permission = await PHPhotoLibrary.requestAuthorization(for: .readWrite)
            guard permission == .authorized || permission == .limited else { throw CocoaError(.fileReadNoPermission) }
            try Task.checkCancellation()
            return await Task.detached {
                let options = PHFetchOptions()
                options.predicate = NSPredicate(format: "creationDate >= %@ AND creationDate < %@",
                                                period.start as NSDate, period.end as NSDate)
                options.sortDescriptors = [NSSortDescriptor(key: "creationDate", ascending: false)]
                options.fetchLimit = 101
                options.includeHiddenAssets = false
                let result = PHAsset.fetchAssets(with: .image, options: options)
                let items = result.objects(at: IndexSet(integersIn: 0..<min(100, result.count)))
                return SearchHits(photos: items, limited: permission == .limited, more: result.count > 100, partial: permission == .limited || result.count > 100)
            }.value
        }
    }
}

struct SearchHits {
    var files: [LocalFolder.Review] = []
    var photos: [PHAsset] = []
    var limited = false
    var more = false
    let partial: Bool
    var count: Int { photos.count + files.count }

    func accepts(_ chosen: Set<Int>) -> Bool {
        guard !chosen.isEmpty, chosen.allSatisfy({ (0..<count).contains($0) }) else { return false }
        if photos.isEmpty { return chosen.count == 1 }
        return chosen.allSatisfy { photos[$0].canPerform(.delete) }
    }

    func delete(_ chosen: Set<Int>, provider: Provider) async -> String {
        guard accepts(chosen), let first = chosen.first else { return "changed" }
        if photos.isEmpty {
            let file = files[first]
            let prompt = FilePrompt(action: .delete, name: file.name, content: "", provider: provider)
            return await Task.detached {
                (try? file.source.change(prompt, review: file, destination: nil)) ?? "unverified"
            }.value
        }
        // 重新按标识符读取并核对修改时间，不用原日期条件删除新加入的照片。
        let selected = chosen.map { photos[$0] }
        let ids = selected.map(\.localIdentifier)
        let fresh = PHAsset.fetchAssets(withLocalIdentifiers: ids, options: nil)
        guard fresh.count == selected.count else { return "changed" }
        for i in 0..<fresh.count {
            let asset = fresh.object(at: i)
            guard asset.canPerform(.delete), !asset.isHidden, asset.mediaType == .image,
                  selected.contains(where: { $0.localIdentifier == asset.localIdentifier &&
                      $0.modificationDate == asset.modificationDate }) else { return "changed" }
        }
        do {
            try await PHPhotoLibrary.shared().performChanges { PHAssetChangeRequest.deleteAssets(fresh) }
            let status = PHPhotoLibrary.authorizationStatus(for: .readWrite)
            guard status == .limited || status == .authorized else { return "unverified" }
            return PHAsset.fetchAssets(withLocalIdentifiers: ids, options: nil).count == 0 ? "deleted" : "unverified"
        } catch let error as PHPhotosError where error.code == .userCancelled { return "denied" }
        catch { return "unverified" }
    }
}

struct SearchPrompt: Identifiable {
    let id = UUID()
    let action: LocalSearch
    let folder: LocalFolder
    let hits: SearchHits?
}

extension LocalFolder {
    var location: String {
        ([isDefault ? "默认工作区" : root.lastPathComponent] + components).joined(separator: " / ")
    }

    // 仅搜索可见普通文件，目录和符号链接不能成为删除对象。
    func findFiles(_ query: String, provider: Provider) throws -> SearchHits {
        var queue = [self], index = 0, remaining = 5000
        var files = [Review]()
        var partial = false
        while index < queue.count {
            try Task.checkCancellation()
            let folder = queue[index]
            index += 1
            let items: [Entry]
            do { items = try folder.entries() }
            catch {
                if folder == self { throw error }
                partial = true
                continue
            }
            for item in items {
                try Task.checkCancellation()
                guard remaining > 0 else { return SearchHits(files: files, partial: true) }
                remaining -= 1
                guard item.name == item.name.trimmingCharacters(in: .whitespacesAndNewlines),
                      !item.name.unicodeScalars.contains(where: {
                    CharacterSet.controlCharacters.contains($0) || (0x202A...0x202E).contains($0.value) ||
                        (0x2066...0x2069).contains($0.value)
                }) else { continue }
                if item.directory {
                    guard queue.count < 128 else { partial = true; continue }
                    var child = folder
                    child.components.append(item.name)
                    queue.append(child)
                } else if query.isEmpty || item.name.localizedCaseInsensitiveContains(query) {
                    guard files.count < 100 else { return SearchHits(files: files, partial: true) }
                    let prompt = FilePrompt(action: .delete, name: item.name, content: "", provider: provider)
                    if let review = try? folder.review(prompt) { files.append(review) }
                    else { partial = true }
                }
            }
        }
        return SearchHits(files: files, partial: partial)
    }
}
