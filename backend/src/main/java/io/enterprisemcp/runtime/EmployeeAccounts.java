package io.enterprisemcp.runtime;

import com.fasterxml.jackson.core.type.TypeReference;
import io.enterprisemcp.config.JsonSupport;
import io.enterprisemcp.domain.Checks;
import io.enterprisemcp.domain.Models.RequestContext;
import io.enterprisemcp.domain.Models.Role;
import io.enterprisemcp.domain.Models.WorkloadPrincipal;
import io.enterprisemcp.domain.Problem;
import io.enterprisemcp.security.ExternalIdentities;
import io.enterprisemcp.security.OAuthAuthorities;
import io.enterprisemcp.store.PublisherStore;
import java.sql.ResultSet;
import java.sql.SQLException;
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
    private final OperationCatalog catalog;
    private final BusinessConnections connections;
    private final ExternalIdentities identities;
    private final OAuthAuthorities authorities;
    private final PublisherStore store;
    private final JdbcTemplate jdbc;
    private final Environment environment;
    private final JsonSupport json;
    private final Clock clock;

    public record Grant(String id, String issuer, String clientId, String account, Set<String> assets, Instant expiresAt) {}
    public record Change(String expectedId, String issuer, String clientId, String account, String credentialRef,
                         Set<String> assets, Instant expiresAt) {}
    private record Stored(Grant grant, String credentialRef, String connectionBinding, String workloadGeneration) {}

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
                     JsonSupport json, Clock clock) {
        this.catalog = catalog;
        this.connections = connections;
        this.identities = identities;
        this.authorities = authorities;
        this.store = store;
        this.jdbc = jdbc;
        this.environment = environment;
        this.json = json;
        this.clock = clock;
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
        Checks.demand(ref != null && ref.matches("EMP_UPSTREAM_DELEGATED_[A-Z0-9_]{1,100}")
                        && ref.startsWith(registered.ref().employeeCredentialPrefix())
                        && ref.length() > registered.ref().employeeCredentialPrefix().length(),
                "Use a credential reference from this connection's dedicated namespace.");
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
        Checks.demand(bearer(ref) != null, "The delegated credential is unavailable.");
        connections.state(tenant, connection, true);
        Stored current = find(tenant, connection, subject, true);
        requireVersion(current, form.expectedId());
        var policy = authorities.workloadState(tenant, form.issuer(), form.clientId());
        Checks.demand(policy.active(), "The employee workload must be active before granting an account.");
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
                        connection_binding=?,workload_generation=?,assets=?,expires_at=?
                        WHERE tenant=? AND connection_key=? AND subject=?
                        """, values);
            }
        } catch (DuplicateKeyException e) {
            throw Problem.conflict("The account or credential is already assigned on this connection.");
        }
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
        requireVersion(find(tenant, connection, subject, true), expectedId);
        jdbc.update("DELETE FROM emp_employee_execution_account WHERE tenant=? AND connection_key=? AND subject=?",
                tenant, connection, subject);
        store.audit(reviewer, null, null, "EMPLOYEE_ACCOUNT_REVOKE", connection + "/" + subject, "OK", 0);
    }

    boolean discoverable(RequestContext request, String connection) {
        return !catalog.delegated(request.actor().tenant(), connection) || current(request, connection, null, false) != null;
    }

    Execution resolve(RequestContext request, String connection, String asset, boolean lock) {
        Stored row = current(request, connection, asset, lock);
        if (row == null || (lock && row.workloadGeneration() != null && !currentWorkload(request.actor().tenant(), row))) {
            throw new Problem(403, "EMPLOYEE_DELEGATION_REQUIRED", "A current employee delegation is required for this resource.");
        }
        String token = bearer(row.credentialRef());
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
        return row != null && write.employeeGrantId().equals(row.grant().id());
    }

    boolean reviewable(String tenant, WriteRequest write, boolean lock) {
        if (write.employeeGrantId() == null) {
            return !catalog.delegated(tenant, write.connectionKey());
        }
        Stored row = find(tenant, write.connectionKey(), write.subject(), lock);
        if (!active(tenant, write.connectionKey(), row) || !write.employeeGrantId().equals(row.grant().id())) {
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

    private OperationCatalog.ConnectionView requireConnection(String tenant, String connection, String subject) {
        if (!Checks.slug(connection) || !Checks.slug(subject) || !catalog.delegated(tenant, connection)) {
            throw Problem.missing();
        }
        return catalog.connection(tenant, connection);
    }

    private Stored find(String tenant, String connection, String subject, boolean lock) {
        return jdbc.query("""
                SELECT id,issuer,client_id,account,credential_ref,connection_binding,workload_generation,assets,expires_at
                FROM emp_employee_execution_account WHERE tenant=? AND connection_key=? AND subject=?
                """ + (lock ? " FOR UPDATE" : ""), this::map, tenant, connection, subject).stream().findFirst().orElse(null);
    }

    private Stored map(ResultSet row, int number) throws SQLException {
        return new Stored(new Grant(row.getString("id"), row.getString("issuer"), row.getString("client_id"),
                row.getString("account"), json.stored(row.getString("assets"), ASSETS),
                row.getObject("expires_at", LocalDateTime.class).toInstant(ZoneOffset.UTC)),
                row.getString("credential_ref"), row.getString("connection_binding"), row.getString("workload_generation"));
    }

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
