import SwiftUI

let accent = Color(red: 0.196, green: 0.384, blue: 0.93)
let ink = Color(red: 0.094, green: 0.102, blue: 0.118)
let paper = Color(white: 0.982)
let mist = Color(red: 0.938, green: 0.938, blue: 0.946)
let amber = Color(red: 0.64, green: 0.27, blue: 0.094)

@main
struct MobileAgentApp: App {
    var body: some Scene {
        WindowGroup { Home().tint(accent).preferredColorScheme(.light) }
    }
}

enum Panel: String, Identifiable {
    case models, access, files
    var id: String { rawValue }
}

private struct Home: View {
    @StateObject private var store = Workspace()
    @State private var panel: Panel?
    @State private var drawer = false
    @FocusState private var editing: Bool
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    private func reveal(_ visible: Bool) {
        editing = false
        withAnimation(reduceMotion ? nil : .snappy(duration: 0.26)) { drawer = visible }
    }

    private func show(_ destination: Panel) {
        reveal(false)
        if destination == .models && store.active != nil {
            store.error = "请先完成或取消当前任务，再切换模型。"
        } else {
            panel = destination == .models && store.mode == .local ? .access : destination
        }
    }

    var body: some View {
        ZStack(alignment: .leading) {
            paper.ignoresSafeArea()
            VStack(spacing: 0) {
                header
                Group {
                    if let job = store.tasks.first(where: { $0.thread == store.current }) {
                        Conversation(store: store, job: job).id(job.thread)
                    } else if store.kind == .chat && !store.cloud {
                        Button(store.mode == .local ? "仅本机模式 · 调整权限" : "选择模型") { show(.models) }
                    } else { Color.clear }
                }.frame(maxWidth: .infinity, maxHeight: .infinity)
                    .contentShape(Rectangle()).simultaneousGesture(TapGesture().onEnded { editing = false })
                if let active = store.active, active.thread != store.current {
                    Button("返回当前任务  ·  " + active.label + "  ›") { store.open(active) }
                        .font(.subheadline).padding(.vertical, 8)
                }
                Composer(store: store, editing: $editing, show: show)
            }.accessibilityHidden(drawer)
            if drawer {
                Color.black.opacity(0.4).ignoresSafeArea().onTapGesture { reveal(false) }
                    .transition(.opacity).accessibilityLabel("关闭菜单")
                GeometryReader { geo in
                    Sidebar(store: store, show: show) { reveal(false) }
                        .frame(width: min(geo.size.width * 0.83, 380))
                        .background { Color.white.ignoresSafeArea() }
                        .simultaneousGesture(DragGesture(minimumDistance: 24).onEnded { value in
                            if value.translation.width < -56 { reveal(false) }
                        })
                }.transition(.move(edge: .leading))
            } else {
                Color.clear.frame(width: 16).contentShape(Rectangle()).gesture(DragGesture().onEnded { value in
                    if value.translation.width > 45 { reveal(true) }
                }).accessibilityHidden(true)
            }
        }
        .task { await store.reload() }
        .sheet(item: $panel) { item in
            switch item {
            case .models: Settings(store: store)
            case .access: AccessSheet(store: store)
            case .files: FilesView(store: store)
            }
        }
        .alert("提示", isPresented: Binding(get: { store.error != nil }, set: { if !$0 { store.error = nil } })) {
            Button("知道了") { store.error = nil }
        } message: { Text(store.error ?? "") }
    }

    private var header: some View {
        HStack {
            Button { reveal(true) } label: {
                VStack(alignment: .leading, spacing: 6) {
                    Capsule().frame(width: 21, height: 2.3)
                    Capsule().frame(width: 14, height: 2.3)
                }.frame(width: 46, height: 46).background(.white, in: Circle())
                    .shadow(color: .black.opacity(0.06), radius: 13, y: 3)
            }.accessibilityLabel("菜单").accessibilityIdentifier("drawer")
            Spacer()
            HStack(spacing: 0) {
                ForEach(ActivityKind.allCases, id: \.self) { kind in
                    let selected = kind == store.kind
                    Button {
                        if !selected { store.switchTab(kind) }
                    } label: {
                        Text(kind.label).font(.body.weight(selected ? .medium : .regular))
                            .frame(width: 82, height: 39).background(selected ? Color.white : .clear, in: Capsule())
                            .contentShape(Capsule())
                    }.accessibilityIdentifier("tab-" + kind.rawValue).accessibilityAddTraits(selected ? .isSelected : [])
                }
            }.padding(4).background(Color(white: 0.919), in: Capsule())
            Spacer()
            Button {
                editing = false
                store.open(store.active)
            } label: {
                Image(systemName: store.active == nil ? "square.and.pencil" : "list.bullet.rectangle")
                    .font(.system(size: 21, weight: .medium)).frame(width: 46, height: 46)
            }.accessibilityLabel(store.active == nil ? "新建" : "当前任务")
        }.buttonStyle(.plain).foregroundStyle(ink).padding(.horizontal, 16).padding(.vertical, 10)
    }
}
