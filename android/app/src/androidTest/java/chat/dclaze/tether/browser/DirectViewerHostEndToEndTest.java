package chat.dclaze.tether.browser;

import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Rect;
import android.os.SystemClock;
import android.test.ActivityInstrumentationTestCase2;
import android.util.Base64;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityNodeInfo;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManagerFactory;
import org.json.JSONObject;

/** Actual encrypted signaling + two concurrent data channels; only synthetic content and approvals. */
@SuppressWarnings("deprecation")
public final class DirectViewerHostEndToEndTest extends ActivityInstrumentationTestCase2<MainActivity> {
    private static final String LOCAL = "https://localhost:28765/teststage";
    private MainActivity activity;
    private WebView browser;
    private final java.util.List<Guest> guests = new java.util.ArrayList<>();
    public DirectViewerHostEndToEndTest() { super(MainActivity.class); }

    public void testConcurrentAgentAndViewOnlyGuest() throws Exception {
        if (!BuildConfig.SHARE_RELAY_FIXTURE || BuildConfig.AGENT_SIGNALING_ORIGIN.isEmpty()) return;
        SSLSocketFactory previous = HttpsURLConnection.getDefaultSSLSocketFactory();
        try {
            if (LOCAL.equals(BuildConfig.AGENT_SIGNALING_ORIGIN)) trustFixture();
            Context context = getInstrumentation().getTargetContext();
            context.getSharedPreferences(MainActivity.class.getName(), Context.MODE_PRIVATE).edit().remove("agentAskEachTime").putBoolean("joltPromptShown",true).putLong("tetherUpdateLastCheck",System.currentTimeMillis()).commit();
            activity = getActivity(); browser = (WebView) field(activity,"web");
            Object direct = field(activity,"directViewer"); assertNotNull(direct);
            clickButton("+ Add agent"); JSONObject agentInvite = copyInvitation("Copy invitation");
            Guest agent = join(agentInvite,"tether-proof","Ask each time");
            getInstrumentation().runOnMainSync(() -> browser.loadDataWithBaseURL("https://fixture.invalid/", "<!doctype html><meta name='viewport' content='width=device-width,initial-scale=1'><style>html,body,button{background:#ffed00;margin:0;width:100%;height:100%;border:0}</style><button onclick='window.taps=(window.taps||0)+1'>Guest fixture</button>","text/html","UTF-8",null));
            waitForText(browser,"Guest fixture");
            clickButton("Share"); clickDialog("Invite viewer"); JSONObject viewerInvite=copyInvitation("Copy viewer link");
            assertEquals("viewer",viewerInvite.getString("role"));
            Guest viewer=join(viewerInvite,"tether-viewer","Allow view-only");
            viewer.send(new JSONObject().put("type","viewer_hello").put("name","Guest Beta"));
            JSONObject initial=viewer.state(false,false); String participant=initial.getString("participantId");
            assertTrue(participant.matches("[A-Za-z0-9_-]{22}"));
            JSONObject frame=viewer.frame(); double[] center=normalized(browser,.5,.4,direct);
            assertYellow(frame,center);
            viewer.send(pointer(frame,"tap",center)); SystemClock.sleep(700);
            assertEquals("View-only tap cannot activate host content","0",js(browser,"window.taps||0"));
            JSONObject pointed=viewer.state(false,false); assertNotNull(pointed.getJSONArray("participants").getJSONObject(0).optJSONObject("pointer"));
            LinearLayout avatars=(LinearLayout)field(direct,"avatars");
            viewer.send(new JSONObject().put("type","request_control")); viewer.state(false,true);
            getInstrumentation().runOnMainSync(() -> { assertEquals(1,avatars.getChildCount()); avatars.getChildAt(0).performClick(); });
            clickDialog("Allow control"); viewer.state(true,false);
            long deadline=SystemClock.elapsedRealtime()+10_000;
            while ("0".equals(js(browser,"window.taps||0")) && SystemClock.elapsedRealtime()<deadline) { viewer.send(pointer(viewer.frame(),"tap",center)); SystemClock.sleep(700); }
            assertEquals("Granted guest activates browser","1",js(browser,"window.taps||0"));
            getInstrumentation().runOnMainSync(() -> avatars.getChildAt(0).performClick()); clickDialog("Revoke control"); viewer.state(false,false);
            viewer.send(pointer(viewer.frame(),"tap",center)); SystemClock.sleep(700); assertEquals("Revoked guest stays view only","1",js(browser,"window.taps||0"));
            // Primary agent still works and displays a decision while guest remains connected.
            agent.send(new JSONObject().put("type","present_decision").put("id","decision").put("title","Choose fixture").put("options",new org.json.JSONArray().put("Option A").put("Option B")));
            assertTrue(agent.packet("result").getBoolean("allowed"));
            TetherOpenUI renderer=null;
            for (int i=0;i<50 && renderer==null;i++) { renderer=(TetherOpenUI)field(activity,"interactiveRenderer"); if(renderer==null)SystemClock.sleep(100); }
            assertNotNull(renderer); TetherOpenUI rendered=renderer;
            AtomicReference<WebView> content=new AtomicReference<>(); getInstrumentation().runOnMainSync(()->content.set((WebView)rendered.getView()));
            WebView decision=content.get(); waitForText(decision,"Choose fixture");
            JSONObject bounds=new JSONObject(js(decision,"(()=>{const b=[...document.querySelectorAll('button')].find(e=>e.innerText==='Option B');const r=b.getBoundingClientRect();return {x:(r.x+r.width/2)/innerWidth,y:(r.y+r.height/2)/innerHeight}})()"));
            double[] choice=normalized(decision,bounds.getDouble("x"),bounds.getDouble("y"),direct);
            viewer.send(pointer(viewer.frame(),"tap",choice)); SystemClock.sleep(700); assertNotNull("View-only guest cannot choose",field(activity,"interactiveRenderer"));
            viewer.send(new JSONObject().put("type","request_control")); viewer.state(false,true);
            getInstrumentation().runOnMainSync(() -> avatars.getChildAt(0).performClick()); clickDialog("Allow control"); viewer.state(true,false);
            deadline=SystemClock.elapsedRealtime()+10_000;
            while(field(activity,"interactiveRenderer")!=null&&SystemClock.elapsedRealtime()<deadline){ viewer.send(pointer(viewer.frame(),"tap",choice)); SystemClock.sleep(700); }
            JSONObject chosen=agent.packet("viewer_choice"); assertEquals(participant,chosen.getString("participantId")); assertEquals("guest",chosen.getString("source")); assertTrue(chosen.getBoolean("nameSelfReported")); assertEquals("Guest Beta",chosen.getString("name")); assertEquals("Option B",chosen.getString("option"));
            assertNull("Guest decision card closes after distinct event",field(activity,"interactiveRenderer"));
            viewer.send(new JSONObject().put("type","leave")); SystemClock.sleep(500);
            agent.send(new JSONObject().put("type","jolt_message").put("id","after-viewer").put("text","Agent remains connected"));
            assertTrue(agent.packet("result").getBoolean("allowed"));
        } finally {
            for(Guest guest:guests)guest.close();
            HttpsURLConnection.setDefaultSSLSocketFactory(previous);
        }
    }

