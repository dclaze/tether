# Tether app packaging: research and recommendation

Tether Preview 36 accepts an app as a map of files, but serializes and sends the entire map as one JSON payload. A local measurement of Radio Club found 25 files and a 1,541,862-byte request; its `index.html` was 3,928 bytes and images accounted for 815,648 bytes of base64 strings. A gzip experiment reduced the request to 741,731 bytes. These are local byte counts, not phone speed or battery measurements.

## Recommendation

Use a versioned Tether app manifest and ordinary JavaScript modules, styles and assets stored as separate files. Start with a deterministic `tether pack` command that gives the agent a short manifest or private local file handle instead of placing the full source in model-visible tool arguments. Negotiate a new format and retain the existing file-map protocol for older clients.

The manifest should identify the app and publisher, schema and app versions, entry point, files with relative paths, MIME types, byte lengths and content digests, requested capabilities, minimum host version and state-schema version. A digest verifies bytes; it does not establish publisher identity. Bind updates to a trusted publisher or explicit owner decision and require fresh approval for changed publishers or increased permissions.

Stage and verify a complete version before atomically activating it. Transfer only missing or changed bounded blobs, with backpressure and safe resume; preserve the previous version for rollback. Resolve module dependencies at package time. Keep code updates separate from typed state updates and preserve the existing offline isolation. Validate paths, links, expansion ratios, total storage and file counts. Android warns that WebView bridges need strict origin and capability checks: [Android WebView native bridge risks](https://developer.android.com/privacy-and-security/risks/insecure-webview-native-bridges).

## Options

| Approach | Fit | Main limitation |
| --- | --- | --- |
| Versioned manifest and separate files | Offline apps, individual modules and incremental updates | Requires a Tether packaging and transfer protocol |
| ZIP with manifest and files | Compressed initial installation and familiar tooling | Incremental update and safe resumability still need a protocol |
| OpenUI or A2UI | Dynamic agent-generated cards and forms | Component surfaces do not replace a general offline app runtime |
| MCP Apps | Interoperable interactive UI for compatible MCP hosts | Needs a Tether host adapter and separate install/update lifecycle |
| Hosted web app or PWA | Centrally updated networked services | Requires hosting, authentication and network decisions; existing Tether app surfaces are offline-isolated |

[Web App Manifest](https://www.w3.org/TR/appmanifest/) is useful for metadata but does not define package updates. [JSON Schema 2020-12](https://json-schema.org/draft/2020-12) can validate the manifest and messages. Android's [WebViewAssetLoader](https://developer.android.com/develop/ui/views/layout/webapps/load-local-content) serves local files through web-like URLs. [A2UI](https://a2ui.org/specification/v1.0-a2ui/) and [MCP Apps](https://modelcontextprotocol.io/extensions/apps/overview) address interactive UI at different layers. For a hosted update service, consider [TUF](https://theupdateframework.io/docs/security/) for update integrity and rollback protection.

## Migration is essential

The current `LocalSurface` derives its WebView origin and saved filename from both app identity and source. Changing a bundle can therefore produce a new origin, strand existing local storage and create another shelf entry. Use a stable per-install origin bound to an authorized publisher, and explicitly migrate and verify existing data; do not assume WebView storage moves between origins. The current receiver buffers one complete transfer and supports only one transfer per peer, so the new protocol must also bound peak memory and avoid whole-bundle resends.

Validate on an isolated emulator and a real phone: offline reopen, old-state migration, interrupted transfer, duplicate delivery, rollback, app isolation, permission escalation, peak memory and transfer time. Distinguish upload, owner approval, activation and visible rendering.
