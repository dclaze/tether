package chat.dclaze.tether.browser;

import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Base64;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.PixelCopy;
import android.view.View;
import android.webkit.WebView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;

/** Independent WebRTC viewers with opt-in paused background retention. No guest message enters the agent command handler. */
final class DirectViewerHost {
    private static final int MAX_VIEWERS = 3;
    private static final int MAX_JPEG = 40_000;
    private static final String[] COLORS = {"#7C3AED", "#147D92", "#B45309"};
    private final Activity activity;
    private final View canvas;
    private final WebView browser;
    private final Supplier<WebView> visibleControl;
    private final Supplier<java.util.Set<String>> decisionOptions;
    private final ChoiceListener choiceListener;
    interface ChoiceListener { boolean choose(String participantId, String name, String option); }
    private final ShareAction share;
    private final LinearLayout avatars;
    private final SharedBrowsing.PointerOverlay overlay;
    private final SharedBrowsing legacy;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService encoding = Executors.newSingleThreadExecutor();
    private final Session session;
    private final Map<String, Viewer> viewers;
    private final Runnable tick = this::capture;
    private Boolean permissionResult;
    private boolean foreground, closed, capturing, paused = true, controlAvailable;
    private WebView announcedTarget;
    private boolean announcedDecision;
    private long pageEpoch, frameEpoch = -1;
    private Bitmap browserFrame;
    private Rect frameCanvas, frameBrowser;
    private String frameUrl;
    private WebView frameTarget;

    DirectViewerHost(Activity activity, View canvas, WebView browser, Supplier<WebView> visibleControl, Supplier<java.util.Set<String>> decisionOptions, ChoiceListener choiceListener,
                     ShareAction share, LinearLayout avatars, SharedBrowsing.PointerOverlay overlay, SharedBrowsing legacy) {
        this.activity = activity; this.canvas = canvas; this.browser = browser; this.visibleControl = visibleControl; this.decisionOptions = decisionOptions; this.choiceListener = choiceListener;
        Session existing = ViewerSessionService.currentSession();
        session = existing == null ? new Session() : existing; viewers = session.viewers;
        this.share = share; this.avatars = avatars; this.overlay = overlay; this.legacy = legacy;
        share.setOnClickListener(v -> menu());
        browser.setOnTouchListener((v, event) -> { if (event.getActionMasked() == MotionEvent.ACTION_DOWN) { legacy.pageChanged(); pageChanged(); } return false; });
        browser.setOnScrollChangeListener((v, x, y, oldX, oldY) -> { legacy.pageChanged(); pageChanged(); });
    }

    static final class Session {
        final Map<String, Viewer> viewers = new LinkedHashMap<>();
        final Handler main = new Handler(Looper.getMainLooper());
        Viewer pending;
        DirectViewerHost ui;
        boolean retained;
        long sequence;

