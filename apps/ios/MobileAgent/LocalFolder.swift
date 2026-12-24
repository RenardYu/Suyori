import AVFoundation
import CryptoKit
import Foundation
import ImageIO
import PDFKit
import Vision

struct LocalFolder: Equatable {
    let root: URL
    var components: [String] = []
    let isDefault: Bool
    var title: String { components.last ?? (isDefault ? "默认工作区" : root.lastPathComponent) }
    var location: String {
        ([isDefault ? "默认工作区" : root.lastPathComponent] + components).joined(separator: " / ")
    }

    init(root: URL) {
        self.root = root
        isDefault = false
    }

    init(appDirectory: URL) {
        root = appDirectory.appending(path: "workspace", directoryHint: .isDirectory)
        isDefault = true
    }

    struct Entry: Identifiable, Hashable {
        let name: String
        let directory: Bool
        var size = 0
        var modified: Date?
        var id: String { name }
    }

    // 覆盖和删除在提示时留下的快照，执行前在协调块内重新比对。
    struct Review: Equatable {
        let source: LocalFolder
        let path: String
        let directory: Bool
        let volume, number, size: UInt64
        let modified: Date
        let original: Data?
    }

    static let textLimit = 65536
    static let patchLimit = 32768

    // 仅在操作期间持有目录访问权。拒绝符号链接和跨目录名称。
    private func scoped<T>(_ operation: () throws -> T) throws -> T {
        // 默认工作区单独建在应用目录内，不能向上浏览数据库或附件。
        if isDefault {
            var url = root
            try FileManager.default.createDirectory(at: url, withIntermediateDirectories: true)
            let info = try url.resourceValues(forKeys: [.isDirectoryKey, .isSymbolicLinkKey])
            guard info.isDirectory == true, info.isSymbolicLink == false else { throw CocoaError(.fileReadNoPermission) }
            var flags = URLResourceValues()
            flags.isExcludedFromBackup = true
            try url.setResourceValues(flags)
            return try operation()
        }
        let granted = root.startAccessingSecurityScopedResource()
        // 应用自己的临时目录不产生安全作用域，外部目录必须由系统授权。
        guard granted || root.resolvingSymlinksInPath().path.hasPrefix(
            FileManager.default.temporaryDirectory.resolvingSymlinksInPath().path + "/"
        ) else { throw CocoaError(.fileReadNoPermission) }
        defer { if granted { root.stopAccessingSecurityScopedResource() } }
        return try operation()
    }

    private func directory(_ url: URL) throws -> URL {
        var current = url
        for name in components {
            current = try Self.child(current, name)
            let info = try current.resourceValues(forKeys: [.isDirectoryKey, .isSymbolicLinkKey])
            guard info.isDirectory == true, info.isSymbolicLink == false else { throw CocoaError(.fileReadNoPermission) }
        }
        return current
    }

    private func access<T>(writing: Bool = false, _ operation: @escaping (URL) throws -> T) throws -> T {
        try scoped {
            var result: Result<T, Error>?
            var coordinationError: NSError?
            let coordinator = NSFileCoordinator()
            let handler: (URL) -> Void = { url in
                result = Result { try operation(self.directory(url)) }
            }
            if writing { coordinator.coordinate(writingItemAt: root, error: &coordinationError, byAccessor: handler) }
            else { coordinator.coordinate(readingItemAt: root, error: &coordinationError, byAccessor: handler) }
            if let coordinationError { throw coordinationError }
            guard let result else { throw CocoaError(.fileReadUnknown) }
            return try result.get()
        }
    }

    private static func child(_ parent: URL, _ name: String) throws -> URL {
        guard validName(name) else { throw CocoaError(.fileReadInvalidFileName) }
        return parent.appending(component: name)
    }

    // 与 Rust valid_name 一致：可见名称，不含分隔符、控制符和双向控制符。
    static func validName(_ name: String) -> Bool {
        !name.isEmpty && name.utf8.count <= 255 && name == name.trimmingCharacters(in: .whitespacesAndNewlines) &&
            !name.hasPrefix(".") && !name.contains("/") && !name.contains("\\") && !name.contains(":") &&
            !name.unicodeScalars.contains {
                $0.properties.generalCategory == .control || (0x202A...0x202E).contains($0.value) ||
                    (0x2066...0x2069).contains($0.value)
            }
    }

    // 相对路径按 / 分段，空串只在允许时表示范围根目录。
    static func segments(_ path: String, root: Bool) -> [String]? {
        if path.isEmpty { return root ? [] : nil }
        let parts = path.split(separator: "/", omittingEmptySubsequences: false).map(String.init)
        guard path.utf8.count <= 1024, parts.count <= 32, parts.allSatisfy(validName) else { return nil }
        return parts
    }

    private static func parts(_ path: String, root: Bool) throws -> [String] {
        guard let parts = segments(path, root: root) else { throw FileFailure.unsupported }
        return parts
    }

    private enum Node { case file, folder }

    // 不跟随符号链接；不存在时返回 nil，符号链接和特殊文件一律拒绝。
    private static func node(_ url: URL) throws -> Node? {
        let type: FileAttributeType?
        do { type = try FileManager.default.attributesOfItem(atPath: url.path)[.type] as? FileAttributeType }
        catch CocoaError.fileReadNoSuchFile { return nil }
        catch CocoaError.fileNoSuchFile { return nil }
        if type == .typeRegular { return .file }
        if type == .typeDirectory { return .folder }
        throw FileFailure.unsupported
    }

    // 逐段解析。途经各层必须是真实目录，末段可以不存在。
    private static func resolve(_ base: URL, _ parts: [String]) throws -> (URL, Node?) {
        var url = base
        var found: Node? = .folder
        for name in parts {
            guard found == .folder else { throw found == nil ? FileFailure.notFound : FileFailure.unsupported }
            url = try child(url, name)
            found = try node(url)
        }
        return (url, found)
    }

    private static let keys: [URLResourceKey] = [.isDirectoryKey, .isRegularFileKey, .isSymbolicLinkKey,
                                                 .fileSizeKey, .contentModificationDateKey]

    // 只列可见的普通文件和目录，跳过符号链接、隐藏项和无法按路径引用的名称。
    private static func list(_ url: URL) throws -> [Entry] {
        let items = try FileManager.default.contentsOfDirectory(at: url, includingPropertiesForKeys: keys,
                                                                options: .skipsHiddenFiles)
        return items.compactMap { item -> Entry? in
            let name = item.lastPathComponent
            guard validName(name), let values = try? item.resourceValues(forKeys: Set(keys)),
                  values.isSymbolicLink == false else { return nil }
            if values.isDirectory == true {
                return Entry(name: name, directory: true, modified: values.contentModificationDate)
            }
            guard values.isRegularFile == true else { return nil }
            return Entry(name: name, directory: false, size: values.fileSize ?? 0, modified: values.contentModificationDate)
        }.sorted {
            if $0.directory != $1.directory { return $0.directory }
            let left = $0.name.lowercased(), right = $1.name.lowercased()
            return left == right ? $0.name < $1.name : left < right
        }
    }

    private static let stamp: DateFormatter = {
        let format = DateFormatter()
        format.locale = Locale(identifier: "en_US_POSIX")
        format.dateFormat = "yyyy-MM-dd HH:mm"
        return format
    }()

