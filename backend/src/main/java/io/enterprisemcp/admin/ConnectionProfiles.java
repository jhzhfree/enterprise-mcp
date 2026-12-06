package io.enterprisemcp.admin;

import io.enterprisemcp.config.PublicEndpoints;
import io.enterprisemcp.security.OAuthAuthentication;
import io.enterprisemcp.security.OAuthAuthorities;
import io.enterprisemcp.security.OAuthAuthorities.IssuerProfile;
import io.enterprisemcp.security.ProtectedResourceMetadata;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.spec.ProtocolVersions;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
class ConnectionProfiles {
    record Profile(int schemaVersion, String tenant, String service, String transport, String origin,
                   List<Endpoint> endpoints, Authentication authentication) {}
    record Endpoint(String protocol, String protocolVersion, String path, String oauthMetadataPath) {}
    record Authentication(boolean apiKeyEnabled, List<IssuerProfile> oauthIssuers, String oauthScope) {}

    private final PublicEndpoints endpoints;
    private final OAuthAuthorities authorities;
    private final boolean apiKeys;

    ConnectionProfiles(PublicEndpoints endpoints, OAuthAuthorities authorities,
                       @Value("${EMP_MCP_API_KEYS:true}") boolean apiKeys) {
        this.endpoints = endpoints;
        this.authorities = authorities;
        this.apiKeys = apiKeys;
    }

    Profile forService(String tenant, String service) {
        List<IssuerProfile> issuers = authorities.issuerProfiles(tenant);
        boolean oauth = !issuers.isEmpty();
        String basePath = "/mcp/" + tenant + "/" + service + "/";
        Endpoint legacy = endpoint(basePath, "legacy", ProtocolVersions.MCP_2025_11_25, oauth);
        List<Endpoint> routes = endpoints.modernEnabled()
                ? List.of(legacy, endpoint(basePath, "modern", McpSchema.LATEST_PROTOCOL_VERSION, oauth))
                : List.of(legacy);
        return new Profile(1, tenant, service, "streamable-http", endpoints.configured() ? endpoints.url("") : null,
                routes, new Authentication(apiKeys, issuers, OAuthAuthentication.MCP_SCOPE));
    }

    private static Endpoint endpoint(String basePath, String protocol, String version, boolean oauth) {
        String path = basePath + protocol;
        return new Endpoint(protocol, version, path, oauth ? ProtectedResourceMetadata.PREFIX + path : null);
    }
}
