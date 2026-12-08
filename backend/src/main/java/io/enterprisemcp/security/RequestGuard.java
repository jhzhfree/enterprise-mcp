package io.enterprisemcp.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.enterprisemcp.config.PublicEndpoints;
import io.enterprisemcp.config.PublicEndpoints.McpRoute;
import io.enterprisemcp.domain.Models.RequestContext;
import io.enterprisemcp.domain.Models.Role;
import io.enterprisemcp.domain.Problem;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
public class RequestGuard extends OncePerRequestFilter {
    public static final String CONTEXT = RequestGuard.class.getName() + ".context";
    public static final String REQUEST_ID = "X-Request-Id";
    private static final int MAX_BODY = 256 * 1024;
    private static final String EMPLOYEE_DELEGATION = "/employee-delegation";
    private final Credentials credentials;
    private final ObjectMapper mapper;
    private final String mcpOrigin;
    private final Semaphore mcpSlots;
    private final OAuthAuthentication oauth;
    private final OAuthAuthorities authorities;
    private final PublicEndpoints endpoints;
    private final boolean mcpKeys;
    private final boolean adminKeys;

    public RequestGuard(Credentials credentials, ObjectMapper mapper, OAuthAuthentication oauth,
                        OAuthAuthorities authorities, PublicEndpoints endpoints,
                        @Value("${EMP_MCP_ORIGIN:}") String mcpOrigin,
                        @Value("${EMP_MCP_API_KEYS:true}") boolean mcpKeys,
                        @Value("${EMP_ADMIN_API_KEYS:true}") boolean adminKeys,
                        @Value("${EMP_MCP_CONCURRENCY:32}") int concurrency) {
        if (concurrency < 1 || concurrency > 512) {
            throw new IllegalStateException("EMP_MCP_CONCURRENCY must be between 1 and 512");
        }
        this.credentials = credentials;
        this.mapper = mapper;
        this.mcpOrigin = mcpOrigin;
        this.oauth = oauth;
        this.authorities = authorities;
        this.endpoints = endpoints;
        this.mcpKeys = mcpKeys;
        this.adminKeys = adminKeys;
        this.mcpSlots = new Semaphore(concurrency);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader("Referrer-Policy", "no-referrer");
        response.setHeader("X-Frame-Options", "DENY");
        if (request.isSecure()) {
            response.setHeader("Strict-Transport-Security", "max-age=31536000");
        }
        response.setHeader("Content-Security-Policy", "default-src 'self'; base-uri 'none'; object-src 'none'; form-action 'self'");
        String path = request.getServletPath();
        boolean mcp = path.startsWith("/mcp/");
        boolean admin = path.startsWith("/api/admin/");
        if (!mcp && !admin) {
            chain.doFilter(request, response);
            return;
        }
        String requestId = UUID.randomUUID().toString();
        response.setHeader(REQUEST_ID, requestId);
        response.setHeader("Cache-Control", "no-store");
        boolean delegation = path.endsWith("/modern" + EMPLOYEE_DELEGATION);
        String resourcePath = delegation ? path.substring(0, path.length() - EMPLOYEE_DELEGATION.length()) : path;
        McpRoute route = mcp ? endpoints.mcp(resourcePath) : null;
        boolean acquired = false;
        try {
            if (mcp) {
                if (route == null || !path.equals(request.getRequestURI())) {
                    throw Problem.missing();
                }
                String origin = singleHeader(request, "Origin");
                if (origin != null && (mcpOrigin.isEmpty() || !mcpOrigin.equals(origin))) {
                    throw new Problem(403, "ORIGIN_REJECTED", "This Origin is not allowed for MCP.");
                }
                acquired = mcpSlots.tryAcquire();
                if (!acquired) {
                    response.setHeader("Retry-After", "1");
                    throw new Problem(429, "BUSY", "The runtime has reached its concurrency limit.");
                }
            }
            String authorization = singleHeader(request, "Authorization");
            String proof = singleHeader(request, "DPoP");
            boolean isKey = OAuthAuthentication.scheme(authorization, "Bearer emp_");
            if (isKey && (!(mcp ? mcpKeys : adminKeys) || proof != null)) {
                throw OAuthAuthentication.invalidToken();
            }
            var authenticated = isKey ? new OAuthAuthentication.Authenticated(credentials.authenticate(authorization), null, null)
                    : oauth.authenticate(authorization, proof, request.getMethod(), path, route);
            var actor = authenticated.actor();
            if ((mcp && actor.role() != Role.AGENT) || (admin && actor.role() == Role.AGENT)) {
                throw Problem.forbidden();
            }
            request.setAttribute(CONTEXT, new RequestContext(actor, requestId, authenticated.workload(), authenticated.workloadGeneration()));
            if (request.getContentLengthLong() > MAX_BODY) {
                throw sizeProblem();
            }
            if ("POST".equals(request.getMethod()) || "PUT".equals(request.getMethod())) {
                byte[] body = request.getInputStream().readNBytes(MAX_BODY + 1);
                if (body.length > MAX_BODY) {
                    throw sizeProblem();
                }
                chain.doFilter(new BufferedRequest(request, body), response);
            } else {
                chain.doFilter(request, response);
            }
        } catch (Problem failure) {
            challenge(request, response, route, failure);
            writeProblem(response, requestId, failure);
        } catch (DataAccessException failure) {
            writeProblem(response, requestId, new Problem(503, "STORE_UNAVAILABLE", "The runtime store is unavailable."));
        } finally {
            if (acquired) {
                mcpSlots.release();
            }
        }
    }

