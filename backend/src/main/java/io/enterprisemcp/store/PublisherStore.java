package io.enterprisemcp.store;

import com.fasterxml.jackson.core.type.TypeReference;
import io.enterprisemcp.config.JsonSupport;
import io.enterprisemcp.domain.AuditFilter;
import io.enterprisemcp.domain.Models.*;
import io.enterprisemcp.domain.Problem;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

@Repository
public class PublisherStore {
    private static final String SERVICES = """
            SELECT s.*, r.version AS active_version FROM emp_service s
            LEFT JOIN emp_release r ON (s.tenant, s.slug, s.active_release) = (r.tenant, r.service, r.id)
            """;
    private static final String RELEASES = """
            SELECT r.*, EXISTS(SELECT 1 FROM emp_activation a
                 WHERE (a.tenant, a.service, a.release_id) = (r.tenant, r.service, r.id)) activated_before
            FROM emp_release r
            """;
    private static final String REPORTS = """
            SELECT t.*, r.version AS source_version FROM emp_test_report t LEFT JOIN emp_release r
              ON (t.tenant,t.service,t.source_release_id)=(r.tenant,r.service,r.id)
            """;

    private final JdbcTemplate jdbc;
    private final JsonSupport json;
    private final DatabaseDialect database;

    public PublisherStore(JdbcTemplate jdbc, JsonSupport json, DatabaseDialect database) {
        this.jdbc = jdbc;
        this.json = json;
        this.database = database;
    }

    public record Credential(Actor actor, byte[] digest) {}
    public record ServicePointer(String releaseId, long activationEpoch, long policyEpoch, boolean suspended) {}
    public record ActiveManifest(String service, String releaseId, String version, long activationEpoch,
                                 boolean suspended, Manifest manifest) {}
    public record WriteAuditEntry(String action, String result, Instant createdAt) {}

    public Credential credential(String id) {
        return first(jdbc.query("""
                SELECT k.tenant, k.subject, k.digest, s.name, s.role
                FROM emp_key k JOIN emp_subject s ON (k.tenant, k.subject) = (s.tenant, s.slug)
                WHERE k.id=? AND s.enabled AND k.revoked_at IS NULL AND k.expires_at > %s
                """.formatted(database.now()), (rs, row) -> new Credential(new Actor(rs.getString("tenant"), rs.getString("subject"),
                rs.getString("name"), Role.valueOf(rs.getString("role"))), rs.getBytes("digest")), id));
    }

    public void bootstrapTenant(String slug, String name) {
        jdbc.update("INSERT INTO emp_tenant(slug,name) VALUES(?,?)" + database.ignoreDuplicate("slug", "slug"),
                slug, name);
    }

    public void bootstrapSubject(String tenant, Subject subject) {
        jdbc.update("""
                INSERT INTO emp_subject(tenant,slug,name,role) VALUES(?,?,?,?)
                """ + database.ignoreDuplicate("tenant,slug", "slug"), tenant, subject.slug(), subject.name(), subject.role().name());
        if (subject(tenant, subject.slug()).role() != subject.role()) {
            throw new IllegalStateException("Bootstrap subject role differs from the stored role");
        }
    }

