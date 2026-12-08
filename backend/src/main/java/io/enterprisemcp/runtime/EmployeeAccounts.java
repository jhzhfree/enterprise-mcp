package io.enterprisemcp.runtime;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import io.enterprisemcp.config.JsonSupport;
import io.enterprisemcp.domain.Checks;
import io.enterprisemcp.domain.Models.Actor;
import io.enterprisemcp.domain.Models.RequestContext;
import io.enterprisemcp.domain.Models.Role;
import io.enterprisemcp.domain.Models.WorkloadPrincipal;
import io.enterprisemcp.domain.Problem;
import io.enterprisemcp.security.ExternalIdentities;
import io.enterprisemcp.security.Credentials;
import io.enterprisemcp.security.OAuthAuthorities;
import io.enterprisemcp.store.PublisherStore;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import org.springframework.core.env.Environment;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class EmployeeAccounts {
    private static final TypeReference<Set<String>> ASSETS = new TypeReference<>() {};
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String CHALLENGE = "employee-oauth-challenge";
    private static final String TOKENS = "employee-oauth-tokens";
    private final OperationCatalog catalog;
    private final BusinessConnections connections;
    private final ExternalIdentities identities;
    private final OAuthAuthorities authorities;
    private final PublisherStore store;
    private final JdbcTemplate jdbc;
    private final Environment environment;
    private final JsonSupport json;
    private final Clock clock;
    private final EmployeeOAuth oauth;
    private final WritePayloads encrypted;
    private final EmployeeOAuthRevocations revocations;

    public record Grant(String id, String issuer, String clientId, String account, Set<String> assets, Instant expiresAt) {}
    public record Change(String expectedId, String issuer, String clientId, String account, String credentialRef,
                         Set<String> assets, Instant expiresAt) {}
    public enum Action { STATUS, START, COMPLETE, REVOKE }
    public record Consent(String state, String account, Instant expiresAt, String authorizationUrl, Boolean providerRevoked,
                          String providerRevocation) {}
    private record OAuthConsent(byte[] tokens, String provider, String ended, Instant accessExpires, Instant renewAfter,
                                Instant refreshExpires, String state, byte[] challenge, Instant challengeExpires) {}
    private record Stored(Grant grant, String credentialRef, String connectionBinding, String workloadGeneration,
                          OAuthConsent consent) {}

    static final class Execution {
        private final Grant grant;
        private final String bearer;

        private Execution(Grant grant, String bearer) {
            this.grant = grant;
            this.bearer = bearer;
        }

        String id() { return grant.id(); }
        String account() { return grant.account(); }
        String bearer() { return bearer; }
    }

    EmployeeAccounts(OperationCatalog catalog, BusinessConnections connections, ExternalIdentities identities,
                     OAuthAuthorities authorities, PublisherStore store, JdbcTemplate jdbc, Environment environment,
                     JsonSupport json, Clock clock, EmployeeOAuth oauth, WritePayloads encrypted,
                     EmployeeOAuthRevocations revocations) {
        this.catalog = catalog;
        this.connections = connections;
        this.identities = identities;
        this.authorities = authorities;
        this.store = store;
        this.jdbc = jdbc;
        this.environment = environment;
        this.json = json;
        this.clock = clock;
        this.oauth = oauth;
        this.encrypted = encrypted;
        this.revocations = revocations;
    }

    public Grant get(String tenant, String connection, String subject) {
        requireConnection(tenant, connection, subject);
        Stored row = find(tenant, connection, subject, false);
        if (row == null) {
            throw Problem.missing();
        }
        return row.grant();
    }

    @Transactional
    public Grant set(RequestContext reviewer, String connection, String subject, Change form) {
        reviewer.actor().require(Role.REVIEWER);
        String tenant = reviewer.actor().tenant();
        var registered = requireConnection(tenant, connection, subject);
        String ref = form.credentialRef();
        var provider = oauth.provider(tenant, connection);
        Checks.demand(provider != null ? ref == null : ref != null && ref.matches("EMP_UPSTREAM_DELEGATED_[A-Z0-9_]{1,100}")
                        && ref.startsWith(registered.ref().employeeCredentialPrefix())
                        && ref.length() > registered.ref().employeeCredentialPrefix().length(),
                "Use the credential mode configured for this connection.");
        Checks.demand(Checks.asset(form.account()) && form.assets() != null && !form.assets().isEmpty()
                        && form.assets().size() <= 100 && form.assets().stream().allMatch(Checks::asset),
                "An employee account requires an account and an explicit resource scope.");
        Instant expires = form.expiresAt();
        Checks.demand(expires != null && expires.isAfter(clock.instant()) && expires.isBefore(Instant.parse("9999-01-01T00:00:00Z")),
                "An employee account requires a future expiration.");
        Checks.text(form.issuer(), 255, "Workload issuer");
        Checks.demand(form.clientId() != null && form.clientId().matches("[A-Za-z0-9._-]{1,255}"), "Invalid workload client ID.");
        var actor = identities.actor(tenant, form.issuer(), form.clientId());
        Checks.demand(actor != null && actor.role() == Role.AGENT && actor.subject().equals(subject),
                "The workload identity must be linked to this tenant's Agent.");
        Checks.demand(provider != null || bearer(ref) != null, "The delegated credential is unavailable.");
        connections.state(tenant, connection, true);
        Stored current = find(tenant, connection, subject, true);
        requireVersion(current, form.expectedId());
        var policy = authorities.workloadState(tenant, form.issuer(), form.clientId());
        Checks.demand(policy.active() && (provider == null || policy.generation() != null),
                "The employee workload must be active and support the configured policy checks.");
        String id = UUID.randomUUID().toString();
        var assets = new TreeSet<>(form.assets());
        try {
            Object[] values = {id, form.issuer(), form.clientId(), form.account(), ref, registered.binding(), policy.generation(),
                    json.write(assets), LocalDateTime.ofInstant(expires, ZoneOffset.UTC), tenant, connection, subject};
            if (current == null) {
                jdbc.update("""
                        INSERT INTO emp_employee_execution_account
                        (id,issuer,client_id,account,credential_ref,connection_binding,workload_generation,assets,expires_at,
                        tenant,connection_key,subject) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)
                        """, values);
            } else {
                jdbc.update("""
                        UPDATE emp_employee_execution_account SET id=?,issuer=?,client_id=?,account=?,credential_ref=?,
                        connection_binding=?,workload_generation=?,assets=?,expires_at=?,oauth_tokens=NULL,oauth_provider_hash=NULL,
                        oauth_ended=NULL,oauth_access_expires_at=NULL,oauth_renew_after=NULL,oauth_refresh_expires_at=NULL,
                        oauth_state_hash=NULL,oauth_challenge=NULL,oauth_state_expires_at=NULL,oauth_policy_check_at=NULL
                        WHERE tenant=? AND connection_key=? AND subject=?
                        """, values);
            }
        } catch (DuplicateKeyException e) {
            throw Problem.conflict("The account or credential is already assigned on this connection.");
        }
        queueRevocation(reviewer, connection, subject, current);
        store.audit(reviewer, null, null, "EMPLOYEE_ACCOUNT_GRANT", connection + "/" + subject, "OK", 0);
        return new Grant(id, form.issuer(), form.clientId(), form.account(), assets, expires);
    }

    @Transactional
    public void revoke(RequestContext reviewer, String connection, String subject, String expectedId) {
        reviewer.actor().require(Role.REVIEWER);
        String tenant = reviewer.actor().tenant();
        requireConnection(tenant, connection, subject);
        Checks.demand(Checks.uuid(expectedId), "Supply the current employee grant ID.");
        connections.state(tenant, connection, true);
        Stored current = find(tenant, connection, subject, true);
        requireVersion(current, expectedId);
        jdbc.update("DELETE FROM emp_employee_execution_account WHERE tenant=? AND connection_key=? AND subject=?",
                tenant, connection, subject);
        queueRevocation(reviewer, connection, subject, current);
        store.audit(reviewer, null, null, "EMPLOYEE_ACCOUNT_REVOKE", connection + "/" + subject, "OK", 0);
    }

    boolean discoverable(RequestContext request, String connection) {
        String tenant = request.actor().tenant();
        return !catalog.delegated(tenant, connection) || usable(tenant, connection, current(request, connection, null, false));
    }

    Execution resolve(RequestContext request, String connection, String asset, boolean lock) {
        Stored row = current(request, connection, asset, lock);
        if (row == null || (lock && row.workloadGeneration() != null && !currentWorkload(request.actor().tenant(), row))) {
            throw new Problem(403, "EMPLOYEE_DELEGATION_REQUIRED", "A current employee delegation is required for this resource.");
        }
        String tenant = request.actor().tenant();
        var provider = oauth.provider(tenant, connection);
        String token;
        if (provider == null) {
            token = row.credentialRef() == null ? null : bearer(row.credentialRef());
        } else {
            if (!consentUsable(row, provider)) {
                throw new Problem(403, "EMPLOYEE_OAUTH_REQUIRED", "Authorize the approved ERP account before continuing.");
            }
            token = row.consent().accessExpires().isAfter(clock.instant())
                    ? open(tenant, connection, row, TOKENS, row.consent().tokens()).path("access").textValue() : null;
        }
        if (token == null) {
            throw new Problem(503, "EMPLOYEE_CREDENTIAL_UNAVAILABLE", "The credential for this employee account is unavailable.");
        }
        return new Execution(row.grant(), token);
    }

    boolean matches(RequestContext request, WriteRequest write, String asset, boolean lock) {
        if (write.employeeGrantId() == null) {
            return !catalog.delegated(request.actor().tenant(), write.connectionKey());
        }
        Stored row = current(request, write.connectionKey(), asset, lock);
        return usable(request.actor().tenant(), write.connectionKey(), row) && write.employeeGrantId().equals(row.grant().id());
    }

    boolean reviewable(String tenant, WriteRequest write, boolean lock) {
        if (write.employeeGrantId() == null) {
            return !catalog.delegated(tenant, write.connectionKey());
        }
        Stored row = find(tenant, write.connectionKey(), write.subject(), lock);
        if (!active(tenant, write.connectionKey(), row) || !usable(tenant, write.connectionKey(), row)
                || !write.employeeGrantId().equals(row.grant().id())) {
            return false;
        }
        Grant grant = row.grant();
        var actor = identities.actor(tenant, grant.issuer(), grant.clientId());
        return actor != null && actor.subject().equals(write.subject()) && currentWorkload(tenant, row);
    }

    private boolean currentWorkload(String tenant, Stored row) {
        var state = authorities.workloadState(tenant, row.grant().issuer(), row.grant().clientId());
        return state.active() && Objects.equals(row.workloadGeneration(), state.generation());
    }

    private Stored current(RequestContext request, String connection, String asset, boolean lock) {
        WorkloadPrincipal principal = request.workload();
        if (principal == null) {
            return null;
        }
        String tenant = request.actor().tenant();
        Stored row = find(tenant, connection, request.actor().subject(), lock);
        return active(tenant, connection, row) && principal.issuer().equals(row.grant().issuer())
                && principal.clientId().equals(row.grant().clientId())
                && Objects.equals(request.workloadGeneration(), row.workloadGeneration())
                && (asset == null || row.grant().assets().contains(asset))
                ? row : null;
    }

    private boolean active(String tenant, String connection, Stored row) {
        return row != null && catalog.delegated(tenant, connection) && row.grant().expiresAt().isAfter(clock.instant())
                && row.connectionBinding().equals(catalog.connection(tenant, connection).binding());
    }

    private boolean usable(String tenant, String connection, Stored row) {
        var provider = oauth.provider(tenant, connection);
        return row != null && (provider == null ? row.credentialRef() != null : consentUsable(row, provider));
    }

    private boolean consentUsable(Stored row, EmployeeOAuth.Provider provider) {
        return row.consent().tokens() != null && provider.binding.equals(row.consent().provider())
                && row.consent().refreshExpires().isAfter(clock.instant());
    }

    @Transactional
    public Consent consent(RequestContext request, String connection, String service, Action action, String state, String code) {
        String tenant = request.actor().tenant();
        var provider = oauth.provider(tenant, connection);
        if (provider == null) {
            return new Consent("DISABLED", null, null, null, null, null);
        }
        Stored row = current(request, connection, null, action != Action.STATUS);
        if (row == null || request.workloadGeneration() == null) {
            if (action != Action.STATUS) {
                throw Problem.unavailable();
            }
            return new Consent("BLOCKED", null, null, null, null, null);
        }
        return switch (action) {
            case STATUS -> describe(request, connection, row, provider);
            case START -> begin(request, connection, service, row, provider);
            case COMPLETE -> complete(request, connection, service, row, provider, state, code);
            case REVOKE -> end(request, connection, row);
        };
    }

    private Consent describe(RequestContext request, String connection, Stored row, EmployeeOAuth.Provider provider) {
        if (consentUsable(row, provider)) {
            return new Consent(row.consent().accessExpires().isAfter(clock.instant()) ? "ACTIVE" : "RENEWABLE",
                    row.grant().account(), row.consent().accessExpires(), null, null, null);
        }
        String state = row.consent().tokens() == null ? Objects.toString(row.consent().ended(), "REQUIRED") : "EXPIRED";
        return revocationStatus(request, connection, row, state);
    }

    private Consent begin(RequestContext request, String connection, String service, Stored row, EmployeeOAuth.Provider provider) {
        encrypted.requireEnabled();
        if (consentUsable(row, provider)) {
            throw Problem.conflict("The employee account already has a current ERP authorization.");
        }
        requireRevocationSettled(request, connection, row);
        String tenant = request.actor().tenant();
        String verifier = nonce();
        String state = nonce();
        var challenge = JsonNodeFactory.instance.objectNode().put("verifier", verifier).put("service", service)
                .put("provider", provider.binding);
        jdbc.update("""
                UPDATE emp_employee_execution_account SET oauth_state_hash=?,oauth_challenge=?,oauth_state_expires_at=?
                WHERE tenant=? AND connection_key=? AND subject=?
                """, json.hash(state), encrypted.seal(tenant, connection, row.grant().id(), CHALLENGE, challenge),
                timestamp(clock.instant().plusSeconds(300)), tenant, connection, request.actor().subject());
        return new Consent("AWAITING_ERP", row.grant().account(), null, oauth.authorization(provider, state, verifier), null, null);
    }

    private Consent complete(RequestContext request, String connection, String service, Stored row,
                             EmployeeOAuth.Provider provider, String state, String code) {
        encrypted.requireEnabled();
        requireRevocationSettled(request, connection, row);
        String tenant = request.actor().tenant();
        var consent = row.consent();
        if (state == null || !state.matches("[A-Za-z0-9_-]{43}") || code == null || code.isBlank() || code.length() > 4096
                || consent.challenge() == null || !consent.challengeExpires().isAfter(clock.instant())
                || !json.hash(state).equals(consent.state()) || !currentWorkload(tenant, row)) {
            throw Problem.conflict("The ERP authorization attempt is invalid or expired.");
        }
        var challenge = open(tenant, connection, row, CHALLENGE, consent.challenge());
        if (!service.equals(challenge.path("service").textValue()) || !provider.binding.equals(challenge.path("provider").textValue())) {
            throw Problem.conflict("The ERP authorization target changed.");
        }
        Instant requestedAt = clock.instant();
        var tokens = oauth.exchange(provider, code, challenge.path("verifier").textValue(), row.grant().account());
        Instant accessExpires = saveTokens(request, connection, row, provider, tokens, requestedAt, true);
        return new Consent("ACTIVE", row.grant().account(), accessExpires, null, null, null);
    }

    private Consent end(RequestContext request, String connection, Stored row) {
        clearTokens(request, connection, "REVOKED", true);
        queueRevocation(request, connection, request.actor().subject(), row);
        return revocationStatus(request, connection, row, "REVOKED");
    }

    private void queueRevocation(RequestContext request, String connection, String subject, Stored row) {
        if (row != null && row.consent().tokens() != null) {
            revocations.enqueue(request, connection, subject, row.grant(),
                    row.consent().provider(), row.consent().tokens(), TOKENS);
        }
    }

    @Transactional
    public void revokeInvalidated(String tenant, String connection, String subject, String grant, String reason) {
        Stored row = find(tenant, connection, subject, true);
        if (row == null || !row.grant().id().equals(grant) || row.consent().tokens() == null) {
            return;
        }
        var request = new RequestContext(new Actor(tenant, subject, subject, Role.AGENT), UUID.randomUUID().toString());
        clearTokens(tenant, connection, subject, "REVOKED");
        queueRevocation(request, connection, subject, row);
        store.audit(request, null, null, "EMPLOYEE_OAUTH_POLICY_REVOKE", connection + "/" + subject, reason, 0);
    }

    private boolean revocationPending(RequestContext request, String connection, Stored row) {
        return revocations.pending(request.actor().tenant(), connection, request.actor().subject(), row.grant().account());
    }

    private void requireRevocationSettled(RequestContext request, String connection, Stored row) {
        if (revocationPending(request, connection, row)) {
            throw Problem.conflict("ERP revocation is still pending. Try authorizing again after it settles.");
        }
    }

    private Consent revocationStatus(RequestContext request, String connection, Stored row, String state) {
        String providerState = revocationPending(request, connection, row) ? "PENDING" : null;
        if (providerState == null && state.equals("REVOKED")) {
            providerState = revocations.status(row.grant().id());
        }
        return new Consent(state, row.grant().account(), null, null,
                providerState == null ? null : providerState.equals("CONFIRMED"), providerState);
    }

    @Transactional
    public void maintain(RequestContext request, String connection, String asset) {
        String tenant = request.actor().tenant();
        var provider = oauth.provider(tenant, connection);
        if (provider == null) {
            return;
        }
        Stored row = current(request, connection, asset, true);
        if (row == null || !consentUsable(row, provider) || row.consent().renewAfter().isAfter(clock.instant())
                || !currentWorkload(tenant, row)) {
            return;
        }
        var saved = open(tenant, connection, row, TOKENS, row.consent().tokens());
        try {
            Instant requestedAt = clock.instant();
            var tokens = oauth.refresh(provider, saved.path("refresh").textValue(), row.grant().account());
            saveTokens(request, connection, row, provider, tokens, requestedAt, false);
        } catch (Problem failure) {
            if (failure.status() == 403) {
                clearTokens(request, connection, "EXPIRED", false);
            }
            // Resolve credentials only for an actual dispatch. An ERP OAuth outage must not hide stored receipts.
        }
    }

    private Instant saveTokens(RequestContext request, String connection, Stored row, EmployeeOAuth.Provider provider,
                               EmployeeOAuth.Tokens tokens, Instant requestedAt, boolean initial) {
        Instant accessExpires = requestedAt.plus(tokens.accessTtl());
        Instant refreshLimit = initial ? row.grant().expiresAt() : row.consent().refreshExpires();
        if (tokens.refreshTtl() != null && requestedAt.plus(tokens.refreshTtl()).isBefore(refreshLimit)) {
            refreshLimit = requestedAt.plus(tokens.refreshTtl());
        }
        long renewEarly = Math.min(60, Math.max(1, tokens.accessTtl().toSeconds() / 4));
        String tenant = request.actor().tenant();
        String id = initial ? UUID.randomUUID().toString() : row.grant().id();
        var data = JsonNodeFactory.instance.objectNode().put("access", tokens.access()).put("refresh", tokens.refresh());
        byte[] sealed = encrypted.seal(tenant, connection, id, TOKENS, data);
        jdbc.update("""
                UPDATE emp_employee_execution_account SET id=?,credential_ref=NULL,oauth_tokens=?,oauth_provider_hash=?,
                oauth_ended=NULL,oauth_access_expires_at=?,oauth_renew_after=?,oauth_refresh_expires_at=?,
                oauth_state_hash=NULL,oauth_challenge=NULL,oauth_state_expires_at=NULL,
                oauth_policy_check_at=COALESCE(oauth_policy_check_at,?)
                WHERE tenant=? AND connection_key=? AND subject=?
                """, id, sealed, provider.binding, timestamp(accessExpires), timestamp(accessExpires.minusSeconds(renewEarly)),
                timestamp(refreshLimit), timestamp(requestedAt), tenant, connection, request.actor().subject());
        store.audit(request, null, null, initial ? "EMPLOYEE_OAUTH_CONSENT" : "EMPLOYEE_OAUTH_RENEW",
                connection + "/" + request.actor().subject(), "OK", 0);
        return accessExpires;
    }

    private void clearTokens(RequestContext request, String connection, String ended, boolean revoke) {
        String subject = request.actor().subject();
        clearTokens(request.actor().tenant(), connection, subject, ended);
        store.audit(request, null, null, revoke ? "EMPLOYEE_OAUTH_REVOKE" : "EMPLOYEE_OAUTH_EXPIRE", connection + "/" + subject, "OK", 0);
    }

    private void clearTokens(String tenant, String connection, String subject, String ended) {
        jdbc.update("""
                UPDATE emp_employee_execution_account SET oauth_tokens=NULL,oauth_provider_hash=NULL,oauth_ended=?,
                oauth_access_expires_at=NULL,oauth_renew_after=NULL,oauth_refresh_expires_at=NULL,
                oauth_state_hash=NULL,oauth_challenge=NULL,oauth_state_expires_at=NULL,oauth_policy_check_at=NULL
                WHERE tenant=? AND connection_key=? AND subject=?
                """, ended, tenant, connection, subject);
    }

    private JsonNode open(String tenant, String connection, Stored row, String purpose, byte[] value) {
        return encrypted.open(tenant, connection, row.grant().id(), purpose, value);
    }

    private static String nonce() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Credentials.base64(bytes);
    }

    private OperationCatalog.ConnectionView requireConnection(String tenant, String connection, String subject) {
        if (!Checks.slug(connection) || !Checks.slug(subject) || !catalog.delegated(tenant, connection)) {
            throw Problem.missing();
        }
        return catalog.connection(tenant, connection);
    }

    private Stored find(String tenant, String connection, String subject, boolean lock) {
        return jdbc.query("""
                SELECT id,issuer,client_id,account,credential_ref,connection_binding,workload_generation,assets,expires_at,
                oauth_tokens,oauth_provider_hash,oauth_ended,oauth_access_expires_at,oauth_renew_after,oauth_refresh_expires_at,
                oauth_state_hash,oauth_challenge,oauth_state_expires_at
                FROM emp_employee_execution_account WHERE tenant=? AND connection_key=? AND subject=?
                """ + (lock ? " FOR UPDATE" : ""), this::map, tenant, connection, subject).stream().findFirst().orElse(null);
    }

    private Stored map(ResultSet row, int number) throws SQLException {
        return new Stored(new Grant(row.getString("id"), row.getString("issuer"), row.getString("client_id"),
                row.getString("account"), json.stored(row.getString("assets"), ASSETS),
                row.getObject("expires_at", LocalDateTime.class).toInstant(ZoneOffset.UTC)),
                row.getString("credential_ref"), row.getString("connection_binding"), row.getString("workload_generation"),
                new OAuthConsent(row.getBytes("oauth_tokens"), row.getString("oauth_provider_hash"), row.getString("oauth_ended"),
                        instant(row, "oauth_access_expires_at"), instant(row, "oauth_renew_after"), instant(row, "oauth_refresh_expires_at"),
                        row.getString("oauth_state_hash"), row.getBytes("oauth_challenge"), instant(row, "oauth_state_expires_at")));
    }

    private static Instant instant(ResultSet row, String column) throws SQLException {
        LocalDateTime time = row.getObject(column, LocalDateTime.class);
        return time == null ? null : time.toInstant(ZoneOffset.UTC);
    }

    private static LocalDateTime timestamp(Instant value) { return LocalDateTime.ofInstant(value, ZoneOffset.UTC); }

    private static void requireVersion(Stored current, String expectedId) {
        if (!Objects.equals(current == null ? null : current.grant().id(), expectedId)) {
            throw Problem.conflict("The employee grant changed. Reload before retrying.");
        }
    }

    private String bearer(String ref) {
        String value = environment.getProperty(ref);
        return value != null && value.matches("[A-Za-z0-9._~+/=-]{1,4096}") ? value : null;
    }
}
