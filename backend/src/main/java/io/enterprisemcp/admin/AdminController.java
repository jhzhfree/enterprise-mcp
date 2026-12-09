package io.enterprisemcp.admin;

import com.fasterxml.jackson.databind.JsonNode;
import io.enterprisemcp.config.PublicEndpoints;
import io.enterprisemcp.domain.AuditFilter;
import io.enterprisemcp.domain.Checks;
import io.enterprisemcp.domain.ConnectorCatalogReport;
import io.enterprisemcp.domain.Models.*;
import io.enterprisemcp.domain.Problem;
import io.enterprisemcp.runtime.BusinessConnections;
import io.enterprisemcp.runtime.EmployeeAccounts;
import io.enterprisemcp.runtime.OpenApiDrafts;
import io.enterprisemcp.runtime.OperationCatalog;
import io.enterprisemcp.security.ExternalIdentities.WorkloadRegistration;
import io.enterprisemcp.security.RequestGuard;
import io.enterprisemcp.security.OAuthAuthorities;
import io.enterprisemcp.store.PublisherStore;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.function.Function;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/admin/v1")
public class AdminController {
    private final PublisherAdmin admin;
    private final PublisherStore store;
    private final OperationCatalog catalog;
    private final OAuthAuthorities authorities;
    private final PublicEndpoints endpoints;
    private final OpenApiDrafts openApiDrafts;
    private final ConnectionProfiles profiles;
    private final ConnectorImpacts connectorImpacts;
    private final BusinessConnections businessConnections;
    private final EmployeeAccounts employeeAccounts;
    private final EmployeeRevocationAdmin employeeRevocations;

    public AdminController(PublisherAdmin admin, PublisherStore store, OperationCatalog catalog, OAuthAuthorities authorities,
                           PublicEndpoints endpoints, OpenApiDrafts openApiDrafts, ConnectionProfiles profiles,
                           ConnectorImpacts connectorImpacts, BusinessConnections businessConnections,
                           EmployeeAccounts employeeAccounts, EmployeeRevocationAdmin employeeRevocations) {
        this.admin = admin;
        this.store = store;
        this.catalog = catalog;
        this.authorities = authorities;
        this.endpoints = endpoints;
        this.openApiDrafts = openApiDrafts;
        this.profiles = profiles;
        this.connectorImpacts = connectorImpacts;
        this.businessConnections = businessConnections;
        this.employeeAccounts = employeeAccounts;
        this.employeeRevocations = employeeRevocations;
    }

    record Envelope(Object data, String requestId) {}
    record CreateService(String slug, String name, String description) {}
    record SaveDraft(Long expectedDraftVersion, Draft draft) {}
    record TestDraft(Long expectedDraftVersion) {}
    record Freeze(String version, Long expectedDraftVersion, Long expectedEpoch, String reportId, String summary) {}
    record Revalidate(String sourceReleaseId, Long expectedEpoch, String version, String summary) {}
    record Review(String manifestHash, Boolean approve, String note) {}
    record Activate(String manifestHash, Long expectedEpoch) {}
    record Rollback(String releaseId, Long expectedEpoch, String reason) {}
    record Suspend(Boolean suspended, String reason) {}
    record ConnectionState(Boolean enabled, Long expectedEpoch) {}
    record CreateAgent(String slug, String name) {}
    record IssueKey(int days) {}
    record AgentStatus(Boolean enabled, String reason) {}
    record RevocationReconciliation(String reference) {}
    record IdentityChange(String issuer, String externalSubject, Boolean bind, Boolean managedWorkload) {}
    record SetAccess(Long expectedPolicyEpoch, boolean connect, List<Scope> capabilities) {}

    @GetMapping("/session")
    Envelope session(HttpServletRequest request) {
        return answer(request, actor(request));
    }

    @GetMapping("/features")
    Envelope features(HttpServletRequest request) {
        return answer(request, java.util.Map.of("modern", endpoints.modernEnabled(),
                "publicOrigin", endpoints.configured() ? endpoints.url("") : ""));
    }

    @GetMapping("/services")
    Envelope services(HttpServletRequest request, @RequestParam(defaultValue = "") String after,
                      @RequestParam(defaultValue = "50") int limit) {
        cursor(after, Checks::slug);
        return answer(request, page(store.services(tenant(request), after, count(limit) + 1), limit, ServiceSummary::slug));
    }

    @PostMapping("/services")
    @ResponseStatus(HttpStatus.CREATED)
    Envelope create(HttpServletRequest request, @RequestBody CreateService form) {
        return answer(request, admin.create(context(request), form.slug(), form.name(), form.description()));
    }

