package chat.dclaze.tether.browser;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.RuntimeShader;
import android.graphics.Shader;
import android.os.Build;
import android.os.SystemClock;
import android.view.View;

/** Draws Jolt from Rust-generated points and Canvas primitives, without image assets. */
final class JoltView extends View {
    private static final int POINTS = 72;
    private final float[] frame = new float[POINTS * 2 + 4];
    private final float[] grains = new float[84 * 3];
    private final float[] sparks = new float[24];
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path body = new Path();
    private final Path mouth = new Path();
    private final Path brows = new Path();
    private final Shader smile = new RadialGradient(0, .085f, .11f, 0xffa53b72, 0xff3c203f, Shader.TileMode.CLAMP);
    private final Path eyeAperture = new Path();
    private final Path electricity = new Path();
    private final Shader clay = new RadialGradient(.46f, .33f, .68f, new int[]{Color.rgb(225,174,236), Color.rgb(190,126,210), Color.rgb(122,76,151)}, new float[]{0, .55f, 1}, Shader.TileMode.CLAMP);
    private final Shader eye = new RadialGradient(-.015f, -.016f, .085f, new int[]{Color.rgb(255,254,251), Color.rgb(245,233,228), Color.rgb(176,145,164)}, null, Shader.TileMode.CLAMP);
    private final Shader pupil = new RadialGradient(-.012f, -.013f, .052f, new int[]{Color.rgb(99,80,93), Color.rgb(37,28,39), Color.rgb(19,15,22)}, null, Shader.TileMode.CLAMP);
    private Shader clayMaterial;
    @android.annotation.TargetApi(33)
    private static final class ProceduralMaterial {
        static Shader create(String source) { return new RuntimeShader(source); }
        static void update(Shader material, float time, float energy) {
            RuntimeShader shader = (RuntimeShader) material;
            shader.setFloatUniform("time", time);
            shader.setFloatUniform("energy", energy);
        }
    }
    private final long started = SystemClock.uptimeMillis();
    private long animateUntil = started + 2500;
    private boolean awake = true;
    private boolean motionAllowed;
    private boolean floatingContrast;
    private boolean updating;
    private Runnable visibilityChanged;
    private float tiltX, tiltY, wave, gazeX, gazeY;
    private long lastDraw, tiltedAt;

    static float glance(long elapsed) {
        long phase = elapsed % 5400;
        if (phase < 2700 || phase >= 3850) return 0;
        float t = Math.min(1f, Math.min((phase - 2700) / 220f, (3850 - phase) / 340f));
        return ((elapsed / 5400) % 2 == 0 ? 1 : -1) * t * t * (3 - 2 * t);
    }
    private final Runnable tick = this::invalidate;

