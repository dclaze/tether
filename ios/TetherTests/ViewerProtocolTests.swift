import XCTest
import CryptoKit
#if SWIFT_PACKAGE
@testable import TetherCore
#else
@testable import Tether
#endif

final class ViewerProtocolTests: XCTestCase {
    private func invitation(role: String = "viewer", origin: String = "https://relay.example.com/stage",
                            expiration: Int64 = ViewerInvite.millisecondsNow() + 80_000) throws -> String {
        let data = try JSONSerialization.data(withJSONObject: [
            "role": role, "origin": origin, "id": String(repeating: "a", count: 22),
            "inviteToken": String(repeating: "b", count: 43), "key": String(repeating: "A", count: 43),
            "expiresAt": expiration
        ])
        return String(decoding: data, as: UTF8.self)
    }

    func testViewerInvitationRoleAndExpiry() throws {
        let parsed = try ViewerInvite.parse(invitation())
        XCTAssertEqual(parsed.role, "viewer")
        XCTAssertThrowsError(try ViewerInvite.parse(invitation(role: "agent")))
        XCTAssertThrowsError(try ViewerInvite.parse(invitation(origin: "http://relay.example.com")))
        XCTAssertThrowsError(try ViewerInvite.parse(invitation(origin: "https://relay.example.com/a/../b")))
        XCTAssertThrowsError(try ViewerInvite.parse(invitation(expiration: ViewerInvite.millisecondsNow() - 1)))
        XCTAssertThrowsError(try ViewerInvite.parse(invitation(expiration: ViewerInvite.millisecondsNow() + 180_000)))
        var object = try JSONSerialization.jsonObject(with: Data(invitation().utf8)) as! [String: Any]
        object.removeValue(forKey: "role")
        let noRole = String(decoding: try JSONSerialization.data(withJSONObject: object), as: UTF8.self)
        XCTAssertThrowsError(try ViewerInvite.parse(noRole))
    }

    func testNativeViewerLinkPaste() throws {
        let raw = try invitation()
        let fragment = Data(raw.utf8).base64EncodedString().replacingOccurrences(of: "+", with: "-")
            .replacingOccurrences(of: "/", with: "_").replacingOccurrences(of: "=", with: "")
        let pasted = try ViewerInvite.parse("https://relay.example.com/stage/viewer#invite=\(fragment)")
        XCTAssertEqual(pasted.id, String(repeating: "a", count: 22))
        XCTAssertThrowsError(try ViewerInvite.parse("https://elsewhere.example.com/stage/viewer#invite=\(fragment)"))
        XCTAssertThrowsError(try ViewerInvite.parse("https://relay.example.com/stage/elsewhere#invite=\(fragment)"))
        XCTAssertThrowsError(try ViewerInvite.parse("https://relay.example.com/stage/viewer?invite=\(fragment)"))
    }

    func testCryptoInteroperability() throws {
        let invite = try ViewerInvite.parse(invitation())
        let signal = ViewerSignal(version: 1, type: "offer", session: invite.id, expires: invite.expiresAt, sdp: "v=0\r\n")
        let plaintext = try JSONEncoder().encode(signal)
        let context = Data("[\"tether-rendezvous-v1\",\"\(invite.id)\",\(invite.expiresAt),\"offer\"]".utf8)
        let box = try AES.GCM.seal(plaintext, using: SymmetricKey(data: Data(repeating: 0, count: 32)), authenticating: context)
        func encode(_ bytes: Data) -> String {
            bytes.base64EncodedString().replacingOccurrences(of: "+", with: "-").replacingOccurrences(of: "/", with: "_").replacingOccurrences(of: "=", with: "")
        }
        let packet = EncryptedViewerSignal(type: "offer", iv: encode(Data(box.nonce)), ciphertext: encode(box.ciphertext + box.tag))
        XCTAssertEqual(try ViewerSignalCrypto.open(packet, invite: invite), signal)
        let corrupted = EncryptedViewerSignal(type: "offer", iv: packet.iv, ciphertext: encode(Data(repeating: 0, count: 32)))
        XCTAssertThrowsError(try ViewerSignalCrypto.open(corrupted, invite: invite))
        let answer = ViewerSignal(version: 1, type: "answer", session: invite.id, expires: invite.expiresAt, sdp: "v=0\r\n")
        let encrypted = try ViewerSignalCrypto.seal(answer, invite: invite)
        XCTAssertEqual(encrypted.type, "answer")
        XCTAssertThrowsError(try ViewerSignalCrypto.seal(signal, invite: invite))
    }

    func testViewOnlyCannotSendControlPayload() {
        let point = PointerPosition(x: 0.4, y: 0.5)
        XCTAssertNotNil(ViewerCommand.pointer(action: "tap", position: point, sequence: 1, allowed: false))
        XCTAssertNotNil(ViewerCommand.pointer(action: "move", position: point, sequence: 1, allowed: false))
        XCTAssertNil(ViewerCommand.pointer(action: "scroll", position: point, sequence: 1, allowed: false, deltaX: 0, deltaY: 40))
        XCTAssertNil(ViewerCommand.pointer(action: "type", position: point, sequence: 1, allowed: false, text: "Hi"))
        XCTAssertNil(ViewerCommand.pointer(action: "key", position: point, sequence: 1, allowed: false, key: "Enter"))
        XCTAssertNotNil(ViewerCommand.pointer(action: "scroll", position: point, sequence: 1, allowed: true, deltaX: 0, deltaY: 40))
        XCTAssertNil(ViewerCommand.pointer(action: "scroll", position: point, sequence: 0, allowed: true, deltaX: 0, deltaY: 40))
        XCTAssertNil(ViewerCommand.pointer(action: "scroll", position: point, sequence: 1, allowed: true, deltaX: 0, deltaY: 1001))
        XCTAssertNil(ViewerCommand.pointer(action: "type", position: point, sequence: 1, allowed: true, text: "a\nb"))
        XCTAssertNil(ViewerCommand.pointer(action: "tap", position: .init(x: 2, y: 0.5), sequence: 1, allowed: true))
    }

    func testViewerStateRejectsMismatchedSelfGrant() throws {
        let id = String(repeating: "p", count: 22)
        let raw = """
        {"type":"viewer_state","participantId":"\(id)","allowed":true,"requested":false,"participants":[
          {"id":"\(id)","name":"Viewer","color":"#ff00ff","allowed":false,"requested":false,"pointer":null}
        ]}
        """
        let state = try JSONDecoder().decode(ViewerStatePacket.self, from: Data(raw.utf8))
        XCTAssertFalse(state.valid)
    }

    func testFrameRejectsInvalidImageAndDimensions() throws {
        for dimension in [0, 701] {
            let raw = """
            {"type":"frame","sequence":1,"width":\(dimension),"height":1,"image":"data:image/jpeg;base64,/9j/2Q=="}
            """
            let frame = try JSONDecoder().decode(ViewerFrame.self, from: Data(raw.utf8))
            XCTAssertNil(frame.jpeg)
        }
    }
}
