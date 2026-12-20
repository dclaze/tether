import Foundation
import Observation
import SwiftUI
import WebKit
import ImageIO

@MainActor
@Observable
final class ViewerTransport: NSObject, WKNavigationDelegate {
    private(set) var status = "Paste a viewer invitation"
    private(set) var joining = false
    private(set) var connected = false
    private(set) var state: ViewerStatePacket?
    private(set) var frame: ViewerFrame?
    private(set) var image: UIImage?
    private(set) var error: String?

    @ObservationIgnored private var task: Task<Void, Never>?
    @ObservationIgnored private var generation = UUID()
    @ObservationIgnored private var ready = false
    @ObservationIgnored private var web: WKWebView?
    @ObservationIgnored private var name = ""
    @ObservationIgnored private var lastInputAt = Date.distantPast
    @ObservationIgnored private var lastSequence = 0
    @ObservationIgnored private var handler: ViewerScriptHandler?

    var webView: WKWebView {
        if let web { return web }
        let config = WKWebViewConfiguration()
        config.websiteDataStore = .nonPersistent()
        let handler = ViewerScriptHandler()
        handler.owner = self
        self.handler = handler
        config.userContentController.add(handler, name: "tetherViewer")
        let web = WKWebView(frame: .zero, configuration: config)
        web.navigationDelegate = self
        web.isUserInteractionEnabled = false
        web.loadHTMLString(Self.peerHTML, baseURL: nil)
        self.web = web
        return web
    }

    func join(invitation: String, name: String) {
        guard !joining, !connected else { return }
        guard let hello = ViewerCommand.hello(name: name.trimmingCharacters(in: .whitespacesAndNewlines)),
              let name = hello.name else { error = "Enter a name of 1–48 characters."; return }
        let invite: ViewerInvite
        do { invite = try ViewerInvite.parse(invitation) }
        catch { self.error = error.localizedDescription; return }
        self.name = name
        error = nil
        joining = true
        status = "Joining viewer session…"
        let attempt = UUID()
        generation = attempt
        _ = webView
        task = Task {
            do {
                while !ready {
                    guard generation == attempt, ViewerInvite.millisecondsNow() < invite.expiresAt else { throw ViewerError.expired }
                    try await Task.sleep(for: .milliseconds(100))
                }
                let client = ViewerSignalClient()
                let token = try await client.join(invite)
                guard generation == attempt else { return }
                status = "Waiting for the host to approve you…"
                let offer = try await client.waitForOffer(invite, token: token)
                guard generation == attempt else { return }
                status = "Opening a direct viewer connection…"
                let data = try JSONEncoder().encode(offer)
                let offerObject = try JSONSerialization.jsonObject(with: data)
                let answerObject = try await webView.callAsyncJavaScript(
                    "return await window.tetherViewer.answer(offer, stun);",
                    arguments: ["offer": offerObject, "stun": "stun:stun.l.google.com:19302"],
                    in: nil, contentWorld: .page
                )
                guard generation == attempt, let answerObject else { return }
                let answerData = try JSONSerialization.data(withJSONObject: answerObject)
                let answer = try JSONDecoder().decode(ViewerSignal.self, from: answerData)
                try await client.answer(answer, invite: invite, token: token)
                while generation == attempt && !connected {
                    guard ViewerInvite.millisecondsNow() < invite.expiresAt else { throw ViewerError.expired }
                    try await Task.sleep(for: .milliseconds(200))
                }
            } catch {
                guard generation == attempt else { return }
                terminate(message: error.localizedDescription)
            }
        }
    }

    func sendPointer(action: String, position: PointerPosition, deltaY: Double? = nil, text: String? = nil, key: String? = nil) {
        guard connected, let frame, state?.paused != true else { return }
        let allowed = state?.allowed == true && state?.browserControlAvailable == true
        if action == "type" || action == "key" {
            guard state?.controlSurface == "browser" else { return }
        }
        let now = Date()
        let interval = action == "move" ? 0.1 : 0.25
        guard now.timeIntervalSince(lastInputAt) >= interval,
              let command = ViewerCommand.pointer(action: action, position: position, sequence: frame.sequence, allowed: allowed,
                                                  deltaX: deltaY == nil ? nil : 0, deltaY: deltaY, text: text, key: key)
        else { return }
        lastInputAt = now
        send(command)
    }

    func requestControl() {
        guard connected, state?.allowed == false, state?.requested == false else { return }
        send(.init(type: "request_control"))
    }

    func leave() {
        if connected {
            web?.evaluateJavaScript("window.tetherViewer?.leave();", completionHandler: nil)
        }
        terminate(message: nil)
    }

