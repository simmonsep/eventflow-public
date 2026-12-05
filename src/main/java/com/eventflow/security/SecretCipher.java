package com.eventflow.security;

import com.eventflow.common.Hashes;
import com.eventflow.config.EventFlowProperties;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Keeps webhook signing secrets out of the database in plaintext.
 *
 * <p>Format: {@code enc:v1:<base64(iv || ciphertext || tag)>}. AES-256-GCM with a random 12-byte
 * IV per encryption, so the same secret produces a different ciphertext every time and a database
 * dump alone is not enough to forge a signature.</p>
 *
 * <p>The master key comes from {@code EVENTFLOW_SECRET_KEY}. When it is absent the instance falls
 * back to a documented development key and says so loudly: that is acceptable on a laptop and
 * nowhere else.</p>
 */
@Component
public class SecretCipher {

    private static final Logger log = LoggerFactory.getLogger(SecretCipher.class);
    private static final String PREFIX = "enc:v1:";
    private static final String DEV_KEY = "eventflow-dev-only-master-key-do-not-use-in-production";
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;

    private final SecretKeySpec key;
    private final SecureRandom random = new SecureRandom();

    public SecretCipher(EventFlowProperties properties) {
        String configured = properties.security() == null ? null : properties.security().secretKey();
        boolean usingDevKey = configured == null || configured.isBlank();
        this.key = new SecretKeySpec(keyMaterial(usingDevKey ? DEV_KEY : configured), "AES");
        if (usingDevKey) {
            log.warn("EVENTFLOW_SECRET_KEY is not set: webhook secrets are encrypted with the "
                    + "development key. Set the variable before running anything outside a laptop.");
        }
    }

    public String encrypt(String plaintext) {
        try {
            byte[] iv = new byte[IV_BYTES];
            random.nextBytes(iv);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
            byte[] ciphertext = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            byte[] payload = new byte[iv.length + ciphertext.length];
            System.arraycopy(iv, 0, payload, 0, iv.length);
            System.arraycopy(ciphertext, 0, payload, iv.length, ciphertext.length);
            return PREFIX + Base64.getEncoder().encodeToString(payload);
        } catch (Exception e) {
            throw new IllegalStateException("Cannot encrypt signing secret", e);
        }
    }

    public String decrypt(String stored) {
        if (stored == null || !stored.startsWith(PREFIX)) {
            throw new IllegalStateException("Stored secret is not in the expected enc:v1 format");
        }
        try {
            byte[] payload = Base64.getDecoder().decode(stored.substring(PREFIX.length()));
            byte[] iv = java.util.Arrays.copyOfRange(payload, 0, IV_BYTES);
            byte[] ciphertext = java.util.Arrays.copyOfRange(payload, IV_BYTES, payload.length);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
            return new String(cipher.doFinal(ciphertext), StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new IllegalStateException("Cannot decrypt signing secret", e);
        }
    }

    /** Accepts a base64 32-byte key; anything else is hashed so a passphrase also works. */
    private static byte[] keyMaterial(String configured) {
        try {
            byte[] decoded = Base64.getDecoder().decode(configured);
            if (decoded.length == 32) {
                return decoded;
            }
        } catch (IllegalArgumentException ignored) {
            // not base64, fall through to hashing
        }
        return Hashes.sha256Bytes(configured.getBytes(StandardCharsets.UTF_8));
    }
}
