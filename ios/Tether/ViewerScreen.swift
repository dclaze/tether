import SwiftUI

struct ViewerScreen: View {
    @Environment(\.dismiss) private var dismiss
    @Environment(\.scenePhase) private var phase
    @State private var viewer = ViewerTransport()
    @State private var invitation = ""
    @State private var name = ""
    @State private var confirmJoin = false
    @State private var input = ""
    @State private var cursor = PointerPosition(x: 0.5, y: 0.5)
    @State private var ping: PointerPosition?
    @State private var pingTask: Task<Void, Never>?
    @State private var showParticipants = false

    var body: some View {
        NavigationStack {
            VStack(spacing: 14) {
                PeerWebSurface(viewer: viewer)
                    .frame(width: 1, height: 1)
                    .opacity(0.01)
                    .accessibilityHidden(true)
                if viewer.connected || viewer.joining {
                    activeSession
                } else {
                    joinForm
                }
            }
            .navigationTitle("Shared Tether")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Close") { viewer.leave(); dismiss() }
                }
                if viewer.connected {
                    ToolbarItem(placement: .primaryAction) {
                        Button {
                            showParticipants = true
                        } label: {
                            Label("\(viewer.state?.participants.count ?? 0)", systemImage: "person.2.fill")
                        }
                        .accessibilityLabel("Connected viewers")
                    }
                }
            }
        }
        .confirmationDialog("Join this viewer session?", isPresented: $confirmJoin, titleVisibility: .visible) {
            Button("Join view-only") {
                viewer.join(invitation: invitation, name: name)
                invitation = ""
            }
            Button("Cancel", role: .cancel) {}
        } message: {
            Text("Your name will be shown to the host for approval. A direct WebRTC connection and its STUN service may see your IP address. The host can grant browser controls separately.")
        }
        .sheet(isPresented: $showParticipants) {
            NavigationStack {
                List(viewer.state?.participants ?? []) { participant in
                    Label(participant.name + (participant.allowed ? " · Can control" : " · View only"),
                          systemImage: "person.crop.circle.fill")
                        .foregroundStyle(participant.tintColor)
                }
                .navigationTitle("Viewers")
                .toolbar { Button("Done") { showParticipants = false } }
            }
        }
        .onChange(of: phase) { _, newPhase in
            if newPhase == .background {
                viewer.leave()
            }
        }
        .onDisappear {
            pingTask?.cancel()
            viewer.leave()
        }
    }

    private var joinForm: some View {
        Form {
            Section("Join a shared session") {
                TextField("Your name", text: $name)
                    .textContentType(.name)
                    .accessibilityIdentifier("viewerName")
                SecureField("Private viewer invitation", text: $invitation)
                    .autocorrectionDisabled()
                    .textInputAutocapitalization(.never)
                    .accessibilityIdentifier("viewerInvitation")
                Button {
                    if let pasted = UIPasteboard.general.string { invitation = pasted }
                } label: {
                    Label("Paste invitation", systemImage: "doc.on.clipboard")
                }
                Button("Join view-only") { confirmJoin = true }
                    .disabled(name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty || invitation.isEmpty)
                    .accessibilityIdentifier("viewerJoin")
            }
            if let error = viewer.error {
                Section { Text(error).foregroundStyle(.red) }
            }
        }
    }

    private var activeSession: some View {
        VStack(spacing: 12) {
            HStack(spacing: 6) {
                Circle().fill(viewer.connected ? .green : .orange).frame(width: 9, height: 9)
                Text(viewer.status).font(.subheadline.weight(.semibold))
                Spacer()
                Button("Leave", role: .destructive) { viewer.leave() }
            }
            .padding(.horizontal)
            if viewer.joining {
                Spacer()
                ProgressView()
                Spacer()
            } else {
                viewerCanvas
                if viewer.state?.allowed == false {
                    Button(viewer.state?.requested == true ? "Control requested" : "Request control") { viewer.requestControl() }
                        .buttonStyle(.borderedProminent)
                        .disabled(viewer.state?.requested != false)
                        .padding(.bottom, 8)
                } else if viewer.state?.allowed == true && viewer.state?.browserControlAvailable == true && viewer.state?.paused != true {
                    controls
                }
            }
        }
    }

    private var viewerCanvas: some View {
        GeometryReader { geometry in
            ZStack {
                Color.black.opacity(0.05)
                if let frame = viewer.frame, let image = viewer.image {
                    let scale = min(geometry.size.width / CGFloat(frame.width), geometry.size.height / CGFloat(frame.height))
                    let size = CGSize(width: CGFloat(frame.width) * scale, height: CGFloat(frame.height) * scale)
                    ZStack {
                        Image(uiImage: image)
                            .resizable()
                            .frame(width: size.width, height: size.height)
                        ForEach(viewer.state?.participants ?? []) { participant in
                            if participant.id != viewer.state?.participantId, let pointer = participant.pointer, pointer.valid {
                                Circle().fill(participant.tintColor)
                                    .frame(width: 12, height: 12)
                                    .overlay { Circle().strokeBorder(.white, lineWidth: 1) }
                                    .position(x: size.width * pointer.x, y: size.height * pointer.y)
                            }
                        }
                        if let ping {
                            Circle().stroke(.teal, lineWidth: 3)
                                .frame(width: 40, height: 40)
                                .position(x: size.width * ping.x, y: size.height * ping.y)
                        }
                    }
                    .frame(width: size.width, height: size.height)
                    .contentShape(Rectangle())
                    .gesture(DragGesture(minimumDistance: 0)
                        .onChanged { value in
                            updateCursor(value.location, size: size)
                            if abs(value.translation.width) + abs(value.translation.height) > 6 {
                                viewer.sendPointer(action: "move", position: cursor)
                            }
                        }
                        .onEnded { value in
                            updateCursor(value.location, size: size)
                            if abs(value.translation.width) + abs(value.translation.height) < 10 {
                                viewer.sendPointer(action: "tap", position: cursor)
                                ping = cursor
                                pingTask?.cancel()
                                pingTask = Task {
                                    try? await Task.sleep(for: .milliseconds(650))
                                    if !Task.isCancelled { ping = nil }
                                }
                            }
                        })
                    .accessibilityLabel("Live shared Tether view")
                } else {
                    ContentUnavailableView("Waiting for shared content", systemImage: "rectangle.on.rectangle")
                }
            }
        }
    }

    private var controls: some View {
        VStack(spacing: 8) {
            HStack {
                Button { viewer.sendPointer(action: "scroll", position: cursor, deltaY: -350) } label: {
                    Label("Scroll up", systemImage: "arrow.up")
                }
                Button { viewer.sendPointer(action: "scroll", position: cursor, deltaY: 350) } label: {
                    Label("Scroll down", systemImage: "arrow.down")
                }
                Spacer()
                if viewer.state?.controlSurface == "browser" {
                    Button("Backspace") { viewer.sendPointer(action: "key", position: cursor, key: "Backspace") }
                    Button("Enter") { viewer.sendPointer(action: "key", position: cursor, key: "Enter") }
                }
            }
            .font(.caption)
            if viewer.state?.controlSurface == "browser" {
                HStack {
                    TextField("Text in selected field", text: $input)
                        .textFieldStyle(.roundedBorder)
                    Button("Send") {
                        viewer.sendPointer(action: "type", position: cursor, text: input)
                        input = ""
                    }
                    .disabled(input.isEmpty || input.utf16.count > 200)
                }
            }
        }
        .padding(.horizontal)
        .padding(.bottom, 8)
    }

    private func updateCursor(_ location: CGPoint, size: CGSize) {
        guard size.width > 0, size.height > 0 else { return }
        cursor = PointerPosition(x: Double(max(0, min(1, location.x / size.width))),
                                 y: Double(max(0, min(1, location.y / size.height))))
    }
}

private extension Participant {
    var tintColor: Color {
        let hex = color.trimmingCharacters(in: CharacterSet(charactersIn: "#"))
        guard hex.count == 6, let value = UInt64(hex, radix: 16) else { return .teal }
        return Color(red: Double((value >> 16) & 255) / 255,
                     green: Double((value >> 8) & 255) / 255,
                     blue: Double(value & 255) / 255)
    }
}
