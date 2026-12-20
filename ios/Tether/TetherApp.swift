import SwiftUI

@main
struct TetherApp: App {
    var body: some Scene {
        WindowGroup { BrowserScreen() }
    }
}

struct BrowserScreen: View {
    @State private var browser = Browser()
    @State private var sharing = Sharing()
    @AppStorage("relayAddress") private var relayAddress = ""
    @Environment(\.scenePhase) private var phase
    @FocusState private var editingAddress: Bool
    @State private var showSetup = false
    @State private var showViewers = false
    @State private var confirmShare = false
    @State private var showJoin = false

    var body: some View {
        @Bindable var browser = browser
        VStack(spacing: 0) {
            HStack(spacing: 12) {
                Text("tether")
                    .font(.system(size: 25, weight: .bold, design: .rounded))
                    .foregroundStyle(Color(red: 0.12, green: 0.28, blue: 0.24))
                    .accessibilityAddTraits(.isHeader)
                Spacer()
                if sharing.isSharing, let session = sharing.session {
                    Button(action: { showViewers = true }) {
                        HStack(spacing: 3) {
                            ForEach(sharing.participants.prefix(3)) { participant in
                                Image(systemName: participant.allowed ? "person.crop.circle.badge.checkmark" : "person.crop.circle.fill")
                                    .foregroundStyle(participant.tint)
                            }
                            if sharing.participants.isEmpty { Image(systemName: "person.2.fill") }
                            Text("\(sharing.participants.count)")
                                .monospacedDigit()
                            if sharing.participants.contains(where: \.requested) {
                                Circle().fill(.orange).frame(width: 8, height: 8)
                            }
                        }
                    }
                    .accessibilityLabel("\(sharing.participants.count) viewers, manage control")
                    ShareLink(item: session.viewerUrl) {
                        Image(systemName: "square.and.arrow.up")
                    }
                    .accessibilityLabel("Share viewer link")
                    Button(role: .destructive) {
                        Task { await sharing.stop() }
                    } label: {
                        Label("Stop", systemImage: "stop.circle.fill")
                            .font(.subheadline.weight(.semibold))
                    }
                    .accessibilityLabel("Stop sharing")
                } else {
                    Button {
                        showJoin = true
                    } label: {
                        Label("Join", systemImage: "rectangle.connected.to.line.below")
                            .font(.subheadline.weight(.semibold))
                    }
                    .accessibilityLabel("Join a viewer session")
                    Button {
                        showSetup = relayAddress.isEmpty
                        confirmShare = !showSetup
                    } label: {
                        Label(sharing.starting ? "Starting…" : "Share", systemImage: "person.2.wave.2")
                            .font(.subheadline.weight(.semibold))
                    }
                    .disabled(sharing.starting)
                    Button {
                        showSetup = true
                    } label: {
                        Image(systemName: "gearshape")
                    }
                    .accessibilityLabel("Sharing settings")
                }
            }
            .padding(.horizontal, 18)
            .padding(.vertical, 12)
            HStack(spacing: 6) {
                TextField("Search or enter URL", text: $browser.address)
                    .font(.subheadline)
                    .textContentType(.URL)
                    .keyboardType(.webSearch)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                    .submitLabel(.go)
                    .focused($editingAddress)
                    .onSubmit { navigate() }
                    .accessibilityIdentifier("browserAddress")
                Button(action: navigate) {
                    Image(systemName: "arrow.right.circle.fill")
                        .font(.title3)
                }
                .accessibilityLabel("Go")
            }
            .padding(12)
            .background(Color(uiColor: .secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 12))
            .padding(.horizontal, 14)
            .padding(.bottom, 8)
            if sharing.isSharing {
                Label("Live browser view", systemImage: "dot.radiowaves.left.and.right")
                    .font(.caption.weight(.semibold))
                    .frame(maxWidth: .infinity)
                    .padding(7)
                    .background(Color.green.opacity(0.16))
                    .foregroundStyle(.primary)
            }
            if browser.loading { ProgressView().progressViewStyle(.linear) }
            if let error = sharing.error ?? browser.problem {
                Text(error).font(.caption).foregroundStyle(.red)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .padding(8)
                    .accessibilityIdentifier("browserError")
            }
            WebSurface(browser: browser)
                .overlay {
                    PointerOverlay(participants: sharing.participants, taps: sharing.recentTaps)
                        .allowsHitTesting(false)
                        .accessibilityHidden(true)
                }
                .clipped()
            HStack {
                Button { browser.webView.goBack() } label: { Image(systemName: "chevron.left") }
                    .disabled(!browser.canGoBack)
                    .accessibilityLabel("Back")
                Spacer()
                Button { browser.webView.goForward() } label: { Image(systemName: "chevron.right") }
                    .disabled(!browser.canGoForward)
                    .accessibilityLabel("Forward")
                Spacer()
                Button {
                    if browser.loading { browser.webView.stopLoading() } else { browser.webView.reload() }
                } label: {
                    Image(systemName: browser.loading ? "xmark" : "arrow.clockwise")
                }
                .accessibilityLabel(browser.loading ? "Stop loading" : "Reload")
            }
            .font(.title3)
            .padding(.horizontal, 28)
            .padding(.vertical, 12)
            .background(.regularMaterial)
        }
        .tint(Color(red: 0.12, green: 0.50, blue: 0.40))
        .fullScreenCover(isPresented: $showJoin) { ViewerScreen() }
        .sheet(isPresented: $showSetup) {
            NavigationStack {
                Form {
                    Section("Sharing relay") {
                        TextField("https://relay.example.com", text: $relayAddress)
                            .textInputAutocapitalization(.never)
                            .autocorrectionDisabled()
                            .keyboardType(.URL)
                        Text("Set the relay address for your Tether deployment.")
                            .font(.footnote)
                    }
                }
                .navigationTitle("Sharing settings")
                .navigationBarTitleDisplayMode(.inline)
                .toolbar {
                    ToolbarItem(placement: .confirmationAction) {
                        Button("Done") { showSetup = false }
                    }
                }
            }
        }
        .sheet(isPresented: $showViewers) {
            NavigationStack {
                List {
                    if sharing.participants.isEmpty {
                        ContentUnavailableView("No viewers yet", systemImage: "person.2",
                                               description: Text("Share the viewer link to invite someone."))
                    }
                    ForEach(sharing.participants) { participant in
                        VStack(alignment: .leading, spacing: 10) {
                            Label(participant.name, systemImage: "person.crop.circle.fill")
                                .foregroundStyle(participant.tint)
                                .font(.headline)
                            Text(participant.allowed ? "Control allowed" : (participant.requested ? "Requested control" : "View only"))
                                .font(.subheadline)
                                .foregroundStyle(.secondary)
                            HStack {
                                if !participant.allowed {
                                    Button("Allow control") {
                                        Task { await sharing.setControl(participant, allowed: true) }
                                    }
                                    .buttonStyle(.borderedProminent)
                                }
                                if participant.allowed || participant.requested {
                                    Button(participant.allowed ? "Revoke" : "Deny", role: .destructive) {
                                        Task { await sharing.setControl(participant, allowed: false) }
                                    }
                                    .buttonStyle(.bordered)
                                }
                            }
                            .disabled(sharing.changingControls.contains(participant.id))
                        }
                        .padding(.vertical, 4)
                    }
                }
                .navigationTitle("Viewers")
                .navigationBarTitleDisplayMode(.inline)
                .toolbar {
                    ToolbarItem(placement: .confirmationAction) {
                        Button("Done") { showViewers = false }
                    }
                }
            }
        }
        .confirmationDialog("Share this browser?", isPresented: $confirmShare, titleVisibility: .visible) {
            Button("Start sharing") {
                Task { await sharing.start(address: relayAddress, browser: browser) }
            }
            Button("Cancel", role: .cancel) {}
        } message: {
            Text("Anyone with the viewer link can see the live page, including visible personal information. Viewers begin view-only. You decide individually who can tap, scroll and type on the page. Sharing stops when you leave the app.")
        }
        .onChange(of: phase) { _, newPhase in
            if newPhase == .background {
                Task { await sharing.stop() }
            }
        }
    }

