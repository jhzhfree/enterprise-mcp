package io.enterprisemcp.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import io.enterprisemcp.config.JsonSupport;
import io.enterprisemcp.domain.Problem;
import io.enterprisemcp.security.Credentials;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.UUID;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
class WritePayloads {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int NONCE_BYTES = 12;
    private final SecretKeySpec key;
    private final byte[] operationKey;
    private final JsonSupport json;
    private final boolean enabled;

    WritePayloads(JsonSupport json, @Value("${EMP_ENABLE_WRITES:false}") boolean enabled,
                  @Value("${EMP_WRITE_DATA_KEY:}") String secret) {
        this.json = json;
        this.enabled = enabled;
        if (enabled && secret.isBlank()) {
            throw new IllegalStateException("Approved writes require EMP_WRITE_DATA_KEY");
        }
        byte[] master = secret.isBlank() ? null : Credentials.secretBytes(secret);
        this.key = master == null ? null : new SecretKeySpec(Credentials.hmac(master, "emp:write-data:v1"), "AES");
        this.operationKey = master == null ? null : Credentials.hmac(master, "emp:write-ids:v1");
    }

    void requireEnabled() {
        if (!enabled) {
            throw Problem.missing();
        }
    }

    String operationId(String tenant, String service, String subject, String requestKey) {
        byte[] digest = Credentials.hmac(operationKey, String.join("/", tenant, service, subject, requestKey));
        ByteBuffer uuid = ByteBuffer.wrap(digest);
        long versioned = (uuid.getLong() & 0xffffffffffff0fffL) | 0x8000L;
        long variant = (uuid.getLong() & 0x3fffffffffffffffL) | 0x8000000000000000L;
        return new UUID(versioned, variant).toString();
    }

    byte[] seal(String tenant, String service, String id, String purpose, JsonNode value) {
        byte[] nonce = new byte[NONCE_BYTES];
        RANDOM.nextBytes(nonce);
        byte[] encrypted = apply(Cipher.ENCRYPT_MODE, tenant, service, id, purpose, nonce,
                json.write(value).getBytes(StandardCharsets.UTF_8));
        byte[] payload = Arrays.copyOf(nonce, nonce.length + encrypted.length);
        System.arraycopy(encrypted, 0, payload, nonce.length, encrypted.length);
        return payload;
    }

    JsonNode open(String tenant, String service, String id, String purpose, byte[] payload) {
        byte[] clear = apply(Cipher.DECRYPT_MODE, tenant, service, id, purpose, Arrays.copyOf(payload, NONCE_BYTES),
                Arrays.copyOfRange(payload, NONCE_BYTES, payload.length));
        return json.stored(new String(clear, StandardCharsets.UTF_8), JsonNode.class);
    }

    private byte[] apply(int mode, String tenant, String service, String id, String purpose, byte[] nonce, byte[] value) {
        if (key == null) {
            throw new Problem(503, "WRITE_KEY_UNAVAILABLE", "The workflow encryption key is unavailable.");
        }
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(mode, key, new GCMParameterSpec(128, nonce));
            cipher.updateAAD(String.join("/", tenant, service, id, purpose).getBytes(StandardCharsets.UTF_8));
            return cipher.doFinal(value);
        } catch (GeneralSecurityException e) {
            throw new Problem(503, "WRITE_DATA_UNAVAILABLE", "The workflow data could not be authenticated.");
        }
    }
}
