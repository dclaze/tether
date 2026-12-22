package chat.dclaze.tether.browser;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.database.ContentObserver;
import android.graphics.PixelFormat;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Build;
import android.os.IBinder;
import android.os.Handler;
import android.os.Looper;
import android.os.Messenger;
import android.os.PowerManager;
import android.os.ResultReceiver;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.WindowManager;
import android.view.View;

/** User-enabled floating companion. The Android system owns overlay permission. */
public final class JoltService extends Service implements SensorEventListener {
    static final String STOP = "chat.dclaze.tether.browser.STOP_JOLT";
    static final String QUERY_STATE = "chat.dclaze.tether.browser.QUERY_JOLT_STATE";
    static final String STATE_CHANGED = "chat.dclaze.tether.browser.JOLT_STATE_CHANGED";
    static final String SIGNAL = "chat.dclaze.tether.browser.SIGNAL_JOLT";
    static final String PREPARE_PENDING_AGENT = "chat.dclaze.tether.browser.PREPARE_PENDING_AGENT";
    static final String SHOW_PENDING_AGENT = "chat.dclaze.tether.browser.SHOW_PENDING_AGENT";
    static final String HIDE_PENDING_AGENT = "chat.dclaze.tether.browser.HIDE_PENDING_AGENT";
    static final String CLEAR_PENDING_AGENT = "chat.dclaze.tether.browser.CLEAR_PENDING_AGENT";
    static final String PENDING_AGENT_DEADLINE = "pendingAgentDeadline";
    static final String HOLD_AGENT = "hold-agent";
    static final String HOLD_TOKEN = "agentHold";
    static final int RESTORE_AGENT = 100, RELEASE_AGENT = 101, AGENT_RESULT = 102, REGISTER_AGENT = 103, AGENT_MESSAGE = 104, AGENT_REACT = 105, AGENT_SOUND = 106;
    private String agentHold;
    private IBinder agentClient;
    private IBinder.DeathRecipient agentDeath;

