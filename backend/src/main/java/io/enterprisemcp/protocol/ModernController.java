package io.enterprisemcp.protocol;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.enterprisemcp.domain.Models.RequestContext;
import io.enterprisemcp.domain.Problem;
import io.enterprisemcp.runtime.McpRuntime;
import io.enterprisemcp.runtime.RuntimeSnapshot.View;
import io.enterprisemcp.security.RequestGuard;
import io.enterprisemcp.security.Credentials;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.json.jackson2.JacksonMcpJsonMapper;
import io.modelcontextprotocol.modern.JsonRpc.JSONRPCNotification;
import io.modelcontextprotocol.modern.JsonRpc.JSONRPCRequest;
import io.modelcontextprotocol.modern.JsonRpc.JSONRPCResponse;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.server.HmacRequestStateCodec;
import io.modelcontextprotocol.modern.server.McpRequestManager;
import io.modelcontextprotocol.modern.server.McpServer;
import io.modelcontextprotocol.modern.server.McpTransportResponse;
import io.modelcontextprotocol.modern.server.transport.HttpServletMcpTransport;
import jakarta.annotation.PreDestroy;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

@RestController
@RequestMapping("/mcp/{tenant}/{service}/modern")
@ConditionalOnProperty(name = "EMP_MODERN_ENABLED", havingValue = "true")
public class ModernController {
    private static final String REQUEST = ModernController.class.getName() + ".request";
    private final HttpServletMcpTransport transport;
    private final McpServer server;
    private final McpRuntime runtime;

    private record RouteRequest(RequestContext context, String tenant, String service) {}

    public ModernController(ObjectMapper mapper, McpRuntime runtime, Credentials credentials) {
        this.runtime = runtime;
        var sdkMapper = new JacksonMcpJsonMapper(mapper);
        server = McpServer.builder().jsonMapper(sdkMapper)
                .serverInfo(McpSchema.Implementation.builder("enterprise-mcp", "1.3.0").build())
                .requestStateCodec(HmacRequestStateCodec.builder().jsonMapper(sdkMapper)
                        .key(credentials.digest("modern-state", "enterprise-mcp")).build())
                .feature(new ModernCapabilities(mapper, runtime)).discoverCache(0, McpSchema.CacheScope.PRIVATE).build();
        transport = HttpServletMcpTransport.builder(new AuthorizedRequests(runtime))
                .jsonMapper(sdkMapper).endpoint("/modern").maxRequestSize(256 * 1024)
                .contextExtractor(request -> McpTransportContext.create(Map.of(REQUEST, request.getAttribute(REQUEST))))
                .build();
    }

    record DelegationRequest(String tool, io.enterprisemcp.runtime.EmployeeAccounts.Action action, String state, String code) {}

    @PostMapping(value = "/employee-delegation", consumes = MediaType.APPLICATION_JSON_VALUE)
    io.enterprisemcp.runtime.EmployeeAccounts.Consent delegation(
            @org.springframework.web.bind.annotation.RequestBody DelegationRequest form, HttpServletRequest request,
            @PathVariable String tenant, @PathVariable String service) {
        if (!(request.getAttribute(RequestGuard.CONTEXT) instanceof RequestContext context)) {
            throw new Problem(401, "UNAUTHORIZED", "A valid access credential is required.");
        }
        var view = runtime.open(context, tenant, service, "EMPLOYEE_OAUTH");
        return runtime.delegation(view, form.tool(), form.action(), form.state(), form.code());
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    void post(HttpServletRequest request, HttpServletResponse response, @PathVariable String tenant,
              @PathVariable String service) throws ServletException, IOException {
        if (request.getHeader("Mcp-Session-Id") != null) {
            throw new Problem(400, "INVALID_TRANSPORT", "This endpoint does not allocate MCP sessions.");
        }
        if (!(request.getAttribute(RequestGuard.CONTEXT) instanceof RequestContext context)) {
            throw new Problem(401, "UNAUTHORIZED", "A valid access credential is required.");
        }
        request.setAttribute(REQUEST, new RouteRequest(context, tenant, service));
        transport.service((ServletRequest) request, response);
    }

    @PreDestroy
    void shutdown() {
        transport.closeGracefully();
        server.closeGracefully();
    }

    private final class AuthorizedRequests implements McpRequestManager {
        private final McpRuntime runtime;

        private AuthorizedRequests(McpRuntime runtime) {
            this.runtime = runtime;
        }

        @Override
        public Mono<McpTransportResponse> handle(McpTransportContext context, JSONRPCRequest request) {
            return handleBlocking(context, request).subscribeOn(Schedulers.boundedElastic());
        }

        @Override
        public Mono<McpTransportResponse> handleBlocking(McpTransportContext context, JSONRPCRequest request) {
            return Mono.defer(() -> {
                String action = switch (request.method()) {
                    case ModernCapabilities.WRITE_SUBMIT -> "MCP_WRITE_SUBMIT";
                    case ModernCapabilities.WRITE_WITHDRAW -> "WRITE_WITHDRAW";
                    case ModernCapabilities.WRITE_RECONCILIATION_REQUEST -> "WRITE_RECONCILE_REQUEST";
                    default -> LegacyController.auditAction(request.method());
                };
                View view = open(context, action);
                return server.handleBlocking(context.putAll(Map.of(ModernCapabilities.VIEW, view)), request)
                        .map(result -> publishMetadata(view, request.method(), result));
            });
        }

        @Override
        public Mono<Void> handleNotification(McpTransportContext context, JSONRPCNotification notification) {
            return Mono.defer(() -> {
                open(context, "MCP_CONNECT");
                return server.handleNotification(context, notification);
            });
        }

        private View open(McpTransportContext context, String action) {
            var request = (RouteRequest) context.get(REQUEST);
            return runtime.open(request.context(), request.tenant(), request.service(), action);
        }

        private McpTransportResponse publishMetadata(View view, String method, McpTransportResponse result) {
            if (!(result instanceof McpTransportResponse.Result success)
                    || !(success.response().result() instanceof Map<?, ?> data)) {
                return result;
            }
            Map<Object, Object> response = new LinkedHashMap<>(data);
            var meta = new LinkedHashMap<>();
            if (data.get("_meta") instanceof Map<?, ?> sdkMeta) {
                meta.putAll(sdkMeta);
            }
            var info = new McpSchema.Implementation(view.slug(), view.draft().name(), view.frozen().release().version(),
                    view.draft().description(), null, null);
            meta.put(McpSchema.MetaKeys.SERVER_INFO, info);
            response.put("_meta", meta);
            if (McpSchema.METHOD_SERVER_DISCOVER.equals(method)) {
                runtime.connected(view);
                response.put("instructions", view.draft().instructions());
            }
            return McpTransportResponse.result(JSONRPCResponse.result(success.response().id(), response));
        }
    }
}
