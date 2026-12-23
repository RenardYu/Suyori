import SwiftUI

struct Composer: View {
    @ObservedObject var store: Workspace
    var editing: FocusState<Bool>.Binding
    let show: (Panel) -> Void
    private var chat: Bool { store.kind == .chat }
    private var canSend: Bool { store.canSend }
    @State private var asking = false
    @State private var custom = false
    private var question: Job? { store.tasks.first { $0.thread == store.current && !$0.options.isEmpty } }
    private var placeholder: String {
        if store.current != nil { return "继续追问…" }
        if chat { return "想问点什么？" }
        return "描述你想完成的事…"
    }

    var body: some View {
        if question != nil && !store.waiting {
            Button("查看选项") { asking = true }.font(.subheadline)
        }
        VStack(spacing: 3) {
            TextField("", text: $store.input, prompt: Text(placeholder).foregroundColor(.secondary), axis: .vertical)
                .lineLimit(1...5).focused(editing).padding(.horizontal, 14).padding(.top, 10)
                .accessibilityIdentifier("goal")
            HStack(spacing: 5) {
                Button { show(.files) } label: {
                    Image(systemName: "plus").font(.system(size: 21, weight: .medium)).frame(width: 40, height: 44)
                }.accessibilityLabel("本机文件").accessibilityIdentifier("files").disabled(store.busy || store.waiting)
                Button { show(.access) } label: {
                    Text(store.mode.label).font(.subheadline.weight(.medium)).foregroundStyle(ink)
                        .padding(.vertical, 7).padding(.horizontal, 11).background(mist, in: Capsule())
                        .frame(minHeight: 44).contentShape(Rectangle())
                }.accessibilityIdentifier("permissions").fixedSize(horizontal: true, vertical: false)
                Spacer(minLength: 0)
                Button { show(.models) } label: {
                    HStack(spacing: 5) {
                        Text(store.effective?.model ?? "选择模型")
                            .font(.subheadline.weight(.medium)).lineLimit(1).truncationMode(.middle)
                        Image(systemName: "chevron.down").font(.caption2.bold()).foregroundStyle(.secondary)
                    }.frame(minHeight: 44).contentShape(Rectangle())
                }.accessibilityLabel((store.effective?.label ?? "选择模型") + " " + (store.effective?.model ?? ""))
                    .accessibilityIdentifier("models")
                Button {
                    editing.wrappedValue = false
                    if store.waiting, let job = store.active { Task { await store.cancel(job.id) } }
                    else if !store.cloud { show(.models) }
                    else { Task { await store.send() } }
                } label: {
                    Image(systemName: store.waiting ? "stop.fill" : "arrow.up")
                        .font(.system(size: store.waiting ? 15 : 20, weight: .bold)).foregroundStyle(.white)
                        .frame(width: 38, height: 38)
                        .background(canSend || store.waiting ? ink : Color(white: 0.78), in: Circle())
                        .frame(width: 46, height: 46)
                }.disabled(store.writing || (!store.waiting && !canSend)).accessibilityIdentifier(store.waiting ? "stop" : "start")
                    .accessibilityLabel(store.waiting ? "停止" : "发送")
            }.buttonStyle(.plain).foregroundStyle(ink)
        }.padding(7).background(.white, in: .rect(cornerRadius: 28))
            .overlay(RoundedRectangle(cornerRadius: 28).stroke(.black.opacity(0.055), lineWidth: 1))
            .shadow(color: .black.opacity(0.075), radius: 22, y: 6)
            .padding(.horizontal, 16).padding(.vertical, 10)
            .onChange(of: question?.id, initial: true) { _, id in
                asking = id != nil && store.input.isEmpty
            }
            .sheet(isPresented: $asking, onDismiss: {
                if custom { editing.wrappedValue = true; custom = false }
            }) {
                if let question {
                    ScrollView {
                        VStack(alignment: .leading, spacing: 0) {
                            Text(question.text).font(.title3.bold()).padding(.vertical, 18)
                            ForEach(question.options, id: \.self) { answer in
                                Divider()
                                Button {
                                    asking = false
                                    store.input = answer
                                    if store.cloud { Task { await store.send() } }
                                    else { show(.models) }
                                } label: {
                                    Text(answer).frame(maxWidth: .infinity, alignment: .leading).padding(.vertical, 16)
                                }.disabled(!store.input.isEmpty || store.active != nil)
                            }
                            Divider()
                            Button("自己输入…") { custom = true; asking = false }.padding(.vertical, 16)
                        }.padding(22)
                    }.presentationDetents([.medium, .large]).presentationDragIndicator(.visible)
                }
            }
    }
}
