package chat.dclaze.tether.browser;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/** Private short-lived records. Pending invitations and update continuations use separate keys. */
final class PendingAgentInvitationStore {
    private final String alias;
    private final SharedPreferences preferences;

    PendingAgentInvitationStore(Context context) {
        this(context, false);
    }

    PendingAgentInvitationStore(Context context, boolean update) {
        alias = update ? "tether-agent-update-v1" : "tether-agent-pending-invitation-v1";
        preferences = context.getSharedPreferences(update ? "agentUpdateRoom" : "agentPendingInvitation", Context.MODE_PRIVATE);
    }

    private SecretKey key(boolean create) throws Exception {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        if (store.containsAlias(alias)) return (SecretKey) store.getKey(alias, null);
        if (!create) return null;
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256).build());
        return generator.generateKey();
    }

    JSONObject read() {
        String encoded = preferences.getString("pending", null);
        if (encoded == null) return null;
        try {
            byte[] bytes = Base64.decode(encoded, Base64.NO_WRAP);
            if (bytes.length < 29 || bytes.length > 4096) throw new IllegalArgumentException();
            SecretKey key = key(false);
            if (key == null) throw new IllegalStateException();
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, bytes, 0, 12));
            return new JSONObject(new String(cipher.doFinal(bytes, 12, bytes.length - 12), StandardCharsets.UTF_8));
        } catch (Exception unreadable) { clear(); return null; }
    }

    boolean write(JSONObject invitation) {
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key(true));
            byte[] iv = cipher.getIV();
            if (iv.length != 12) return false;
            byte[] encrypted = cipher.doFinal(invitation.toString().getBytes(StandardCharsets.UTF_8));
            byte[] bytes = new byte[iv.length + encrypted.length];
            System.arraycopy(iv, 0, bytes, 0, iv.length);
            System.arraycopy(encrypted, 0, bytes, iv.length, encrypted.length);
            return preferences.edit().putString("pending", Base64.encodeToString(bytes, Base64.NO_WRAP)).commit();
        } catch (Exception unavailable) { return false; }
    }

    void clear() {
        // Either successful deletion invalidates the saved invitation, even across process death.
        try { KeyStore store = KeyStore.getInstance("AndroidKeyStore"); store.load(null); store.deleteEntry(alias); }
        catch (Exception ignored) { }
        preferences.edit().remove("pending").commit();
    }
}
