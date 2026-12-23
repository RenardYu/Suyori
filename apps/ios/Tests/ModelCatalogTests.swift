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
            XCTAssertEqual(mode.allows(.read), mode == .full)
            XCTAssertEqual(mode.allows(.create), mode == .full)
            for action in [FileAction.overwrite, .move, .delete] {
                XCTAssertFalse(mode.allows(action))
            }
        }
    }

    func testChangesOnTemporaryFiles() throws {
        let manager = FileManager.default
        let root = manager.temporaryDirectory.appending(path: UUID().uuidString)
        defer { try? manager.removeItem(at: root) }
        let target = root.appending(path: "目标")
        try manager.createDirectory(at: target, withIntermediateDirectories: true)
        let source = LocalFolder(root: root)
        let destination = LocalFolder(root: target)
        func prompt(_ action: FileAction, name: String = "笔记.txt") -> FilePrompt {
            FilePrompt(action: action, name: name, content: "短", provider: .deepseek)
        }
        let edit = prompt(.overwrite), move = prompt(.move), delete = prompt(.delete)
        XCTAssertThrowsError(try source.review(edit))
        XCTAssertThrowsError(try source.review(prompt(.delete, name: "目标")))
        try manager.createSymbolicLink(at: root.appending(path: "链接"), withDestinationURL: target)
        XCTAssertThrowsError(try source.review(prompt(.move, name: "链接")))
        XCTAssertEqual(try source.create(edit.name, content: "原始文件"), "created")
        let old = try source.review(edit)
        XCTAssertEqual(try source.change(edit, review: old, destination: nil), "overwritten")
        XCTAssertEqual(try source.read(edit.name), "短")
        XCTAssertEqual(try source.change(edit, review: old, destination: nil), "changed")
        XCTAssertEqual(try destination.create(edit.name, content: "同名"), "created")
        let current = try source.review(move)
        XCTAssertEqual(try source.change(move, review: current, destination: destination), "exists")
        XCTAssertEqual(try destination.read(edit.name), "同名")
        XCTAssertEqual(try destination.change(delete, review: destination.review(delete), destination: nil), "deleted")
        XCTAssertEqual(try source.change(move, review: current, destination: destination), "moved")
        XCTAssertThrowsError(try source.read(edit.name))
        XCTAssertEqual(try destination.read(edit.name), "短")
        XCTAssertEqual(try destination.change(delete, review: destination.review(delete), destination: nil), "deleted")
        XCTAssertTrue(try destination.entries().isEmpty)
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
        XCTAssertEqual(try home.create("备忘.txt", content: "本机"), "created")
        XCTAssertEqual(try home.create("备忘.txt", content: "重复"), "exists")
        try Data("附件".utf8).write(to: directory.appending(component: "附件.txt"))
        XCTAssertEqual(try home.entries().map(\.name), ["备忘.txt"])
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
            let args = calls == 1 ? #"{"question":"哪个文件？","options":["甲.txt","乙.txt"]}"# : #"{"name":"笔记.txt"}"#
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
        XCTAssertEqual(prompt.name, "笔记.txt")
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
        XCTAssertEqual(try folder.create("草稿.txt", content: "留存"), "created")
        var calls = 0
        let store = Workspace(engine: Engine(directory: directory)) { _, _, _, _ in
            calls += 1
            return Data(#"{"choices":[{"finish_reason":"tool_calls","message":{"tool_calls":[{"id":"file","type":"function","function":{"name":"delete_file","arguments":"{\"name\":\"草稿.txt\"}"}}]}}]}"#.utf8)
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
            let review = try folder.review(prompt)
            XCTAssertEqual(try folder.read(prompt.name), "留存")
            if let previous {
                store.resolve(previous, allow: true, review: review)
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
            store.resolve(prompt, allow: allow, review: review)
            for _ in 0..<200 where store.waiting || store.busy { try await Task.sleep(for: .milliseconds(10)) }
            XCTAssertEqual(store.tasks.first?.status, "saved")
            XCTAssertTrue(store.tasks.first?.text.contains(allow ? "已删除" : "已取消") == true)
            previous = prompt
        }
        XCTAssertThrowsError(try folder.read("草稿.txt"))
        XCTAssertEqual(calls, 2)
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
    func testLocalSearchApprovalAndSeparateDeletion() async throws {
        let directory = FileManager.default.temporaryDirectory.appending(path: UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: directory) }
        let root = directory.appending(path: "授权")
        let nested = root.appending(path: "资料")
        try FileManager.default.createDirectory(at: nested, withIntermediateDirectories: true)
        let folder = LocalFolder(root: root)
        let target = nested.appending(path: "唯一目标.TXT")
        try Data("保留".utf8).write(to: target)
        try Data("隐藏".utf8).write(to: root.appending(path: ".隐藏.txt"))
        try FileManager.default.createSymbolicLink(at: root.appending(path: "链接.txt"), withDestinationURL: target)
        var calls = 0
        let store = Workspace(engine: Engine(directory: directory)) { _, _, body, _ in
            calls += 1
            XCTAssertFalse(String(decoding: try XCTUnwrap(body), as: UTF8.self).contains("唯一目标"))
            return Data(#"{"choices":[{"finish_reason":"tool_calls","message":{"tool_calls":[{"id":"find","type":"function","function":{"name":"search_files","arguments":"{\"query\":\".txt\"}"}}]}}]}"#.utf8)
        }
        guard store.configured.isEmpty, UserDefaults.standard.string(forKey: Provider.deepseek.modelPreference) == nil else {
            throw XCTSkip("已有配置")
        }
        XCTAssertTrue(store.save(UUID().uuidString, model: "example", for: .deepseek))
        defer { _ = store.remove(.deepseek) }
        store.folder = folder
        for mode in [AccessMode.ask, .assisted, .full] {
            store.setAccess(mode)
            store.input = "帮我查找文本文件"
            await store.send()
            for _ in 0..<200 where store.searchPrompt == nil { try await Task.sleep(for: .milliseconds(10)) }
            if mode != .full {
                let request = try XCTUnwrap(store.searchPrompt)
                XCTAssertNil(request.hits)
                store.resolveSearch(request, allow: mode != .ask)
                if mode == .ask {
                    for _ in 0..<200 where store.waiting { try await Task.sleep(for: .milliseconds(10)) }
                    XCTAssertTrue(store.tasks.first?.text.contains("已取消") == true)
                    XCTAssertTrue(FileManager.default.fileExists(atPath: target.path))
                    continue
                }
                for _ in 0..<200 where store.searchPrompt == nil { try await Task.sleep(for: .milliseconds(10)) }
            }
            let review = try XCTUnwrap(store.searchPrompt)
            let hits = try XCTUnwrap(review.hits)
            XCTAssertEqual(hits.files.map(\.name), ["唯一目标.TXT"])
            XCTAssertEqual(try Data(contentsOf: target), Data("保留".utf8))
            store.resolveSearch(review, allow: true, selected: [1])
            XCTAssertEqual(store.searchPrompt?.id, review.id)
            store.resolveSearch(review, allow: mode == .full, selected: [0])
            store.resolveSearch(review, allow: true, selected: [0])
            for _ in 0..<200 where store.waiting || store.busy { try await Task.sleep(for: .milliseconds(10)) }
            XCTAssertTrue(store.tasks.first?.text.contains(mode == .full ? "已删除" : "未删除") == true)
            XCTAssertEqual(FileManager.default.fileExists(atPath: target.path), mode != .full)
        }
        XCTAssertEqual(calls, 3)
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
        let hits = try await search.find(in: LocalFolder(appDirectory: .temporaryDirectory), provider: .deepseek)
        XCTAssertFalse(hits.photos.isEmpty)
        XCTAssertFalse(hits.accepts([]))
        XCTAssertFalse(hits.accepts([hits.count]))
        XCTAssertTrue(hits.files.isEmpty)
    }
}
#endif
