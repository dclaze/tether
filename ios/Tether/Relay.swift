import Foundation

struct SharedSession: Codable, Equatable {
    let id: String
    let hostToken: String
    let viewerToken: String
    let viewerUrl: URL
    let expiresAt: Double
}

struct PointerPosition: Codable, Equatable {
    let x: Double
    let y: Double

    var valid: Bool {
        x.isFinite && y.isFinite && (0...1).contains(x) && (0...1).contains(y)
    }
}

struct Participant: Codable, Identifiable {
    let id: String
    let name: String
    let color: String
    let allowed: Bool
    let requested: Bool
    let pointer: PointerPosition?
}

struct PointerEvent: Codable {
    let sequence: Int
    let participantId: String
    let action: String
    let allowed: Bool
    let frameSequence: Int?
    let deltaX: Double?
    let deltaY: Double?
    let text: String?
    let key: String?
    let x: Double
    let y: Double

    var position: PointerPosition { PointerPosition(x: x, y: y) }

    var validControl: Bool {
        guard position.valid, allowed, let frameSequence, frameSequence > 0 else { return false }
        switch action {
        case "tap": return true
        case "scroll":
            guard let deltaX, let deltaY else { return false }
            return (-1000...1000).contains(deltaX) && (-1000...1000).contains(deltaY)
        case "type":
            guard let text else { return false }
            return !text.isEmpty && text.utf16.count <= 200
                && !text.unicodeScalars.contains { $0.value < 32 || $0.value == 127 }
        case "key": return key == "Backspace" || key == "Enter"
        default: return false
        }
    }
}

struct RelayState: Codable {
    let participants: [Participant]
    let events: [PointerEvent]
    let cursor: Int
    let expiresAt: Double

    func permittedControls(after sequence: Int) -> [PointerEvent] {
        events.filter { event in
            event.sequence > sequence && event.validControl
            && participants.contains { $0.id == event.participantId && $0.allowed }
        }.sorted { $0.sequence < $1.sequence }
    }
}

struct FramePayload: Encodable {
    let image: String
    let width: Int
    let height: Int
}

enum RelayError: LocalizedError {
    case invalidURL
    case response(Int)

    var errorDescription: String? {
        switch self {
        case .invalidURL: "Enter an HTTPS relay URL (HTTP is supported for localhost development)."
        case .response(let code): "Relay returned HTTP \(code)."
        }
    }
}

struct Relay: Sendable {
    let base: URL
    private let client: URLSession

    init(address: String, client: URLSession = .shared) throws {
        guard let url = URL(string: address.trimmingCharacters(in: .whitespacesAndNewlines)),
              let host = url.host, url.user == nil, url.password == nil,
              url.query == nil, url.fragment == nil,
              url.scheme == "https" || (url.scheme == "http" && ["localhost", "127.0.0.1", "[::1]"].contains(host))
        else { throw RelayError.invalidURL }
        self.base = url
        self.client = client
    }

    func start(name: String) async throws -> SharedSession {
        let data = try await request(path: ["v1", "sessions"], method: "POST", body: ["name": name])
        return try JSONDecoder().decode(SharedSession.self, from: data)
    }

    func upload(_ frame: FramePayload, session: SharedSession) async throws -> Int {
        struct Receipt: Decodable { let sequence: Int }
        let data = try await request(path: ["v1", "sessions", session.id, "frame"], method: "POST",
                              token: session.hostToken, body: frame)
        return try JSONDecoder().decode(Receipt.self, from: data).sequence
    }

    func state(session: SharedSession, after cursor: Int) async throws -> RelayState {
        let data = try await request(path: ["v1", "sessions", session.id, "state"], method: "GET",
                                     token: session.hostToken, query: [URLQueryItem(name: "after", value: String(cursor))])
        return try JSONDecoder().decode(RelayState.self, from: data)
    }

    func control(session: SharedSession, participantID: String, allowed: Bool) async throws {
        struct Grant: Encodable {
            let participantId: String
            let allowed: Bool
        }
        _ = try await request(path: ["v1", "sessions", session.id, "control"], method: "POST",
                              token: session.hostToken, body: Grant(participantId: participantID, allowed: allowed))
    }

    func end(session: SharedSession) async throws {
        _ = try await request(path: ["v1", "sessions", session.id], method: "DELETE", token: session.hostToken)
    }

    private func request(path: [String], method: String, token: String? = nil,
                         body: (any Encodable)? = nil, query: [URLQueryItem] = []) async throws -> Data {
        let url = path.reduce(base) { $0.appending(path: $1) }
        guard var components = URLComponents(url: url, resolvingAgainstBaseURL: false) else {
            throw RelayError.invalidURL
        }
        if !query.isEmpty { components.queryItems = query }
        guard let requestURL = components.url else { throw RelayError.invalidURL }
        var request = URLRequest(url: requestURL)
        request.httpMethod = method
        request.timeoutInterval = 8
        request.cachePolicy = .reloadIgnoringLocalCacheData
        if let token { request.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization") }
        if let body {
            request.httpBody = try JSONEncoder().encode(body)
            request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        }
        let (data, response) = try await client.data(for: request)
        guard let http = response as? HTTPURLResponse else { throw URLError(.badServerResponse) }
        guard (200..<300).contains(http.statusCode) else { throw RelayError.response(http.statusCode) }
        return data
    }
}

struct BrowserAddress {
    static func destination(_ input: String) -> URL? {
        let text = input.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.isEmpty else { return nil }
        if let url = URL(string: text), let scheme = url.scheme?.lowercased(),
           ["http", "https"].contains(scheme), url.host != nil { return url }
        if !text.contains(where: \.isWhitespace), !text.contains("://"), text.contains("."),
           let url = URL(string: "https://\(text)"), url.host != nil { return url }
        var search = URLComponents(string: "https://www.google.com/search")
        search?.queryItems = [URLQueryItem(name: "q", value: text)]
        return search?.url
    }

}
