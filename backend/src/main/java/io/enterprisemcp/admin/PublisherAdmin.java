package io.enterprisemcp.admin;

import io.enterprisemcp.config.JsonSupport;
import io.enterprisemcp.domain.AccessReadiness;
import io.enterprisemcp.domain.AccessReadiness.CapabilityCheck;
import io.enterprisemcp.domain.AccessReadiness.ConnectionIssue;
import io.enterprisemcp.domain.AccessReadiness.Verdict;
import io.enterprisemcp.domain.AuditFilter;
import io.enterprisemcp.domain.Checks;
import io.enterprisemcp.domain.Models.*;
import io.enterprisemcp.domain.Problem;
import io.enterprisemcp.domain.ReleaseImpact;
import io.enterprisemcp.runtime.CapabilityContracts;
import io.enterprisemcp.runtime.ReleaseImpactAnalysis;
import io.enterprisemcp.security.Credentials;
import io.enterprisemcp.security.ExternalIdentities;
import io.enterprisemcp.security.ExternalIdentities.WorkloadRegistration;
import io.enterprisemcp.security.OAuthAuthorities;
import io.enterprisemcp.store.PublisherStore;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@org.springframework.stereotype.Service
public class PublisherAdmin {
    static final int AUDIT_EXPORT_LIMIT = 1_000;
    private final PublisherStore store;
    private final CapabilityContracts contracts;
    private final JsonSupport json;
    private final Credentials credentials;
    private final ExternalIdentities externalIdentities;
    private final OAuthAuthorities authorities;

    public PublisherAdmin(PublisherStore store, CapabilityContracts contracts, JsonSupport json, Credentials credentials,
                          ExternalIdentities externalIdentities, OAuthAuthorities authorities) {
        this.store = store;
        this.contracts = contracts;
        this.json = json;
        this.credentials = credentials;
        this.externalIdentities = externalIdentities;
        this.authorities = authorities;
    }

    @Transactional
    public Service create(RequestContext request, String slug, String name, String description) {
        request.actor().require(Role.AUTHOR);
        Checks.demand(Checks.slug(slug), "Invalid service slug.");
        String tenant = request.actor().tenant();
        Manifest manifest = contracts.freeze(tenant, new Draft(name, description, "", List.of()));
        store.insertService(tenant, slug, manifest.draft());
        log(request, slug, null, "SERVICE_CREATE", slug, "OK");
        return store.service(tenant, slug);
    }

    @Transactional
    public Service save(RequestContext request, String slug, Long expectedVersion, Draft draft) {
        request.actor().require(Role.AUTHOR);
        Checks.demand(draft != null, "A draft is required.");
        String tenant = request.actor().tenant();
        var service = store.lockService(tenant, slug);
        expect(expectedVersion, service.draftVersion(), "Draft");
        Manifest manifest = contracts.freeze(tenant, draft);
        store.updateDraft(tenant, slug, manifest.draft());
        log(request, slug, null, "DRAFT_SAVE", json.hash(manifest), "OK");
        return store.service(tenant, slug);
    }

    @Transactional
    public TestReport test(RequestContext request, String slug, Long expectedVersion) {
        request.actor().require(Role.AUTHOR);
        String tenant = request.actor().tenant();
        var service = store.lockService(tenant, slug);
        expect(expectedVersion, service.draftVersion(), "Draft");
        Manifest manifest = contracts.freeze(tenant, service.draft());
        TestReport report = verifyManifest(tenant, slug, manifest, service.draftVersion(), null);
        log(request, slug, null, "DRAFT_TEST", report.id(), report.passed() ? "OK" : "FAILED");
        return report;
    }

