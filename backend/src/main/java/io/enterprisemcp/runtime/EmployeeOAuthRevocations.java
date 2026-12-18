package io.enterprisemcp.runtime;

import com.fasterxml.jackson.databind.node.TextNode;
import io.enterprisemcp.domain.Models.RequestContext;
import io.enterprisemcp.domain.Problem;
import io.enterprisemcp.store.DatabaseDialect;
import io.enterprisemcp.store.PublisherStore;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Component
class EmployeeOAuthRevocations {
    private static final Logger LOG = LoggerFactory.getLogger(EmployeeOAuthRevocations.class);
    private static final String AUDIT_ACTION = "EMPLOYEE_OAUTH_ERP_REVOKE";
    private static final String PURPOSE = "employee-oauth-revocation";
    private static final Duration RETRY_WINDOW = Duration.ofHours(24);
    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final EmployeeOAuth oauth;
    private final WritePayloads encrypted;
    private final PublisherStore store;
    private final TransactionTemplate transactions;
    private final DatabaseDialect database;

    private record Job(String grant, String tenant, String connection, String subject, String requestedBy, String requestId,
                       String provider, byte[] token, int attempts, Instant deadline) {}

    private enum RevocationResult { CONFIRMED, PROVIDER_MISSING, PROVIDER_CHANGED, ERP_UNAVAILABLE, CREDENTIAL_UNAVAILABLE }

