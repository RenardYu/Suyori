import SwiftUI

private let examples = [
    ("backpack", "周末出行", "周末出行：订车票、确认住宿、带充电器"),
    ("rectangle.on.rectangle", "项目发布", "项目发布：跑回归测试、核对版本号、整理更新说明"),
    ("basket", "采购清单", "采购清单：牛奶、咖啡豆、全麦面包")
]

struct Composer: View {
    @ObservedObject var store: Workspace
    var editing: FocusState<Bool>.Binding
    let show: (Panel) -> Void
    private var chat: Bool { store.kind == .chat }
    private var canSend: Bool { store.ready && !store.busy && store.active == nil }
    private var placeholder: String {
        if chat { return store.current == nil ? "想问点什么？" : "继续追问…" }
        return store.cloud ? "描述你想完成的事…" : "整理清单，例如出行：订票、收拾行李"
    }

    var body: some View {
        VStack(spacing: 3) {
            TextField("", text: $store.input, prompt: Text(placeholder).foregroundColor(.secondary), axis: .vertical)
                .lineLimit(1...5).focused(editing).padding(.horizontal, 14).padding(.top, 10)
                .accessibilityIdentifier("goal")
            HStack(spacing: 5) {
                Menu {
                    if chat {
                        ForEach(["解释一个概念", "帮我润色这段话", "总结以下内容"], id: \.self) { text in
                            Button(text) { insert(text) }
                        }
                    } else {
                        ForEach(examples, id: \.0) { icon, name, goal in
                            Button(name, systemImage: icon) { insert(goal) }.accessibilityIdentifier(icon)
                        }
                    }
                } label: {
                    Image(systemName: "plus").font(.system(size: 21, weight: .medium)).frame(width: 40, height: 44)
                }.accessibilityLabel("添加示例").accessibilityIdentifier("examples")
                Button { show(.access) } label: {
                    Text(store.mode.label).font(.subheadline.weight(.medium)).foregroundStyle(ink)
                        .padding(.vertical, 7).padding(.horizontal, 11).background(mist, in: Capsule())
                        .frame(minHeight: 44).contentShape(Rectangle())
                }.accessibilityIdentifier("permissions").fixedSize(horizontal: true, vertical: false)
                Spacer(minLength: 0)
                Button { show(.models) } label: {
                    HStack(spacing: 5) {
                        Text(store.effective?.model ?? (chat ? "选择模型" : "离线整理"))
                            .font(.subheadline.weight(.medium)).lineLimit(1).truncationMode(.middle)
                        Image(systemName: "chevron.down").font(.caption2.bold()).foregroundStyle(.secondary)
                    }.frame(minHeight: 44).contentShape(Rectangle())
                }.accessibilityLabel((store.effective?.label ?? "选择模型") + " " + (store.effective?.model ?? ""))
                    .accessibilityIdentifier("models")
                Button {
                    editing.wrappedValue = false
                    if store.waiting, let job = store.active { Task { await store.cancel(job.id) } }
                    else if chat && !store.cloud { show(.models) }
                    else { Task { await store.send() } }
                } label: {
                    Image(systemName: store.waiting ? "stop.fill" : "arrow.up")
                        .font(.system(size: store.waiting ? 15 : 20, weight: .bold)).foregroundStyle(.white)
                        .frame(width: 38, height: 38)
                        .background(canSend || store.waiting ? ink : Color(white: 0.78), in: Circle())
                        .frame(width: 46, height: 46)
                }.disabled(!store.waiting && !canSend).accessibilityIdentifier(store.waiting ? "stop" : "start")
                    .accessibilityLabel(store.waiting ? "停止" : "发送")
            }.buttonStyle(.plain).foregroundStyle(ink)
        }.padding(7).background(.white, in: .rect(cornerRadius: 28))
            .overlay(RoundedRectangle(cornerRadius: 28).stroke(.black.opacity(0.055), lineWidth: 1))
            .shadow(color: .black.opacity(0.075), radius: 22, y: 6)
            .padding(.horizontal, 16).padding(.vertical, 10)
    }

    private func insert(_ text: String) {
        store.input += (store.input.isEmpty ? "" : "\n") + text
    }
}