    private static func describe(_ entry: Entry, path: String? = nil) -> [String: Any] {
        var item = [String: Any]()
        if let path { item["path"] = path } else { item["name"] = entry.name }
        item["directory"] = entry.directory
        if !entry.directory { item["size"] = entry.size }
        if let modified = entry.modified { item["modified"] = stamp.string(from: modified) }
        return item
    }

    private static func join(_ base: String, _ name: String) -> String { base.isEmpty ? name : base + "/" + name }

    // 按路径比较，忽略目录 URL 末尾的斜杠。
    private static func same(_ left: URL?, _ right: URL?) -> Bool {
        left?.standardizedFileURL.path == right?.standardizedFileURL.path
    }

    // 读取前 limit 字节，多读一字节判断是否截断。
    private static func head(_ url: URL, _ limit: Int) throws -> (Data, Bool) {
        let handle = try FileHandle(forReadingFrom: url)
        defer { try? handle.close() }
        var data = Data()
        while data.count <= limit, let chunk = try handle.read(upToCount: limit + 1 - data.count), !chunk.isEmpty {
            data.append(chunk)
        }
        let truncated = data.count > limit
        return (truncated ? Data(data.prefix(limit)) : data, truncated)
    }

    // 截断点落在多字节字符中间时去掉不完整的尾部。
    static func trimPartial(_ data: Data) -> Data {
        let bytes = [UInt8](data.suffix(4))
        var back = 0
        while back < bytes.count, back < 3, bytes[bytes.count - 1 - back] & 0xC0 == 0x80 { back += 1 }
        guard back < bytes.count else { return data }
        let lead = bytes[bytes.count - 1 - back]
        let need = lead >= 0xF0 ? 4 : lead >= 0xE0 ? 3 : lead >= 0xC0 ? 2 : 1
        return need > back + 1 ? Data(data.dropLast(back + 1)) : data
    }

    private static func text(_ data: Data) -> String? {
        guard !data.contains(0) else { return nil }
        return String(data: data, encoding: .utf8)
    }

    private static func payload(_ content: String) throws -> Data {
        let data = Data(content.utf8)
        guard data.count <= textLimit else { throw FileFailure.tooLarge }
        guard !data.contains(0) else { throw FileFailure.notText }
        return data
    }
}

// 文件界面使用的浏览接口。
extension LocalFolder {
    func entries() throws -> [Entry] {
        try access { try Self.list($0) }
    }

    func read(_ path: String) throws -> String {
        let parts = try Self.parts(path, root: false)
        return try access { base in
            let (url, node) = try Self.resolve(base, parts)
            guard node == .file else { throw FileFailure.notFound }
            let (data, truncated) = try Self.head(url, Self.textLimit)
            guard !truncated else { throw FileFailure.tooLarge }
            guard let text = Self.text(data) else { throw FileFailure.notText }
            return text
        }
    }
}

// 模型工具的执行入口，全部相对当前范围根目录（root + components）。
extension LocalFolder {
    private func snapshot(_ url: URL, path: String, text: Bool) throws -> Review {
        let attributes = try FileManager.default.attributesOfItem(atPath: url.path)
        let type = attributes[.type] as? FileAttributeType
        guard type == .typeRegular || type == .typeDirectory,
              let volume = attributes[.systemNumber] as? NSNumber,
              let number = attributes[.systemFileNumber] as? NSNumber,
              let size = attributes[.size] as? NSNumber,
              let modified = attributes[.modificationDate] as? Date else { throw FileFailure.unsupported }
        // 大小写不敏感的卷上，名称必须与实际一致。
        guard try url.resourceValues(forKeys: [.nameKey]).name == url.lastPathComponent else { throw FileFailure.notFound }
        let directory = type == .typeDirectory
        var original: Data?
        if text {
            guard !directory else { throw FileFailure.unsupported }
            let (data, truncated) = try Self.head(url, Self.textLimit)
            guard !truncated else { throw FileFailure.tooLarge }
            guard Self.text(data) != nil else { throw FileFailure.notText }
            original = data
        }
        return Review(source: self, path: path, directory: directory, volume: volume.uint64Value,
                      number: number.uint64Value, size: size.uint64Value, modified: modified, original: original)
    }

    func review(_ prompt: FilePrompt) throws -> Review {
        guard prompt.action.reviewed else { throw FileFailure.unsupported }
        let parts = try Self.parts(prompt.path, root: false)
        return try access { base in
            let (url, node) = try Self.resolve(base, parts)
            guard node != nil else { throw FileFailure.notFound }
            let review = try self.snapshot(url, path: prompt.path, text: prompt.action == .overwrite || prompt.action == .edit)
            if review.directory {
                guard prompt.action == .delete else { throw FileFailure.unsupported }
                guard try FileManager.default.contentsOfDirectory(atPath: url.path).isEmpty else { throw FileFailure.notEmpty }
            }
            return review
        }
    }

    // 先定位再协调具体条目；协调块内重新逐段解析，期间被替换则返回 changed。
    private func coordinate(_ parts: [String], _ options: NSFileCoordinator.WritingOptions, to other: [String]? = nil,
                            _ operation: @escaping (URL, URL?, NSFileCoordinator) throws -> FileReceipt) throws -> FileReceipt {
        try scoped {
            let url = try Self.resolve(directory(root), parts).0
            let target = try other.map { try Self.resolve(directory(root), $0).0 }
            let coordinator = NSFileCoordinator()
            var failure: NSError?
            var result: Result<FileReceipt, Error>?
            let run: (URL, URL?) -> Void = { first, second in
                result = Result {
                    guard Self.same(first, url), Self.same(second, target),
                          try Self.same(Self.resolve(self.directory(self.root), parts).0, url),
                          try Self.same(other.map { try Self.resolve(self.directory(self.root), $0).0 }, target)
                    else { throw FileFailure.changed }
                    return try operation(url, target, coordinator)
                }
            }
            if let target {
                coordinator.coordinate(writingItemAt: url, options: options, writingItemAt: target, options: [],
                                       error: &failure) { run($0, $1) }
            } else {
                coordinator.coordinate(writingItemAt: url, options: options, error: &failure) { run($0, nil) }
            }
            if let failure { throw failure }
            guard let result else { throw FileFailure.unavailable }
            return try result.get()
        }
    }

    func perform(_ prompt: FilePrompt) -> FileReceipt {
        do { return try execute(prompt) }
        catch { return FileReceipt(error: FileFailure(error)) }
    }

