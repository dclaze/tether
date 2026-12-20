(() => {
  "use strict";
  const bridge = window.TetherOpenUIBridge;
  const { React, createRoot, Renderer, openuiChatLibrary } = window.__OpenUI;
  if (!bridge || !React || !createRoot || !Renderer || !openuiChatLibrary) return;

  const allowed = new Set(["Card", "CardHeader", "TextContent", "Buttons", "Button"]);
  const library = openuiChatLibrary.extend({
    components: { remove: Object.keys(openuiChatLibrary.components).filter((name) => !allowed.has(name)) },
  });
  const root = createRoot(document.getElementById("root"));
  let isStreaming = false;
  let trustedClick = false;
  document.addEventListener("click", (event) => {
    if (event.target instanceof Element && event.target.closest("a")) {
      event.preventDefault();
      event.stopPropagation();
      trustedClick = false;
      return;
    }
    trustedClick = event.isTrusted;
    setTimeout(() => { trustedClick = false; }, 0);
  }, true);

  function onAction(event) {
    if (!trustedClick || isStreaming || event.type !== "continue_conversation") return;
    const text = event.humanFriendlyMessage;
    if (typeof text !== "string" || text.length === 0 || text.length > 4096) return;
    trustedClick = false;
    bridge.postMessage(JSON.stringify({ type: "suggestion", text }));
  }

  bridge.onmessage = (event) => {
    let data;
    try { data = JSON.parse(event.data); } catch (_) { return; }
    if (!data || data.type !== "render" || typeof data.source !== "string" ||
        data.source.length > 16384 || typeof data.isStreaming !== "boolean") return;
    isStreaming = data.isStreaming;
    root.render(React.createElement(Renderer, { response: data.source, isStreaming, library, onAction }));
  };
  bridge.postMessage(JSON.stringify({ type: "ready" }));
})();
