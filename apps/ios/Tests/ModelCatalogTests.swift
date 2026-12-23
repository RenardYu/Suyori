import XCTest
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
    func testLegacyAccessModes() {
        for value in [nil, "ask", "direct", "standard"] {
            XCTAssertEqual(AccessMode.restore(value), .standard)
        }
        XCTAssertEqual(AccessMode.restore("local"), .local)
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
        guard store.configured.isEmpty, store.mode == .standard,
              UserDefaults.standard.string(forKey: Provider.openai.modelPreference) == nil else {
            throw XCTSkip("已有配置")
        }
        guard store.save(UUID().uuidString, model: "example", for: .openai) else { return XCTFail("测试配置创建失败") }
        defer { _ = store.remove(.openai) }
        for kind in [ActivityKind.chat, .work] {
            store.open(nil, kind: kind)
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
    func testSeparateDrafts() {
        let store = Workspace()
        store.input = "工作"
        store.open(nil, kind: .chat)
        XCTAssertEqual(store.input, "")
        store.input = "聊天"
        store.open(nil, kind: .work)
        XCTAssertEqual(store.input, "工作")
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
    func testChatContinuesAfterTabSwitchReopenAndNew() async throws {
        let directory = FileManager.default.temporaryDirectory.appending(path: UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: directory) }
        var inputs = [[String]]()
        let transport: Workspace.Transport = { _, _, body, _ in
            let request = try XCTUnwrap(JSONSerialization.jsonObject(with: XCTUnwrap(body)) as? [String: Any])
            let messages = try XCTUnwrap(request["messages"] as? [[String: String]])
            inputs.append(messages.compactMap { $0["content"] })
            return Data(#"{"choices":[{"finish_reason":"stop","message":{"content":"成都"}}]}"#.utf8)
        }
        let store = Workspace(engine: Engine(directory: directory), transport: transport)
        guard store.configured.isEmpty, store.mode == .standard,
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
        store.switchTab(.chat)
        try await send(store, "四川省会")
        let first = try XCTUnwrap(store.current)
        store.input = "草稿"
        store.switchTab(.work)
        store.switchTab(.chat)
        XCTAssertEqual(store.current, first)
        XCTAssertEqual(store.input, "草稿")
        store.open(nil)
        XCTAssertNil(store.current)
        XCTAssertTrue(store.input.isEmpty)
        try await send(store, "另一话题")
        XCTAssertNotEqual(store.current, first)
        store.open(store.tasks.last)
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
        guard store.configured.isEmpty, store.mode == .standard,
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
        guard store.configured.isEmpty, store.mode == .standard,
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