    private func execute(_ prompt: FilePrompt) throws -> FileReceipt {
        let path = prompt.path
        switch prompt.action {
        case .list:
            let parts = try Self.parts(path, root: true)
            return try access { base in
                let (url, node) = try Self.resolve(base, parts)
                guard node == .folder else { throw node == nil ? FileFailure.notFound : FileFailure.unsupported }
                let visible = try Self.list(url).filter { Self.segments(Self.join(path, $0.name), root: false) != nil }
                let filtered = visible.filter { Self.matchesKind($0.name, directory: $0.directory, kind: prompt.kind) }
                let folderCount = filtered.filter(\.directory).count
                let fileCount = filtered.count - folderCount
                let totalSize = filtered.reduce(0) { $0 + ($1.directory ? 0 : $1.size) }
                let desc = prompt.order == "desc"
                let sorted = filtered.sorted { lhs, rhs in
                    if lhs.directory != rhs.directory { return lhs.directory }
                    let cmp: ComparisonResult
                    switch prompt.sort {
                    case "modified":
                        let a = lhs.modified?.timeIntervalSince1970 ?? 0
                        let b = rhs.modified?.timeIntervalSince1970 ?? 0
                        cmp = a == b ? lhs.name.localizedCaseInsensitiveCompare(rhs.name) : (a < b ? .orderedAscending : .orderedDescending)
                    case "size":
                        let a = lhs.directory ? -1 : lhs.size
                        let b = rhs.directory ? -1 : rhs.size
                        cmp = a == b ? lhs.name.localizedCaseInsensitiveCompare(rhs.name) : (a < b ? .orderedAscending : .orderedDescending)
                    default:
                        cmp = lhs.name.localizedCaseInsensitiveCompare(rhs.name)
                    }
                    return desc ? cmp == .orderedDescending : cmp == .orderedAscending
                }
                let start = min(max(0, prompt.offset), sorted.count)
                let end = min(start + max(1, min(200, prompt.limit)), sorted.count)
                let page = Array(sorted[start..<end])
                let hasMore = end < sorted.count
                var body: [String: Any] = [
                    "path": path,
                    "total": sorted.count,
                    "files": fileCount,
                    "folders": folderCount,
                    "total_size": totalSize,
                    "offset": start,
                    "limit": prompt.limit,
                    "returned": page.count,
                    "has_more": hasMore,
                    "truncated": hasMore,
                    "sort": prompt.sort,
                    "order": prompt.order,
                    "entries": page.map { Self.describe($0) }
                ]
                if hasMore { body["next_offset"] = end }
                return FileReceipt(body, count: sorted.count)
            }
        case .search:
            let parts = try Self.parts(path, root: true)
            return try access { base in
                let (url, node) = try Self.resolve(base, parts)
                guard node == .folder else { throw node == nil ? FileFailure.notFound : FileFailure.unsupported }
                return try Self.search(
                    url, path: path, query: prompt.query, kind: prompt.kind,
                    modifiedWithinDays: prompt.modifiedWithinDays, sort: prompt.sort,
                    offset: prompt.offset, limit: prompt.limit
                )
            }
        case .grep:
            let parts = try Self.parts(path, root: true)
            return try access { base in
                let (url, node) = try Self.resolve(base, parts)
                guard node == .folder else { throw node == nil ? FileFailure.notFound : FileFailure.unsupported }
                return try Self.grep(
                    url, path: path, pattern: prompt.pattern, regex: prompt.useRegex,
                    caseSensitive: prompt.caseSensitive, fileGlob: prompt.fileGlob, maxMatches: prompt.maxMatches
                )
            }
        case .readDoc:
            let parts = try Self.parts(path, root: false)
            return try access { base in
                let (url, node) = try Self.resolve(base, parts)
                guard node == .file else { throw node == nil ? FileFailure.notFound : FileFailure.unsupported }
                return try Self.readDocument(url, path: path, page: prompt.docPage, maxChars: prompt.maxChars, ocr: prompt.ocr)
            }
        case .metadata:
            let parts = try Self.parts(path, root: false)
            return try access { base in
                let (url, node) = try Self.resolve(base, parts)
                guard node == .file else { throw node == nil ? FileFailure.notFound : FileFailure.unsupported }
                return Self.inspectMetadata(url, path: path)
            }
        case .duplicates:
            let parts = try Self.parts(path, root: true)
            return try access { base in
                let (url, node) = try Self.resolve(base, parts)
                guard node == .folder else { throw node == nil ? FileFailure.notFound : FileFailure.unsupported }
                return try Self.findDuplicates(url, path: path, kind: prompt.kind, minSize: prompt.minSizeBytes, limit: prompt.limit)
            }
        case .breakdown:
            let parts = try Self.parts(path, root: true)
            return try access { base in
                let (url, node) = try Self.resolve(base, parts)
                guard node == .folder else { throw node == nil ? FileFailure.notFound : FileFailure.unsupported }
                return try Self.storageBreakdown(url, path: path, topN: prompt.topN)
            }
        case .batch:
            return try performBatch(prompt.batchOps)
        case .read:
            let parts = try Self.parts(path, root: false)
            return try access { base in
                let (url, node) = try Self.resolve(base, parts)
                guard node == .file else { throw node == nil ? FileFailure.notFound : FileFailure.unsupported }
                let size = (try FileManager.default.attributesOfItem(atPath: url.path)[.size] as? NSNumber)?.intValue ?? 0
                let (raw, truncated) = try Self.head(url, Self.textLimit)
                guard let text = Self.text(truncated ? Self.trimPartial(raw) : raw) else { throw FileFailure.notText }
                let lines = text.isEmpty ? [String]() : text.components(separatedBy: "\n")
                let totalLines = lines.count
                let from = max(0, prompt.startLine - 1)
                let slice = from >= totalLines ? [String]() : Array(lines[from..<min(from + prompt.maxLines, totalLines)])
                let endLine = slice.isEmpty ? from : from + slice.count
                let hasMore = endLine < totalLines || truncated
                return FileReceipt([
                    "path": path,
                    "text": slice.joined(separator: "\n"),
                    "start_line": prompt.startLine,
                    "end_line": endLine,
                    "total_lines": totalLines,
                    "has_more": hasMore,
                    "size": max(size, raw.count),
                    "truncated": truncated || hasMore
                ])
            }
        case .open:
            let parts = try Self.parts(path, root: false)
            return try access { base in
                let (url, node) = try Self.resolve(base, parts)
                guard node == .file else { throw node == nil ? FileFailure.notFound : FileFailure.unsupported }
                let previewDir = FileManager.default.temporaryDirectory
                    .appending(path: "suyori-preview", directoryHint: .isDirectory)
                    .appending(path: UUID().uuidString, directoryHint: .isDirectory)
                try FileManager.default.createDirectory(at: previewDir, withIntermediateDirectories: true)
                let copy = previewDir.appending(component: url.lastPathComponent)
                try FileManager.default.copyItem(at: url, to: copy)
                return FileReceipt(["status": "opened", "path": path], previewURL: copy)
            }
        case .create:
            let parts = try Self.parts(path, root: false)
            let data = try Self.payload(prompt.content)
            return try access(writing: true) { base in
                let (url, node) = try Self.resolve(base, parts)
                guard node == nil else { throw FileFailure.exists }
                do { try data.write(to: url, options: .withoutOverwriting) }
                catch CocoaError.fileWriteFileExists { throw FileFailure.exists }
                guard try Self.node(url) == .file, try Self.head(url, Self.textLimit) == (data, false) else {
                    throw FileFailure.unverified
                }
                return FileReceipt(["status": "created", "path": path])
            }
        case .folder:
            let parts = try Self.parts(path, root: false)
            return try access(writing: true) { base in
                let (url, node) = try Self.resolve(base, parts)
                guard node == nil else { throw FileFailure.exists }
                do { try FileManager.default.createDirectory(at: url, withIntermediateDirectories: false) }
                catch CocoaError.fileWriteFileExists { throw FileFailure.exists }
                guard try Self.node(url) == .folder else { throw FileFailure.unverified }
                return FileReceipt(["status": "folder_created", "path": path])
            }
        case .edit:
            let parts = try Self.parts(path, root: false)
            guard let review = prompt.review, review.source == self, review.path == path, !review.directory,
                  let originalData = review.original, let original = Self.text(originalData) else {
                throw FileFailure.changed
            }
            guard let firstRange = original.range(of: prompt.oldText) else { throw FileFailure.notFoundInFile }
            if original[firstRange.upperBound...].range(of: prompt.oldText) != nil {
                throw FileFailure.ambiguousMatch
            }
            var updated = original
            updated.replaceSubrange(firstRange, with: prompt.newText)
            let data = try Self.payload(updated)
            return try coordinate(parts, .forReplacing) { url, _, _ in
                guard (try? self.snapshot(url, path: path, text: true)) == review else { throw FileFailure.changed }
                try data.write(to: url, options: .atomic)
                guard try Self.head(url, Self.textLimit) == (data, false) else { throw FileFailure.unverified }
                return FileReceipt(["status": "edited", "path": path])
            }
        case .overwrite:
            let parts = try Self.parts(path, root: false)
            let data = try Self.payload(prompt.content)
            guard let review = prompt.review, review.source == self, review.path == path, !review.directory else {
                throw FileFailure.changed
            }
            return try coordinate(parts, .forReplacing) { url, _, _ in
                guard (try? self.snapshot(url, path: path, text: true)) == review else { throw FileFailure.changed }
                try data.write(to: url, options: .atomic)
                guard try Self.head(url, Self.textLimit) == (data, false) else { throw FileFailure.unverified }
                return FileReceipt(["status": "overwritten", "path": path])
            }
        case .delete:
            let parts = try Self.parts(path, root: false)
            guard let review = prompt.review, review.source == self, review.path == path else { throw FileFailure.changed }
            return try coordinate(parts, .forDeleting) { url, _, _ in
                guard (try? self.snapshot(url, path: path, text: false)) == review else { throw FileFailure.changed }
                if review.directory {
                    // rmdir 只删除空文件夹，核对与删除之间不会误删新加入的内容。
                    guard rmdir(url.path) == 0 else {
                        throw errno == ENOTEMPTY || errno == EEXIST ? FileFailure.notEmpty : FileFailure.unavailable
                    }
                } else {
                    try FileManager.default.removeItem(at: url)
                }
                guard try Self.node(url) == nil else { throw FileFailure.unverified }
                return FileReceipt(["status": "deleted", "path": path])
            }
        case .move:
            let from = try Self.parts(path, root: false), to = try Self.parts(prompt.to, root: false)
            guard prompt.to != path, !prompt.to.hasPrefix(path + "/") else { throw FileFailure.unsupported }
            return try coordinate(from, .forMoving, to: to) { source, target, coordinator in
                guard let target else { throw FileFailure.unavailable }
                guard try Self.node(source) != nil else { throw FileFailure.notFound }
                guard try Self.node(target) == nil else { throw FileFailure.exists }
                coordinator.item(at: source, willMoveTo: target)
                do { try FileManager.default.moveItem(at: source, to: target) }
                catch CocoaError.fileWriteFileExists { throw FileFailure.exists }
                coordinator.item(at: source, didMoveTo: target)
                guard try Self.node(target) != nil, try Self.node(source) == nil else { throw FileFailure.unverified }
                return FileReceipt(["status": "moved", "path": path, "to": prompt.to])
            }
        }
    }