    @GetMapping("/services/{slug}")
    Envelope service(HttpServletRequest request, @PathVariable String slug) {
        return answer(request, store.service(tenant(request), slug));
    }

    @GetMapping("/services/{slug}/connection-profile")
    Envelope connectionProfile(HttpServletRequest request, @PathVariable String slug) {
        String tenant = tenant(request);
        store.pointer(tenant, slug);
        return answer(request, profiles.forService(tenant, slug));
    }

    @PutMapping("/services/{slug}/draft")
    Envelope draft(HttpServletRequest request, @PathVariable String slug, @RequestBody SaveDraft form) {
        return answer(request, admin.save(context(request), slug, form.expectedDraftVersion(), form.draft()));
    }

    @PostMapping(value = "/services/{slug}/openapi-preview", consumes = "application/json")
    Envelope previewOpenApi(HttpServletRequest request, @PathVariable String slug, @RequestBody JsonNode document) {
        Actor actor = actor(request);
        actor.require(Role.AUTHOR);
        store.pointer(actor.tenant(), slug);
        return answer(request, openApiDrafts.preview(actor.tenant(), document));
    }

    @PostMapping("/services/{slug}/tests")
    @ResponseStatus(HttpStatus.CREATED)
    Envelope test(HttpServletRequest request, @PathVariable String slug, @RequestBody TestDraft form) {
        return answer(request, admin.test(context(request), slug, form.expectedDraftVersion()));
    }

    @GetMapping("/services/{slug}/tests/latest")
    Envelope latestTest(HttpServletRequest request, @PathVariable String slug) {
        String tenant = tenant(request);
        return answer(request, store.latestReport(tenant, slug, store.service(tenant, slug).draftVersion()));
    }

    @GetMapping("/services/{slug}/tests/{id}")
    Envelope testReport(HttpServletRequest request, @PathVariable String slug, @PathVariable String id) {
        return answer(request, store.report(tenant(request), slug, id));
    }

    @GetMapping("/operations")
    Envelope operations(HttpServletRequest request) {
        return answer(request, catalog.visible(tenant(request)));
    }

    @GetMapping("/business-connections")
    Envelope businessConnections(HttpServletRequest request) {
        return answer(request, businessConnections.list(tenant(request)));
    }

    @PutMapping("/business-connections/{key}/state")
    Envelope connectionState(HttpServletRequest request, @PathVariable String key, @RequestBody ConnectionState form) {
        return answer(request, businessConnections.setEnabled(context(request), key, form.enabled(), form.expectedEpoch()));
    }

    @GetMapping("/business-connections/{key}/employee-accounts/{subject}")
    Envelope employeeAccount(HttpServletRequest request, @PathVariable String key, @PathVariable String subject) {
        return answer(request, employeeAccounts.get(tenant(request), key, subject));
    }

    @PutMapping("/business-connections/{key}/employee-accounts/{subject}")
    Envelope setEmployeeAccount(HttpServletRequest request, @PathVariable String key, @PathVariable String subject,
                                @RequestBody EmployeeAccounts.Change form) {
        return answer(request, employeeAccounts.set(context(request), key, subject, form));
    }

    @DeleteMapping("/business-connections/{key}/employee-accounts/{subject}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void revokeEmployeeAccount(HttpServletRequest request, @PathVariable String key, @PathVariable String subject,
                               @RequestParam String expectedId) {
        employeeAccounts.revoke(context(request), key, subject, expectedId);
    }

    @GetMapping("/employee-revocations")
    Envelope employeeRevocations(HttpServletRequest request, @RequestParam(required = false) String connection,
                                 @RequestParam(required = false) String subject,
                                 @RequestParam(required = false) EmployeeRevocationAdmin.State state,
                                 @RequestParam(defaultValue = "9223372036854775807") long before,
                                 @RequestParam(defaultValue = "50") int limit) {
        return answer(request, employeeRevocations.list(actor(request), connection, subject, state, before, count(limit)));
    }

    @PostMapping("/employee-revocations/{grant}/reconciliation")
    Envelope reconcileEmployeeRevocation(HttpServletRequest request, @PathVariable String grant,
                                         @RequestBody RevocationReconciliation form) {
        return answer(request, employeeRevocations.reconcile(context(request), grant, form.reference()));
    }

    @PostMapping(value = "/operations/impact", consumes = "application/json")
    Envelope connectorImpact(HttpServletRequest request, @RequestBody ConnectorCatalogReport report,
                             @RequestParam(defaultValue = "") String after, @RequestParam(defaultValue = "20") int limit) {
        cursor(after, Checks::slug);
        return answer(request, connectorImpacts.preview(actor(request), report, after, count(limit)));
    }

