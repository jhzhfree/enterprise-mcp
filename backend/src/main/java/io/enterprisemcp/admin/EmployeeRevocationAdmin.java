package io.enterprisemcp.admin;

import io.enterprisemcp.domain.Checks;
import io.enterprisemcp.domain.Models.Actor;
import io.enterprisemcp.domain.Models.Page;
import io.enterprisemcp.domain.Models.RequestContext;
import io.enterprisemcp.domain.Models.Role;
import io.enterprisemcp.domain.Problem;
import io.enterprisemcp.store.PublisherStore;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class EmployeeRevocationAdmin {
    private static final String SELECT = """
            SELECT id,grant_id,connection_key,subject,account,state,attempts,requested_by,request_id,
            last_attempt_at,last_result,next_attempt_at,deadline_at,
            reconciled_at,reconciled_by,reconciliation_request_id,reconciliation_reference
            FROM emp_employee_oauth_revocation WHERE tenant=?
            """;
    private final JdbcTemplate jdbc;
    private final PublisherStore store;
    private final Clock clock;

    public enum State { PENDING, CONFIRMED, ATTENTION, RECONCILED }

    public record Reconciliation(String reference, String reviewer, Instant recordedAt, String requestId) {}

    public record Entry(String id, String grantId, String connection, String subject, String account,
                        State state, int attempts, String requestedBy, String requestId, Instant lastAttemptAt,
                        String lastResult, Instant nextAttemptAt, Instant deadlineAt, Reconciliation reconciliation) {}

    EmployeeRevocationAdmin(JdbcTemplate jdbc, PublisherStore store, Clock clock) {
        this.jdbc = jdbc;
        this.store = store;
        this.clock = clock;
    }

    public Page<Entry> list(Actor actor, String connection, String subject, State state, long before, int limit) {
        if (actor.role() != Role.REVIEWER && actor.role() != Role.AUDITOR) {
            throw Problem.forbidden();
        }
        Checks.demand(connection == null || Checks.slug(connection), "Invalid connection key.");
        Checks.demand(subject == null || Checks.slug(subject), "Invalid employee subject.");
        Checks.demand(before > 0 && limit >= 1 && limit <= 100, "Invalid revocation page.");
        var sql = new StringBuilder(SELECT).append(" AND id<?");
        var args = new ArrayList<Object>(List.of(actor.tenant(), before));
        if (connection != null) {
            sql.append(" AND connection_key=?");
            args.add(connection);
        }
        if (subject != null) {
            sql.append(" AND subject=?");
            args.add(subject);
        }
        if (state != null) {
            sql.append(" AND state=?");
            args.add(state.name());
        }
        sql.append(" ORDER BY id DESC LIMIT ?");
        args.add(limit + 1);
        var rows = jdbc.query(sql.toString(), this::map, args.toArray());
        return rows.size() > limit ? new Page<>(rows.subList(0, limit), rows.get(limit - 1).id()) : new Page<>(rows, null);
    }

    @Transactional
    public Entry reconcile(RequestContext request, String grant, String reference) {
        request.actor().require(Role.REVIEWER);
        Checks.demand(Checks.uuid(grant), "Invalid employee grant ID.");
        Checks.demand(reference != null && reference.matches("[A-Za-z0-9][A-Za-z0-9._/#:-]{0,119}"),
                "Supply the ERP ticket or confirmation reference.");
        String tenant = request.actor().tenant();
        int changed = jdbc.update("""
                UPDATE emp_employee_oauth_revocation SET state='RECONCILED',reconciled_at=?,reconciled_by=?,
                reconciliation_request_id=?,reconciliation_reference=?
                WHERE tenant=? AND grant_id=? AND state='ATTENTION'
                """, Timestamp.from(clock.instant()), request.actor().subject(), request.requestId(), reference, tenant, grant);
        Entry entry = jdbc.query(SELECT + " AND grant_id=?", this::map, tenant, grant).stream()
                .findFirst().orElseThrow(Problem::missing);
        if (changed != 1) {
            throw Problem.conflict("Only a revocation requiring attention can be reconciled.");
        }
        store.audit(request, null, null, "EMPLOYEE_OAUTH_ERP_RECONCILE",
                entry.connection() + "/" + entry.subject(), State.RECONCILED.name(), 0);
        return entry;
    }

    private Entry map(ResultSet rs, int number) throws SQLException {
        State state = State.valueOf(rs.getString("state"));
        Reconciliation reconciliation = state == State.RECONCILED
                ? new Reconciliation(rs.getString("reconciliation_reference"), rs.getString("reconciled_by"),
                instant(rs, "reconciled_at"), rs.getString("reconciliation_request_id")) : null;
        return new Entry(rs.getString("id"), rs.getString("grant_id"), rs.getString("connection_key"),
                rs.getString("subject"), rs.getString("account"), state, rs.getInt("attempts"),
                rs.getString("requested_by"), rs.getString("request_id"), instant(rs, "last_attempt_at"),
                rs.getString("last_result"), state == State.PENDING ? instant(rs, "next_attempt_at") : null,
                instant(rs, "deadline_at"), reconciliation);
    }

    private static Instant instant(ResultSet rs, String field) throws SQLException {
        Timestamp timestamp = rs.getTimestamp(field);
        return timestamp == null ? null : timestamp.toInstant();
    }
}
