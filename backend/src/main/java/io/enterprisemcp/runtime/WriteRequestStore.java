package io.enterprisemcp.runtime;

import io.enterprisemcp.domain.Problem;
import io.enterprisemcp.runtime.WriteLedger.Queue;
import io.enterprisemcp.runtime.WriteLedger.QueueItem;
import io.enterprisemcp.runtime.WriteRequest.Outcome;
import io.enterprisemcp.runtime.WriteRequest.State;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
class WriteRequestStore {
    private static final String SUMMARY = """
            seq,id,subject,tool,operation,release_id,activation_epoch,policy_epoch,payload_hash,state,reviewer,
            review_note,reconciled_by,reconciliation,reconciliation_note,created_at,expires_at,updated_at,started_at,
            connection_key,connection_epoch,employee_grant_id,employee_principal,execution_account,reconciliation_requested_at
            """;
    private final JdbcTemplate jdbc;

    record Stored(WriteRequest request, byte[] arguments, byte[] result) {}

    WriteRequestStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    List<WriteRequest> list(String tenant, String service, long before, int limit) {
        return jdbc.query("SELECT " + SUMMARY + """
                FROM emp_write_request WHERE tenant=? AND service=? AND seq<? ORDER BY seq DESC LIMIT ?
                """, this::summary, tenant, service, before, limit);
    }

    List<QueueItem> queue(String tenant, Queue queue, String service, String approvalId, boolean requestedOnly,
                          long before, int limit, Instant asOf) {
        var sql = new StringBuilder("SELECT service," + SUMMARY + " FROM emp_write_request WHERE tenant=? AND seq<?");
        var parameters = new ArrayList<Object>(List.of(tenant, before));
        if (service != null) {
            sql.append(" AND service=?");
            parameters.add(service);
        }
        if (approvalId != null) {
            sql.append(" AND id=?");
            parameters.add(approvalId);
        }
        if (queue == Queue.REVIEW) {
            sql.append("""
                     AND state='PENDING' AND expires_at>?
                     AND NOT EXISTS (SELECT 1 FROM emp_business_connection_state c
                         WHERE c.tenant=emp_write_request.tenant AND c.connection_key=emp_write_request.connection_key
                         AND (c.enabled=FALSE OR c.epoch<>emp_write_request.connection_epoch))
                     AND (employee_grant_id IS NULL OR EXISTS (SELECT 1 FROM emp_employee_execution_account e
                         WHERE e.tenant=emp_write_request.tenant AND e.connection_key=emp_write_request.connection_key
                         AND e.subject=emp_write_request.subject AND e.id=emp_write_request.employee_grant_id
                         AND e.expires_at>UTC_TIMESTAMP(6)))
                    """);
            parameters.add(LocalDateTime.ofInstant(asOf, ZoneOffset.UTC));
        } else {
            sql.append(" AND state IN ('UNKNOWN','EXECUTING') AND (state='UNKNOWN' OR started_at<=?)");
            parameters.add(LocalDateTime.ofInstant(WriteRequest.executionCutoff(asOf), ZoneOffset.UTC));
            if (requestedOnly) {
                sql.append(" AND reconciliation_requested_at IS NOT NULL");
            }
        }
        sql.append(" ORDER BY seq DESC LIMIT ?");
        parameters.add(limit);
        return jdbc.query(sql.toString(), (rs, row) -> new QueueItem(rs.getString("service"), summary(rs, row).at(asOf)),
                parameters.toArray());
    }

    Stored get(String tenant, String service, String id, boolean lock) {
        Stored stored = first(jdbc.query("""
                SELECT * FROM emp_write_request WHERE tenant=? AND service=? AND id=?
                """ + (lock ? " FOR UPDATE" : ""), this::stored, tenant, service, id));
        if (stored == null) {
            throw Problem.missing();
        }
        return stored;
    }

    String serviceFor(String tenant, String id) {
        String service = first(jdbc.query("SELECT service FROM emp_write_request WHERE tenant=? AND id=?",
                (rs, row) -> rs.getString("service"), tenant, id));
        if (service == null) {
            throw Problem.missing();
        }
        return service;
    }

    Stored byKey(String tenant, String service, String subject, String key, boolean lock) {
        return first(jdbc.query("""
                SELECT * FROM emp_write_request WHERE tenant=? AND service=? AND subject=? AND idempotency_key=?
                """ + (lock ? " FOR UPDATE" : ""), this::stored, tenant, service, subject, key));
    }

    int pendingCount(String tenant, String service, String subject, String connectionKey, long connectionEpoch, String grantId) {
        Integer result = jdbc.queryForObject("""
                SELECT COUNT(*) FROM emp_write_request WHERE tenant=? AND service=? AND subject=?
                AND connection_key <=> ? AND connection_epoch=?
                AND employee_grant_id <=> ?
                AND state IN ('PENDING','APPROVED') AND expires_at > UTC_TIMESTAMP(6)
                """, Integer.class, tenant, service, subject, connectionKey, connectionEpoch, grantId);
        return result == null ? 0 : result;
    }