    private static let kinds: [String: Set<String>] = [
        "audio": ["mp3", "flac", "m4a", "aac", "wav", "ogg", "opus", "wma", "ape", "aiff", "alac", "mid",
                  "mflac", "mflac0", "mgg", "mgg0", "mgg1", "mgg2", "qmc0", "qmc2", "qmc3", "qmcflac",
                  "qmcogg", "kgm", "kgma", "kwm", "ncm", "uc"],
        "image": ["jpg", "jpeg", "png", "gif", "webp", "heic", "heif", "bmp", "dng", "avif", "svg",
                  "tif", "tiff", "raw", "arw", "cr2", "nef"],
        "video": ["mp4", "mov", "m4v", "mkv", "avi", "webm", "3gp", "flv", "ts"],
        "document": ["txt", "md", "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "csv", "json", "rtf",
                     "epub", "mobi", "azw3", "pages", "numbers", "key", "wps", "et", "dps", "log", "xml",
                     "yaml", "yml", "toml", "ini", "html", "htm", "css", "js", "ts", "py", "rs", "kt",
                     "java", "swift", "c", "cpp", "h", "sh", "sql"],
    ]

    private static let aliases: [String: [String]] = [
        "音乐": ["music", "qqmusic", "netease", "cloudmusic", "song", "audio"],
        "歌曲": ["song", "music", "qqmusic", "netease", "audio"],
        "微信": ["wechat", "micromsg", "weixin"],
        "下载": ["download", "downloads"],
        "截图": ["screenshot", "screenshots"],
        "照片": ["dcim", "pictures", "camera", "photo"],
        "图片": ["pictures", "dcim", "images", "screenshots"],
        "视频": ["movies", "video", "dcim"],
        "文档": ["documents", "docs", "download"],
    ]

    private static func matchesKind(_ name: String, directory: Bool, kind: String) -> Bool {
        switch kind {
        case "any": return true
        case "folder": return directory
        default:
            let ext = (name as NSString).pathExtension.lowercased()
            return !directory && kinds[kind]?.contains(ext) == true
        }
    }