    @GetMapping("/services/{slug}/releases")
    Envelope releases(HttpServletRequest request, @PathVariable String slug, @RequestParam(defaultValue = "50") int limit) {
        store.service(tenant(request), slug);
        return answer(request, store.releases(tenant(request), slug, count(limit)));
    }

    @GetMapping("/services/{slug}/releases/{id}")
    Envelope release(HttpServletRequest request, @PathVariable String slug, @PathVariable String id) {
        return answer(request, store.frozen(tenant(request), slug, id));
    }

    @GetMapping("/services/{slug}/releases/{id}/impact")
    Envelope releaseImpact(HttpServletRequest request, @PathVariable String slug, @PathVariable String id) {
        return answer(request, admin.releaseImpact(context(request), slug, id));
    }

    @PostMapping("/services/{slug}/releases")
    @ResponseStatus(HttpStatus.CREATED)
    Envelope freeze(HttpServletRequest request, @PathVariable String slug, @RequestBody Freeze form) {
        return answer(request, admin.candidate(context(request), slug, form.version(), form.expectedDraftVersion(),
                form.expectedEpoch(), form.reportId(), form.summary()));
    }

    @PostMapping("/services/{slug}/releases/revalidate")
    ResponseEntity<Envelope> revalidate(HttpServletRequest request, @PathVariable String slug, @RequestBody Revalidate form) {
        Revalidation result = admin.revalidate(context(request), slug, form.sourceReleaseId(), form.expectedEpoch(),
                form.version(), form.summary());
        return ResponseEntity.status(result.candidate() == null ? HttpStatus.OK : HttpStatus.CREATED)
                .body(answer(request, result));
    }

    @PostMapping("/services/{slug}/releases/{id}/review")
    Envelope review(HttpServletRequest request, @PathVariable String slug, @PathVariable String id, @RequestBody Review form) {
        Checks.demand(form.approve() != null, "The review decision is required.");
        return answer(request, admin.review(context(request), slug, id, form.manifestHash(), form.approve(), form.note()));
    }

    @PostMapping("/services/{slug}/releases/{id}/activate")
    Envelope activate(HttpServletRequest request, @PathVariable String slug, @PathVariable String id, @RequestBody Activate form) {
        return answer(request, admin.activate(context(request), slug, id, form.manifestHash(), form.expectedEpoch()));
    }

    @PostMapping("/services/{slug}/rollback")
    Envelope rollback(HttpServletRequest request, @PathVariable String slug, @RequestBody Rollback form) {
        Checks.demand(Checks.uuid(form.releaseId()), "A release ID is required.");
        return answer(request, admin.rollback(context(request), slug, form.releaseId(), form.expectedEpoch(), form.reason()));
    }

    @PutMapping("/services/{slug}/suspension")
    Envelope suspend(HttpServletRequest request, @PathVariable String slug, @RequestBody Suspend form) {
        Checks.demand(form.suspended() != null, "The suspended state is required.");
        return answer(request, admin.setSuspended(context(request), slug, form.suspended(), form.reason()));
    }

    @GetMapping("/subjects")
    Envelope subjects(HttpServletRequest request, @RequestParam(defaultValue = "") String after,
                      @RequestParam(defaultValue = "50") int limit) {
        cursor(after, Checks::slug);
        return answer(request, page(store.subjects(tenant(request), after, count(limit) + 1), limit, Subject::slug));
    }

    @PostMapping("/subjects")
    @ResponseStatus(HttpStatus.CREATED)
    Envelope agent(HttpServletRequest request, @RequestBody CreateAgent form) {
        return answer(request, admin.createAgent(context(request), form.slug(), form.name()));
    }

    @GetMapping("/oauth/issuers")
    Envelope issuers(HttpServletRequest request) {
        return answer(request, authorities.issuers(tenant(request)));
    }

    @GetMapping("/oauth/issuer-profiles")
    Envelope issuerProfiles(HttpServletRequest request) {
        return answer(request, authorities.bindingIssuers(tenant(request)));
    }

    @PutMapping("/subjects/{slug}/status")
    Envelope agentStatus(HttpServletRequest request, @PathVariable String slug, @RequestBody AgentStatus form) {
        Checks.demand(form.enabled() != null, "The Agent's enabled state is required.");
        return answer(request, admin.setAgentEnabled(context(request), slug, form.enabled(), form.reason()));
    }

    @PutMapping("/subjects/{slug}/external-identity")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void changeIdentity(HttpServletRequest request, @PathVariable String slug, @RequestBody IdentityChange form) {
        Checks.demand(form.bind() != null, "The identity binding decision is required.");
        admin.changeIdentity(context(request), slug, form.issuer(), form.externalSubject(), form.bind(),
                Boolean.TRUE.equals(form.managedWorkload()));
    }

