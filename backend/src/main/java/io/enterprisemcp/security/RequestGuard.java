package io.enterprisemcp.security;

import com.fasterxml.jackson.databind.ObjectMapper;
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
    private final Credentials credentials;
    private final ObjectMapper mapper;
    private final String mcpOrigin;
    private final Semaphore mcpSlots = new Semaphore(32);

    public RequestGuard(Credentials credentials, ObjectMapper mapper,
                        @Value("${EMP_MCP_ORIGIN:}") String mcpOrigin) {
        this.credentials = credentials;
        this.mapper = mapper;
        this.mcpOrigin = mcpOrigin;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader("Referrer-Policy", "no-referrer");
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
        boolean acquired = false;
        try {
            if (mcp) {
                String origin = request.getHeader("Origin");
                if (origin != null && (mcpOrigin.isEmpty() || !mcpOrigin.equals(origin))) {
                    throw new Problem(403, "ORIGIN_REJECTED", "This Origin is not allowed for MCP.");
                }
                acquired = mcpSlots.tryAcquire();
                if (!acquired) {
                    response.setHeader("Retry-After", "1");
                    throw new Problem(429, "BUSY", "The runtime has reached its concurrency limit.");
                }
            }
            var actor = credentials.authenticate(request.getHeader("Authorization"));
            if ((mcp && actor.role() != Role.AGENT) || (admin && actor.role() == Role.AGENT)) {
                throw Problem.forbidden();
            }
            request.setAttribute(CONTEXT, new RequestContext(actor, requestId));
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
            if (failure.status() == 401) {
                response.setHeader("WWW-Authenticate", "Bearer realm=\"enterprise-mcp\"");
            }
            writeProblem(response, requestId, failure);
        } catch (DataAccessException failure) {
            writeProblem(response, requestId, new Problem(503, "STORE_UNAVAILABLE", "The runtime store is unavailable."));
        } finally {
            if (acquired) {
                mcpSlots.release();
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
