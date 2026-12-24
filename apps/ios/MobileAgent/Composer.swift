import SwiftUI
import UniformTypeIdentifiers

struct Composer: View {
    @ObservedObject var store: Workspace
    var editing: FocusState<Bool>.Binding
    let show: (Panel) -> Void
    @State private var pickingFiles = false
    @State private var compactNotice: String?
    private var canSend: Bool { store.canSend }
    @State private var asking = false
    @State private var custom = false
    private var question: Job? { store.tasks.first { $0.thread == store.current && !$0.options.isEmpty } }
    private var placeholder: String {
        if store.current != nil { return "继续追问…" }
        return "问点什么，或描述想做的事…"
    }

    var body: some View {
        if question != nil && !store.waiting {
            Button("查看选项") { asking = true }.font(.subheadline)
        }
        if let job = store.active, job.thread == store.current,
           store.prompt != nil || store.searchPrompt != nil || (!store.waiting && !store.busy) {
            ScrollView {
                VStack(alignment: .leading, spacing: 12) {
                    if let search = store.searchPrompt {
                        SearchMenu(store: store, request: search).id(search.id)
                    } else if let prompt = store.prompt {
                        FileApproval(store: store, prompt: prompt).id(prompt.id)
                    } else if job.status == "review" {
                        Text("要把这份清单保存在本机吗？")
                        HStack(spacing: 16) {
                            Button("保留清单") { Task { await store.approve(job.id) } }
                                .buttonStyle(.borderedProminent).accessibilityIdentifier("approve")
                            Button("放弃保存") { Task { await store.cancel(job.id) } }
                        }
                    } else {
                        Text("上次回复中断了，已收到的文字会保留。")
                        Button("结束这次回复") { Task { await store.cancel(job.id) } }
                    }
                }.frame(maxWidth: .infinity, alignment: .leading).padding(18)
            }.scrollBounceBehavior(.basedOnSize).frame(maxHeight: 350)
                .fixedSize(horizontal: false, vertical: true)
                .background(.white, in: .rect(cornerRadius: 22))
                .shadow(color: .black.opacity(0.08), radius: 14, y: 3)
                .padding(.horizontal, 16)
                .onAppear { editing.wrappedValue = false }
        }
        if let notice = compactNotice {
            Button { compactNotice = nil } label: {
                Text(notice).font(.footnote).foregroundStyle(accent)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .padding(.horizontal, 14).padding(.vertical, 9)
                    .background(accent.opacity(0.08), in: .rect(cornerRadius: 14))
            }.buttonStyle(.plain).padding(.horizontal, 16).padding(.bottom, 4)
        }
        VStack(spacing: 3) {
            if !store.attachments.isEmpty {
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack {
                        ForEach(store.attachments) { file in
                            Button { store.removeAttachment(file) } label: {
                                HStack(spacing: 8) {
                                    Text(file.name).lineLimit(1).truncationMode(.middle).frame(maxWidth: 175)
                                    Image(systemName: "xmark.circle.fill").foregroundStyle(.secondary)
                                }.font(.subheadline).padding(10).background(mist, in: Capsule())
                            }.buttonStyle(.plain).accessibilityLabel("移除附件 " + file.name).disabled(store.busy)
                        }
                    }.padding(.horizontal, 8)
                }
            }
            TextField("", text: $store.input, prompt: Text(placeholder).foregroundColor(.secondary), axis: .vertical)
                .lineLimit(1...5).focused(editing).padding(.horizontal, 14).padding(.top, 10)
                .accessibilityIdentifier("goal")
            HStack(spacing: 5) {
                Menu {
                    Button("添加文件", systemImage: "paperclip") { pickingFiles = true }
                    Button("工作区", systemImage: "folder") { show(.files) }
                    if store.current != nil {
                        Button("压缩上下文", systemImage: "arrow.down.right.and.arrow.up.left") {
                            Task {
                                let msg = await store.compactCurrentThread()
                                compactNotice = msg
                                try? await Task.sleep(for: .seconds(3.5))
                                if compactNotice == msg { compactNotice = nil }
                            }
                        }
                    }
                    Button("记忆管理", systemImage: "brain") { show(.memory) }
                } label: {
                    Image(systemName: "plus").font(.system(size: 21, weight: .medium)).frame(width: 40, height: 44)
                }.accessibilityLabel("添加").accessibilityIdentifier("files").disabled(store.busy || store.waiting)
                Button { show(.access) } label: {
                    Text(store.mode.label).font(.subheadline.weight(.medium)).foregroundStyle(ink)
                        .padding(.vertical, 7).padding(.horizontal, 11).background(mist, in: Capsule())
                        .frame(minHeight: 44).contentShape(Rectangle())
                }.accessibilityIdentifier("permissions").fixedSize(horizontal: true, vertical: false)
                Button { store.togglePlanMode() } label: {
                    Text(store.planMode ? "规划中" : "规划")
                        .font(.subheadline.weight(store.planMode ? .semibold : .regular))
                        .foregroundStyle(store.planMode ? accent : .secondary)
                        .padding(.vertical, 7).padding(.horizontal, 10)
                        .background(store.planMode ? accent.opacity(0.14) : mist, in: Capsule())
                        .frame(minHeight: 44).contentShape(Rectangle())
                }.disabled(store.busy || store.waiting).fixedSize(horizontal: true, vertical: false)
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
            .fileImporter(isPresented: $pickingFiles, allowedContentTypes: [.data], allowsMultipleSelection: true) { result in
                switch result {
                case .success(let urls): Task { await store.attach(urls) }
                case .failure: store.error = "文件读取失败，请重新选择。"
                }
            }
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
                                }.disabled(!store.input.isEmpty || !store.attachments.isEmpty || store.active != nil)
                            }
                            Divider()
                            Button("自己输入…") { custom = true; asking = false }.padding(.vertical, 16)
                        }.padding(22)
                    }.presentationDetents([.medium, .large]).presentationDragIndicator(.visible)
                }
            }
    }
}
