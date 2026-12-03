package io.enterprisemcp.config;

import java.net.URI;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class PublicEndpoints {
    private static final String SLUG = "([a-z][a-z0-9-]{2,62})";
    private static final Pattern MCP_PATH = Pattern.compile("/mcp/" + SLUG + "/" + SLUG + "/(legacy|modern)");
    private final String origin;
    private final boolean modern;

    public record McpRoute(String tenant, String service, String protocol, String path) {}

    public PublicEndpoints(@Value("${EMP_PUBLIC_ORIGIN:}") String configuredOrigin,
                           @Value("${EMP_MODERN_ENABLED:false}") boolean modern) {
        if (!configuredOrigin.isBlank()) {
            URI uri = https(configuredOrigin);
            if (!uri.getRawPath().isEmpty() || uri.getRawQuery() != null || uri.getPort() == 443) {
                throw new IllegalStateException("EMP_PUBLIC_ORIGIN must be the canonical HTTPS origin without a path or query");
            }
            if (!uri.getHost().equals(uri.getHost().toLowerCase(java.util.Locale.ROOT))) {
                throw new IllegalStateException("EMP_PUBLIC_ORIGIN must use a lowercase host");
            }
        }
        this.origin = configuredOrigin;
        this.modern = modern;
    }

    public McpRoute mcp(String path) {
        var match = MCP_PATH.matcher(path);
        if (!match.matches() || (!modern && "modern".equals(match.group(3)))) {
            return null;
        }
        return new McpRoute(match.group(1), match.group(2), match.group(3), path);
    }

    public boolean modernEnabled() { return modern; }

    public boolean configured() { return !origin.isBlank(); }
    public String url(String path) { return origin + path; }

    public static URI https(String value) {
        URI uri;
        try {
            uri = URI.create(value == null ? "" : value);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("Invalid configured HTTPS URL");
        }
        if (!"https".equals(uri.getScheme()) || uri.getHost() == null || uri.getRawUserInfo() != null
                || uri.getRawFragment() != null || uri.getPort() == 0 || uri.getPort() > 65535
                || !uri.getRawAuthority().equals(uri.getHost() + (uri.getPort() >= 0 ? ":" + uri.getPort() : ""))
                || !uri.normalize().equals(uri)) {
            throw new IllegalStateException("A canonical HTTPS URL is required");
        }
        return uri;
    }
}
