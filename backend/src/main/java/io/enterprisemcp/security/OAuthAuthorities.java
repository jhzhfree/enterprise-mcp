package io.enterprisemcp.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.KeyOperation;
import com.nimbusds.jose.jwk.KeyUse;
import com.nimbusds.jose.jwk.RSAKey;
import io.enterprisemcp.config.PublicEndpoints;
import io.enterprisemcp.domain.Checks;
import io.enterprisemcp.domain.Problem;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.ParseException;
import java.time.Clock;
import java.time.Instant;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.net.ssl.HttpsURLConnection;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

@Component
public class OAuthAuthorities {
    private static final int KEY_SET_LIMIT = 128 * 1024;
    private final Map<String, Authority> authorities;
    private final Clock clock;
    private final ObjectMapper mapper;
    private final ExternalIdentities identities;

    record Definition(String tenant, String issuer, String jwksUri, String jwksFile, boolean requireDpop,
                      Set<String> clientIds, Integer maxTokenSeconds, String workloadStatusSecretEnv,
                      Boolean allowManagedWorkloads, String managedWorkloadPrefix) {
        boolean managesWorkloads() { return Boolean.TRUE.equals(allowManagedWorkloads); }
        String workloadPrefix() { return managedWorkloadPrefix == null ? "octop" : managedWorkloadPrefix; }
    }
    public record IssuerProfile(String issuer, boolean requireDpop) {}
    public record BindingIssuer(String issuer, boolean allowManagedWorkloads) {}
    public record WorkloadState(boolean active, String generation) {}

    private record CachedKeys(Map<String, RSAKey> keys, Instant validUntil) {}

    public OAuthAuthorities(ObjectMapper mapper, PublicEndpoints endpoints, Clock clock, Environment environment,
                            ExternalIdentities identities,
                            @Value("${EMP_OAUTH_CONFIG_FILE:}") String file) {
        this.clock = clock;
        this.mapper = mapper;
        this.identities = identities;
        if (file.isBlank()) {
            authorities = Map.of();
            return;
        }
        if (!endpoints.configured()) {
            throw new IllegalStateException("OAuth requires EMP_PUBLIC_ORIGIN");
        }
        Definition[] definitions;
        try (var input = Files.newInputStream(Path.of(file))) {
            definitions = mapper.readValue(readBounded(input), Definition[].class);
        } catch (IOException e) {
            throw new IllegalStateException("Unable to read EMP_OAUTH_CONFIG_FILE");
        }
        if (definitions == null || definitions.length == 0 || definitions.length > 50) {
            throw new IllegalStateException("Invalid OAuth authority catalog");
        }
        var configured = new LinkedHashMap<String, Authority>();
        for (Definition definition : definitions) {
            var authority = new Authority(definition, environment);
            if (configured.putIfAbsent(authority.issuer(), authority) != null) {
                throw new IllegalStateException("Each OAuth issuer must map to one tenant");
            }
        }
        authorities = Map.copyOf(configured);
    }

    public Authority find(String issuer) {
        return issuer == null ? null : authorities.get(issuer);
    }

    public List<String> issuers(String tenant) {
        return issuerProfiles(tenant).stream().map(IssuerProfile::issuer).toList();
    }

    public List<IssuerProfile> issuerProfiles(String tenant) {
        return authorities.values().stream().filter(authority -> authority.tenant().equals(tenant))
                .sorted(Comparator.comparing(Authority::issuer))
                .map(authority -> new IssuerProfile(authority.issuer(), authority.requiresProof())).toList();
    }

    public List<BindingIssuer> bindingIssuers(String tenant) {
        return issuers(tenant).stream()
                .map(issuer -> new BindingIssuer(issuer, find(issuer).definition.managesWorkloads())).toList();
    }

    public void requireIssuer(String tenant, String issuer) {
        Authority authority = find(issuer);
        Checks.demand(authority != null && authority.tenant().equals(tenant), "The issuer is unavailable for this tenant.");
    }

    public WorkloadState workloadState(String tenant, String issuer, String clientId) {
        Authority authority = find(issuer);
        return authority != null && authority.tenant().equals(tenant)
                && (authority.allowedClient(clientId) || (authority.managesWorkload(clientId)
                        && identities.managedActor(tenant, issuer, clientId) != null))
                ? authority.workloadState(clientId) : new WorkloadState(false, null);
    }

    public void requireManagedWorkload(String tenant, String issuer, String clientId) {
        Authority authority = find(issuer);
        Checks.demand(authority != null && authority.tenant().equals(tenant) && authority.managesWorkload(clientId),
                "The issuer or client ID does not support managed workload registration.");
        WorkloadState state = authority.workloadState(clientId);
        Checks.demand(state.active() && state.generation() != null, "The workload is not active.");
    }

