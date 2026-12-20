import Foundation
import CryptoKit

enum ViewerError: LocalizedError {
    case invitation, signal, transport, denied, expired, throttled

    var errorDescription: String? {
        switch self {
        case .invitation: "This is not a valid, unexpired viewer invitation."
        case .signal: "The private connection could not be established."
        case .transport: "The viewer connection ended."
        case .denied: "The invitation was declined or is no longer available."
        case .expired: "The invitation expired. Ask the host for a fresh viewer invitation."
        case .throttled: "The connection service is busy. Ask the host for a fresh invitation."
        }
    }
}

struct ViewerInvite: Decodable {
    let role: String
    let origin: String
    let id: String
    let inviteToken: String
    let key: String
    let expiresAt: Int64

    static func parse(_ raw: String, now: Int64 = millisecondsNow()) throws -> ViewerInvite {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        var link: URLComponents?
        let data: Data
        if trimmed.hasPrefix("{") {
            data = Data(trimmed.utf8)
        } else {
            guard trimmed.utf8.count <= 6_000, let candidate = URLComponents(string: trimmed),
                  candidate.scheme == "https", candidate.host != nil, candidate.user == nil,
                  candidate.password == nil, candidate.query == nil,
                  let fragment = candidate.fragment, fragment.hasPrefix("invite="),
                  let decoded = Data(urlBase64: String(fragment.dropFirst(7)))
            else { throw ViewerError.invitation }
            link = candidate
            data = decoded
        }
        guard data.count <= 4096,
              let object = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              Set(object.keys) == ["role", "origin", "id", "inviteToken", "key", "expiresAt"],
              let value = try? JSONDecoder().decode(Self.self, from: data),
              value.role == "viewer", value.id.matchesURLToken(22),
              value.inviteToken.matchesURLToken(43), value.key.matchesURLToken(43),
              Data(urlBase64: value.key)?.count == 32,
              value.expiresAt > now, value.expiresAt <= now + 125_000,
              let url = URLComponents(string: value.origin),
              url.scheme == "https", url.host != nil, url.user == nil, url.password == nil,
              url.query == nil, url.fragment == nil,
              url.percentEncodedPath.range(of: #"^(?:/[A-Za-z0-9._~-]+)*/?$"#, options: .regularExpression) != nil,
              !url.path.split(separator: "/").contains(where: { $0 == "." || $0 == ".." })
        else { throw ViewerError.invitation }
        if let link {
            let originPath = url.percentEncodedPath.hasSuffix("/") ? String(url.percentEncodedPath.dropLast()) : url.percentEncodedPath
            guard link.host?.lowercased() == url.host?.lowercased(), (link.port ?? 443) == (url.port ?? 443),
                  link.percentEncodedPath == originPath + "/viewer" else { throw ViewerError.invitation }
        }
        return value
    }

    var base: URL { URL(string: origin)! }

    static func millisecondsNow() -> Int64 { Int64(Date().timeIntervalSince1970 * 1000) }
}

struct ViewerSignal: Codable, Equatable {
    let version: Int
    let type: String
    let session: String
    let expires: Int64
    let sdp: String

    func validate(invite: ViewerInvite, type expected: String) throws {
        guard version == 1, type == expected, session == invite.id, expires == invite.expiresAt,
              expires > ViewerInvite.millisecondsNow(), sdp.hasPrefix("v=0"), sdp.utf8.count <= 12_000
        else { throw ViewerError.signal }
    }
}

struct EncryptedViewerSignal: Codable {
    let type: String
    let iv: String
    let ciphertext: String
}

enum ViewerSignalCrypto {
    private static func context(_ invite: ViewerInvite, type: String) throws -> Data {
        try JSONSerialization.data(withJSONObject: ["tether-rendezvous-v1", invite.id, invite.expiresAt, type])
    }

    private static func key(_ invite: ViewerInvite) throws -> SymmetricKey {
        guard let data = Data(urlBase64: invite.key), data.count == 32 else { throw ViewerError.signal }
        return SymmetricKey(data: data)
    }