    EmployeeOAuthRevocations(JdbcTemplate jdbc, Clock clock, EmployeeOAuth oauth, WritePayloads encrypted,
                             PublisherStore store, PlatformTransactionManager transactionManager, DatabaseDialect database) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.oauth = oauth;
        this.encrypted = encrypted;
        this.store = store;
        this.transactions = new TransactionTemplate(transactionManager);
        this.database = database;
    }

    void enqueue(RequestContext request, String connection, String subject, EmployeeAccounts.Grant grant,
                 String provider, byte[] tokens, String tokenPurpose) {
        String tenant = request.actor().tenant();
        byte[] refresh = null;
        try {
            var value = encrypted.open(tenant, connection, grant.id(), tokenPurpose, tokens).path("refresh").textValue();
            if (value != null && !value.isBlank()) {
                refresh = encrypted.seal(tenant, connection, grant.id(), PURPOSE, TextNode.valueOf(value));
            }
        } catch (Problem failure) {
            // Local access can still be withdrawn if the old credentials are unreadable.
        }
        Instant now = clock.instant();
        String state = refresh == null ? "ATTENTION" : "PENDING";
        jdbc.update("""
                INSERT INTO emp_employee_oauth_revocation
                (grant_id,tenant,connection_key,subject,account,requested_by,request_id,provider_hash,refresh_token,state,
                 next_attempt_at,deadline_at,last_result)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, grant.id(), tenant, connection, subject, grant.account(), request.actor().subject(),
                request.requestId(), provider, refresh, state, database.timestamp(now), database.timestamp(now.plus(RETRY_WINDOW)),
                refresh == null ? RevocationResult.CREDENTIAL_UNAVAILABLE.name() : null);
        store.audit(request, null, null, AUDIT_ACTION, connection + "/" + subject, state, 0);
        if (refresh == null) {
            LOG.warn("ERP revocation needs attention for grant {}", grant.id());
        }
    }

    boolean pending(String tenant, String connection, String subject, String account) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM emp_employee_oauth_revocation
                WHERE tenant=? AND connection_key=? AND (subject=? OR account=?) AND state='PENDING')
                """, Boolean.class, tenant, connection, subject, account));
    }

    String status(String grant) {
        return jdbc.queryForList("""
                SELECT state FROM emp_employee_oauth_revocation
                WHERE grant_id=? AND state<>'RECONCILED'
                """, String.class, grant).stream().findFirst().orElse(null);
    }

    @Scheduled(fixedDelayString = "${EMP_EMPLOYEE_OAUTH_REVOCATION_POLL_MS:5000}")
    void processDue() {
        Object now = database.timestamp(clock.instant());
        var due = jdbc.queryForList("""
                SELECT id FROM emp_employee_oauth_revocation
                WHERE state='PENDING' AND next_attempt_at<=? AND (lease_until IS NULL OR lease_until<=?)
                ORDER BY next_attempt_at,id LIMIT 8
                """, Long.class, now, now);
        for (long id : due) {
            process(id);
        }
    }

    private void process(long id) {
        String lease = UUID.randomUUID().toString();
        Instant start = clock.instant();
        Object now = database.timestamp(start);
        int claimed = jdbc.update("""
                UPDATE emp_employee_oauth_revocation SET lease_token=?,lease_until=?,attempts=attempts+1
                WHERE id=? AND state='PENDING' AND next_attempt_at<=? AND (lease_until IS NULL OR lease_until<=?)
                """, lease, database.timestamp(start.plusSeconds(30)), id, now, now);
        if (claimed == 0) {
            return;
        }
        var jobs = jdbc.query("""
                SELECT grant_id,tenant,connection_key,subject,requested_by,request_id,provider_hash,refresh_token,attempts,deadline_at
                FROM emp_employee_oauth_revocation WHERE id=? AND lease_token=?
                """, (row, number) -> new Job(row.getString("grant_id"), row.getString("tenant"),
                row.getString("connection_key"), row.getString("subject"), row.getString("requested_by"), row.getString("request_id"),
                row.getString("provider_hash"), row.getBytes("refresh_token"),
                row.getInt("attempts"), database.instant(row, "deadline_at")), id, lease);
        if (jobs.isEmpty()) {
            return;
        }
        Job job = jobs.getFirst();
        RevocationResult result = job.deadline().isAfter(clock.instant()) ? revoke(job) : null;
        Instant end = clock.instant();
        String state = result == RevocationResult.CONFIRMED ? "CONFIRMED"
                : job.deadline().isAfter(end) ? "PENDING" : "ATTENTION";
        long seconds = Math.min(300, 5L << Math.min(6, job.attempts() - 1));
        Instant retry = end.plusSeconds(seconds);
        Integer updated = transactions.execute(transaction -> {
            int changed = jdbc.update("""
                    UPDATE emp_employee_oauth_revocation SET state=?,refresh_token=?,next_attempt_at=?,lease_token=NULL,lease_until=NULL,
                    last_attempt_at=COALESCE(?,last_attempt_at),last_result=COALESCE(?,last_result)
                    WHERE id=? AND lease_token=?
                    """, state, state.equals("PENDING") ? job.token() : null,
                    database.timestamp(retry.isBefore(job.deadline()) ? retry : job.deadline()),
                    result == null ? null : now, result == null ? null : result.name(), id, lease);
            if (changed == 1 && !state.equals("PENDING")) {
                store.audit(job.tenant(), job.requestedBy(), job.requestId(), null, null, AUDIT_ACTION,
                        job.connection() + "/" + job.subject(), state, 0);
            }
            return changed;
        });
        if (Integer.valueOf(1).equals(updated) && state.equals("ATTENTION")) {
            LOG.warn("ERP revocation needs attention for grant {}", job.grant());
        }
    }

    private RevocationResult revoke(Job job) {
        var provider = oauth.provider(job.tenant(), job.connection());
        if (provider == null) {
            return RevocationResult.PROVIDER_MISSING;
        }
        if (!Objects.equals(provider.binding, job.provider())) {
            return RevocationResult.PROVIDER_CHANGED;
        }
        try {
            var refresh = encrypted.open(job.tenant(), job.connection(), job.grant(), PURPOSE, job.token()).textValue();
            return oauth.revoke(provider, refresh) ? RevocationResult.CONFIRMED : RevocationResult.ERP_UNAVAILABLE;
        } catch (Problem failure) {
            return RevocationResult.CREDENTIAL_UNAVAILABLE;
        }
    }
}