    private static String singleHeader(HttpServletRequest request, String name) {
        var headers = request.getHeaders(name);
        if (!headers.hasMoreElements()) {
            return null;
        }
        String value = headers.nextElement();
        if (headers.hasMoreElements()) {
            throw new Problem(400, "AMBIGUOUS_HEADER", "Duplicate protected request header.");
        }
        return value;
    }

    private void challenge(HttpServletRequest request, HttpServletResponse response, McpRoute route, Problem failure) {
        if (failure.status() != 401 && !"INSUFFICIENT_SCOPE".equals(failure.code())) {
            return;
        }
        boolean federated = route != null && !authorities.issuers(route.tenant()).isEmpty();
        String metadata = federated ? ", resource_metadata=\"" + endpoints.url(ProtectedResourceMetadata.PREFIX + route.path()) + "\"" : "";
        String scope = route == null ? OAuthAuthentication.MANAGEMENT_SCOPE : OAuthAuthentication.MCP_SCOPE;
        String error = "INSUFFICIENT_SCOPE".equals(failure.code()) ? ", error=\"insufficient_scope\", scope=\"" + scope + "\"" : "";
        if (OAuthAuthentication.scheme(request.getHeader("Authorization"), "DPoP ")) {
            if (failure.status() == 401) {
                error = "INVALID_DPOP_PROOF".equals(failure.code()) ? ", error=\"invalid_dpop_proof\"" : ", error=\"invalid_token\"";
            }
            response.addHeader("WWW-Authenticate", "DPoP algs=\"ES256\"" + metadata + error);
        } else {
            response.addHeader("WWW-Authenticate", "Bearer realm=\"enterprise-mcp\"" + metadata + error);
            if (federated && failure.status() == 401) {
                response.addHeader("WWW-Authenticate", "DPoP algs=\"ES256\"" + metadata);
            }
        }
    }

    private void writeProblem(HttpServletResponse response, String id, Problem problem) throws IOException {
        response.setStatus(problem.status());
        response.setContentType("application/problem+json");
        mapper.writeValue(response.getOutputStream(), Map.of("type", "about:blank", "title", problem.code(),
                "status", problem.status(), "detail", problem.getMessage(), "code", problem.code(), "requestId", id));
    }

    private static Problem sizeProblem() {
        return new Problem(413, "BODY_TOO_LARGE", "Request body exceeds 256 KiB.");
    }

    private static final class BufferedRequest extends HttpServletRequestWrapper {
        private final byte[] body;

        private BufferedRequest(HttpServletRequest request, byte[] body) {
            super(request);
            this.body = body;
        }

        @Override
        public ServletInputStream getInputStream() {
            var input = new ByteArrayInputStream(body);
            return new ServletInputStream() {
                @Override public int read() { return input.read(); }
                @Override public int read(byte[] bytes, int offset, int length) { return input.read(bytes, offset, length); }
                @Override public boolean isFinished() { return input.available() == 0; }
                @Override public boolean isReady() { return true; }
                @Override public void setReadListener(ReadListener listener) { throw new UnsupportedOperationException(); }
            };
        }
    }
}
