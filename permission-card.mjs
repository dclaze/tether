// Browser-only presentation. The input is the host's authenticated inspect result.
// The host owns authorization, approval requests, errors and session lifecycle.
const css = `
  :host {
    display: block;
    max-inline-size: 100%;
    color-scheme: light;
    font: 400 1rem/1.5 var(--tether-font, ui-sans-serif, system-ui, sans-serif);
    color: var(--tether-text, #17292e);
  }
  *, *::before, *::after { box-sizing: border-box }
  [part="card"] {
    max-inline-size: var(--tether-max-width, 32rem);
    padding: var(--tether-padding, clamp(1rem, 4vw, 1.75rem));
    border: var(--tether-border, 1px solid #aebcc1);
    border-radius: var(--tether-radius, 1rem);
    background: var(--tether-surface, #fff);
    box-shadow: var(--tether-shadow, 0 6px 24px #17292e12);
    overflow-wrap: anywhere;
  }
  [part="brand"] {
    color: var(--tether-accent, #214b57);
    font-weight: 750;
    letter-spacing: .08em;
    margin-block: 0 .25rem;
  }
  [part="heading"] {
    font-size: 1.5rem;
    line-height: 1.2;
    margin: 0 0 1.25rem;
  }
  dl { margin: 0 }
  dt { color: var(--tether-muted, #4a6268); font-size: .875rem }
  dd { margin: .1rem 0 .75rem; font-weight: 600 }
  [part="request-code"] {
    display: inline-block;
    padding: .35rem .65rem;
    border-radius: .3rem;
    background: var(--tether-subtle, #eff4f3);
    font-family: var(--tether-code-font, ui-monospace, monospace);
    font-size: .95rem;
  }
  [part="scope"] { margin: 0; padding-inline-start: 1.25rem }
  [part="scope"] li { font-weight: 500; padding-block: .125rem }
  [part="identity-detail"], [part="resource-detail"], [part="right-detail"] {
    display: block;
    font-weight: 400;
    font-size: .875rem;
  }
  [part="note"] {
    margin: .75rem 0;
    padding: .75rem;
    border-inline-start: 3px solid var(--tether-accent, #214b57);
    background: var(--tether-subtle, #eff4f3);
    font-size: .875rem;
  }
  [part="status"] {
    margin: .5rem 0;
    color: var(--tether-muted, #4a6268);
    font-size: .875rem;
  }
  [part="actions"] {
    display: flex;
    flex-wrap: wrap;
    gap: .625rem;
  }
  button {
    appearance: none;
    flex: 1 1 7rem;
    min-block-size: 44px;
    border: 1px solid var(--tether-accent, #214b57);
    border-radius: var(--tether-button-radius, .5rem);
    padding: .5rem 1rem;
    font: inherit;
    font-weight: 650;
    cursor: pointer;
  }
  [part="approve"] {
    background: var(--tether-accent, #214b57);
    color: var(--tether-on-accent, #fff);
  }
  [part="deny"] {
    background: var(--tether-surface, #fff);
    color: var(--tether-text, #17292e);
  }
  button:focus-visible {
    outline: 3px solid var(--tether-focus, #007e91);
    outline-offset: 3px;
  }
  button:disabled { opacity: .65; cursor: default }
`;

function element(tag,part,text) {
  const node=document.createElement(tag);
  if(part)node.setAttribute('part',part);
  if(text!==undefined)node.textContent=text;
  return node;
}

export function createPermissionCard(request,{resourceLabel,requestCode,rightLabel=right=>right,approveLabel='Approve',denyLabel='Deny'}={}) {
  const {id,resource,requester,rights,requestUntil,status}=request;
  const scope=[...rights];
  const host=document.createElement('div');
  host.setAttribute('data-tether-permission-card','');
  const shadow=host.attachShadow({mode:'open'});
  const style=element('style',null,css);
  const card=element('section','card');
  card.setAttribute('aria-labelledby','permission-title');
  const heading=element('h2','heading','Permission request');
  heading.id='permission-title';
  card.append(element('p','brand','tether'),heading);

  const details=element('dl','details');
  function field(label,part,...content) {
    const value=element('dd',part);
    value.append(...content);
    details.append(element('dt','field-label',label),value);
  }
  field('Request code','request',element('code','request-code',requestCode??id));
  field('Verified requester','identity',element('span','identity-label',requester.label),
    element('span','identity-detail',requester.kind+' · '+requester.issuer));
  const resourceContent=[element('span','resource-label',resourceLabel??resource)];
  if(resourceLabel&&resourceLabel!==resource)resourceContent.push(element('span','resource-detail',resource));
  field('Resource','resource',...resourceContent);
  const rightsList=element('ul','scope');
  for(const right of scope){
    const label=rightLabel(right)??right;
    const item=element('li','right');
    item.append(element('span','right-label',label));
    if(label!==right)item.append(element('span','right-detail',right));
    rightsList.append(item);
  }
  field('Requested access','rights',rightsList);
  const expiryDate=new Date(requestUntil);
  const expiry=element('time','expiry',new Intl.DateTimeFormat(undefined,{
    dateStyle:'medium',timeStyle:'long'
  }).format(expiryDate));
  expiry.dateTime=expiryDate.toISOString();
  field('Request expires','expiry-field',expiry);
  card.append(details,element('p','note','Conversation not independently verified.'));

  const statusText=element('p','status');
  statusText.setAttribute('role','status');
  const approve=element('button','approve',approveLabel);
  const deny=element('button','deny',denyLabel);
  const actions=element('div','actions');
  actions.setAttribute('aria-label','Permission decisions');
  actions.setAttribute('role','group');
  for(const button of [approve,deny])button.type='button';
  actions.append(approve,deny);
  card.append(statusText,actions);
  shadow.append(style,card);

  let busy=false;
  function syncActions() {
    const current=status==='pending'&&requestUntil<=Date.now()?'expired':status;
    const available=current==='pending'&&!busy;
    approve.disabled=deny.disabled=!available;
    actions.setAttribute('aria-busy',String(busy));
    statusText.textContent=busy?'Processing decision…':current==='pending'?'Awaiting your decision.':'Request '+current+'.';
    return available;
  }
  host.tetherSetBusy=value=>{
    busy=Boolean(value);
    syncActions();
  };
  function decision(event,type,detail) {
    if(event.isTrusted&&syncActions()) {
      host.dispatchEvent(new CustomEvent(type,{detail,bubbles:true,composed:true}));
    }
  }
  approve.addEventListener('click',event=>decision(event,'tether-approve',{id,rights:[...scope]}));
  deny.addEventListener('click',event=>decision(event,'tether-deny',{id}));
  syncActions();
  return host;
}
