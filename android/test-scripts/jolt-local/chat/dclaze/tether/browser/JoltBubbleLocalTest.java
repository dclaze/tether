package chat.dclaze.tether.browser;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.view.View;
import android.widget.TextView;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, manifest = Config.NONE)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class JoltBubbleLocalTest {
    @Test public void bubbleRendersVettedPromptAndAction() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        JoltSpeechBubble bubble = new JoltSpeechBubble(context, JoltPrompt.CONNECTION_REVIEW);
        int width = Math.round(208 * context.getResources().getDisplayMetrics().density);
        bubble.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        bubble.layout(0, 0, width, bubble.getMeasuredHeight());
        assertEquals("Review connection request?", ((TextView)bubble.getChildAt(0)).getText().toString());
        assertEquals("Tap to open tether", ((TextView)bubble.getChildAt(1)).getText().toString());
        assertTrue(bubble.getMeasuredHeight() > 0);
        Bitmap bitmap = Bitmap.createBitmap(width, bubble.getMeasuredHeight(), Bitmap.Config.ARGB_8888);
        bubble.draw(new Canvas(bitmap));
        assertNotEquals(0, bitmap.getPixel(width / 2, bitmap.getHeight() / 2));
    }
}
