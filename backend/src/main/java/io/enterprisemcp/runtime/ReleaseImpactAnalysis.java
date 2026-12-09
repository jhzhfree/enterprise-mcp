package io.enterprisemcp.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import io.enterprisemcp.domain.Models.Capability;
import io.enterprisemcp.domain.Models.CapabilityRef;
import io.enterprisemcp.domain.Models.Manifest;
import io.enterprisemcp.domain.Models.Prompt;
import io.enterprisemcp.domain.Models.PromptArgument;
import io.enterprisemcp.domain.Models.Resource;
import io.enterprisemcp.domain.Models.Template;
import io.enterprisemcp.domain.Models.Tool;
import io.enterprisemcp.domain.ReleaseImpact.Change;
import io.enterprisemcp.domain.ReleaseImpact.Finding;
import io.enterprisemcp.domain.ReleaseImpact.Reason;
import io.enterprisemcp.domain.ReleaseImpact.Severity;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;

public final class ReleaseImpactAnalysis {
    private ReleaseImpactAnalysis() {}

    public static List<Change> compare(Manifest baseline, Manifest target, Map<CapabilityRef, Long> grants) {
        Map<CapabilityRef, Capability> remaining = new LinkedHashMap<>();
        if (baseline != null) {
            baseline.draft().capabilities().forEach(capability -> remaining.put(ref(capability), capability));
        }
        List<Change> changes = new ArrayList<>();
        for (Capability capability : target.draft().capabilities()) {
            CapabilityRef ref = ref(capability);
            Capability previous = remaining.remove(ref);
            List<Finding> findings = previous == null
                    ? List.of(new Finding(Severity.COMPATIBLE, Reason.CAPABILITY_ADDED, null))
                    : compareCapability(previous, capability, baseline, target);
            if (!findings.isEmpty()) {
                changes.add(change(capability, findings, grants.getOrDefault(ref, 0L)));
            }
        }
        remaining.forEach((ref, capability) -> changes.add(change(capability,
                List.of(new Finding(Severity.BREAKING, Reason.CAPABILITY_REMOVED, null)), grants.getOrDefault(ref, 0L))));
        return changes.stream().sorted(Comparator.comparing(Change::severity).thenComparing(Change::kind).thenComparing(Change::key))
                .toList();
    }

    private static List<Finding> compareCapability(Capability previous, Capability target, Manifest baseline, Manifest release) {
        List<Finding> findings = new ArrayList<>();
        switch (previous) {
            case Tool tool -> {
                Tool next = (Tool) target;
                compareInput(tool.inputSchema(), next.inputSchema(), findings);
                compareOutput(tool.outputSchema(), next.outputSchema(), findings);
                compareBinding(tool.operation(), next.operation(), baseline, release, findings);
            }
            case Template template -> {
                Template next = (Template) target;
                compareOutput(template.outputSchema(), next.outputSchema(), findings);
                compareBinding(template.operation(), next.operation(), baseline, release, findings);
            }
            case Prompt prompt -> {
                Prompt next = (Prompt) target;
                comparePromptArguments(prompt, next, findings);
                if (!prompt.message().equals(next.message())) {
                    findings.add(new Finding(Severity.REVIEW, Reason.CONTENT_CHANGED, null));
                }
            }
            case Resource resource -> {
                if (!resource.text().equals(((Resource) target).text())) {
                    findings.add(new Finding(Severity.REVIEW, Reason.CONTENT_CHANGED, null));
                }
            }
        }
        if (findings.isEmpty() && !previous.equals(target)) {
            findings.add(new Finding(Severity.COMPATIBLE, Reason.DEFINITION_UPDATED, null));
        }
        return findings;
    }

