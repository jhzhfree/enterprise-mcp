package io.enterprisemcp.security;

import io.enterprisemcp.domain.Models.Actor;
import io.enterprisemcp.domain.Models.IssuedKey;
import io.enterprisemcp.domain.Problem;
import io.enterprisemcp.store.PublisherStore;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.HexFormat;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class Credentials {
    private static final Pattern KEY = Pattern.compile("emp_([a-f0-9]{32})\\.([A-Za-z0-9_-]{43})");
    private static final SecureRandom RANDOM = new SecureRandom();

    private final PublisherStore store;
    private final byte[] pepper;

    public Credentials(PublisherStore store, @Value("${EMP_KEY_PEPPER}") String pepper) {
        this.store = store;
        this.pepper = secretBytes(pepper);
    }

    public Actor authenticate(String authorization) {
        if (authorization == null || !authorization.regionMatches(true, 0, "Bearer ", 0, 7)) {
            throw unauthorized();
        }
        var matcher = KEY.matcher(authorization.substring(7));
        if (!matcher.matches()) {
            throw unauthorized();
        }
        PublisherStore.Credential key = store.credential(matcher.group(1));
        byte[] expected = key == null ? new byte[32] : key.digest();
        boolean matches = MessageDigest.isEqual(expected, digest("key", matcher.group()));
        if (!matches || key == null) {
            throw unauthorized();
        }
        return key.actor();
    }

    public IssuedKey issue(String tenant, String subject, int days) {
        byte[] idBytes = new byte[16];
        byte[] secretBytes = new byte[32];
        RANDOM.nextBytes(idBytes);
        RANDOM.nextBytes(secretBytes);
        String id = HexFormat.of().formatHex(idBytes);
        String secret = "emp_" + id + "." + base64(secretBytes);
        Instant expiresAt = Instant.now().plus(days, ChronoUnit.DAYS).truncatedTo(ChronoUnit.MICROS);
        store.insertKey(id, tenant, subject, digest("key", secret), expiresAt);
        return new IssuedKey(id, secret, expiresAt);
    }

    public void bootstrap(String tenant, String subject, String secret, Instant expiry) {
        var matcher = KEY.matcher(secret);
        if (!matcher.matches()) {
            throw new IllegalStateException("Invalid bootstrap credential format");
        }
        store.bootstrapKey(matcher.group(1), tenant, subject, digest("key", secret), expiry);
    }

    public byte[] digest(String purpose, String value) {
        return hmac(pepper, purpose + ":" + value);
    }

    public static byte[] hmac(byte[] key, String message) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(message.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Could not calculate HMAC", e);
        }
    }

    public static String base64(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    public static byte[] secretBytes(String value) {
        try {
            byte[] bytes = Base64.getUrlDecoder().decode(value);
            if (bytes.length != 32) {
                throw new IllegalArgumentException();
            }
            return bytes;
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("Expected a base64url-encoded 32-byte secret");
        }
    }

    private static Problem unauthorized() {
        return new Problem(401, "UNAUTHORIZED", "A valid API key is required.");
    }
}
