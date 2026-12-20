package chat.dclaze.tether.browser;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.test.InstrumentationTestCase;

@SuppressWarnings("deprecation")
public class JoltLauncherIconTest extends InstrumentationTestCase {
    public void testJoltLauncherIconHasTransparentBackground() {
        Context context = getInstrumentation().getTargetContext();
        Drawable icon = context.getApplicationInfo().loadIcon(context.getPackageManager());
        Bitmap bitmap = Bitmap.createBitmap(108, 108, Bitmap.Config.ARGB_8888);
        icon.setBounds(0, 0, bitmap.getWidth(), bitmap.getHeight());
        icon.draw(new Canvas(bitmap));

        assertEquals("icon corner must be transparent", 0, Color.alpha(bitmap.getPixel(4, 4)));
        assertEquals("space beside Jolt must be transparent", 0, Color.alpha(bitmap.getPixel(4, 54)));
        assertEquals("space below Jolt must be transparent", 0, Color.alpha(bitmap.getPixel(54, 104)));
        assertEquals("Jolt's body must remain lavender", Color.rgb(184, 123, 204), bitmap.getPixel(54, 50));
    }
}