    // 广度优先多关键词与路径相关性召回：最多检查 10000 项、512 个文件夹，支持时间筛选、排序与分页。
    private static func search(
        _ start: URL, path: String, query: String, kind: String,
        modifiedWithinDays: Int, sort: String, offset: Int, limit: Int
    ) throws -> FileReceipt {
        let trimmed = query.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        let tokenGroups: [[String]] = trimmed.isEmpty ? [] : trimmed.split(whereSeparator: \.isWhitespace).map { tok in
            let s = String(tok)
            return [s] + (aliases[s] ?? [])
        }
        let cutoff = modifiedWithinDays > 0 ? Date().addingTimeInterval(-Double(modifiedWithinDays) * 86400) : nil
        struct Hit { let path: String; let entry: Entry; let score: Int }

        var queue = [(start, path)], index = 0, scanned = 0, totalMatches = 0, truncated = false
        var hits = [Hit]()
        scan: while index < queue.count {
            try Task.checkCancellation()
            let (folder, base) = queue[index]
            index += 1
            let items: [Entry]
            do { items = try list(folder) }
            catch {
                if index == 1 { throw error }
                truncated = true
                continue
            }
            for item in items {
                guard scanned < 10000 else { truncated = true; break scan }
                scanned += 1
                let relative = join(base, item.name)
                guard relative.utf8.count <= 1024, relative.split(separator: "/").count <= 32 else {
                    truncated = true
                    continue
                }
                if item.directory {
                    if queue.count < 512 { queue.append((folder.appending(component: item.name), relative)) }
                    else { truncated = true }
                }
                guard matchesKind(item.name, directory: item.directory, kind: kind) else { continue }
                if let cutoff, (item.modified ?? .distantPast) < cutoff { continue }
                let lowerName = item.name.lowercased(), lowerPath = relative.lowercased()
                var score = 1
                var matched = true
                for alts in tokenGroups {
                    if alts.contains(where: { lowerName.contains($0) }) { score += 30 }
                    else if alts.contains(where: { lowerPath.contains($0) }) { score += 12 }
                    else { matched = false; break }
                }
                guard matched else { continue }
                if !trimmed.isEmpty {
                    if lowerName == trimmed { score += 100 }
                    else if lowerName.hasPrefix(trimmed) { score += 60 }
                }
                if let mod = item.modified {
                    let age = Date().timeIntervalSince(mod)
                    if age <= 7 * 86400 { score += 15 } else if age <= 30 * 86400 { score += 8 }
                }
                totalMatches += 1
                if hits.count < 2000 { hits.append(Hit(path: relative, entry: item, score: score)) }
                else { truncated = true }
            }
        }
        hits.sort { lhs, rhs in
            switch sort {
            case "modified":
                let a = lhs.entry.modified?.timeIntervalSince1970 ?? 0
                let b = rhs.entry.modified?.timeIntervalSince1970 ?? 0
                return a == b ? lhs.path < rhs.path : a > b
            case "size":
                let a = lhs.entry.directory ? -1 : lhs.entry.size
                let b = rhs.entry.directory ? -1 : rhs.entry.size
                return a == b ? lhs.path < rhs.path : a > b
            case "name":
                return lhs.entry.name.localizedCaseInsensitiveCompare(rhs.entry.name) == .orderedAscending
            default:
                if lhs.score != rhs.score { return lhs.score > rhs.score }
                return (lhs.entry.modified?.timeIntervalSince1970 ?? 0) > (rhs.entry.modified?.timeIntervalSince1970 ?? 0)
            }
        }
        let startIdx = min(max(0, offset), hits.count)
        let endIdx = min(startIdx + max(1, min(100, limit)), hits.count)
        let page = Array(hits[startIdx..<endIdx])
        let hasMore = endIdx < hits.count || truncated
        var body: [String: Any] = [
            "total_matches": totalMatches,
            "offset": startIdx,
            "limit": limit,
            "returned": page.count,
            "has_more": hasMore,
            "truncated": truncated || endIdx < totalMatches,
            "scanned": scanned,
            "source": "files",
            "matches": page.map { describe($0.entry, path: $0.path) }
        ]
        if endIdx < hits.count { body["next_offset"] = endIdx }
        return FileReceipt(body, count: totalMatches)
    }

    private static let textExts: Set<String> = [
        "txt", "md", "markdown", "json", "csv", "tsv", "xml", "yaml", "yml", "toml", "ini", "log",
        "html", "htm", "css", "js", "ts", "py", "rs", "kt", "java", "swift", "c", "cpp", "h", "sh", "sql"
    ]

    private static func matchGlob(_ name: String, _ glob: String) -> Bool {
        let g = glob.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !g.isEmpty else { return true }
        var pattern = "^"
        for ch in g {
            switch ch {
            case "*": pattern += ".*"
            case "?": pattern += "."
            case ".", "+", "(", ")", "[", "]", "{", "}", "^", "$", "|", "\\": pattern += "\\\(ch)"
            default: pattern.append(ch)
            }
        }
        pattern += "$"
        return name.range(of: pattern, options: [.regularExpression, .caseInsensitive]) != nil
    }

    private static func grep(
        _ start: URL, path: String, pattern: String, regex: Bool, caseSensitive: Bool,
        fileGlob: String, maxMatches: Int
    ) throws -> FileReceipt {
        let expr: NSRegularExpression?
        if regex {
            let opts: NSRegularExpression.Options = caseSensitive ? [] : [.caseInsensitive]
            expr = try? NSRegularExpression(pattern: pattern, options: opts)
            guard expr != nil else { throw FileFailure.unsupported }
        } else {
            expr = nil
        }
        var queue = [(start, path)], idx = 0, scanned = 0, totalMatches = 0, budget = 6000, truncated = false
        var matches = [[String: Any]]()
        while idx < queue.count {
            try Task.checkCancellation()
            let (dir, prefix) = queue[idx]; idx += 1
            guard let items = try? list(dir) else { truncated = true; continue }
            for entry in items {
                if budget <= 0 { truncated = true; break }
                budget -= 1
                let rel = join(prefix, entry.name)
                guard segments(rel, root: false) != nil else { continue }
                let childURL = dir.appending(component: entry.name)
                if entry.directory {
                    if queue.count < 400 { queue.append((childURL, rel)) } else { truncated = true }
                    continue
                }
                if !fileGlob.isEmpty {
                    guard matchGlob(entry.name, fileGlob) else { continue }
                } else {
                    let ext = (entry.name as NSString).pathExtension.lowercased()
                    guard ext.isEmpty || textExts.contains(ext) else { continue }
                }
                guard entry.size > 0, entry.size <= 2 * 1024 * 1024 else { continue }
                scanned += 1
                guard let data = try? Data(contentsOf: childURL), let content = text(data) else { continue }
                let lines = content.components(separatedBy: "\n")
                for (i, line) in lines.enumerated() {
                    let hit: Bool
                    if let expr {
                        let range = NSRange(line.startIndex..<line.endIndex, in: line)
                        hit = expr.firstMatch(in: line, range: range) != nil
                    } else {
                        hit = line.range(of: pattern, options: caseSensitive ? [] : [.caseInsensitive]) != nil
                    }
                    if hit {
                        totalMatches += 1
                        if matches.count < maxMatches {
                            let preview = line.count > 220 ? String(line.prefix(220)) + "…" : line
                            matches.append(["path": rel, "line": i + 1, "preview": preview])
                        } else {
                            truncated = true
                        }
                    }
                }
            }
            if budget <= 0 { break }
        }
        return FileReceipt([
            "path": path,
            "pattern": pattern,
            "total_matches": totalMatches,
            "returned": matches.count,
            "scanned_files": scanned,
            "truncated": truncated || matches.count < totalMatches,
            "matches": matches
        ], count: totalMatches)
    }

    private static func paginateDoc(path: String, format: String, full: String, page: Int, maxChars: Int) -> FileReceipt {
        let chars = Array(full)
        let total = chars.count
        let totalPages = total == 0 ? 1 : (total + maxChars - 1) / maxChars
        let start = max(0, (page - 1) * maxChars)
        let end = min(start + maxChars, total)
        let slice = start < total ? String(chars[start..<end]) : ""
        let hasMore = end < total
        return FileReceipt([
            "path": path,
            "format": format,
            "page": page,
            "total_pages": totalPages,
            "total_chars": total,
            "has_more": hasMore,
            "truncated": hasMore,
            "text": slice
        ])
    }

