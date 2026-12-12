package io.enterprisemcp.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.TextNode;
import io.enterprisemcp.domain.Checks;
import io.enterprisemcp.domain.Models.*;
import io.enterprisemcp.domain.Problem;
import io.enterprisemcp.runtime.OperationCatalog.Operation;
import io.enterprisemcp.runtime.RuntimeSnapshot.View;
import io.enterprisemcp.store.PublisherStore;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

@Component
public class McpRuntime {
    private static final int PAGE_SIZE = 50;
    private static final String WRITE_STATUS_URI = "emp://write-requests/status?key=";
    private static final String WRITE_TIMELINE_URI = "emp://write-requests/timeline?key=";
    private static final Pattern JIRA_PROJECT = Pattern.compile("[A-Z][A-Z0-9_]{0,31}");
    private static final Pattern GITLAB_PROJECT = Pattern.compile("[1-9][0-9]{0,17}");
    private static final Map<String, String> GITLAB_READS = Map.of(
            "get_gitlab_project", "gitlab_project_read",
            "list_gitlab_merge_requests", "gitlab_merge_request_list",
            "get_gitlab_merge_request", "gitlab_merge_request_read",
            "list_gitlab_pipelines", "gitlab_pipeline_list");
    private final RuntimeSnapshot snapshots;
    private final PublisherStore store;
    private final CapabilityContracts contracts;
    private final OperationCatalog catalog;
    private final RestExecutor rest;
    private final Cursors cursors;
    private final ApprovedWrites writes;
    private final MeterRegistry meters;
    private final EmployeeAccounts accounts;

    public record ResourceValue(String uri, String mimeType, String text) {}

    public McpRuntime(RuntimeSnapshot snapshots, PublisherStore store, CapabilityContracts contracts,
                      OperationCatalog catalog, RestExecutor rest, Cursors cursors, ApprovedWrites writes,
                      MeterRegistry meters, EmployeeAccounts accounts) {
        this.snapshots = snapshots;
        this.store = store;
        this.contracts = contracts;
        this.catalog = catalog;
        this.rest = rest;
        this.cursors = cursors;
        this.writes = writes;
        this.meters = meters;
        this.accounts = accounts;
    }

    public View open(RequestContext request, String tenant, String slug, String action) {
        try {
            return snapshots.open(request, tenant, slug);
        } catch (Problem e) {
            String localSlug = request.actor().tenant().equals(tenant) && Checks.slug(slug) ? slug : null;
            store.audit(request, localSlug, null, action, "", "DENIED", 0);
            throw e;
        }
    }

    public void connected(View view) {
        audit(view, "MCP_CONNECT", "", "OK", System.nanoTime());
    }

    public Page<Capability> discover(View view, Kind kind, String cursor) {
        long start = System.nanoTime();
        try {
            List<Capability> visible = view.draft().capabilities().stream()
                    .filter(capability -> capability.kind() == kind && permissions(view, capability).discover()
                            && accounts.discoverable(view.request(), contracts.connectionKey(view.tenant(), capability)))
                    .sorted(Comparator.comparing(Capability::key))
                    .toList();
            List<String> keys = visible.stream().map(Capability::key).toList();
            int offset = cursors.decode(view, kind, keys, cursor);
            if (offset > visible.size()) {
                throw new Problem(422, "INVALID_CURSOR", "The discovery cursor is invalid or stale. Restart discovery.");
            }
            int end = Math.min(visible.size(), offset + PAGE_SIZE);
            String next = end < visible.size() ? cursors.encode(view, kind, keys, end) : null;
            audit(view, "MCP_LIST", kind.name(), "OK", start);
            return new Page<>(visible.subList(offset, end), next);
        } catch (Problem e) {
            audit(view, "MCP_LIST", kind.name(), e.code(), start);
            throw e;
        }
    }

    public JsonNode call(View view, String name, JsonNode arguments) {
        return call(view, name, arguments, false);
    }

    public JsonNode submitWrite(View view, String name, JsonNode arguments) {
        return call(view, name, arguments, true);
    }

    public JsonNode withdrawWrite(View view, String name, String key, String asset) {
        return writes.withdraw(view, key, name, asset,
                (request, storedAsset) -> writeReceiptSchema(view, request, storedAsset));
    }

    public JsonNode requestWriteReconciliation(View view, String name, String key, String asset) {
        return writes.requestReconciliation(view, key, name, asset,
                (request, storedAsset) -> writeReceiptSchema(view, request, storedAsset));
    }