    static func seal(_ signal: ViewerSignal, invite: ViewerInvite) throws -> EncryptedViewerSignal {
        try signal.validate(invite: invite, type: "answer")
        let plaintext = try JSONEncoder().encode(signal)
        guard plaintext.count <= 12_384 else { throw ViewerError.signal }
        let box = try AES.GCM.seal(plaintext, using: key(invite), authenticating: context(invite, type: "answer"))
        return EncryptedViewerSignal(type: "answer", iv: Data(box.nonce).urlBase64,
                                     ciphertext: (box.ciphertext + box.tag).urlBase64)
    }

    static func open(_ encrypted: EncryptedViewerSignal, invite: ViewerInvite) throws -> ViewerSignal {
        guard encrypted.type == "offer", let nonce = Data(urlBase64: encrypted.iv), nonce.count == 12,
              let bytes = Data(urlBase64: encrypted.ciphertext), (16...12_400).contains(bytes.count)
        else { throw ViewerError.signal }
        let box = try AES.GCM.SealedBox(nonce: AES.GCM.Nonce(data: nonce),
                                       ciphertext: bytes.dropLast(16), tag: bytes.suffix(16))
        let plaintext = try AES.GCM.open(box, using: key(invite), authenticating: context(invite, type: "offer"))
        let signal = try JSONDecoder().decode(ViewerSignal.self, from: plaintext)
        try signal.validate(invite: invite, type: "offer")
        return signal
    }
}

private final class RejectViewerRedirects: NSObject, URLSessionTaskDelegate {
    func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
        completionHandler(nil)
    }
}

struct ViewerSignalClient {
    struct Joined: Decodable { let peerToken: String }
    struct RoomState: Decodable {
        struct Message: Decodable {
            let seq: Int
            let type: String
            let iv: String
            let ciphertext: String
        }
        let approved: Bool
        let expiresAt: Int64
        let messages: [Message]
    }

    private let session = URLSession(configuration: .ephemeral, delegate: RejectViewerRedirects(), delegateQueue: nil)

    func join(_ invite: ViewerInvite) async throws -> String {
        let data = try await request(invite, endpoint: "join", method: "POST", token: invite.inviteToken, body: Data("{}".utf8))
        let value = try JSONDecoder().decode(Joined.self, from: data)
        guard value.peerToken.matchesURLToken(43) else { throw ViewerError.signal }
        return value.peerToken
    }

    func waitForOffer(_ invite: ViewerInvite, token: String) async throws -> ViewerSignal {
        var throttleCount = 0
        while ViewerInvite.millisecondsNow() < invite.expiresAt {
            try Task.checkCancellation()
            let data: Data
            do {
                data = try await request(invite, endpoint: "state", token: token,
                                         query: [URLQueryItem(name: "after", value: "0")])
                throttleCount = 0
            } catch ViewerError.throttled {
                throttleCount += 1
                guard throttleCount <= 4 else { throw ViewerError.signal }
                try await Task.sleep(for: .seconds(Double(4 * throttleCount)))
                continue
            }
            let state = try JSONDecoder().decode(RoomState.self, from: data)
            guard state.expiresAt == invite.expiresAt, state.messages.count <= 1 else { throw ViewerError.signal }
            if let message = state.messages.first {
                guard state.approved, message.seq == 1 else { throw ViewerError.signal }
                return try ViewerSignalCrypto.open(.init(type: message.type, iv: message.iv, ciphertext: message.ciphertext), invite: invite)
            }
            try await Task.sleep(for: .milliseconds(Int.random(in: 3500...3900)))
        }
        throw ViewerError.expired
    }

    func answer(_ answer: ViewerSignal, invite: ViewerInvite, token: String) async throws {
        let signal = try ViewerSignalCrypto.seal(answer, invite: invite)
        _ = try await request(invite, endpoint: "messages", method: "POST", token: token, body: JSONEncoder().encode(signal))
    }

    private func request(_ invite: ViewerInvite, endpoint: String, method: String = "GET", token: String,
                         body: Data? = nil, query: [URLQueryItem] = []) async throws -> Data {
        let base = invite.base.appending(path: "v1/rooms/\(invite.id)/\(endpoint)")
        guard var components = URLComponents(url: base, resolvingAgainstBaseURL: false) else { throw ViewerError.signal }
        if !query.isEmpty { components.queryItems = query }
        guard let url = components.url else { throw ViewerError.signal }
        var request = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 10)
        request.httpMethod = method
        request.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
        if let body {
            request.httpBody = body
            request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        }
        let (bytes, response) = try await session.bytes(for: request)
        guard let http = response as? HTTPURLResponse else { throw ViewerError.signal }
        if http.statusCode == 429 { throw ViewerError.throttled }
        guard (200..<300).contains(http.statusCode) else { throw ViewerError.denied }
        var result = Data()
        for try await byte in bytes {
            guard result.count < 20_000 else { throw ViewerError.signal }
            result.append(byte)
        }
        return result
    }
}