    JoltView(Context context) {
        super(context);
        setDefaultFocusHighlightEnabled(false);
        setBackgroundColor(Color.TRANSPARENT);
        setContentDescription("Jolt. Tap to open tether, drag to move, or hold and release to dismiss.");
        motionAllowed = android.provider.Settings.Global.getFloat(context.getContentResolver(), android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f) != 0f;
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                clayMaterial = ProceduralMaterial.create(
                    "uniform float time; uniform float energy;" +
                    "half4 main(float2 xy) {" +
                    "float2 p=(xy-float2(.5))/.49; float r=max(length(p),.0001); float a=atan(p.y,p.x);" +
                    "float edge=.77+.12*cos(9.0*(a+1.5707963))+.036*energy*sin(3.0*a-4.0*time);" +
                    "float d=max(edge-r,0.0); float bevel=exp(-d*8.0);" +
                    "float deriv=-1.08*sin(9.0*(a+1.5707963))+.108*energy*cos(3.0*a-4.0*time);" +
                    "float2 radial=p/r; float2 tangent=float2(-radial.y,radial.x);" +
                    "float2 edgeNormal=normalize(radial-tangent*deriv/max(r,.15));" +
                    "float3 n=normalize(float3(edgeNormal*bevel*1.15, .65+(1.0-bevel)*.9));" +
                    "float light=max(dot(n,normalize(float3(-.4,-.55,1.0))),0.0);" +
                    "float shade=.43+.73*light+.1*(1.0-bevel);" +
                    "float2 cell=floor(xy*620.0); float noise=fract(sin(dot(cell,float2(127.1,311.7)))*43758.5453);" +
                    "float grain=(step(.91,noise)-step(noise,.075))*.073;" +
                    "float3 color=clamp(float3(.73,.48,.81)*shade+grain,0.0,1.0); return half4(color,1.0); }");
            } catch (IllegalArgumentException error) { android.util.Log.w("Jolt", "Procedural shader unavailable; using gradient", error); clayMaterial = null; }
        }
        JoltCore.grains(grains);
    }

    void setTilt(float x, float y) {
        if (!awake || !motionAllowed || Math.abs(x - tiltX) + Math.abs(y - tiltY) < .045f) return;
        tiltX = x; tiltY = y;
        tiltedAt = SystemClock.uptimeMillis();
        animateUntil = SystemClock.uptimeMillis() + 900;
        removeCallbacks(tick); post(tick);
    }
    void setFloatingContrast(boolean enabled) { floatingContrast = enabled; invalidate(); }
    void setUpdating(boolean enabled) { updating = enabled; removeCallbacks(tick); invalidate(); }
    boolean acceptsMotion() { return motionAllowed; }
    void setVisibilityChanged(Runnable callback) { visibilityChanged = callback; }
    void refreshMotionPreference() {
        motionAllowed = android.provider.Settings.Global.getFloat(getContext().getContentResolver(), android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f) != 0f;
        removeCallbacks(tick); invalidate();
    }
    void react() { if (awake && motionAllowed) { sparkUntil = SystemClock.uptimeMillis() + 560; animateUntil = SystemClock.uptimeMillis() + 1500; removeCallbacks(tick); post(tick); } }

    void setAwake(boolean value) {
        awake = value;
        removeCallbacks(tick);
        if (awake) { animateUntil = SystemClock.uptimeMillis() + 1200; post(tick); }
    }

    @Override protected void onDetachedFromWindow() { removeCallbacks(tick); super.onDetachedFromWindow(); }
    @Override protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        if (visibilityChanged != null) visibilityChanged.run();
    }

    private android.graphics.Bitmap agentIcon;
    private final android.graphics.RectF iconBounds = new android.graphics.RectF();
    private final Path iconClip = new Path();
    private long sparkUntil;
    void setAgentIcon(android.graphics.Bitmap icon) { agentIcon = icon; invalidate(); }
    private boolean connected;
    void setConnected(boolean value) {
        if (connected != value) { connected = value; invalidate(); }
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (!awake) return;
        long now = SystemClock.uptimeMillis(), elapsed = now - started;
        boolean active = motionAllowed && (updating || now < animateUntil);
        float dt = Math.min(48, Math.max(1, now - lastDraw));
        lastDraw = now;
        float target = active ? .75f : 0f;
        wave += (target - wave) * (1f - (float)Math.exp(-dt / (active ? 95f : 180f)));
        if (!motionAllowed || (!active && wave < .003f)) wave = 0;
        float energy = wave;
        JoltCore.frame(frame, motionAllowed ? elapsed / 1000f : .5f, motionAllowed ? tiltX : 0f, motionAllowed ? tiltY : 0f, energy);
        float w = getWidth(), h = getHeight();
        canvas.save(); canvas.scale(w, h);
        float phase = !motionAllowed ? 1f : now < sparkUntil ? 1f - (sparkUntil - now) / 560f
                : updating ? Math.min(1f, (elapsed % 1450) / 560f) : 1f;
        float charge = pulse(phase, .14f, .14f);
        float shock = pulse(phase, .36f, .19f) + .48f * pulse(phase, .66f, .16f);
        float recoil = pulse(phase, .56f, .16f) + .32f * pulse(phase, .81f, .19f);
        if (phase < 1f) {
            // Stretch the face and body together. The connection badge stays still.
            float stretch = .09f * shock - .13f * charge - .045f * recoil;
            canvas.rotate(-8 * shock + 5 * recoil, .5f, .5f);
            canvas.scale(1f - stretch * .56f, 1f + stretch, .5f, .5f);
            for (int i = 0; i < 2 * POINTS; i += 2) {
                float dx = frame[i] - .5f, dy = frame[i+1] - .5f;
                double angle = Math.atan2(dy, dx);
                float ripple = (float)Math.sin(5 * angle - phase * 18);
                float radius = 1 + shock * (.10f * ripple - .048f);
                frame[i] = .5f + dx * radius;
                frame[i+1] = .5f + dy * radius;
            }
        }
        body.reset();
        body.moveTo((frame[2*(POINTS-1)] + frame[0]) * .5f, (frame[2*(POINTS-1)+1] + frame[1]) * .5f);
        for (int i = 0; i < POINTS; i++) {
            int next = (i + 1) % POINTS;
            float x = frame[2*i], y = frame[2*i+1];
            float mx = (x + frame[2*next]) * .5f, my = (y + frame[2*next+1]) * .5f;
            body.quadTo(x, y, mx, my);
        }
        body.close();
        if (floatingContrast) {
            paint.setShader(null); paint.setStyle(Paint.Style.STROKE); paint.setStrokeWidth(.018f);
            paint.setStrokeJoin(Paint.Join.ROUND); paint.setColor(Color.argb(185, 240, 218, 252));
            canvas.drawPath(body, paint);
        }
        paint.setColor(Color.WHITE); paint.setStyle(Paint.Style.FILL);
        if (Build.VERSION.SDK_INT >= 33 && clayMaterial != null && canvas.isHardwareAccelerated()) {
            ProceduralMaterial.update(clayMaterial, elapsed / 1000f, energy);
            paint.setShader(clayMaterial);
        } else paint.setShader(clay);
        canvas.drawPath(body, paint); paint.setShader(null);
        canvas.save(); canvas.clipPath(body);
        for (int i = 0; i < grains.length; i += 3) {
            paint.setColor(grains[i+2] > .5f ? Color.argb(90,255,230,247) : Color.argb(75,105,54,136));
            canvas.drawCircle(grains[i], grains[i+1], .0023f, paint);
        }
        canvas.restore();
        if (shock > 0) {
            paint.setColor(Color.argb((int)(116 * shock), 188, 250, 255));
            canvas.drawPath(body, paint);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(.014f);
            paint.setColor(Color.argb((int)(248 * shock), 234, 255, 255));
            canvas.drawPath(body, paint);
            paint.setStyle(Paint.Style.FILL);
        }
        float blink = frame[POINTS*2+2];
        float glance = glance(elapsed);
        float tilt = Math.max(0f, 1f - (now - tiltedAt) / 850f);
        float ease = 1f - (float)Math.exp(-dt / 55f);
        gazeX += (.010f * glance + .3f * frame[POINTS*2] * tilt - gazeX) * ease;
        gazeY += (-.005f * Math.abs(glance) + .3f * frame[POINTS*2+1] * tilt - gazeY) * ease;
        if (!motionAllowed) gazeX = gazeY = 0;
        float joy = Math.min(1f, energy / .75f);
        float beat = (float) Math.sin(elapsed * .009) * joy;
        canvas.save();
        canvas.translate(.5f + gazeX * .55f, .50f + gazeY * .6f - .012f * joy);
        canvas.rotate(3f * beat + 1.7f * glance);
        for (int side = -1; side <= 1; side += 2) {
            canvas.save();
            canvas.scale(side, 1);
            float lift = -.143f - .012f * joy - .009f * side * glance;
            brows.reset();
            brows.moveTo(.079f, lift);
            brows.quadTo(.114f, lift - .011f - .008f * joy, .15f, lift - .009f);
            paint.setStyle(Paint.Style.STROKE); paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setColor(0xff7b428b); paint.setStrokeWidth(.014f);
            canvas.drawPath(brows, paint);
            paint.setStyle(Paint.Style.FILL);
            canvas.restore();
        }
        drawEye(canvas, -.111f, -.063f, gazeX, gazeY, blink);
        drawEye(canvas, .111f, -.063f, gazeX, gazeY, blink);
        drawSmile(canvas, joy, beat, glance);
        canvas.restore();
        if (updating || (motionAllowed && now < sparkUntil)) drawElectricity(canvas, elapsed);
        canvas.restore();
        if (connected) {
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(Color.rgb(66,39,83));
            boolean hasIcon = agentIcon != null && !agentIcon.isRecycled();
            canvas.drawCircle(w*.8f, h*.78f, w*(hasIcon ? .214f : .117f), paint);
            paint.setColor(Color.rgb(149,244,209));
            canvas.drawCircle(w*.8f, h*.78f, w*(hasIcon ? .19f : .085f), paint);
            if (hasIcon) {
                iconBounds.set(w*.65f,h*.78f-w*.15f,w*.95f,h*.78f+w*.15f);
                iconClip.reset();
                iconClip.addOval(iconBounds, Path.Direction.CW);
                canvas.save();
                canvas.clipPath(iconClip);
                paint.setFilterBitmap(true);
                canvas.drawBitmap(agentIcon, null, iconBounds, paint);
                canvas.restore();
            }
        }
        removeCallbacks(tick);
        if (awake && motionAllowed) {
            long blinkPhase = elapsed % 5400;
            boolean moving = active || wave > 0 || blinkPhase < 300 || (blinkPhase >= 2700 && blinkPhase < 4150);
            if (moving) postInvalidateOnAnimation();
            else postDelayed(tick, (blinkPhase < 2700 ? 2700 : 5400) - blinkPhase);
        }
    }

    private static float pulse(float phase, float peak, float width) {
        float t = Math.max(0, 1 - Math.abs(phase - peak) / width);
        return t * t * (3 - 2 * t);
    }

    private void drawElectricity(Canvas canvas, long elapsed) {
        JoltElectricFrame.fill(elapsed, motionAllowed, sparks);
        electricity.reset();
        for (int index = 0; index < sparks.length; index += 8) {
            electricity.moveTo(sparks[index], sparks[index + 1]);
            electricity.lineTo(sparks[index + 2], sparks[index + 3]);
            electricity.lineTo(sparks[index + 4], sparks[index + 5]);
            electricity.lineTo(sparks[index + 6], sparks[index + 7]);
        }
        paint.setShader(null); paint.setStyle(Paint.Style.STROKE); paint.setStrokeJoin(Paint.Join.ROUND);
        paint.setStrokeCap(Paint.Cap.ROUND); paint.setStrokeWidth(.035f); paint.setColor(Color.argb(105, 139, 242, 255));
        canvas.drawPath(electricity, paint);
        paint.setStrokeWidth(.012f); paint.setColor(Color.rgb(235, 255, 255));
        canvas.drawPath(electricity, paint);
        paint.setStyle(Paint.Style.FILL);
    }

    private void drawSmile(Canvas c, float joy, float beat, float glance) {
        c.save();
        c.translate(0, .057f - .007f * joy);
        c.rotate(-8f - 3f * glance);
        float width = .067f + .014f * joy;
        float depth = .025f + .041f * joy + .006f * beat;
        float curve = .023f - .018f * joy;
        mouth.reset();
        mouth.moveTo(-width, 0);
        mouth.quadTo(0, curve, width, 0);
        mouth.cubicTo(width * .85f, depth, -width * .85f, depth, -width, 0);
        mouth.close();
        paint.setStyle(Paint.Style.FILL_AND_STROKE);
        paint.setStrokeJoin(Paint.Join.ROUND); paint.setStrokeWidth(.013f);
        paint.setShader(smile); c.drawPath(mouth, paint); paint.setShader(null);
        paint.setStyle(Paint.Style.FILL);
        if (joy > .1f) {
            c.clipPath(mouth);
            float lip = depth * .75f;
            paint.setColor(Color.argb((int)(255 * (joy - .1f) / .9f), 255, 136, 168));
            c.drawOval(-.055f, lip - .035f * joy, .049f, lip + .022f, paint);
            paint.setColor(Color.argb((int)(205 * joy), 255, 204, 216));
            c.drawOval(-.027f, lip - .027f * joy, .006f, lip - .020f * joy, paint);
        }
        c.restore();
    }

    private void drawEye(Canvas c, float x, float y, float dx, float dy, float blink) {
        // The eye remains round behind a closing aperture: it never scales flat.
        float opening = Math.max(.04f, Math.min(.88f, blink));
        c.save(); c.translate(x, y);
        paint.setColor(Color.argb(78, 75, 44, 93));
        c.drawOval(-.059f, -.052f * opening - .008f, .059f, .052f * opening + .012f, paint);
        eyeAperture.reset();
        eyeAperture.addOval(-.051f, -.050f * opening, .051f, .050f * opening, Path.Direction.CW);
        c.clipPath(eyeAperture);
        paint.setColor(Color.WHITE); paint.setShader(eye);
        c.drawCircle(0, 0, .051f, paint); paint.setShader(null);
        c.save();
        c.translate(Math.max(-.018f, Math.min(.018f, dx)), Math.max(-.014f, Math.min(.014f, dy)));
        paint.setColor(Color.WHITE); paint.setShader(pupil);
        c.drawCircle(0, 0, .029f, paint); paint.setShader(null);
        paint.setColor(Color.argb(240, 255, 255, 255)); c.drawCircle(-.007f, -.009f, .0065f, paint);
        paint.setColor(Color.argb(125, 226, 204, 216)); c.drawCircle(.008f, .011f, .003f, paint);
        c.restore(); c.restore();
    }
}
