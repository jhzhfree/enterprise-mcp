package io.enterprisemcp.domain;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

public final class Models {
    private Models() {}

    public enum Role { AUTHOR, REVIEWER, AUDITOR, AGENT }
    public enum Kind {
        TOOL, RESOURCE, TEMPLATE, PROMPT;

        public boolean assetBound() { return this == TOOL || this == TEMPLATE; }
    }
    public enum ReviewState { CANDIDATE, APPROVED, REJECTED }

    public record Actor(String tenant, String subject, String displayName, Role role) {
        public void require(Role required) {
            if (role != required) {
                throw Problem.forbidden();
            }
        }
    }

    public record WorkloadPrincipal(String issuer, String clientId) {}

    public record RequestContext(Actor actor, String requestId, WorkloadPrincipal workload, String workloadGeneration) {
        public RequestContext(Actor actor, String requestId) {
            this(actor, requestId, null, null);
        }
    }
    public record Subject(String slug, String name, Role role, boolean enabled) {}
    public record KeyInfo(String id, String subject, Instant expiresAt, Instant revokedAt) {}
    public record IssuedKey(String id, String secret, Instant expiresAt) {}

    public record Draft(String name, String description, String instructions, List<Capability> capabilities) {}

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @JsonSubTypes({
        @JsonSubTypes.Type(value = Tool.class, name = "TOOL"),
        @JsonSubTypes.Type(value = Resource.class, name = "RESOURCE"),
        @JsonSubTypes.Type(value = Template.class, name = "TEMPLATE"),
        @JsonSubTypes.Type(value = Prompt.class, name = "PROMPT")
    })
    public sealed interface Capability permits Tool, Resource, Template, Prompt {
        String key();
        String title();
        String description();
        Kind kind();
    }

    public record Tool(String key, String title, String description, String operation,
                       JsonNode inputSchema, JsonNode outputSchema, JsonNode sampleArguments)
            implements Capability {
        @Override public Kind kind() { return Kind.TOOL; }
    }

    public record Resource(String key, String title, String description, String text) implements Capability {
        @Override public Kind kind() { return Kind.RESOURCE; }
    }

    public record Template(String key, String title, String description, String operation,
                           JsonNode outputSchema, String sampleAsset) implements Capability {
        @Override public Kind kind() { return Kind.TEMPLATE; }
    }

    public record Prompt(String key, String title, String description, List<PromptArgument> arguments,
                         String message) implements Capability {
        @Override public Kind kind() { return Kind.PROMPT; }
    }

    public record PromptArgument(String name, String description, boolean required) {}

    // The manifest carries catalog fingerprints so an operator change cannot retarget an existing release.
    public record Manifest(Draft draft, Map<String, String> operationFingerprints) {}

    public record Service(String slug, Draft draft, long draftVersion, String activeReleaseId,
                          String activeVersion, long activationEpoch, long policyEpoch, boolean suspended,
                          Instant updatedAt) {
        @JsonProperty(access = JsonProperty.Access.READ_ONLY)
        public String status() {
            return suspended ? "SUSPENDED" : activeReleaseId == null ? "DRAFT" : "ACTIVE";
        }
    }

    public record ServiceSummary(String slug, String name, String description, String status, String activeVersion,
                                 int capabilityCount, Instant updatedAt) {
        public static ServiceSummary from(Service service) {
            return new ServiceSummary(service.slug(), service.draft().name(), service.draft().description(),
                    service.status(), service.activeVersion(), service.draft().capabilities().size(), service.updatedAt());
        }
    }

    public record TestCase(Kind kind, String key, boolean passed, String code) {}
    public record TestReport(String id, Long draftVersion, String manifestHash, List<TestCase> cases, boolean passed,
                             Instant createdAt,
                             @JsonInclude(JsonInclude.Include.NON_NULL) String sourceReleaseId,
                             @JsonInclude(JsonInclude.Include.NON_NULL) String sourceReleaseVersion) {}

    public record Release(String id, String version, String manifestHash, long baseEpoch, String reportId,
                          String author, String summary, ReviewState state, String reviewer, String reviewNote,
                          Instant createdAt, boolean activatedBefore) {}
    public record FrozenRelease(Release release, Manifest manifest) {}
    public record Revalidation(TestReport report, Release candidate) {}

    public record CapabilityRef(Kind kind, String key) {}
    public record Scope(Kind kind, String key, boolean discover, boolean use, Set<String> allowedAssets, Boolean submitWrite) {
        public boolean maySubmitWrite() { return Boolean.TRUE.equals(submitWrite); }
        public boolean permitsAsset(String asset) { return Checks.asset(asset) && allowedAssets.contains(asset); }
        public CapabilityRef ref() {
            return new CapabilityRef(kind, key);
        }
    }

    public record Access(boolean connect, List<Scope> capabilities) {
        public static final Access NONE = new Access(false, List.of());

        public Map<CapabilityRef, Scope> scopeIndex() {
            return capabilities.stream().collect(Collectors.toUnmodifiableMap(Scope::ref, scope -> scope));
        }
    }

    public record AccessView(boolean connect, List<Scope> capabilities, long policyEpoch) {
        public static AccessView at(Access access, long epoch) {
            return new AccessView(access.connect(), access.capabilities(), epoch);
        }
    }

    public record AuditEvent(String id, String subject, String requestId, String service, String releaseId,
                             String action, String target, String result, long durationMs, Instant createdAt) {}

    public record AuditExport(int schemaVersion, String tenant, String exportedBy, String requestId, Instant exportedAt,
                              AuditFilter filters, String before, List<AuditEvent> items, String nextCursor) {}

    public record Page<T>(List<T> items, String nextCursor) {}
}
