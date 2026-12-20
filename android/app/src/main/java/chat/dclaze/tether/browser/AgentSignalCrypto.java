package chat.dclaze.tether.browser;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

final class AgentSignalCrypto {
    static final class Sealed {
        final String iv;
        final String ciphertext;
        Sealed(String iv, String ciphertext) { this.iv = iv; this.ciphertext = ciphertext; }
    }

    private static final SecureRandom RANDOM = new SecureRandom();

    static String newKey() {
        byte[] key = new byte[32];
        RANDOM.nextBytes(key);
        return encode(key);
    }

    static Sealed seal(String secret, String room, long expires, String type, String envelope) throws Exception {
        byte[] plaintext = envelope.getBytes(StandardCharsets.UTF_8);
        if (plaintext.length > 12384) throw new IllegalArgumentException("Envelope too large");
        byte[] iv = new byte[12];
        RANDOM.nextBytes(iv);
        Cipher cipher = cipher(Cipher.ENCRYPT_MODE, secret, room, expires, type, iv);
        return new Sealed(encode(iv), encode(cipher.doFinal(plaintext)));
    }

    static String open(String secret, String room, long expires, String type, String encodedIv, String encodedCiphertext) throws Exception {
        byte[] iv = decode(encodedIv), ciphertext = decode(encodedCiphertext);
        if (iv.length != 12 || ciphertext.length < 16 || ciphertext.length > 12400) throw new IllegalArgumentException("Invalid signal");
        Cipher cipher = cipher(Cipher.DECRYPT_MODE, secret, room, expires, type, iv);
        return new String(cipher.doFinal(ciphertext), StandardCharsets.UTF_8);
    }

    private static Cipher cipher(int mode, String secret, String room, long expires, String type, byte[] iv) throws Exception {
        if (room == null || !room.matches("[A-Za-z0-9_-]{22}") || expires <= System.currentTimeMillis() || !("offer".equals(type) || "answer".equals(type) || "harness".equals(type))) throw new IllegalArgumentException("Invalid context");
        byte[] key = decode(secret);
        if (key.length != 32) throw new IllegalArgumentException("Invalid key");
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv));
        String context = "[\"tether-rendezvous-v1\",\"" + room + "\"," + expires + ",\"" + type + "\"]";
        cipher.updateAAD(context.getBytes(StandardCharsets.UTF_8));
        return cipher;
    }

    private static String encode(byte[] bytes) { return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes); }
    private static byte[] decode(String value) {
        if (value == null || !value.matches("[A-Za-z0-9_-]+")) throw new IllegalArgumentException("Invalid base64url");
        return Base64.getUrlDecoder().decode(value);
    }
}