    @Transactional
    public Release candidate(RequestContext request, String slug, String version, Long draftVersion,
                             Long epoch, String reportId, String summary) {
        request.actor().require(Role.AUTHOR);
        Checks.demand(Checks.version(version), "Use a major.minor.patch release version.");
        Checks.demand(Checks.uuid(reportId), "A fixture test report is required.");
        Checks.text(summary, 400, "Change summary");
        String tenant = request.actor().tenant();
        var service = store.lockService(tenant, slug);
        expect(draftVersion, service.draftVersion(), "Draft");
        expect(epoch, service.activationEpoch(), "Activation");
        Manifest manifest = contracts.freeze(tenant, service.draft());
        String hash = json.hash(manifest);
        TestReport report = store.report(tenant, slug, reportId);
        if (!report.passed() || !Objects.equals(report.draftVersion(), service.draftVersion()) || !hash.equals(report.manifestHash())) {
            throw Problem.conflict("The current draft needs a matching passed fixture report.");
        }
        return freezeCandidate(request, slug, version, service.activationEpoch(), summary, manifest, report);
    }

    @Transactional
    public Revalidation revalidate(RequestContext request, String slug, String sourceReleaseId, Long epoch,
                                   String version, String summary) {
        request.actor().require(Role.AUTHOR);
        Checks.demand(Checks.uuid(sourceReleaseId), "An active release ID is required.");
        Checks.demand(Checks.version(version), "Use a major.minor.patch release version.");
        Checks.text(summary, 400, "Change summary");
        String tenant = request.actor().tenant();
        var service = store.lockService(tenant, slug);
        expect(epoch, service.activationEpoch(), "Activation");
        if (!sourceReleaseId.equals(service.activeReleaseId())) {
            throw Problem.conflict("The selected release is no longer active.");
        }
        FrozenRelease source = store.frozen(tenant, slug, sourceReleaseId);
        Manifest manifest = contracts.freeze(tenant, source.manifest().draft());
        TestReport report = verifyManifest(tenant, slug, manifest, null, sourceReleaseId);
        log(request, slug, sourceReleaseId, "RELEASE_REVALIDATE", report.id(), report.passed() ? "OK" : "FAILED");
        Release candidate = report.passed()
                ? freezeCandidate(request, slug, version, service.activationEpoch(), summary, manifest, report) : null;
        return new Revalidation(report, candidate);
    }

    private TestReport verifyManifest(String tenant, String slug, Manifest manifest, Long draftVersion, String sourceReleaseId) {
        Checks.demand(!manifest.draft().capabilities().isEmpty(), "Add a capability before running fixture tests.");
        List<TestCase> cases = contracts.verifyFixture(tenant, manifest.draft());
        TestReport report = new TestReport(id(), draftVersion, json.hash(manifest), cases,
                cases.stream().allMatch(TestCase::passed), Instant.now(), sourceReleaseId, null);
        store.insertReport(tenant, slug, report);
        return store.report(tenant, slug, report.id());
    }

    private Release freezeCandidate(RequestContext request, String slug, String version, long epoch,
                                    String summary, Manifest manifest, TestReport report) {
        String tenant = request.actor().tenant();
        Release release = new Release(id(), version, report.manifestHash(), epoch, report.id(), request.actor().subject(),
                summary, ReviewState.CANDIDATE, null, null, Instant.now(), false);
        store.insertRelease(tenant, slug, release, manifest);
        log(request, slug, release.id(), "RELEASE_FREEZE", release.manifestHash(), "OK");
        return store.frozen(tenant, slug, release.id()).release();
    }

