package io.enterprisemcp.protocol;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.enterprisemcp.domain.Models.Kind;
import io.enterprisemcp.domain.Models.Prompt;
import io.enterprisemcp.domain.Models.Resource;
import io.enterprisemcp.domain.Models.Template;
import io.enterprisemcp.domain.Models.Tool;
import io.enterprisemcp.domain.Problem;
import io.enterprisemcp.runtime.McpRuntime;
import io.enterprisemcp.runtime.RuntimeSnapshot.View;
import io.modelcontextprotocol.modern.McpException;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.McpSchema.Result;
import io.modelcontextprotocol.modern.server.McpAsyncResponse;
import io.modelcontextprotocol.modern.server.McpFeature;
import io.modelcontextprotocol.modern.server.McpRequestContext;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import reactor.core.publisher.Mono;

import static io.modelcontextprotocol.modern.McpSchema.*;

final class ModernCapabilities implements McpFeature {
    static final String VIEW = ModernCapabilities.class.getName() + ".view";
    static final String WRITE_SUBMIT = "io.enterprisemcp/writeRequests/submit";
    static final String WRITE_WITHDRAW = "io.enterprisemcp/writeRequests/withdraw";
    static final String WRITE_RECONCILIATION_REQUEST = "io.enterprisemcp/writeRequests/requestReconciliation";
    private static final String INVOCATION_GRANT = "io.enterprisemcp/invocationGranted";
    private static final String INCLUDE_JIRA_PROJECTS = "io.enterprisemcp/includeJiraProjectGrants";
    private static final String JIRA_PROJECT_GRANTS = "io.enterprisemcp/jiraProjectGrants";
    private static final String INCLUDE_GITLAB_PROJECTS = "io.enterprisemcp/includeGitLabProjectGrants";
    private static final String GITLAB_PROJECT_GRANTS = "io.enterprisemcp/gitlabProjectGrants";
    private final ObjectMapper mapper;
    private final McpRuntime runtime;

    ModernCapabilities(ObjectMapper mapper, McpRuntime runtime) {
        this.mapper = mapper;
        this.runtime = runtime;
    }

    @Override
    public Set<String> methods() {
        return Set.of(METHOD_TOOLS_LIST, METHOD_TOOLS_CALL, METHOD_RESOURCES_LIST, METHOD_RESOURCES_TEMPLATES_LIST,
                METHOD_RESOURCES_READ, METHOD_PROMPTS_LIST, METHOD_PROMPTS_GET, WRITE_SUBMIT, WRITE_WITHDRAW,
                WRITE_RECONCILIATION_REQUEST);
    }

    @Override
    public void capabilities(ServerCapabilities.Builder builder) {
        builder.tools(false).resources(false, false).prompts(false);
    }

    @Override
    public Mono<McpAsyncResponse<Result>> handle(McpRequestContext context, Object rawParams) {
        return Mono.fromSupplier(() -> {
            var view = (View) context.transportContext().get(VIEW);
            JsonNode params = mapper.valueToTree(rawParams);
            if (params.has("requestState") || params.has("inputResponses")) {
                throw McpException.invalidParams("This endpoint has no multi-round-trip operations.");
            }
            try {
                return McpAsyncResponse.result(dispatch(view, context.method(), params));
            } catch (Problem e) {
                int code = METHOD_RESOURCES_READ.equals(context.method()) && e.status() == 404 ? -32002
                        : e.status() == 422 ? -32602 : -32000;
                throw new McpException(code, e.code());
            }
        });
    }

