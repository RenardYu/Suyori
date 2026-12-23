import Foundation

struct LocalFolder: Equatable {
    let root: URL
    var components: [String] = []
    let isDefault: Bool
    var title: String { components.last ?? (isDefault ? "默认工作区" : root.lastPathComponent) }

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
        var id: String { name }
    }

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
        guard !name.isEmpty, !name.hasPrefix("."), !name.contains("/"), !name.contains("\\"),
              !name.contains(":"), name.utf8.count <= 255 else { throw CocoaError(.fileReadInvalidFileName) }
        return parent.appending(component: name)
    }

    func entries() throws -> [Entry] {
        try access { url in
            let keys: Set<URLResourceKey> = [.isDirectoryKey, .isSymbolicLinkKey]
            let files = try FileManager.default.contentsOfDirectory(at: url, includingPropertiesForKeys: Array(keys), options: .skipsHiddenFiles)
            return files.compactMap { item -> Entry? in
                guard let values = try? item.resourceValues(forKeys: keys), values.isSymbolicLink == false else { return nil }
                return Entry(name: item.lastPathComponent, directory: values.isDirectory == true)
            }.sorted { $0.directory == $1.directory ? $0.name < $1.name : $0.directory }
        }
    }

    private static func bytes(_ url: URL) throws -> Data {
        let info = try url.resourceValues(forKeys: [.isSymbolicLinkKey, .isRegularFileKey])
        guard info.isSymbolicLink == false, info.isRegularFile == true else { throw CocoaError(.fileReadNoPermission) }
        let handle = try FileHandle(forReadingFrom: url)
        defer { try? handle.close() }
        var data = Data()
        while data.count <= 32768, let chunk = try handle.read(upToCount: 32769 - data.count), !chunk.isEmpty {
            data.append(chunk)
        }
        guard data.count <= 32768 else { throw CocoaError(.fileReadTooLarge) }
        return data
    }

    func read(_ name: String) throws -> String {
        try access { parent in
            let data = try Self.bytes(Self.child(parent, name))
            guard !data.contains(0), let text = String(data: data, encoding: .utf8) else { throw CocoaError(.fileReadCorruptFile) }
            return text
        }
    }

    func create(_ name: String, content: String) throws -> String {
        let data = Data(content.utf8)
        guard data.count <= 32768, name.lowercased().hasSuffix(".txt") else { throw CocoaError(.fileWriteInvalidFileName) }
        return try access(writing: true) { parent in
            let file = try Self.child(parent, name)
            do { try data.write(to: file, options: .withoutOverwriting) }
            catch CocoaError.fileWriteFileExists { return "exists" }
            return try Self.bytes(file) == data ? "created" : "unverified"
        }
    }
    struct Review: Equatable {
        let source: LocalFolder
        let name: String
        let volume, number, size: UInt64
        let modified: Date
        let original: Data?
    }

    private func snapshot(_ url: URL, _ prompt: FilePrompt) throws -> Review {
        let attributes = try FileManager.default.attributesOfItem(atPath: url.path)
        guard attributes[.type] as? FileAttributeType == .typeRegular,
              let volume = attributes[.systemNumber] as? NSNumber,
              let number = attributes[.systemFileNumber] as? NSNumber,
              let size = attributes[.size] as? NSNumber,
              let modified = attributes[.modificationDate] as? Date,
              try url.resourceValues(forKeys: [.nameKey]).name == prompt.name else {
            throw CocoaError(.fileReadNoPermission)
        }
        let data = prompt.action == .overwrite ? try Self.bytes(url) : nil
        if let data, data.contains(0) || String(data: data, encoding: .utf8) == nil {
            throw CocoaError(.fileReadCorruptFile)
        }
        return Review(source: self, name: prompt.name, volume: volume.uint64Value, number: number.uint64Value,
                      size: size.uint64Value, modified: modified, original: data)
    }

    func review(_ prompt: FilePrompt) throws -> Review {
        try access { try self.snapshot(Self.child($0, prompt.name), prompt) }
    }

    func change(_ prompt: FilePrompt, review: Review, destination: LocalFolder?) throws -> String {
        guard review.source == self, review.name == prompt.name, prompt.action.existing else { return "changed" }
        return try scoped {
            let source = try Self.child(directory(root), prompt.name)
            let coordinator = NSFileCoordinator()
            var error: NSError?
            var result: Result<String, Error>?
            // 协调后再比对原文件，防止用户核对期间文件被替换或改写。
            func perform(_ url: URL, _ target: URL?) throws -> String {
                guard url.standardizedFileURL == source.standardizedFileURL,
                      try self.directory(self.root).standardizedFileURL.path == url.deletingLastPathComponent().standardizedFileURL.path,
                      (try? self.snapshot(url, prompt)) == review else { return "changed" }
                let manager = FileManager.default
                switch prompt.action {
                case .delete:
                    try manager.removeItem(at: url)
                    let remaining = try manager.contentsOfDirectory(atPath: url.deletingLastPathComponent().path)
                    return remaining.contains(prompt.name) ? "unverified" : "deleted"
                case .overwrite:
                    let data = Data(prompt.content.utf8)
                    guard data.count <= 32768, !data.contains(0) else { return "unsupported" }
                    try data.write(to: url, options: .atomic)
                    return try Self.bytes(url) == data ? "overwritten" : "unverified"
                case .move:
                    guard let target, let destination,
                          target.standardizedFileURL == (try Self.child(destination.directory(destination.root), prompt.name)).standardizedFileURL else {
                        return "changed"
                    }
                    guard !manager.fileExists(atPath: target.path) else { return "exists" }
                    coordinator.item(at: url, willMoveTo: target)
                    do { try manager.moveItem(at: url, to: target) }
                    catch CocoaError.fileWriteFileExists { return "exists" }
                    coordinator.item(at: url, didMoveTo: target)
                    let moved = try self.snapshot(target, prompt)
                    let remaining = try manager.contentsOfDirectory(atPath: url.deletingLastPathComponent().path)
                    return moved.size == review.size && !remaining.contains(prompt.name) ? "moved" : "unverified"
                default: return "unsupported"
                }
            }
            if prompt.action == .move {
                guard let destination else { return "denied" }
                try destination.scoped {
                    let target = try Self.child(destination.directory(destination.root), prompt.name)
                    if source.standardizedFileURL == target.standardizedFileURL {
                        result = .success("exists")
                        return
                    }
                    coordinator.coordinate(writingItemAt: source, options: .forMoving,
                                           writingItemAt: target, options: [], error: &error) { from, to in
                        result = Result { try perform(from, to) }
                    }
                }
            } else {
                coordinator.coordinate(writingItemAt: source, options: prompt.action == .delete ? .forDeleting : .forReplacing,
                                       error: &error) { url in result = Result { try perform(url, nil) } }
            }
            if let error { throw error }
            return try result?.get() ?? "unverified"
        }
    }
}

enum FileAction: String {
    case list = "list_files", read = "read_text_file", create = "create_text_file"
    case overwrite = "overwrite_text_file", move = "move_file", delete = "delete_file"

    var existing: Bool { self == .overwrite || self == .move || self == .delete }
    var writes: Bool { existing || self == .create }
    var verb: String {
        switch self {
        case .list: "查看文件夹中的文件"
        case .read: "读取"
        case .create: "新建"
        case .overwrite: "覆盖"
        case .move: "移动"
        case .delete: "删除"
        }
    }
}

struct FilePrompt: Identifiable {
    let id = UUID()
    let action: FileAction
    let name: String
    let content: String
    let provider: Provider
    var label: String { action == .list ? action.verb : action.verb + "「" + name + "」" }
}
