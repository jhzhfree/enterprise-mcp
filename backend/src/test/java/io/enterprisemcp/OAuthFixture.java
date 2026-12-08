package io.enterprisemcp;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.ECDSASigner;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.ECKeyGenerator;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import io.enterprisemcp.security.Credentials;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;

final class OAuthFixture {
    static final String ORIGIN = "https://publisher.example.test";
    static final String ISSUER = "https://idp.example.test/realms/acme";
    static final String DPOP_ISSUER = "https://idp.example.test/realms/proof";
    private final RSAKey signer;
    final String configPath;
    final String writeDataKey;

    OAuthFixture() {
        try {
            signer = new RSAKeyGenerator(2048).keyID("issuer-1").generate();
            Path dir = Files.createTempDirectory("emp-identity-");
            dir.toFile().deleteOnExit();
            Path jwks = Files.writeString(dir.resolve("jwks.json"), new JWKSet(signer.toPublicJWK()).toString());
            jwks.toFile().deleteOnExit();
            Path config = dir.resolve("issuers.json");
            config.toFile().deleteOnExit();
            new ObjectMapper().writeValue(config.toFile(), List.of(
                    Map.of("tenant", "acme", "issuer", ISSUER, "jwksFile", jwks.toString(),
                            "requireDpop", false, "clientIds", List.of("test-mcp", "employee-alice", "employee-bob", "employee-alternate")),
                    Map.of("tenant", "acme", "issuer", DPOP_ISSUER, "jwksFile", jwks.toString(),
                            "requireDpop", true, "clientIds", List.of("test-mcp"))));
            configPath = config.toString();
            byte[] key = new byte[32];
            new SecureRandom().nextBytes(key);
            writeDataKey = Credentials.base64(key);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    ECKey proofKey() throws Exception {
        return new ECKeyGenerator(Curve.P_256).generate();
    }

    String access(String issuer, String subject, String audience, String scope, ECKey proof, String type, int expiresIn)
            throws Exception {
        return accessForClient(issuer, subject, audience, scope, proof, type, expiresIn, "test-mcp");
    }

    String accessForClient(String issuer, String subject, String audience, String scope, ECKey proof, String type,
                           int expiresIn, String clientId) throws Exception {
        Instant now = Instant.now();
        var claims = new JWTClaimsSet.Builder().issuer(issuer).subject(subject).audience(audience)
                .issueTime(Date.from(now.minusSeconds(10))).expirationTime(Date.from(now.plusSeconds(expiresIn)))
                .jwtID(UUID.randomUUID().toString()).claim("client_id", clientId).claim("scope", scope);
        if (proof != null) {
            claims.claim("cnf", Map.of("jkt", proof.computeThumbprint().toString()));
        }
        var jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).type(new JOSEObjectType(type)).keyID(signer.getKeyID()).build(),
                claims.build());
        jwt.sign(new RSASSASigner(signer));
        return jwt.serialize();
    }

    String proof(ECKey signer, String token, String method, String target) throws Exception {
        String ath = Credentials.base64(MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.US_ASCII)));
        var header = new JWSHeader.Builder(JWSAlgorithm.ES256).type(new JOSEObjectType("dpop+jwt"))
                .jwk(signer.toPublicJWK()).build();
        var jwt = new SignedJWT(header, new JWTClaimsSet.Builder().claim("htm", method).claim("htu", target)
                .claim("ath", ath).jwtID(UUID.randomUUID().toString()).issueTime(Date.from(Instant.now())).build());
        jwt.sign(new ECDSASigner(signer));
        return jwt.serialize();
    }
}
