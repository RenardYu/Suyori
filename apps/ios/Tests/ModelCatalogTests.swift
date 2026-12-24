import XCTest
import SwiftUI
@testable import MobileAgent

final class ModelCatalogTests: XCTestCase {
    func testOpenAIPages() async throws {
        var calls = 0
        let models = try await ModelCatalog.fetch(.openai) { url in
            XCTAssertEqual(url.host, "api.openai.com")
            XCTAssertEqual(url.path, "/v1/models")
            calls += 1
            if calls == 1 {
                return Data(#"{"data":[{"id":"gpt-live-1.2"},{"id":"gpt-a"},{"id":"gpt-a"},{"id":"whisper-1"}],"has_more":true,"last_id":"a&b"}"#.utf8)
            }
            XCTAssertTrue(url.absoluteString.contains("after=a%26b"))
            return Data(#"{"data":[{"id":"gpt-5.4-mini"},{"id":"a b"},{"id":"text-embedding-3"}]}"#.utf8)
        }
        XCTAssertEqual(models, ["gpt-5.4-mini", "gpt-a"])
        XCTAssertEqual(calls, 2)
    }

    func testDeepSeekModels() async throws {
        let models = try await ModelCatalog.fetch(.deepseek) { url in
            XCTAssertEqual(url.absoluteString, "https://api.deepseek.com/models")
            return Data(#"{"data":[{"id":"deepseek-flash"},{"id":"other","output_modalities":["image"]}]}"#.utf8)
        }
        XCTAssertEqual(models, ["deepseek-flash"])
    }

    func testLoopProtection() async {
        do {
            _ = try await ModelCatalog.fetch(.openai) { _ in
                Data(#"{"data":[],"has_more":true,"last_id":"loop"}"#.utf8)
            }
            XCTFail("重复游标应终止请求")
        } catch {
            XCTAssertEqual((error as? URLError)?.code, .cannotParseResponse)
        }
    }

    @MainActor
    func testChangeModelWithoutReplacingKey() throws {
        let store = Workspace()
        let provider = Provider.openai
        guard store.configured.isEmpty,
              UserDefaults.standard.string(forKey: provider.modelPreference) == nil else {
            throw XCTSkip("已有本机配置，跳过写入测试")
        }
        let original = UUID().uuidString
        XCTAssertFalse(store.save("", model: "gpt-test", for: provider))
        XCTAssertTrue(store.save(original, model: provider.defaultModel, for: provider))
        defer { _ = store.remove(provider) }
        XCTAssertTrue(store.save("", model: "gpt-test", for: provider))
        XCTAssertEqual(Workspace().selected?.model, "gpt-test")
        XCTAssertTrue(Profiles.read(provider) == original)
        XCTAssertTrue(store.remove(provider))
        XCTAssertEqual(provider.model, provider.defaultModel)
    }
}

extension ModelCatalogTests {
    func testToolProtocolAndSanitizedFailure() throws {
        XCTAssertEqual(try Provider.openai.taskURL(api: "responses").absoluteString, "https://api.openai.com/v1/responses")
        XCTAssertEqual(try Provider.deepseek.taskURL(api: "chat"), Provider.deepseek.endpoint)
        XCTAssertThrowsError(try Provider.deepseek.taskURL(api: "responses"))
        let data = Data(#"{"error":{"message":"tool conflict with reasoning_effort","extra":"private"}}"#.utf8)
        let diagnostic = ServiceError(status: 400, body: data).diagnostic
        XCTAssertEqual(diagnostic["reason"] as? String, "reasoning")
        XCTAssertEqual(diagnostic["status"] as? Int, 400)
        XCTAssertFalse(String(describing: diagnostic).contains("private"))
    }
}

extension ModelCatalogTests {
    func testAccessApprovalScope() {
        for mode in AccessMode.allCases {
            XCTAssertEqual(mode.allows(.list), mode != .ask)
            XCTAssertEqual(mode.allows(.search), mode != .ask)
            for action in [FileAction.read, .create, .folder, .move] {
                XCTAssertEqual(mode.allows(action), mode == .full)
            }
            XCTAssertFalse(mode.allows(.overwrite))
            XCTAssertFalse(mode.allows(.delete))
        }
    }

    func testToolArgumentsAreRevalidated() {
        let folder = LocalFolder(root: FileManager.default.temporaryDirectory)
        func parse(_ tool: String, _ args: [String: Any]) -> FilePrompt? {
            FilePrompt(tool: tool, args: args, folder: folder, provider: .deepseek)
        }
        XCTAssertEqual(parse("list_files", ["scope": "workspace", "path": ""])?.action, .list)
        XCTAssertEqual(parse("search_files", ["scope": "workspace", "path": "a/b", "query": ".mp3", "type": "audio"])?.kind, "audio")
        XCTAssertEqual(parse("move_file", ["scope": "device", "path": "a", "to": "b/a"])?.scope, "device")
        XCTAssertNil(parse("read_text_file", ["scope": "workspace", "path": ""]))
        XCTAssertNil(parse("read_text_file", ["scope": "workspace", "path": "../a"]))
        XCTAssertNil(parse("read_text_file", ["scope": "workspace", "path": "a//b"]))
        XCTAssertNil(parse("read_text_file", ["scope": "workspace", "path": "a/.git/b"]))
        XCTAssertNil(parse("read_text_file", ["scope": "workspace", "path": "a\u{202E}b"]))
        XCTAssertNil(parse("read_text_file", ["scope": "workspace", "path": "a", "name": "a"]))
        XCTAssertNil(parse("read_text_file", ["scope": "other", "path": "a"]))
        XCTAssertNil(parse("search_files", ["scope": "workspace", "path": "", "query": "a", "type": "music"]))
        XCTAssertNil(parse("move_file", ["scope": "workspace", "path": "a", "to": "a/b"]))
        XCTAssertNil(parse("read_text_file", ["scope": "workspace", "path": Array(repeating: "a", count: 33).joined(separator: "/")]))
        XCTAssertEqual(LocalFolder.trimPartial(Data([0x61, 0xE4, 0xBD])), Data([0x61]))
        XCTAssertEqual(LocalFolder.trimPartial(Data([0x61, 0xE4, 0xBD, 0xA0])), Data([0x61, 0xE4, 0xBD, 0xA0]))
    }

    func testRelativePathToolsOnTemporaryFiles() throws {
        let manager = FileManager.default
        let root = manager.temporaryDirectory.appending(path: UUID().uuidString)
        defer { try? manager.removeItem(at: root) }
        try manager.createDirectory(at: root, withIntermediateDirectories: true)
        let folder = LocalFolder(root: root)
        func call(_ action: FileAction, _ path: String, to: String = "", query: String = "", kind: String = "any",
                  content: String = "", review: Bool = false) throws -> [String: Any] {
            var prompt = FilePrompt(action: action, folder: folder, path: path, to: to, query: query, kind: kind,
                                    content: content, provider: .deepseek)
            if review { prompt.review = try folder.review(prompt) }
            let output = folder.perform(prompt).output
            return try XCTUnwrap(JSONSerialization.jsonObject(with: Data(output.utf8)) as? [String: Any])
        }
        XCTAssertEqual(try call(.folder, "笔记")["status"] as? String, "folder_created")
        XCTAssertEqual(try call(.folder, "笔记")["error"] as? String, "exists")
        XCTAssertEqual(try call(.create, "缺失/a.md", content: "x")["error"] as? String, "not_found")
        XCTAssertEqual(try call(.create, "笔记/a.md", content: "原始")["status"] as? String, "created")
        XCTAssertEqual(try call(.create, "笔记/a.md", content: "重复")["error"] as? String, "exists")
        XCTAssertEqual(try call(.create, "大.txt", content: String(repeating: "a", count: 65537))["error"] as? String, "too_large")
        XCTAssertEqual(try call(.read, "笔记")["error"] as? String, "unsupported")
        XCTAssertEqual(try call(.list, "笔记/a.md")["error"] as? String, "unsupported")
        XCTAssertEqual(try call(.search, "笔记/a.md")["error"] as? String, "unsupported")
        XCTAssertEqual(try call(.read, "笔记/缺失")["error"] as? String, "not_found")
        let read = try call(.read, "笔记/a.md")
        XCTAssertTrue(Set(["path", "text", "size", "truncated", "start_line", "end_line", "total_lines", "has_more"]).isSubset(of: Set(read.keys)))
        XCTAssertEqual(read["text"] as? String, "原始")
        XCTAssertEqual(read["truncated"] as? Bool, false)
        XCTAssertEqual(read["total_lines"] as? Int, 1)
        // 截断时去掉不完整的多字节字符。
        try Data((String(repeating: "a", count: 65535) + "你").utf8).write(to: root.appending(path: "笔记/长.txt"))
        let long = try call(.read, "笔记/长.txt")
        XCTAssertEqual(long["truncated"] as? Bool, true)
        XCTAssertEqual(long["size"] as? Int, 65538)
        XCTAssertEqual((long["text"] as? String)?.utf8.count, 65535)
        try Data([0x61, 0]).write(to: root.appending(path: "二进制.bin"))
        XCTAssertEqual(try call(.read, "二进制.bin")["error"] as? String, "not_text")
        try Data("隐藏".utf8).write(to: root.appending(path: ".隐藏.txt"))
        try manager.createSymbolicLink(at: root.appending(path: "链接"), withDestinationURL: root.appending(path: "笔记"))
        XCTAssertNotNil(try call(.read, "链接/a.md")["error"])
        XCTAssertNotNil(try call(.list, "链接")["error"])
        try Data().write(to: root.appending(path: "bad:name"))
        let listing = try call(.list, "")
        XCTAssertTrue(Set(["path", "entries", "truncated", "total", "files", "folders", "total_size", "offset", "limit", "returned", "has_more", "sort", "order"]).isSubset(of: Set(listing.keys)))
        XCTAssertEqual(listing["total"] as? Int, 2)
        XCTAssertEqual(listing["folders"] as? Int, 1)
        XCTAssertEqual(listing["files"] as? Int, 1)
        let entries = try XCTUnwrap(listing["entries"] as? [[String: Any]])
        XCTAssertEqual(entries.compactMap { $0["name"] as? String }, ["笔记", "二进制.bin"])
        XCTAssertNil(entries[0]["size"])
        XCTAssertEqual(entries[1]["size"] as? Int, 2)
        XCTAssertEqual((entries[1]["modified"] as? String)?.count, 16)
        XCTAssertEqual(listing["truncated"] as? Bool, false)
        let found = try call(.search, "", query: "A", kind: "document")
        XCTAssertEqual((found["matches"] as? [[String: Any]])?.compactMap { $0["path"] as? String }, ["笔记/a.md"])
        XCTAssertEqual(found["source"] as? String, "files")
        XCTAssertEqual(found["truncated"] as? Bool, false)
        let folders = try call(.search, "", kind: "folder")
        XCTAssertEqual((folders["matches"] as? [[String: Any]])?.compactMap { $0["path"] as? String }, ["笔记"])
        XCTAssertEqual(try call(.search, "笔记", query: "长")["scanned"] as? Int, 2)
        // 覆盖前的快照与执行时不一致则跳过。
        var edit = FilePrompt(action: .overwrite, folder: folder, path: "笔记/a.md", content: "新", provider: .deepseek)
        edit.review = try folder.review(edit)
        XCTAssertEqual(edit.review?.original, Data("原始".utf8))
        XCTAssertNil(folder.perform(edit).error)
        XCTAssertEqual(try folder.read("笔记/a.md"), "新")
        XCTAssertEqual(folder.perform(edit).error, "changed")
        XCTAssertEqual(try call(.overwrite, "笔记/a.md", content: "无快照")["error"] as? String, "changed")
        XCTAssertEqual(try call(.move, "笔记/a.md", to: "笔记/长.txt")["error"] as? String, "exists")
        XCTAssertEqual(try call(.move, "笔记/a.md", to: "缺失/a.md")["error"] as? String, "not_found")
        let moved = try call(.move, "笔记/a.md", to: "b.md")
        XCTAssertEqual(moved["status"] as? String, "moved")
        XCTAssertEqual(moved["to"] as? String, "b.md")
        XCTAssertEqual(try folder.read("b.md"), "新")
        XCTAssertThrowsError(try folder.review(FilePrompt(action: .delete, folder: folder, path: "笔记", provider: .deepseek)))
        XCTAssertEqual(try call(.delete, "b.md")["error"] as? String, "changed")
        XCTAssertEqual(try call(.delete, "笔记/长.txt", review: true)["status"] as? String, "deleted")
        let hidden = root.appending(path: "笔记/.keep")
        try Data().write(to: hidden)
        XCTAssertThrowsError(try folder.review(FilePrompt(action: .delete, folder: folder, path: "笔记", provider: .deepseek))) {
            XCTAssertEqual(FileFailure($0), .notEmpty)
        }
        try manager.removeItem(at: hidden)
        XCTAssertEqual(try call(.delete, "笔记", review: true)["status"] as? String, "deleted")
        XCTAssertEqual(try call(.delete, "b.md", review: true)["status"] as? String, "deleted")
        XCTAssertEqual(try folder.entries().map(\.name), ["二进制.bin"])
    }

    @MainActor
    func testTapSendsOnceAndWorkFinishesWithoutReview() async throws {
        let directory = FileManager.default.temporaryDirectory.appending(path: UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: directory) }
        var calls = 0
        let store = Workspace(engine: Engine(directory: directory)) { _, _, body, _ in
            calls += 1
            let request = try XCTUnwrap(JSONSerialization.jsonObject(with: XCTUnwrap(body)) as? [String: Any])
            XCTAssertEqual(request["stream"] as? Bool, true)
            if request["tools"] == nil {
                return Data(#"{"choices":[{"finish_reason":"stop","message":{"content":"测试回复"}}]}"#.utf8)
            }
            XCTAssertEqual(request["tool_choice"] as? String, "auto")
            XCTAssertFalse(String(describing: request["tools"]).contains("save_checklist"))
            return Data(#"{"choices":[{"finish_reason":"stop","message":{"content":"回答结束"}}]}"#.utf8)
        }
        guard store.configured.isEmpty, store.mode == .ask,
              UserDefaults.standard.string(forKey: Provider.openai.modelPreference) == nil else {
            throw XCTSkip("已有配置")
        }
        guard store.save(UUID().uuidString, model: "example", for: .openai) else { return XCTFail("测试配置创建失败") }
        defer { _ = store.remove(.openai) }
        for _ in 0..<2 {
            store.open(nil)
            store.input = "测试"
            await store.send()
            for _ in 0..<200 where store.waiting || store.busy {
                try await Task.sleep(for: .milliseconds(10))
            }
            XCTAssertEqual(store.tasks.first?.status, "saved")
            XCTAssertTrue(store.input.isEmpty)
        }
        XCTAssertEqual(calls, 2)
        XCTAssertNil(store.active)
    }

    func testSSEBoundaries() async throws {
        let bytes = AsyncStream<UInt8> { stream in
            for byte in "data: 你好🌤\r\n\r\ndata: [DONE]\n\n".utf8 { stream.yield(byte) }
            stream.finish()
        }
        var frames = [String]()
        try await readEvents(bytes) { seq, frame in
            frames.append(frame)
            return seq == 2
        }
        XCTAssertEqual(frames, ["data: 你好🌤\n", "data: [DONE]\n"])
    }
}

extension ModelCatalogTests {
    @MainActor
    func testAttachmentsAndMessageShareOnlyOneTurn() async throws {
        let directory = FileManager.default.temporaryDirectory.appending(path: UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: directory) }
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        let file = directory.appending(path: "笔记.md")
        try Data("临时测试内容".utf8).write(to: file)
        var calls = 0
        let store = Workspace(engine: Engine(directory: directory)) { _, _, body, _ in
            calls += 1
            let request = try XCTUnwrap(JSONSerialization.jsonObject(with: XCTUnwrap(body)) as? [String: Any])
            let messages = try XCTUnwrap(request["messages"] as? [[String: Any]])
            if calls == 1 {
                let parts = try XCTUnwrap(messages.last?["content"] as? [[String: String]])
                XCTAssertEqual(parts.count, 2)
                XCTAssertTrue(parts[0]["text"]?.contains("帮我总结") == true)
                XCTAssertTrue(parts[1]["text"]?.contains("临时测试内容") == true)
                XCTAssertFalse(String(describing: request).contains(directory.path))
            } else {
                XCTAssertFalse(String(describing: request).contains("临时测试内容"))
            }
            return Data(#"{"choices":[{"finish_reason":"stop","message":{"content":"已收到"}}]}"#.utf8)
        }
        guard store.configured.isEmpty, UserDefaults.standard.string(forKey: Provider.deepseek.modelPreference) == nil else {
            throw XCTSkip("已有配置")
        }
        XCTAssertTrue(store.save(UUID().uuidString, model: "example", for: .deepseek))
        defer { _ = store.remove(.deepseek) }
        await store.attach([file])
        XCTAssertTrue(store.canSend)
        store.removeAttachment(try XCTUnwrap(store.attachments.first))
        XCTAssertFalse(store.canSend)
        store.input = "帮我总结"
        await store.attach([file])
        XCTAssertEqual(calls, 0)
        try Data("后来改过".utf8).write(to: file)
        await store.send()
        for _ in 0..<200 where store.waiting || store.busy { try await Task.sleep(for: .milliseconds(10)) }
        XCTAssertTrue(store.attachments.isEmpty)
        XCTAssertTrue(store.tasks.first?.goal.contains("笔记.md") == true)
        XCTAssertTrue(FileManager.default.fileExists(atPath: directory.appending(path: "attachments").path))
        store.input = "继续"
        await store.send()
        for _ in 0..<200 where store.waiting || store.busy { try await Task.sleep(for: .milliseconds(10)) }
        XCTAssertEqual(calls, 2)
        await store.clearHistory()
        XCTAssertFalse(FileManager.default.fileExists(atPath: directory.appending(path: "attachments").path))
        XCTAssertTrue(FileManager.default.fileExists(atPath: file.path))
    }

    func testFilePartsAndBounds() throws {
        let pdf = try Attachment(name: "a.pdf", data: Data("%PDF-1.6".utf8))
        let image = try Attachment(name: "a.jpg", data: Data([255,216,255,0]))
        XCTAssertEqual(pdf.part(responses: true)["type"] as? String, "input_file")
        XCTAssertEqual(pdf.part(responses: false)["type"] as? String, "file")
        XCTAssertEqual(image.part(responses: true)["type"] as? String, "input_image")
        XCTAssertEqual(image.part(responses: false)["type"] as? String, "image_url")
        XCTAssertThrowsError(try Attachment(name: "../a", data: Data()))
        XCTAssertThrowsError(try Attachment(name: "a", data: Data([0])))
        XCTAssertThrowsError(try Attachment(name: "a", data: Data(repeating: 65, count: 131073)))
    }

    func testStreamViaEngine() async throws {
        let directory = FileManager.default.temporaryDirectory.appending(path: UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: directory) }
        let engine = Engine(directory: directory)
        let start = Data(#"{"op":"start","v":1,"goal":"问","kind":"chat","grant":"once","stream":true,"model":"example"}"#.utf8)
        let snapshot = try await engine.execute(start)
        let id = try XCTUnwrap(snapshot.tasks.first?.id)
        let delta = #"data: {"choices":[{"delta":{"content":"答 🌤"},"finish_reason":"stop"}]}"#
        let partial = try await engine.receive(id, seq: 1, frame: delta)
        XCTAssertEqual(partial.preview, "答 🌤")
        let final = try await engine.receive(id, seq: 2, frame: "data: [DONE]")
        XCTAssertTrue(final.finished)
        let latest = try await Engine(directory: directory).execute(Data(#"{"v":1,"op":"list"}"#.utf8))
        XCTAssertEqual(latest.tasks.first?.label, "已回复")
        XCTAssertEqual(latest.tasks.first?.text, "答 🌤")
    }
}

extension ModelCatalogTests {
    @MainActor
    func testDefaultWorkspaceOnlyContainsItsOwnFiles() throws {
        let directory = FileManager.default.temporaryDirectory.appending(path: UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: directory) }
        let store = Workspace(engine: Engine(directory: directory))
        let home = store.folder
        XCTAssertTrue(home.isDefault)
        XCTAssertEqual(home.title, "默认工作区")
        func create(_ path: String, _ content: String) -> String? {
            let receipt = home.perform(FilePrompt(action: .create, folder: home, path: path, content: content, provider: .deepseek))
            return receipt.error ?? "created"
        }
        XCTAssertEqual(create("备忘.txt", "本机"), "created")
        XCTAssertEqual(create("备忘.txt", "重复"), "exists")
        XCTAssertNil(home.perform(FilePrompt(action: .folder, folder: home, path: "子目录", provider: .deepseek)).error)
        XCTAssertEqual(create("子目录/记录.md", "嵌套"), "created")
        XCTAssertEqual(try home.read("子目录/记录.md"), "嵌套")
        try Data("附件".utf8).write(to: directory.appending(component: "附件.txt"))
        XCTAssertEqual(try home.entries().map(\.name), ["子目录", "备忘.txt"])
        XCTAssertThrowsError(try home.read("../附件.txt"))
        let reopened = Workspace(engine: Engine(directory: directory))
        XCTAssertEqual(try reopened.folder.read("备忘.txt"), "本机")
        store.folder = LocalFolder(root: directory.appending(path: "指定目录"))
        XCTAssertFalse(store.folder.isDefault)
        store.resetFolder()
        XCTAssertEqual(store.folder, home)
    }

    @MainActor
    func testChatContinuesAfterReopenAndNew() async throws {
        let directory = FileManager.default.temporaryDirectory.appending(path: UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: directory) }
        var inputs = [[String]]()
        let transport: Workspace.Transport = { _, _, body, _ in
            let request = try XCTUnwrap(JSONSerialization.jsonObject(with: XCTUnwrap(body)) as? [String: Any])
            let messages = try XCTUnwrap(request["messages"] as? [[String: String]])
            inputs.append(messages.filter { $0["role"] != "system" }.compactMap { $0["content"] })
            return Data(#"{"choices":[{"finish_reason":"stop","message":{"content":"成都"}}]}"#.utf8)
        }
        let store = Workspace(engine: Engine(directory: directory), transport: transport)
        guard store.configured.isEmpty, store.mode == .ask,
              UserDefaults.standard.string(forKey: Provider.deepseek.modelPreference) == nil else {
            throw XCTSkip("已有配置")
        }
        XCTAssertTrue(store.save(UUID().uuidString, model: "example", for: .deepseek))
        defer { _ = store.remove(.deepseek) }

        func send(_ workspace: Workspace, _ text: String) async throws {
            workspace.input = text
            await workspace.send()
            for _ in 0..<200 where workspace.waiting || workspace.busy {
                try await Task.sleep(for: .milliseconds(10))
            }
            XCTAssertNil(workspace.error)
            XCTAssertEqual(workspace.tasks.first?.status, "saved")
            XCTAssertTrue(workspace.input.isEmpty)
        }
        XCTAssertTrue(store.folder.isDefault)
        let chosen = LocalFolder(root: directory.appending(path: "指定目录"))
        store.folder = chosen
        store.setAccess(.full)
        try await send(store, "四川省会")
        XCTAssertEqual(store.folder, chosen)
        let first = try XCTUnwrap(store.current)
        store.input = "草稿"
        XCTAssertEqual(store.current, first)
        XCTAssertEqual(store.input, "草稿")
        store.open(nil)
        XCTAssertNil(store.current)
        XCTAssertTrue(store.folder.isDefault)
        XCTAssertEqual(store.mode, .ask)
        XCTAssertTrue(store.input.isEmpty)
        try await send(store, "另一话题")
        XCTAssertNotEqual(store.current, first)
        store.open(store.tasks.last)
        XCTAssertEqual(store.folder, chosen)
        XCTAssertEqual(store.mode, .ask)
        XCTAssertEqual(store.input, "草稿")
        try await send(store, "推荐景点")
        XCTAssertEqual(store.tasks.count, 2)
        XCTAssertEqual(store.tasks.first?.title, "四川省会")
        let latest = try XCTUnwrap(store.tasks.first)
        let reopened = Workspace(engine: Engine(directory: directory), transport: transport)
        await reopened.reload()
        reopened.open(reopened.tasks.first)
        let earlier = try await reopened.earlier(thread: first, before: latest.id)
        XCTAssertEqual(earlier.map(\.goal), ["四川省会"])
        try await send(reopened, "还有呢")
        XCTAssertEqual(reopened.current, first)
        XCTAssertEqual(inputs, [["四川省会"], ["另一话题"], ["四川省会","成都","推荐景点"],
                                ["四川省会","成都","推荐景点","成都","还有呢"]])
        await reopened.clearHistory()
        XCTAssertNil(reopened.current)
        XCTAssertTrue(reopened.tasks.isEmpty)
    }
}

extension ModelCatalogTests {
    @MainActor
    func testQuestionAndFileDenialContinueSameThread() async throws {
        let directory = FileManager.default.temporaryDirectory.appending(path: UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: directory) }
        var calls = 0
        let store = Workspace(engine: Engine(directory: directory)) { _, _, body, _ in
            calls += 1
            let request = String(decoding: try XCTUnwrap(body), as: UTF8.self)
            if calls == 3 {
                XCTAssertTrue(request.contains("permission_denied"))
                return Data(#"{"choices":[{"finish_reason":"stop","message":{"content":"未授权"}}]}"#.utf8)
            }
            if calls == 2 { XCTAssertTrue(request.contains("哪个文件")); XCTAssertTrue(request.contains("笔记.txt")) }
            let name = calls == 1 ? "ask_user" : "read_text_file"
            let args = calls == 1 ? #"{"question":"哪个文件？","options":["甲.txt","乙.txt"]}"# : #"{"scope":"workspace","path":"笔记.txt"}"#
            let call: [String: Any] = ["id":"x", "type":"function", "function":["name":name, "arguments":args]]
            let choice: [String: Any] = ["finish_reason":"tool_calls", "message":["tool_calls":[call]]]
            return try JSONSerialization.data(withJSONObject: ["choices":[choice]])
        }
        guard store.configured.isEmpty, store.mode == .ask,
              UserDefaults.standard.string(forKey: Provider.deepseek.modelPreference) == nil else { throw XCTSkip("已有配置") }
        XCTAssertTrue(store.save(UUID().uuidString, model: "example", for: .deepseek))
        defer { _ = store.remove(.deepseek) }
        store.input = "帮我查看文件"
        await store.send()
        for _ in 0..<200 where store.waiting || store.busy { try await Task.sleep(for: .milliseconds(10)) }
        let thread = try XCTUnwrap(store.current)
        XCTAssertEqual(store.tasks.first?.options, ["甲.txt","乙.txt"])
        XCTAssertNil(store.active)
        store.input = "笔记.txt"
        await store.send()
        for _ in 0..<200 where store.prompt == nil { try await Task.sleep(for: .milliseconds(10)) }
        let prompt = try XCTUnwrap(store.prompt)
        XCTAssertEqual(prompt.path, "笔记.txt")
        XCTAssertEqual(prompt.action, .read)
        store.resolve(prompt, allow: false)
        for _ in 0..<200 where store.waiting || store.busy { try await Task.sleep(for: .milliseconds(10)) }
        XCTAssertEqual(store.current, thread)
        XCTAssertEqual(store.tasks.count, 1)
        XCTAssertEqual(store.tasks.first?.text, "未授权")
        XCTAssertEqual(calls, 3)
    }
}

extension ModelCatalogTests {
    @MainActor
    func testStreamingWorkPlaysInOrderAndFinishesWithoutFlash() async throws {
        let directory = FileManager.default.temporaryDirectory.appending(path: UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: directory) }
        let content = String(repeating: "很长的一段话🌈", count: 80)
        let store = Workspace(engine: Engine(directory: directory)) { _, _, _, onFrame in
            let frame = try XCTUnwrap(onFrame)
            let start = try await frame(1, #"data: {"choices":[{"delta":{"content":"开始","reasoning_content":"隐藏"}}]}"#)
            XCTAssertFalse(start)
            try await Task.sleep(for: .milliseconds(200))
            let delta = #"data: {"choices":[{"delta":{"content":"\#(content)"},"finish_reason":"stop"}]}"#
            let second = try await frame(2, delta)
            XCTAssertFalse(second)
            let end = try await frame(3, "data: [DONE]")
            XCTAssertTrue(end)
            return Data()
        }
        guard store.configured.isEmpty, store.mode == .ask,
              UserDefaults.standard.string(forKey: Provider.deepseek.modelPreference) == nil else { throw XCTSkip("已有配置") }
        XCTAssertTrue(store.save(UUID().uuidString, model: "example", for: .deepseek))
        defer { _ = store.remove(.deepseek) }
        store.input = "测试工作回复"
        await store.send()
        for _ in 0..<100 where store.preview.isEmpty { try await Task.sleep(for: .milliseconds(5)) }
        XCTAssertEqual(store.preview, "开始")
        XCTAssertTrue(store.waiting)
        for _ in 0..<200 where store.waiting || store.busy { try await Task.sleep(for: .milliseconds(10)) }
        XCTAssertTrue(store.preview.count < content.count)
        XCTAssertEqual(store.tasks.first?.text, "开始" + content)
        for _ in 0..<160 where store.playing != nil { try await Task.sleep(for: .milliseconds(12)) }
        XCTAssertNil(store.playing)
        XCTAssertEqual(store.preview, "开始" + content)
    }
}

extension ModelCatalogTests {
    @MainActor
    func testDeleteAlwaysShowsOneApprovalAndRejectsReplay() async throws {
        let directory = FileManager.default.temporaryDirectory.appending(path: UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: directory) }
        let folder = LocalFolder(root: directory.appending(path: "笔记"))
        try FileManager.default.createDirectory(at: folder.root, withIntermediateDirectories: true)
        try Data("留存".utf8).write(to: folder.root.appending(path: "草稿.txt"))
        var outputs = [String]()
        let store = Workspace(engine: Engine(directory: directory)) { _, _, body, _ in
            let request = try XCTUnwrap(JSONSerialization.jsonObject(with: XCTUnwrap(body)) as? [String: Any])
            let messages = try XCTUnwrap(request["messages"] as? [[String: Any]])
            if let last = messages.last, last["role"] as? String == "tool" {
                outputs.append(last["content"] as? String ?? "")
                return Data(#"{"choices":[{"finish_reason":"stop","message":{"content":"已处理"}}]}"#.utf8)
            }
            return Data(#"{"choices":[{"finish_reason":"tool_calls","message":{"tool_calls":[{"id":"file","type":"function","function":{"name":"delete_file","arguments":"{\"scope\":\"workspace\",\"path\":\"草稿.txt\"}"}}]}}]}"#.utf8)
        }
        guard store.configured.isEmpty, UserDefaults.standard.string(forKey: Provider.deepseek.modelPreference) == nil else {
            throw XCTSkip("已有配置")
        }
        XCTAssertTrue(store.save(UUID().uuidString, model: "example", for: .deepseek))
        defer { _ = store.remove(.deepseek) }
        store.folder = folder
        store.setAccess(.full)
        var previous: FilePrompt?
        for allow in [false, true] {
            store.input = "删除草稿.txt"
            await store.send()
            for _ in 0..<200 where store.prompt == nil { try await Task.sleep(for: .milliseconds(10)) }
            let prompt = try XCTUnwrap(store.prompt)
            XCTAssertEqual(prompt.action, .delete)
            XCTAssertNotNil(prompt.review)
            XCTAssertEqual(try folder.read(prompt.path), "留存")
            if let previous {
                store.resolve(previous, allow: true)
                XCTAssertEqual(store.prompt?.id, prompt.id)
            } else {
                let host = UIHostingController(rootView: ApprovalPreview(store: store))
                host.view.frame = CGRect(x: 0, y: 0, width: 402, height: 680)
                host.view.layoutIfNeeded()
                let image = UIGraphicsImageRenderer(size: host.view.bounds.size).image { _ in
                    host.view.drawHierarchy(in: host.view.bounds, afterScreenUpdates: true)
                }
                let attachment = XCTAttachment(image: image)
                attachment.name = "approval-test"
                attachment.lifetime = .keepAlways
                add(attachment)
            }
            store.resolve(prompt, allow: allow)
            for _ in 0..<200 where store.waiting || store.busy { try await Task.sleep(for: .milliseconds(10)) }
            XCTAssertEqual(store.tasks.first?.status, "saved")
            XCTAssertEqual(store.tasks.first?.text, "已处理")
            XCTAssertEqual(store.tasks.first?.activity.map(\.label), [(allow ? "已完成" : "已拒绝") + " · 删除「草稿.txt」"])
            previous = prompt
        }
        XCTAssertEqual(outputs.count, 2)
        XCTAssertTrue(outputs[0].contains("permission_denied"))
        XCTAssertTrue(outputs[1].contains(#""status":"deleted""#))
        XCTAssertThrowsError(try folder.read("草稿.txt"))
        store.resetFolder()
        XCTAssertEqual(store.mode, .ask)
    }
}

// 用临时工作区查看输入框和操作菜单的相对位置，不接入在线模型。
private struct ApprovalPreview: View {
    @ObservedObject var store: Workspace
    @FocusState var focus: Bool
    var body: some View {
        VStack {
            if let job = store.active { Conversation(store: store, job: job) }
            Spacer()
            Composer(store: store, editing: $focus) { _ in }
        }.background(paper)
    }
}

extension ModelCatalogTests {
    func testPhotoSearchUsesCalendarDates() throws {
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = try XCTUnwrap(TimeZone(identifier: "America/Los_Angeles"))
        let now = try XCTUnwrap(calendar.date(from: DateComponents(year: 2026, month: 3, day: 9, hour: 9)))
        let action = LocalSearch(tool: "search_photos", args: ["days": 1, "offset": 1], now: now, calendar: calendar)
        guard case .photos(let period) = action else { return XCTFail("未解析日期") }
        XCTAssertEqual(period.duration, 23 * 3600)
        XCTAssertEqual(calendar.component(.day, from: period.start), 8)
        XCTAssertNil(LocalSearch(tool: "search_photos", args: ["days": 1, "offset": 0, "delete": true]))
        XCTAssertNil(LocalSearch(tool: "search_photos", args: ["days": 0, "offset": 0]))
    }

    @MainActor
    func testAgentLoopSearchesReadsAndWritesWithRelativePaths() async throws {
        let directory = FileManager.default.temporaryDirectory.appending(path: UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: directory) }
        let root = directory.appending(path: "授权")
        let nested = root.appending(path: "资料")
        try FileManager.default.createDirectory(at: nested, withIntermediateDirectories: true)
        let folder = LocalFolder(root: root)
        let target = nested.appending(path: "唯一目标.TXT")
        try Data("保留".utf8).write(to: target)
        try Data("隐藏".utf8).write(to: root.appending(path: ".唯一隐藏.txt"))
        try FileManager.default.createSymbolicLink(at: root.appending(path: "唯一链接.txt"), withDestinationURL: target)
        let steps = [
            ("search_files", #"{"scope":"workspace","path":"","query":"唯一","type":"any"}"#),
            ("read_text_file", #"{"scope":"workspace","path":"资料/唯一目标.TXT"}"#),
            ("create_text_file", #"{"scope":"workspace","path":"资料/摘要.md","content":"摘要"}"#),
        ]
        var seen = [String]()
        let store = Workspace(engine: Engine(directory: directory)) { _, _, body, _ in
            let request = try XCTUnwrap(JSONSerialization.jsonObject(with: XCTUnwrap(body)) as? [String: Any])
            let messages = try XCTUnwrap(request["messages"] as? [[String: Any]])
            seen = messages.filter { $0["role"] as? String == "tool" }.compactMap { $0["content"] as? String }
            guard seen.count < steps.count else {
                return Data(#"{"choices":[{"finish_reason":"stop","message":{"content":"完成"}}]}"#.utf8)
            }
            let (name, args) = steps[seen.count]
            let call: [String: Any] = ["id": "c\(seen.count)", "type": "function", "function": ["name": name, "arguments": args]]
            let choice: [String: Any] = ["finish_reason": "tool_calls", "message": ["tool_calls": [call]]]
            return try JSONSerialization.data(withJSONObject: ["choices": [choice]])
        }
        guard store.configured.isEmpty, UserDefaults.standard.string(forKey: Provider.deepseek.modelPreference) == nil else {
            throw XCTSkip("已有配置")
        }
        XCTAssertTrue(store.save(UUID().uuidString, model: "example", for: .deepseek))
        defer { _ = store.remove(.deepseek) }
        store.folder = folder
        store.setAccess(.assisted)
        store.input = "找到唯一目标并写摘要"
        await store.send()
        // 帮我批准：查找自动执行，读取和新建逐次询问。
        for expected in [FileAction.read, .create] {
            for _ in 0..<300 where store.prompt == nil { try await Task.sleep(for: .milliseconds(10)) }
            let prompt = try XCTUnwrap(store.prompt)
            XCTAssertEqual(prompt.action, expected)
            XCTAssertEqual(prompt.folder, folder)
            store.resolve(prompt, allow: true)
            for _ in 0..<100 where store.prompt?.id == prompt.id { try await Task.sleep(for: .milliseconds(10)) }
        }
        for _ in 0..<300 where store.waiting || store.busy { try await Task.sleep(for: .milliseconds(10)) }
        XCTAssertNil(store.error)
        XCTAssertEqual(store.tasks.first?.text, "完成")
        XCTAssertEqual(seen.count, 3)
        XCTAssertTrue(seen[0].contains(#""path":"资料/唯一目标.TXT""#))
        XCTAssertFalse(seen[0].contains("隐藏"))
        XCTAssertFalse(seen[0].contains("链接"))
        XCTAssertTrue(seen[1].contains("保留"))
        XCTAssertTrue(seen[2].contains(#""status":"created""#))
        XCTAssertEqual(try folder.read("资料/摘要.md"), "摘要")
        XCTAssertEqual(store.tasks.first?.activity.map(\.label), [
            "已完成 · 查找「唯一」（共 1 项）", "已完成 · 读取「资料/唯一目标.TXT」", "已完成 · 新建「资料/摘要.md」",
        ])
    }

    @MainActor
    func testMusicSearchUsesOnlyWorkspace() async throws {
        let directory = FileManager.default.temporaryDirectory.appending(path: UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: directory) }
        var calls = 0
        let answer = "工作区内没有找到，可以通过「＋」→「工作区」→「选择文件夹」指定音乐目录。"
        let store = Workspace(engine: Engine(directory: directory)) { _, _, body, _ in
            let data = try XCTUnwrap(body)
            let request = try XCTUnwrap(JSONSerialization.jsonObject(with: data) as? [String: Any])
            let messages = try XCTUnwrap(request["messages"] as? [[String: Any]])
            let instructions = try XCTUnwrap(messages.first?["content"] as? String)
            XCTAssertTrue(instructions.contains("Search the workspace first"))
            XCTAssertTrue(instructions.contains("「＋」→「工作区」→「选择文件夹」"))
            XCTAssertFalse(String(decoding: data, as: UTF8.self).contains(#""device""#))
            calls += 1
            if calls == 1 {
                return Data(#"{"choices":[{"finish_reason":"tool_calls","message":{"tool_calls":[{"id":"music","type":"function","function":{"name":"search_files","arguments":"{\"scope\":\"workspace\",\"path\":\"\",\"query\":\"\",\"type\":\"audio\"}"}}]}}]}"#.utf8)
            }
            let output = try XCTUnwrap(messages.last?["content"] as? String)
            XCTAssertTrue(output.contains(#""matches":[]"#))
            return try JSONSerialization.data(withJSONObject: ["choices": [["finish_reason": "stop", "message": ["content": answer]]]])
        }
        guard store.configured.isEmpty, UserDefaults.standard.string(forKey: Provider.deepseek.modelPreference) == nil else {
            throw XCTSkip("已有配置")
        }
        XCTAssertTrue(store.save(UUID().uuidString, model: "example", for: .deepseek))
        defer { _ = store.remove(.deepseek) }
        store.setAccess(.assisted)
        store.input = "我 QQ 音乐下载的歌在哪"
        await store.send()
        for _ in 0..<300 where store.waiting || store.busy { try await Task.sleep(for: .milliseconds(10)) }
        XCTAssertNil(store.prompt)
        XCTAssertEqual(calls, 2)
        XCTAssertEqual(store.tasks.first?.text, answer)
    }

    @MainActor
    func testRepeatedActionReturnsDuplicateReceipt() async throws {
        let directory = FileManager.default.temporaryDirectory.appending(path: UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: directory) }
        var seen = [String]()
        let store = Workspace(engine: Engine(directory: directory)) { _, _, body, _ in
            let request = try XCTUnwrap(JSONSerialization.jsonObject(with: XCTUnwrap(body)) as? [String: Any])
            let messages = try XCTUnwrap(request["messages"] as? [[String: Any]])
            seen = messages.filter { $0["role"] as? String == "tool" }.compactMap { $0["content"] as? String }
            // 连续 2 次 duplicate_call 后（共第 3 步）即触发防空转熔断，强制下一轮 tool_choice=none 收尾。
            guard seen.count < 3 else {
                XCTAssertEqual(request["tool_choice"] as? String, "none")
                return Data(#"{"choices":[{"finish_reason":"stop","message":{"content":"列完了"}}]}"#.utf8)
            }
            let call: [String: Any] = ["id": "l\(seen.count)", "type": "function",
                                       "function": ["name": "list_files", "arguments": #"{"scope":"workspace","path":""}"#]]
            let choice: [String: Any] = ["finish_reason": "tool_calls", "message": ["tool_calls": [call]]]
            return try JSONSerialization.data(withJSONObject: ["choices": [choice]])
        }
        guard store.configured.isEmpty, UserDefaults.standard.string(forKey: Provider.deepseek.modelPreference) == nil else {
            throw XCTSkip("已有配置")
        }
        XCTAssertTrue(store.save(UUID().uuidString, model: "example", for: .deepseek))
        defer { _ = store.remove(.deepseek) }
        store.setAccess(.assisted)
        store.input = "列出工作区"
        await store.send()
        for _ in 0..<300 where store.waiting || store.busy { try await Task.sleep(for: .milliseconds(10)) }
        XCTAssertEqual(seen.count, 3)
        XCTAssertTrue(seen.first?.contains(#""entries""#) == true)
        XCTAssertTrue(seen.dropFirst().allSatisfy { $0 == #"{"error":"duplicate_call"}"# })
        XCTAssertEqual(store.tasks.first?.text, "列完了")
        XCTAssertEqual(store.tasks.first?.activity.count, 1)
    }

    @MainActor
    func testDeviceScopeIsUnsupportedOnIOS() async throws {
        let directory = FileManager.default.temporaryDirectory.appending(path: UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: directory) }
        var seen = [String]()
        let store = Workspace(engine: Engine(directory: directory)) { _, _, body, _ in
            let request = try XCTUnwrap(JSONSerialization.jsonObject(with: XCTUnwrap(body)) as? [String: Any])
            let messages = try XCTUnwrap(request["messages"] as? [[String: Any]])
            seen = messages.filter { $0["role"] as? String == "tool" }.compactMap { $0["content"] as? String }
            if !seen.isEmpty {
                return Data(#"{"choices":[{"finish_reason":"stop","message":{"content":"不支持"}}]}"#.utf8)
            }
            return Data(#"{"choices":[{"finish_reason":"tool_calls","message":{"tool_calls":[{"id":"d","type":"function","function":{"name":"list_files","arguments":"{\"scope\":\"device\",\"path\":\"\"}"}}]}}]}"#.utf8)
        }
        guard store.configured.isEmpty, UserDefaults.standard.string(forKey: Provider.deepseek.modelPreference) == nil else {
            throw XCTSkip("已有配置")
        }
        XCTAssertTrue(store.save(UUID().uuidString, model: "example", for: .deepseek))
        defer { _ = store.remove(.deepseek) }
        store.input = "列出手机文件"
        await store.send()
        for _ in 0..<300 where store.waiting || store.busy { try await Task.sleep(for: .milliseconds(10)) }
        XCTAssertNil(store.prompt)
        XCTAssertEqual(seen, [#"{"error":"unsupported"}"#])
        XCTAssertEqual(store.tasks.first?.text, "不支持")
    }
}

#if targetEnvironment(simulator)
import Photos

extension ModelCatalogTests {
    func testGrantedSimulatorAlbumSearchIsReadOnly() async throws {
        guard ProcessInfo.processInfo.environment["SIMULATOR_DEVICE_NAME"]?.hasPrefix("Suyori-search-QA") == true,
              PHPhotoLibrary.authorizationStatus(for: .readWrite) == .authorized else {
            throw XCTSkip("专用模拟器需预先授权并导入测试照片")
        }
        let search = try XCTUnwrap(LocalSearch(tool: "search_photos", args: ["days": 31, "offset": 0]))
        let hits = try await search.find()
        XCTAssertFalse(hits.photos.isEmpty)
        XCTAssertFalse(hits.accepts([]))
        XCTAssertFalse(hits.accepts([hits.count]))
    }
}
#endif
