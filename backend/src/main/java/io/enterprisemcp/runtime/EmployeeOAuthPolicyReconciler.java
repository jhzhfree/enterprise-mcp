package io.enterprisemcp.runtime;

import io.enterprisemcp.domain.Problem;
import io.enterprisemcp.security.OAuthAuthorities;
import io.enterprisemcp.store.DatabaseDialect;
import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
class EmployeeOAuthPolicyReconciler {
    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final OAuthAuthorities authorities;
    private final EmployeeAccounts accounts;
    private final DatabaseDialect database;

    private record Check(String tenant, String connection, String subject, String grant, String issuer,
                         String client, String generation, Instant expiresAt) {}

    EmployeeOAuthPolicyReconciler(JdbcTemplate jdbc, Clock clock, OAuthAuthorities authorities,
                                  EmployeeAccounts accounts, DatabaseDialect database) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.authorities = authorities;
        this.accounts = accounts;
        this.database = database;
    }

    @Scheduled(fixedDelayString = "${EMP_EMPLOYEE_OAUTH_POLICY_POLL_MS:5000}")
    void processDue() {
        Instant now = clock.instant();
        var due = jdbc.query("""
                SELECT tenant,connection_key,subject,id,issuer,client_id,workload_generation,expires_at
                FROM emp_employee_execution_account
                WHERE (oauth_policy_check_at IS NULL OR oauth_policy_check_at<=?) AND oauth_provider_hash IS NOT NULL
                ORDER BY oauth_policy_check_at,tenant,connection_key,subject LIMIT 16
                """, (row, number) -> new Check(row.getString("tenant"), row.getString("connection_key"),
                row.getString("subject"), row.getString("id"), row.getString("issuer"), row.getString("client_id"),
                row.getString("workload_generation"), database.instant(row, "expires_at")), database.timestamp(now));
        for (var check : due) {
            reconcile(check);
        }
    }

    private void reconcile(Check check) {
        Instant now = clock.instant();
        int claimed = jdbc.update("""
                UPDATE emp_employee_execution_account SET oauth_policy_check_at=?
                WHERE tenant=? AND connection_key=? AND subject=? AND id=?
                AND (oauth_policy_check_at IS NULL OR oauth_policy_check_at<=?) AND oauth_provider_hash IS NOT NULL
                """, database.timestamp(now.plusSeconds(60)), check.tenant(), check.connection(),
                check.subject(), check.grant(), database.timestamp(now));
        if (claimed == 0) {
            return;
        }
        String reason = invalidation(check, now);
        if (reason != null) {
            accounts.revokeInvalidated(check.tenant(), check.connection(), check.subject(), check.grant(), reason);
        }
    }

    private String invalidation(Check check, Instant now) {
        if (!check.expiresAt().isAfter(now)) {
            return "GRANT_EXPIRED";
        }
        try {
            var state = authorities.workloadRevocationState(check.tenant(), check.issuer(), check.client());
            if (!state.active()) {
                return "WORKLOAD_REVOKED";
            }
            return Objects.equals(check.generation(), state.generation()) ? null : "GENERATION_CHANGED";
        } catch (Problem unavailable) {
            // The next scheduled observation can retry an unavailable or outdated identity service.
            return null;
        }
    }
}
