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

/** One owner-approved pairing, encrypted with an app-private Android Keystore key. */
final class AgentPairingStore {
    private static final String ALIAS = "tether-agent-pairing-v1";
    private final SharedPreferences preferences;

    AgentPairingStore(Context context) {
        preferences = context.getSharedPreferences("agentPairing", Context.MODE_PRIVATE);
    }

    JSONObject read() {
        String encoded = preferences.getString("pairing", null);
        if (encoded == null) return null;
        try {
            byte[] bytes = Base64.decode(encoded, Base64.NO_WRAP);
            if (bytes.length < 29 || bytes.length > 8192) return null;
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            SecretKey key = secretKey(false);
            if (key == null) return null;
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, bytes, 0, 12));
            return new JSONObject(new String(cipher.doFinal(bytes, 12, bytes.length - 12), StandardCharsets.UTF_8));
        } catch (Exception unreadable) { return null; }
    }

    boolean write(JSONObject pairing) {
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, secretKey(true));
            byte[] iv = cipher.getIV();
            if (iv.length != 12) return false;
            byte[] encrypted = cipher.doFinal(pairing.toString().getBytes(StandardCharsets.UTF_8));
            byte[] bytes = new byte[iv.length + encrypted.length];
            System.arraycopy(iv, 0, bytes, 0, iv.length);
            System.arraycopy(encrypted, 0, bytes, iv.length, encrypted.length);
            return preferences.edit().putString("pairing", Base64.encodeToString(bytes, Base64.NO_WRAP)).commit();
        } catch (Exception unavailable) { return false; }
    }

    void clear() {
        // Destroy the key as well as the ciphertext so a failed preference write cannot restore consent.
        try { KeyStore store = KeyStore.getInstance("AndroidKeyStore"); store.load(null); store.deleteEntry(ALIAS); }
        catch (Exception ignored) { }
        preferences.edit().remove("pairing").commit();
    }

    private static SecretKey secretKey(boolean create) throws Exception {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        if (store.containsAlias(ALIAS)) return (SecretKey) store.getKey(ALIAS, null);
        if (!create) return null;
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256).build());
        return generator.generateKey();
    }
}