    private static void compareInput(JsonNode previous, JsonNode target, List<Finding> findings) {
        JsonNode oldFields = previous.path("properties");
        JsonNode newFields = target.path("properties");
        oldFields.properties().forEach(entry -> {
            String field = entry.getKey();
            JsonNode next = newFields.get(field);
            if (next == null) {
                findings.add(new Finding(Severity.BREAKING, Reason.INPUT_REMOVED, field));
                return;
            }
            if (!Contracts.includesScalarValues(next, entry.getValue())) {
                findings.add(new Finding(Severity.BREAKING, Reason.INPUT_NARROWED, field));
            }
            if (!Objects.equals(entry.getValue().get("default"), next.get("default"))) {
                findings.add(new Finding(Severity.REVIEW, Reason.INPUT_DEFAULT_CHANGED, field));
            }
        });
        newFields.properties().forEach(entry -> {
            String field = entry.getKey();
            boolean removedDefault = oldFields.path(field).has("default") && !entry.getValue().has("default");
            if (Contracts.required(target, field) && (!Contracts.required(previous, field) || removedDefault)) {
                findings.add(new Finding(Severity.BREAKING, Reason.INPUT_REQUIRED, field));
            } else if (!oldFields.has(field)) {
                findings.add(new Finding(Severity.COMPATIBLE, Reason.INPUT_OPTIONAL_ADDED, field));
                if (entry.getValue().has("default")) {
                    findings.add(new Finding(Severity.REVIEW, Reason.INPUT_DEFAULT_CHANGED, field));
                }
            }
        });
    }

    private static void compareOutput(JsonNode previous, JsonNode target, List<Finding> findings) {
        JsonNode oldFields = previous.path("properties");
        JsonNode newFields = target.path("properties");
        oldFields.properties().forEach(entry -> {
            String field = entry.getKey();
            JsonNode next = newFields.get(field);
            boolean required = Contracts.required(previous, field);
            if (next == null) {
                findings.add(new Finding(required ? Severity.BREAKING : Severity.REVIEW, Reason.OUTPUT_REMOVED, field));
                return;
            }
            boolean nextRequired = Contracts.required(target, field);
            if (required && !nextRequired) {
                findings.add(new Finding(Severity.BREAKING, Reason.OUTPUT_OPTIONAL, field));
            } else if (!required && nextRequired) {
                findings.add(new Finding(Severity.REVIEW, Reason.OUTPUT_REQUIRED, field));
            }
            if (!Contracts.includesOutputValues(entry.getValue(), next)) {
                findings.add(new Finding(Severity.BREAKING, Reason.OUTPUT_WIDENED, field));
            } else if (!Contracts.includesOutputValues(next, entry.getValue())) {
                findings.add(new Finding(Severity.REVIEW, Reason.OUTPUT_NARROWED, field));
            }
        });
        newFields.fieldNames().forEachRemaining(field -> {
            if (!oldFields.has(field)) {
                findings.add(new Finding(Severity.BREAKING, Reason.OUTPUT_ADDED, field));
            }
        });
    }

    private static void comparePromptArguments(Prompt previous, Prompt target, List<Finding> findings) {
        Map<String, PromptArgument> oldArguments = previous.arguments().stream()
                .collect(Collectors.toMap(PromptArgument::name, Function.identity()));
        for (PromptArgument argument : target.arguments()) {
            PromptArgument old = oldArguments.remove(argument.name());
            if (argument.required() && (old == null || !old.required())) {
                findings.add(new Finding(Severity.BREAKING, Reason.INPUT_REQUIRED, argument.name()));
            } else if (old == null) {
                findings.add(new Finding(Severity.COMPATIBLE, Reason.INPUT_OPTIONAL_ADDED, argument.name()));
            }
        }
        oldArguments.keySet().stream().sorted()
                .forEach(field -> findings.add(new Finding(Severity.BREAKING, Reason.INPUT_REMOVED, field)));
    }

    private static void compareBinding(String previous, String target, Manifest baseline, Manifest release, List<Finding> findings) {
        if (!previous.equals(target)
                || !Objects.equals(baseline.operationFingerprints().get(previous), release.operationFingerprints().get(target))) {
            findings.add(new Finding(Severity.REVIEW, Reason.BINDING_CHANGED, null));
        }
    }

    private static CapabilityRef ref(Capability capability) {
        return new CapabilityRef(capability.kind(), capability.key());
    }

    private static Change change(Capability capability, List<Finding> findings, long grantedAgents) {
        Severity severity = findings.stream().map(Finding::severity).min(Comparator.naturalOrder()).orElseThrow();
        return new Change(capability.kind(), capability.key(), capability.title(), severity, grantedAgents, List.copyOf(findings));
    }
}
