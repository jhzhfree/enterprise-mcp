package io.enterprisemcp.runtime;

import io.enterprisemcp.config.JsonSupport;
import io.enterprisemcp.domain.Models.Kind;
import io.enterprisemcp.domain.Problem;
import io.enterprisemcp.runtime.RuntimeSnapshot.View;
import io.enterprisemcp.security.Credentials;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import org.springframework.stereotype.Component;

@Component
class Cursors {
    private final Credentials credentials;
    private final JsonSupport json;

    Cursors(Credentials credentials, JsonSupport json) {
        this.credentials = credentials;
        this.json = json;
    }

    String encode(View view, Kind kind, List<String> visible, int index) {
        String payload = Credentials.base64((index + ":" + (Instant.now().getEpochSecond() + 300))
                .getBytes(StandardCharsets.US_ASCII));
        return payload + "." + Credentials.base64(signature(view, kind, visible, payload));
    }

    int decode(View view, Kind kind, List<String> visible, String cursor) {
        if (cursor == null) {
            return 0;
        }
        try {
            if (cursor.length() > 128) {
                throw invalid();
            }
            String[] token = cursor.split("\\.", -1);
            if (token.length != 2) {
                throw invalid();
            }
            var decoder = Base64.getUrlDecoder();
            byte[] actual = decoder.decode(token[1]);
            if (!MessageDigest.isEqual(actual, signature(view, kind, visible, token[0]))) {
                throw invalid();
            }
            String[] fields = new String(decoder.decode(token[0]), StandardCharsets.US_ASCII).split(":");
            int index = Integer.parseInt(fields[0]);
            if (index <= 0 || index > 100 || Long.parseLong(fields[1]) < Instant.now().getEpochSecond()) {
                throw invalid();
            }
            return index;
        } catch (IllegalArgumentException | ArrayIndexOutOfBoundsException e) {
            throw invalid();
        }
    }

    private byte[] signature(View view, Kind kind, List<String> visible, String payload) {
        return credentials.digest("cursor", json.write(List.of(view.tenant(), view.actor().subject(), view.slug(),
                view.releaseId(), view.pointer().activationEpoch(), view.pointer().policyEpoch(), kind, visible, payload)));
    }

    private static Problem invalid() {
        return new Problem(422, "INVALID_CURSOR", "The discovery cursor is invalid or stale. Restart discovery.");
    }
}
