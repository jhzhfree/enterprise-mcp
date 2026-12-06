package io.enterprisemcp.domain;

import io.enterprisemcp.domain.Models.Kind;
import java.time.Instant;
import java.util.List;

public record AccessReadiness(String service, String subject, String asset, String releaseId, String releaseVersion,
                              long activationEpoch, long policyEpoch, Instant checkedAt,
                              List<ConnectionIssue> connectionIssues, List<CapabilityCheck> capabilities) {
    public enum ConnectionIssue { SERVICE_UNPUBLISHED, SERVICE_SUSPENDED, AGENT_DISABLED, CONNECTION_NOT_GRANTED }

    public enum Verdict {
        ALLOWED, CONNECTION_BLOCKED, OPERATION_UNAVAILABLE, DISCOVERY_NOT_GRANTED, INVOCATION_NOT_GRANTED,
        ASSET_REQUIRED, ASSET_NOT_GRANTED, WRITE_SUBMISSION_NOT_GRANTED, WRITE_APPROVAL_REQUIRED
    }

    public record CapabilityCheck(Kind kind, String key, String title, Verdict discovery, Verdict invocation) {}
}
