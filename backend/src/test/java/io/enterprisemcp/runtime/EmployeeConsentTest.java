package io.enterprisemcp.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.enterprisemcp.admin.PublisherAdmin;
import io.enterprisemcp.domain.Models.Actor;
import io.enterprisemcp.domain.Models.RequestContext;
import io.enterprisemcp.domain.Models.Role;
import io.enterprisemcp.domain.Models.WorkloadPrincipal;
import io.enterprisemcp.domain.Problem;
import io.enterprisemcp.security.Credentials;
import io.enterprisemcp.security.ExternalIdentities;
import io.enterprisemcp.security.OAuthAuthorities;
import io.enterprisemcp.store.DatabaseDialect;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class EmployeeConsentTest {
    private static final String TENANT = "acme";
    private static final String CONNECTION = "erp-employee-test";
    private static final String SERVICE = "procurement";
    private static final String ISSUER = "https://octop.example/identity";
    private static final String GENERATION = "a".repeat(64);

    @MockitoBean EmployeeOAuth oauth;
    @MockitoBean OAuthAuthorities authorities;
    @Autowired EmployeeAccounts accounts;
    @Autowired ExternalIdentities identities;
    @Autowired PublisherAdmin publisher;
    @Autowired JdbcTemplate jdbc;
    @Autowired DatabaseDialect database;
    @Autowired EmployeeOAuthRevocations revocations;
    @Autowired EmployeeOAuthPolicyReconciler policy;

    @DynamicPropertySource
    static void fixtures(DynamicPropertyRegistry properties) {
        properties.add("EMP_CONNECTORS_FILE", () -> "../docs/examples/erp-employee.connectors.json");
        properties.add("EMP_UPSTREAM_ERP_EMPLOYEE_ASSERTION", () -> Credentials.base64(new byte[32]));
        properties.add("EMP_WRITE_DATA_KEY", () -> Credentials.base64(new byte[32]));
        properties.add("EMP_ENABLE_WRITES", () -> true);
        properties.add("EMP_EMPLOYEE_OAUTH_REVOCATION_POLL_MS", () -> 3600000);
        properties.add("EMP_EMPLOYEE_OAUTH_POLICY_POLL_MS", () -> 3600000);
    }

    @Test
    void recordsConsentRenewsOnceUnderConcurrentUseAndInvalidatesExpiredAndRevokedAccess() {
        String subject = "employee-" + UUID.randomUUID().toString().substring(0, 12);
        String account = "ERP-" + subject;
        var reviewer = context("reviewer", Role.REVIEWER);
        publisher.createAgent(context("author", Role.AUTHOR), subject, "Employee");
        identities.bind(TENANT, subject, ISSUER, subject);
        var employee = new RequestContext(new Actor(TENANT, subject, "Employee", Role.AGENT), UUID.randomUUID().toString(),
                new WorkloadPrincipal(ISSUER, subject), GENERATION);
        when(authorities.workloadState(TENANT, ISSUER, subject)).thenReturn(new OAuthAuthorities.WorkloadState(true, GENERATION));
        var provider = new EmployeeOAuth.Provider(null, "fixture-secret", "fixture-provider");
        when(oauth.provider(TENANT, CONNECTION)).thenReturn(provider);
        when(oauth.authorization(eq(provider), anyString(), anyString())).thenAnswer(invocation ->
                "https://erp.example/authorize?state=" + invocation.getArgument(1, String.class));
        when(oauth.exchange(eq(provider), eq("approval-code"), anyString(), eq(account)))
                .thenReturn(tokens("initial-access", "initial-refresh"));
        when(oauth.refresh(provider, "initial-refresh", account)).thenReturn(tokens("rotated-access", "rotated-refresh"));
        when(oauth.revoke(provider, "initial-refresh")).thenReturn(false, true);
        var approved = accounts.set(reviewer, CONNECTION, subject, new EmployeeAccounts.Change(null, ISSUER, subject, account,
                null, Set.of("CC-OPS"), Instant.now().plusSeconds(1200)));
        assertThat(status(employee).state()).isEqualTo("REQUIRED");
        String state = begin(employee);
        assertThatThrownBy(() -> accounts.consent(employee, CONNECTION, "other", EmployeeAccounts.Action.COMPLETE, state, "approval-code"))
                .isInstanceOf(Problem.class);
        complete(employee, state);
        String consentId = accounts.get(TENANT, CONNECTION, subject).id();
        assertThat(consentId).isNotEqualTo(approved.id());
        byte[] stored = jdbc.queryForObject("SELECT oauth_tokens FROM emp_employee_execution_account WHERE subject=?", byte[].class, subject);
        assertThat(new String(stored, StandardCharsets.UTF_8)).doesNotContain("initial-access", "initial-refresh");
        assertThatThrownBy(() -> complete(employee, state)).isInstanceOf(Problem.class);

        Instant now = Instant.now();
        jdbc.update("""
                UPDATE emp_employee_execution_account SET oauth_access_expires_at=?,oauth_renew_after=? WHERE subject=?
                """, database.timestamp(now.minusSeconds(1)), database.timestamp(now.minusSeconds(2)), subject);
        assertThat(status(employee).state()).isEqualTo("RENEWABLE");
        when(oauth.refresh(provider, "initial-refresh", account))
                .thenThrow(new Problem(503, "EMPLOYEE_OAUTH_UNAVAILABLE", "Temporary ERP outage"))
                .thenReturn(tokens("rotated-access", "rotated-refresh"));
        accounts.maintain(employee, CONNECTION, "CC-OPS");
        assertThat(status(employee).state()).isEqualTo("RENEWABLE");
        assertThatThrownBy(() -> accounts.resolve(employee, CONNECTION, "CC-OPS", false)).isInstanceOf(Problem.class);
        CompletableFuture.allOf(
                CompletableFuture.runAsync(() -> accounts.maintain(employee, CONNECTION, "CC-OPS")),
                CompletableFuture.runAsync(() -> accounts.maintain(employee, CONNECTION, "CC-OPS"))).join();
        verify(oauth, times(2)).refresh(provider, "initial-refresh", account);
        assertThat(accounts.resolve(employee, CONNECTION, "CC-OPS", false).bearer()).isEqualTo("rotated-access");
        assertThat(accounts.get(TENANT, CONNECTION, subject).id()).isEqualTo(consentId);

        jdbc.update("UPDATE emp_employee_execution_account SET oauth_refresh_expires_at=? WHERE subject=?",
                database.timestamp(Instant.now().minusSeconds(1)), subject);
        assertThat(status(employee).state()).isEqualTo("EXPIRED");
        assertThatThrownBy(() -> accounts.resolve(employee, CONNECTION, "CC-OPS", false)).isInstanceOf(Problem.class);
        complete(employee, begin(employee));
        assertThat(accounts.get(TENANT, CONNECTION, subject).id()).isNotEqualTo(consentId);
        String grant = accounts.get(TENANT, CONNECTION, subject).id();
        var revoked = accounts.consent(employee, CONNECTION, SERVICE, EmployeeAccounts.Action.REVOKE, null, null);
        assertThat(revoked.providerRevoked()).isFalse();
        assertThat(revoked.providerRevocation()).isEqualTo("PENDING");
        assertThat(status(employee).state()).isEqualTo("REVOKED");
        assertThatThrownBy(() -> accounts.resolve(employee, CONNECTION, "CC-OPS", false)).isInstanceOf(Problem.class);
        assertThatThrownBy(() -> begin(employee)).isInstanceOf(Problem.class);
        assertThat(accounts.consent(employee, CONNECTION, SERVICE, EmployeeAccounts.Action.REVOKE, null, null)
                .providerRevocation()).isEqualTo("PENDING");
        byte[] queued = jdbc.queryForObject("SELECT refresh_token FROM emp_employee_oauth_revocation WHERE grant_id=?",
                byte[].class, grant);
        assertThat(new String(queued, StandardCharsets.UTF_8)).doesNotContain("initial-access", "initial-refresh");

        // A different provider never receives a token from the old configuration.
        var changed = new EmployeeOAuth.Provider(null, "other-secret", "different-provider");
        when(oauth.provider(TENANT, CONNECTION)).thenReturn(changed);
        revocations.processDue();
        verify(oauth, times(0)).revoke(eq(changed), anyString());
        verify(oauth, times(0)).revoke(eq(provider), anyString());
        assertThat(jdbc.queryForObject("SELECT last_result FROM emp_employee_oauth_revocation WHERE grant_id=?",
                String.class, grant)).isEqualTo("PROVIDER_CHANGED");
        when(oauth.provider(TENANT, CONNECTION)).thenReturn(provider);
        makeDue(grant);
        CompletableFuture.allOf(CompletableFuture.runAsync(revocations::processDue),
                CompletableFuture.runAsync(revocations::processDue)).join();
        verify(oauth, times(1)).revoke(provider, "initial-refresh");
        assertThat(status(employee).providerRevocation()).isEqualTo("PENDING");
        assertThat(jdbc.queryForObject("SELECT last_result FROM emp_employee_oauth_revocation WHERE grant_id=?",
                String.class, grant)).isEqualTo("ERP_UNAVAILABLE");

        // Recover a task left behind by a worker that stopped before recording a result.
        makeDue(grant);
        jdbc.update("""
                UPDATE emp_employee_oauth_revocation SET lease_token=?,lease_until=?
                WHERE grant_id=?
                """, UUID.randomUUID().toString(), database.timestamp(Instant.now().plusSeconds(60)), grant);
        revocations.processDue();
        verify(oauth, times(1)).revoke(provider, "initial-refresh");
        jdbc.update("UPDATE emp_employee_oauth_revocation SET lease_until=? WHERE grant_id=?",
                database.timestamp(Instant.now().minusSeconds(1)), grant);
        revocations.processDue();
        verify(oauth, times(2)).revoke(provider, "initial-refresh");
        assertThat(status(employee).providerRevocation()).isEqualTo("CONFIRMED");
        assertThat(jdbc.queryForList("""
                SELECT result FROM emp_audit WHERE request_id=? AND action='EMPLOYEE_OAUTH_ERP_REVOKE' ORDER BY id
                """, String.class, employee.requestId())).containsExactly("PENDING", "CONFIRMED");
        assertThat(jdbc.queryForObject("SELECT refresh_token FROM emp_employee_oauth_revocation WHERE grant_id=?",
                byte[].class, grant)).isNull();

        complete(employee, begin(employee));
        String replacement = accounts.get(TENANT, CONNECTION, subject).id();
        accounts.set(reviewer, CONNECTION, subject, new EmployeeAccounts.Change(replacement, ISSUER, subject, account,
                null, Set.of("CC-OPS"), Instant.now().plusSeconds(1200)));
        assertThat(status(employee).providerRevocation()).isEqualTo("PENDING");
        assertThatThrownBy(() -> begin(employee)).isInstanceOf(Problem.class);
        makeDue(replacement);
        jdbc.update("UPDATE emp_employee_oauth_revocation SET deadline_at=? WHERE grant_id=?",
                database.timestamp(Instant.now().minusSeconds(1)), replacement);
        revocations.processDue();
        verify(oauth, times(2)).revoke(provider, "initial-refresh");
        assertThat(jdbc.queryForMap("SELECT state, refresh_token FROM emp_employee_oauth_revocation WHERE grant_id=?",
                replacement)).containsEntry("state", "ATTENTION").containsEntry("refresh_token", null);
        complete(employee, begin(employee));

        String observed = accounts.get(TENANT, CONNECTION, subject).id();
        when(authorities.workloadRevocationState(TENANT, ISSUER, subject))
                .thenThrow(new Problem(503, "WORKLOAD_STATUS_UNAVAILABLE", "Temporary directory outage"))
                .thenReturn(new OAuthAuthorities.WorkloadState(true, GENERATION))
                .thenReturn(new OAuthAuthorities.WorkloadState(true, "b".repeat(64)));
        policy.processDue();
        assertThat(status(employee).state()).isEqualTo("ACTIVE");
        makePolicyDue(observed);
        policy.processDue();
        assertThat(status(employee).state()).isEqualTo("ACTIVE");
        accounts.revokeInvalidated(TENANT, CONNECTION, subject, replacement, "WORKLOAD_REVOKED");
        assertThat(status(employee).state()).isEqualTo("ACTIVE");
        makePolicyDue(observed);
        CompletableFuture.allOf(CompletableFuture.runAsync(policy::processDue),
                CompletableFuture.runAsync(policy::processDue)).join();
        verify(authorities, times(3)).workloadRevocationState(TENANT, ISSUER, subject);
        assertThat(status(employee).providerRevocation()).isEqualTo("PENDING");
        assertThatThrownBy(() -> accounts.resolve(employee, CONNECTION, "CC-OPS", false)).isInstanceOf(Problem.class);
        assertThat(jdbc.queryForList("""
                SELECT result FROM emp_audit WHERE tenant=? AND subject=? AND action='EMPLOYEE_OAUTH_POLICY_REVOKE'
                """, String.class, TENANT, subject)).containsExactly("GENERATION_CHANGED");
        revocations.processDue();
        assertThat(status(employee).providerRevocation()).isEqualTo("CONFIRMED");

        complete(employee, begin(employee));
        jdbc.update("UPDATE emp_employee_execution_account SET expires_at=? WHERE subject=?",
                database.timestamp(Instant.now().minusSeconds(1)), subject);
        policy.processDue();
        verify(authorities, times(3)).workloadRevocationState(TENANT, ISSUER, subject);
        assertThat(status(employee).state()).isEqualTo("BLOCKED");
        assertThat(jdbc.queryForList("""
                SELECT result FROM emp_audit WHERE tenant=? AND subject=? AND action='EMPLOYEE_OAUTH_POLICY_REVOKE' ORDER BY id
                """, String.class, TENANT, subject)).containsExactly("GENERATION_CHANGED", "GRANT_EXPIRED");
        revocations.processDue();
    }

    private void makeDue(String grant) {
        jdbc.update("UPDATE emp_employee_oauth_revocation SET next_attempt_at=? WHERE grant_id=?",
                database.timestamp(Instant.now().minusSeconds(1)), grant);
    }

    private void makePolicyDue(String grant) {
        jdbc.update("UPDATE emp_employee_execution_account SET oauth_policy_check_at=? WHERE id=?",
                database.timestamp(Instant.now().minusSeconds(1)), grant);
    }

    private EmployeeAccounts.Consent status(RequestContext employee) {
        return accounts.consent(employee, CONNECTION, SERVICE, EmployeeAccounts.Action.STATUS, null, null);
    }

    private String begin(RequestContext employee) {
        return accounts.consent(employee, CONNECTION, SERVICE, EmployeeAccounts.Action.START, null, null)
                .authorizationUrl().split("state=", 2)[1];
    }

    private void complete(RequestContext employee, String state) {
        assertThat(accounts.consent(employee, CONNECTION, SERVICE, EmployeeAccounts.Action.COMPLETE, state, "approval-code").state())
                .isEqualTo("ACTIVE");
    }

    private static RequestContext context(String subject, Role role) {
        return new RequestContext(new Actor(TENANT, subject, subject, role), UUID.randomUUID().toString());
    }

    private static EmployeeOAuth.Tokens tokens(String access, String refresh) {
        return new EmployeeOAuth.Tokens(access, refresh, Duration.ofMinutes(1), Duration.ofMinutes(10));
    }
}