    public void bootstrapKey(String id, String tenant, String subject, byte[] digest, Instant expiry) {
        jdbc.update("""
                INSERT INTO emp_key(id,tenant,subject,digest,expires_at) VALUES(?,?,?,?,?)
                """ + database.ignoreDuplicate("id", "id"), id, tenant, subject, digest, database.timestamp(expiry));
        boolean matches = Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM emp_key WHERE id=? AND tenant=? AND subject=? AND digest=?)
                """, Boolean.class, id, tenant, subject, digest));
        if (!matches) {
            throw new IllegalStateException("Bootstrap credential does not match its stored identity");
        }
    }

    public Subject subject(String tenant, String slug) {
        return require(jdbc.query("SELECT slug,name,role,enabled FROM emp_subject WHERE tenant=? AND slug=?",
                subjectRow(), tenant, slug));
    }

    public List<Subject> subjects(String tenant, String after, int limit) {
        return jdbc.query("SELECT slug,name,role,enabled FROM emp_subject WHERE tenant=? AND slug>? ORDER BY slug LIMIT ?",
                subjectRow(), tenant, after, limit);
    }

    public void insertAgent(String tenant, String slug, String name) {
        jdbc.update("INSERT INTO emp_subject(tenant,slug,name,role) VALUES(?,?,?,'AGENT')", tenant, slug, name);
    }

    public boolean activeAgent(String tenant, String slug) {
        var rows = jdbc.query("""
                SELECT enabled FROM emp_subject WHERE tenant=? AND slug=? AND role='AGENT'
                """ + database.forShare(), (rs, row) -> rs.getBoolean(1), tenant, slug);
        return !rows.isEmpty() && rows.getFirst();
    }

    public void setAgentEnabled(String tenant, String slug, boolean enabled) {
        jdbc.update("UPDATE emp_subject SET enabled=? WHERE tenant=? AND slug=? AND role='AGENT'", enabled, tenant, slug);
    }

    public void insertKey(String id, String tenant, String subject, byte[] digest, Instant expiry) {
        jdbc.update("INSERT INTO emp_key(id,tenant,subject,digest,expires_at) VALUES(?,?,?,?,?)",
                id, tenant, subject, digest, database.timestamp(expiry));
    }

    public List<KeyInfo> keys(String tenant, String subject, String after, int limit) {
        return jdbc.query("""
                SELECT id,subject,expires_at,revoked_at FROM emp_key
                WHERE tenant=? AND subject=? AND id>? ORDER BY id LIMIT ?
                """, (rs, row) -> new KeyInfo(rs.getString("id"), rs.getString("subject"),
                database.instant(rs, "expires_at"), database.instant(rs, "revoked_at")), tenant, subject, after, limit);
    }

    public boolean revokeAgentKey(String tenant, String id) {
        return jdbc.update("""
                UPDATE emp_key SET revoked_at=COALESCE(revoked_at,%s)
                WHERE tenant=? AND id=? AND EXISTS (
                    SELECT 1 FROM emp_subject s WHERE s.tenant=emp_key.tenant AND s.slug=emp_key.subject AND s.role='AGENT')
                """.formatted(database.now()), tenant, id) == 1;
    }

    public List<ServiceSummary> services(String tenant, String after, int limit) {
        String draftFields = database.sqlite() ? """
                json_extract(s.draft,'$.name') name,
                json_extract(s.draft,'$.description') description,
                json_array_length(s.draft,'$.capabilities') capability_count
                """ : """
                JSON_UNQUOTE(JSON_EXTRACT(s.draft,'$.name')) name,
                JSON_UNQUOTE(JSON_EXTRACT(s.draft,'$.description')) description,
                JSON_LENGTH(JSON_EXTRACT(s.draft,'$.capabilities')) capability_count
                """;
        return jdbc.query("SELECT s.slug, s.active_release, r.version, s.suspended, s.updated_at, " + draftFields + """
                FROM emp_service s LEFT JOIN emp_release r
                  ON (s.tenant,s.slug,s.active_release)=(r.tenant,r.service,r.id)
                WHERE s.tenant=? AND s.slug>? ORDER BY s.slug LIMIT ?
                """, (rs, row) -> new ServiceSummary(rs.getString("slug"), rs.getString("name"),
                rs.getString("description"), rs.getBoolean("suspended") ? "SUSPENDED"
                        : rs.getString("active_release") == null ? "DRAFT" : "ACTIVE",
                rs.getString("version"), rs.getInt("capability_count"), database.instant(rs, "updated_at")),
                tenant, after, limit);
    }

    public List<ActiveManifest> activeManifests(String tenant, String after, int limit) {
        return jdbc.query("""
                SELECT s.slug, s.activation_epoch, s.suspended, r.id, r.version, r.manifest, r.manifest_hash
                FROM emp_service s JOIN emp_release r
                  ON (s.tenant,s.slug,s.active_release)=(r.tenant,r.service,r.id)
                WHERE s.tenant=? AND s.slug>? ORDER BY s.slug LIMIT ?
                """, (rs, row) -> new ActiveManifest(rs.getString("slug"), rs.getString("id"), rs.getString("version"),
                rs.getLong("activation_epoch"), rs.getBoolean("suspended"), checkedManifest(rs)), tenant, after, limit);
    }

    public ServicePointer pointer(String tenant, String slug) {
        return pointer(tenant, slug, false);
    }

    public ServicePointer lockPointer(String tenant, String slug) {
        return pointer(tenant, slug, true);
    }

    private ServicePointer pointer(String tenant, String slug, boolean lock) {
        return require(jdbc.query("""
                SELECT active_release,activation_epoch,policy_epoch,suspended
                FROM emp_service WHERE tenant=? AND slug=?
                """ + (lock ? database.forUpdate() : ""), (rs, row) -> new ServicePointer(rs.getString("active_release"), rs.getLong("activation_epoch"),
                rs.getLong("policy_epoch"), rs.getBoolean("suspended")), tenant, slug));
    }

    public Service service(String tenant, String slug) {
        return require(jdbc.query(SERVICES + " WHERE s.tenant=? AND s.slug=?", this::mapService, tenant, slug));
    }

    public Service lockService(String tenant, String slug) {
        require(jdbc.query("SELECT slug FROM emp_service WHERE tenant=? AND slug=?" + database.forUpdate(),
                (rs, row) -> rs.getString(1), tenant, slug));
        return service(tenant, slug);
    }

    public void insertService(String tenant, String slug, Draft draft) {
        jdbc.update("INSERT INTO emp_service(tenant,slug,draft) VALUES(?,?,?)", tenant, slug, json.write(draft));
    }

    public void updateDraft(String tenant, String slug, Draft draft) {
        jdbc.update("""
                UPDATE emp_service SET draft=?, draft_version=draft_version+1, updated_at=%s
                WHERE tenant=? AND slug=?
                """.formatted(database.now()), json.write(draft), tenant, slug);
    }

    public void setSuspended(String tenant, String slug, boolean suspended) {
        jdbc.update("""
                UPDATE emp_service SET suspended=?, policy_epoch=policy_epoch+1,updated_at=%s
                WHERE tenant=? AND slug=?
                """.formatted(database.now()), suspended, tenant, slug);
    }

    public void insertReport(String tenant, String slug, TestReport report) {
        jdbc.update("""
                INSERT INTO emp_test_report(tenant,service,id,draft_version,manifest_hash,cases,passed,source_release_id)
                VALUES(?,?,?,?,?,?,?,?)
                """, tenant, slug, report.id(), report.draftVersion(), report.manifestHash(),
                json.write(report.cases()), report.passed(), report.sourceReleaseId());
    }

    public TestReport report(String tenant, String slug, String id) {
        return require(jdbc.query(REPORTS + " WHERE t.tenant=? AND t.service=? AND t.id=?",
                this::mapReport, tenant, slug, id));
    }

    public TestReport latestReport(String tenant, String slug, long draftVersion) {
        return first(jdbc.query(REPORTS + """
                WHERE t.tenant=? AND t.service=? AND t.draft_version=?
                ORDER BY t.created_at DESC, t.id DESC LIMIT 1
                """, this::mapReport, tenant, slug, draftVersion));
    }

    private TestReport mapReport(ResultSet rs, int row) throws SQLException {
        long draftVersion = rs.getLong("draft_version");
        Long sourceDraft = rs.wasNull() ? null : draftVersion;
        return new TestReport(rs.getString("id"), sourceDraft, rs.getString("manifest_hash"),
                json.stored(rs.getString("cases"), new TypeReference<>() {}), rs.getBoolean("passed"), database.instant(rs, "created_at"),
                rs.getString("source_release_id"), rs.getString("source_version"));
    }

    public void insertRelease(String tenant, String service, Release release, Manifest manifest) {
        jdbc.update("""
                INSERT INTO emp_release(tenant,service,id,version,manifest,manifest_hash,base_epoch,report_id,author,summary)
                VALUES(?,?,?,?,?,?,?,?,?,?)
                """, tenant, service, release.id(), release.version(), json.write(manifest), release.manifestHash(),
                release.baseEpoch(), release.reportId(), release.author(), release.summary());
    }

    public FrozenRelease frozen(String tenant, String service, String id) {
        return require(jdbc.query(RELEASES + " WHERE r.tenant=? AND r.service=? AND r.id=?",
                (rs, row) -> new FrozenRelease(mapRelease(rs, row), checkedManifest(rs)), tenant, service, id));
    }

    private Manifest checkedManifest(ResultSet rs) throws SQLException {
        Manifest manifest = json.stored(rs.getString("manifest"), Manifest.class);
        if (!json.hash(manifest).equals(rs.getString("manifest_hash"))) {
            throw new IllegalStateException("Stored release manifest failed integrity validation");
        }
        return manifest;
    }

    public List<Release> releases(String tenant, String service, int limit) {
        return jdbc.query(RELEASES + """
                 WHERE r.tenant=? AND r.service=? ORDER BY r.created_at DESC, r.id DESC LIMIT ?
                """, this::mapRelease, tenant, service, limit);
    }

    public void review(String tenant, String service, String id, ReviewState state, String reviewer, String note) {
        jdbc.update("UPDATE emp_release SET state=?,reviewer=?,review_note=? WHERE tenant=? AND service=? AND id=?",
                state.name(), reviewer, note, tenant, service, id);
    }

    public void activate(String tenant, Service service, String releaseId, String subject, String action, String reason) {
        long epoch = service.activationEpoch() + 1;
        jdbc.update("""
                UPDATE emp_service SET active_release=?,activation_epoch=?,updated_at=%s
                WHERE tenant=? AND slug=?
                """.formatted(database.now()), releaseId, epoch, tenant, service.slug());
        jdbc.update("""
                INSERT INTO emp_activation(tenant,service,epoch,release_id,previous_id,actor,action,reason)
                VALUES(?,?,?,?,?,?,?,?)
                """, tenant, service.slug(), epoch, releaseId, service.activeReleaseId(), subject, action, reason);
    }

    public Access access(String tenant, String service, String subject) {
        Access access = first(jdbc.query("SELECT policy FROM emp_grant WHERE tenant=? AND service=? AND subject=?",
                (rs, row) -> json.stored(rs.getString(1), Access.class), tenant, service, subject));
        return access == null ? Access.NONE : access;
    }

    public Map<CapabilityRef, Long> grantedAgentCounts(String tenant, String service) {
        String sql = database.sqlite() ? """
                SELECT json_extract(entry.value, '$.kind') AS kind, json_extract(entry.value, '$.key') AS exact_key,
                       COUNT(DISTINCT g.subject) AS agents
                FROM emp_grant g
                JOIN emp_subject s ON s.tenant=g.tenant AND s.slug=g.subject
                CROSS JOIN json_each(g.policy, '$.capabilities') AS entry
                WHERE g.tenant=? AND g.service=? AND s.role='AGENT' AND s.enabled
                  AND json_type(g.policy, '$.connect') = 'true'
                  AND (json_extract(entry.value, '$.discover') OR json_extract(entry.value, '$.use'))
                GROUP BY kind, exact_key COLLATE BINARY
                """ : """
                SELECT entry.kind, CAST(entry.capability_key AS BINARY) AS exact_key, COUNT(DISTINCT g.subject) AS agents
                FROM emp_grant g
                JOIN emp_subject s ON s.tenant=g.tenant AND s.slug=g.subject
                CROSS JOIN JSON_TABLE(g.policy, '$.capabilities[*]' COLUMNS(
                    kind VARCHAR(16) PATH '$.kind',
                    capability_key VARCHAR(220) PATH '$.key',
                    discover TINYINT PATH '$.discover',
                    usable TINYINT PATH '$.use'
                )) AS entry
                WHERE g.tenant=? AND g.service=? AND s.role='AGENT' AND s.enabled
                  AND JSON_EXTRACT(g.policy, '$.connect') = CAST('true' AS JSON) AND (entry.discover OR entry.usable)
                GROUP BY entry.kind, exact_key
                """;
        return jdbc.query(sql, (rs, row) -> Map.entry(new CapabilityRef(Kind.valueOf(rs.getString("kind")), rs.getString("exact_key")),
                rs.getLong("agents")), tenant, service).stream()
                .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    public void replaceAccess(String tenant, String service, String subject, Access access) {
        if (access.equals(Access.NONE)) {
            jdbc.update("DELETE FROM emp_grant WHERE tenant=? AND service=? AND subject=?", tenant, service, subject);
        } else {
            String update = database.sqlite() ? " ON CONFLICT (tenant,service,subject) DO UPDATE SET policy=?"
                    : " ON DUPLICATE KEY UPDATE policy=?";
            String policy = json.write(access);
            jdbc.update("INSERT INTO emp_grant(tenant,service,subject,policy) VALUES(?,?,?,?)" + update,
                    tenant, service, subject, policy, policy);
        }
        jdbc.update("UPDATE emp_service SET policy_epoch=policy_epoch+1 WHERE tenant=? AND slug=?", tenant, service);
    }

    public void audit(RequestContext request, String service, String releaseId, String action, String target,
                      String result, long durationMs) {
        audit(request.actor().tenant(), request.actor().subject(), request.requestId(), service, releaseId,
                action, target, result, durationMs);
    }

    public void audit(String tenant, String subject, String requestId, String service, String releaseId,
                      String action, String target, String result, long durationMs) {
        jdbc.update("""
                INSERT INTO emp_audit(tenant,subject,request_id,service,release_id,action,target,result,duration_ms)
                VALUES(?,?,?,?,?,?,?,?,?)
                """, tenant, subject, requestId, service, releaseId, action, target, result, durationMs);
    }

    public List<AuditEvent> auditEvents(String tenant, AuditFilter filter, long before, int limit) {
        var sql = new StringBuilder("""
                SELECT id,subject,request_id,service,release_id,action,target,result,duration_ms,created_at
                FROM emp_audit WHERE tenant=? AND id<?
                """);
        var arguments = new ArrayList<Object>(List.of(tenant, before));
        auditCondition(sql, arguments, "service=?", filter.service());
        auditCondition(sql, arguments, "subject=?", filter.subject());
        auditCondition(sql, arguments, "action=?", filter.action());
        auditCondition(sql, arguments, "result=?", filter.result());
        auditCondition(sql, arguments, "target=?", filter.target());
        auditCondition(sql, arguments, "request_id=?", filter.requestId());
        auditCondition(sql, arguments, "release_id=?", filter.releaseId());
        auditCondition(sql, arguments, "created_at>=?", auditBound(filter.from()));
        auditCondition(sql, arguments, "created_at<?", auditBound(filter.to()));
        sql.append(" ORDER BY id DESC LIMIT ?");
        arguments.add(limit);
        return jdbc.query(sql.toString(), (rs, row) -> new AuditEvent(rs.getString("id"), rs.getString("subject"),
                rs.getString("request_id"), rs.getString("service"), rs.getString("release_id"),
                rs.getString("action"), rs.getString("target"), rs.getString("result"),
                rs.getLong("duration_ms"), database.instant(rs, "created_at")), arguments.toArray());
    }

    public List<WriteAuditEntry> writeAuditEntries(String tenant, String service, String release, String writeId) {
        return jdbc.query("""
                SELECT action,result,created_at FROM emp_audit
                WHERE tenant=? AND service=? AND target=? AND release_id=?
                  AND action IN ('WRITE_REQUEST','WRITE_REVIEW','WRITE_EXECUTE','WRITE_RECONCILE','WRITE_WITHDRAW','WRITE_RECONCILE_REQUEST')
                ORDER BY id LIMIT 16
                """, (rs, row) -> new WriteAuditEntry(rs.getString("action"), rs.getString("result"),
                database.instant(rs, "created_at")), tenant, service, writeId, release);
    }

    private static void auditCondition(StringBuilder sql, List<Object> arguments, String condition, Object value) {
        if (value != null) {
            sql.append(" AND ").append(condition);
            arguments.add(value);
        }
    }

    // Both bounds round upward for comparison with the stored microsecond timestamps.
    private Object auditBound(Instant value) {
        return value == null ? null : database.timestamp(value.plusNanos((1_000 - value.getNano() % 1_000) % 1_000));
    }

    private Service mapService(ResultSet rs, int row) throws SQLException {
        return new Service(rs.getString("slug"), json.stored(rs.getString("draft"), Draft.class),
                rs.getLong("draft_version"), rs.getString("active_release"), rs.getString("active_version"),
                rs.getLong("activation_epoch"), rs.getLong("policy_epoch"), rs.getBoolean("suspended"),
                database.instant(rs, "updated_at"));
    }

    private Release mapRelease(ResultSet rs, int row) throws SQLException {
        return new Release(rs.getString("id"), rs.getString("version"), rs.getString("manifest_hash"),
                rs.getLong("base_epoch"), rs.getString("report_id"), rs.getString("author"),
                rs.getString("summary"), ReviewState.valueOf(rs.getString("state")), rs.getString("reviewer"),
                rs.getString("review_note"), database.instant(rs, "created_at"), rs.getBoolean("activated_before"));
    }

    private RowMapper<Subject> subjectRow() {
        return (rs, row) -> new Subject(rs.getString("slug"), rs.getString("name"), Role.valueOf(rs.getString("role")), rs.getBoolean("enabled"));
    }

    private static <T> T first(List<T> rows) {
        return rows.isEmpty() ? null : rows.getFirst();
    }

    private static <T> T require(List<T> rows) {
        T row = first(rows);
        if (row == null) {
            throw Problem.missing();
        }
        return row;
    }
}
