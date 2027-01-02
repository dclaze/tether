package chat.dclaze.tether.browser;

import android.content.Context;
import android.content.Intent;
import android.content.ActivityNotFoundException;
import android.net.Uri;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.widget.FrameLayout;
import android.os.SystemClock;
import android.view.View;
import android.view.Gravity;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

/** A compact topology display driven by the locally observed connection state. */
final class HarnessConnectionView extends LinearLayout {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final JoltView jolt;
    private final float density;
    private String state = "approval-pending";
    private HarnessProfile profile;
    private long connectedAt;
    private boolean active;
    private final View topology;
    private final TextView harnessName, statusText, sessionIdText, connectedSessionIdText;
    private final TextView returnToSession;

    HarnessConnectionView(Context context) {
        super(context);
        density = getResources().getDisplayMetrics().density;
        jolt = new JoltView(context);
        jolt.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        jolt.setClickable(false);
        setOrientation(VERTICAL);
        setGravity(Gravity.CENTER_HORIZONTAL);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
        setAccessibilityLiveRegion(ACCESSIBILITY_LIVE_REGION_POLITE);
        topology = new View(context) {
            @Override protected void onDraw(Canvas canvas) { drawTopology(canvas); }
        };
        topology.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        FrameLayout diagram = new FrameLayout(context) {
            @Override protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
                super.onLayout(changed, left, top, right, bottom);
                int size = Math.round(54 * density);
                boolean compact = state.startsWith("connected:");
                int centerX = compact ? size/2 : Math.round(getWidth() * .20f);
                int centerY = compact ? size/2 : Math.round(39 * density);
                jolt.layout(centerX-size/2, centerY-size/2, centerX+size/2, centerY+size/2);
            }
        };
        diagram.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        diagram.addView(topology, new FrameLayout.LayoutParams(-1, -1));
        diagram.addView(jolt, new FrameLayout.LayoutParams(Math.round(54*density), Math.round(54*density)));
        addView(diagram, new LayoutParams(-1, Math.round(74 * density)));
        LinearLayout labels = new LinearLayout(context);
        labels.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        labels.setGravity(Gravity.TOP);
        TextView joltName = text(context, 12, true);
        joltName.setText("Jolt");
        labels.addView(joltName, new LayoutParams(0, -2, 2));
        labels.addView(new View(context), new LayoutParams(0, 1, 1));
        LinearLayout identity = new LinearLayout(context);
        identity.setOrientation(VERTICAL);
        harnessName = text(context, 12, true);
        identity.addView(harnessName, new LayoutParams(-1, -2));
        TextView selfReported = text(context, 10, false);
        selfReported.setText("Not verified");
        identity.addView(selfReported, new LayoutParams(-1, -2));
        sessionIdText = text(context, 10, false);
        identity.addView(sessionIdText, new LayoutParams(-1, -2));
        labels.addView(identity, new LayoutParams(0, -2, 2));
        addView(labels, new LayoutParams(-1, -2));
        statusText = text(context, 12, true);
        statusText.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        statusText.setPadding(Math.round(8*density), Math.round(3*density), Math.round(8*density), Math.round(3*density));
        addView(statusText, new LayoutParams(-1, -2));
        connectedSessionIdText = text(context, 10, false);
        connectedSessionIdText.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        addView(connectedSessionIdText, new LayoutParams(-1, -2));
        returnToSession = text(context, 13, true);
        returnToSession.setText("Open assistant conversation");
        returnToSession.setMinHeight(Math.round(48*density));
        returnToSession.setGravity(Gravity.CENTER);
        returnToSession.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override public void onInitializeAccessibilityNodeInfo(View host, android.view.accessibility.AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setClassName(android.widget.Button.class.getName());
            }
        });
        returnToSession.setPadding(Math.round(8*density), Math.round(10*density), Math.round(8*density), Math.round(10*density));
        returnToSession.setOnClickListener(v -> {
            String url = this.profile == null ? null : this.profile.sessionUrl;
            if (!this.state.startsWith("connected:") || url == null) return;
            try {
                context.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
            } catch (ActivityNotFoundException | SecurityException unavailable) {
                Toast.makeText(context, "No app can open this conversation", Toast.LENGTH_SHORT).show();
            }
        });
        addView(returnToSession, new LayoutParams(-1, -2));
        update(state, null);
    }

    static boolean isVisibleState(String state) {
        return AgentRendezvous.hasHarnessConnectionState(state);
    }

    void update(String state, HarnessProfile profile) {
        if (!this.state.equals(state) && state.startsWith("connected:")) connectedAt = SystemClock.elapsedRealtime();
        this.state = state;
        this.profile = profile;
        returnToSession.setVisibility(state.startsWith("connected:") && profile != null && profile.sessionUrl != null ? VISIBLE : GONE);
        String name = profile == null ? "Agent" : profile.name;
        harnessName.setText(name);
        String session = profile == null || profile.sessionId == null ? "Session ID unavailable" : "Session ID: " + profile.sessionId;
        sessionIdText.setText(session);
        connectedSessionIdText.setText(session);
        statusText.setText(status());
        setContentDescription("Jolt. " + name + ", identity not verified. " + session + ". " + status());
        boolean connected = state.startsWith("connected:");
        topology.setVisibility(connected ? GONE : VISIBLE);
        getChildAt(0).getLayoutParams().height = Math.round((connected ? 54 : 74) * density);
        getChildAt(1).setVisibility(connected ? GONE : VISIBLE);
        statusText.setVisibility(connected ? GONE : VISIBLE);
        connectedSessionIdText.setVisibility(connected ? VISIBLE : GONE);
        jolt.setAgentIcon(profile == null ? null : profile.avatar);
        jolt.setConnected(connected);
        requestLayout();
        topology.invalidate();
    }

    private String status() {
        if (state.startsWith("connected:direct")) return "Connected · Direct";
        if (state.startsWith("connected:relay")) return "Connected · Internet relay";
        if (state.startsWith("connected:")) return "Connected · Path unknown";
        if ("connecting".equals(state)) return "Connecting…";
        return "Agent detected · Awaiting approval";
    }

    private void drawTopology(Canvas canvas) {
        canvas.save();
        canvas.scale(density, density);
        float width = topology.getWidth() / density;
        float left = width * 0.20f, right = width * 0.80f, middle = width / 2f;
        float y = 39f, radius = 27f;
        boolean direct = state.startsWith("connected:direct");
        boolean relay = state.startsWith("connected:relay");
        if (direct || relay) {
            paint.setColor(Color.rgb(146, 89, 170));
            paint.setStrokeWidth(2.5f);
            paint.setStrokeCap(Paint.Cap.ROUND);
            canvas.drawLine(left + radius + 3, y, right - radius - 3, y, paint);
            arrow(canvas, left + radius + 8, y, -1);
            arrow(canvas, right - radius - 8, y, 1);
            if (relay) {
                arrow(canvas, middle - 24, y, 1);
                arrow(canvas, middle + 24, y, -1);
            }
            long elapsed = SystemClock.elapsedRealtime() - connectedAt;
            if (elapsed >= 0 && elapsed < 1200 && active && isShown() && motionAllowed()) {
                // A brief line highlight confirms establishment. It does not depict payload traffic.
                float progress = Math.min(1f, elapsed / 500f);
                paint.setColor(Color.rgb(97, 53, 127));
                paint.setStrokeWidth(4f);
                canvas.drawLine(left + radius + 3, y, left + radius + 3 + progress * (right - left - 2 * radius - 6), y, paint);
                topology.postInvalidateOnAnimation();
            }
        } else {
            boolean pulse = "connecting".equals(state) && active && isShown() && motionAllowed();
            double time = SystemClock.elapsedRealtime() / 240.0;
            for (int i = 0; i < 3; i++) {
                float radiusDot = pulse ? 2.5f + 1.1f * (float)((Math.sin(time - i * 1.7) + 1) / 2) : 2.5f;
                paint.setColor(Color.rgb(184, 172, 193));
                canvas.drawCircle(middle + (i - 1) * 10, y, radiusDot, paint);
            }
            if (pulse) topology.postInvalidateOnAnimation();
        }
        if (relay) {
            paint.setColor(Color.rgb(248, 243, 251)); canvas.drawCircle(middle, y, 21, paint);
            paint.setColor(Color.rgb(91, 56, 111)); paint.setStrokeWidth(1.6f); paint.setStyle(Paint.Style.STROKE);
            canvas.drawCircle(middle, y, 15, paint);
            canvas.drawOval(new RectF(middle - 7, y - 15, middle + 7, y + 15), paint);
            canvas.drawLine(middle - 15, y, middle + 15, y, paint);
            paint.setStyle(Paint.Style.FILL);
        }
        paint.setColor(Color.rgb(241, 227, 249));
        canvas.drawCircle(left, y, radius, paint); canvas.drawCircle(right, y, radius, paint);
        Bitmap avatar = profile == null ? null : profile.avatar;
        if (avatar != null) {
            Path clip = new Path(); clip.addCircle(right, y, radius, Path.Direction.CW);
            canvas.save(); canvas.clipPath(clip);
            float scale = Math.max(2 * radius / avatar.getWidth(), 2 * radius / avatar.getHeight());
            float w = avatar.getWidth() * scale, h = avatar.getHeight() * scale;
            canvas.drawBitmap(avatar, null, new RectF(right-w/2, y-h/2, right+w/2, y+h/2), paint);
            canvas.restore();
        } else {
            paint.setColor(Color.rgb(91, 56, 111));
            canvas.drawRoundRect(new RectF(right-16, y-12, right+16, y+12), 5, 5, paint);
            paint.setColor(Color.WHITE); canvas.drawCircle(right-6, y, 2.5f, paint); canvas.drawCircle(right+6, y, 2.5f, paint);
        }
        canvas.restore();
    }

    private void arrow(Canvas canvas, float x, float y, int direction) {
        canvas.drawLine(x, y, x - direction * 5, y - 4, paint);
        canvas.drawLine(x, y, x - direction * 5, y + 4, paint);
    }

    void react() { jolt.react(); }

    void setActive(boolean active) {
        this.active = active;
        topology.invalidate();
        jolt.refreshMotionPreference();
        jolt.setAwake(active);
    }

    private boolean motionAllowed() {
        return android.provider.Settings.Global.getFloat(getContext().getContentResolver(),
            android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f) != 0f;
    }

    private TextView text(Context context, float size, boolean bold) {
        TextView text = new TextView(context);
        text.setTextSize(size);
        text.setTextColor(Color.rgb(76, 49, 94));
        text.setGravity(Gravity.CENTER);
        if (bold) text.setTypeface(Typeface.DEFAULT_BOLD);
        return text;
    }
}
