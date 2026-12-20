import XCTest
#if SWIFT_PACKAGE
@testable import TetherCore
#else
@testable import Tether
#endif

final class RelayTests: XCTestCase {
    func testRelayAddress() throws {
        XCTAssertNoThrow(try Relay(address: "https://example.com"))
        XCTAssertNoThrow(try Relay(address: "http://127.0.0.1:8080"))
        XCTAssertThrowsError(try Relay(address: "http://example.com"))
        XCTAssertThrowsError(try Relay(address: "https://name:password@example.com"))
        XCTAssertThrowsError(try Relay(address: "https://example.com?token=secret"))
    }

    func testRelayContractAndTapPermissions() throws {
        let data = Data("""
        {"frame":null,"cursor":5,"expiresAt":1800000000000,"participants":[
          {"id":"a","name":"Alice","color":"#471bba","allowed":true,"requested":false,"pointer":{"x":0.5,"y":0.4}},
          {"id":"b","name":"Bob","color":"#23ac9e","allowed":false,"requested":true,"pointer":null}
        ],"events":[
          {"sequence":1,"participantId":"a","action":"tap","allowed":true,"frameSequence":1,"x":0.5,"y":0.4},
          {"sequence":2,"participantId":"a","action":"move","allowed":true,"frameSequence":1,"x":0.3,"y":0.5},
          {"sequence":3,"participantId":"a","action":"tap","allowed":false,"frameSequence":1,"x":0.5,"y":0.4},
          {"sequence":4,"participantId":"b","action":"tap","allowed":true,"frameSequence":1,"x":0.5,"y":0.4},
          {"sequence":5,"participantId":"a","action":"tap","allowed":true,"frameSequence":1,"x":2,"y":0.4}
        ]}
        """.utf8)
        let state = try JSONDecoder().decode(RelayState.self, from: data)
        XCTAssertEqual(state.permittedControls(after: 0).map(\.sequence), [1])
        XCTAssertTrue(state.permittedControls(after: 1).isEmpty)
    }

    func testBoundedControlEvents() throws {
        let data = Data("""
        {"cursor":5,"expiresAt":1800000000000,"participants":[
          {"id":"a","name":"Alice","color":"#471bba","allowed":true,"requested":false,"pointer":null}
        ],"events":[
          {"sequence":1,"participantId":"a","action":"scroll","allowed":true,"frameSequence":2,"x":0.5,"y":0.4,"deltaX":0,"deltaY":800},
          {"sequence":2,"participantId":"a","action":"scroll","allowed":true,"frameSequence":2,"x":0.5,"y":0.4,"deltaX":0,"deltaY":2000},
          {"sequence":3,"participantId":"a","action":"type","allowed":true,"frameSequence":2,"x":0.5,"y":0.4,"text":"Hello"},
          {"sequence":4,"participantId":"a","action":"key","allowed":true,"frameSequence":2,"x":0.5,"y":0.4,"key":"Backspace"},
          {"sequence":5,"participantId":"a","action":"key","allowed":true,"frameSequence":2,"x":0.5,"y":0.4,"key":"Escape"}
        ]}
        """.utf8)
        let state = try JSONDecoder().decode(RelayState.self, from: data)
        XCTAssertEqual(state.permittedControls(after: 0).map(\.sequence), [1, 3, 4])
    }

    func testBrowserDestination() {
        XCTAssertEqual(BrowserAddress.destination("example.com")?.absoluteString, "https://example.com")
        XCTAssertEqual(BrowserAddress.destination("https://example.com/path")?.absoluteString, "https://example.com/path")
        XCTAssertEqual(BrowserAddress.destination("hello world")?.host, "www.google.com")
        XCTAssertEqual(BrowserAddress.destination("javascript:alert(1)")?.host, "www.google.com")
        XCTAssertNil(BrowserAddress.destination(" "))
    }
    func testLiveRelayWhenConfigured() async throws {
        guard let address = ProcessInfo.processInfo.environment["TETHER_TEST_RELAY"] else {
            throw XCTSkip("Set TETHER_TEST_RELAY for a running local sharing relay.")
        }
        let relay = try Relay(address: address)
        let session = try await relay.start(name: "Swift contract test")
        do {
            let pixel = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jf9sAAAAASUVORK5CYII="
            let sequence = try await relay.upload(FramePayload(image: "data:image/png;base64,\(pixel)",
                                                                width: 1, height: 1), session: session)
            XCTAssertEqual(sequence, 1)

            struct Join: Decodable {
                let participantId: String
                let participantToken: String
            }
            func post(_ endpoint: String, token: String, payload: [String: Any]) async throws -> Data {
                let url = relay.base.appending(path: "v1/sessions/\(session.id)/\(endpoint)")
                var request = URLRequest(url: url)
                request.httpMethod = "POST"
                request.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
                request.setValue("application/json", forHTTPHeaderField: "Content-Type")
                request.httpBody = try JSONSerialization.data(withJSONObject: payload)
                let (data, response) = try await URLSession.shared.data(for: request)
                XCTAssertTrue((200..<300).contains((response as? HTTPURLResponse)?.statusCode ?? 0))
                return data
            }

            let joinData = try await post("join", token: session.viewerToken, payload: ["name": "Viewer"])
            let viewer = try JSONDecoder().decode(Join.self, from: joinData)
            let tap: [String: Any] = ["action": "tap", "x": 0.4, "y": 0.5, "frameSequence": sequence]
            _ = try await post("pointer", token: viewer.participantToken, payload: tap)
            let first = try await relay.state(session: session, after: 0)
            XCTAssertEqual(first.participants.first?.allowed, false)
            XCTAssertEqual(first.events.count, 1)
            XCTAssertTrue(first.permittedControls(after: 0).isEmpty)

            _ = try await post("request-control", token: viewer.participantToken, payload: [:])
            try await relay.control(session: session, participantID: viewer.participantId, allowed: true)
            try await Task.sleep(for: .milliseconds(300))
            _ = try await post("pointer", token: viewer.participantToken, payload: tap)
            let second = try await relay.state(session: session, after: first.cursor)
            XCTAssertEqual(second.permittedControls(after: first.cursor).count, 1)
            try await Task.sleep(for: .milliseconds(300))
            let scroll: [String: Any] = ["action": "scroll", "x": 0.4, "y": 0.5,
                                         "frameSequence": sequence, "deltaX": 0, "deltaY": 200]
            _ = try await post("pointer", token: viewer.participantToken, payload: scroll)
            try await Task.sleep(for: .milliseconds(300))
            let text: [String: Any] = ["action": "type", "x": 0.4, "y": 0.5,
                                       "frameSequence": sequence, "text": "Test"]
            _ = try await post("pointer", token: viewer.participantToken, payload: text)
            let remote = try await relay.state(session: session, after: second.cursor)
            XCTAssertEqual(remote.permittedControls(after: second.cursor).map(\.action), ["scroll", "type"])

            try await relay.control(session: session, participantID: viewer.participantId, allowed: false)
            let revoked = try await relay.state(session: session, after: first.cursor)
            XCTAssertTrue(revoked.permittedControls(after: first.cursor).isEmpty)
            try await relay.end(session: session)
        } catch {
            try? await relay.end(session: session)
            throw error
        }
        do {
            _ = try await relay.state(session: session, after: 0)
            XCTFail("Ended session remained accessible")
        } catch RelayError.response(404) {}
    }

}
