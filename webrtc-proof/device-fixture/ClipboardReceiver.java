package org.tether.test.clipboard;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.os.Bundle;
import android.widget.TextView;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;

/** Networkless, emulator-only clipboard capture; private output is read with adb run-as. */
public final class ClipboardReceiver extends Activity {
    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        TextView text = new TextView(this);
        text.setText("Tether isolated clipboard receiver");
        setContentView(text);
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (!focused) return;
        ClipboardManager clipboard = getSystemService(ClipboardManager.class);
        ClipData clip = clipboard.getPrimaryClip();
        if (clip == null || clip.getItemCount() != 1 || clip.getItemAt(0).getText() == null) return;
        byte[] bytes = clip.getItemAt(0).getText().toString().getBytes(StandardCharsets.UTF_8);
        if (bytes.length == 0 || bytes.length > 16384) return;
        try (FileOutputStream output = openFileOutput("invitation", MODE_PRIVATE)) {
            output.write(bytes);
            clipboard.clearPrimaryClip();
        } catch (Exception failure) { deleteFile("invitation"); }
    }
}