    void insert(String tenant, String service, String subject, String id, String tool, String operation, String key,
                String release, long activationEpoch, long policyEpoch, String hash, byte[] arguments, Instant expires,
                String connectionKey, long connectionEpoch, String grantId, String principal, String account) {
        jdbc.update("""
                INSERT INTO emp_write_request(tenant,service,subject,id,tool,operation,idempotency_key,release_id,
                activation_epoch,policy_epoch,payload_hash,arguments_encrypted,expires_at,connection_key,connection_epoch,
                employee_grant_id,employee_principal,execution_account)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, tenant, service, subject, id, tool, operation, key, release, activationEpoch, policyEpoch, hash,
                arguments, LocalDateTime.ofInstant(expires, ZoneOffset.UTC), connectionKey, connectionEpoch, grantId, principal, account);
    }

    void begin(String tenant, String service, String id) {
        changed(jdbc.update("""
                UPDATE emp_write_request SET state='EXECUTING',started_at=UTC_TIMESTAMP(6),updated_at=UTC_TIMESTAMP(6)
                WHERE tenant=? AND service=? AND id=? AND state='APPROVED' AND expires_at > UTC_TIMESTAMP(6)
                """, tenant, service, id));
    }

    void withdraw(String tenant, String service, String id) {
        changed(jdbc.update("""
                UPDATE emp_write_request SET state='WITHDRAWN',updated_at=UTC_TIMESTAMP(6)
                WHERE tenant=? AND service=? AND id=? AND state IN ('PENDING','APPROVED') AND expires_at > UTC_TIMESTAMP(6)
                """, tenant, service, id));
    }

    void decide(String tenant, String service, String id, String reviewer, State state, String note) {
        changed(jdbc.update("""
                UPDATE emp_write_request SET state=?,reviewer=?,review_note=?,updated_at=UTC_TIMESTAMP(6)
                WHERE tenant=? AND service=? AND id=? AND state='PENDING' AND expires_at > UTC_TIMESTAMP(6)
                """, state.name(), reviewer, note, tenant, service, id));
    }

    void complete(String tenant, String service, String id, State state, byte[] result) {
        changed(jdbc.update("""
                UPDATE emp_write_request SET state=?,result_encrypted=?,updated_at=UTC_TIMESTAMP(6)
                WHERE tenant=? AND service=? AND id=? AND state='EXECUTING'
                """, state.name(), result, tenant, service, id));
    }

    void reconcile(String tenant, String service, String id, String reviewer, Outcome disposition, String note) {
        changed(jdbc.update("""
                UPDATE emp_write_request SET state='RECONCILED',reconciled_by=?,reconciliation=?,reconciliation_note=?,
                    updated_at=UTC_TIMESTAMP(6)
                WHERE tenant=? AND service=? AND id=? AND state IN ('UNKNOWN','EXECUTING')
                """, reviewer, disposition.name(), note, tenant, service, id));
    }

    void requestReconciliation(String tenant, String service, String id) {
        changed(jdbc.update("""
                UPDATE emp_write_request SET reconciliation_requested_at=UTC_TIMESTAMP(6)
                WHERE tenant=? AND service=? AND id=? AND reconciliation_requested_at IS NULL
                    AND state IN ('UNKNOWN','EXECUTING')
                """, tenant, service, id));
    }

    private Stored stored(ResultSet rs, int row) throws SQLException {
        return new Stored(summary(rs, row), rs.getBytes("arguments_encrypted"), rs.getBytes("result_encrypted"));
    }

    private WriteRequest summary(ResultSet rs, int row) throws SQLException {
        String outcome = rs.getString("reconciliation");
        return new WriteRequest(rs.getString("seq"), rs.getString("id"), rs.getString("subject"), rs.getString("tool"),
                rs.getString("operation"), rs.getString("release_id"), rs.getLong("activation_epoch"),
                rs.getLong("policy_epoch"), rs.getString("payload_hash"), State.valueOf(rs.getString("state")),
                rs.getString("reviewer"), rs.getString("review_note"), rs.getString("reconciled_by"),
                outcome == null ? null : Outcome.valueOf(outcome), rs.getString("reconciliation_note"), time(rs, "created_at"),
                time(rs, "expires_at"), time(rs, "updated_at"), time(rs, "started_at"),
                rs.getString("connection_key"), rs.getLong("connection_epoch"),
                rs.getString("employee_grant_id"), rs.getString("employee_principal"), rs.getString("execution_account"),
                time(rs, "reconciliation_requested_at"));
    }

    private static Instant time(ResultSet rs, String column) throws SQLException {
        LocalDateTime value = rs.getObject(column, LocalDateTime.class);
        return value == null ? null : value.toInstant(ZoneOffset.UTC);
    }

    private static <T> T first(List<T> rows) { return rows.isEmpty() ? null : rows.getFirst(); }

    private static void changed(int rows) {
        if (rows != 1) {
            throw Problem.conflict("The write request changed. Reload before retrying.");
        }
    }
}