    @GetMapping("/subjects/{slug}/managed-workloads")
    Envelope workloadRegistrations(HttpServletRequest request, @PathVariable String slug,
                                    @RequestParam(defaultValue = "") String after,
                                    @RequestParam(defaultValue = "50") int limit) {
        cursor(after, AdminController::recordId);
        var rows = admin.workloadRegistrations(context(request), slug, after, count(limit) + 1);
        return answer(request, page(rows, limit, WorkloadRegistration::id));
    }

    @DeleteMapping("/subjects/{slug}/managed-workloads/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void unbindWorkload(HttpServletRequest request, @PathVariable String slug, @PathVariable String id) {
        Checks.demand(recordId(id), "Invalid workload registration ID.");
        admin.unbindWorkload(context(request), slug, id);
    }

    @GetMapping("/subjects/{slug}/api-keys")
    Envelope keys(HttpServletRequest request, @PathVariable String slug, @RequestParam(defaultValue = "") String after,
                  @RequestParam(defaultValue = "50") int limit) {
        actor(request).require(Role.AUTHOR);
        cursor(after, AdminController::recordId);
        if (store.subject(tenant(request), slug).role() != Role.AGENT) {
            throw Problem.missing();
        }
        return answer(request, page(store.keys(tenant(request), slug, after, count(limit) + 1), limit, KeyInfo::id));
    }

    @PostMapping("/subjects/{slug}/api-keys")
    @ResponseStatus(HttpStatus.CREATED)
    Envelope issue(HttpServletRequest request, @PathVariable String slug, @RequestBody IssueKey form) {
        return answer(request, admin.issue(context(request), slug, form.days()));
    }

    @PostMapping("/api-keys/{id}/revoke")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void revoke(HttpServletRequest request, @PathVariable String id) {
        admin.revoke(context(request), id);
    }

    @GetMapping("/services/{slug}/grants/{subject}")
    Envelope access(HttpServletRequest request, @PathVariable String slug, @PathVariable String subject) {
        return answer(request, admin.access(context(request), slug, subject));
    }

    @GetMapping("/services/{slug}/grants/{subject}/check")
    Envelope checkAccess(HttpServletRequest request, @PathVariable String slug, @PathVariable String subject,
                         @RequestParam(required = false) String asset) {
        return answer(request, admin.checkAccess(context(request), slug, subject, asset));
    }

    @PutMapping("/services/{slug}/grants/{subject}")
    Envelope access(HttpServletRequest request, @PathVariable String slug, @PathVariable String subject,
                    @RequestBody SetAccess form) {
        return answer(request, admin.replaceAccess(context(request), slug, subject, form.expectedPolicyEpoch(),
                new Access(form.connect(), form.capabilities())));
    }

    @GetMapping("/audit")
    Envelope audit(HttpServletRequest request, @ModelAttribute AuditFilter filter,
                   @RequestParam(defaultValue = "9223372036854775807") long before,
                   @RequestParam(defaultValue = "50") int limit) {
        return answer(request, admin.audit(context(request), filter, before, count(limit)));
    }

    @GetMapping("/audit/export")
    Envelope exportAudit(HttpServletRequest request, @ModelAttribute AuditFilter filter,
                         @RequestParam(defaultValue = "9223372036854775807") long before,
                         @RequestParam(defaultValue = "" + PublisherAdmin.AUDIT_EXPORT_LIMIT) int limit) {
        return answer(request, admin.exportAudit(context(request), filter, before, limit));
    }

    private static <T> Page<T> page(List<T> rows, int limit, Function<T, String> key) {
        return rows.size() > limit ? new Page<>(rows.subList(0, limit), key.apply(rows.get(limit - 1))) : new Page<>(rows, null);
    }

    private static int count(int limit) {
        Checks.demand(limit >= 1 && limit <= 100, "Limit must be between 1 and 100.");
        return limit;
    }

    private static void cursor(String value, java.util.function.Predicate<String> valid) {
        Checks.demand(value.isEmpty() || valid.test(value), "Invalid management cursor.");
    }

    private static boolean recordId(String value) {
        return value.matches("[0-9a-f]{32}");
    }

    static Envelope answer(HttpServletRequest request, Object data) {
        return new Envelope(data, context(request).requestId());
    }

    private static Actor actor(HttpServletRequest request) {
        return context(request).actor();
    }

    private static String tenant(HttpServletRequest request) {
        return actor(request).tenant();
    }

    static RequestContext context(HttpServletRequest request) {
        RequestContext context = (RequestContext) request.getAttribute(RequestGuard.CONTEXT);
        if (context == null) {
            throw new Problem(401, "UNAUTHORIZED", "A valid API key is required.");
        }
        return context;
    }
}
