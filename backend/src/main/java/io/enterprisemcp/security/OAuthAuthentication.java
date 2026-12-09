package io.enterprisemcp.security;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.crypto.ECDSAVerifier;
import com.nimbusds.jose.crypto.RSASSAVerifier;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import io.enterprisemcp.config.PublicEndpoints;
import io.enterprisemcp.config.PublicEndpoints.McpRoute;
import io.enterprisemcp.domain.Models.Actor;
import io.enterprisemcp.domain.Models.WorkloadPrincipal;
import io.enterprisemcp.domain.Problem;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.ParseException;
import java.time.Clock;
import java.time.Instant;
import java.util.Arrays;
import java.util.Map;
import org.springframework.stereotype.Component;

@Component
public class OAuthAuthentication {
    public static final String MCP_SCOPE = "mcp:access";
    static final String MANAGEMENT_SCOPE = "emp:admin";
    private static final int MAX_JWT_LENGTH = 8192;
    private static final long PROOF_SECONDS = 60;
    private static final long CLOCK_SKEW = 5;

    private final OAuthAuthorities authorities;
    private final ExternalIdentities identities;
    private final PublicEndpoints endpoints;
    private final Clock clock;

    OAuthAuthentication(OAuthAuthorities authorities, ExternalIdentities identities, PublicEndpoints endpoints, Clock clock) {
        this.authorities = authorities;
        this.identities = identities;
        this.endpoints = endpoints;
        this.clock = clock;
    }

    record Authenticated(Actor actor, WorkloadPrincipal workload, String workloadGeneration) {}

    Authenticated authenticate(String authorization, String proof, String method, String path, McpRoute route) {
        boolean dpop = scheme(authorization, "DPoP ");
        if (!dpop && !scheme(authorization, "Bearer ")) {
            throw invalidToken();
        }
        String encoded = authorization.substring(dpop ? 5 : 7);
        try {
            SignedJWT token = jwt(encoded);
            JWTClaimsSet claims = token.getJWTClaimsSet();
            OAuthAuthorities.Authority authority = authorities.find(claims.getIssuer());
            var header = token.getHeader();
            if (authority == null || (route != null && !route.tenant().equals(authority.tenant()))
                    || !JWSAlgorithm.RS256.equals(header.getAlgorithm())
                    || header.getType() == null || !"at+jwt".equalsIgnoreCase(header.getType().toString())
                    || header.getKeyID() == null || header.getKeyID().length() > 128) {
                throw invalidToken();
            }
            var key = authority.verificationKey(header.getKeyID());
            if (key == null || !token.verify(new RSASSAVerifier(key))) {
                throw invalidToken();
            }
            checkClaims(claims, authority, route);
            String clientId = claims.getStringClaim("client_id");
            boolean workloadSubject = claims.getSubject().equals(clientId);
            boolean managed = !authority.allowedClient(clientId);
            if (managed && (route == null || !workloadSubject || !authority.managesWorkload(clientId)
                    || !"workload".equals(claims.getStringClaim("subject_type")))) {
                throw invalidToken();
            }
            checkScope(claims, route);
            Object confirmation = claims.getClaim("cnf");
            if (authority.requiresProof() || confirmation != null || dpop || proof != null) {
                if (!dpop || !(confirmation instanceof Map<?, ?> cnf) || !(cnf.get("jkt") instanceof String thumbprint)) {
                    throw invalidToken();
                }
                verifyProof(proof, encoded, method, endpoints.url(path), thumbprint);
            }
            Actor actor = managed ? identities.managedActor(authority.tenant(), authority.issuer(), clientId)
                    : identities.actor(authority.tenant(), authority.issuer(), claims.getSubject());
            if (actor == null) {
                throw invalidToken();
            }
            WorkloadPrincipal workload = workloadSubject
                    ? new WorkloadPrincipal(authority.issuer(), claims.getSubject()) : null;
            String generation = null;
            if (route != null && authority.requiresWorkloadStatus()) {
                if (workload == null || !"workload".equals(claims.getStringClaim("subject_type"))) {
                    throw invalidToken();
                }
                var state = authority.workloadState(workload.clientId());
                if (!state.active() || state.generation() == null
                        || !state.generation().equals(claims.getStringClaim("workload_generation"))) {
                    throw invalidToken();
                }
                generation = state.generation();
            }
            return new Authenticated(actor, workload, generation);
        } catch (ParseException | JOSEException e) {
            throw invalidToken();
        }
    }

