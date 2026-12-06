package io.enterprisemcp.security;

import io.enterprisemcp.config.PublicEndpoints;
import io.enterprisemcp.domain.Problem;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class ProtectedResourceMetadata {
    public static final String PREFIX = "/.well-known/oauth-protected-resource";
    private final PublicEndpoints endpoints;
    private final OAuthAuthorities authorities;

    ProtectedResourceMetadata(PublicEndpoints endpoints, OAuthAuthorities authorities) {
        this.endpoints = endpoints;
        this.authorities = authorities;
    }

    @GetMapping(PREFIX + "/mcp/{tenant}/{service}/{protocol}")
    ResponseEntity<Map<String, Object>> forMcp(HttpServletRequest request) {
        var route = endpoints.mcp(request.getServletPath().substring(PREFIX.length()));
        var issuers = route == null ? List.<String>of() : authorities.issuers(route.tenant());
        if (issuers.isEmpty()) {
            throw Problem.missing();
        }
        return ResponseEntity.ok().cacheControl(CacheControl.maxAge(Duration.ofMinutes(5)).cachePublic())
                .body(Map.of("resource", endpoints.url(route.path()), "authorization_servers", issuers,
                        "scopes_supported", List.of(OAuthAuthentication.MCP_SCOPE), "bearer_methods_supported", List.of("header"),
                        "dpop_signing_alg_values_supported", List.of("ES256")));
    }
}
