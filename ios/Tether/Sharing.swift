import Foundation
import Observation
import UIKit

@MainActor
@Observable
final class Sharing {
    private(set) var session: SharedSession?
    private(set) var participants: [Participant] = []
    private(set) var recentTaps: [PointerEvent] = []
    private(set) var starting = false
    private(set) var error: String?
    private(set) var changingControls: Set<String> = []
    private var relay: Relay?
    private var stream: Task<Void, Never>?
    private var generation = UUID()
    private var granted = Set<String>()

    var isSharing: Bool { session != nil }

    func start(address: String, browser: Browser) async {
        guard !starting, session == nil else { return }
        error = nil
        starting = true
        let attempt = UUID()
        generation = attempt
        defer {
            if generation == attempt { starting = false }
        }
        do {
            let relay = try Relay(address: address)
            let created = try await relay.start(name: "Tether browser")
            guard generation == attempt else {
                try? await relay.end(session: created)
                return
            }
            self.relay = relay
            session = created
            stream = Task { await poll(browser: browser, relay: relay, session: created) }
        } catch {
            if generation == attempt { self.error = error.localizedDescription }
        }
    }

    private func poll(browser: Browser, relay: Relay, session: SharedSession) async {
        var cursor = 0
        var viewports: [Int: BrowserViewport] = [:]
        do {
            while !Task.isCancelled && self.session == session {
                if let (frame, viewport) = try await browser.capture() {
                    try Task.checkCancellation()
                    let sequence = try await relay.upload(frame, session: session)
                    viewports[sequence] = viewport
                    viewports = viewports.filter { $0.key >= sequence - 10 }
                }
                try Task.checkCancellation()
                let state = try await relay.state(session: session, after: cursor)
                guard !Task.isCancelled, self.session == session else { return }
                participants = state.participants
                recentTaps = state.events.filter { $0.sequence > cursor && $0.action == "tap" && $0.position.valid }
                for event in state.permittedControls(after: cursor) {
                    guard !Task.isCancelled, self.session == session else { return }
                    if granted.contains(event.participantId),
                       let frameSequence = event.frameSequence,
                       viewports[frameSequence] == browser.viewport {
                        await browser.applyControl(event)
                    }
                }
                cursor = max(cursor, state.cursor)
                try await Task.sleep(for: .milliseconds(700))
            }
        } catch {
            if !Task.isCancelled, self.session == session {
                await stop(reason: "Sharing stopped: \(error.localizedDescription)")
            }
        }
    }

    func setControl(_ participant: Participant, allowed: Bool) async {
        guard let relay, let session, !changingControls.contains(participant.id) else { return }
        changingControls.insert(participant.id)
        // Denying immediately also blocks any local tap still queued in an earlier poll.
        if !allowed { granted.remove(participant.id) }
        defer { changingControls.remove(participant.id) }
        do {
            try await relay.control(session: session, participantID: participant.id, allowed: allowed)
            guard self.session == session else { return }
            if allowed { granted.insert(participant.id) }
            participants = participants.map { current in
                guard current.id == participant.id else { return current }
                return Participant(id: current.id, name: current.name, color: current.color,
                                   allowed: allowed, requested: false, pointer: current.pointer)
            }
        } catch {
            if self.session == session { self.error = error.localizedDescription }
        }
    }

    func stop(reason: String? = nil) async {
        generation = UUID()
        let endingGeneration = generation
        starting = false
        stream?.cancel()
        stream = nil
        let endingSession = session
        let endingRelay = relay
        session = nil
        relay = nil
        participants = []
        recentTaps = []
        granted = []
        changingControls = []
        error = reason
        guard let endingSession, let endingRelay else { return }
        let background = UIApplication.shared.beginBackgroundTask(withName: "End tether sharing")
        defer {
            if background != .invalid { UIApplication.shared.endBackgroundTask(background) }
        }
        do {
            try await endingRelay.end(session: endingSession)
        } catch {
            if generation == endingGeneration {
                self.error = "Sharing stopped locally. Relay termination could not be confirmed."
            }
        }
    }
}
