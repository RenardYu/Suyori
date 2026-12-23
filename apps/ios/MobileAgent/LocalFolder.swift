import Foundation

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
            let review = try self.snapshot(url, path: prompt.path, text: prompt.action == .overwrite)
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
                let items = try Self.list(url).filter { Self.segments(Self.join(path, $0.name), root: false) != nil }
                return FileReceipt(["path": path, "entries": items.prefix(200).map { Self.describe($0) },
                                    "truncated": items.count > 200], count: items.count)
            }
        case .search:
            let parts = try Self.parts(path, root: true)
            return try access { base in
                let (url, node) = try Self.resolve(base, parts)
                guard node == .folder else { throw node == nil ? FileFailure.notFound : FileFailure.unsupported }
                return try Self.search(url, path: path, query: prompt.query, kind: prompt.kind)
            }
        case .read:
            let parts = try Self.parts(path, root: false)
            return try access { base in
                let (url, node) = try Self.resolve(base, parts)
                guard node == .file else { throw node == nil ? FileFailure.notFound : FileFailure.unsupported }
                let size = (try FileManager.default.attributesOfItem(atPath: url.path)[.size] as? NSNumber)?.intValue ?? 0
                let (raw, truncated) = try Self.head(url, Self.textLimit)
                guard let text = Self.text(truncated ? Self.trimPartial(raw) : raw) else { throw FileFailure.notText }
                return FileReceipt(["path": path, "text": text, "size": max(size, raw.count), "truncated": truncated])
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
        "audio": ["mp3", "flac", "m4a", "aac", "wav", "ogg", "opus", "wma", "ape", "mflac", "mgg", "qmc0", "qmc3",
                  "qmcflac", "kgm", "ncm"],
        "image": ["jpg", "jpeg", "png", "gif", "webp", "heic", "heif", "bmp", "dng"],
        "video": ["mp4", "mov", "m4v", "mkv", "avi", "webm", "3gp"],
        "document": ["txt", "md", "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "csv", "json", "rtf", "epub",
                     "pages", "numbers", "key"],
    ]

    // 广度优先按名称查找，最多检查 5000 项、256 个文件夹，返回 100 条相对路径。
    private static func search(_ start: URL, path: String, query: String, kind: String) throws -> FileReceipt {
        var queue = [(start, path)], index = 0, scanned = 0, truncated = false
        var matches = [[String: Any]]()
        let extensions = kinds[kind]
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
                guard scanned < 5000 else { truncated = true; break scan }
                scanned += 1
                let relative = join(base, item.name)
                // 超出路径上限的条目无法再被引用。
                guard relative.utf8.count <= 1024, relative.split(separator: "/").count <= 32 else {
                    truncated = true
                    continue
                }
                if item.directory {
                    if queue.count < 256 { queue.append((folder.appending(component: item.name), relative)) }
                    else { truncated = true }
                }
                let wanted: Bool
                switch kind {
                case "any": wanted = true
                case "folder": wanted = item.directory
                default:
                    let ext = (item.name as NSString).pathExtension.lowercased()
                    wanted = !item.directory && extensions?.contains(ext) == true
                }
                guard wanted, query.isEmpty || item.name.localizedCaseInsensitiveContains(query) else { continue }
                guard matches.count < 100 else { truncated = true; break scan }
                matches.append(describe(item, path: relative))
            }
        }
        return FileReceipt(["matches": matches, "truncated": truncated, "scanned": scanned, "source": "files"],
                           count: matches.count)
    }
}

// 回执错误码，与 Android 和 docs/contracts.md 一致。
enum FileFailure: String, Error {
    case permissionDenied = "permission_denied", noAccess = "no_access", notFound = "not_found", exists, changed
    case notText = "not_text", tooLarge = "too_large", notEmpty = "not_empty", unsupported, unverified, restored
    case unavailable, duplicateCall = "duplicate_call"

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
    let output: String
    let error: String?
    var count: Int?

    init(_ object: [String: Any], count: Int? = nil) {
        let data = (try? JSONSerialization.data(withJSONObject: object, options: .withoutEscapingSlashes))
            ?? Data(#"{"error":"unavailable"}"#.utf8)
        output = String(decoding: data, as: UTF8.self)
        error = object["error"] as? String
        self.count = count
    }

    init(error: FileFailure) { self.init(["error": error.rawValue]) }
}

enum FileAction: String {
    case list = "list_files", search = "search_files", read = "read_text_file", create = "create_text_file"
    case overwrite = "overwrite_text_file", folder = "make_folder", move = "move_file", delete = "delete_file"

    var writes: Bool { self != .list && self != .search && self != .read }
    // 覆盖和删除在提示时留快照，执行前核对。
    var reviewed: Bool { self == .overwrite || self == .delete }
    var verb: String {
        switch self {
        case .list: "查看"
        case .search: "查找"
        case .read: "读取"
        case .create: "新建"
        case .overwrite: "覆盖"
        case .folder: "新建文件夹"
        case .move: "移动"
        case .delete: "删除"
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
    var content = ""
    var scope = "workspace"
    var review: LocalFolder.Review?
    let provider: Provider
}

extension FilePrompt {
    // 原生侧再校验一次参数，键集合必须与协议完全一致。
    init?(tool: String, args: [String: Any], folder: LocalFolder, provider: Provider) {
        guard let action = FileAction(rawValue: tool), let scope = args["scope"] as? String,
              scope == "workspace" || scope == "device", let path = args["path"] as? String,
              LocalFolder.segments(path, root: action == .list || action == .search) != nil else { return nil }
        self.init(action: action, folder: folder, path: path, scope: scope, provider: provider)
        var keys: Set<String> = ["scope", "path"]
        switch action {
        case .search:
            guard let query = args["query"] as? String, let kind = args["type"] as? String,
                  ["any", "folder", "audio", "image", "video", "document"].contains(kind),
                  query.isEmpty || (query.utf8.count <= 255 && !query.hasPrefix("..") &&
                                    LocalFolder.validName(query.hasPrefix(".") ? String(query.dropFirst()) : query))
            else { return nil }
            self.query = query
            self.kind = kind
            keys.formUnion(["query", "type"])
        case .create, .overwrite:
            guard let content = args["content"] as? String else { return nil }
            self.content = content
            keys.insert("content")
        case .move:
            guard let to = args["to"] as? String, LocalFolder.segments(to, root: false) != nil,
                  to != path, !to.hasPrefix(path + "/") else { return nil }
            self.to = to
            keys.insert("to")
        default: break
        }
        guard Set(args.keys) == keys else { return nil }
    }

    // 记录行和确认标题。长路径截短，避免超出操作记录长度。
    var label: String {
        switch action {
        case .list: return path.isEmpty ? "查看工作区" : "查看「" + Self.short(path) + "」"
        case .search:
            let names = ["folder": "文件夹", "audio": "音频", "image": "图片", "video": "视频", "document": "文档"]
            let what = query.isEmpty ? (names[kind] ?? "全部文件") : "「" + Self.short(query) + "」"
            return (path.isEmpty ? "" : "在「" + Self.short(path) + "」中") + "查找" + what
        case .move: return "移动「" + Self.short(path) + "」到「" + Self.short(to) + "」"
        default: return action.verb + "「" + Self.short(path) + "」"
        }
    }

    static func short(_ text: String) -> String {
        text.count <= 40 ? text : String(text.prefix(18)) + "…" + String(text.suffix(18))
    }
}
