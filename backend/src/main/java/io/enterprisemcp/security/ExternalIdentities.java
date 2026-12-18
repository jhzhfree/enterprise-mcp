package io.enterprisemcp.security;

import io.enterprisemcp.domain.Checks;
import io.enterprisemcp.domain.Models.Actor;
import io.enterprisemcp.domain.Models.Role;
import io.enterprisemcp.domain.Problem;
import io.enterprisemcp.store.DatabaseDialect;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Repository;

@Repository
public class ExternalIdentities {
    public record WorkloadRegistration(String id, String issuer, String clientId) {}

    private final JdbcTemplate jdbc;
    private final DatabaseDialect database;

    public ExternalIdentities(JdbcTemplate jdbc, DatabaseDialect database) {
        this.jdbc = jdbc;
        this.database = database;
    }

    public Actor actor(String tenant, String issuer, String externalSubject) {
        return activeActor(tenant, issuer, externalSubject, false);
    }

    Actor managedActor(String tenant, String issuer, String externalSubject) {
        return activeActor(tenant, issuer, externalSubject, true);
    }

    private Actor activeActor(String tenant, String issuer, String externalSubject, boolean managed) {
        var rows = jdbc.query("""
                SELECT s.slug,s.name,s.role FROM emp_external_identity i
                JOIN emp_subject s ON (i.tenant,i.subject) = (s.tenant,s.slug)
                WHERE i.tenant=? AND i.identity_hash=? AND s.enabled
                  AND (NOT ? OR (i.managed_workload AND s.role='AGENT'))
                """, (rs, row) -> new Actor(tenant, rs.getString("slug"), rs.getString("name"),
                Role.valueOf(rs.getString("role"))), tenant, identity(issuer, externalSubject), managed);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    public void bind(String tenant, String slug, String issuer, String externalSubject) {
        Checks.demand(validSubject(externalSubject), "The external subject is invalid.");
        jdbc.update("INSERT INTO emp_external_identity(tenant,identity_hash,subject) VALUES(?,?,?)",
                tenant, identity(issuer, externalSubject), slug);
    }

    public void bindManagedWorkload(String tenant, String slug, String issuer, String clientId) {
        var identity = identity(issuer, clientId);
        String insert = """
                INSERT INTO emp_external_identity
                    (tenant,identity_hash,subject,managed_workload,registration_id,managed_issuer,managed_client_id)
                VALUES(?,?,?,TRUE,?,?,?)
                """;
        String update = database.sqlite() ? """
                ON CONFLICT (tenant,identity_hash) DO UPDATE SET
                    managed_workload=TRUE,
                    registration_id=COALESCE(emp_external_identity.registration_id,excluded.registration_id),
                    managed_issuer=excluded.managed_issuer,
                    managed_client_id=excluded.managed_client_id
                WHERE emp_external_identity.subject=excluded.subject
                """ : """
                AS incoming
                ON DUPLICATE KEY UPDATE
                    managed_workload=IF(emp_external_identity.subject=incoming.subject,TRUE,emp_external_identity.managed_workload),
                    registration_id=IF(emp_external_identity.subject=incoming.subject,
                        COALESCE(emp_external_identity.registration_id,incoming.registration_id),emp_external_identity.registration_id),
                    managed_issuer=IF(emp_external_identity.subject=incoming.subject,incoming.managed_issuer,emp_external_identity.managed_issuer),
                    managed_client_id=IF(emp_external_identity.subject=incoming.subject,incoming.managed_client_id,emp_external_identity.managed_client_id)
                """;
        jdbc.update(insert + update, tenant, identity, slug, UUID.randomUUID().toString().replace("-", ""), issuer, clientId);
        if (!slug.equals(boundSubject(tenant, identity))) {
            throw Problem.conflict("This workload identity is already bound to a different Agent.");
        }
    }

    public List<WorkloadRegistration> workloadRegistrations(String tenant, String slug, String after, int limit) {
        return jdbc.query("""
                SELECT registration_id,managed_issuer,managed_client_id FROM emp_external_identity
                WHERE tenant=? AND subject=? AND registration_id>? AND managed_workload
                ORDER BY registration_id LIMIT ?
                """, (rs, row) -> new WorkloadRegistration(rs.getString("registration_id"),
                        rs.getString("managed_issuer"), rs.getString("managed_client_id")), tenant, slug, after, limit);
    }

    public boolean unbindWorkload(String tenant, String slug, String id) {
        return jdbc.update("""
                DELETE FROM emp_external_identity
                WHERE tenant=? AND subject=? AND registration_id=? AND managed_workload
                """, tenant, slug, id) == 1;
    }

    public void bootstrap(String tenant, String slug, String issuer, String externalSubject) {
        Checks.demand(validSubject(externalSubject), "The external subject is invalid.");
        var identity = identity(issuer, externalSubject);
        jdbc.update("""
                INSERT INTO emp_external_identity(tenant,identity_hash,subject) VALUES(?,?,?)
                """ + database.ignoreDuplicate("tenant,identity_hash", "identity_hash"), tenant, identity, slug);
        if (!slug.equals(boundSubject(tenant, identity))) {
            throw new IllegalStateException("External identity is already bound to a different operator");
        }
    }

    private String boundSubject(String tenant, byte[] identity) {
        return jdbc.queryForObject("""
                SELECT subject FROM emp_external_identity WHERE tenant=? AND identity_hash=?
                """, String.class, tenant, identity);
    }

    public boolean unbind(String tenant, String slug, String issuer, String externalSubject) {
        Checks.demand(validSubject(externalSubject), "The external subject is invalid.");
        return jdbc.update("DELETE FROM emp_external_identity WHERE tenant=? AND subject=? AND identity_hash=?",
                tenant, slug, identity(issuer, externalSubject)) == 1;
    }

    boolean reserveProof(String thumbprint, String jti, Instant expiration) {
        try {
            jdbc.update("INSERT INTO emp_dpop_replay(proof_hash,expires_at) VALUES(?,?)", identity(thumbprint, jti),
                    database.timestamp(expiration));
            return true;
        } catch (DuplicateKeyException ignored) {
            return false;
        }
    }

    @Scheduled(fixedDelay = 60_000)
    void purgeProofs() {
        String sql = database.sqlite() ? """
                DELETE FROM emp_dpop_replay WHERE proof_hash IN (
                    SELECT proof_hash FROM emp_dpop_replay WHERE expires_at < %s LIMIT 20000)
                """ : "DELETE FROM emp_dpop_replay WHERE expires_at < %s LIMIT 20000";
        jdbc.update(sql.formatted(database.now()));
    }

    static boolean validSubject(String value) {
        return value != null && !value.isBlank() && value.length() <= 255 && value.chars().noneMatch(Character::isISOControl);
    }

    private static byte[] identity(String issuer, String subject) {
        try {
            return MessageDigest.getInstance("SHA-256").digest((issuer + "\n" + subject).getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
