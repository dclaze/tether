package chat.dclaze.tether.browser;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Base64;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.webkit.WebView;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Owns the foreground-only share session and its explicitly granted WebView taps. */
final class SharedBrowsing {
    private final Activity activity;
    private final WebView web;
    private final ShareAction share;
    private final LinearLayout avatars;
    private final PointerOverlay pointers;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final Set<String> granted = new HashSet<>();
    private Session session;
    private boolean starting;
    private int pendingCreates;
    private boolean closed;
    private volatile int generation;
    private int pageEpoch;
    private long cursor;
    private long lastFrameSequence = -1;
    private Bitmap lastFrame;
    private int lastFrameEpoch = -1;
    private JSONArray participants = new JSONArray();
    private final Runnable tick = this::poll;

    SharedBrowsing(Activity activity, WebView web, ShareAction share, LinearLayout avatars, PointerOverlay pointers) {
        this.activity = activity;
        this.web = web;
        this.share = share;
        this.avatars = avatars;
        this.pointers = pointers;
        share.setOnClickListener(v -> menu());
        web.setOnTouchListener((v, event) -> { if (event.getActionMasked() == MotionEvent.ACTION_DOWN) pageChanged(); return false; });
        web.setOnScrollChangeListener((v, x, y, oldX, oldY) -> pageChanged());
    }

    private static final class Session {
        final String base, id, token, viewerUrl;
        final long expiresAt;
        Session(String base, String id, String token, String viewerUrl, long expiresAt) {
            this.base = base; this.id = id; this.token = token; this.viewerUrl = viewerUrl; this.expiresAt = expiresAt;
        }
    }

