import Observation
import SwiftUI
import WebKit

@MainActor
@Observable
final class Browser: NSObject, WKNavigationDelegate, WKUIDelegate {
    let webView: WKWebView
    var address = ""
    var canGoBack = false
    var canGoForward = false
    var loading = false
    var problem: String?

    override init() {
        let configuration = WKWebViewConfiguration()
        configuration.allowsInlineMediaPlayback = true
        webView = WKWebView(frame: .zero, configuration: configuration)
        super.init()
        webView.navigationDelegate = self
        webView.uiDelegate = self
        webView.allowsBackForwardNavigationGestures = true
        webView.loadHTMLString("""
        <!doctype html><html><head><meta name="viewport" content="width=device-width,initial-scale=1">
        <style>body{font:17px -apple-system;background:#f5f6f5;color:#16342c;display:grid;place-items:center;height:90vh;text-align:center;}h1{font-size:52px;letter-spacing:-4px;margin-bottom:12px;}p{color:#64716b}</style></head>
        <body><main><h1>tether</h1><p>Enter a website or search above to browse.</p></main></body></html>
        """, baseURL: nil)
    }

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

    func navigate() {
        guard let url = Self.destination(address) else { return }
        problem = nil
        webView.load(URLRequest(url: url))
    }

    func webView(_ webView: WKWebView, didStartProvisionalNavigation navigation: WKNavigation!) {
        loading = true
        problem = nil
    }

    func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
        loading = false
        if let url = webView.url, ["http", "https"].contains(url.scheme) {
            address = url.absoluteString
        }
        canGoBack = webView.canGoBack
        canGoForward = webView.canGoForward
    }

    func webView(_ webView: WKWebView, didFailProvisionalNavigation navigation: WKNavigation!, withError error: Error) {
        loading = false
        if (error as NSError).code != NSURLErrorCancelled { problem = error.localizedDescription }
    }

    func webView(_ webView: WKWebView, didFail navigation: WKNavigation!, withError error: Error) {
        loading = false
        if (error as NSError).code != NSURLErrorCancelled { problem = error.localizedDescription }
    }

    func webView(_ webView: WKWebView, decidePolicyFor navigationAction: WKNavigationAction,
                 decisionHandler: @escaping (WKNavigationActionPolicy) -> Void) {
        let scheme = navigationAction.request.url?.scheme?.lowercased()
        decisionHandler(["http", "https", "about", "data", "blob"].contains(scheme) ? .allow : .cancel)
    }

    func webView(_ webView: WKWebView, createWebViewWith configuration: WKWebViewConfiguration,
                 for navigationAction: WKNavigationAction, windowFeatures: WKWindowFeatures) -> WKWebView? {
        if navigationAction.targetFrame == nil,
           let scheme = navigationAction.request.url?.scheme, ["http", "https"].contains(scheme) {
            webView.load(navigationAction.request)
        }
        return nil
    }

    func capture() async throws -> FramePayload? {
        let size = webView.bounds.size
        guard size.width > 0, size.height > 0, webView.window != nil else { return nil }
        let settings = WKSnapshotConfiguration()
        settings.rect = webView.bounds
        settings.snapshotWidth = NSNumber(value: min(size.width, 700))
        settings.afterScreenUpdates = true
        let image = try await webView.takeSnapshot(configuration: settings)
        guard let jpeg = image.jpegData(compressionQuality: 0.55), let raster = image.cgImage else { return nil }
        return FramePayload(image: "data:image/jpeg;base64,\(jpeg.base64EncodedString())",
                            width: raster.width, height: raster.height)
    }

    func applyTap(_ point: PointerPosition) async {
        guard point.valid, !loading, webView.window != nil else { return }
        // The script is constant and only receives validated normalized coordinates.
        _ = try? await webView.callAsyncJavaScript("""
            const element = document.elementFromPoint(x * window.innerWidth, y * window.innerHeight);
            if (element && typeof element.click === 'function') element.click();
            """, arguments: ["x": point.x, "y": point.y], in: nil, contentWorld: .page)
    }
}

struct WebSurface: UIViewRepresentable {
    let browser: Browser

    func makeUIView(context: Context) -> WKWebView { browser.webView }
    func updateUIView(_ uiView: WKWebView, context: Context) {}
}
