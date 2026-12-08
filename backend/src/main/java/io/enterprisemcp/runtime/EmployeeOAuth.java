package io.enterprisemcp.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.enterprisemcp.config.JsonSupport;
import io.enterprisemcp.config.PublicEndpoints;
import io.enterprisemcp.domain.Checks;
import io.enterprisemcp.domain.Problem;
import io.enterprisemcp.security.Credentials;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import javax.net.ssl.HttpsURLConnection;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

@Component
class EmployeeOAuth {
    private static final int MAX_REPLY = 32768;
    private final ObjectMapper mapper;
    private final Map<String, Provider> providers;

    record Definition(String tenant, String connection, String origin, String authorizePath, String tokenPath,
                      String profilePath, String revocationPath, String redirectUri, String clientId,
                      String clientSecretEnv, String scope) {}

    static final class Provider {
        final Definition config;
        final String binding;
        private final String secret;

        Provider(Definition config, String secret, String binding) {
            this.config = config;
            this.secret = secret;
            this.binding = binding;
        }
    }

    record Tokens(String access, String refresh, Duration accessTtl, Duration refreshTtl) {
        @Override
        public String toString() { return "OAuth credentials"; }
    }

    EmployeeOAuth(ObjectMapper mapper, JsonSupport json, OperationCatalog catalog, Environment environment,
                  @Value("${EMP_EMPLOYEE_OAUTH_FILE:}") String file) {
        this.mapper = mapper;
        if (file.isBlank()) {
            providers = Map.of();
            return;
        }
        Map<String, Provider> configured = new HashMap<>();
        try (var input = Files.newInputStream(Path.of(file))) {
            byte[] bytes = input.readNBytes(MAX_REPLY + 1);
            if (bytes.length > MAX_REPLY) {
                throw new IOException("Employee OAuth catalog is too large");
            }
            Definition[] definitions = mapper.readValue(bytes, Definition[].class);
            if (definitions == null || definitions.length > 100) {
                throw new IOException("Invalid employee OAuth catalog size");
            }
            for (Definition definition : definitions) {
                var ref = definition == null ? null : definition.clientSecretEnv();
                Checks.demand(ref != null && ref.matches("EMP_EMPLOYEE_OAUTH_[A-Z0-9_]{1,64}"),
                        "Employee OAuth requires a dedicated client secret reference.");
                String secret = environment.getProperty(ref);
                Checks.demand(secret != null && !secret.isBlank() && secret.length() <= 4096,
                        "An employee OAuth client secret is unavailable.");
                validate(definition, catalog);
                Checks.demand(configured.putIfAbsent(key(definition.tenant(), definition.connection()),
                                new Provider(definition, secret, json.hash(definition))) == null, "Duplicate employee OAuth provider.");
            }
        } catch (IOException e) {
            throw new IllegalStateException("Unable to read EMP_EMPLOYEE_OAUTH_FILE");
        }
        providers = Map.copyOf(configured);
    }

    Provider provider(String tenant, String connection) {
        return providers.get(key(tenant, connection));
    }

    String authorization(Provider provider, String state, String verifier) {
        Definition config = provider.config;
        return config.origin() + config.authorizePath() + "?" + form(Map.of(
                "response_type", "code", "client_id", config.clientId(), "redirect_uri", config.redirectUri(),
                "scope", config.scope(), "state", state, "code_challenge_method", "S256", "code_challenge", challenge(verifier)));
    }

    Tokens exchange(Provider provider, String code, String verifier, String account) {
        return tokens(provider, Map.of("grant_type", "authorization_code", "code", code, "code_verifier", verifier,
                "redirect_uri", provider.config.redirectUri()), null, account);
    }

    Tokens refresh(Provider provider, String token, String account) {
        return tokens(provider, Map.of("grant_type", "refresh_token", "refresh_token", token), token, account);
    }

    boolean revoke(Provider provider, String refresh) {
        try {
            request(provider, provider.config.revocationPath(), authenticated(provider, Map.of(
                    "token", refresh, "token_type_hint", "refresh_token")), null, false);
            return true;
        } catch (Problem failure) {
            return false;
        }
    }

    private Tokens tokens(Provider provider, Map<String, String> values, String previous, String account) {
        JsonNode payload = request(provider, provider.config.tokenPath(), authenticated(provider, values), null, true);
        String access = payload.path("access_token").textValue();
        String refresh = payload.has("refresh_token") ? payload.path("refresh_token").textValue() : previous;
        String scope = payload.path("scope").textValue();
        if (!token(access) || !token(refresh) || !"Bearer".equalsIgnoreCase(payload.path("token_type").textValue())
                || (payload.has("scope") && (scope == null || !scopes(provider.config.scope()).equals(scopes(scope))))) {
            throw unavailable();
        }
        Duration accessTtl = lifetime(payload.path("expires_in"));
        Duration refreshTtl = payload.has("refresh_token_expires_in") ? lifetime(payload.path("refresh_token_expires_in")) : null;
        JsonNode identity = request(provider, provider.config.profilePath(), null, access, true);
        if (!account.equals(identity.path("account").textValue())) {
            revoke(provider, refresh);
            throw new Problem(403, "EMPLOYEE_OAUTH_ACCOUNT_MISMATCH", "Sign in to the ERP account approved for this employee.");
        }
        return new Tokens(access, refresh, accessTtl, refreshTtl);
    }

