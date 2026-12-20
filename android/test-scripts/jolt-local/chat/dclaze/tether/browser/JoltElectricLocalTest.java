package chat.dclaze.tether.browser;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import java.lang.reflect.Field;
import java.time.Duration;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowSystemClock;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, manifest = Config.NONE, shadows = JoltElectricLocalTest.ShadowJoltCore.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class JoltElectricLocalTest {
    @Implements(value = JoltCore.class, isInAndroidSdk = false)
    public static class ShadowJoltCore {
        @Implementation protected static void __staticInitializer__() {}
        @Implementation protected static void grains(float[] out) {}
        @Implementation protected static void frame(float[] out, float seconds, float tiltX, float tiltY, float energy) {
            for (int index = 0; index < 72; index++) {
                double angle = index * Math.PI * 2 / 72;
                out[index * 2] = .5f + .36f * (float)Math.cos(angle);
                out[index * 2 + 1] = .5f + .36f * (float)Math.sin(angle);
            }
            out[146] = 1;
        }
    }

    @Test public void updatingDrawsAnimatedElectricity() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        JoltView jolt = new JoltView(context);
        Field material = JoltView.class.getDeclaredField("clayMaterial");
        material.setAccessible(true); material.set(jolt, null);
        Field motion = JoltView.class.getDeclaredField("motionAllowed");
        motion.setAccessible(true); motion.setBoolean(jolt, true);
        jolt.layout(0, 0, 256, 256);
        Bitmap normal = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888);
        Bitmap first = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888);
        Bitmap second = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888);
        jolt.draw(new Canvas(normal));
        jolt.setUpdating(true);
        jolt.draw(new Canvas(first));
        ShadowSystemClock.advanceBy(Duration.ofMillis(280));
        jolt.draw(new Canvas(second));
        assertFalse(normal.sameAs(first));
        assertFalse(first.sameAs(second));
    }

    @Test public void previewFloatingContrastAddsRimAndSurvivesUpdate() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        JoltView jolt = new JoltView(context);
        Field material = JoltView.class.getDeclaredField("clayMaterial");
        material.setAccessible(true); material.set(jolt, null);
        Field motion = JoltView.class.getDeclaredField("motionAllowed");
        motion.setAccessible(true); motion.setBoolean(jolt, false);
        jolt.layout(0, 0, 256, 256);
        Bitmap plain = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888);
        Bitmap contrasted = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888);
        Bitmap restored = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888);
        jolt.draw(new Canvas(plain));
        jolt.setFloatingContrast(true);
        jolt.draw(new Canvas(contrasted));
        assertTrue("floating contrast must add pixels outside the body", visiblePixels(contrasted) > visiblePixels(plain));
        jolt.setUpdating(true);
        jolt.setUpdating(false);
        jolt.draw(new Canvas(restored));
        assertTrue("ending the update must retain floating contrast", contrasted.sameAs(restored));
    }

    private int visiblePixels(Bitmap bitmap) {
        int count = 0;
        for (int row = 0; row < bitmap.getHeight(); row++) {
            for (int column = 0; column < bitmap.getWidth(); column++) {
                if ((bitmap.getPixel(column, row) >>> 24) != 0) count++;
            }
        }
        return count;
    }
}
