package io.enterprisemcp.protocol;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.enterprisemcp.domain.Models.*;
import io.enterprisemcp.domain.Problem;
import io.enterprisemcp.runtime.McpRuntime;
import io.enterprisemcp.runtime.RuntimeSnapshot.View;
import io.enterprisemcp.security.RequestGuard;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpSchema.JSONRPCResponse;
import io.modelcontextprotocol.spec.McpSchema.JSONRPCResponse.JSONRPCError;
import io.modelcontextprotocol.spec.ProtocolVersions;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/mcp/{tenant}/{service}/legacy")
public class LegacyController {
    static final String VERSION = ProtocolVersions.MCP_2025_11_25;
    private static final String JSON_RPC = "2.0";
    private static final MediaType SSE = MediaType.TEXT_EVENT_STREAM;
    private static final McpSchema.ServerCapabilities CAPABILITIES = McpSchema.ServerCapabilities.builder()
            .tools(false).resources(false, false).prompts(false).build();
    private final ObjectMapper mapper;
    private final McpRuntime runtime;

    public LegacyController(ObjectMapper mapper, McpRuntime runtime) {
        this.mapper = mapper;
        this.runtime = runtime;
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<?> post(HttpServletRequest request, @PathVariable String tenant, @PathVariable String service,
                           @RequestBody(required = false) byte[] body,
                           @RequestHeader(value = "Accept", required = false) String accept,
                           @RequestHeader(value = "MCP-Protocol-Version", required = false) String version,
                           @RequestHeader(value = "Mcp-Session-Id", required = false) String session) {
        enforceTransport(accept, version, session);
        JsonNode message;
        try {
            message = body == null ? null : mapper.readTree(body);
        } catch (IOException e) {
            return envelopeError(400, -32700, "Invalid JSON.");
        }
        if (message == null || !message.isObject() || !JSON_RPC.equals(message.path("jsonrpc").textValue())
                || !message.path("method").isTextual() || message.path("method").textValue().isBlank()
                || message.path("method").textValue().length() > 80 || message.has("result") || message.has("error")) {
            return envelopeError(400, -32600, "Invalid JSON-RPC message.");
        }

        JsonNode params = message.has("params") ? message.get("params") : mapper.createObjectNode();
        String method = message.get("method").textValue();
        RequestContext context = (RequestContext) request.getAttribute(RequestGuard.CONTEXT);
        if (context == null) {
            throw new Problem(401, "UNAUTHORIZED", "A valid API key is required.");
        }
        if (!message.has("id")) {
            if (!method.startsWith("notifications/") || !params.isObject()) {
                return envelopeError(400, -32600, "Invalid JSON-RPC notification.");
            }
            runtime.open(context, tenant, service, "MCP_CONNECT");
            return ResponseEntity.accepted().build();
        }
        Object id = rpcId(message.get("id"));
        if (id == null) {
            return envelopeError(400, -32600, "Invalid JSON-RPC id.");
        }
        if (!params.isObject()) {
            return rpc(JSONRPCResponse.error(id, new JSONRPCError(-32602, "Invalid parameters.")));
        }
        if (method.startsWith("notifications/")) {
            return rpc(JSONRPCResponse.error(id, new JSONRPCError(-32600, "Notifications do not have an id.")));
        }
        View view = runtime.open(context, tenant, service, auditAction(method));
        try {
            return rpc(JSONRPCResponse.result(id, dispatch(view, method, params)));
        } catch (RpcError e) {
            return rpc(JSONRPCResponse.error(id, new JSONRPCError(e.code, e.getMessage())));
        } catch (Problem failure) {
            return rpc(JSONRPCResponse.error(id, new JSONRPCError(method.equals(McpSchema.METHOD_RESOURCES_READ)
                    && failure.status() == 404 ? -32002 : failure.status() == 422 ? -32602 : -32000, failure.code())));
        }
    }

    private Object dispatch(View view, String method, JsonNode params) {
        return switch (method) {
            case McpSchema.METHOD_INITIALIZE -> initialize(view, params);
            case McpSchema.METHOD_PING -> Map.of();
            case McpSchema.METHOD_TOOLS_LIST -> {
                var page = runtime.discover(view, Kind.TOOL, cursor(params));
                yield McpSchema.ListToolsResult.builder(page.items().stream().map(Tool.class::cast)
                        .map(tool -> new McpSchema.Tool(tool.key(), tool.title(), tool.description(),
                                object(tool.inputSchema()), object(tool.outputSchema()),
                                new McpSchema.ToolAnnotations(null, runtime.readOnly(view, tool), false, true, true, null), null, null))
                        .toList()).nextCursor(page.nextCursor()).build();
            }
            case McpSchema.METHOD_TOOLS_CALL -> call(view, params);
            case McpSchema.METHOD_RESOURCES_LIST -> {
                var page = runtime.discover(view, Kind.RESOURCE, cursor(params));
                yield McpSchema.ListResourcesResult.builder(page.items().stream().map(Resource.class::cast)
                        .map(resource -> new McpSchema.Resource(resource.key(), resource.key(), resource.title(),
                                resource.description(), "text/plain", null, null, null, null)).toList()).nextCursor(page.nextCursor()).build();
            }
            case McpSchema.METHOD_RESOURCES_TEMPLATES_LIST -> {
                var page = runtime.discover(view, Kind.TEMPLATE, cursor(params));
                yield McpSchema.ListResourceTemplatesResult.builder(page.items().stream().map(Template.class::cast)
                        .map(template -> new McpSchema.ResourceTemplate(template.key(), template.key(), template.title(),
                                template.description(), "application/json", null, null, null)).toList()).nextCursor(page.nextCursor()).build();
            }
            case McpSchema.METHOD_RESOURCES_READ -> {
                var resource = runtime.read(view, string(params, "uri", 240));
                yield new McpSchema.ReadResourceResult(List.of(new McpSchema.TextResourceContents(resource.uri(),
                        resource.mimeType(), resource.text(), null)), null);
            }
            case McpSchema.METHOD_PROMPT_LIST -> {
                var page = runtime.discover(view, Kind.PROMPT, cursor(params));
                yield McpSchema.ListPromptsResult.builder(page.items().stream().map(Prompt.class::cast)
                        .map(prompt -> new McpSchema.Prompt(prompt.key(), prompt.title(), prompt.description(),
                                prompt.arguments().stream().map(arg -> new McpSchema.PromptArgument(arg.name(), null,
                                        arg.description(), arg.required())).toList(), null, null)).toList()).nextCursor(page.nextCursor()).build();
            }
            case McpSchema.METHOD_PROMPT_GET -> {
                String prompt = runtime.prompt(view, string(params, "name", 64), promptArguments(arguments(params)));
                yield new McpSchema.GetPromptResult(null, List.of(new McpSchema.PromptMessage(McpSchema.Role.USER,
                        new McpSchema.TextContent(prompt))), null);
            }
            default -> throw new RpcError(-32601, "Method not found.");
        };
    }

    private McpSchema.InitializeResult initialize(View view, JsonNode params) {
        string(params, "protocolVersion", 40);
        string(params.path("clientInfo"), "name", 120);
        string(params.path("clientInfo"), "version", 120);
        if (!params.path("capabilities").isObject()) {
            throw new RpcError(-32602, "Invalid client capabilities.");
        }
        runtime.connected(view);
        return new McpSchema.InitializeResult(VERSION, CAPABILITIES,
                new McpSchema.Implementation(view.slug(), view.draft().name(), view.frozen().release().version(),
                        view.draft().description(), null, null), view.draft().instructions(), null);
    }

    private McpSchema.CallToolResult call(View view, JsonNode params) {
        try {
            JsonNode result = runtime.call(view, string(params, "name", 64), arguments(params));
            return new McpSchema.CallToolResult(List.of(new McpSchema.TextContent(result.toString())), false, result, null);
        } catch (Problem failure) {
            return new McpSchema.CallToolResult(List.of(new McpSchema.TextContent(failure.code() + ": " + failure.getMessage())),
                    true, failure.toolStatus(), null);
        }
    }

    private Map<String, String> promptArguments(JsonNode arguments) {
        if (!arguments.isObject() || arguments.size() > 12) {
            throw Problem.input();
        }
        Map<String, String> parsed = new HashMap<>();
        for (var field : arguments.properties()) {
            if (!field.getValue().isTextual()) {
                throw Problem.input();
            }
            parsed.put(field.getKey(), field.getValue().textValue());
        }
        return parsed;
    }

    private Map<String, Object> object(JsonNode value) {
        return mapper.convertValue(value, new TypeReference<>() {});
    }

    private JsonNode arguments(JsonNode params) {
        return params.has("arguments") ? params.get("arguments") : mapper.createObjectNode();
    }

    private static String cursor(JsonNode params) {
        return params.has("cursor") ? string(params, "cursor", 128) : null;
    }

    private static String string(JsonNode node, String field, int length) {
        String value = node.path(field).textValue();
        if (value == null || value.isBlank() || value.length() > length) {
            throw new RpcError(-32602, "Invalid parameters.");
        }
        return value;
    }

    private static Object rpcId(JsonNode id) {
        if (id.isTextual() && id.textValue().length() <= 128) {
            return id.textValue();
        }
        return id.isIntegralNumber() && id.canConvertToLong() ? id.longValue() : null;
    }

    static String auditAction(String method) {
        return switch (method) {
            case McpSchema.METHOD_TOOLS_CALL -> "MCP_CALL";
            case McpSchema.METHOD_RESOURCES_READ -> "MCP_READ";
            case McpSchema.METHOD_PROMPT_GET -> "MCP_PROMPT";
            case McpSchema.METHOD_INITIALIZE, McpSchema.METHOD_PING -> "MCP_CONNECT";
            default -> "MCP_LIST";
        };
    }

    private void enforceTransport(String accept, String version, String session) {
        try {
            List<MediaType> types = accept == null ? List.of() : MediaType.parseMediaTypes(accept);
            if (!allows(types, MediaType.APPLICATION_JSON) || !allows(types, SSE)) {
                throw transportError("Accept must include application/json and text/event-stream.");
            }
        } catch (IllegalArgumentException e) {
            throw transportError("Invalid Accept header.");
        }
        if (version != null && !VERSION.equals(version)) {
            throw transportError("Unsupported MCP protocol version.");
        }
        if (session != null) {
            throw transportError("This endpoint does not allocate MCP sessions.");
        }
    }

    private boolean allows(List<MediaType> accept, MediaType expected) {
        return accept.stream().anyMatch(type -> type.getQualityValue() > 0 && type.getType().equals(expected.getType())
                && type.getSubtype().equals(expected.getSubtype()));
    }

    private static Problem transportError(String message) {
        return new Problem(400, "INVALID_TRANSPORT", message);
    }

    private static ResponseEntity<JSONRPCResponse> rpc(JSONRPCResponse response) {
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(response);
    }

    private static ResponseEntity<?> envelopeError(int httpStatus, int rpcCode, String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("jsonrpc", JSON_RPC);
        body.put("id", null);
        body.put("error", new JSONRPCError(rpcCode, message));
        return ResponseEntity.status(httpStatus).contentType(MediaType.APPLICATION_JSON).body(body);
    }

    private static final class RpcError extends RuntimeException {
        private final int code;

        private RpcError(int code, String message) {
            super(message);
            this.code = code;
        }
    }
}
