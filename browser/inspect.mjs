// Runs in the website. No JavaScript, selectors or code are supplied by the agent.
export function inspect(includeText) {
  const visible = el => {
    const r = el.getBoundingClientRect();
    return r.width > 1 && r.height > 1 && r.top < innerHeight && r.bottom > 0 &&
      r.left < innerWidth && r.right > 0 &&
      el.checkVisibility({checkOpacity:true,checkVisibilityCSS:true});
  };
  const clean = text => (text||'').replace(/\s+/g,' ').trim().slice(0,72);
  const nodes = [], controls = [];
  for (const el of document.querySelectorAll('a[href],button,input,textarea,[role=button],[role=link]')) {
    if (nodes.length === 24) break;
    if (!visible(el) || el.closest('[inert],[aria-hidden=true],[contenteditable]') ||
        el.matches(':disabled,[aria-disabled=true]')) continue;
    const tag=el.localName;
    const type=el.type || '';
    let kind='click';
    if (tag==='a' && (el.hasAttribute('download') || (el.target && el.target!=='_self') ||
        !/^https?:$/.test(el.protocol) || el.origin!==location.origin)) continue;
    if (tag==='input' || tag==='textarea') {
      if (!['checkbox','radio','button','submit'].includes(type)) {
        if (!['text','search','textarea'].includes(type) || el.readOnly) continue;
        const hint = [el.autocomplete,el.name,el.id,el.getAttribute('aria-label'),el.placeholder,
          el.labels?.[0]?.innerText].join(' ');
        if (/(otp|pass|token|secret|card|cc-|pin\b|code|auth|e-?mail|user|phone|billing|account|bank|ssn|security)/i.test(hint) ||
            el.form?.querySelector('input[type=password]')) continue;
        kind='fill';
      }
    }
    const label = clean(el.getAttribute('aria-label') || el.labels?.[0]?.innerText ||
      (['textarea','input'].includes(tag) ? el.placeholder : el.innerText)) || tag;
    controls.push({index:nodes.length,kind,label,...(['checkbox','radio'].includes(type)?{checked:!!el.checked}:{})});
    nodes.push(el);
  }
  let text='';
  if (includeText && document.body) {
    const walker=document.createTreeWalker(document.body,NodeFilter.SHOW_TEXT);
    for(let n=walker.nextNode();n && text.length<1200;n=walker.nextNode()){
      const el=n.parentElement;
      if(!el||el.closest('script,style,noscript,template,input,textarea,select,[contenteditable],[hidden],[aria-hidden=true]')||!visible(el))continue;
      const v=n.textContent.trim().replace(/\s+/g,' ');
      if(v) text+=(text?' ':'')+v;
    }
  }
  return {nodes,view:{controls,y:Math.round(scrollY),...(includeText?{text:text.slice(0,1200)}:{})}};
}
