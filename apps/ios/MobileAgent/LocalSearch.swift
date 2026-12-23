import Foundation
import Photos

// 相册查找仍在本机显示缩略图并结束本轮；文件查找改由模型直接调用 search_files。
enum LocalSearch: Equatable {
    case photos(DateInterval)

    init?(tool: String, args: [String: Any], now: Date = Date(), calendar: Calendar = .current) {
        guard tool == "search_photos",
              let days = args["days"] as? Int, (1...31).contains(days),
              let offset = args["offset"] as? Int, (0...3650).contains(offset), args.count == 2,
              let end = calendar.date(byAdding: .day, value: 1 - offset, to: calendar.startOfDay(for: now)),
              let start = calendar.date(byAdding: .day, value: -days, to: end) else { return nil }
        self = .photos(DateInterval(start: start, end: end))
    }

    var period: DateInterval {
        switch self {
        case .photos(let period): return period
        }
    }

    var label: String { "查找相册中的照片" }

    var dates: String {
        let format = DateFormatter()
        format.dateFormat = "yyyy-MM-dd"
        let start = format.string(from: period.start), end = format.string(from: period.end.addingTimeInterval(-1))
        return start == end ? start : start + " 至 " + end
    }

    func find() async throws -> SearchHits {
        let interval = period
        let permission = await PHPhotoLibrary.requestAuthorization(for: .readWrite)
        guard permission == .authorized || permission == .limited else { throw CocoaError(.fileReadNoPermission) }
        try Task.checkCancellation()
        return await Task.detached {
            let options = PHFetchOptions()
            options.predicate = NSPredicate(format: "creationDate >= %@ AND creationDate < %@",
                                            interval.start as NSDate, interval.end as NSDate)
            options.sortDescriptors = [NSSortDescriptor(key: "creationDate", ascending: false)]
            options.fetchLimit = 101
            options.includeHiddenAssets = false
            let result = PHAsset.fetchAssets(with: .image, options: options)
            let items = result.objects(at: IndexSet(integersIn: 0..<min(100, result.count)))
            return SearchHits(photos: items, limited: permission == .limited, more: result.count > 100,
                              partial: permission == .limited || result.count > 100)
        }.value
    }
}

struct SearchHits {
    let photos: [PHAsset]
    let limited: Bool
    let more: Bool
    let partial: Bool
    var count: Int { photos.count }

    func accepts(_ chosen: Set<Int>) -> Bool {
        !chosen.isEmpty && chosen.allSatisfy { photos.indices.contains($0) && photos[$0].canPerform(.delete) }
    }

    func delete(_ chosen: Set<Int>) async -> String {
        guard accepts(chosen) else { return "changed" }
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
    let hits: SearchHits?
}