    private static func readDocument(_ url: URL, path: String, page: Int, maxChars: Int, ocr: Bool) throws -> FileReceipt {
        let ext = url.pathExtension.lowercased()
        let limit = max(200, min(32000, maxChars))
        if ext == "pdf" {
            guard let doc = PDFDocument(url: url) else { throw FileFailure.unavailable }
            var chunks = [String]()
            for i in 0..<doc.pageCount {
                if let p = doc.page(at: i)?.string, !p.isEmpty {
                    chunks.append("--- 第 \(i + 1) 页 ---\n" + p)
                }
            }
            var obj = paginateDoc(path: path, format: "pdf", full: chunks.joined(separator: "\n\n"), page: page, maxChars: limit).rawObject
            obj["pdf_pages"] = doc.pageCount
            return FileReceipt(obj)
        }
        if kinds["image"]?.contains(ext) == true {
            guard ocr else {
                return FileReceipt(["path": path, "format": "image", "text": "", "ocr": false])
            }
            guard let src = CGImageSourceCreateWithURL(url as CFURL, nil),
                  let cgImage = CGImageSourceCreateImageAtIndex(src, 0, nil) else {
                throw FileFailure.unavailable
            }
            let req = VNRecognizeTextRequest()
            req.recognitionLevel = .accurate
            req.recognitionLanguages = ["zh-Hans", "zh-Hant", "en-US"]
            let handler = VNImageRequestHandler(cgImage: cgImage, options: [:])
            try handler.perform([req])
            let lines = (req.results ?? []).compactMap { $0.topCandidates(1).first?.string }
            return paginateDoc(path: path, format: "image_ocr", full: lines.joined(separator: "\n"), page: page, maxChars: limit)
        }
        let (raw, _) = try head(url, textLimit)
        guard let content = text(trimPartial(raw)) else { throw FileFailure.notText }
        return paginateDoc(path: path, format: ext.isEmpty ? "text" : ext, full: content, page: page, maxChars: limit)
    }

    private static func inspectMetadata(_ url: URL, path: String) -> FileReceipt {
        let ext = url.pathExtension.lowercased()
        let attrs = (try? FileManager.default.attributesOfItem(atPath: url.path)) ?? [:]
        var out: [String: Any] = [
            "path": path,
            "name": url.lastPathComponent,
            "extension": ext,
            "size": (attrs[.size] as? NSNumber)?.intValue ?? 0
        ]
        if let mod = attrs[.modificationDate] as? Date {
            out["modified"] = stamp.string(from: mod)
        }
        if kinds["image"]?.contains(ext) == true {
            out["kind"] = "image"
            if let src = CGImageSourceCreateWithURL(url as CFURL, nil),
               let props = CGImageSourceCopyPropertiesAtIndex(src, 0, nil) as? [CFString: Any] {
                if let w = props[kCGImagePropertyPixelWidth] as? Int { out["width"] = w }
                if let h = props[kCGImagePropertyPixelHeight] as? Int { out["height"] = h }
            }
        } else if ext == "pdf" {
            out["kind"] = "pdf"
            if let doc = PDFDocument(url: url) { out["pages"] = doc.pageCount }
        } else if kinds["audio"]?.contains(ext) == true || kinds["video"]?.contains(ext) == true {
            out["kind"] = kinds["audio"]?.contains(ext) == true ? "audio" : "video"
            let asset = AVURLAsset(url: url)
            let dur = CMTimeGetSeconds(asset.duration)
            if dur.isFinite && dur > 0 { out["duration_ms"] = Int(dur * 1000) }
        } else {
            out["kind"] = "file"
        }
        return FileReceipt(out)
    }

    private static func quickHash(_ url: URL, size: Int) -> String? {
        guard let handle = try? FileHandle(forReadingFrom: url) else { return nil }
        defer { try? handle.close() }
        var hasher = SHA256()
        hasher.update(data: Data(String(size).utf8))
        let chunk = 65536
        if size <= chunk * 3 {
            while let part = try? handle.read(upToCount: chunk), !part.isEmpty {
                hasher.update(data: part)
            }
        } else {
            for off in [0, max(0, size / 2 - chunk / 2), max(0, size - chunk)] {
                try? handle.seek(toOffset: UInt64(off))
                if let part = try? handle.read(upToCount: chunk), !part.isEmpty {
                    hasher.update(data: part)
                }
            }
        }
        return hasher.finalize().map { String(format: "%02x", $0) }.joined().prefix(24).description
    }

    private static func findDuplicates(_ start: URL, path: String, kind: String, minSize: Int, limit: Int) throws -> FileReceipt {
        var bySize = [Int: [(URL, String)]]()
        var queue = [(start, path)], idx = 0, scanned = 0, budget = 10000, truncated = false
        while idx < queue.count {
            try Task.checkCancellation()
            let (dir, prefix) = queue[idx]; idx += 1
            guard let items = try? list(dir) else { truncated = true; continue }
            for entry in items {
                if budget <= 0 { truncated = true; break }
                budget -= 1
                let rel = join(prefix, entry.name)
                guard segments(rel, root: false) != nil else { continue }
                let childURL = dir.appending(component: entry.name)
                if entry.directory {
                    if queue.count < 512 { queue.append((childURL, rel)) } else { truncated = true }
                    continue
                }
                scanned += 1
                guard matchesKind(entry.name, directory: false, kind: kind), entry.size >= minSize else { continue }
                bySize[entry.size, default: []].append((childURL, rel))
            }
            if budget <= 0 { break }
        }
        struct DupGroup { let size: Int; let hash: String; let paths: [String] }
        var groups = [DupGroup]()
        for (size, items) in bySize where items.count >= 2 {
            var byHash = [String: [String]]()
            for (u, rel) in items {
                if let h = quickHash(u, size: size) { byHash[h, default: []].append(rel) }
            }
            for (h, paths) in byHash where paths.count >= 2 {
                groups.append(DupGroup(size: size, hash: h, paths: paths.sorted()))
            }
        }
        groups.sort { $0.size * ($0.paths.count - 1) > $1.size * ($1.paths.count - 1) }
        let reclaimable = groups.reduce(0) { $0 + $1.size * ($1.paths.count - 1) }
        let listOut: [[String: Any]] = groups.prefix(limit).map {
            ["size": $0.size, "count": $0.paths.count, "reclaimable_bytes": $0.size * ($0.paths.count - 1),
             "hash": $0.hash, "paths": $0.paths]
        }
        return FileReceipt([
            "path": path, "scanned": scanned, "total_groups": groups.count,
            "reclaimable_bytes": reclaimable, "truncated": truncated || groups.count > limit,
            "groups": listOut
        ], count: groups.count)
    }

    private static func storageBreakdown(_ start: URL, path: String, topN: Int) throws -> FileReceipt {
        var queue = [(start, path, "")], idx = 0, budget = 10000, truncated = false
        var totalFiles = 0, totalBytes = 0
        var catBytes = ["audio": 0, "image": 0, "video": 0, "document": 0, "other": 0]
        var catCounts = ["audio": 0, "image": 0, "video": 0, "document": 0, "other": 0]
        var folderBytes = [String: Int](), folderCounts = [String: Int]()
        var largest = [(String, Int)]()
        while idx < queue.count {
            try Task.checkCancellation()
            let (dir, prefix, topBucket) = queue[idx]; idx += 1
            guard let items = try? list(dir) else { truncated = true; continue }
            for entry in items {
                if budget <= 0 { truncated = true; break }
                budget -= 1
                let rel = join(prefix, entry.name)
                guard segments(rel, root: false) != nil else { continue }
                let bucket = topBucket.isEmpty ? entry.name : topBucket
                let childURL = dir.appending(component: entry.name)
                if entry.directory {
                    if queue.count < 512 { queue.append((childURL, rel, bucket)) } else { truncated = true }
                    continue
                }
                totalFiles += 1; totalBytes += entry.size
                let cat = matchesKind(entry.name, directory: false, kind: "audio") ? "audio"
                    : matchesKind(entry.name, directory: false, kind: "image") ? "image"
                    : matchesKind(entry.name, directory: false, kind: "video") ? "video"
                    : matchesKind(entry.name, directory: false, kind: "document") ? "document" : "other"
                catBytes[cat, default: 0] += entry.size
                catCounts[cat, default: 0] += 1
                folderBytes[bucket, default: 0] += entry.size
                folderCounts[bucket, default: 0] += 1
                largest.append((rel, entry.size))
            }
            if budget <= 0 { break }
        }
        var cats = [String: Any]()
        for c in ["audio", "image", "video", "document", "other"] {
            cats[c] = ["files": catCounts[c] ?? 0, "bytes": catBytes[c] ?? 0]
        }
        let topFolders: [[String: Any]] = folderBytes.sorted { $0.value > $1.value }.prefix(topN).map {
            ["name": $0.key, "bytes": $0.value, "files": folderCounts[$0.key] ?? 0]
        }
        let topFiles: [[String: Any]] = largest.sorted { $0.1 > $1.1 }.prefix(topN).map {
            ["path": $0.0, "bytes": $0.1]
        }
        return FileReceipt([
            "path": path, "total_files": totalFiles, "total_bytes": totalBytes,
            "truncated": truncated, "categories": cats, "top_folders": topFolders, "top_files": topFiles
        ], count: totalFiles)
    }

