import XCTest

final class Flow: XCTestCase {
    func testReviewSurvivesRestart() throws {
        let app = XCUIApplication()
        app.launch()
        XCTAssertTrue(app.buttons["examples"].waitForExistence(timeout: 10))
        // 只在离线、无待办的设备上运行，避免误用已有模型和用户草稿。
        guard app.buttons["models"].label.contains("选择模型"),
              !app.buttons["approve"].exists, !app.buttons["cancel"].exists else {
            throw XCTSkip("请使用独立的离线测试设备")
        }
        app.buttons["examples"].tap()
        app.buttons["周末出行"].tap()
        app.buttons["start"].tap()
        XCTAssertTrue(app.buttons["approve"].waitForExistence(timeout: 5))
        app.terminate()
        app.launch()
        XCTAssertTrue(app.buttons["approve"].waitForExistence(timeout: 5))
        app.buttons["approve"].tap()
        app.buttons["drawer"].tap()
        XCTAssertTrue(app.buttons["job-saved"].firstMatch.waitForExistence(timeout: 5))
        app.buttons["job-saved"].firstMatch.tap()
        app.buttons["基于清单继续修改"].tap()
        XCTAssertTrue(app.buttons["start"].waitForExistence(timeout: 5))
        XCTAssertTrue(app.buttons["start"].isEnabled)
        app.buttons["start"].tap()
        app.buttons["cancel"].tap()
        app.buttons["drawer"].tap()
        XCTAssertTrue(app.buttons["job-cancelled"].firstMatch.waitForExistence(timeout: 5))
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
        XCTAssertTrue(app.buttons["permissions"].label.contains("标准权限"))
        for provider in ["deepseek", "openai"] {
            models.tap()
            app.buttons["edit-" + provider].tap()
            XCTAssertTrue(app.buttons["fetch-models"].isEnabled)
            app.buttons["移除配置"].tap()
            app.buttons["移除"].tap()
            XCTAssertTrue(models.waitForExistence(timeout: 5))
        }
        XCTAssertTrue(app.buttons["examples"].waitForExistence(timeout: 3))
    }
}

extension Flow {
    func testPermissionAndSearch() throws {
        let app = XCUIApplication()
        app.launch()
        let access = app.buttons["permissions"]
        XCTAssertTrue(access.waitForExistence(timeout: 8))
        guard access.label.contains("标准权限") else { throw XCTSkip("设备已有自定义权限") }
        access.tap()
        XCTAssertTrue(app.buttons["mode-standard"].waitForExistence(timeout: 5))
        app.buttons["mode-local"].tap()
        app.buttons["done-access"].tap()
        XCTAssertTrue(access.label.contains("仅本机"))
        app.buttons["models"].tap()
        XCTAssertTrue(app.buttons["mode-standard"].waitForExistence(timeout: 5))
        app.buttons["mode-standard"].tap()
        app.buttons["done-access"].tap()
        XCTAssertTrue(access.label.contains("标准权限"))
        app.buttons["drawer"].tap()
        XCTAssertTrue(app.buttons["search"].waitForExistence(timeout: 5))
        app.buttons["search"].tap()
        let field = app.textFields["搜索最近 30 条"]
        XCTAssertTrue(field.waitForExistence(timeout: 5))
        field.tap()
        field.typeText(UUID().uuidString)
        XCTAssertTrue(app.staticTexts["没有匹配的记录"].waitForExistence(timeout: 4))
    }
}
