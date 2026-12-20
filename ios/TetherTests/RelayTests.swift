import XCTest
@testable import Tether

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
        XCTAssertEqual(state.permittedTaps(after: 0).map(\.sequence), [1])
        XCTAssertTrue(state.permittedTaps(after: 1).isEmpty)
    }

    @MainActor
    func testBrowserDestination() {
        XCTAssertEqual(Browser.destination("example.com")?.absoluteString, "https://example.com")
        XCTAssertEqual(Browser.destination("https://example.com/path")?.absoluteString, "https://example.com/path")
        XCTAssertEqual(Browser.destination("hello world")?.host, "www.google.com")
        XCTAssertEqual(Browser.destination("javascript:alert(1)")?.host, "www.google.com")
        XCTAssertNil(Browser.destination(" "))
    }
}