    private func navigate() {
        editingAddress = false
        browser.navigate()
    }
}

private struct PointerOverlay: View {
    let participants: [Participant]
    let taps: [PointerEvent]

    var body: some View {
        GeometryReader { geometry in
            ForEach(participants) { participant in
                if let pointer = participant.pointer, pointer.valid {
                    Circle().fill(participant.tint).frame(width: 11, height: 11)
                        .overlay { Circle().strokeBorder(.white, lineWidth: 1) }
                        .position(x: geometry.size.width * pointer.x, y: geometry.size.height * pointer.y)
                }
            }
            ForEach(taps, id: \.sequence) { tap in
                let tint = participants.first { $0.id == tap.participantId }?.tint ?? .teal
                Circle().stroke(tint, lineWidth: 3)
                    .frame(width: 44, height: 44)
                    .position(x: geometry.size.width * tap.x, y: geometry.size.height * tap.y)
            }
        }
    }
}

private extension Participant {
    var tint: Color {
        let hex = color.trimmingCharacters(in: CharacterSet(charactersIn: "#"))
        guard hex.count == 6, let value = UInt64(hex, radix: 16) else { return .teal }
        return Color(red: Double((value >> 16) & 255) / 255,
                     green: Double((value >> 8) & 255) / 255,
                     blue: Double(value & 255) / 255)
    }
}