    private JsonNode call(View view, String name, JsonNode arguments, boolean submitOnly) {
        long start = System.nanoTime();
        String action = submitOnly ? "MCP_WRITE_SUBMIT" : "MCP_CALL";
        String target = "";
        String connection = null;
        try {
            Tool tool = (Tool) resolve(view, Kind.TOOL, name);
            Scope scope = requireUse(view, tool);
            target = tool.key();
            JsonNode normalized = Contracts.normalize(tool.inputSchema(), arguments);
            requireAsset(scope, normalized.path("asset_id").textValue());
            var operation = catalog.find(view.tenant(), tool.operation());
            connection = operation.connectionKey();
            JsonNode result;
            if (operation.definition().writes()) {
                if (!scope.maySubmitWrite()) {
                    throw Problem.unavailable();
                }
                accounts.maintain(view.request(), connection, normalized.path("asset_id").textValue());
                result = submitOnly ? writes.submit(view, operation, tool, normalized)
                        : writes.invoke(view, operation, tool, normalized);
            } else {
                if (submitOnly) {
                    throw Problem.unavailable();
                }
                audit(view, action, target, "STARTED", start);
                result = readUpstream(view, operation, normalized, tool.outputSchema(), start);
            }
            audit(view, action, target, "OK", start);
            auditConnection(view, connection, "OK", start);
            return result;
        } catch (Problem e) {
            audit(view, action, target, e.code(), start);
            auditConnection(view, connection, e.code(), start);
            throw e;
        }
    }

    public ResourceValue read(View view, String uri) {
        long start = System.nanoTime();
        String target = "";
        String connection = null;
        try {
            if (uri.startsWith(WRITE_STATUS_URI)) {
                target = "write-request-status";
                String status = writes.status(view, uri.substring(WRITE_STATUS_URI.length()),
                        (request, asset) -> writeReceiptSchema(view, request, asset));
                audit(view, "MCP_READ", target, "OK", start);
                return new ResourceValue(uri, "application/json", status);
            }
            if (uri.startsWith(WRITE_TIMELINE_URI)) {
                target = "write-request-timeline";
                String timeline = writes.timeline(view, uri.substring(WRITE_TIMELINE_URI.length()),
                        (request, asset) -> writeReceiptSchema(view, request, asset));
                audit(view, "MCP_READ", target, "OK", start);
                return new ResourceValue(uri, "application/json", timeline);
            }
            for (Capability capability : view.draft().capabilities()) {
                if (capability instanceof Resource resource && resource.key().equals(uri)) {
                    requireUse(view, resource);
                    target = resource.key();
                    audit(view, "MCP_READ", target, "OK", start);
                    return new ResourceValue(uri, "text/plain", resource.text());
                }
                if (capability instanceof Template template) {
                    String asset = CapabilityContracts.assetFrom(template, uri);
                    if (asset != null) {
                        requireAsset(requireUse(view, template), asset);
                        target = template.key();
                        audit(view, "MCP_READ", target, "STARTED", start);
                        var operation = catalog.find(view.tenant(), template.operation());
                        connection = operation.connectionKey();
                        JsonNode result = readUpstream(view, operation, CapabilityContracts.assetArguments(asset),
                                template.outputSchema(), start);
                        audit(view, "MCP_READ", target, "OK", start);
                        auditConnection(view, connection, "OK", start);
                        return new ResourceValue(uri, "application/json", result.toString());
                    }
                }
            }
            throw Problem.unavailable();
        } catch (Problem e) {
            audit(view, "MCP_READ", target, e.code(), start);
            auditConnection(view, connection, e.code(), start);
            throw e;
        }
    }

    public boolean readOnly(View view, Tool tool) {
        return !contracts.writes(view.tenant(), tool);
    }

    public boolean invocationGranted(View view, Tool tool) {
        var grant = permissions(view, tool);
        return grant.use() && (readOnly(view, tool) || grant.scope().maySubmitWrite());
    }

    /** Return project keys for fixed-account Jira reads, or null for other tools. */
    public List<String> jiraProjectGrants(View view, Tool tool) {
        if (!(tool.key().equals("get_jira_issue") && tool.operation().equals("jira_issue_read"))
                && !(tool.key().equals("list_jira_issues") && tool.operation().equals("jira_issue_list"))
                && !(tool.key().equals("search_jira_issues") && tool.operation().equals("jira_issue_search"))) {
            return null;
        }
        return fixedReadAssetGrants(view, tool, JIRA_PROJECT);
    }

    /** Return numeric project IDs for the published fixed-account GitLab reads. */
    public List<String> gitlabProjectGrants(View view, Tool tool) {
        if (!tool.operation().equals(GITLAB_READS.get(tool.key()))) {
            return null;
        }
        return fixedReadAssetGrants(view, tool, GITLAB_PROJECT);
    }

