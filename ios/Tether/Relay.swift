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
    let x: Double
    let y: Double

    var position: PointerPosition { PointerPosition(x: x, y: y) }
}

struct RelayState: Codable {
    let participants: [Participant]
    let events: [PointerEvent]
    let cursor: Int
    let expiresAt: Double

    func permittedTaps(after sequence: Int) -> [PointerEvent] {
        events.filter { event in
            event.sequence > sequence && event.action == "tap" && event.allowed && event.position.valid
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

    func upload(_ frame: FramePayload, session: SharedSession) async throws {
        _ = try await request(path: ["v1", "sessions", session.id, "frame"], method: "POST",
                              token: session.hostToken, body: frame)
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
