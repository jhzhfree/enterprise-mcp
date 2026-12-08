package io.enterprisemcp.admin;

import io.enterprisemcp.domain.Checks;
import io.enterprisemcp.domain.ConnectorCatalogReport;
import io.enterprisemcp.domain.ConnectorCatalogReport.State;
import io.enterprisemcp.domain.Models.Actor;
import io.enterprisemcp.domain.Models.Kind;
import io.enterprisemcp.domain.Models.Role;
import io.enterprisemcp.domain.Models.Template;
import io.enterprisemcp.domain.Models.Tool;
import io.enterprisemcp.domain.Problem;
import io.enterprisemcp.runtime.OperationCatalog;
import io.enterprisemcp.store.PublisherStore;
import io.enterprisemcp.store.PublisherStore.ActiveManifest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

@Component
class ConnectorImpacts {
    private static final Pattern FINGERPRINT = Pattern.compile("[0-9a-f]{64}");
    private final PublisherStore store;
    private final OperationCatalog catalog;

    ConnectorImpacts(PublisherStore store, OperationCatalog catalog) {
        this.store = store;
        this.catalog = catalog;
    }

    enum Reason { MISSING_OPERATION, DISABLED_WRITE, TENANT_UNAVAILABLE, FINGERPRINT_CHANGED, MISSING_FROZEN_BINDING }
    record CapabilityImpact(Kind kind, String key, String operation, Reason reason, boolean currentBindingAvailable) {}
    record ServiceImpact(String service, String name, String releaseId, String version, long activationEpoch,
                         boolean suspended, List<CapabilityImpact> capabilities) {}
    record Impact(String tenant, int checkedServices, List<ServiceImpact> items, String nextCursor) {}
    private record Binding(String fingerprint, boolean tenantAllowed) {}
    private record Candidate(Map<String, Binding> bindings, Set<String> disabledWrites) {}

    Impact preview(Actor actor, ConnectorCatalogReport report, String after, int limit) {
        if (actor.role() == Role.AGENT) {
            throw Problem.forbidden();
        }
        String tenant = actor.tenant();
        Candidate candidate = candidate(tenant, report);
        List<ActiveManifest> manifests = store.activeManifests(tenant, after, limit + 1);
        int checked = Math.min(manifests.size(), limit);
        List<ServiceImpact> items = new ArrayList<>();
        for (ActiveManifest active : manifests.subList(0, checked)) {
            List<CapabilityImpact> capabilities = affected(tenant, active, candidate);
            if (!capabilities.isEmpty()) {
                items.add(new ServiceImpact(active.service(), active.manifest().draft().name(), active.releaseId(),
                        active.version(), active.activationEpoch(), active.suspended(), capabilities));
            }
        }
        String next = manifests.size() > limit ? manifests.get(limit - 1).service() : null;
        return new Impact(tenant, checked, items, next);
    }

    private static Candidate candidate(String tenant, ConnectorCatalogReport report) {
        Checks.demand(report != null && Boolean.TRUE.equals(report.ok()) && report.writesEnabled() != null
                && report.issues() != null && report.issues().isEmpty()
                && report.operations() != null && report.operations().size() <= 100,
                "Upload a successful check-connectors report.");
        Map<String, Binding> bindings = new HashMap<>();
        Set<String> disabledWrites = new HashSet<>();
        for (var entry : report.operations()) {
            Checks.demand(entry != null && entry.state() != null, "The report contains an invalid operation entry.");
            String key = entry.key();
            if (entry.state() == State.DISABLED_WRITE) {
                Checks.demand(!report.writesEnabled() && (key == null || Checks.name(key))
                        && entry.fingerprint() == null, "The report contains an invalid disabled write.");
                if (key != null) {
                    disabledWrites.add(key);
                }
                continue;
            }
            Checks.demand(Checks.name(key) && entry.fingerprint() != null
                    && FINGERPRINT.matcher(entry.fingerprint()).matches()
                    && entry.tenants() != null && !entry.tenants().isEmpty() && entry.tenants().stream().allMatch(Checks::slug),
                    "The report contains an invalid checked operation.");
            Checks.demand(bindings.putIfAbsent(key, new Binding(entry.fingerprint(), entry.tenants().contains(tenant))) == null,
                    "The report contains duplicate checked operations.");
        }
        return new Candidate(bindings, disabledWrites);
    }

    private List<CapabilityImpact> affected(String tenant, ActiveManifest active, Candidate candidate) {
        var manifest = active.manifest();
        List<CapabilityImpact> items = new ArrayList<>();
        for (var capability : manifest.draft().capabilities()) {
            String operation = switch (capability) {
                case Tool tool -> tool.operation();
                case Template template -> template.operation();
                default -> null;
            };
            if (operation == null) {
                continue;
            }
            String frozen = manifest.operationFingerprints() == null ? null : manifest.operationFingerprints().get(operation);
            Reason reason = reason(candidate, operation, frozen);
            if (reason != null) {
                items.add(new CapabilityImpact(capability.kind(), capability.key(), operation, reason,
                        catalog.matches(tenant, operation, frozen)));
            }
        }
        return items;
    }

    private static Reason reason(Candidate candidate, String operation, String frozen) {
        if (frozen == null) {
            return Reason.MISSING_FROZEN_BINDING;
        }
        Binding binding = candidate.bindings().get(operation);
        if (binding == null) {
            return candidate.disabledWrites().contains(operation) ? Reason.DISABLED_WRITE : Reason.MISSING_OPERATION;
        }
        if (!binding.tenantAllowed()) {
            return Reason.TENANT_UNAVAILABLE;
        }
        return binding.fingerprint().equals(frozen) ? null : Reason.FINGERPRINT_CHANGED;
    }
}
