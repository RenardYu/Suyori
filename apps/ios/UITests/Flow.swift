import XCTest

final class Flow: XCTestCase {
    private func capture(_ name: String) {
        let image = XCTAttachment(screenshot: XCUIScreen.main.screenshot())
        image.name = name
        image.lifetime = .keepAlways
        add(image)
    }

    func testFileBrowserAndModelSelection() throws {
        let app = XCUIApplication()
        app.launch()
        XCTAssertTrue(app.buttons["files"].waitForExistence(timeout: 10))
        XCTAssertFalse(app.buttons["tab-chat"].exists)
        XCTAssertFalse(app.buttons["tab-work"].exists)
        capture("ios-work")
        app.buttons["files"].tap()
        XCTAssertTrue(app.buttons["添加文件"].waitForExistence(timeout: 4))
        app.buttons["工作区"].tap()
        XCTAssertTrue(app.buttons["选择文件夹"].waitForExistence(timeout: 5))
        XCTAssertTrue(app.navigationBars["默认工作区"].exists)
        capture("ios-files")
        app.buttons["完成"].tap()
        XCTAssertTrue(app.buttons["models"].waitForExistence(timeout: 5))
        guard app.buttons["models"].label.contains("选择模型") else { throw XCTSkip("设备已有配置") }
        app.textFields["goal"].tap()
        app.textFields["goal"].typeText("test")
        app.buttons["start"].tap()
        XCTAssertTrue(app.buttons["choose-openai"].waitForExistence(timeout: 5))
        XCTAssertFalse(app.buttons["offline"].exists)
        XCTAssertFalse(app.staticTexts["WorkBuddy"].exists)
        capture("ios-models")
        app.buttons["完成"].tap()
        XCTAssertFalse(app.buttons["approve"].exists)
        XCTAssertTrue(app.buttons["start"].isEnabled)
    }
}

extension Flow {
    func testProfileSwitchAndRemoval() throws {
        let app = XCUIApplication()
        app.launch()
        let models = app.buttons["models"]
        XCTAssertTrue(models.waitForExistence(timeout: 8))
        models.tap()
        XCTAssertTrue(app.buttons["choose-openai"].waitForExistence(timeout: 5))
        // 有现存配置的设备不覆盖用户密钥。测试值随机产生，不发起云端任务。
        guard !app.buttons["edit-openai"].exists && !app.buttons["edit-deepseek"].exists else {
            throw XCTSkip("设备已有配置")
        }
        for provider in ["openai", "deepseek"] {
            app.buttons["choose-" + provider].tap()
            let field = app.secureTextFields["token"]
            XCTAssertTrue(field.waitForExistence(timeout: 4))
            XCTAssertFalse(app.buttons["fetch-models"].isEnabled)
            field.tap()
            field.typeText(String(Int.random(in: 100000...999999)))
            XCTAssertTrue(app.buttons["fetch-models"].isEnabled)
            app.buttons["save-profile"].tap()
            XCTAssertTrue(field.waitForNonExistence(timeout: 5))
            models.tap()
        }
        app.buttons["choose-openai"].tap()
        XCTAssertTrue(app.buttons["choose-openai"].waitForNonExistence(timeout: 4))
        app.terminate()
        app.launch()
        XCTAssertTrue(models.waitForExistence(timeout: 6))
        XCTAssertTrue(models.label.contains("ChatGPT"))
        XCTAssertTrue(app.buttons["permissions"].label.contains("请求批准"))
        for provider in ["deepseek", "openai"] {
            models.tap()
            app.buttons["edit-" + provider].tap()
            XCTAssertTrue(app.buttons["fetch-models"].isEnabled)
            app.buttons["移除配置"].tap()
            app.buttons["移除"].tap()
            XCTAssertTrue(models.waitForExistence(timeout: 5))
        }
        XCTAssertTrue(app.buttons["files"].waitForExistence(timeout: 3))
    }
}

extension Flow {
    func testPermissionAndSearch() throws {
        let app = XCUIApplication()
        app.launch()
        let access = app.buttons["permissions"]
        XCTAssertTrue(access.waitForExistence(timeout: 8))
        guard access.label.contains("请求批准") else { throw XCTSkip("设备已有自定义权限") }
        access.tap()
        XCTAssertTrue(app.buttons["mode-ask"].waitForExistence(timeout: 5))
        XCTAssertFalse(app.buttons["mode-local"].exists)
        capture("ios-access")
        app.buttons["mode-assisted"].tap()
        XCTAssertTrue(access.waitForExistence(timeout: 5))
        XCTAssertTrue(access.label.contains("帮我批准"))
        app.buttons["models"].tap()
        XCTAssertTrue(app.buttons["choose-openai"].waitForExistence(timeout: 5))
        app.buttons["完成"].tap()
        access.tap()
        app.buttons["mode-full"].tap()
        app.alerts.buttons["取消"].tap()
        app.buttons["mode-ask"].tap()
        XCTAssertTrue(access.label.contains("请求批准"))
        app.buttons["drawer"].tap()
        XCTAssertTrue(app.buttons["search"].waitForExistence(timeout: 5))
        capture("ios-drawer")
        app.buttons["search"].tap()
        let field = app.textFields["搜索最近 30 条"]
        XCTAssertTrue(field.waitForExistence(timeout: 5))
        field.tap()
        field.typeText(UUID().uuidString)
        XCTAssertTrue(app.staticTexts["没有匹配的记录"].waitForExistence(timeout: 4))
    }
}