    @Transactional
    public Release review(RequestContext request, String slug, String id, String hash, boolean approve, String note) {
        request.actor().require(Role.REVIEWER);
        Checks.text(note, 400, "Review note");
        String tenant = request.actor().tenant();
        store.lockService(tenant, slug);
        FrozenRelease frozen = store.frozen(tenant, slug, id);
        Release release = frozen.release();
        requireHash(hash, release);
        if (release.state() != ReviewState.CANDIDATE) {
            throw Problem.conflict("This candidate has already been reviewed.");
        }
        if (release.author().equals(request.actor().subject())) {
            throw Problem.forbidden();
        }
        if (approve) {
            contracts.requireCurrentOperations(tenant, frozen.manifest());
        }
        ReviewState state = approve ? ReviewState.APPROVED : ReviewState.REJECTED;
        store.review(tenant, slug, id, state, request.actor().subject(), note);
        log(request, slug, id, "RELEASE_REVIEW", release.manifestHash(), state.name());
        return store.frozen(tenant, slug, id).release();
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ReleaseImpact releaseImpact(RequestContext request, String slug, String id) {
        if (request.actor().role() == Role.AGENT) {
            throw Problem.forbidden();
        }
        String tenant = request.actor().tenant();
        var pointer = store.pointer(tenant, slug);
        FrozenRelease target = store.frozen(tenant, slug, id);
        FrozenRelease baseline = null;
        if (pointer.releaseId() != null) {
            baseline = pointer.releaseId().equals(id) ? target : store.frozen(tenant, slug, pointer.releaseId());
        }
        Manifest previous = baseline == null ? null : baseline.manifest();
        Manifest next = target.manifest();
        List<ReleaseImpact.Change> changes = next.equals(previous) ? List.of()
                : ReleaseImpactAnalysis.compare(previous, next, store.grantedAgentCounts(tenant, slug));
        var unavailable = next.draft().capabilities().stream()
                .filter(capability -> !contracts.operationAvailable(tenant, next, capability))
                .map(capability -> new CapabilityRef(capability.kind(), capability.key())).toList();
        return new ReleaseImpact(slug, baseline == null ? null : new ReleaseImpact.Version(baseline.release().id(), baseline.release().version()),
                new ReleaseImpact.Version(target.release().id(), target.release().version()), pointer.activationEpoch(), pointer.policyEpoch(),
                previous != null && !Objects.equals(previous.draft().instructions(), next.draft().instructions()), unavailable, changes);
    }

    @Transactional
    public Service activate(RequestContext request, String slug, String id, String hash,
                                                          Long expectedEpoch) {
        request.actor().require(Role.AUTHOR);
        String tenant = request.actor().tenant();
        var service = store.lockService(tenant, slug);
        expect(expectedEpoch, service.activationEpoch(), "Activation");
        FrozenRelease frozen = store.frozen(tenant, slug, id);
        Release release = frozen.release();
        requireHash(hash, release);
        if (release.state() != ReviewState.APPROVED || release.baseEpoch() != service.activationEpoch()) {
            throw Problem.conflict("An approved candidate from the current activation epoch is required.");
        }
        contracts.requireCurrentOperations(tenant, frozen.manifest());
        store.activate(tenant, service, id, request.actor().subject(), "ACTIVATE", release.summary());
        log(request, slug, id, "RELEASE_ACTIVATE", release.manifestHash(), "OK");
        return store.service(tenant, slug);
    }

    @Transactional
    public Service rollback(RequestContext request, String slug, String id, Long expectedEpoch,
                                                          String reason) {
        request.actor().require(Role.REVIEWER);
        Checks.text(reason, 400, "Rollback reason");
        String tenant = request.actor().tenant();
        var service = store.lockService(tenant, slug);
        expect(expectedEpoch, service.activationEpoch(), "Activation");
        FrozenRelease frozen = store.frozen(tenant, slug, id);
        if (!frozen.release().activatedBefore() || id.equals(service.activeReleaseId())) {
            throw Problem.conflict("Choose a previously activated release other than the current one.");
        }
        contracts.requireCurrentOperations(tenant, frozen.manifest());
        store.activate(tenant, service, id, request.actor().subject(), "ROLLBACK", reason);
        log(request, slug, id, "RELEASE_ROLLBACK", frozen.release().manifestHash(), "OK");
        return store.service(tenant, slug);
    }

    @Transactional
    public Service setSuspended(RequestContext request, String slug, boolean suspend, String reason) {
        request.actor().require(Role.REVIEWER);
        Checks.text(reason, 400, "Reason");
        String tenant = request.actor().tenant();
        var service = store.lockService(tenant, slug);
        if (service.suspended() == suspend) {
            return service;
        }
        if (!suspend && service.activeReleaseId() != null) {
            contracts.requireCurrentOperations(tenant, store.frozen(tenant, slug, service.activeReleaseId()).manifest());
        }
        store.setSuspended(tenant, slug, suspend);
        log(request, slug, service.activeReleaseId(), suspend ? "SERVICE_SUSPEND" : "SERVICE_RESUME", slug, "OK");
        return store.service(tenant, slug);
    }

    @Transactional
    public Subject createAgent(RequestContext request, String slug, String name) {
        request.actor().require(Role.AUTHOR);
        Checks.demand(Checks.slug(slug), "Invalid Agent slug.");
        Checks.text(name, 120, "Agent name");
        String tenant = request.actor().tenant();
        store.insertAgent(tenant, slug, name);
        log(request, null, null, "AGENT_CREATE", slug, "OK");
        return store.subject(tenant, slug);
    }

    @Transactional
    public Subject setAgentEnabled(RequestContext request, String slug, boolean enabled, String reason) {
        request.actor().require(Role.AUTHOR);
        Checks.text(reason, 400, "Reason");
        String tenant = request.actor().tenant();
        requireAgent(tenant, slug);
        store.setAgentEnabled(tenant, slug, enabled);
        log(request, null, null, enabled ? "AGENT_ENABLE" : "AGENT_SUSPEND", slug, "OK");
        return store.subject(tenant, slug);
    }

    @Transactional
    public void changeIdentity(RequestContext request, String slug, String issuer, String externalSubject,
                               boolean bind, boolean managedWorkload) {
        request.actor().require(Role.AUTHOR);
        String tenant = request.actor().tenant();
        requireAgent(tenant, slug);
        if (bind && managedWorkload) {
            authorities.requireManagedWorkload(tenant, issuer, externalSubject);
            externalIdentities.bindManagedWorkload(tenant, slug, issuer, externalSubject);
        } else if (bind) {
            authorities.requireIssuer(tenant, issuer);
            externalIdentities.bind(tenant, slug, issuer, externalSubject);
        } else {
            Checks.text(issuer, 512, "Issuer");
            if (!externalIdentities.unbind(tenant, slug, issuer, externalSubject)) {
                throw Problem.missing();
            }
        }
        String action = bind ? "IDENTITY_BIND" : "IDENTITY_UNBIND";
        log(request, null, null, bind && managedWorkload ? "WORKLOAD_ADMIT" : action, slug, "OK");
    }

    @Transactional(readOnly = true)
    public List<WorkloadRegistration> workloadRegistrations(RequestContext request, String slug, String after, int limit) {
        request.actor().require(Role.AUTHOR);
        String tenant = request.actor().tenant();
        requireAgent(tenant, slug);
        return externalIdentities.workloadRegistrations(tenant, slug, after, limit);
    }

    @Transactional
    public void unbindWorkload(RequestContext request, String slug, String id) {
        request.actor().require(Role.AUTHOR);
        String tenant = request.actor().tenant();
        requireAgent(tenant, slug);
        if (!externalIdentities.unbindWorkload(tenant, slug, id)) {
            throw Problem.missing();
        }
        log(request, null, null, "WORKLOAD_UNBIND", slug, "OK");
    }

    @Transactional
    public IssuedKey issue(RequestContext request, String slug, int days) {
        request.actor().require(Role.AUTHOR);
        Checks.demand(days > 0 && days <= 90, "Key validity must be between 1 and 90 days.");
        String tenant = request.actor().tenant();
        requireAgent(tenant, slug);
        IssuedKey key = credentials.issue(tenant, slug, days);
        log(request, null, null, "KEY_ISSUE", key.id(), "OK");
        return key;
    }

    @Transactional
    public void revoke(RequestContext request, String id) {
        request.actor().require(Role.AUTHOR);
        if (!store.revokeAgentKey(request.actor().tenant(), id)) {
            throw Problem.missing();
        }
        log(request, null, null, "KEY_REVOKE", id, "OK");
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public AccessView access(RequestContext request, String slug, String subject) {
        String tenant = request.actor().tenant();
        var pointer = store.pointer(tenant, slug);
        requireAgent(tenant, subject);
        return AccessView.at(store.access(tenant, slug, subject), pointer.policyEpoch());
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public AccessReadiness checkAccess(RequestContext request, String slug, String subject, String asset) {
        if (request.actor().role() == Role.AGENT) {
            throw Problem.forbidden();
        }
        Checks.demand(asset == null || Checks.asset(asset), "Invalid asset identifier.");
        String tenant = request.actor().tenant();
        var pointer = store.pointer(tenant, slug);
        Subject agent = requireAgent(tenant, subject);
        Access access = store.access(tenant, slug, subject);
        List<ConnectionIssue> issues = new ArrayList<>();
        if (pointer.releaseId() == null) issues.add(ConnectionIssue.SERVICE_UNPUBLISHED);
        if (pointer.suspended()) issues.add(ConnectionIssue.SERVICE_SUSPENDED);
        if (!agent.enabled()) issues.add(ConnectionIssue.AGENT_DISABLED);
        if (!access.connect()) issues.add(ConnectionIssue.CONNECTION_NOT_GRANTED);

        FrozenRelease frozen = pointer.releaseId() == null ? null : store.frozen(tenant, slug, pointer.releaseId());
        var scopes = access.scopeIndex();
        List<CapabilityCheck> capabilities = frozen == null ? List.of() : frozen.manifest().draft().capabilities().stream()
                .map(capability -> checkCapability(tenant, frozen.manifest(), capability,
                        scopes.get(new CapabilityRef(capability.kind(), capability.key())), asset, issues.isEmpty()))
                .toList();
        return new AccessReadiness(slug, subject, asset, pointer.releaseId(), frozen == null ? null : frozen.release().version(),
                pointer.activationEpoch(), pointer.policyEpoch(), Instant.now(), List.copyOf(issues), capabilities);
    }

    private CapabilityCheck checkCapability(String tenant, Manifest manifest, Capability capability, Scope scope,
                                            String asset, boolean connected) {
        String key = capability.key();
        Kind kind = capability.kind();
        String title = capability.title();
        if (!connected) {
            return new CapabilityCheck(kind, key, title, Verdict.CONNECTION_BLOCKED, Verdict.CONNECTION_BLOCKED);
        }
        var permission = contracts.permissions(tenant, manifest, capability, scope);
        if (!permission.operationAvailable()) {
            return new CapabilityCheck(kind, key, title, Verdict.OPERATION_UNAVAILABLE, Verdict.OPERATION_UNAVAILABLE);
        }
        Verdict discovery = permission.discover() ? Verdict.ALLOWED : Verdict.DISCOVERY_NOT_GRANTED;
        Verdict invocation = invocationVerdict(tenant, capability, permission, asset);
        return new CapabilityCheck(kind, key, title, discovery, invocation);
    }

    private Verdict invocationVerdict(String tenant, Capability capability, CapabilityContracts.Permissions permission, String asset) {
        if (!permission.use()) return Verdict.INVOCATION_NOT_GRANTED;
        Scope scope = permission.scope();
        if (capability.kind().assetBound()) {
            if (asset == null) return Verdict.ASSET_REQUIRED;
            if (!scope.permitsAsset(asset)) return Verdict.ASSET_NOT_GRANTED;
        }
        if (contracts.writes(tenant, capability)) {
            return scope.maySubmitWrite() ? Verdict.WRITE_APPROVAL_REQUIRED : Verdict.WRITE_SUBMISSION_NOT_GRANTED;
        }
        return Verdict.ALLOWED;
    }

    @Transactional
    public AccessView replaceAccess(RequestContext request, String slug, String subject, Long expectedPolicyEpoch, Access access) {
        request.actor().require(Role.AUTHOR);
        String tenant = request.actor().tenant();
        var service = store.lockService(tenant, slug);
        requireAgent(tenant, subject);
        expect(expectedPolicyEpoch, service.policyEpoch(), "Policy");
        Checks.demand(access.capabilities() != null && access.capabilities().size() <= 100,
                "Invalid access configuration.");
        Checks.demand(access.connect() || access.capabilities().isEmpty(), "Disabled access must have an empty capability list.");
        Set<CapabilityRef> allowed = new HashSet<>();
        Set<CapabilityRef> writeCapable = new HashSet<>();
        collectCapabilities(tenant, service.draft().capabilities(), allowed, writeCapable);
        if (service.activeReleaseId() != null) {
            collectCapabilities(tenant, store.frozen(tenant, slug, service.activeReleaseId()).manifest().draft().capabilities(),
                    allowed, writeCapable);
        }
        Set<CapabilityRef> seen = new HashSet<>();
        for (Scope scope : access.capabilities()) {
            Checks.demand(scope != null && allowed.contains(scope.ref()) && seen.add(scope.ref())
                    && (scope.discover() || scope.use()) && scope.allowedAssets() != null && scope.allowedAssets().size() <= 100
                    && scope.allowedAssets().stream().allMatch(Checks::asset), "Invalid capability grant.");
            Checks.demand(!scope.maySubmitWrite() || (scope.use() && writeCapable.contains(scope.ref())),
                    "Write submission requires a registered write tool and invocation access.");
            boolean assetBound = scope.kind().assetBound();
            Checks.demand(assetBound ? !scope.allowedAssets().isEmpty() : scope.allowedAssets().isEmpty(),
                    "Tools and resource templates need an explicit asset allowlist.");
        }
        store.replaceAccess(tenant, slug, subject, access);
        log(request, slug, service.activeReleaseId(), "GRANT_REPLACE", subject, access.connect() ? "OK" : "REVOKED");
        return AccessView.at(access, service.policyEpoch() + 1);
    }

    public Page<AuditEvent> audit(RequestContext request, AuditFilter filter, long before, int limit) {
        if (request.actor().role() == Role.AGENT) {
            throw Problem.forbidden();
        }
        Checks.demand(before > 0, "Invalid audit cursor.");
        Checks.demand(limit >= 1 && limit <= AUDIT_EXPORT_LIMIT, "Audit limit must be between 1 and 1000.");
        filter.validate();
        List<AuditEvent> rows = store.auditEvents(request.actor().tenant(), filter, before, limit + 1);
        return rows.size() > limit ? new Page<>(rows.subList(0, limit), rows.get(limit - 1).id()) : new Page<>(rows, null);
    }

    @Transactional
    public AuditExport exportAudit(RequestContext request, AuditFilter filter, long before, int limit) {
        Page<AuditEvent> page = audit(request, filter, before, limit);
        log(request, filter.service(), filter.releaseId(), "AUDIT_EXPORT", Integer.toString(page.items().size()),
                page.nextCursor() == null ? "OK" : "PARTIAL");
        return new AuditExport(1, request.actor().tenant(), request.actor().subject(), request.requestId(), Instant.now(),
                filter, before == Long.MAX_VALUE ? null : Long.toString(before), page.items(), page.nextCursor());
    }

    private void collectCapabilities(String tenant, List<Capability> capabilities, Set<CapabilityRef> allowed,
                                     Set<CapabilityRef> writeCapable) {
        for (Capability capability : capabilities) {
            var ref = new CapabilityRef(capability.kind(), capability.key());
            allowed.add(ref);
            if (contracts.writes(tenant, capability)) {
                writeCapable.add(ref);
            }
        }
    }

    private Subject requireAgent(String tenant, String slug) {
        Subject subject = store.subject(tenant, slug);
        if (subject.role() != Role.AGENT) {
            throw Problem.missing();
        }
        return subject;
    }

    private void requireHash(String hash, Release release) {
        if (!release.manifestHash().equals(hash)) {
            throw Problem.conflict("The candidate manifest hash does not match.");
        }
    }

    private void expect(Long expected, long actual, String name) {
        Checks.demand(expected != null && expected >= 0, name + " version is required.");
        if (expected != actual) {
            throw Problem.conflict(name + " changed. Reload before retrying.");
        }
    }

    private void log(RequestContext request, String service, String release, String action, String target, String result) {
        store.audit(request, service, release, action, target, result, 0);
    }

    private static String id() {
        return UUID.randomUUID().toString();
    }
}