    private Result dispatch(View view, String method, JsonNode params) {
        return switch (method) {
            case METHOD_TOOLS_LIST -> {
                var page = runtime.discover(view, Kind.TOOL, cursor(params));
                boolean includeJiraProjects = params.path("_meta").path(INCLUDE_JIRA_PROJECTS).booleanValue();
                boolean includeGitlabProjects = params.path("_meta").path(INCLUDE_GITLAB_PROJECTS).booleanValue();
                yield ListToolsResult.builder(page.items().stream().map(Tool.class::cast)
                        .map(tool -> McpSchema.Tool.builder(tool.key(), schema(tool.inputSchema()))
                                .title(tool.title()).description(tool.description()).outputSchema(schema(tool.outputSchema()))
                                .annotations(ToolAnnotations.builder().readOnlyHint(runtime.readOnly(view, tool)).destructiveHint(false)
                                        .idempotentHint(true).openWorldHint(true).build())
                                .meta(toolMetadata(view, tool, includeJiraProjects, includeGitlabProjects)).build())
                        .toList()).nextCursor(page.nextCursor()).ttlMs(0).cacheScope(CacheScope.PRIVATE).build();
            }
            case METHOD_TOOLS_CALL -> toolResult(() -> runtime.call(view, required(params, "name", 64), arguments(params)));
            case WRITE_SUBMIT -> toolResult(() -> runtime.submitWrite(view, required(params, "name", 64), arguments(params)));
            case WRITE_WITHDRAW -> toolResult(() -> runtime.withdrawWrite(view, required(params, "name", 64),
                    required(params, "request_key", 36), required(params, "asset_id", 64)));
            case WRITE_RECONCILIATION_REQUEST -> toolResult(() -> runtime.requestWriteReconciliation(
                    view, required(params, "name", 64), required(params, "request_key", 36), required(params, "asset_id", 64)));
            case METHOD_RESOURCES_LIST -> {
                var page = runtime.discover(view, Kind.RESOURCE, cursor(params));
                yield ListResourcesResult.builder(page.items().stream().map(Resource.class::cast)
                        .map(resource -> McpSchema.Resource.builder(resource.key(), resource.key()).title(resource.title())
                                .description(resource.description()).mimeType("text/plain").build())
                        .toList()).nextCursor(page.nextCursor()).ttlMs(0).cacheScope(CacheScope.PRIVATE).build();
            }
            case METHOD_RESOURCES_TEMPLATES_LIST -> {
                var page = runtime.discover(view, Kind.TEMPLATE, cursor(params));
                yield ListResourceTemplatesResult.builder(page.items().stream().map(Template.class::cast)
                        .map(template -> McpSchema.ResourceTemplate.builder(template.key(), template.key()).title(template.title())
                                .description(template.description()).mimeType("application/json").build())
                        .toList()).nextCursor(page.nextCursor()).ttlMs(0).cacheScope(CacheScope.PRIVATE).build();
            }
            case METHOD_RESOURCES_READ -> {
                var resource = runtime.read(view, required(params, "uri", 240));
                yield ReadResourceResult.builder(List.of(TextResourceContents.builder(resource.uri(), resource.text())
                        .mimeType(resource.mimeType()).build())).ttlMs(0).cacheScope(CacheScope.PRIVATE).build();
            }
            case METHOD_PROMPTS_LIST -> {
                var page = runtime.discover(view, Kind.PROMPT, cursor(params));
                yield ListPromptsResult.builder(page.items().stream().map(Prompt.class::cast)
                        .map(prompt -> McpSchema.Prompt.builder(prompt.key()).title(prompt.title()).description(prompt.description())
                                .arguments(prompt.arguments().stream().map(arg -> McpSchema.PromptArgument.builder(arg.name())
                                        .description(arg.description()).required(arg.required()).build()).toList()).build())
                        .toList()).nextCursor(page.nextCursor()).ttlMs(0).cacheScope(CacheScope.PRIVATE).build();
            }
            case METHOD_PROMPTS_GET -> {
                var rendered = runtime.prompt(view, required(params, "name", 64), promptArguments(arguments(params)));
                yield GetPromptResult.builder(List.of(PromptMessage.builder(Role.USER, TextContent.builder(rendered).build()).build()))
                        .build();
            }
            default -> throw new McpException(-32601, "Method not found.");
        };
    }

    private Map<String, Object> toolMetadata(View view, Tool tool, boolean includeJiraProjects, boolean includeGitlabProjects) {
        boolean invocationGranted = runtime.invocationGranted(view, tool);
        if (includeJiraProjects && invocationGranted) {
            var projects = runtime.jiraProjectGrants(view, tool);
            if (projects != null) {
                return Map.of(INVOCATION_GRANT, true, JIRA_PROJECT_GRANTS, projects);
            }
        }
        if (includeGitlabProjects && invocationGranted) {
            var projects = runtime.gitlabProjectGrants(view, tool);
            if (projects != null) {
                return Map.of(INVOCATION_GRANT, true, GITLAB_PROJECT_GRANTS, projects);
            }
        }
        return Map.of(INVOCATION_GRANT, invocationGranted);
    }

    private CallToolResult toolResult(Supplier<JsonNode> action) {
        try {
            var result = action.get();
            return CallToolResult.builder().addContent(TextContent.builder(result.toString()).build())
                    .isError(false).structuredContent(result).build();
        } catch (Problem e) {
            return CallToolResult.builder().addContent(TextContent.builder(e.code() + ": " + e.getMessage()).build())
                    .isError(true).structuredContent(e.toolStatus()).build();
        }
    }

    private Map<String, Object> schema(JsonNode value) {
        return mapper.convertValue(value, new TypeReference<>() {});
    }

    private JsonNode arguments(JsonNode params) {
        return params.has("arguments") ? params.get("arguments") : mapper.createObjectNode();
    }

    private static Map<String, String> promptArguments(JsonNode arguments) {
        if (!arguments.isObject() || arguments.size() > 12) {
            throw Problem.input();
        }
        var parsed = new HashMap<String, String>();
        for (var field : arguments.properties()) {
            if (!field.getValue().isTextual()) {
                throw Problem.input();
            }
            parsed.put(field.getKey(), field.getValue().textValue());
        }
        return parsed;
    }

    private static String cursor(JsonNode params) {
        return params.has("cursor") ? required(params, "cursor", 128) : null;
    }

    private static String required(JsonNode params, String key, int limit) {
        String value = params.path(key).textValue();
        if (value == null || value.isBlank() || value.length() > limit) {
            throw McpException.invalidParams("Invalid parameters.");
        }
        return value;
    }
}
