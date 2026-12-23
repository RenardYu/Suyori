import Foundation

struct LocalFolder: Equatable {
    let root: URL
    var components: [String] = []
    var title: String { components.last ?? root.lastPathComponent }
    struct Entry: Identifiable, Hashable {
        let name: String
        let directory: Bool
        var id: String { name }
    }

    // 仅在操作期间持有目录访问权。拒绝符号链接和跨目录名称。
    private func access<T>(writing: Bool = false, _ operation: @escaping (URL) throws -> T) throws -> T {
        guard root.startAccessingSecurityScopedResource() else { throw CocoaError(.fileReadNoPermission) }
        defer { root.stopAccessingSecurityScopedResource() }
        var coordinationError: NSError?
        var result: Result<T, Error>?
        let coordinator = NSFileCoordinator()
        let handler: (URL) -> Void = { url in
            result = Result {
                var current = url
                for name in self.components {
                    current = try Self.child(current, name)
                    let info = try current.resourceValues(forKeys: [.isDirectoryKey, .isSymbolicLinkKey])
                    guard info.isDirectory == true, info.isSymbolicLink == false else { throw CocoaError(.fileReadNoPermission) }
                }
                return try operation(current)
            }
        }
        if writing { coordinator.coordinate(writingItemAt: root, error: &coordinationError, byAccessor: handler) }
        else { coordinator.coordinate(readingItemAt: root, error: &coordinationError, byAccessor: handler) }
        if let coordinationError { throw coordinationError }
        guard let result else { throw CocoaError(.fileReadUnknown) }
        return try result.get()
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
}

struct FilePrompt: Identifiable {
    let id = UUID()
    let action: String
    let name: String
    let content: String
    let provider: Provider
    var create: Bool { action == "create_text_file" }
    var label: String {
        if create { return "新建「\(name)」" }
        return action == "list_files" ? "查看文件夹中的文件" : "读取「\(name)」"
    }
}