    public WorkloadState workloadRevocationState(String tenant, String issuer, String clientId) {
        Authority authority = find(issuer);
        // A persisted employee grant may still need provider revocation after its binding is removed.
        if (authority == null || !authority.tenant().equals(tenant)
                || !(authority.allowedClient(clientId) || authority.managesWorkload(clientId))
                || !authority.requiresWorkloadStatus() || !clientId.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,199}")) {
            throw workloadStatusUnavailable();
        }
        return authority.readWorkloadState(clientId, "/revocation-state");
    }

    final class Authority {
        private final Definition definition;
        private final URI jwksUri;
        private final Path jwksFile;
        private final Set<String> clientIds;
        private final int maxTokenSeconds;
        private final String workloadStatusSecret;
        private volatile CachedKeys cached;

        Authority(Definition definition, Environment environment) {
            clientIds = definition == null || definition.clientIds() == null ? Set.of() : definition.clientIds();
            if (definition == null || !Checks.slug(definition.tenant()) || definition.issuer() == null
                    || definition.issuer().length() > 512 || clientIds.size() > 50
                    || (clientIds.isEmpty() && !definition.managesWorkloads())
                    || !clientIds.stream().allMatch(id -> id != null && !id.isBlank() && id.length() <= 200)) {
                throw new IllegalStateException("Invalid OAuth authority definition");
            }
            URI issuer = PublicEndpoints.https(definition.issuer());
            if (issuer.getRawQuery() != null || (definition.jwksUri() == null) == (definition.jwksFile() == null)) {
                throw new IllegalStateException("An OAuth authority requires one JWKS source");
            }
            this.definition = definition;
            if (definition.managedWorkloadPrefix() != null && (!definition.managesWorkloads()
                    || !Set.of("octop", "qwenpaw").contains(definition.managedWorkloadPrefix()))) {
                throw new IllegalStateException("Invalid managed workload prefix");
            }
            this.jwksUri = definition.jwksUri() == null ? null : PublicEndpoints.https(definition.jwksUri());
            this.jwksFile = definition.jwksFile() == null ? null : Path.of(definition.jwksFile());
            if (jwksFile != null && !jwksFile.isAbsolute()) {
                throw new IllegalStateException("OAuth JWKS paths must be absolute");
            }
            this.maxTokenSeconds = definition.maxTokenSeconds() == null ? 900 : definition.maxTokenSeconds();
            if (maxTokenSeconds < 60 || maxTokenSeconds > 3600) {
                throw new IllegalStateException("OAuth token lifetime must be between 60 and 3600 seconds");
            }
            String ref = definition.workloadStatusSecretEnv();
            if (definition.managesWorkloads() && ref == null) {
                throw new IllegalStateException("Managed workloads require live workload status");
            }
            if (ref != null && (!ref.matches("EMP_WORKLOAD_STATUS_[A-Z0-9_]{1,64}")
                    || !issuer.getRawPath().endsWith("/identity"))) {
                throw new IllegalStateException("Workload status requires an identity issuer and a dedicated secret reference");
            }
            workloadStatusSecret = ref == null ? null : environment.getProperty(ref);
            if (ref != null && (workloadStatusSecret == null || !workloadStatusSecret.matches("[A-Za-z0-9_-]{43,128}"))) {
                throw new IllegalStateException("The workload status secret is unavailable or invalid");
            }
        }

        String tenant() { return definition.tenant(); }
        String issuer() { return definition.issuer(); }
        boolean requiresProof() { return definition.requireDpop(); }
        boolean allowedClient(String client) { return client != null && clientIds.contains(client); }
        boolean managesWorkload(String client) {
            return definition.managesWorkloads() && client != null
                    && client.matches(definition.workloadPrefix() + "-[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}");
        }
        int maxTokenSeconds() { return maxTokenSeconds; }
        boolean requiresWorkloadStatus() { return workloadStatusSecret != null; }

        WorkloadState workloadState(String clientId) {
            if (!requiresWorkloadStatus()) {
                return new WorkloadState(true, null);
            }
            if (!clientId.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,199}")) {
                return new WorkloadState(false, null);
            }
            return readWorkloadState(clientId, "/policy");
        }

        private WorkloadState readWorkloadState(String clientId, String path) {
            try {
                var endpoint = URI.create(issuer() + "/v1/workloads/" + clientId + path);
                var request = (HttpsURLConnection) endpoint.toURL().openConnection();
                request.setInstanceFollowRedirects(false);
                request.setConnectTimeout(1500);
                request.setReadTimeout(1500);
                request.setRequestProperty("Accept", "application/json");
                request.setRequestProperty("Authorization", "Bearer " + workloadStatusSecret);
                try {
                    if (request.getResponseCode() != 200) {
                        throw new IOException("Workload policy check rejected");
                    }
                    try (var input = request.getInputStream()) {
                        byte[] bytes = input.readNBytes(1025);
                        var response = bytes.length <= 1024 ? mapper.readTree(bytes) : null;
                        if (response != null && response.isObject() && response.path("active").isBoolean()) {
                            if (response.size() == 1 && !response.path("active").booleanValue()) {
                                return new WorkloadState(false, null);
                            }
                            String generation = response.path("generation").textValue();
                            if (response.size() == 2 && response.path("active").booleanValue()
                                    && generation != null && generation.matches("[0-9a-f]{64}")) {
                                return new WorkloadState(true, generation);
                            }
                        }
                    }
                } finally {
                    request.disconnect();
                }
            } catch (IOException e) {
                throw workloadStatusUnavailable();
            }
            throw workloadStatusUnavailable();
        }

        RSAKey verificationKey(String keyId) {
            CachedKeys snapshot = cached;
            if (snapshot == null || !snapshot.validUntil().isAfter(clock.instant())) {
                snapshot = refresh();
            }
            if (snapshot.keys().isEmpty()) {
                throw unavailable();
            }
            return snapshot.keys().get(keyId);
        }

        private synchronized CachedKeys refresh() {
            Instant now = clock.instant();
            if (cached != null && cached.validUntil().isAfter(now)) {
                return cached;
            }
            try {
                Map<String, RSAKey> keyMap = new LinkedHashMap<>();
                for (JWK key : JWKSet.parse(new String(loadKeySet(), StandardCharsets.UTF_8)).getKeys()) {
                    if (key instanceof RSAKey rsa && !rsa.isPrivate() && rsa.size() >= 2048 && rsa.size() <= 4096
                            && rsa.getKeyID() != null && !rsa.getKeyID().isBlank() && rsa.getKeyID().length() <= 128
                            && (rsa.getAlgorithm() == null || JWSAlgorithm.RS256.equals(rsa.getAlgorithm()))
                            && (rsa.getKeyUse() == null || KeyUse.SIGNATURE.equals(rsa.getKeyUse()))
                            && (rsa.getKeyOperations() == null || rsa.getKeyOperations().contains(KeyOperation.VERIFY))) {
                        if (keyMap.putIfAbsent(rsa.getKeyID(), rsa) != null) {
                            throw new IOException("Duplicate OAuth signing key identifier");
                        }
                    }
                }
                if (keyMap.isEmpty() || keyMap.size() > 64) {
                    throw new IOException("No usable OAuth signing key set");
                }
                cached = new CachedKeys(Map.copyOf(keyMap), now.plusSeconds(60));
                return cached;
            } catch (IOException | ParseException | RuntimeException e) {
                // A short negative cache bounds traffic during an IdP outage.
                cached = new CachedKeys(Map.of(), now.plusSeconds(5));
                throw unavailable();
            }
        }

        private byte[] loadKeySet() throws IOException {
            if (jwksFile != null) {
                try (var input = Files.newInputStream(jwksFile)) {
                    return readBounded(input);
                }
            }
            var connection = (HttpsURLConnection) jwksUri.toURL().openConnection();
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(1500);
            connection.setReadTimeout(1500);
            connection.setRequestProperty("Accept", "application/jwk-set+json, application/json");
            try {
                if (connection.getResponseCode() != 200) {
                    throw new IOException("OAuth key endpoint is unavailable");
                }
                try (var input = connection.getInputStream()) {
                    return readBounded(input);
                }
            } finally {
                connection.disconnect();
            }
        }
    }

    private static byte[] readBounded(InputStream input) throws IOException {
        byte[] bytes = input.readNBytes(KEY_SET_LIMIT + 1);
        if (bytes.length > KEY_SET_LIMIT) {
            throw new IOException("OAuth configuration exceeds the size limit");
        }
        return bytes;
    }

    static Problem unavailable() {
        return new Problem(503, "IDENTITY_UNAVAILABLE", "The identity provider's signing keys are unavailable.");
    }

    private static Problem workloadStatusUnavailable() {
        return new Problem(503, "WORKLOAD_STATUS_UNAVAILABLE", "The identity provider's workload policy is unavailable.");
    }
}