    private WindowManager window;
    private WindowManager.LayoutParams layout;
    private JoltView jolt;
    private JoltDismissTarget dismissTarget;
    private JoltDismissGeometry dismissGeometry;
    private JoltSpeechBubble speechBubble;
    private boolean agentBubble;
    private boolean pendingAgentBubble, pendingInvitePrepared, pendingAgentAlert, pendingOverlayCreated, placingPendingBubble;
    private WindowManager.LayoutParams bubbleLayout;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable expireBubble = this::clearBubble;
    private final Runnable expirePendingAgent = this::clearPendingAgent;
    private final Messenger presentation = new Messenger(new Handler(Looper.getMainLooper(), message -> {
        if (message.sendingUid == android.os.Process.myUid()
            && (message.what == RESTORE_AGENT || message.what == RELEASE_AGENT || message.what == REGISTER_AGENT
                || message.what == AGENT_MESSAGE || message.what == AGENT_REACT || message.what == AGENT_SOUND)) {
            String token = message.getData().getString(HOLD_TOKEN);
            boolean authorized = agentHold != null && agentHold.equals(token);
            if (authorized && message.what == REGISTER_AGENT && message.replyTo != null) {
                registerAgentClient(token, message.replyTo.getBinder());
                replyRestored(message.replyTo, message.arg2, agentClient != null);
                return true;
            }
            if (authorized && agentClient != null && Settings.canDrawOverlays(this)
                && getSystemService(PowerManager.class).isInteractive()
                && !getSystemService(android.app.KeyguardManager.class).isDeviceLocked()) {
                if (message.what == RESTORE_AGENT && showOverlay()) {
                    awaitRestored(token, message.replyTo, message.arg2, 20);
                    return true;
                }
                if (isFloating()) {
                    if (message.what == AGENT_MESSAGE && !this.dragged) {
                        String text = message.getData().getString("message");
                        if (JoltPresentationCommand.validMessage(text)) {
                            showBubble(text, true);
                            jolt.react();
                            awaitAgentBubble(token, speechBubble, message.replyTo, message.arg2, 20);
                            return true;
                        }
                    } else if (message.what == AGENT_REACT) {
                        jolt.react();
                        replyRestored(message.replyTo, message.arg2, true);
                        return true;
                    } else if (message.what == AGENT_SOUND) {
                        boolean scheduled = this.sound != null && this.sound.play(JoltSound.Cue.ATTENTION, true);
                        if (scheduled) jolt.react();
                        replyRestored(message.replyTo, message.arg2, scheduled);
                        return true;
                    }
                }
            }
            if (authorized && message.what == RELEASE_AGENT) {
                releaseAgentHold();
            }
            replyRestored(message.replyTo, message.arg2, false);
            return true;
        }
        JoltPresentationCommand command = JoltPresentationCommand.decode(
            message.sendingUid, android.os.Process.myUid(), message.what, message.arg1, message.peekData() == null ? null : message.peekData().getString("message"));
        if (command == null || jolt == null || !isFloating()) return true;
        switch (command.operation) {
            case JoltPresentationCommand.SET_UPDATING:
                jolt.setUpdating(command.updating);
                break;
            case JoltPresentationCommand.SHOW_PROMPT:
                showBubble(command.prompt);
                break;
            case JoltPresentationCommand.SHOW_AGENT_MESSAGE:
                showBubble(command.message, true);
                jolt.react();
                break;
            case JoltPresentationCommand.CLEAR_AGENT_MESSAGE:
                if (agentBubble) clearBubble();
                break;
            case JoltPresentationCommand.REACT:
                jolt.react();
                break;
            case JoltPresentationCommand.CLEAR_PROMPT:
                clearBubble();
                break;
            default: break;
        }
        return true;
    }));
    private JoltSound sound;
    private SensorManager sensors;
    private Sensor accelerometer;
    private boolean registered;
    private float filteredX, filteredY, downX, downY;
    private int originX, originY;
    private long downAt, lastSensorAt;
    private boolean dragged;
    private boolean foregroundStartDenied;
    private int activePointerId = -1;
    private final ContentObserver motionSettings = new ContentObserver(new Handler(Looper.getMainLooper())) {
        @Override public void onChange(boolean selfChange) {
            if (jolt != null) { jolt.refreshMotionPreference(); refreshAwake(); }
        }
    };
    private final BroadcastReceiver screen = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent intent) {
            if (Intent.ACTION_SCREEN_OFF.equals(intent.getAction())) { cancelDrag(); setAwake(false); }
            if (Intent.ACTION_SCREEN_ON.equals(intent.getAction())) refreshAwake();
            if (Intent.ACTION_SCREEN_ON.equals(intent.getAction()) || Intent.ACTION_USER_PRESENT.equals(intent.getAction())) showPendingAgent();
        }
    };

    @Override public void onCreate() {
        super.onCreate();
        sound = new JoltSound(this);
        try { updateNotification(); }
        catch (RuntimeException denied) { foregroundStartDenied = true; stopSelf(); return; }
        if (!Settings.canDrawOverlays(this)) { stopSelf(); return; }
        window = getSystemService(WindowManager.class);
        sensors = (SensorManager)getSystemService(SENSOR_SERVICE);
        accelerometer = sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
        jolt = new JoltView(this);
        jolt.setFloatingContrast(true);
        jolt.setContentDescription("Jolt. Tap to open tether, drag to move, drag to the bottom target to dismiss, or hold and release to dismiss.");
        jolt.setVisibilityChanged(this::refreshAwake);
        jolt.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View view) { refreshAwake(); announceState(true); }
            @Override public void onViewDetachedFromWindow(View view) { refreshAwake(); announceState(false); }
        });
        int size = dp(96);
        layout = new WindowManager.LayoutParams(size, size, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT);
        layout.gravity = Gravity.TOP | Gravity.START;
        android.content.SharedPreferences placement = getSharedPreferences("joltPlacement", MODE_PRIVATE);
        int maxX = Math.max(0, getResources().getDisplayMetrics().widthPixels - size);
        int maxY = Math.max(0, getResources().getDisplayMetrics().heightPixels - size);
        layout.x = Math.min(maxX, Math.max(0, placement.getInt("x", maxX - dp(10))));
        layout.y = Math.min(maxY, Math.max(0, placement.getInt("y", dp(130))));
        jolt.setOnClickListener(view -> openBrowser());
        jolt.setOnLongClickListener(view -> { dismissOverlay(); return true; });
        jolt.setOnTouchListener((view, event) -> handleTouch(event));
        IntentFilter filter = new IntentFilter(); filter.addAction(Intent.ACTION_SCREEN_ON); filter.addAction(Intent.ACTION_SCREEN_OFF); filter.addAction(Intent.ACTION_USER_PRESENT);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(screen, filter, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(screen, filter);
        registered = true;
        getContentResolver().registerContentObserver(Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE), false, motionSettings);
    }

    private boolean isFloating() {
        return jolt != null && jolt.isAttachedToWindow() && Settings.canDrawOverlays(this);
    }

    private boolean showOverlay() {
        if (jolt == null || window == null || !Settings.canDrawOverlays(this)) return false;
        try {
            if (jolt.getParent() == null) window.addView(jolt, layout);
            refreshAwake();
            updateNotification();
            return jolt.getParent() != null;
        } catch (RuntimeException denied) { return false; }
    }

    private void registerAgentClient(String token, IBinder client) {
        clearAgentClient();
        agentClient = client;
        agentDeath = () -> main.post(() -> {
            if (token.equals(agentHold) && agentClient == client) releaseAgentHold();
        });
        try { client.linkToDeath(agentDeath, 0); }
        catch (android.os.RemoteException disconnected) { releaseAgentHold(); }
    }

    private void clearAgentClient() {
        if (agentClient != null && agentDeath != null) agentClient.unlinkToDeath(agentDeath, 0);
        agentClient = null;
        agentDeath = null;
    }

    private void releaseAgentHold() {
        clearAgentClient();
        agentHold = null;
        if (agentBubble) clearBubble();
        if (isFloating()) updateNotification(); else stopSelf();
    }

    private void awaitRestored(String token, Messenger reply, int request, int attempts) {
        if (agentHold == null || !agentHold.equals(token) || !Settings.canDrawOverlays(this)) {
            replyRestored(reply, request, false);
        } else if (isFloating()) {
            replyRestored(reply, request, true);
        } else if (attempts <= 0) {
            replyRestored(reply, request, false);
        } else main.postDelayed(() -> awaitRestored(token, reply, request, attempts - 1), 50);
    }

    private void awaitAgentBubble(String token, View bubble, Messenger reply, int request, int attempts) {
        if (agentHold == null || !agentHold.equals(token) || !Settings.canDrawOverlays(this) || bubble != speechBubble) replyRestored(reply, request, false);
        else if (bubble.isAttachedToWindow() && bubble.getVisibility() == View.VISIBLE) replyRestored(reply, request, true);
        else if (attempts <= 0) replyRestored(reply, request, false);
        else main.postDelayed(() -> awaitAgentBubble(token, bubble, reply, request, attempts - 1), 50);
    }

    private void replyRestored(Messenger reply, int request, boolean restored) {
        if (reply == null) return;
        try { reply.send(android.os.Message.obtain(null, AGENT_RESULT, restored ? 1 : 0, request)); }
        catch (android.os.RemoteException ignored) { }
    }

    private void dismissOverlay() {
        if (agentHold == null && !pendingInvitePrepared) { stopSelf(); return; }
        cancelDrag();
        clearBubble();
        setAwake(false);
        if (jolt != null && jolt.getParent() != null) window.removeView(jolt);
        announceState(false);
        updateNotification();
    }

    private Class<?> heldServiceClass() { return agentHold == null ? JoltService.class : AgentSessionService.class; }

    private void updateNotification() {
        NotificationManager notifications = getSystemService(NotificationManager.class);
        notifications.createNotificationChannel(new NotificationChannel("jolt", "Floating Jolt", NotificationManager.IMPORTANCE_LOW));
        PendingIntent open = PendingIntent.getActivity(this, 1, new Intent(this, MainActivity.class), PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop = PendingIntent.getService(this, 2, new Intent(this, heldServiceClass()).setAction(STOP), PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        boolean held = agentHold != null;
        Notification notification = new Notification.Builder(this, "jolt")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle(held ? "Tether agent connected" : pendingInvitePrepared && !isFloating() ? "Waiting for your assistant" : "Jolt is floating")
            .setContentText(held ? "Agent attention active. Tap Stop to disconnect." : pendingInvitePrepared && !isFloating() ? "Jolt will appear when a connection request arrives." : "Tap Jolt to open tether, or drag it down to dismiss.")
            .setContentIntent(open).setOngoing(true)
            .addAction(new Notification.Action.Builder(null, held ? "Stop" : "Dismiss", stop).build()).build();
        startForeground(41, notification);
    }

    @Override public int onStartCommand(Intent intent, int flags, int id) {
        if (foregroundStartDenied) { stopSelf(); return START_NOT_STICKY; }
        if (intent == null) { stopSelf(); return START_NOT_STICKY; }
        if (STOP.equals(intent.getAction())) {
            if (agentHold != null) {
                Intent stop = new Intent(this, AgentSessionService.class).setAction(STOP);
                try { startService(stop); } catch (RuntimeException ignored) { }
            } else if (pendingInvitePrepared) {
                dismissOverlay();
                return START_NOT_STICKY;
            }
            stopSelf();
            return START_NOT_STICKY;
        }
        if (PREPARE_PENDING_AGENT.equals(intent.getAction())) {
            long deadline = intent.getLongExtra(PENDING_AGENT_DEADLINE, 0);
            if (deadline <= System.currentTimeMillis() || deadline > System.currentTimeMillis() + 605000 + 2 * BrokerDeadline.SKEW_GRACE_MS) {
                clearPendingAgent();
                return START_NOT_STICKY;
            }
            pendingInvitePrepared = true;
            main.removeCallbacks(expirePendingAgent);
            main.postDelayed(expirePendingAgent, deadline - System.currentTimeMillis());
            updateNotification();
            showPendingAgent();
            return START_NOT_STICKY;
        }
        if (SHOW_PENDING_AGENT.equals(intent.getAction())) {
            pendingAgentAlert = true;
            showPendingAgent();
            return START_NOT_STICKY;
        }
        if (CLEAR_PENDING_AGENT.equals(intent.getAction())) {
            clearPendingAgent();
            return START_NOT_STICKY;
        }
        if (HIDE_PENDING_AGENT.equals(intent.getAction())) {
            hidePendingAgent();
            return START_NOT_STICKY;
        }
        if (HOLD_AGENT.equals(intent.getAction())) {
            String token = intent.getStringExtra(HOLD_TOKEN);
            if (token == null || token.isEmpty()) { if (!isFloating()) stopSelf(); }
            else {
                clearAgentClient();
                agentHold = token;
                updateNotification();
                main.postDelayed(() -> {
                    if (token.equals(agentHold) && agentClient == null) releaseAgentHold();
                }, 5000);
            }
            return START_NOT_STICKY;
        }
        if (intent.getAction() == null) showOverlay();
        if (intent != null && QUERY_STATE.equals(intent.getAction())) {
            ResultReceiver reply = intent.getParcelableExtra("stateReply");
            if (reply != null) reply.send(isFloating() ? 1 : 0, null);
        }
        if (intent != null && SIGNAL.equals(intent.getAction())) {
            boolean played = isFloating() && sound.play(JoltSound.Cue.ATTENTION, intent.getBooleanExtra("soundEnabled", false));
            if (played) jolt.react();
            ResultReceiver reply = intent.getParcelableExtra("signalReply");
            if (reply != null) reply.send(played ? 1 : 0, null);
        }
        return START_NOT_STICKY;
    }

    private void showPendingAgent() {
        if (!pendingAgentAlert || !pendingInvitePrepared || !Settings.canDrawOverlays(this)
            || !getSystemService(PowerManager.class).isInteractive()
            || getSystemService(android.app.KeyguardManager.class).isDeviceLocked()) return;
        boolean wasFloating = isFloating();
        if (!showOverlay()) return;
        if (!wasFloating) pendingOverlayCreated = true;
        pendingAgentAlert = false;
        try {
            placingPendingBubble = true;
            showBubble(JoltPrompt.CONNECTION_REVIEW);
            pendingAgentBubble = true;
            jolt.react();
        } catch (RuntimeException denied) { clearBubble(); }
        finally { placingPendingBubble = false; }
    }

    private void hidePendingAgent() {
        pendingAgentAlert = false;
        if (pendingAgentBubble) clearBubble();
        if (pendingOverlayCreated && agentHold == null) {
            pendingOverlayCreated = false;
            cancelDrag();
            setAwake(false);
            if (jolt != null && jolt.getParent() != null) window.removeView(jolt);
            announceState(false);
            updateNotification();
        }
    }

    private void clearPendingAgent() {
        main.removeCallbacks(expirePendingAgent);
        hidePendingAgent();
        pendingInvitePrepared = pendingAgentAlert = false;
        if (!isFloating() && agentHold == null) stopSelf(); else updateNotification();
    }

    private void setAwake(boolean awake) {
        if (jolt == null) return;
        sensors.unregisterListener(this);
        jolt.setAwake(awake);
        if (awake && jolt.acceptsMotion() && accelerometer != null) sensors.registerListener(this, accelerometer, SensorManager.SENSOR_DELAY_UI);
    }
    private void refreshAwake() { if (jolt != null) setAwake(isFloating() && getSystemService(PowerManager.class).isInteractive() && jolt.getWindowVisibility() == View.VISIBLE); }

    @Override public void onSensorChanged(SensorEvent event) {
        long now = SystemClock.uptimeMillis();
        if (now - lastSensorAt < 65 || jolt == null) return;
        lastSensorAt = now;
        filteredX += .12f * (event.values[0] / 9.81f - filteredX);
        filteredY += .12f * (event.values[1] / 9.81f - filteredY);
        jolt.setTilt(-filteredX, filteredY);
    }
    @Override public void onAccuracyChanged(Sensor sensor, int accuracy) {}

    private boolean handleTouch(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                cancelDrag();
                activePointerId = event.getPointerId(0);
                downX = event.getRawX(); downY = event.getRawY(); originX = layout.x; originY = layout.y;
                downAt = SystemClock.uptimeMillis(); dragged = false; jolt.react(); return true;
            case MotionEvent.ACTION_MOVE:
                moveDrag(event);
                return true;
            case MotionEvent.ACTION_UP:
                if (activePointerId == -1 || event.findPointerIndex(activePointerId) < 0) { cancelDrag(); return true; }
                moveDrag(event);
                boolean dismiss = dragged && isOverDismissTarget();
                boolean click = !dragged;
                boolean longClick = click && SystemClock.uptimeMillis() - downAt > 650;
                boolean moved = dragged;
                cancelDrag();
                if (dismiss) dismissOverlay();
                else if (moved) getSharedPreferences("joltPlacement", MODE_PRIVATE).edit().putInt("x", layout.x).putInt("y", layout.y).apply();
                else if (longClick) jolt.performLongClick();
                else if (click) jolt.performClick();
                return true;
            case MotionEvent.ACTION_POINTER_UP:
                if (event.getPointerId(event.getActionIndex()) == activePointerId) cancelDrag();
                return true;
            case MotionEvent.ACTION_CANCEL:
                cancelDrag(); return true;
            default: return true;
        }
    }

    private void moveDrag(MotionEvent event) {
        int index = event.findPointerIndex(activePointerId);
        if (index < 0) { cancelDrag(); return; }
        float rawX = event.getRawX() + event.getX(index) - event.getX(0);
        float rawY = event.getRawY() + event.getY(index) - event.getY(0);
        int dx = Math.round(rawX - downX), dy = Math.round(rawY - downY);
        if (!dragged && Math.abs(dx) + Math.abs(dy) > dp(8)) {
            dragged = true;
            if (speechBubble != null) speechBubble.setVisibility(View.INVISIBLE);
            showDismissTarget();
        }
        if (!dragged) return;
        int maxX = Math.max(0, getResources().getDisplayMetrics().widthPixels - layout.width);
        int maxY = Math.max(0, getResources().getDisplayMetrics().heightPixels - layout.height);
        layout.x = Math.min(maxX, Math.max(0, originX + dx)); layout.y = Math.min(maxY, Math.max(0, originY + dy));
        window.updateViewLayout(jolt, layout);
        if (dismissTarget != null) dismissTarget.setHighlighted(isOverDismissTarget());
    }

    private void showDismissTarget() {
        int width = dp(144), height = dp(116);
        dismissGeometry = new JoltDismissGeometry(getResources().getDisplayMetrics().widthPixels,
            getResources().getDisplayMetrics().heightPixels, width, height, dp(12), dp(50), dp(60));
        dismissTarget = new JoltDismissTarget(this);
        WindowManager.LayoutParams dismissLayout = new WindowManager.LayoutParams(width, height, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT);
        dismissLayout.gravity = Gravity.TOP | Gravity.START;
        dismissLayout.x = dismissGeometry.left; dismissLayout.y = dismissGeometry.top;
        window.addView(dismissTarget, dismissLayout);
    }

    private boolean isOverDismissTarget() {
        return dismissGeometry != null && dismissGeometry.contains(layout.x + layout.width / 2f, layout.y + layout.height / 2f);
    }

    private void cancelDrag() {
        activePointerId = -1;
        dragged = false;
        if (window != null && dismissTarget != null) window.removeView(dismissTarget);
        dismissTarget = null; dismissGeometry = null;
        if (speechBubble != null) {
            positionBubble();
            window.updateViewLayout(speechBubble, bubbleLayout);
            speechBubble.setVisibility(View.VISIBLE);
        }
    }

    private void showBubble(JoltPrompt prompt) { showBubble(prompt.text, false); }

    private void showBubble(String message, boolean isAgentMessage) {
        clearBubble();
        agentBubble = isAgentMessage;
        speechBubble = new JoltSpeechBubble(this, message);
        speechBubble.setOnClickListener(view -> { clearBubble(); openBrowser(); });
        int width = Math.min(dp(208), Math.max(1, getResources().getDisplayMetrics().widthPixels - dp(24)));
        speechBubble.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        bubbleLayout = new WindowManager.LayoutParams(width, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT);
        bubbleLayout.gravity = Gravity.TOP | Gravity.START;
        positionBubble();
        if (dragged) speechBubble.setVisibility(View.INVISIBLE);
        window.addView(speechBubble, bubbleLayout);
        main.postDelayed(expireBubble, 12000);
    }

    private void positionBubble() {
        int screenWidth = getResources().getDisplayMetrics().widthPixels;
        int screenHeight = getResources().getDisplayMetrics().heightPixels;
        int margin = dp(8), bubbleHeight = speechBubble.getMeasuredHeight();
        int right = layout.x + layout.width + margin, left = layout.x - bubbleLayout.width - margin;
        if (right + bubbleLayout.width <= screenWidth) {
            bubbleLayout.x = right; bubbleLayout.y = layout.y + (layout.height - bubbleHeight) / 2;
        } else if (left >= 0) {
            bubbleLayout.x = left; bubbleLayout.y = layout.y + (layout.height - bubbleHeight) / 2;
        } else {
            bubbleLayout.x = layout.x + (layout.width - bubbleLayout.width) / 2;
            bubbleLayout.y = (pendingAgentBubble || placingPendingBubble) && layout.y < dp(250)
                ? layout.y + layout.height + margin
                : layout.y >= bubbleHeight + margin ? layout.y - bubbleHeight - margin : layout.y + layout.height + margin;
        }
        bubbleLayout.x = Math.max(0, Math.min(bubbleLayout.x, screenWidth - bubbleLayout.width));
        bubbleLayout.y = Math.max(0, Math.min(bubbleLayout.y, screenHeight - bubbleHeight));
    }

    private void clearBubble() {
        main.removeCallbacks(expireBubble);
        if (window != null && speechBubble != null) window.removeView(speechBubble);
        speechBubble = null; bubbleLayout = null; agentBubble = false; pendingAgentBubble = false;
    }

    private void openBrowser() { startActivity(new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)); }

    private void announceState(boolean active) {
        sendBroadcast(new Intent(STATE_CHANGED).setPackage(getPackageName()).putExtra("active", active));
    }

    @Override public void onDestroy() {
        main.removeCallbacks(expirePendingAgent);
        clearAgentClient();
        agentHold = null;
        cancelDrag();
        clearBubble();
        if (sound != null) sound.close();
        if (sensors != null) sensors.unregisterListener(this);
        if (registered) unregisterReceiver(screen);
        getContentResolver().unregisterContentObserver(motionSettings);
        if (window != null && jolt != null && jolt.isAttachedToWindow()) window.removeView(jolt);
        announceState(false);
        super.onDestroy();
    }
    @Override public IBinder onBind(Intent intent) { return presentation.getBinder(); }
    private int dp(int n) { return (int)(getResources().getDisplayMetrics().density * n + .5f); }
}