    private func performBatch(_ ops: [BatchOpItem]) throws -> FileReceipt {
        var results = [[String: Any]]()
        var succeeded = 0, failed = 0
        for item in ops {
            let subAction: FileAction? = switch item.op {
            case "make_folder": .folder
            case "move_file": .move
            case "create_text_file": .create
            case "delete_file": .delete
            default: nil
            }
            guard let action = subAction else {
                failed += 1
                results.append(["op": item.op, "path": item.path, "error": "invalid"])
                continue
            }
            var prompt = FilePrompt(action: action, folder: self, path: item.path, to: item.to, content: item.content, provider: .deepseek)
            if action == .delete {
                prompt.review = try? review(prompt)
            }
            let r = perform(prompt)
            var entry = r.rawObject
            entry["op"] = item.op
            entry["path"] = item.path
            if !item.to.isEmpty { entry["to"] = item.to }
            if r.error != nil { failed += 1 } else { succeeded += 1 }
            results.append(entry)
        }
        return FileReceipt([
            "status": failed == 0 ? "batch_done" : "batch_partial",
            "total": ops.count,
            "succeeded": succeeded,
            "failed": failed,
            "results": results
        ], count: succeeded)
    }
}

// 回执错误码，与 Android 和 docs/contracts.md 一致。
enum FileFailure: String, Error {
    case permissionDenied = "permission_denied", noAccess = "no_access", notFound = "not_found", exists, changed
    case notText = "not_text", tooLarge = "too_large", notEmpty = "not_empty", unsupported, unverified, restored
    case unavailable, duplicateCall = "duplicate_call"
    case notFoundInFile = "not_found_in_file", ambiguousMatch = "ambiguous_match", noApp = "no_app"

    init(_ error: Error) {
        if let failure = error as? FileFailure {
            self = failure
            return
        }
        switch error {
        case CocoaError.fileReadNoPermission, CocoaError.fileWriteNoPermission: self = .noAccess
        case CocoaError.fileReadNoSuchFile, CocoaError.fileNoSuchFile: self = .notFound
        case CocoaError.fileWriteFileExists: self = .exists
        case CocoaError.fileReadInvalidFileName, CocoaError.fileWriteInvalidFileName: self = .unsupported
        case CocoaError.fileReadTooLarge: self = .tooLarge
        case CocoaError.fileReadCorruptFile, CocoaError.fileReadInapplicableStringEncoding: self = .notText
        default: self = .unavailable
        }
    }
}

// 交给模型的工具输出。只保存 JSON 文本，便于跨执行器传递。
struct FileReceipt {
    let rawObject: [String: Any]
    let output: String
    let error: String?
    var count: Int?
    var previewURL: URL?

    init(_ object: [String: Any], count: Int? = nil, previewURL: URL? = nil) {
        self.rawObject = object
        let data = (try? JSONSerialization.data(withJSONObject: object, options: .withoutEscapingSlashes))
            ?? Data(#"{"error":"unavailable"}"#.utf8)
        output = String(decoding: data, as: UTF8.self)
        error = object["error"] as? String
        self.count = count
        self.previewURL = previewURL
    }

    init(error: FileFailure) { self.init(["error": error.rawValue]) }
}

struct BatchOpItem: Equatable {
    let op, path, to, content: String
}

enum FileAction: String {
    case list = "list_files", search = "search_files", grep = "grep_files", read = "read_text_file"
    case readDoc = "read_document", metadata = "media_metadata", duplicates = "find_duplicates"
    case breakdown = "storage_breakdown", create = "create_text_file"
    case overwrite = "overwrite_text_file", edit = "edit_text_file", folder = "make_folder"
    case move = "move_file", delete = "delete_file", batch = "batch_file_ops", open = "open_file"