        boolean isPaused() { return ui == null || !ui.foreground || ui.paused; }
        void attach(DirectViewerHost host) {
            ui = host;
            if (retained && !ViewerSessionService.notificationsAllowed(host.activity)) stopAll();
            for (Viewer v : new ArrayList<>(viewers.values())) {
                v.connection.setViewerRetention(retained);
                v.connection.attachViewerUi(host.activity, host.browser);
            }
            host.updateAvatars(); host.broadcastState(); host.scheduleCapture();
            ViewerSessionService.refresh(this);
        }
        void detach(DirectViewerHost host) {
            if (ui != host) return;
            for (Viewer v : viewers.values()) { v.pointer = null; v.sentFrame = -1; }
            host.broadcastState();
            ui = null;
            for (Viewer v : new ArrayList<>(viewers.values())) {
                if (!retained && v.connected) remove(v);
                else v.connection.detachViewerUi(host.activity);
            }
            ViewerSessionService.refresh(this);
        }
        void remove(Viewer viewer) {
            if (viewers.remove(viewer.id) == null) return;
            if (pending == viewer) pending = null;
            viewer.allowed = false; viewer.ready = false;
            viewer.connection.close();
            if (ui != null) {
                ui.updateAvatars(); ui.broadcastState();
                if (ui.readyCount() == 0) { ui.main.removeCallbacks(ui.tick); ui.pageChanged(); }
            } else broadcastPaused();
            if (viewers.isEmpty()) {
                retained = false;
                ViewerSessionService.release(this);
            }
        }
        void stopAll() {
            for (Viewer viewer : new ArrayList<>(viewers.values())) remove(viewer);
            retained = false;
            ViewerSessionService.release(this);
        }
        JSONArray participants() {
            JSONArray people = new JSONArray();
            for (Viewer viewer : viewers.values()) if (viewer.ready) {
                try { people.put(new JSONObject().put("id",viewer.id).put("name",viewer.name).put("color",viewer.color)
                    .put("allowed",viewer.allowed).put("requested",viewer.requested).put("pointer",viewer.pointer == null ? JSONObject.NULL : viewer.pointer)); }
                catch (Exception ignored) { }
            }
            return people;
        }
        void broadcastPaused() {
            JSONArray people = participants();
            for (Viewer v : viewers.values()) if (v.ready) sendState(v, people, true, false, "none", false);
        }
        void sendState(Viewer v, JSONArray people, boolean paused, boolean control, String surface, boolean decision) {
            try { v.send(new JSONObject().put("type","viewer_state").put("participantId",v.id).put("allowed",v.allowed)
                .put("requested",v.requested).put("participants",people).put("paused",paused).put("browserControlAvailable",control)
                .put("controlSurface",surface).put("decisionChoiceAvailable",decision)); }
            catch (Exception ignored) { }
        }
        void receive(Viewer viewer, String raw) {
            if (ui != null && ui.foreground) ui.receive(viewer, raw);
            else {
                try { if ("leave".equals(new JSONObject(raw).optString("type"))) remove(viewer); }
                catch (Exception ignored) { }
            }
        }
    }

    private static final class Viewer implements AgentRendezvous.Listener {
        final Session session;
        final String id = randomId();
        final String color;
        final AgentRendezvous connection;
        String name = "Viewer";
        boolean connected, ready, allowed, requested;
        JSONObject pointer;
        long lastPointer, sentFrame = -1;
        Viewer(Session session, Activity activity, WebView browser, String color) {
            this.session = session; this.color = color;
            connection = AgentRendezvous.viewer(activity, browser, this);
            connection.setViewerRetention(session.retained);
        }
        @Override public void onState(String state) {
            if (!session.viewers.containsKey(id)) return;
            DirectViewerHost ui = session.ui;
            if (state.startsWith("connected:")) {
                connected = true; if (session.pending == this) session.pending = null;
                if (ui != null) { ui.updateAvatars(); ui.scheduleCapture(); }
                session.main.postDelayed(() -> { if (session.viewers.containsKey(id) && !ready) session.remove(this); }, 20_000);
            } else if ("stopped".equals(state) || "failed".equals(state)) {
                session.remove(this);
                if ("failed".equals(state) && ui != null && ui.foreground) ui.toast("Viewer connection unavailable");
            } else if (ui != null) ui.updateAvatars();
        }
        @Override public void onInviteReady() {
            DirectViewerHost ui = session.ui;
            if (ui != null && ui.foreground && session.pending == this) ui.inviteDialog(this);
        }
        @Override public boolean onOpenUi(String ignored) { return false; }
        @Override public void onViewerMessage(String packet) { session.receive(this, packet); }
        boolean send(JSONObject value) { return connected && connection.sendViewerPacket(value.toString()); }
    }