    private void menu() {
        if (starting) return;
        if (session == null) {
            EditText input = new EditText(activity);
            input.setSingleLine(true);
            input.setHint("https://relay.example.com");
            input.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_URI);
            input.setText(activity.getPreferences(Context.MODE_PRIVATE).getString("shareRelay", ""));
            new AlertDialog.Builder(activity).setTitle("Share this browser")
                .setMessage("Everyone with the invitation can see the visible webpage, including private content you open. Viewers can point and request control. Only people you explicitly allow can tap, scroll, and type into ordinary text fields. Sharing stops when you leave tether.")
                .setView(input).setNegativeButton("Cancel", null)
                .setPositiveButton("Start sharing", (dialog, which) -> start(input.getText().toString())).show();
        } else {
            new AlertDialog.Builder(activity).setTitle("Browser sharing is live")
                .setItems(new String[]{"Viewer invitation (QR)", "Copy viewer invitation", "Manage viewers", "Stop sharing"}, (dialog, which) -> {
                    if (which == 0) main.post(this::showInvitation);
                    else if (which == 1) copyLink();
                    else if (which == 2) viewerList();
                    else stop();
                }).show();
        }
    }

    void connectAgent() {
        menu();
    }

    private void start(String raw) {
        final String base;
        try {
            URI uri = URI.create(raw.trim());
            boolean fixture = BuildConfig.SHARE_RELAY_FIXTURE && "http".equalsIgnoreCase(uri.getScheme()) && "10.0.2.2".equals(uri.getHost()) && uri.getPort() > 0;
            if ((!"https".equalsIgnoreCase(uri.getScheme()) && !fixture) || uri.getHost() == null || uri.getUserInfo() != null || uri.getFragment() != null || uri.getQuery() != null) throw new IllegalArgumentException();
            base = uri.toString().replaceAll("/+$", "");
        } catch (IllegalArgumentException invalid) { toast("Enter an HTTPS relay address"); return; }
        starting = true;
        pendingCreates++;
        share.setStatus("Starting…");
        final int current = ++generation;
        io.execute(() -> {
            Session created = null;
            try {
                JSONObject result = request(base, "POST", "/v1/sessions", null, new JSONObject().put("name", "Android browser"));
                created = new Session(base, result.getString("id"), result.getString("hostToken"), result.getString("viewerUrl"), result.getLong("expiresAt"));
            } catch (Exception ignored) {}
            final Session ready = created;
            main.post(() -> {
                pendingCreates--;
                if (current != generation || closed) {
                    if (ready != null) end(ready);
                    if (closed && pendingCreates == 0) io.shutdown();
                    return;
                }
                starting = false;
                if (ready == null) { share.setStatus("Share"); toast("Could not connect to relay"); return; }
                session = ready;
                activity.getPreferences(Context.MODE_PRIVATE).edit().putString("shareRelay", base).apply();
                share.setStatus("Live sharing");
                cursor = 0;
                copyLink();
                poll();
            });
        });
    }

    private void showInvitation() {
        if (session == null) return;
        try {
            int size = 480;
            com.google.zxing.common.BitMatrix qr = new com.google.zxing.qrcode.QRCodeWriter().encode(session.viewerUrl, com.google.zxing.BarcodeFormat.QR_CODE, size, size);
            int[] pixels = new int[size * size];
            for (int y = 0; y < size; y++) for (int x = 0; x < size; x++) pixels[y * size + x] = qr.get(x, y) ? Color.BLACK : Color.WHITE;
            Bitmap code = Bitmap.createBitmap(pixels, size, size, Bitmap.Config.ARGB_8888);
            android.widget.ImageView image = new android.widget.ImageView(activity);
            image.setImageBitmap(code);
            image.setContentDescription("Viewer invitation QR code");
            image.setAdjustViewBounds(true);
            image.setPadding(dp(24), 0, dp(24), 0);
            AlertDialog dialog = new AlertDialog.Builder(activity).setTitle("Scan on another device")
                .setView(image).setNegativeButton("Close", null).setPositiveButton("Copy invitation", (ignored, which) -> copyLink()).create();
            dialog.setOnDismissListener(ignored -> { image.setImageDrawable(null); code.recycle(); });
            dialog.show();
        } catch (com.google.zxing.WriterException ignored) { copyLink(); }
    }

    private void copyLink() {
        if (session == null) return;
        ClipboardManager clipboard = (ClipboardManager) activity.getSystemService(Context.CLIPBOARD_SERVICE);
        ClipData clip = ClipData.newPlainText("tether viewer invitation", session.viewerUrl);
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            android.os.PersistableBundle extras = new android.os.PersistableBundle();
            extras.putBoolean("android.content.extra.IS_SENSITIVE", true);
            clip.getDescription().setExtras(extras);
        }
        clipboard.setPrimaryClip(clip);
        toast("Invitation copied. Keep tether open while sharing.");
    }

    void stop() {
        ++generation;
        starting = false;
        Session ending = session;
        session = null;
        main.removeCallbacks(tick);
        granted.clear();
        clearFrame();
        participants = new JSONArray();
        renderParticipants();
        share.setStatus("Share");
        if (ending != null) end(ending);
    }

    private void end(Session ending) {
        // The expiry is the fallback if the device has lost connectivity.
        io.execute(() -> { try { request(ending.base, "DELETE", path(ending, ""), ending.token, null); } catch (Exception ignored) {} });
    }

    void close() {
        boolean creating = pendingCreates > 0;
        closed = true;
        stop();
        // A pending create callback must retire its session first.
        if (!creating) io.shutdown();
    }

    void pageChanged() {
        pageEpoch++;
        clearFrame();
    }

    private void clearFrame() {
        lastFrameSequence = -1;
        lastFrameEpoch = -1;
        if (lastFrame != null) { lastFrame.recycle(); lastFrame = null; }
    }

    private Bitmap screenFrame() {
        int width = web.getWidth(), height = web.getHeight();
        if (width <= 0 || height <= 0 || !web.isShown()) return null;
        float scale = Math.min(1f, 1024f / Math.max(width, height));
        int imageWidth = Math.max(1, Math.round(width * scale));
        int imageHeight = Math.max(1, Math.round(height * scale));
        Bitmap snapshot = Bitmap.createBitmap(imageWidth, imageHeight, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(snapshot);
        canvas.drawColor(Color.WHITE);
        canvas.scale((float) imageWidth / width, (float) imageHeight / height);
        web.draw(canvas);
        return snapshot;
    }

    private void poll() {
        final Session active = session;
        if (active == null) return;
        if (System.currentTimeMillis() >= active.expiresAt) { stop(); toast("Sharing expired"); return; }
        final int current = generation;
        final long after = cursor;
        io.execute(() -> {
            JSONObject state = null;
            try { state = request(active.base, "GET", path(active, "/state?after=" + after), active.token, null); }
            catch (Exception ignored) {}
            final JSONObject result = state;
            main.post(() -> {
                if (session != active || generation != current) return;
                if (result == null) { stop(); toast("Sharing ended: relay unavailable"); return; }
                cursor = result.optLong("cursor", cursor);
                JSONArray people = result.optJSONArray("participants");
                participants = people == null ? new JSONArray() : people;
                renderParticipants();
                JSONArray events = result.optJSONArray("events");
                pointers.ping(events);
                Bitmap snapshot = screenFrame();
                if (snapshot == null) { main.postDelayed(tick, 500); return; }
                if (applyInput(events, snapshot)) {
                    snapshot.recycle();
                    main.postDelayed(tick, 200);
                } else publish(active, snapshot, current, pageEpoch);
            });
        });
    }

    private void publish(Session active, Bitmap snapshot, int current, int epoch) {
        io.execute(() -> {
            long sequence = -1;
            try (ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
                if (generation == current) {
                    snapshot.compress(Bitmap.CompressFormat.JPEG, 65, bytes);
                    JSONObject frame = new JSONObject().put("image", "data:image/jpeg;base64," + Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP))
                        .put("width", snapshot.getWidth()).put("height", snapshot.getHeight());
                    if (generation == current) sequence = request(active.base, "POST", path(active, "/frame"), active.token, frame).getLong("sequence");
                }
            } catch (Exception ignored) {}
            final long published = sequence;
            main.post(() -> {
                if (session != active || generation != current) { snapshot.recycle(); return; }
                if (published < 0) { snapshot.recycle(); stop(); toast("Sharing ended: relay unavailable"); return; }
                clearFrame();
                if (pageEpoch == epoch) {
                    lastFrame = snapshot;
                    lastFrameSequence = published;
                    lastFrameEpoch = epoch;
                } else snapshot.recycle();
                main.postDelayed(tick, 650);
            });
        });
    }

    private boolean authorized(JSONObject event) {
        if (session == null || !activity.hasWindowFocus() || !web.isShown() || !event.optBoolean("allowed")
                || lastFrameSequence < 0 || event.optLong("frameSequence", -1) != lastFrameSequence || pageEpoch != lastFrameEpoch) return false;
        String id = event.optString("participantId");
        JSONObject person = findPerson(id);
        return granted.contains(id) && person != null && person.optBoolean("allowed");
    }

    private boolean applyInput(JSONArray events, Bitmap snapshot) {
        if (events == null || lastFrame == null || !lastFrame.sameAs(snapshot)) return false;
        for (int i = 0; i < events.length(); i++) {
            JSONObject event = events.optJSONObject(i);
            if (event == null || !authorized(event)) continue;
            double x = event.optDouble("x"), y = event.optDouble("y");
            if (!validPoint(x, y)) continue;
            switch (event.optString("action")) {
                case "tap":
                    float px = (float) (x * (web.getWidth() - 1)), py = (float) (y * (web.getHeight() - 1));
                    long time = SystemClock.uptimeMillis();
                    MotionEvent down = MotionEvent.obtain(time, time, MotionEvent.ACTION_DOWN, px, py, 0);
                    MotionEvent up = MotionEvent.obtain(time, time, MotionEvent.ACTION_UP, px, py, 0);
                    try { web.dispatchTouchEvent(down); web.dispatchTouchEvent(up); }
                    finally { down.recycle(); up.recycle(); }
                    pageChanged();
                    return true;
                case "scroll":
                    double dx = event.optDouble("deltaX"), dy = event.optDouble("deltaY");
                    if (!Double.isFinite(dx) || !Double.isFinite(dy) || Math.abs(dx) > 1000 || Math.abs(dy) > 1000) continue;
                    float density = activity.getResources().getDisplayMetrics().density;
                    web.scrollBy((int) (dx * density), (int) (dy * density));
                    pageChanged();
                    return true;
                case "type":
                case "key":
                    // Restrict text entry to an ordinary focused, editable field in the top page.
                    // This fixed script inspects focus only; viewer text is never interpolated into it.
                    inspectEditor(event);
                    return true;
            }
        }
        return false;
    }

    private void inspectEditor(JSONObject event) {
        web.evaluateJavascript("(()=>{const e=document.activeElement;if(!e||e.disabled||e.readOnly)return false;const tag=e.tagName;const ordinary=tag==='TEXTAREA'||(tag==='INPUT'&&e.type==='text')||e.isContentEditable;const sensitive=/password|one-time-code|cc-|otp|pin|secret|token|card|cvc|cvv/i.test([e.autocomplete,e.name,e.id,e.getAttribute('aria-label')].join(' '));return ordinary&&!sensitive;})()", answer -> {
            if (!"true".equals(answer) || !authorized(event)) return;
            Bitmap current = screenFrame();
            boolean unchanged = current != null && lastFrame != null && lastFrame.sameAs(current);
            if (current != null) current.recycle();
            if (!unchanged || !web.hasFocus()) return;
            android.view.inputmethod.EditorInfo info = new android.view.inputmethod.EditorInfo();
            android.view.inputmethod.InputConnection input = web.onCreateInputConnection(info);
            int kind = info.inputType & android.text.InputType.TYPE_MASK_CLASS;
            int variation = info.inputType & android.text.InputType.TYPE_MASK_VARIATION;
            if (input == null || kind != android.text.InputType.TYPE_CLASS_TEXT || (variation != android.text.InputType.TYPE_TEXT_VARIATION_NORMAL && variation != android.text.InputType.TYPE_TEXT_VARIATION_WEB_EDIT_TEXT)) return;
            String action = event.optString("action");
            if ("type".equals(action)) {
                String text = event.optString("text");
                if (text.isEmpty() || text.length() > 200) return;
                input.commitText(text, 1);
            } else if ("Backspace".equals(event.optString("key"))) {
                input.deleteSurroundingText(1, 0);
            } else if ("Enter".equals(event.optString("key"))) {
                long time = SystemClock.uptimeMillis();
                input.sendKeyEvent(new android.view.KeyEvent(time, time, android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_ENTER, 0));
                input.sendKeyEvent(new android.view.KeyEvent(time, time, android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_ENTER, 0));
            }
            pageChanged();
        });
    }

    private JSONObject findPerson(String id) {
        for (int i = 0; i < participants.length(); i++) {
            JSONObject person = participants.optJSONObject(i);
            if (person != null && id.equals(person.optString("id"))) return person;
        }
        return null;
    }

    private void renderParticipants() {
        avatars.removeAllViews();
        avatars.setVisibility(participants.length() > 0 ? View.VISIBLE : View.GONE);
        for (int i = 0; i < Math.min(participants.length(), 3); i++) {
            JSONObject person = participants.optJSONObject(i);
            if (person == null) continue;
            String name = person.optString("name", "Viewer");
            TextView avatar = new TextView(activity);
            avatar.setText(name.isEmpty() ? "?" : name.substring(0, 1).toUpperCase(java.util.Locale.ROOT));
            avatar.setGravity(Gravity.CENTER);
            avatar.setTextColor(Color.WHITE);
            avatar.setContentDescription(name + (person.optBoolean("requested") ? ", requests control" : person.optBoolean("allowed") ? ", control allowed" : ", view only"));
            android.graphics.drawable.GradientDrawable circle = new android.graphics.drawable.GradientDrawable();
            circle.setShape(android.graphics.drawable.GradientDrawable.OVAL);
            circle.setColor(color(person));
            if (person.optBoolean("requested")) circle.setStroke(dp(3), Color.YELLOW);
            avatar.setBackground(circle);
            LinearLayout.LayoutParams layout = new LinearLayout.LayoutParams(dp(36), dp(36));
            layout.setMargins(dp(4), dp(3), 0, dp(3));
            avatars.addView(avatar, layout);
            avatar.setOnClickListener(v -> controlDialog(person.optString("id")));
        }
        if (participants.length() > 3) {
            Button overflow = new Button(activity); overflow.setText("+" + (participants.length() - 3));
            overflow.setOnClickListener(v -> viewerList()); avatars.addView(overflow);
        }
        pointers.people = participants;
        pointers.invalidate();
    }

    private void viewerList() {
        if (participants.length() == 0) { toast("No viewers yet"); return; }
        String[] ids = new String[participants.length()], names = new String[participants.length()];
        for (int i = 0; i < participants.length(); i++) {
            JSONObject person = participants.optJSONObject(i);
            ids[i] = person.optString("id");
            names[i] = person.optString("name", "Viewer") + (person.optBoolean("requested") ? " · requests control" : person.optBoolean("allowed") ? " · control allowed" : " · view only");
        }
        new AlertDialog.Builder(activity).setTitle("Viewers").setItems(names, (dialog, which) -> controlDialog(ids[which])).setNegativeButton("Close", null).show();
    }

    private void controlDialog(String id) {
        JSONObject person = findPerson(id);
        if (person == null || session == null) return;
        boolean allowed = granted.contains(id);
        new AlertDialog.Builder(activity).setTitle(person.optString("name", "Viewer"))
            .setMessage(allowed ? "This viewer can tap, scroll, and type into ordinary text fields on the visible webpage. Revoke to return to view-only." : "Allow this viewer to tap, scroll, and type into ordinary text fields on the visible webpage? They could activate links and buttons, including consequential actions.")
            .setNegativeButton("Cancel", null).setPositiveButton(allowed ? "Revoke control" : "Allow control", (dialog, which) -> changeControl(id, !allowed)).show();
    }

    private void changeControl(String id, boolean allow) {
        Session active = session;
        if (active == null) return;
        if (!allow) granted.remove(id);
        io.execute(() -> {
            boolean ok = false;
            try {
                request(active.base, "POST", path(active, "/control"), active.token, new JSONObject().put("participantId", id).put("allowed", allow));
                ok = true;
            } catch (Exception ignored) {}
            final boolean applied = ok;
            main.post(() -> {
                if (session != active) return;
                if (applied && allow) granted.add(id);
                if (!applied) toast("Could not update viewer control");
            });
        });
    }

    private static String path(Session session, String suffix) { return "/v1/sessions/" + session.id + suffix; }
    private static JSONObject request(String base, String method, String path, String token, JSONObject body) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) URI.create(base + path).toURL().openConnection();
        connection.setConnectTimeout(3500);
        connection.setReadTimeout(3500);
        connection.setInstanceFollowRedirects(false);
        connection.setRequestMethod(method);
        if (token != null) connection.setRequestProperty("Authorization", "Bearer " + token);
        try {
            if (body != null) {
                byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
                connection.setRequestProperty("Content-Type", "application/json");
                connection.setFixedLengthStreamingMode(bytes.length);
                connection.setDoOutput(true);
                try (java.io.OutputStream out = connection.getOutputStream()) { out.write(bytes); }
            }
            int status = connection.getResponseCode();
            if (status < 200 || status >= 300) throw new java.io.IOException("Relay status " + status);
            try (InputStream in = connection.getInputStream(); ByteArrayOutputStream response = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[8192]; int count;
                while ((count = in.read(buffer)) != -1) {
                    if (response.size() + count > 2_000_000) throw new java.io.IOException("Relay response too large");
                    response.write(buffer, 0, count);
                }
                return response.size() == 0 ? new JSONObject() : new JSONObject(response.toString("UTF-8"));
            }
        } finally { connection.disconnect(); }
    }
    static boolean validPoint(double x, double y) { return Double.isFinite(x) && Double.isFinite(y) && x >= 0 && x <= 1 && y >= 0 && y <= 1; }
    private static int color(JSONObject person) { try { return Color.parseColor(person.optString("color")); } catch (IllegalArgumentException ignored) { return Color.rgb(95, 60, 128); } }
    private int dp(int value) { return Math.round(value * activity.getResources().getDisplayMetrics().density); }
    private void toast(String text) { Toast.makeText(activity, text, Toast.LENGTH_SHORT).show(); }

    static final class PointerOverlay extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private JSONArray people = new JSONArray();
        private JSONArray pings = new JSONArray();
        private long pingTime;
        void setPeople(JSONArray participants) { people = participants; invalidate(); }
        void ping(JSONArray events) {
            if (events == null || events.length() == 0) return;
            pings = events;
            pingTime = SystemClock.uptimeMillis();
            invalidate();
        }
        PointerOverlay(Context context) { super(context); setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO); }
        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float d = getResources().getDisplayMetrics().density;
            long elapsed = SystemClock.uptimeMillis() - pingTime;
            if (elapsed < 1000 && people.length() > 0) {
                for (int i = 0; i < pings.length(); i++) {
                    JSONObject event = pings.optJSONObject(i);
                    if (event == null || !"tap".equals(event.optString("action"))) continue;
                    double x = event.optDouble("x"), y = event.optDouble("y");
                    if (!validPoint(x, y)) continue;
                    paint.setStyle(Paint.Style.STROKE); paint.setStrokeWidth(3 * d);
                    paint.setColor(Color.rgb(170, 65, 205)); paint.setAlpha((int) (255 * (1 - elapsed / 1000f)));
                    canvas.drawCircle((float) (x * getWidth()), (float) (y * getHeight()), (14 + 30 * elapsed / 1000f) * d, paint);
                }
                postInvalidateOnAnimation();
            }
            for (int i = 0; i < people.length(); i++) {
                JSONObject person = people.optJSONObject(i);
                JSONObject pointer = person == null ? null : person.optJSONObject("pointer");
                if (pointer == null) continue;
                double x = pointer.optDouble("x"), y = pointer.optDouble("y");
                if (!validPoint(x, y)) continue;
                float px = (float) (x * getWidth()), py = (float) (y * getHeight());
                paint.setStyle(Paint.Style.FILL); paint.setColor(Color.WHITE); canvas.drawCircle(px, py, 12 * d, paint);
                paint.setColor(color(person)); canvas.drawCircle(px, py, 9 * d, paint);
                paint.setColor(Color.WHITE); paint.setTextSize(12 * d); paint.setTextAlign(Paint.Align.CENTER);
                String name = person.optString("name", "Viewer");
                canvas.drawText(name.isEmpty() ? "?" : name.substring(0, 1).toUpperCase(java.util.Locale.ROOT), px, py + 4 * d, paint);
            }
        }
    }
}