    private JsonNode request(Provider provider, String path, String body, String access, boolean jsonReply) {
        try {
            var endpoint = (HttpsURLConnection) URI.create(provider.config.origin() + path).toURL().openConnection();
            endpoint.setInstanceFollowRedirects(false);
            endpoint.setConnectTimeout(2000);
            endpoint.setReadTimeout(2500);
            endpoint.setRequestProperty("Accept", "application/json");
            if (access != null) {
                endpoint.setRequestProperty("Authorization", "Bearer " + access);
            }
            try {
                if (body != null) {
                    byte[] data = body.getBytes(StandardCharsets.US_ASCII);
                    endpoint.setRequestMethod("POST");
                    endpoint.setDoOutput(true);
                    endpoint.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
                    endpoint.setFixedLengthStreamingMode(data.length);
                    try (var output = endpoint.getOutputStream()) {
                        output.write(data);
                    }
                }
                int status = endpoint.getResponseCode();
                if (status == 400 && jsonReply && provider.config.tokenPath().equals(path)) {
                    try (var error = endpoint.getErrorStream()) {
                        if (error != null && "invalid_grant".equals(read(error.readNBytes(MAX_REPLY + 1)).path("error").textValue())) {
                            throw new Problem(403, "EMPLOYEE_OAUTH_EXPIRED", "The ERP authorization has expired or been revoked.");
                        }
                    }
                }
                if (status != 200 && (jsonReply || status != 204)) {
                    throw unavailable();
                }
                if (jsonReply) {
                    try (var input = endpoint.getInputStream()) {
                        return read(input.readNBytes(MAX_REPLY + 1));
                    }
                }
                return null;
            } finally {
                endpoint.disconnect();
            }
        } catch (IOException failure) {
            throw unavailable();
        }
    }

    private JsonNode read(byte[] body) throws IOException {
        JsonNode json = body.length <= MAX_REPLY ? mapper.readTree(body) : null;
        if (json == null || !json.isObject()) {
            throw new IOException("Invalid ERP OAuth reply");
        }
        return json;
    }

    private static void validate(Definition config, OperationCatalog catalog) {
        Checks.demand(Checks.slug(config.tenant()) && Checks.slug(config.connection())
                        && catalog.delegated(config.tenant(), config.connection()),
                "Employee OAuth must reference a delegated connection.");
        URI origin = PublicEndpoints.https(config.origin());
        URI callback = PublicEndpoints.https(config.redirectUri());
        Checks.demand(origin.getRawPath().isEmpty() && origin.getRawQuery() == null && callback.getRawQuery() == null
                        && callback.getRawPath().equals("/tasks/enterprise-assistant"), "Use dedicated HTTPS OAuth URLs.");
        for (String path : new String[]{config.authorizePath(), config.tokenPath(), config.profilePath(), config.revocationPath()}) {
            Checks.demand(path != null && path.matches("(/[A-Za-z0-9_-]+){1,8}"), "Use fixed paths for employee OAuth endpoints.");
        }
        Checks.demand(config.clientId() != null && config.clientId().matches("[A-Za-z0-9._-]{1,200}")
                        && config.scope() != null && config.scope().matches("[a-zA-Z0-9:_-]+( [a-zA-Z0-9:_-]+)*")
                        && config.scope().length() <= 250, "Invalid employee OAuth client or scope.");
    }

    private static String authenticated(Provider provider, Map<String, String> values) {
        var form = new HashMap<>(values);
        form.put("client_id", provider.config.clientId());
        form.put("client_secret", provider.secret);
        return form(form);
    }

    private static String form(Map<String, String> values) {
        return values.entrySet().stream().map(entry -> entry.getKey() + "="
                + URLEncoder.encode(entry.getValue(), StandardCharsets.UTF_8)).collect(Collectors.joining("&"));
    }

    private static String challenge(String verifier) {
        try {
            return Credentials.base64(MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Duration lifetime(JsonNode value) {
        if (!value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() < 1 || value.longValue() > 31536000) {
            throw unavailable();
        }
        return Duration.ofSeconds(value.longValue());
    }

    private static boolean token(String value) {
        return value != null && value.matches("[A-Za-z0-9._~+/=-]{1,4096}");
    }

    private static Set<String> scopes(String value) {
        return Arrays.stream(value.strip().split(" +")).collect(Collectors.toSet());
    }

    private static String key(String tenant, String connection) { return tenant + "/" + connection; }

    private static Problem unavailable() {
        return new Problem(503, "EMPLOYEE_OAUTH_UNAVAILABLE", "The ERP authorization service is unavailable.");
    }
}