    var writes: Bool {
        switch self {
        case .create, .overwrite, .edit, .folder, .move, .delete, .batch: true
        default: false
        }
    }
    // 覆盖、编辑和删除在提示时留快照，执行前核对。
    var reviewed: Bool { self == .overwrite || self == .edit || self == .delete }
    // 与 Rust 工具注册表 Approval::EveryTime 一致；打开文件按访问模式审批。
    var alwaysConfirm: Bool { self == .overwrite || self == .edit || self == .delete || self == .batch }
    var verb: String {
        switch self {
        case .list: "查看"
        case .search: "查找"
        case .grep: "全文检索"
        case .read: "读取"
        case .readDoc: "解析文档"
        case .metadata: "查看元数据"
        case .duplicates: "排查重复"
        case .breakdown: "分析空间"
        case .create: "新建"
        case .overwrite: "覆盖"
        case .edit: "编辑"
        case .folder: "新建文件夹"
        case .move: "移动"
        case .delete: "删除"
        case .batch: "批量执行"
        case .open: "打开"
        }
    }
}

// 已校验的工具调用。根目录在调用开始时固定，切换对话不会改变目标。
struct FilePrompt: Identifiable {
    let id = UUID()
    let action: FileAction
    let folder: LocalFolder
    let path: String
    var to = ""
    var query = ""
    var kind = "any"
    var sort = "name"
    var order = "asc"
    var offset = 0
    var limit = 100
    var modifiedWithinDays = 0
    var startLine = 1
    var maxLines = 200
    var pattern = ""
    var useRegex = false
    var caseSensitive = false
    var fileGlob = ""
    var maxMatches = 30
    var docPage = 1
    var maxChars = 12000
    var ocr = true
    var minSizeBytes = 1024
    var topN = 10
    var batchOps = [BatchOpItem]()
    var content = ""
    var oldText = ""
    var newText = ""
    var scope = "workspace"
    var review: LocalFolder.Review?
    let provider: Provider
}

extension FilePrompt {
    // 原生侧再校验一次参数，键集合必须与协议完全一致。
    init?(tool: String, args: [String: Any], folder: LocalFolder, provider: Provider) {
        guard let action = FileAction(rawValue: tool), let scope = args["scope"] as? String,
              scope == "workspace" || scope == "device" else { return nil }
        let allowRoot = [.list, .search, .grep, .duplicates, .breakdown, .batch].contains(action)
        let path = (args["path"] as? String) ?? (action == .batch ? "" : nil)
        guard let path, LocalFolder.segments(path, root: allowRoot) != nil else { return nil }
        self.init(action: action, folder: folder, path: path, scope: scope, provider: provider)
        var allowed: Set<String> = action == .batch ? ["scope", "operations"] : ["scope", "path"]
        var required: Set<String> = action == .batch ? ["scope", "operations"] : ["scope", "path"]
        switch action {
        case .list:
            allowed.formUnion(["type", "sort", "order", "offset", "limit"])
            let kind = args["type"] as? String ?? "any"
            let sort = args["sort"] as? String ?? "name"
            let order = args["order"] as? String ?? "asc"
            let offset = args["offset"] as? Int ?? 0
            let limit = args["limit"] as? Int ?? 100
            guard ["any", "folder", "audio", "image", "video", "document"].contains(kind),
                  ["name", "modified", "size"].contains(sort),
                  ["asc", "desc"].contains(order),
                  (0...100000).contains(offset), (1...200).contains(limit) else { return nil }
            self.kind = kind; self.sort = sort; self.order = order; self.offset = offset; self.limit = limit
        case .search:
            allowed.formUnion(["query", "type", "modified_within_days", "sort", "offset", "limit"])
            required.formUnion(["query", "type"])
            guard let query = args["query"] as? String, let kind = args["type"] as? String,
                  ["any", "folder", "audio", "image", "video", "document"].contains(kind) else { return nil }
            let trimmed = query.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !query.unicodeScalars.contains(where: {
                $0.properties.generalCategory == .control || (0x202A...0x202E).contains($0.value) ||
                    (0x2066...0x2069).contains($0.value)
            }), trimmed.utf8.count <= 255,
                  trimmed.isEmpty || trimmed.split(whereSeparator: \.isWhitespace).allSatisfy({ tok in
                      let s = String(tok)
                      return !s.hasPrefix("..") && LocalFolder.validName(s.hasPrefix(".") ? String(s.dropFirst()) : s)
                  }) else { return nil }
            let days = args["modified_within_days"] as? Int ?? 0
            let sort = args["sort"] as? String ?? "relevance"
            let offset = args["offset"] as? Int ?? 0
            let limit = args["limit"] as? Int ?? 50
            guard (0...3650).contains(days), ["relevance", "modified", "size", "name"].contains(sort),
                  (0...100000).contains(offset), (1...100).contains(limit) else { return nil }
            self.query = trimmed; self.kind = kind; self.modifiedWithinDays = days
            self.sort = sort; self.offset = offset; self.limit = limit
        case .grep:
            allowed.formUnion(["pattern", "regex", "case_sensitive", "file_glob", "max_matches"])
            required.insert("pattern")
            guard let pattern = args["pattern"] as? String, !pattern.isEmpty, pattern.count <= 200 else { return nil }
            let maxM = args["max_matches"] as? Int ?? 30
            guard (1...100).contains(maxM) else { return nil }
            self.pattern = pattern
            self.useRegex = args["regex"] as? Bool ?? false
            self.caseSensitive = args["case_sensitive"] as? Bool ?? false
            self.fileGlob = args["file_glob"] as? String ?? ""
            self.maxMatches = maxM
        case .read:
            allowed.formUnion(["start_line", "max_lines"])
            let startLine = args["start_line"] as? Int ?? 1
            let maxLines = args["max_lines"] as? Int ?? 200
            guard (1...1000000).contains(startLine), (1...500).contains(maxLines) else { return nil }
            self.startLine = startLine; self.maxLines = maxLines
        case .readDoc:
            allowed.formUnion(["page", "max_chars", "ocr"])
            let page = args["page"] as? Int ?? 1
            let maxChars = args["max_chars"] as? Int ?? 12000
            guard (1...1000).contains(page), (200...32000).contains(maxChars) else { return nil }
            self.docPage = page; self.maxChars = maxChars; self.ocr = args["ocr"] as? Bool ?? true
        case .duplicates:
            allowed.formUnion(["type", "min_size_bytes", "limit"])
            let kind = args["type"] as? String ?? "any"
            let minSize = args["min_size_bytes"] as? Int ?? 1024
            let limit = args["limit"] as? Int ?? 20
            guard ["any", "folder", "audio", "image", "video", "document"].contains(kind),
                  minSize >= 1, (1...50).contains(limit) else { return nil }
            self.kind = kind; self.minSizeBytes = minSize; self.limit = limit
        case .breakdown:
            allowed.insert("top_n")
            let topN = args["top_n"] as? Int ?? 10
            guard (1...30).contains(topN) else { return nil }
            self.topN = topN
        case .batch:
            guard let rawOps = args["operations"] as? [[String: Any]], (1...50).contains(rawOps.count) else { return nil }
            var ops = [BatchOpItem]()
            for item in rawOps {
                guard let op = item["op"] as? String, let p = item["path"] as? String,
                      LocalFolder.segments(p, root: false) != nil else { return nil }
                ops.append(BatchOpItem(op: op, path: p, to: item["to"] as? String ?? "", content: item["content"] as? String ?? ""))
            }
            self.batchOps = ops
        case .create, .overwrite:
            guard let content = args["content"] as? String else { return nil }
            self.content = content
            allowed.insert("content"); required.insert("content")
        case .edit:
            guard let oldText = args["old_text"] as? String, let newText = args["new_text"] as? String,
                  !oldText.isEmpty, oldText != newText,
                  oldText.utf8.count <= LocalFolder.patchLimit, newText.utf8.count <= LocalFolder.patchLimit,
                  !oldText.contains("\0"), !newText.contains("\0") else { return nil }
            self.oldText = oldText; self.newText = newText
            allowed.formUnion(["old_text", "new_text"]); required.formUnion(["old_text", "new_text"])
        case .move:
            guard let to = args["to"] as? String, LocalFolder.segments(to, root: false) != nil,
                  to != path, !to.hasPrefix(path + "/") else { return nil }
            self.to = to
            allowed.insert("to"); required.insert("to")
        case .open:
            // Rust 可能附带首选应用提示；iOS 统一用 QuickLook 预览，仅校验后忽略。
            allowed.formUnion(["app", "package_name"])
            if let app = args["app"], !(app is String) { return nil }
            if let pkg = args["package_name"], !(pkg is String) { return nil }
        default: break
        }
        let actual = Set(args.keys)
        guard actual.isSuperset(of: required), allowed.isSuperset(of: actual) else { return nil }
    }

    // 记录行和确认标题。长路径截短，避免超出操作记录长度。
    var label: String {
        switch action {
        case .list: return path.isEmpty ? "查看工作区" : "查看「" + Self.short(path) + "」"
        case .search:
            let names = ["folder": "文件夹", "audio": "音频", "image": "图片", "video": "视频", "document": "文档"]
            let what = query.isEmpty ? (names[kind] ?? "全部文件") : "「" + Self.short(query) + "」"
            return (path.isEmpty ? "" : "在「" + Self.short(path) + "」中") + "查找" + what
        case .grep: return "全文检索「" + Self.short(pattern) + "」"
        case .duplicates: return "排查重复文件"
        case .breakdown: return "分析存储占用"
        case .batch: return "批量整理 \(batchOps.count) 项文件"
        case .move: return "移动「" + Self.short(path) + "」到「" + Self.short(to) + "」"
        default: return action.verb + "「" + Self.short(path) + "」"
        }
    }

    static func short(_ text: String) -> String {
        text.count <= 40 ? text : String(text.prefix(18)) + "…" + String(text.suffix(18))
    }
}
