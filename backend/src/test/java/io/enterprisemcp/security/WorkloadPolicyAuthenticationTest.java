package io.enterprisemcp.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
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
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Date;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;

class WorkloadPolicyAuthenticationTest {
    private static final Instant NOW = Instant.parse("2026-12-08T12:00:00Z");
    private static final String ISSUER = "https://octop.example/identity";
    private static final String CLIENT = "employee-workload";
    private static final String PATH = "/mcp/acme/procurement/modern";
    private static final String AUDIENCE = "https://mcp.example" + PATH;
    private static final McpRoute ROUTE = new McpRoute("acme", "procurement", "modern", PATH);

    @Test
    void choosesTheManagedClientNamespaceForEachIssuer(@TempDir Path directory) throws Exception {
        Path file = directory.resolve("authorities.json");
        Files.writeString(file, """
                [{"tenant":"acme","issuer":"https://octop.example/identity",
                  "jwksFile":"/keys/octop.json","allowManagedWorkloads":true,
                  "workloadStatusSecretEnv":"EMP_WORKLOAD_STATUS_OCTOP"},
                 {"tenant":"acme","issuer":"https://qwenpaw.example/identity",
                  "jwksFile":"/keys/qwenpaw.json","allowManagedWorkloads":true,
                  "managedWorkloadPrefix":"qwenpaw","workloadStatusSecretEnv":"EMP_WORKLOAD_STATUS_QWENPAW"}]
                """);
        var endpoints = mock(PublicEndpoints.class);
        when(endpoints.configured()).thenReturn(true);
        var environment = new MockEnvironment().withProperty("EMP_WORKLOAD_STATUS_OCTOP", "o".repeat(48))
                .withProperty("EMP_WORKLOAD_STATUS_QWENPAW", "q".repeat(48));
        var authorities = new OAuthAuthorities(new ObjectMapper(), endpoints, Clock.systemUTC(), environment,
                mock(ExternalIdentities.class), file.toString());
        String suffix = "-76a5df4a-1dad-4ae5-98ff-fd2f94ef3812";
        var octop = authorities.find(ISSUER);
        var qwenpaw = authorities.find("https://qwenpaw.example/identity");
        assertThat(octop.managesWorkload("octop" + suffix)).isTrue();
        assertThat(octop.managesWorkload("qwenpaw" + suffix)).isFalse();
        assertThat(qwenpaw.managesWorkload("qwenpaw" + suffix)).isTrue();
        assertThat(qwenpaw.managesWorkload("octop" + suffix)).isFalse();
        assertThat(qwenpaw.managesWorkload("qwenpaw-wrong")).isFalse();
    }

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
        String oldToken = token(key, CLIENT, CLIENT, AUDIENCE, "workload", original);
        when(authority.workloadState(CLIENT)).thenReturn(new OAuthAuthorities.WorkloadState(true, original));
        assertThat(authentication.authenticate(oldToken, null, "POST", PATH, ROUTE).workloadGeneration())
                .isEqualTo(original);

        when(authority.workloadState(CLIENT)).thenReturn(new OAuthAuthorities.WorkloadState(false, null));
        assertInvalid(authentication, oldToken);
        when(authority.workloadState(CLIENT)).thenReturn(new OAuthAuthorities.WorkloadState(true, replacement));
        assertInvalid(authentication, oldToken);
        assertThat(authentication.authenticate(token(key, CLIENT, CLIENT, AUDIENCE, "workload", replacement),
                null, "POST", PATH, ROUTE).actor())
                .isEqualTo(actor);
    }

    @Test
    void managedWorkloadRequiresExplicitActiveBindingAndMayOnlyUseMcpAudience() throws Exception {
        String client = "octop-76a5df4a-1dad-4ae5-98ff-fd2f94ef3812";
        String generation = "a".repeat(64);
        RSAKey key = new RSAKeyGenerator(2048).keyID("fixture").generate();
        var authorities = mock(OAuthAuthorities.class);
        var authority = mock(OAuthAuthorities.Authority.class);
        var identities = mock(ExternalIdentities.class);
        var endpoints = mock(PublicEndpoints.class);
        var authentication = new OAuthAuthentication(authorities, identities, endpoints, Clock.fixed(NOW, ZoneOffset.UTC));
        var actor = new Actor("acme", "employee", "Employee", Role.AGENT);
        when(authorities.find(ISSUER)).thenReturn(authority);
        when(authority.tenant()).thenReturn("acme");
        when(authority.issuer()).thenReturn(ISSUER);
        when(authority.managesWorkload(client)).thenReturn(true);
        when(authority.requiresWorkloadStatus()).thenReturn(true);
        when(authority.maxTokenSeconds()).thenReturn(300);
        when(authority.verificationKey("fixture")).thenReturn(key.toPublicJWK());
        when(authority.workloadState(client)).thenReturn(new OAuthAuthorities.WorkloadState(true, generation));
        when(identities.actor("acme", ISSUER, client)).thenReturn(actor);
        when(endpoints.url(PATH)).thenReturn(AUDIENCE);
        String managementPath = "/api/admin/v1";
        String managementAudience = "https://mcp.example" + managementPath;
        when(endpoints.url(managementPath)).thenReturn(managementAudience);

        String signed = token(key, client, client, AUDIENCE, "workload", generation);
        assertInvalid(authentication, signed);
        when(identities.managedActor("acme", ISSUER, client)).thenReturn(actor);
        assertThat(authentication.authenticate(signed, null, "POST", PATH, ROUTE).actor()).isEqualTo(actor);
        assertInvalid(authentication, token(key, client, "another-subject", AUDIENCE, "workload", generation));
        assertInvalid(authentication, token(key, client, client, AUDIENCE, "user", generation));
        assertThatThrownBy(() -> authentication.authenticate(
                token(key, client, client, managementAudience, "workload", generation), null, "GET", managementPath, null))
                .isInstanceOfSatisfying(Problem.class, problem -> assertThat(problem.status()).isEqualTo(401));
        when(identities.managedActor("acme", ISSUER, client)).thenReturn(null);
        assertInvalid(authentication, signed);
    }

    private static void assertInvalid(OAuthAuthentication authentication, String token) {
        assertThatThrownBy(() -> authentication.authenticate(token, null, "POST", PATH, ROUTE))
                .isInstanceOfSatisfying(Problem.class, problem -> assertThat(problem.status()).isEqualTo(401));
    }

    private static String token(RSAKey key, String client, String subject, String audience, String type,
                                String generation) throws Exception {
        var claims = new JWTClaimsSet.Builder().issuer(ISSUER).subject(subject).audience(audience)
                .issueTime(Date.from(NOW)).expirationTime(Date.from(NOW.plusSeconds(120))).jwtID("fixture-token")
                .claim("client_id", client).claim("scope", "mcp:access emp:admin").claim("subject_type", type)
                .claim("workload_generation", generation).build();
        var header = new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("fixture")
                .type(new JOSEObjectType("at+jwt")).build();
        var signed = new SignedJWT(header, claims);
        signed.sign(new RSASSASigner(key));
        return "Bearer " + signed.serialize();
    }
}
