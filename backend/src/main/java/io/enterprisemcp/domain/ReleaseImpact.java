package io.enterprisemcp.domain;

import io.enterprisemcp.domain.Models.CapabilityRef;
import io.enterprisemcp.domain.Models.Kind;
import java.util.List;

public record ReleaseImpact(String service, Version baseline, Version target, long activationEpoch, long policyEpoch,
                            boolean instructionsChanged, List<CapabilityRef> unavailableTargets, List<Change> changes) {
    public record Version(String id, String version) {}
    public enum Severity { BREAKING, REVIEW, COMPATIBLE }
    public enum Reason {
        CAPABILITY_ADDED, CAPABILITY_REMOVED, INPUT_REMOVED, INPUT_REQUIRED, INPUT_NARROWED,
        INPUT_OPTIONAL_ADDED, INPUT_DEFAULT_CHANGED, OUTPUT_ADDED, OUTPUT_REMOVED, OUTPUT_OPTIONAL,
        OUTPUT_WIDENED, OUTPUT_REQUIRED, OUTPUT_NARROWED, BINDING_CHANGED, CONTENT_CHANGED, DEFINITION_UPDATED
    }

    public record Finding(Severity severity, Reason reason, String field) {}
    public record Change(Kind kind, String key, String title, Severity severity, long grantedAgents, List<Finding> findings) {}
}