    public void testBackgroundViewerRetention() throws Exception {
        if (!BuildConfig.SHARE_RELAY_FIXTURE || BuildConfig.AGENT_SIGNALING_ORIGIN.isEmpty()) return;
        SSLSocketFactory previous = HttpsURLConnection.getDefaultSSLSocketFactory();
        Context context = getInstrumentation().getTargetContext();
        String pkg = context.getPackageName();
        try {
            if (LOCAL.equals(BuildConfig.AGENT_SIGNALING_ORIGIN)) trustFixture();
            context.getSharedPreferences(MainActivity.class.getName(), Context.MODE_PRIVATE).edit()
                .remove("agentAskEachTime").putBoolean("joltPromptShown",true).putBoolean("agentRestoreJolt",true).putBoolean("agentBackgroundAttention",true)
                .putLong("tetherUpdateLastCheck",System.currentTimeMillis()).commit();
            shell("appops set "+pkg+" SYSTEM_ALERT_WINDOW allow");
            activity = getActivity(); browser = (WebView)field(activity,"web");
            Object direct = field(activity,"directViewer");
            getInstrumentation().runOnMainSync(() -> browser.loadDataWithBaseURL("https://fixture.invalid/", "<!doctype html><meta name='viewport' content='width=device-width,initial-scale=1'><style>html,body,button{background:#ffed00;margin:0;width:100%;height:100%;border:0}</style><button onclick='window.taps=(window.taps||0)+1'>Background fixture</button>","text/html","UTF-8",null));
            waitForText(browser,"Background fixture");
            clickButton("Share"); clickDialog("Pause instead of disconnecting when I switch apps"); clickDialog("Invite viewer");
            if (android.os.Build.VERSION.SDK_INT>=33 && context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)!=android.content.pm.PackageManager.PERMISSION_GRANTED) clickPermission("Allow");
            Guest guest=join(copyInvitation("Copy viewer link"),"tether-viewer","Allow view-only");
            guest.send(new JSONObject().put("type","viewer_hello").put("name","Background guest"));
            JSONObject state=guest.state(false,false); String participant=state.getString("participantId");
            clickButton("+ Add agent"); Guest agent = join(copyInvitation("Copy invitation"),"tether-proof","Ask each time");
            AgentRendezvous assistant = (AgentRendezvous)field(activity,"agent");
            for (int i=0;i<100 && !assistant.backgroundAllowed();i++) SystemClock.sleep(100);
            assertTrue("Assistant background connection authorized",assistant.backgroundAllowed());
            JSONObject before=guest.frame(); double[] center=normalized(browser,.5,.4,direct); assertYellow(before,center);
            guest.send(new JSONObject().put("type","request_control")); guest.state(false,true);
            openViewerAvatar(direct); clickDialog("Allow control"); guest.state(true,false);
            before=guest.frame();
            Object session=field(direct,"session"); Object viewer=waitViewer(direct);
            AgentRendezvous connection=(AgentRendezvous)field(viewer,"connection");
            Object peer=field(connection,"peer");
            assertTrue(connection.backgroundAllowed());
            shell("input keyevent KEYCODE_HOME");
            JSONObject paused=guest.surface(true);
            assertEquals(participant,paused.getString("participantId"));
            assertTrue("Grant retained while paused",paused.getBoolean("allowed"));
            assertFalse(paused.getBoolean("browserControlAvailable"));
            for (int i=0;i<50 && field(session,"ui")!=null;i++) SystemClock.sleep(100);
            assertNull("Roster has no activity UI",field(session,"ui")); assertNull(field(connection,"attachedActivity"));
            assertNull(field(peer,"activity")); assertNull(field(peer,"browser")); assertNull(field(direct,"frameTarget"));
            assertTrue("Assistant stays connected",assistant.backgroundAllowed());
            long previousPointer=(Long)field(viewer,"lastPointer");
            guest.send(pointer(before,"tap",center));
            guest.assertNoFrames(2500);
            assertEquals(previousPointer,((Long)field(viewer,"lastPointer")).longValue());
            shell("am start -f 0x10020000 -n "+pkg+"/chat.dclaze.tether.browser.MainActivity");
            JSONObject resumed=guest.surface(false);
            assertEquals(participant,resumed.getString("participantId")); assertTrue(resumed.getBoolean("allowed"));
            JSONObject fresh=guest.frame(); assertTrue(fresh.getLong("sequence")>before.getLong("sequence")); assertYellow(fresh,center);
            assertEquals("No background input", "0",js(browser,"window.taps||0"));
            long deadline=SystemClock.elapsedRealtime()+10_000;
            while ("0".equals(js(browser,"window.taps||0")) && SystemClock.elapsedRealtime()<deadline) { guest.send(pointer(guest.frame(),"tap",center)); SystemClock.sleep(700); }
            assertEquals("Same viewer can control fresh frame after return","1",js(browser,"window.taps||0"));
            android.app.PendingIntent stop=null;
            for (android.service.notification.StatusBarNotification notification : context.getSystemService(android.app.NotificationManager.class).getActiveNotifications()) {
                if (notification.getId()!=43 || notification.getNotification().actions==null) continue;
                for (android.app.Notification.Action action : notification.getNotification().actions) if ("Stop viewers".contentEquals(action.title)) stop=action.actionIntent;
            }
            assertNotNull("Foreground viewer notification has Stop", stop); stop.send();
            deadline=SystemClock.elapsedRealtime()+10_000;
            while (ViewerSessionService.currentSession()!=null && SystemClock.elapsedRealtime()<deadline) SystemClock.sleep(100);
            assertNull(ViewerSessionService.currentSession());
            assertTrue(((java.util.Map<?,?>)field(direct,"viewers")).isEmpty());
            assertEquals("closed",guest.raw("closed",10_000));
            assertNull("Transport destroyed",field(peer,"transport"));
            agent.send(new JSONObject().put("type","jolt_message").put("id","retained-agent").put("text","Assistant still connected"));
            assertTrue(agent.packet("result").getBoolean("allowed"));
        } finally {
            for (Guest guest:guests) guest.close();
            getInstrumentation().runOnMainSync(() -> {
                context.stopService(new android.content.Intent(context,ViewerSessionService.class));
                context.stopService(new android.content.Intent(context,AgentSessionService.class));
            });
            HttpsURLConnection.setDefaultSSLSocketFactory(previous);
        }
    }

    public void testNotificationDenialKeepsForegroundOnly() throws Exception {
        if (!BuildConfig.SHARE_RELAY_FIXTURE || BuildConfig.AGENT_SIGNALING_ORIGIN.isEmpty() || android.os.Build.VERSION.SDK_INT<33) return;
        SSLSocketFactory previous=HttpsURLConnection.getDefaultSSLSocketFactory();
        Context context=getInstrumentation().getTargetContext(); String pkg=context.getPackageName();
        try {
            if (LOCAL.equals(BuildConfig.AGENT_SIGNALING_ORIGIN)) trustFixture();
            assertEquals("Run from cleared fixture",android.content.pm.PackageManager.PERMISSION_DENIED,context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS));
            context.getSharedPreferences(MainActivity.class.getName(),Context.MODE_PRIVATE).edit().putBoolean("joltPromptShown",true)
                .putLong("tetherUpdateLastCheck",System.currentTimeMillis()).commit();
            activity=getActivity(); browser=(WebView)field(activity,"web"); Object direct=field(activity,"directViewer");
            clickButton("Share"); clickDialog("Pause instead of disconnecting when I switch apps"); clickDialog("Invite viewer"); clickDialog("Don’t allow");
            Guest guest=join(copyInvitation("Copy viewer link"),"tether-viewer","Allow view-only");
            guest.send(new JSONObject().put("type","viewer_hello").put("name","Denied guest")); guest.state(false,false); guest.frame();
            assertNull("Notification denial does not start retention",ViewerSessionService.currentSession());
            shell("input keyevent KEYCODE_HOME");
            long deadline=SystemClock.elapsedRealtime()+8_000;
            while (!((java.util.Map<?,?>)field(direct,"viewers")).isEmpty() && SystemClock.elapsedRealtime()<deadline) SystemClock.sleep(100);
            assertTrue("Foreground-only guest disconnected",((java.util.Map<?,?>)field(direct,"viewers")).isEmpty());
            assertNull(ViewerSessionService.currentSession());
            shell("am start -f 0x10020000 -n "+pkg+"/chat.dclaze.tether.browser.MainActivity");
        } finally {
            for (Guest guest:guests) guest.close();
            HttpsURLConnection.setDefaultSSLSocketFactory(previous);
        }
    }

    private void clickPermission(String label) throws Exception {
        for(int i=0;i<300;i++) {
            AccessibilityNodeInfo root=getInstrumentation().getUiAutomation().getRootInActiveWindow();
            if(root!=null) for(AccessibilityNodeInfo node:root.findAccessibilityNodeInfosByText(label)) {
                if(node.getText()!=null && label.contentEquals(node.getText()) && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return;
            }
            SystemClock.sleep(100);
        }
        throw new AssertionError("Couldn't select permission "+label);
    }

    private void shell(String command) throws Exception {
        try (InputStream result=new android.os.ParcelFileDescriptor.AutoCloseInputStream(getInstrumentation().getUiAutomation().executeShellCommand(command))) { result.readAllBytes(); }
    }

    public void testExternalViewerInterop() throws Exception {
        if (!BuildConfig.SHARE_RELAY_FIXTURE || BuildConfig.AGENT_SIGNALING_ORIGIN.isEmpty()) return;
        SSLSocketFactory previous = HttpsURLConnection.getDefaultSSLSocketFactory();
        Context context=getInstrumentation().getTargetContext();
        java.io.File directory=context.getFilesDir();
        java.io.File inviteFile=new java.io.File(directory,"direct-viewer-invite.json"), stageFile=new java.io.File(directory,"direct-viewer-stage.json"), linkFile=new java.io.File(directory,"direct-viewer-link.txt");
        inviteFile.delete(); stageFile.delete(); linkFile.delete();
        try {
            if (LOCAL.equals(BuildConfig.AGENT_SIGNALING_ORIGIN)) trustFixture();
            context.getSharedPreferences(MainActivity.class.getName(),Context.MODE_PRIVATE).edit().remove("agentAskEachTime").putBoolean("joltPromptShown",true).putLong("tetherUpdateLastCheck",System.currentTimeMillis()).commit();
            activity=getActivity(); browser=(WebView)field(activity,"web"); Object direct=field(activity,"directViewer");
            clickButton("+ Add agent"); Guest agent=join(copyInvitation("Copy invitation"),"tether-proof","Ask each time");
            getInstrumentation().runOnMainSync(()->browser.loadDataWithBaseURL("https://fixture.invalid/","<!doctype html><meta name='viewport' content='width=device-width,initial-scale=1'><style>html,body,button{background:#ffed00;width:100%;height:100%;margin:0;border:0}</style><button onclick='window.taps=(window.taps||0)+1'>Guest fixture</button>","text/html","UTF-8",null));
            waitForText(browser,"Guest fixture"); double[] center=normalized(browser,.5,.4,direct);
            clickButton("Share"); clickDialog("Invite viewer"); JSONObject invitation=copyInvitation("Copy viewer link");
            atomic(inviteFile,invitation);
            ClipboardManager clipboard=(ClipboardManager)activity.getSystemService(Context.CLIPBOARD_SERVICE);
            String copiedLink=clipboard.getPrimaryClip().getItemAt(0).getText().toString();
            atomicText(linkFile,copiedLink);
            stage(stageFile,"invite",center); clickDialog("Allow view-only");
            Object viewer=waitViewer(direct); stage(stageFile,"view-only",center); waitPointer(viewer,0); SystemClock.sleep(500);
            assertEquals("View-only interop guest cannot activate", "0",js(browser,"window.taps||0"));
            stage(stageFile,"request-control",center); waitFlag(viewer,"requested",true); openViewerAvatar(direct); clickDialog("Allow control"); waitFlag(viewer,"allowed",true);
            stage(stageFile,"granted",center); waitValue(browser,"window.taps||0","1");
            openViewerAvatar(direct); clickDialog("Revoke control"); waitFlag(viewer,"allowed",false);
            long previousPointer=(Long)field(viewer,"lastPointer"); stage(stageFile,"revoked",center); waitPointer(viewer,previousPointer); SystemClock.sleep(500);
            assertEquals("Revoked interop guest cannot activate", "1",js(browser,"window.taps||0"));
            agent.send(new JSONObject().put("type","present_decision").put("id","decision").put("title","Choose fixture").put("options",new org.json.JSONArray().put("Option A").put("Option B")));
            assertTrue(agent.packet("result").getBoolean("allowed")); Object renderer=null;
            for(int i=0;i<100&&renderer==null;i++){renderer=field(activity,"interactiveRenderer");if(renderer==null)SystemClock.sleep(100);}assertNotNull(renderer);
            TetherOpenUI rendered=(TetherOpenUI)renderer; AtomicReference<WebView> renderedWeb=new AtomicReference<>();getInstrumentation().runOnMainSync(()->renderedWeb.set((WebView)rendered.getView()));
            WebView card=renderedWeb.get();waitForText(card,"Choose fixture");JSONObject bounds=new JSONObject(js(card,"(()=>{const b=[...document.querySelectorAll('button')].find(e=>e.innerText==='Option B');const r=b.getBoundingClientRect();return {x:(r.x+r.width/2)/innerWidth,y:(r.y+r.height/2)/innerHeight}})()"));
            double[] choice=normalized(card,bounds.getDouble("x"),bounds.getDouble("y"),direct);
            previousPointer=(Long)field(viewer,"lastPointer");stage(stageFile,"decision-view",choice);waitPointer(viewer,previousPointer);SystemClock.sleep(500);assertNotNull(field(activity,"interactiveRenderer"));
            stage(stageFile,"decision-request",choice);waitFlag(viewer,"requested",true);openViewerAvatar(direct);clickDialog("Allow control");waitFlag(viewer,"allowed",true);
            stage(stageFile,"decision-granted",choice);JSONObject selected=agent.packet("viewer_choice",60_000);
            assertEquals("guest",selected.getString("source"));assertTrue(selected.getBoolean("nameSelfReported"));assertEquals(field(viewer,"id"),selected.getString("participantId"));assertEquals(field(viewer,"name"),selected.getString("name"));assertEquals("Option B",selected.getString("option"));
            stage(stageFile,"decision-returned",choice);long limit=SystemClock.elapsedRealtime()+45_000;while(SystemClock.elapsedRealtime()<limit&&!((java.util.Map<?,?>)field(direct,"viewers")).isEmpty())SystemClock.sleep(100);
            assertTrue("External viewer left",((java.util.Map<?,?>)field(direct,"viewers")).isEmpty());
            agent.send(new JSONObject().put("type","jolt_message").put("id","agent-alive").put("text","Agent remains connected"));assertTrue(agent.packet("result").getBoolean("allowed"));stage(stageFile,"complete",choice);
            SystemClock.sleep(2500);
        } catch (Exception | AssertionError failure) { try { stage(stageFile,"failed",new double[]{0,0}); } catch(Exception ignored){} throw failure; }
        finally {for(Guest guest:guests)guest.close();HttpsURLConnection.setDefaultSSLSocketFactory(previous);inviteFile.delete();linkFile.delete();}
    }
    private static void atomic(java.io.File file,JSONObject content)throws Exception{atomicText(file,content.toString());}
    private static void atomicText(java.io.File file,String content)throws Exception{java.io.File pending=new java.io.File(file.getParentFile(),file.getName()+".tmp");try(java.io.FileOutputStream out=new java.io.FileOutputStream(pending)){out.write(content.getBytes(java.nio.charset.StandardCharsets.UTF_8));}assertTrue(pending.renameTo(file));}
    private static void stage(java.io.File file,String name,double[] xy)throws Exception{atomic(file,new JSONObject().put("stage",name).put("x",xy[0]).put("y",xy[1]));}
    private Object waitViewer(Object direct)throws Exception{for(int i=0;i<600;i++){java.util.Map<?,?> viewers=(java.util.Map<?,?>)field(direct,"viewers");if(!viewers.isEmpty()){Object viewer=viewers.values().iterator().next();if(Boolean.TRUE.equals(field(viewer,"ready")))return viewer;}SystemClock.sleep(100);}throw new AssertionError("External viewer did not join");}
    private static void waitFlag(Object viewer,String key,boolean expected)throws Exception{for(int i=0;i<600;i++){if(Boolean.valueOf(expected).equals(field(viewer,key)))return;SystemClock.sleep(100);}throw new AssertionError("Missing viewer flag "+key);}
    private static void waitPointer(Object viewer,long previous)throws Exception{for(int i=0;i<600;i++){if((Long)field(viewer,"lastPointer")>previous)return;SystemClock.sleep(100);}throw new AssertionError("External guest did not point");}
    private void waitValue(WebView web,String expression,String expected)throws Exception{for(int i=0;i<600;i++){if(expected.equals(js(web,expression)))return;SystemClock.sleep(100);}throw new AssertionError("Expected guest action result "+expected);}
    private void openViewerAvatar(Object direct)throws Exception{LinearLayout avatars=(LinearLayout)field(direct,"avatars");getInstrumentation().runOnMainSync(()->{assertEquals(1,avatars.getChildCount());avatars.getChildAt(0).performClick();});}

    public void testViewerLinkCancelExpiryAndPendingBackground() throws Exception {
        if (!BuildConfig.SHARE_RELAY_FIXTURE || BuildConfig.AGENT_SIGNALING_ORIGIN.isEmpty()) return;
        SSLSocketFactory previous=HttpsURLConnection.getDefaultSSLSocketFactory();
        try {
            if(LOCAL.equals(BuildConfig.AGENT_SIGNALING_ORIGIN))trustFixture();
            Context context=getInstrumentation().getTargetContext();context.getSharedPreferences(MainActivity.class.getName(),Context.MODE_PRIVATE).edit().putBoolean("joltPromptShown",true).putLong("tetherUpdateLastCheck",System.currentTimeMillis()).commit();
            activity=getActivity();browser=(WebView)field(activity,"web");Object direct=field(activity,"directViewer");
            clickButton("Share");clickDialog("Invite viewer");JSONObject first=copyInvitation("Copy viewer link");
            Object pending=field(field(direct,"session"),"pending");AgentRendezvous firstConnection=(AgentRendezvous)field(pending,"connection");String host=(String)field(firstConnection,"hostToken");
            java.lang.reflect.Field expiresField=AgentRendezvous.class.getDeclaredField("expires");expiresField.setAccessible(true);
            getInstrumentation().runOnMainSync(()->{try{long expires=expiresField.getLong(firstConnection);expiresField.setLong(firstConnection,System.currentTimeMillis()-1);assertNull("Expired private link cannot be copied",firstConnection.viewerLink());assertFalse(firstConnection.copyInvite());expiresField.setLong(firstConnection,expires);}catch(ReflectiveOperationException failure){throw new AssertionError(failure);}});
            clickButton("Inviting…");clickDialog("Cancel invitation");
            long deadline=SystemClock.elapsedRealtime()+15_000;int status=0;while(SystemClock.elapsedRealtime()<deadline){status=httpStatus(first.getString("origin"),"GET","/v1/rooms/"+first.getString("id")+"/state",host,null);if(status==404)break;SystemClock.sleep(500);}assertEquals("Cancellation removed room",404,status);
            assertEquals("Canceled link cannot join",404,httpStatus(first.getString("origin"),"POST","/v1/rooms/"+first.getString("id")+"/join",first.getString("inviteToken"),new JSONObject()));
            // Model the actual owner leaving Tether to send the copied HTTPS link, the guest
            // joining while the owner is away, and the owner returning for explicit approval.
            clickButton("Share");clickDialog("Invite viewer");JSONObject second=copyInvitation("Copy viewer link");
            Object pendingSecond=field(field(direct,"session"),"pending");AgentRendezvous secondConnection=(AgentRendezvous)field(pendingSecond,"connection");
            getInstrumentation().getUiAutomation().executeShellCommand("input keyevent KEYCODE_HOME").close();
            deadline=SystemClock.elapsedRealtime()+8000;while(activity.hasWindowFocus()&&SystemClock.elapsedRealtime()<deadline)SystemClock.sleep(100);assertFalse("Owner left Tether",activity.hasWindowFocus());
            String token=request(second.getString("origin"),"POST","/v1/rooms/"+second.getString("id")+"/join",second.getString("inviteToken"),new JSONObject()).getString("peerToken");
            deadline=SystemClock.elapsedRealtime()+20_000;while(!Boolean.TRUE.equals(field(secondConnection,"pendingPeer"))&&SystemClock.elapsedRealtime()<deadline)SystemClock.sleep(200);
            assertTrue("Guest claim retained while owner is away",Boolean.TRUE.equals(field(secondConnection,"pendingPeer")));assertFalse("No automatic approval while away",Boolean.TRUE.equals(field(secondConnection,"approved")));
            getInstrumentation().getUiAutomation().executeShellCommand("am start -f 0x10020000 -n "+context.getPackageName()+"/chat.dclaze.tether.browser.MainActivity").close();
            clickDialog("Allow view-only");Guest viewer=completeJoin(second,token,"tether-viewer");viewer.send(new JSONObject().put("type","viewer_hello").put("name","Returning fixture"));
            assertFalse(viewer.state(false,false).getBoolean("allowed")); assertNotNull(viewer.frame().getString("image"));
            viewer.send(new JSONObject().put("type","leave"));
        } finally {for(Guest guest:guests)guest.close();HttpsURLConnection.setDefaultSSLSocketFactory(previous);}
    }
    private static int httpStatus(String base,String method,String path,String token,JSONObject body)throws Exception{HttpURLConnection c=(HttpURLConnection)new URL(base+path).openConnection();c.setRequestMethod(method);c.setConnectTimeout(8000);c.setReadTimeout(8000);if(token!=null)c.setRequestProperty("Authorization","Bearer "+token);try{if(body!=null){c.setDoOutput(true);c.setRequestProperty("Content-Type","application/json");try(java.io.OutputStream output=c.getOutputStream()){output.write(body.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));}}return c.getResponseCode();}finally{c.disconnect();}}

    private JSONObject copyInvitation(String button) throws Exception {
        ClipboardManager clipboard=(ClipboardManager)activity.getSystemService(Context.CLIPBOARD_SERVICE);
        getInstrumentation().runOnMainSync(clipboard::clearPrimaryClip); clickDialog(button);
        for(int i=0;i<80&&!clipboard.hasPrimaryClip();i++) SystemClock.sleep(100);
        assertTrue("Private invitation copied",clipboard.hasPrimaryClip());
        String copied=clipboard.getPrimaryClip().getItemAt(0).getText().toString();
        assertTrue(clipboard.getPrimaryClipDescription().getExtras().getBoolean(android.content.ClipDescription.EXTRA_IS_SENSITIVE));
        if (copied.startsWith("https://")) {
            java.net.URI link=java.net.URI.create(copied); assertNull(link.getQuery()); assertTrue(link.getPath().endsWith("/viewer"));
            String fragment=link.getRawFragment(); assertNotNull(fragment); assertTrue(fragment.startsWith("invite="));
            JSONObject invitation=new JSONObject(new String(Base64.decode(fragment.substring("invite=".length()),Base64.URL_SAFE|Base64.NO_WRAP|Base64.NO_PADDING),java.nio.charset.StandardCharsets.UTF_8));
            assertEquals("viewer",invitation.getString("role")); assertEquals(invitation.getString("origin")+"/viewer",copied.substring(0,copied.indexOf('#'))); return invitation;
        }
        return new JSONObject(copied);
    }
    private Guest join(JSONObject invite,String label,String approval) throws Exception {
        String base=invite.getString("origin"), id=invite.getString("id"), key=invite.getString("key"); long expires=invite.getLong("expiresAt");
        String token=request(base,"POST","/v1/rooms/"+id+"/join",invite.getString("inviteToken"),new JSONObject()).getString("peerToken");
        clickDialog(approval); if ("Ask each time".equals(approval)) clickDialog("Connect");
        return completeJoin(invite,token,label);
    }
    private Guest completeJoin(JSONObject invite,String token,String label)throws Exception{
        String base=invite.getString("origin"), id=invite.getString("id"), key=invite.getString("key"); long expires=invite.getLong("expiresAt");
        JSONObject signal=null; long deadline=SystemClock.elapsedRealtime()+40_000;
        while(signal==null&&SystemClock.elapsedRealtime()<deadline){ JSONObject state=request(base,"GET","/v1/rooms/"+id+"/state?after=0",token,null); if(state.getJSONArray("messages").length()>0)signal=state.getJSONArray("messages").getJSONObject(0); else SystemClock.sleep(3500); }
        assertNotNull("Host offer must be delivered",signal);
        String offer=AgentSignalCrypto.open(key,id,expires,"offer",signal.getString("iv"),signal.getString("ciphertext"));
        Guest guest=new Guest(); guests.add(guest);
        guest.setup(offer,label);
        String answer=guest.raw("{",20_000);
        AgentSignalCrypto.Sealed sealed=AgentSignalCrypto.seal(key,id,expires,"answer",answer);
        request(base,"POST","/v1/rooms/"+id+"/messages",token,new JSONObject().put("type","answer").put("iv",sealed.iv).put("ciphertext",sealed.ciphertext));
        assertEquals("open",guest.raw("open",20_000)); return guest;
    }
    private final class Guest {
        final BlockingQueue<String> queue=new LinkedBlockingQueue<>(); WebView web;
        void setup(String offer,String label) throws Exception {
            getInstrumentation().runOnMainSync(()->{ web=new WebView(activity); web.getSettings().setJavaScriptEnabled(true); web.addJavascriptInterface(new Object(){@JavascriptInterface public void message(String value){queue.add(value);}},"fixtureNative"); web.setAlpha(0f); activity.addContentView(web,new FrameLayout.LayoutParams(1,1)); web.loadDataWithBaseURL("https://fixture.invalid/","<html>guest</html>","text/html","UTF-8",null); }); SystemClock.sleep(1000);
            String script="(async()=>{const o="+offer+";const p=new RTCPeerConnection({iceServers:[]});window.fixturePeer=p;p.ondatachannel=e=>{if(e.channel.label!=="+JSONObject.quote(label)+"){fixtureNative.message('wrong-label');return;}window.fixtureChannel=e.channel;e.channel.onopen=()=>fixtureNative.message('open');e.channel.onclose=()=>fixtureNative.message('closed');e.channel.onmessage=m=>fixtureNative.message(m.data)};await p.setRemoteDescription({type:'offer',sdp:o.sdp});await p.setLocalDescription(await p.createAnswer());if(p.iceGatheringState!=='complete')await new Promise(r=>p.addEventListener('icegatheringstatechange',()=>{if(p.iceGatheringState==='complete')r()}));fixtureNative.message(JSON.stringify({version:1,type:'answer',session:o.session,expires:o.expires,sdp:p.localDescription.sdp}))})().catch(()=>fixtureNative.message('error'))";
            getInstrumentation().runOnMainSync(()->web.evaluateJavascript(script,null));
        }
        void send(JSONObject packet){getInstrumentation().runOnMainSync(()->web.evaluateJavascript("window.fixtureChannel.send("+JSONObject.quote(packet.toString())+")",null));}
        String raw(String prefix,long timeout)throws Exception{long deadline=SystemClock.elapsedRealtime()+timeout;while(SystemClock.elapsedRealtime()<deadline){String v=queue.poll(250,TimeUnit.MILLISECONDS);if(v!=null&&v.startsWith(prefix))return v;if("error".equals(v)||"wrong-label".equals(v))throw new AssertionError(v);}throw new AssertionError("Missing guest packet: "+prefix);}
        JSONObject packet(String type)throws Exception{return packet(type,15_000);}
        JSONObject packet(String type,long timeout)throws Exception{long deadline=SystemClock.elapsedRealtime()+timeout;while(SystemClock.elapsedRealtime()<deadline){String v=queue.poll(250,TimeUnit.MILLISECONDS);if(v!=null&&v.startsWith("{")){JSONObject p=new JSONObject(v);if(type.equals(p.optString("type")))return p;}}throw new AssertionError("Missing guest packet type: "+type);}
        JSONObject state(boolean allowed,boolean requested)throws Exception{long deadline=SystemClock.elapsedRealtime()+15_000;while(SystemClock.elapsedRealtime()<deadline){JSONObject p=packet("viewer_state");if(p.getBoolean("allowed")==allowed&&p.getBoolean("requested")==requested)return p;}throw new AssertionError("Viewer state not reached");}
        JSONObject surface(boolean paused)throws Exception {
            long deadline=SystemClock.elapsedRealtime()+15_000;
            while(SystemClock.elapsedRealtime()<deadline) { JSONObject p=packet("viewer_state"); if(p.getBoolean("paused")==paused)return p; }
            throw new AssertionError("Viewer pause state not reached");
        }
        void assertNoFrames(long duration)throws Exception {
            long deadline=SystemClock.elapsedRealtime()+duration;
            while(SystemClock.elapsedRealtime()<deadline) {
                String value=queue.poll(250,TimeUnit.MILLISECONDS);
                if(value!=null&&value.startsWith("{"))assertFalse("No frame while backgrounded","frame".equals(new JSONObject(value).optString("type")));
            }
        }
        JSONObject frame()throws Exception{JSONObject frame=packet("frame");String v;while((v=queue.poll())!=null){if(v.startsWith("{")){JSONObject p=new JSONObject(v);if("frame".equals(p.optString("type")))frame=p;}}return frame;}
        void close(){if(web!=null)getInstrumentation().runOnMainSync(()->{if(web.getParent() instanceof ViewGroup)((ViewGroup)web.getParent()).removeView(web);web.destroy();});}
    }
    private JSONObject pointer(JSONObject frame,String action,double[] xy)throws Exception{return new JSONObject().put("type","pointer").put("action",action).put("x",xy[0]).put("y",xy[1]).put("frameSequence",frame.getLong("sequence"));}
    private double[] normalized(View target,double x,double y,Object direct)throws Exception{View canvas=(View)field(direct,"canvas");double[] xy=new double[2];getInstrumentation().runOnMainSync(()->{int[] a=new int[2],b=new int[2];target.getLocationInWindow(a);canvas.getLocationInWindow(b);xy[0]=(a[0]-b[0]+target.getWidth()*x)/canvas.getWidth();xy[1]=(a[1]-b[1]+target.getHeight()*y)/canvas.getHeight();});return xy;}
    private void assertYellow(JSONObject packet,double[] xy)throws Exception{String uri=packet.getString("image");byte[] bytes=Base64.decode(uri.substring(uri.indexOf(',')+1),Base64.DEFAULT); assertTrue(bytes.length<=40000);Bitmap bitmap=BitmapFactory.decodeByteArray(bytes,0,bytes.length);assertNotNull(bitmap);int pixel=bitmap.getPixel((int)(xy[0]*bitmap.getWidth()),(int)(xy[1]*bitmap.getHeight()));assertTrue("Visible yellow browser must be mirrored",Color.red(pixel)>170&&Color.green(pixel)>150&&Color.blue(pixel)<120);bitmap.recycle();}
    private void waitForText(WebView view,String text)throws Exception{for(int i=0;i<80&&!js(view,"document.body?.innerText").contains(text);i++)SystemClock.sleep(100);assertTrue(js(view,"document.body?.innerText").contains(text));}
    private String js(WebView view,String script)throws Exception{AtomicReference<String> result=new AtomicReference<>();CountDownLatch done=new CountDownLatch(1);getInstrumentation().runOnMainSync(()->view.evaluateJavascript(script,v->{result.set(v);done.countDown();}));assertTrue(done.await(3,TimeUnit.SECONDS));return result.get();}
    private void clickButton(String text)throws Exception{getInstrumentation().runOnMainSync(()->{Button b=findButton(activity.getWindow().getDecorView(),text);assertNotNull(text,b);assertTrue(b.performClick());});}
    private static Button findButton(View view,String text){if(view instanceof Button&&(text.equalsIgnoreCase(((Button)view).getText().toString())||text.contentEquals(view.getContentDescription()==null?"":view.getContentDescription())))return(Button)view;if(view instanceof ViewGroup){ViewGroup group=(ViewGroup)view;for(int i=0;i<group.getChildCount();i++){Button found=findButton(group.getChildAt(i),text);if(found!=null)return found;}}return null;}
    private void clickDialog(String text)throws Exception{for(int i=0;i<1000;i++){AccessibilityNodeInfo root=getInstrumentation().getUiAutomation().getRootInActiveWindow();if(root!=null)for(AccessibilityNodeInfo node:root.findAccessibilityNodeInfosByText(text)){if(node.getText()!=null&&text.equalsIgnoreCase(node.getText().toString())){Rect bounds=new Rect();node.getBoundsInScreen(bounds);if(!bounds.isEmpty()){long t=SystemClock.uptimeMillis();MotionEvent d=MotionEvent.obtain(t,t,MotionEvent.ACTION_DOWN,bounds.centerX(),bounds.centerY(),0),u=MotionEvent.obtain(t,t+35,MotionEvent.ACTION_UP,bounds.centerX(),bounds.centerY(),0);d.setSource(android.view.InputDevice.SOURCE_TOUCHSCREEN);u.setSource(android.view.InputDevice.SOURCE_TOUCHSCREEN);getInstrumentation().getUiAutomation().injectInputEvent(d,true);SystemClock.sleep(35);getInstrumentation().getUiAutomation().injectInputEvent(u,true);d.recycle();u.recycle();return;}}}SystemClock.sleep(100);}throw new AssertionError("Couldn't click "+text);}
    private static Object field(Object instance,String name)throws Exception{java.lang.reflect.Field field=instance.getClass().getDeclaredField(name);field.setAccessible(true);return field.get(instance);}
    private static JSONObject request(String base,String method,String path,String token,JSONObject body)throws Exception{HttpURLConnection c=(HttpURLConnection)new URL(base+path).openConnection();c.setRequestMethod(method);c.setConnectTimeout(8000);c.setReadTimeout(8000);if(token!=null)c.setRequestProperty("Authorization","Bearer "+token);try{if(body!=null){c.setDoOutput(true);c.setRequestProperty("Content-Type","application/json");try(java.io.OutputStream output=c.getOutputStream()){output.write(body.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));}}try(InputStream input=c.getInputStream()){return new JSONObject(new String(input.readAllBytes(),java.nio.charset.StandardCharsets.UTF_8));}}finally{c.disconnect();}}
    private void trustFixture()throws Exception{KeyStore keys=KeyStore.getInstance(KeyStore.getDefaultType());keys.load(null,null);try(InputStream input=getInstrumentation().getContext().getAssets().open("tether_fixture_ca.pem")){keys.setCertificateEntry("fixture",CertificateFactory.getInstance("X.509").generateCertificate(input));}TrustManagerFactory managers=TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());managers.init(keys);SSLContext ssl=SSLContext.getInstance("TLS");ssl.init(null,managers.getTrustManagers(),null);HttpsURLConnection.setDefaultSSLSocketFactory(ssl.getSocketFactory());}
}
