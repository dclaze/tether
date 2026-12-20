import Observation
import SwiftUI
import WebKit

struct BrowserViewport: Equatable {
    let revision: Int
    let bounds: CGRect
    let scrollOffset: CGPoint
    let zoomScale: CGFloat
}

@MainActor
@Observable
final class Browser: NSObject, WKNavigationDelegate, WKUIDelegate {
    let webView: WKWebView
    var address = ""
    var canGoBack = false
    var canGoForward = false
    var loading = false
    var problem: String?
    private var revision = 0

    var viewport: BrowserViewport {
        BrowserViewport(revision: revision, bounds: webView.bounds,
                        scrollOffset: webView.scrollView.contentOffset, zoomScale: webView.scrollView.zoomScale)
    }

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

    func navigate() {
        guard let url = BrowserAddress.destination(address) else { return }
        problem = nil
        webView.load(URLRequest(url: url))
    }

    func webView(_ webView: WKWebView, didStartProvisionalNavigation navigation: WKNavigation!) {
        revision += 1
        loading = true
        problem = nil
    }

    func webView(_ webView: WKWebView, didCommit navigation: WKNavigation!) {
        revision += 1
    }

    func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
        revision += 1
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

    func capture() async throws -> (FramePayload, BrowserViewport)? {
        let capturedViewport = viewport
        let size = capturedViewport.bounds.size
        guard size.width > 0, size.height > 0, webView.window != nil else { return nil }
        let settings = WKSnapshotConfiguration()
        settings.rect = webView.bounds
        settings.snapshotWidth = NSNumber(value: min(size.width, 700))
        settings.afterScreenUpdates = true
        let image = try await webView.takeSnapshot(configuration: settings)
        guard viewport == capturedViewport, let raster = image.cgImage else { return nil }
        let ratio = min(1, 1200 / CGFloat(max(raster.width, raster.height)))
        let output = CGSize(width: max(1, floor(CGFloat(raster.width) * ratio)),
                            height: max(1, floor(CGFloat(raster.height) * ratio)))
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1
        format.opaque = true
        let scaled = UIGraphicsImageRenderer(size: output, format: format).image { _ in
            image.draw(in: CGRect(origin: .zero, size: output))
        }
        guard let jpeg = scaled.jpegData(compressionQuality: 0.55) else { return nil }
        let frame = FramePayload(image: "data:image/jpeg;base64,\(jpeg.base64EncodedString())",
                                 width: Int(output.width), height: Int(output.height))
        return (frame, capturedViewport)
    }

    func applyControl(_ event: PointerEvent) async {
        guard event.validControl, !loading, webView.window != nil else { return }
        // All commands use a constant script. Only bounded typed values cross the relay.
        _ = try? await webView.callAsyncJavaScript("""
            const element = document.elementFromPoint(x * window.innerWidth, y * window.innerHeight);
            if (action === 'tap') {
                if (!element || typeof element.click !== 'function') return;
                if (element.matches('input, textarea, [contenteditable="true"]')) element.focus();
                element.click();
                return;
            }
            if (action === 'scroll') {
                for (let target = element; target && target !== document.body; target = target.parentElement) {
                    const style = getComputedStyle(target);
                    if ((/(auto|scroll)/.test(style.overflowY) && target.scrollHeight > target.clientHeight)
                        || (/(auto|scroll)/.test(style.overflowX) && target.scrollWidth > target.clientWidth)) {
                        target.scrollBy(deltaX, deltaY);
                        return;
                    }
                }
                window.scrollBy(deltaX, deltaY);
                return;
            }

            const field = document.activeElement;
            if (!field || field.disabled || field.readOnly) return;
            const isInput = field instanceof HTMLInputElement && ['text', 'search', 'url'].includes(field.type);
            const isTextarea = field instanceof HTMLTextAreaElement;
            const isEditable = field.isContentEditable;
            if (!isInput && !isTextarea && !isEditable) return;
            const metadata = [field.id, field.name, field.getAttribute('autocomplete'),
                field.getAttribute('aria-label'), field.getAttribute('placeholder'), field.getAttribute('inputmode')]
                .filter(Boolean).join(' ');
            if (/pass(word|code)?|one-time|otp|credit|card|cc-|cvv|cvc|ssn|pin|security code|secret|token/i.test(metadata)) return;

            const replacement = action === 'type' ? text : key === 'Enter' && !isInput ? '\\n' : '';
            if (isEditable) {
                if (action === 'key' && key === 'Backspace') document.execCommand('delete');
                else if (replacement) document.execCommand('insertText', false, replacement);
                return;
            }
            if (action === 'key' && key === 'Enter' && isInput) {
                if (field.form && typeof field.form.requestSubmit === 'function') field.form.requestSubmit();
                return;
            }
            let start = field.selectionStart ?? field.value.length;
            const end = field.selectionEnd ?? start;
            if (action === 'key' && key === 'Backspace' && start === end && start > 0) {
                start -= Array.from(field.value.slice(0, start)).at(-1).length;
            }
            const next = field.value.slice(0, start) + replacement + field.value.slice(end);
            const setter = Object.getOwnPropertyDescriptor(isTextarea ? HTMLTextAreaElement.prototype : HTMLInputElement.prototype, 'value').set;
            setter.call(field, next);
            field.setSelectionRange(start + replacement.length, start + replacement.length);
            field.dispatchEvent(new InputEvent('input', { bubbles: true,
                inputType: action === 'key' && key === 'Backspace' ? 'deleteContentBackward' : 'insertText',
                data: replacement || null }));
            """, arguments: ["action": event.action, "x": event.x, "y": event.y,
                              "deltaX": event.deltaX ?? 0, "deltaY": event.deltaY ?? 0,
                              "text": event.text ?? "", "key": event.key ?? ""],
            in: nil, contentWorld: .page)
    }

}

struct WebSurface: UIViewRepresentable {
    let browser: Browser

    func makeUIView(context: Context) -> WKWebView { browser.webView }
    func updateUIView(_ uiView: WKWebView, context: Context) {}
}
