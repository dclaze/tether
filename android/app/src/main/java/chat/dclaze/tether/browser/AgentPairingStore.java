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
    private static final String UNRESOLVED = "tether-agent-revoke-unresolved-v1";
    private static JSONObject emergencyRevocation;
    private static Boolean unresolvedMarker;
    private final SharedPreferences preferences;

    AgentPairingStore(Context context) {
        this(context.getSharedPreferences("agentPairing", Context.MODE_PRIVATE));
    }

    AgentPairingStore(SharedPreferences preferences) { this.preferences = preferences; }

    JSONObject read() {
        if (hasPendingRevocation()) return null;
        JSONObject value = readEncrypted();
        return value != null && !value.optBoolean("revocationPending") ? value : null;
    }

    boolean hasPendingRevocation() {
        return preferences.getBoolean("revocationPending", false) || hasUnresolvedRevocation();
    }

    boolean hasUnresolvedRevocation() {
        if (emergencyRevocation != null) return true;
        if (unresolvedMarker == null) {
            try { KeyStore store = KeyStore.getInstance("AndroidKeyStore"); store.load(null); unresolvedMarker = store.containsAlias(UNRESOLVED); }
            catch (Exception ignored) { return false; }
        }
        return unresolvedMarker;
    }

    JSONObject readPendingRevocation() {
        if (!hasPendingRevocation()) return null;
        return emergencyRevocation != null ? emergencyRevocation : readEncrypted();
    }

    void failClosedRevocation(JSONObject grant) {
        // Storage failure must never allow the previously saved grant to resume.
        // Retain the minimum broker credential in memory for a best-effort retry.
        try {
            emergencyRevocation = new JSONObject().put("origin", grant.getString("origin"))
                .put("pairId", grant.getString("pairId")).put("phoneToken", grant.getString("phoneToken"))
                .put("revocationPending", true);
        } catch (Exception invalid) { emergencyRevocation = grant; }
        unresolvedMarker = true;
        try { generateKey(UNRESOLVED); } catch (Exception ignored) { }
        destroyKey(ALIAS);
    }

    boolean markRevocationPending(JSONObject grant) {
        try {
            JSONObject tombstone = new JSONObject().put("origin", grant.getString("origin"))
                .put("pairId", grant.getString("pairId")).put("phoneToken", grant.getString("phoneToken"))
                .put("revocationPending", true);
            if (writeEncrypted(tombstone, true)) return true;
        } catch (Exception unavailable) { }
        // Preserve the original encrypted credential for DELETE if redaction fails.
        // The separate flag prevents it from ever being loaded as actionable consent.
        return preferences.edit().putBoolean("revocationPending", true).commit();
    }

    private JSONObject readEncrypted() {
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
        return !hasPendingRevocation() && writeEncrypted(pairing, false);
    }

    private boolean writeEncrypted(JSONObject pairing, boolean revoking) {
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, secretKey(true));
            byte[] iv = cipher.getIV();
            if (iv.length != 12) return false;
            byte[] encrypted = cipher.doFinal(pairing.toString().getBytes(StandardCharsets.UTF_8));
            byte[] bytes = new byte[iv.length + encrypted.length];
            System.arraycopy(iv, 0, bytes, 0, iv.length);
            System.arraycopy(encrypted, 0, bytes, iv.length, encrypted.length);
            return preferences.edit().putString("pairing", Base64.encodeToString(bytes, Base64.NO_WRAP))
                .putBoolean("revocationPending", revoking).commit();
        } catch (Exception unavailable) { return false; }
    }

    void clear() {
        // Destroy the key as well as the ciphertext so a failed preference write cannot restore consent.
        destroyKey(ALIAS);
        destroyKey(UNRESOLVED);
        emergencyRevocation = null;
        unresolvedMarker = false;
        preferences.edit().remove("pairing").remove("revocationPending").commit();
    }

    private static SecretKey secretKey(boolean create) throws Exception {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        if (store.containsAlias(ALIAS)) return (SecretKey) store.getKey(ALIAS, null);
        if (!create) return null;
        return generateKey(ALIAS);
    }

    private static void destroyKey(String alias) {
        try { KeyStore store = KeyStore.getInstance("AndroidKeyStore"); store.load(null); store.deleteEntry(alias); }
        catch (Exception ignored) { }
    }

    private static SecretKey generateKey(String alias) throws Exception {
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256).build());
        return generator.generateKey();
    }
}