struct ViewerStatePacket: Decodable {
    let type: String
    let participantId: String
    let allowed: Bool
    let requested: Bool
    let paused: Bool?
    let browserControlAvailable: Bool?
    let controlSurface: String?
    let participants: [Participant]

    var valid: Bool {
        type == "viewer_state" && (controlSurface.map { ["browser", "openui", "none"].contains($0) } ?? true) && participantId.matchesURLToken(22) && participants.count <= 8
        && participants.contains { $0.id == participantId && $0.allowed == allowed && $0.requested == requested }
        && Set(participants.map(\.id)).count == participants.count
        && participants.allSatisfy { $0.name.isViewerText && $0.name.utf16.count <= 48 && $0.id.matchesURLToken(22)
            && ($0.pointer == nil || $0.pointer?.valid == true) }
    }
}

struct ViewerFrame: Decodable {
    let type: String
    let sequence: Int
    let width: Int
    let height: Int
    let image: String

    var jpeg: Data? {
        let prefix = "data:image/jpeg;base64,"
        guard type == "frame", sequence > 0, (1...700).contains(width), (1...700).contains(height),
              image.count <= 53_360, image.hasPrefix(prefix),
              let jpeg = Data(base64Encoded: String(image.dropFirst(prefix.count))),
              (4...40_000).contains(jpeg.count), jpeg.prefix(2) == Data([255, 216]),
              jpeg.suffix(2) == Data([255, 217]) else { return nil }
        return jpeg
    }
}

struct ViewerCommand: Encodable {
    let type: String
    var name: String?
    var action: String?
    var x: Double?
    var y: Double?
    var frameSequence: Int?
    var deltaX: Double?
    var deltaY: Double?
    var text: String?
    var key: String?

    static func hello(name: String) -> Self? {
        guard name.isViewerText, name.utf16.count <= 48 else { return nil }
        return .init(type: "viewer_hello", name: name)
    }

    static func pointer(action: String, position: PointerPosition, sequence: Int, allowed: Bool,
                        deltaX: Double? = nil, deltaY: Double? = nil, text: String? = nil, key: String? = nil) -> Self? {
        guard position.valid, sequence > 0 else { return nil }
        switch action {
        case "move", "tap": break
        case "scroll":
            guard allowed, let deltaX, let deltaY, (-1000...1000).contains(deltaX), (-1000...1000).contains(deltaY) else { return nil }
        case "type":
            guard allowed, let text, text.isViewerText, text.utf16.count <= 200 else { return nil }
        case "key":
            guard allowed, key == "Enter" || key == "Backspace" else { return nil }
        default: return nil
        }
        return .init(type: "pointer", action: action, x: position.x, y: position.y, frameSequence: sequence,
                     deltaX: deltaX, deltaY: deltaY, text: text, key: key)
    }
}

private extension String {
    func matchesURLToken(_ length: Int) -> Bool {
        utf8.count == length && range(of: #"^[A-Za-z0-9_-]+$"#, options: .regularExpression) != nil
    }

    var isViewerText: Bool {
        !isEmpty && !unicodeScalars.contains {
            $0.value < 32 || (127...159).contains($0.value) || (0x202a...0x202e).contains($0.value)
                || (0x2066...0x2069).contains($0.value)
        }
    }
}

private extension Data {
    init?(urlBase64: String) {
        guard urlBase64.range(of: #"^[A-Za-z0-9_-]+$"#, options: .regularExpression) != nil else { return nil }
        var base = urlBase64.replacingOccurrences(of: "-", with: "+").replacingOccurrences(of: "_", with: "/")
        base += String(repeating: "=", count: (4 - base.count % 4) % 4)
        self.init(base64Encoded: base)
    }

    var urlBase64: String {
        base64EncodedString().replacingOccurrences(of: "+", with: "-")
            .replacingOccurrences(of: "/", with: "_").replacingOccurrences(of: "=", with: "")
    }
}