    private static String randomId() {
        byte[] bytes = new byte[16]; new SecureRandom().nextBytes(bytes);
        return Base64.encodeToString(bytes, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
    }

    private void menu() {
        if (session.pending != null) { inviteDialog(session.pending); return; }
        if (viewers.isEmpty()) {
            android.widget.CheckBox keep = new android.widget.CheckBox(activity);
            keep.setText("Pause instead of disconnecting when I switch apps");
            keep.setMinHeight(Math.round(48 * activity.getResources().getDisplayMetrics().density));
            int inset = Math.round(20 * activity.getResources().getDisplayMetrics().density);
            android.widget.FrameLayout option = new android.widget.FrameLayout(activity);
            option.setPadding(inset, 0, inset, 0);
            option.addView(keep);
            new AlertDialog.Builder(activity).setTitle("Share Tether")
                .setMessage("They can see Tether. Control requires your approval.")
                .setView(option)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Invite viewer", (dialog, which) -> {
                    if (keep.isChecked()) requestRetention(); else invite();
                }).show();
        } else {
            new AlertDialog.Builder(activity).setTitle("Live viewers")
                .setItems(new String[]{"Invite another viewer", "Manage viewers", "Stop sharing"}, (dialog, which) -> {
                    if (which == 0) invite(); else if (which == 1) main.post(this::viewerList); else stop();
                }).show();
        }
    }

    private void invite() {
        if (!foreground || closed || session.pending != null || viewers.size() >= MAX_VIEWERS) { toast("Up to three viewers can share at once"); return; }
        String color = COLORS[0];
        for (String choice : COLORS) if (viewers.values().stream().noneMatch(viewer -> viewer.color.equals(choice))) { color = choice; break; }
        Viewer viewer = new Viewer(session, activity, browser, color);
        viewers.put(viewer.id, viewer); session.pending = viewer;
        viewer.connection.onForeground();
        if (!viewer.connection.start(BuildConfig.AGENT_SIGNALING_ORIGIN, BuildConfig.AGENT_STUN_SERVER.isEmpty() ? null : BuildConfig.AGENT_STUN_SERVER)) { remove(viewer); toast("Viewer invitation unavailable"); }
        updateAvatars();
    }

    private void inviteDialog(Viewer viewer) {
        if (!foreground || session.pending != viewer || !viewers.containsKey(viewer.id)) return;
        String invitation = viewer.connection.viewerLink();
        if (invitation == null) { toast("Waiting for viewer invitation or approval"); return; }
        new AlertDialog.Builder(activity).setTitle("Viewer invitation")
            .setMessage("Send the link privately. Return here to admit them within 2 minutes.")
            .setNegativeButton("Cancel invitation", (dialog, which) -> remove(viewer))
            .setPositiveButton("Copy viewer link", (dialog, which) -> toast(viewer.connection.copyInvite() ? "Private viewer link copied" : "Invitation unavailable")).show();
    }

    private void requestRetention() {
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            activity.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            activity.requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS}, 491);
        } else notificationsResult(ViewerSessionService.notificationsAllowed(activity));
    }
    void notificationsResult(boolean approved) {
        if (!foreground) { permissionResult = approved; return; }
        if (approved && ViewerSessionService.acquire(activity, session)) session.retained = true;
        else toast("Viewer connection will end when Tether is away");
        invite();
    }
    void onForeground() {
        foreground = true;
        session.attach(this);
        if (permissionResult != null) {
            boolean approved = permissionResult; permissionResult = null;
            notificationsResult(approved);
        }
    }
    void onBackground() {
        foreground = false; main.removeCallbacks(tick); paused = true; controlAvailable = false; pageChanged();
        announcedTarget = null; announcedDecision = false;
        session.detach(this);
        updateAvatars();
    }
    void stop() {
        main.removeCallbacks(tick); session.stopAll(); pageChanged(); updateAvatars();
    }
    void close() {
        closed = true;
        if (foreground) onBackground();
        if (!session.retained) stop();
        encoding.shutdown();
    }
    void pageChanged() {
        pageEpoch++; frameEpoch = -1;
        if (browserFrame != null) { browserFrame.recycle(); browserFrame = null; }
        frameTarget = null; frameCanvas = frameBrowser = null; frameUrl = null;
    }
    private void remove(Viewer viewer) { session.remove(viewer); }
    private int readyCount() { int count = 0; for (Viewer viewer : viewers.values()) if (viewer.ready) count++; return count; }

    private void receive(Viewer viewer, String raw) {
        if (!foreground || !viewer.connected || !viewers.containsKey(viewer.id)) return;
        try {
            JSONObject packet = new JSONObject(raw);
            String type = packet.optString("type");
            if ("leave".equals(type)) { remove(viewer); return; }
            if (!viewer.ready) {
                if (!"viewer_hello".equals(type)) return;
                String name = packet.optString("name").trim();
                if (!validText(name, 48)) { remove(viewer); return; }
                viewer.name = name; viewer.ready = true;
                updateAvatars(); broadcastState(); scheduleCapture(); return;
            }
            if ("request_control".equals(type)) {
                if (!viewer.allowed && !viewer.requested) { viewer.requested = true; updateAvatars(); broadcastState(); }
                return;
            }
            if (!"pointer".equals(type)) return;
            String action = packet.optString("action");
            if (!action.equals("move") && !action.equals("tap") && !action.equals("scroll") && !action.equals("type") && !action.equals("key")) return;
            double x = packet.optDouble("x"), y = packet.optDouble("y");
            if (!SharedBrowsing.validPoint(x,y)) return;
            long time = SystemClock.uptimeMillis();
            if (time - viewer.lastPointer < 80) return;
            viewer.lastPointer = time;
            viewer.pointer = new JSONObject().put("x",x).put("y",y);
            if ("tap".equals(action)) overlay.ping(new JSONArray().put(new JSONObject().put("action","tap").put("x",x).put("y",y)));
            broadcastState();
            if (!"move".equals(action)) applyInput(viewer, packet);
        } catch (Exception invalid) { /* An invalid guest packet grants no authority. */ }
    }

    private void broadcastState() {
        JSONArray people = session.participants(); overlay.setPeople(people);
        for (Viewer viewer : viewers.values()) if (viewer.ready) {
            session.sendState(viewer, people, paused, controlAvailable,
                !controlAvailable ? "none" : visibleControl.get() == browser ? "browser" : "openui",
                controlAvailable && decisionOptions.get() != null);
        }
        ViewerSessionService.refresh(session);
    }
    private void updateAvatars() {
        avatars.removeAllViews(); avatars.setVisibility(readyCount() == 0 ? View.GONE : View.VISIBLE);
        for (Viewer viewer : viewers.values()) if (viewer.ready) {
            TextView avatar = new TextView(activity); avatar.setText(viewer.name.substring(0,1).toUpperCase(Locale.ROOT)); avatar.setGravity(Gravity.CENTER); avatar.setTextColor(Color.WHITE);
            avatar.setContentDescription(viewer.name + (viewer.requested ? ", requests control" : viewer.allowed ? ", control allowed" : ", view only"));
            GradientDrawable circle = new GradientDrawable(); circle.setShape(GradientDrawable.OVAL); circle.setColor(Color.parseColor(viewer.color)); if (viewer.requested) circle.setStroke(dp(3),Color.YELLOW);
            avatar.setBackground(circle); LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(dp(30),dp(30)); params.setMargins(dp(3),0,0,0); avatars.addView(avatar,params);
            avatar.setOnClickListener(v -> controlDialog(viewer));
        }
        share.setStatus(readyCount() > 0 ? "Viewers " + readyCount() : session.pending != null ? "Inviting…" : "Share");
    }
    private void viewerList() {
        ArrayList<Viewer> ready = new ArrayList<>(); for (Viewer viewer : viewers.values()) if (viewer.ready) ready.add(viewer);
        if (ready.isEmpty()) { toast("No viewers yet"); return; }
        String[] labels = ready.stream().map(v -> v.name + (v.requested ? " · requests control" : v.allowed ? " · control allowed" : " · view only")).toArray(String[]::new);
        new AlertDialog.Builder(activity).setTitle("Viewers").setItems(labels,(dialog,which) -> main.post(() -> controlDialog(ready.get(which)))).setNegativeButton("Close",null).show();
    }
    private void controlDialog(Viewer viewer) {
        if (!viewers.containsKey(viewer.id) || !viewer.ready) return;
        new AlertDialog.Builder(activity).setTitle(viewer.name)
            .setMessage(viewer.allowed ? "This guest can control visible browser and decision-card content. Revoke to return to view-only." : "Allow this guest to control the visible browser and choose options on decision cards? Guest choices are identified separately. Other displayed content can be scrolled. Native Tether and Jolt controls remain protected.")
            .setNegativeButton("Cancel",null).setNeutralButton("Remove viewer", (dialog,which) -> remove(viewer))
            .setPositiveButton(viewer.allowed ? "Revoke control" : "Allow control", (dialog,which) -> {
                if (viewers.containsKey(viewer.id)) { viewer.allowed = !viewer.allowed; viewer.requested = false; updateAvatars(); broadcastState(); }
            }).show();
    }

    private void scheduleCapture() { if (!closed && foreground && readyCount() > 0 && !capturing) { main.removeCallbacks(tick); main.postDelayed(tick, 650); } }
    private static Rect boundsInWindow(View view) { int[] xy = new int[2]; view.getLocationInWindow(xy); return new Rect(xy[0],xy[1],xy[0]+view.getWidth(),xy[1]+view.getHeight()); }
    private WebView controlTarget() { WebView target=visibleControl.get(); return target != null && target.isShown() && target.getWidth()>0 && target.getHeight()>0 ? target : null; }
    private Bitmap contentSnapshot(WebView target) {
        if (target == null) return null;
        float scale = Math.min(1f, 700f / Math.max(target.getWidth(),target.getHeight()));
        Bitmap bitmap = Bitmap.createBitmap(Math.max(1,Math.round(target.getWidth()*scale)),Math.max(1,Math.round(target.getHeight()*scale)),Bitmap.Config.ARGB_8888);
        Canvas draw = new Canvas(bitmap); draw.drawColor(Color.WHITE); draw.scale((float)bitmap.getWidth()/target.getWidth(),(float)bitmap.getHeight()/target.getHeight()); target.draw(draw); return bitmap;
    }
    private void capture() {
        if (closed || !foreground || readyCount() == 0) return;
        boolean canCapture = activity.hasWindowFocus() && canvas.isShown() && canvas.getWidth() > 0 && canvas.getHeight() > 0;
        WebView target = canCapture ? controlTarget() : null;
        boolean canControl = target != null;
        boolean decisionAvailable = canControl && decisionOptions.get() != null;
        if (paused == canCapture || controlAvailable != canControl || announcedTarget != target || announcedDecision != decisionAvailable) {
            paused = !canCapture; controlAvailable = canControl; announcedTarget = target; announcedDecision = decisionAvailable; broadcastState();
        }
        if (!canCapture) { pageChanged(); scheduleCapture(); return; }
        capturing = true;
        Rect region = boundsInWindow(canvas), webRegion = canControl ? boundsInWindow(target) : null;
        long epoch = pageEpoch; int targetIdentity = System.identityHashCode(target); String url = canControl ? target.getUrl() : null;
        Bitmap webSnapshot = contentSnapshot(target);
        float scale = Math.min(1f,700f/Math.max(region.width(),region.height()));
        Bitmap captured = Bitmap.createBitmap(Math.max(1,Math.round(region.width()*scale)),Math.max(1,Math.round(region.height()*scale)),Bitmap.Config.ARGB_8888);
        try {
            PixelCopy.request(activity.getWindow(), region, captured, result -> {
                if (closed || !foreground || epoch != pageEpoch || result != PixelCopy.SUCCESS) { captured.recycle(); if (webSnapshot != null) webSnapshot.recycle(); capturing = false; scheduleCapture(); return; }
                encoding.execute(() -> {
                    byte[] jpeg = encode(captured);
                    int width = captured.getWidth(), height = captured.getHeight(); captured.recycle();
                    main.post(() -> {
                        capturing = false;
                        if (closed || !foreground || epoch != pageEpoch || readyCount() == 0 || jpeg == null || !activity.hasWindowFocus() || targetIdentity != System.identityHashCode(controlTarget())) { if (webSnapshot != null) webSnapshot.recycle(); scheduleCapture(); return; }
                        if (browserFrame != null) browserFrame.recycle(); browserFrame = webSnapshot;
                        frameEpoch = epoch; frameCanvas = region; frameBrowser = webRegion; frameUrl = url; frameTarget = controlTarget();
                        long seq = ++session.sequence;
                        try {
                            JSONObject frame = new JSONObject().put("type","frame").put("sequence",seq).put("width",width).put("height",height).put("image","data:image/jpeg;base64,"+Base64.encodeToString(jpeg,Base64.NO_WRAP));
                            for (Viewer viewer : viewers.values()) if (viewer.ready && viewer.send(frame)) viewer.sentFrame = seq;
                        } catch (Exception ignored) { }
                        scheduleCapture();
                    });
                });
            },main);
        } catch (RuntimeException failure) { captured.recycle(); if (webSnapshot != null) webSnapshot.recycle(); capturing = false; scheduleCapture(); }
    }
    private static byte[] encode(Bitmap image) {
        for (int quality : new int[]{55,40,25,12}) {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream(); image.compress(Bitmap.CompressFormat.JPEG,quality,bytes);
            if (bytes.size() <= MAX_JPEG) return bytes.toByteArray();
        }
        return null;
    }
    private boolean authorized(Viewer viewer, JSONObject packet) {
        return foreground && activity.hasWindowFocus() && viewer.ready && viewer.allowed && viewers.containsKey(viewer.id)
            && controlTarget() == frameTarget && frameTarget != null && browserFrame != null && frameBrowser != null && frameCanvas != null && frameEpoch == pageEpoch
            && packet.optLong("frameSequence",-1) == session.sequence && viewer.sentFrame == session.sequence
            && frameCanvas.equals(boundsInWindow(canvas)) && frameBrowser.equals(boundsInWindow(frameTarget)) && java.util.Objects.equals(frameUrl,frameTarget.getUrl());
    }
    private boolean unchanged() {
        Bitmap current = contentSnapshot(frameTarget); boolean same = current != null && browserFrame != null && browserFrame.sameAs(current);
        if (current != null) current.recycle(); return same;
    }
    private void applyInput(Viewer viewer, JSONObject packet) {
        if (!authorized(viewer,packet) || !unchanged()) return;
        float x = (float)(frameCanvas.left + packet.optDouble("x")*frameCanvas.width() - frameBrowser.left);
        float y = (float)(frameCanvas.top + packet.optDouble("y")*frameCanvas.height() - frameBrowser.top);
        WebView target = frameTarget;
        if (x < 0 || y < 0 || x >= target.getWidth() || y >= target.getHeight()) return;
        switch (packet.optString("action")) {
            case "tap":
                if (target != browser) { guestDecision(viewer, packet, target, x, y); return; }
                long time = SystemClock.uptimeMillis(); MotionEvent down = MotionEvent.obtain(time,time,MotionEvent.ACTION_DOWN,x,y,0), up = MotionEvent.obtain(time,time+1,MotionEvent.ACTION_UP,x,y,0);
                try { target.dispatchTouchEvent(down); target.dispatchTouchEvent(up); } finally { down.recycle(); up.recycle(); }
                pageChanged(); break;
            case "scroll":
                double dx = packet.optDouble("deltaX"),dy = packet.optDouble("deltaY");
                if (!Double.isFinite(dx)||!Double.isFinite(dy)||Math.abs(dx)>1000||Math.abs(dy)>1000) return;
                float density = activity.getResources().getDisplayMetrics().density; target.scrollBy((int)(dx*density),(int)(dy*density)); pageChanged(); break;
            case "type": case "key": if (target == browser) edit(viewer,packet); break;
        }
    }
    private void guestDecision(Viewer viewer, JSONObject packet, WebView target, float x, float y) {
        java.util.Set<String> options = decisionOptions.get();
        if (options == null) return;
        double nx = x / target.getWidth(), ny = y / target.getHeight();
        // Resolve only a visible candidate button. No arbitrary guest code or normal owner action is dispatched.
        String script = "(()=>{const e=document.elementFromPoint(" + nx + "*innerWidth," + ny + "*innerHeight);const b=e?.closest('button');return b&&!b.disabled?b.innerText.trim():null;})()";
        target.evaluateJavascript(script, answer -> {
            if (!authorized(viewer,packet) || frameTarget != target || !unchanged() || decisionOptions.get() != options) return;
            try {
                Object value = new org.json.JSONTokener(answer).nextValue();
                if (!(value instanceof String) || !options.contains(value)) return;
                if (choiceListener.choose(viewer.id, viewer.name, (String)value)) { pageChanged(); broadcastState(); }
            } catch (Exception ignored) { }
        });
    }

    private void edit(Viewer viewer, JSONObject packet) {
        String text = packet.optString("text"), key = packet.optString("key"), action = packet.optString("action");
        if ("type".equals(action) ? !validText(text,200) : !("Enter".equals(key)||"Backspace".equals(key))) return;
        browser.evaluateJavascript("(()=>{const e=document.activeElement;if(!e||e.disabled||e.readOnly)return false; const t=e.tagName;return (t==='TEXTAREA'||(t==='INPUT'&&(e.type==='text'||e.type==='search'))||e.isContentEditable)&&!/password|one-time-code|cc-|otp|pin|secret|token|card|cvc|cvv/i.test([e.autocomplete,e.name,e.id,e.getAttribute('aria-label')].join(' '));})()", result -> {
            if (!"true".equals(result)||!authorized(viewer,packet)||frameTarget != browser||!unchanged()||!browser.hasFocus()) return;
            android.view.inputmethod.EditorInfo info = new android.view.inputmethod.EditorInfo(); android.view.inputmethod.InputConnection input = browser.onCreateInputConnection(info);
            int kind=info.inputType & android.text.InputType.TYPE_MASK_CLASS, variation=info.inputType & android.text.InputType.TYPE_MASK_VARIATION;
            if (input==null || kind!=android.text.InputType.TYPE_CLASS_TEXT || (variation!=android.text.InputType.TYPE_TEXT_VARIATION_NORMAL&&variation!=android.text.InputType.TYPE_TEXT_VARIATION_WEB_EDIT_TEXT)) return;
            if ("type".equals(action)) input.commitText(text,1);
            else if ("Backspace".equals(key)) input.deleteSurroundingTextInCodePoints(1,0);
            else { long time=SystemClock.uptimeMillis(); input.sendKeyEvent(new android.view.KeyEvent(time,time,android.view.KeyEvent.ACTION_DOWN,android.view.KeyEvent.KEYCODE_ENTER,0)); input.sendKeyEvent(new android.view.KeyEvent(time,time,android.view.KeyEvent.ACTION_UP,android.view.KeyEvent.KEYCODE_ENTER,0)); }
            pageChanged();
        });
    }
    private static boolean validText(String value,int max) { if (value.isEmpty()||value.length()>max) return false; for (int offset=0;offset<value.length();) { int c=value.codePointAt(offset); if (Character.isISOControl(c)||(c>=0xd800&&c<=0xdfff)||(c>=0x202a&&c<=0x202e)||(c>=0x2066&&c<=0x2069)) return false; offset+=Character.charCount(c); } return true; }
    private int dp(int value) { return Math.round(value*activity.getResources().getDisplayMetrics().density); }
    private void toast(String text) { Toast.makeText(activity,text,Toast.LENGTH_SHORT).show(); }
}