    private List<String> fixedReadAssetGrants(View view, Tool tool, Pattern assetPattern) {
        var grant = permissions(view, tool);
        if (!grant.discover() || !grant.use()) {
            return null;
        }
        var operation = catalog.find(view.tenant(), tool.operation());
        if (operation.definition().writes() || operation.delegated()) {
            return null;
        }
        var assetRule = tool.inputSchema().path("properties").path("asset_id");
        return grant.scope().allowedAssets().stream()
                .filter(project -> assetPattern.matcher(project).matches())
                .filter(project -> Contracts.conformsScalar(assetRule, TextNode.valueOf(project)))
                .sorted().toList();
    }

    public EmployeeAccounts.Consent delegation(View view, String name, EmployeeAccounts.Action action, String state, String code) {
        Tool tool = (Tool) resolve(view, Kind.TOOL, name);
        Scope scope = requireUse(view, tool);
        var operation = catalog.find(view.tenant(), tool.operation());
        if (!scope.maySubmitWrite() || !operation.definition().writes() || action == null) {
            throw Problem.unavailable();
        }
        return accounts.consent(view.request(), operation.connectionKey(), view.slug(), action, state, code);
    }

    private JsonNode writeReceiptSchema(View view, WriteRequest request, String asset) {
        Tool tool = (Tool) resolve(view, Kind.TOOL, request.tool());
        Scope scope = view.scopes().get(new CapabilityRef(Kind.TOOL, tool.key()));
        return scope != null && scope.use() && scope.maySubmitWrite() && scope.permitsAsset(asset)
                && contracts.bindingAvailable(view.tenant(), view.frozen().manifest(), tool)
                && Objects.equals(request.connectionKey(), contracts.connectionKey(view.tenant(), tool))
                && request.operation().equals(tool.operation()) && contracts.writes(view.tenant(), tool)
                ? tool.outputSchema() : null;
    }

    public String prompt(View view, String name, Map<String, String> arguments) {
        long start = System.nanoTime();
        String target = "";
        try {
            Prompt prompt = (Prompt) resolve(view, Kind.PROMPT, name);
            requireUse(view, prompt);
            target = prompt.key();
            String result = CapabilityContracts.render(prompt, arguments);
            audit(view, "MCP_PROMPT", target, "OK", start);
            return result;
        } catch (Problem e) {
            audit(view, "MCP_PROMPT", target, e.code(), start);
            throw e;
        }
    }

    private Capability resolve(View view, Kind kind, String name) {
        return view.draft().capabilities().stream()
                .filter(capability -> capability.kind() == kind && capability.key().equals(name))
                .findFirst().orElseThrow(Problem::unavailable);
    }

    private CapabilityContracts.Permissions permissions(View view, Capability capability) {
        Scope scope = view.scopes().get(new CapabilityRef(capability.kind(), capability.key()));
        return contracts.permissions(view.tenant(), view.frozen().manifest(), capability, scope);
    }

    private Scope requireUse(View view, Capability capability) {
        var permissions = permissions(view, capability);
        if (!permissions.use()) {
            throw Problem.unavailable();
        }
        return permissions.scope();
    }

    private void requireAsset(Scope scope, String asset) {
        if (!scope.permitsAsset(asset)) {
            throw new Problem(404, "ASSET_UNAVAILABLE", "The requested asset is unavailable.");
        }
    }

    private JsonNode readUpstream(View view, Operation operation, JsonNode arguments, JsonNode schema, long start) {
        EmployeeAccounts.Execution execution = null;
        if (operation.delegated()) {
            String asset = arguments.path("asset_id").textValue();
            accounts.maintain(view.request(), operation.connectionKey(), asset);
            execution = accounts.resolve(view.request(), operation.connectionKey(), asset, false);
            audit(view, "MCP_EXECUTION_ACCOUNT", operation.connectionKey() + "/" + execution.account(), "STARTED", start);
        }
        return rest.execute(operation, view.actor(), arguments, schema, execution);
    }

    private void audit(View view, String action, String target, String result, long start) {
        long elapsed = System.nanoTime() - start;
        store.audit(view.request(), view.slug(), view.releaseId(), action, target, result, TimeUnit.NANOSECONDS.toMillis(elapsed));
        if (!"STARTED".equals(result)) {
            meters.timer("emp.mcp.actions", "action", action, "result", result).record(elapsed, TimeUnit.NANOSECONDS);
        }
    }

    private void auditConnection(View view, String connection, String result, long start) {
        if (connection != null) {
            audit(view, "MCP_CONNECTION", connection, result, start);
        }
    }
}