    private void checkClaims(JWTClaimsSet claims, OAuthAuthorities.Authority authority, McpRoute route) throws ParseException {
        String resource = endpoints.url(route == null ? "/api/admin/v1" : route.path());
        Instant now = clock.instant();
        Instant issued = claims.getIssueTime() == null ? null : claims.getIssueTime().toInstant();
        Instant expires = claims.getExpirationTime() == null ? null : claims.getExpirationTime().toInstant();
        if (issued == null || expires == null || !expires.isAfter(now) || expires.isBefore(issued)
                || issued.isAfter(now.plusSeconds(CLOCK_SKEW))
                || issued.isBefore(now.minusSeconds(authority.maxTokenSeconds()))
                || expires.isAfter(issued.plusSeconds(authority.maxTokenSeconds()))
                || (claims.getNotBeforeTime() != null && claims.getNotBeforeTime().toInstant().isAfter(now.plusSeconds(CLOCK_SKEW)))
                || claims.getAudience().size() != 1 || !resource.equals(claims.getAudience().getFirst())
                || !ExternalIdentities.validSubject(claims.getSubject()) || !ExternalIdentities.validSubject(claims.getJWTID())) {
            throw invalidToken();
        }
    }

    private void checkScope(JWTClaimsSet claims, McpRoute route) throws ParseException {
        String scope = claims.getStringClaim("scope");
        String required = route == null ? MANAGEMENT_SCOPE : MCP_SCOPE;
        if (scope == null || !Arrays.asList(scope.split(" ")).contains(required)) {
            throw new Problem(403, "INSUFFICIENT_SCOPE", "The access token does not grant the required scope.");
        }
    }

    private void verifyProof(String encoded, String token, String method, String target, String thumbprint) {
        try {
            SignedJWT proof = jwt(encoded);
            var header = proof.getHeader();
            if (!JWSAlgorithm.ES256.equals(header.getAlgorithm()) || header.getType() == null
                    || !"dpop+jwt".equalsIgnoreCase(header.getType().toString())
                    || !(header.getJWK() instanceof ECKey publicKey) || publicKey.isPrivate()
                    || !Curve.P_256.equals(publicKey.getCurve())
                    || !equal(thumbprint, publicKey.computeThumbprint().toString())
                    || !proof.verify(new ECDSAVerifier(publicKey))) {
                throw invalidProof();
            }
            JWTClaimsSet claims = proof.getJWTClaimsSet();
            Instant now = clock.instant();
            Instant issued = claims.getIssueTime() == null ? null : claims.getIssueTime().toInstant();
            String jti = claims.getJWTID();
            if (issued == null || issued.isBefore(now.minusSeconds(PROOF_SECONDS)) || issued.isAfter(now.plusSeconds(CLOCK_SKEW))
                    || !ExternalIdentities.validSubject(jti) || !method.equals(claims.getStringClaim("htm"))
                    || !target.equals(claims.getStringClaim("htu")) || !equal(sha256(token), claims.getStringClaim("ath"))
                    || !identities.reserveProof(thumbprint, jti, issued.plusSeconds(PROOF_SECONDS + CLOCK_SKEW))) {
                throw invalidProof();
            }
        } catch (JOSEException | ParseException e) {
            throw invalidProof();
        }
    }

    static boolean scheme(String authorization, String prefix) {
        return authorization != null && authorization.regionMatches(true, 0, prefix, 0, prefix.length());
    }

    private static SignedJWT jwt(String token) throws ParseException {
        if (token == null || token.length() > MAX_JWT_LENGTH || !token.matches("[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+")) {
            throw new ParseException("Invalid JWT serialization", 0);
        }
        return SignedJWT.parse(token);
    }

    private static boolean equal(String left, String right) {
        return right != null && MessageDigest.isEqual(left.getBytes(StandardCharsets.US_ASCII), right.getBytes(StandardCharsets.US_ASCII));
    }

    private static String sha256(String token) {
        try {
            return Credentials.base64(MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static Problem invalidToken() {
        return new Problem(401, "UNAUTHORIZED", "A valid access credential is required.");
    }

    private static Problem invalidProof() {
        return new Problem(401, "INVALID_DPOP_PROOF", "A valid and unused DPoP proof is required.");
    }
}
