package io.enterprisemcp.runtime;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.enterprisemcp.config.JsonSupport;
import io.enterprisemcp.domain.Models.Actor;
import io.enterprisemcp.security.Credentials;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.time.Instant;
import java.util.Base64;

final class IdentityAssertion {
    static final String HEADER = "X-EMP-Assertion";

    record Claims(String tenant, String subject, String audience, String asset, long issuedAt, long expiresAt,
                  @JsonInclude(JsonInclude.Include.NON_NULL) String operationId,
                  @JsonInclude(JsonInclude.Include.NON_NULL) String bodySha256,
                  @JsonInclude(JsonInclude.Include.NON_NULL) String executionAccount) {}

    static String sign(JsonSupport json, byte[] key, Actor actor, String operation, String asset, String operationId,
                       String bodySha256, String executionAccount) {
        long now = Instant.now().getEpochSecond();
        String payload = Credentials.base64(json.write(
                new Claims(actor.tenant(), actor.subject(), operation, asset, now, now + 15, operationId, bodySha256, executionAccount))
                .getBytes(StandardCharsets.UTF_8));
        return payload + "." + Credentials.base64(Credentials.hmac(key, "upstream:" + payload));
    }

    static Claims verify(ObjectMapper mapper, byte[] key, String assertion, String expectedAudience, String asset) {
        if (assertion == null || assertion.length() > 2048) {
            return null;
        }
        String[] parts = assertion.split("\\.", -1);
        if (parts.length != 2) {
            return null;
        }
        try {
            var decoder = Base64.getUrlDecoder();
            if (!MessageDigest.isEqual(Credentials.hmac(key, "upstream:" + parts[0]), decoder.decode(parts[1]))) {
                return null;
            }
            Claims claims = mapper.readValue(decoder.decode(parts[0]), Claims.class);
            long now = Instant.now().getEpochSecond();
            return expectedAudience.equals(claims.audience()) && asset.equals(claims.asset())
                    && claims.subject() != null && claims.issuedAt() <= now + 2
                    && claims.expiresAt() >= now && claims.expiresAt() - claims.issuedAt() == 15 ? claims : null;
        } catch (Exception e) {
            return null;
        }
    }

    static String bodyHash(byte[] body) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body));
        } catch (NoSuchAlgorithmException exc) {
            throw new IllegalStateException("SHA-256 is unavailable", exc);
        }
    }

    private IdentityAssertion() {}
}
