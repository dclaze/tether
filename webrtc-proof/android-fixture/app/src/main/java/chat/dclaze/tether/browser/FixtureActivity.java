package chat.dclaze.tether.browser;

import android.app.Activity;
import android.os.Bundle;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;
import android.widget.FrameLayout;
import org.json.JSONObject;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;

public final class FixtureActivity extends Activity implements AgentPeer.Listener {
    public final BlockingQueue<String> events = new LinkedBlockingQueue<>();
    public final BlockingQueue<String> remote = new LinkedBlockingQueue<>();
    public AgentPeer agent;
    public AgentRendezvous rendezvous;
    public WebView browser, guest;
    public boolean rejectOpenUi;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        FrameLayout root = new FrameLayout(this);
        browser = new WebView(this);
        browser.getSettings().setJavaScriptEnabled(true);
        browser.loadDataWithBaseURL("https://fixture.invalid/", "<html><body><button style='position:fixed;inset:0;width:100%;height:100%' onclick=\"document.title='tapped'\">Tap target</button></body></html>", "text/html", "UTF-8", null);
        root.addView(browser, new FrameLayout.LayoutParams(-1, -1));
        guest = new WebView(this);
        guest.getSettings().setJavaScriptEnabled(true);
        guest.addJavascriptInterface(new Object() { @JavascriptInterface public void message(String value) { remote.add(value); } }, "fixtureNative");
        guest.loadDataWithBaseURL("https://fixture.invalid/", "<html><body>fixture</body></html>", "text/html", "UTF-8", null);
        FrameLayout.LayoutParams hidden = new FrameLayout.LayoutParams(1, 1);
        guest.setAlpha(0f);
        root.addView(guest, hidden);
        setContentView(root);
        agent = new AgentPeer(this, browser, this);
        rendezvous = new AgentRendezvous(this, browser, new AgentRendezvous.Listener() {
            @Override public void onState(String state) { events.add("rv:" + state); }
            @Override public void onInviteReady() { events.add("rv:ready"); }
            @Override public boolean onOpenUi(String source) { events.add("rv-openui:" + source); return true; }
        });
    }

    @Override protected void onResume() { super.onResume(); agent.onForeground(); rendezvous.onForeground(); }
    @Override protected void onPause() { agent.onBackground(); rendezvous.onBackground(); super.onPause(); }
    @Override protected void onDestroy() { agent.close(); rendezvous.close(); guest.destroy(); browser.destroy(); super.onDestroy(); }
    @Override public void onAnswer(String value) { events.add("answer:" + value); }
    @Override public void onOffer(String value) { events.add("offer:" + value); }
    @Override public void onHostApproved() { events.add("approved"); }
    @Override public void onState(String value) { events.add("state:" + value); }
    @Override public boolean onOpenUi(String value) { if (rejectOpenUi) return false; events.add("openui:" + value); return true; }

    public void acceptOffer(String offer) {
        String code = "(async()=>{const o=" + offer + ";const p=new RTCPeerConnection({iceServers:[]});window.testPeer=p;p.ondatachannel=e=>{window.testChannel=e.channel;e.channel.onopen=()=>fixtureNative.message('open');e.channel.onmessage=m=>fixtureNative.message(m.data)};await p.setRemoteDescription({type:'offer',sdp:o.sdp});await p.setLocalDescription(await p.createAnswer());if(p.iceGatheringState!=='complete')await new Promise(r=>p.addEventListener('icegatheringstatechange',()=>{if(p.iceGatheringState==='complete')r()}));fixtureNative.message(JSON.stringify({version:1,type:'answer',session:o.session,expires:o.expires,sdp:p.localDescription.sdp}))})().catch(()=>fixtureNative.message('error'))";
        guest.evaluateJavascript(code, null);
    }
    public void send(JSONObject request) { guest.evaluateJavascript("window.testChannel.send(" + JSONObject.quote(request.toString()) + ")", null); }
}