    fileprivate func event(_ body: Any) {
        guard let event = body as? [String: Any], let type = event["type"] as? String else { return }
        switch type {
        case "ready":
            ready = true
        case "open":
            guard joining, let hello = ViewerCommand.hello(name: name) else { return }
            connected = true
            joining = false
            status = "Connected • waiting for the first frame"
            send(hello)
        case "message":
            guard connected, let text = event["text"] as? String, text.utf8.count < 60_000,
                  let data = text.data(using: .utf8),
                  let message = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
                  let packetType = message["type"] as? String else { return }
            if packetType == "viewer_state", let value = try? JSONDecoder().decode(ViewerStatePacket.self, from: data), value.valid {
                if let current = state, current.participantId != value.participantId { terminate(message: "Viewer identity changed."); return }
                state = value
                if value.paused == true {
                    image = nil
                    frame = nil
                    status = "Host has paused the shared view"
                } else {
                    status = value.allowed ? "Control allowed" : "View only"
                }
            } else if packetType == "frame", state != nil, state?.paused != true,
                      let value = try? JSONDecoder().decode(ViewerFrame.self, from: data), let jpeg = value.jpeg,
                      value.sequence > lastSequence,
                      let source = CGImageSourceCreateWithData(jpeg as CFData, [kCGImageSourceShouldCache: false] as CFDictionary),
                      let metadata = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any],
                      metadata[kCGImagePropertyPixelWidth] as? Int == value.width,
                      metadata[kCGImagePropertyPixelHeight] as? Int == value.height,
                      let raster = CGImageSourceCreateImageAtIndex(source, 0, nil) {
                lastSequence = value.sequence
                frame = value
                image = UIImage(cgImage: raster)
            } else if packetType == "ended" {
                terminate(message: "The host ended sharing.")
            }
        case "closed", "error":
            if connected || joining { terminate(message: "The viewer connection ended.") }
        default:
            break
        }
    }

    private func send(_ command: ViewerCommand) {
        guard connected, let data = try? JSONEncoder().encode(command),
              let text = String(data: data, encoding: .utf8) else { return }
        let attempt = generation
        Task {
            guard generation == attempt, connected else { return }
            _ = try? await webView.callAsyncJavaScript("window.tetherViewer.send(text);", arguments: ["text": text], in: nil, contentWorld: .page)
        }
    }

    private func terminate(message: String?) {
        generation = UUID()
        task?.cancel()
        task = nil
        joining = false
        connected = false
        state = nil
        frame = nil
        image = nil
        name = ""
        lastSequence = 0
        error = message
        status = message == nil ? "Paste a viewer invitation" : "Disconnected"
        web?.evaluateJavaScript("window.tetherViewer?.stop();", completionHandler: nil)
    }

    func webView(_ webView: WKWebView, decidePolicyFor navigationAction: WKNavigationAction,
                 decisionHandler: @escaping (WKNavigationActionPolicy) -> Void) {
        let url = navigationAction.request.url
        decisionHandler(url?.scheme == "about" ? .allow : .cancel)
    }

    func webViewWebContentProcessDidTerminate(_ webView: WKWebView) {
        ready = false
        terminate(message: "The viewer connection ended.")
        webView.loadHTMLString(Self.peerHTML, baseURL: nil)
    }

    static let peerHTML = """
    <!doctype html><html><head>
    <meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src 'unsafe-inline'; connect-src 'none'; base-uri 'none'; form-action 'none'">
    </head><body><script>
    (() => {
        const emit = value => window.webkit.messageHandlers.tetherViewer.postMessage(value);
        let peer, channel, epoch = 0;
        function stop() {
            epoch++;
            if (channel) { channel.onclose = null; channel.close(); channel = null; }
            if (peer) { peer.onconnectionstatechange = null; peer.close(); peer = null; }
        }
        function bind(value, attempt) {
            if (attempt !== epoch || value.label !== 'tether-viewer' || channel) { value.close(); return; }
            channel = value;
            value.onopen = () => { if (epoch === attempt) emit({type:'open'}); };
            value.onmessage = event => {
                if (epoch === attempt && typeof event.data === 'string' && event.data.length < 60000) {
                    emit({type:'message', text:event.data});
                }
            };
            value.onclose = () => { if (epoch === attempt) emit({type:'closed'}); };
            value.onerror = () => { if (epoch === attempt) emit({type:'error'}); };
        }
        window.tetherViewer = {
            async answer(offer, stun) {
                stop();
                const attempt = epoch;
                const connection = peer = new RTCPeerConnection({iceServers:stun ? [{urls:stun}] : []});
                connection.ondatachannel = event => bind(event.channel, attempt);
                connection.onconnectionstatechange = () => {
                    if (attempt === epoch && ['failed','closed'].includes(connection.connectionState)) emit({type:'closed'});
                };
                await connection.setRemoteDescription({type:'offer', sdp:offer.sdp});
                await connection.setLocalDescription(await connection.createAnswer());
                if (connection.iceGatheringState !== 'complete') await new Promise((resolve, reject) => {
                    const timer = setTimeout(() => reject(new Error('ICE timeout')), 15000);
                    const onGather = () => {
                        if (connection.iceGatheringState === 'complete') {
                            clearTimeout(timer); connection.removeEventListener('icegatheringstatechange',onGather); resolve();
                        }
                    };
                    connection.addEventListener('icegatheringstatechange',onGather);
                    onGather();
                });
                if (attempt !== epoch) throw new Error('Canceled');
                return {version:1,type:'answer',session:offer.session,expires:offer.expires,sdp:connection.localDescription.sdp};
            },
            send(text) {
                if (!channel || channel.readyState !== 'open' || typeof text !== 'string' || text.length > 4096 || channel.bufferedAmount > 65536) return false;
                channel.send(text); return true;
            },
            leave() {
                if (channel?.readyState === 'open') channel.send(JSON.stringify({type:'leave'}));
                stop();
            },
            stop
        };
        emit({type:'ready'});
    })();
    </script></body></html>
    """
}

private final class ViewerScriptHandler: NSObject, WKScriptMessageHandler {
    weak var owner: ViewerTransport?
    func userContentController(_ userContentController: WKUserContentController, didReceive message: WKScriptMessage) {
        guard message.frameInfo.isMainFrame else { return }
        MainActor.assumeIsolated { owner?.event(message.body) }
    }
}

struct PeerWebSurface: UIViewRepresentable {
    let viewer: ViewerTransport

    func makeUIView(context: Context) -> WKWebView { viewer.webView }
    func updateUIView(_ uiView: WKWebView, context: Context) {}
}
