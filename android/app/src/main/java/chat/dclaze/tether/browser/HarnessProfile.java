package chat.dclaze.tether.browser;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.Base64;
import org.json.JSONObject;

/** Self-reported display metadata, never used to authorize a peer. */
final class HarnessProfile {
    final String name;
    final Bitmap avatar;
    final String sessionUrl;
    final String sessionId;

    private HarnessProfile(String name, Bitmap avatar, String sessionUrl, String sessionId) {
        this.name = name;
        this.avatar = avatar;
        this.sessionUrl = sessionUrl;
        this.sessionId = sessionId;
    }

    static String sessionUrl(String value) {
        if (value == null) return null;
        return value.matches("(?:codex://threads/|https://chatgpt\\.com/c/)[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}") ? value : null;
    }

    static HarnessProfile read(JSONObject sealed, String key, String room, long deadline) {
        if (sealed == null || key == null) return null;
        try {
            if (sealed.length() != 2 || sealed.getString("ciphertext").length() > 11500) return null;
            return parse(new JSONObject(AgentSignalCrypto.open(key, room, deadline, "harness", sealed.getString("iv"), sealed.getString("ciphertext"))));
        } catch (Exception invalid) { return null; }
    }

    static HarnessProfile parse(JSONObject value) {
        if (value == null) return null;
        String name = value.optString("name", "");
        if (!name.matches("[\\p{L}\\p{N} ._'\\-]{1,40}")) name = "Agent";
        Bitmap bitmap = null;
        String encoded = value.optString("avatar", "");
        if (encoded.length() <= 8192 && encoded.matches("[A-Za-z0-9+/]+={0,2}")) {
            try {
                byte[] bytes = Base64.decode(encoded, Base64.NO_WRAP);
                BitmapFactory.Options bounds = new BitmapFactory.Options();
                bounds.inJustDecodeBounds = true;
                if (bytes.length <= 6144) {
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.length, bounds);
                    if ("image/png".equals(bounds.outMimeType) && bounds.outWidth > 0 && bounds.outWidth <= 128 && bounds.outHeight > 0 && bounds.outHeight <= 128) {
                        bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
                    }
                }
            } catch (RuntimeException malformed) { /* Safe generic avatar. */ }
        }
        String url = sessionUrl(value.optString("sessionUrl", null));
        String id = value.optString("sessionId", "");
        if (!id.matches("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")) id = null;
        if (url != null) {
            String urlId = url.substring(url.length() - 36);
            if (id != null && !urlId.equalsIgnoreCase(id)) id = null;
            if (id == null) id = urlId;
        }
        return new HarnessProfile(name, bitmap, url, id);
    }
}
