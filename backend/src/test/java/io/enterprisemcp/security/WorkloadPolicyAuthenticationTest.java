package io.enterprisemcp.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import io.enterprisemcp.config.PublicEndpoints;
import io.enterprisemcp.config.PublicEndpoints.McpRoute;
import io.enterprisemcp.domain.Models.Actor;
import io.enterprisemcp.domain.Models.Role;
import io.enterprisemcp.domain.Problem;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Date;
import org.junit.jupiter.api.Test;

class WorkloadPolicyAuthenticationTest {
    private static final Instant NOW = Instant.parse("2026-12-08T12:00:00Z");
    private static final String ISSUER = "https://octop.example/identity";
    private static final String CLIENT = "employee-workload";
    private static final String PATH = "/mcp/acme/procurement/modern";
    private static final String AUDIENCE = "https://mcp.example" + PATH;
    private static final McpRoute ROUTE = new McpRoute("acme", "procurement", "modern", PATH);

    @Test
    void existingTokensCannotSurviveAnInactiveOrChangedWorkloadPolicy() throws Exception {
        RSAKey key = new RSAKeyGenerator(2048).keyID("fixture").generate();
        var authorities = mock(OAuthAuthorities.class);
        var authority = mock(OAuthAuthorities.Authority.class);
        var identities = mock(ExternalIdentities.class);
        var endpoints = mock(PublicEndpoints.class);
        var clock = Clock.fixed(NOW, ZoneOffset.UTC);
        var authentication = new OAuthAuthentication(authorities, identities, endpoints, clock);
        var actor = new Actor("acme", "employee", "Employee", Role.AGENT);
        when(authorities.find(ISSUER)).thenReturn(authority);
        when(authority.tenant()).thenReturn("acme");
        when(authority.issuer()).thenReturn(ISSUER);
        when(authority.allowedClient(CLIENT)).thenReturn(true);
        when(authority.maxTokenSeconds()).thenReturn(300);
        when(authority.requiresWorkloadStatus()).thenReturn(true);
        when(authority.verificationKey("fixture")).thenReturn(key.toPublicJWK());
        when(identities.actor("acme", ISSUER, CLIENT)).thenReturn(actor);
        when(endpoints.url(PATH)).thenReturn(AUDIENCE);

        String original = "a".repeat(64);
        String replacement = "b".repeat(64);
        String oldToken = token(key, original);
        when(authority.workloadState(CLIENT)).thenReturn(new OAuthAuthorities.WorkloadState(true, original));
        assertThat(authentication.authenticate(oldToken, null, "POST", PATH, ROUTE).workloadGeneration())
                .isEqualTo(original);

        when(authority.workloadState(CLIENT)).thenReturn(new OAuthAuthorities.WorkloadState(false, null));
        assertInvalid(authentication, oldToken);
        when(authority.workloadState(CLIENT)).thenReturn(new OAuthAuthorities.WorkloadState(true, replacement));
        assertInvalid(authentication, oldToken);
        assertThat(authentication.authenticate(token(key, replacement), null, "POST", PATH, ROUTE).actor())
                .isEqualTo(actor);
    }

    private static void assertInvalid(OAuthAuthentication authentication, String token) {
        assertThatThrownBy(() -> authentication.authenticate(token, null, "POST", PATH, ROUTE))
                .isInstanceOfSatisfying(Problem.class, problem -> assertThat(problem.status()).isEqualTo(401));
    }

    private static String token(RSAKey key, String generation) throws Exception {
        var claims = new JWTClaimsSet.Builder().issuer(ISSUER).subject(CLIENT).audience(AUDIENCE)
                .issueTime(Date.from(NOW)).expirationTime(Date.from(NOW.plusSeconds(120))).jwtID("fixture-token")
                .claim("client_id", CLIENT).claim("scope", "mcp:access").claim("subject_type", "workload")
                .claim("workload_generation", generation).build();
        var header = new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("fixture")
                .type(new JOSEObjectType("at+jwt")).build();
        var signed = new SignedJWT(header, claims);
        signed.sign(new RSASSASigner(key));
        return "Bearer " + signed.serialize();
    }
}
