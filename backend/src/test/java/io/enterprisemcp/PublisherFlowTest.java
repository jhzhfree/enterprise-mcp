package io.enterprisemcp;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.enterprisemcp.config.Bootstrap.TenantSeed;
import io.enterprisemcp.runtime.DemoInventory;
import io.enterprisemcp.security.ExternalIdentities;
import io.enterprisemcp.store.DatabaseDialect;
import io.modelcontextprotocol.modern.client.transport.HttpClientMcpTransport;
import io.modelcontextprotocol.modern.client.transport.McpHttpRequestCustomizer;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.spec.McpSchema;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.nio.file.Files;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class PublisherFlowTest {
    private static final String TOOL = "server_disk_usage";
    private static final String RESOURCE = "emp://inventory/guide";
    private static final String TEMPLATE = "inventory://assets/{asset_id}";
    private static final String PROMPT = "inspection_report";
    private static final String VERSION = "2025-11-25";
    private static final String API = "/api/admin/v1";
    private static final String MANAGE = "/services/";
    private static final String ASSET = "SERVER-001";
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private static final Map<String, Object> INPUT = Map.of("type", "object", "additionalProperties", false,
            "properties", Map.of("asset_id", Map.of("type", "string", "maxLength", 64)), "required", List.of("asset_id"));
    private static final Map<String, Object> OUTPUT = Map.of("type", "object", "additionalProperties", false,
            "properties", Map.of("asset_id", Map.of("type", "string"), "mount", Map.of("type", "string"),
                    "usage_percent", Map.of("type", "number", "minimum", 0, "maximum", 100)),
            "required", List.of("asset_id", "mount", "usage_percent"));

    private static final String WRITE_TOOL = "request_maintenance";
    private static final OAuthFixture IDP = new OAuthFixture();

    @DynamicPropertySource
    static void features(DynamicPropertyRegistry registry) {
        registry.add("EMP_OAUTH_CONFIG_FILE", () -> IDP.configPath);
        registry.add("EMP_PUBLIC_ORIGIN", () -> OAuthFixture.ORIGIN);
        registry.add("EMP_MODERN_ENABLED", () -> true);
        registry.add("EMP_ENABLE_WRITES", () -> true);
        registry.add("EMP_WRITE_APPROVAL_TTL_SECONDS", () -> 1_200);
        registry.add("EMP_WRITE_DATA_KEY", () -> IDP.writeDataKey);
        registry.add("EMP_CONNECTORS_FILE", PublisherFlowTest::connectionFixture);
        registry.add("EMP_UPSTREAM_ERP_TEST_ASSERTION", () -> fixtureSigningKey((byte) 1));
        registry.add("EMP_UPSTREAM_ERP_PRODUCTION_ASSERTION", () -> fixtureSigningKey((byte) 2));
        registry.add("EMP_UPSTREAM_ERP_TEST_CREDENTIAL", () -> "fixture-erp-test");
        registry.add("EMP_UPSTREAM_ERP_PRODUCTION_CREDENTIAL", () -> "fixture-erp-production");
        registry.add("EMP_UPSTREAM_ERP_EMPLOYEE_ASSERTION", () -> fixtureSigningKey((byte) 3));
        registry.add("EMP_UPSTREAM_DELEGATED_ERP_TEST_ALICE", () -> "fixture-employee-alice");
        registry.add("EMP_UPSTREAM_DELEGATED_ERP_TEST_BOB", () -> "fixture-employee-bob");
    }

    private static String connectionFixture() {
        try {
            var mapper = new ObjectMapper();
            var examples = Path.of("..", "docs", "examples");
            var document = (ObjectNode) mapper.readTree(examples.resolve("erp-environments.connectors.json").toFile());
            var employee = mapper.readTree(examples.resolve("erp-employee.connectors.json").toFile());
            document.withArray("connections").add(employee.at("/connections/0"));
            document.withArray("operations").add(employee.at("/operations/0"));
            Path file = Files.createTempFile("emp-connections-", ".json");
            file.toFile().deleteOnExit();
            mapper.writeValue(file.toFile(), document);
            return file.toString();
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String fixtureSigningKey(byte value) {
        byte[] bytes = new byte[32];
        Arrays.fill(bytes, value);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    @LocalServerPort int port;
    @Autowired ObjectMapper mapper;
    @Autowired DemoInventory demo;
    @Autowired ExternalIdentities identities;
    @Autowired JdbcTemplate jdbc;
    @Autowired DatabaseDialect database;

    String author;
    String reviewer;
    String auditor;
    String novaAuthor;
    String novaReviewer;

    @BeforeEach
    void operators() throws Exception {
        TenantSeed[] tenants = mapper.readValue(Path.of(System.getenv("EMP_BOOTSTRAP_FILE")).toFile(), TenantSeed[].class);
        author = secret(tenants, "acme", "author");
        reviewer = secret(tenants, "acme", "reviewer");
        auditor = secret(tenants, "acme", "auditor");
        novaAuthor = secret(tenants, "nova", "author");
        novaReviewer = secret(tenants, "nova", "reviewer");
    }

    @Test
    void exportsTenantScopedConnectionProfilesWithoutCredentials() throws Exception {
        String service = slug("connection-profile");
        data(author, "POST", "/services", Map.of("slug", service, "name", "Integration profile"), 201);
        String path = MANAGE + service + "/connection-profile";
        String mcp = "/mcp/acme/" + service + "/";
        request(port, null, "GET", API + path, null, 401);
        request(port, agent(author).secret(), "GET", API + path, null, 403);
        request(port, novaReviewer, "GET", API + path, null, 404);
        var response = request(port, auditor, "GET", API + path, null, 200);
        JsonNode profile = json(response).path("data");
        assertThat(response.headers().firstValue("Cache-Control")).contains("no-store");
        assertThat(profile.path("schemaVersion").intValue()).isEqualTo(1);
        assertThat(profile.path("tenant").textValue()).isEqualTo("acme");
        assertThat(profile.path("service").textValue()).isEqualTo(service);
        assertThat(profile.path("origin").textValue()).isEqualTo(OAuthFixture.ORIGIN);
        assertThat(profile.at("/endpoints/0/path").textValue()).isEqualTo(mcp + "legacy");
        assertThat(profile.at("/endpoints/0/protocolVersion").textValue()).isEqualTo(VERSION);
        assertThat(profile.at("/endpoints/1/oauthMetadataPath").textValue())
                .isEqualTo("/.well-known/oauth-protected-resource" + mcp + "modern");
        assertThat(profile.at("/authentication/apiKeyEnabled").booleanValue()).isTrue();
        assertThat(profile.at("/authentication/oauthIssuers")).isEqualTo(mapper.valueToTree(List.of(
                Map.of("issuer", OAuthFixture.ISSUER, "requireDpop", false),
                Map.of("issuer", OAuthFixture.DPOP_ISSUER, "requireDpop", true))));
        assertThat(profile.toString()).doesNotContain(author, auditor, "\"draft\"", "\"jwksFile\"", "\"clientIds\"");

        data(novaAuthor, "POST", "/services", Map.of("slug", service, "name", "Other integration profile"), 201);
        var other = data(novaReviewer, "GET", path, null, 200);
        assertThat(other.path("tenant").textValue()).isEqualTo("nova");
        assertThat(other.at("/authentication/oauthIssuers")).isEmpty();
        assertThat(other.at("/endpoints/1/oauthMetadataPath").isNull()).isTrue();
    }

    @Test
    void managedWorkloadRegistrationRequiresAnOptedInIssuer() throws Exception {
        String profiles = "/oauth/issuer-profiles";
        request(port, null, "GET", API + profiles, null, 401);
        assertThat(data(author, "GET", profiles, null, 200)).isEqualTo(mapper.valueToTree(List.of(
                Map.of("issuer", OAuthFixture.ISSUER, "allowManagedWorkloads", false),
                Map.of("issuer", OAuthFixture.DPOP_ISSUER, "allowManagedWorkloads", false))));
        assertThat(data(novaAuthor, "GET", profiles, null, 200)).isEmpty();
        String subject = agent(author).slug();
        String client = "octop-76a5df4a-1dad-4ae5-98ff-fd2f94ef3812";
        request(port, author, "PUT", API + "/subjects/" + subject + "/external-identity",
                Map.of("issuer", OAuthFixture.ISSUER, "externalSubject", client,
                        "bind", true, "managedWorkload", true), 422);
        assertThat(identities.actor("acme", OAuthFixture.ISSUER, client)).isNull();
    }

    @Test
    void workloadRegistrationDirectoryScopesListingAndRemovalToTheAgentAndTenant() throws Exception {
        String subject = agent(author).slug();
        String other = agent(author).slug();
        String issuer = OAuthFixture.ISSUER;
        String client = "octop-" + UUID.randomUUID();
        String secondClient = "qwenpaw-" + UUID.randomUUID();
        String path = "/subjects/" + subject + "/managed-workloads";
        identities.bind("acme", subject, issuer, "static-identity");
        identities.bindManagedWorkload("acme", subject, issuer, client);
        identities.bindManagedWorkload("acme", subject, issuer, secondClient);

        var first = data(author, "GET", path + "?limit=1", null, 200);
        String cursor = first.path("nextCursor").asText();
        var second = data(author, "GET", path + "?limit=1&after=" + cursor, null, 200);
        assertThat(first.path("items")).hasSize(1);
        assertThat(second.path("items")).hasSize(1);
        assertThat(second.path("nextCursor").isNull()).isTrue();
        assertThat(List.of(first.at("/items/0/clientId").asText(), second.at("/items/0/clientId").asText()))
                .containsExactlyInAnyOrder(client, secondClient);
        assertThat(first.at("/items/0/issuer").asText()).isEqualTo(issuer);
        String removedClient = first.at("/items/0/clientId").asText();
        assertThat(first.at("/items/0/id").asText()).isEqualTo(cursor);
        identities.bindManagedWorkload("acme", subject, issuer, removedClient);
        assertThat(data(author, "GET", path + "?limit=1", null, 200)).isEqualTo(first);

        data(novaAuthor, "POST", "/subjects", Map.of("slug", subject, "name", "Other tenant"), 201);
        assertThat(data(novaAuthor, "GET", path, null, 200).path("items")).isEmpty();
        request(port, reviewer, "GET", API + path, null, 403);
        request(port, reviewer, "DELETE", API + path + "/" + cursor, null, 403);
        request(port, novaAuthor, "DELETE", API + path + "/" + cursor, null, 404);
        request(port, author, "DELETE", API + "/subjects/" + other + "/managed-workloads/" + cursor, null, 404);
        request(port, author, "DELETE", API + path + "/" + cursor, null, 204);
        assertThat(identities.actor("acme", issuer, removedClient)).isNull();
        assertThat(identities.actor("acme", issuer, "static-identity")).isNotNull();

        identities.bindManagedWorkload("acme", subject, issuer, removedClient);
        request(port, author, "DELETE", API + path + "/" + cursor, null, 404);
        assertThat(identities.actor("acme", issuer, removedClient)).isNotNull();
        var events = data(auditor, "GET", "/audit?action=WORKLOAD_UNBIND&target=" + subject, null, 200);
        assertThat(events.path("items")).hasSize(1);
    }

    @Test
    void previewsRegisteredOpenApiToolThenUsesTheUsualReleaseFlow() throws Exception {
        String service = slug("import-preview");
        String route = MANAGE + service;
        data(author, "POST", "/services", Map.of("slug", service, "name", "OpenAPI inventory"), 201);
        JsonNode document = inventoryOpenApi();
        ((ObjectNode) document.path("paths")).putObject("/maintenance/requests").putObject("post")
                .put("operationId", "maintenance_request_create").put("summary", "Maintenance request");
        ((ObjectNode) document).putArray("servers").addObject().put("url", "https://fixture.example.invalid");

        int beforePreview = demo.requestCount();
        JsonNode preview = data(author, "POST", route + "/openapi-preview", document, 200);
        assertThat(preview).hasSize(2);
        assertThat(preview.get(1).path("tool").isNull()).isTrue();
        JsonNode tool = preview.get(0).path("tool");
        assertThat(tool.path("kind").textValue()).isEqualTo("TOOL");
        assertThat(tool.path("operation").textValue()).isEqualTo(DemoInventory.OPERATION);
        assertThat(tool.path("sampleArguments").path("asset_id").textValue()).isEqualTo(ASSET);
        assertThat(tool.path("outputSchema").path("properties").propertyStream().map(Map.Entry::getKey))
                .containsExactlyInAnyOrder("asset_id", "mount", "usage_percent");
        assertThat(data(author, "GET", route, null, 200).path("draftVersion").intValue()).isZero();
        assertThat(demo.requestCount()).isEqualTo(beforePreview);

        save(author, service, 0, "", List.of(tool), 200);
        publish(author, reviewer, service, "1.0.0", 1, 0);
        Agent agent = agent(author);
        grant(author, service, agent, List.of(scope("TOOL", DemoInventory.OPERATION, ASSET)));
        JsonNode result = call(port, "acme", service, agent.secret(), DemoInventory.OPERATION, Map.of("asset_id", ASSET));
        assertThat(result.path("structuredContent")).isEqualTo(mapper.valueToTree(
                Map.of("asset_id", ASSET, "mount", "/", "usage_percent", 68)));
    }

    @Test
    void publishesFixedRouteLookupWithAnAssetBoundToTheQuery() throws Exception {
        String service = slug("query-lookup");
        String operation = DemoInventory.LOOKUP_OPERATION;
        data(author, "POST", "/services", Map.of("slug", service, "name", "Query lookup"), 201);
        var document = mapper.readTree(Path.of("..", "docs", "examples", "inventory-query.openapi.json").toFile());
        String previewPath = MANAGE + service + "/openapi-preview";
        JsonNode preview = data(author, "POST", previewPath, document, 200).get(0);
        assertThat(preview.path("issue").isNull()).isTrue();
        JsonNode tool = preview.path("tool");
        assertThat(tool.path("sampleArguments").path("asset_id").textValue()).isEqualTo(ASSET);
        assertThat(tool.path("inputSchema").path("properties").propertyStream().map(Map.Entry::getKey)).containsExactly("asset_id");
        ((ObjectNode) document.at("/paths/~1inventory~1assets~1disk-usage/get/parameters/0"))
                .put("required", false);
        assertThat(data(author, "POST", previewPath, document, 200).get(0).path("issue").asText())
                .contains("asset parameter must be a required string");

        save(author, service, 0, "", List.of(tool), 200);
        publish(author, reviewer, service, "1.0.0", 1, 0);
        Agent agent = agent(author);
        grant(author, service, agent, List.of(scope("TOOL", operation, ASSET)));
        int visits = demo.requestCount();
        JsonNode result = call(port, "acme", service, agent.secret(), operation, Map.of("asset_id", ASSET));
        assertThat(result.path("structuredContent").path("usage_percent").intValue()).isEqualTo(68);
        assertThat(call(port, "acme", service, agent.secret(), operation, Map.of("asset_id", "SERVER-002")).toString())
                .contains("ASSET_UNAVAILABLE");
        assertThat(demo.requestCount()).isEqualTo(visits + 1);
    }

    @Test
    void openApiPreviewChecksRoleTenantReferencesAndRouteBindings() throws Exception {
        String service = slug("import-restricted");
        data(author, "POST", "/services", Map.of("slug", service, "name", "OpenAPI restrictions"), 201);
        String route = MANAGE + service + "/openapi-preview";
        ObjectNode document = inventoryOpenApi();
        request(port, reviewer, "POST", API + route, document, 403);
        request(port, novaAuthor, "POST", API + route, document, 404);

        ObjectNode schemas = (ObjectNode) document.path("components").path("schemas");
        ObjectNode disk = schemas.putObject("DiskUsage");
        disk.put("$ref", "https://fixture.example.invalid/disk.json");
        request(port, author, "POST", API + route, document, 422);

        disk.put("$ref", "#/components/schemas/DiskUsage");
        JsonNode cyclic = data(author, "POST", route, document, 200).get(0);
        assertThat(cyclic.path("tool").isNull()).isTrue();
        assertThat(cyclic.path("issue").asText()).contains("cyclic");

        ObjectNode paths = (ObjectNode) inventoryOpenApi().path("paths");
        JsonNode item = paths.remove("/inventory/assets/{assetId}/disk");
        paths.set("/inventory/assets/{assetId}/other", item);
        document.set("paths", paths);
        JsonNode mismatched = data(author, "POST", route, document, 200).get(0);
        assertThat(mismatched.path("tool").isNull()).isTrue();
        assertThat(mismatched.path("issue").asText()).contains("registered route");
    }

    private ObjectNode inventoryOpenApi() throws Exception {
        return (ObjectNode) mapper.readTree(Path.of("..", "docs", "examples", "inventory.openapi.json").toFile());
    }

    @Test
    void auditSearchAndExportUseTheSameTenantFiltersAndCursor() throws Exception {
        String service = slug("audit-evidence");
        String requestId = UUID.randomUUID().toString();
        String releaseId = UUID.randomUUID().toString();
        LocalDateTime start = LocalDateTime.parse("2026-01-01T10:00:00.123456");
        fixtureAudit("acme", service, requestId, releaseId, "disk_usage", "STARTED", start);
        fixtureAudit("acme", service, requestId, releaseId, "disk_usage", "OK", start.plusNanos(1_000));
        fixtureAudit("acme", service, requestId, releaseId, "other_target", "DENIED", start.plusNanos(1_000));
        fixtureAudit("nova", service, requestId, releaseId, "disk_usage", "DENIED", start.plusNanos(1_000));

        String query = "?service=" + service + "&subject=author&action=MCP_CALL&target=disk_usage&requestId=" + requestId
                + "&releaseId=" + releaseId + "&from=2026-01-01T10:00:00.123456Z";
        JsonNode first = data(auditor, "GET", "/audit" + query + "&limit=1", null, 200);
        assertThat(first.path("items")).hasSize(1);
        String cursor = first.path("nextCursor").textValue();
        assertThat(cursor).isEqualTo(first.at("/items/0/id").textValue());
        assertThat(first.at("/items/0/result").textValue()).isEqualTo("OK");
        JsonNode second = data(auditor, "GET", "/audit" + query + "&before=" + cursor, null, 200);
        assertThat(second.path("items")).hasSize(1);
        assertThat(second.at("/items/0/result").textValue()).isEqualTo("STARTED");
        assertThat(second.path("nextCursor").isNull()).isTrue();
        JsonNode exclusiveEnd = data(auditor, "GET", "/audit" + query + "&to=2026-01-01T10:00:00.123457Z", null, 200);
        assertThat(exclusiveEnd.path("items")).hasSize(1);
        assertThat(exclusiveEnd.at("/items/0/result").textValue()).isEqualTo("STARTED");
        assertThat(data(auditor, "GET", "/audit?requestId=" + requestId + "&result=STARTED"
                + "&from=2026-01-01T10:00:00.123456001Z", null, 200).path("items")).isEmpty();
        assertThat(data(novaAuthor, "GET", "/audit?requestId=" + requestId, null, 200).at("/items/0/result").textValue())
                .isEqualTo("DENIED");

        JsonNode evidence = data(auditor, "GET", "/audit/export" + query + "&limit=1", null, 200);
        assertThat(evidence.path("tenant").textValue()).isEqualTo("acme");
        assertThat(evidence.path("exportedBy").textValue()).isEqualTo("auditor");
        assertThat(evidence.path("schemaVersion").intValue()).isEqualTo(1);
        assertThat(evidence.path("items")).isEqualTo(first.path("items"));
        assertThat(evidence.path("nextCursor").textValue()).isEqualTo(cursor);
        assertThat(evidence.at("/filters/target").textValue()).isEqualTo("disk_usage");
        JsonNode exportEvent = data(auditor, "GET", "/audit?requestId=" + evidence.path("requestId").textValue(), null, 200)
                .at("/items/0");
        assertThat(exportEvent.path("action").textValue()).isEqualTo("AUDIT_EXPORT");
        assertThat(exportEvent.path("target").textValue()).isEqualTo("1");
        assertThat(exportEvent.path("result").textValue()).isEqualTo("PARTIAL");
        JsonNode more = data(auditor, "GET", "/audit/export" + query + "&before=" + cursor, null, 200);
        assertThat(more.path("before").textValue()).isEqualTo(cursor);
        assertThat(more.path("items")).isEqualTo(second.path("items"));
        assertThat(more.path("nextCursor").isNull()).isTrue();

        request(port, auditor, "GET", API + "/audit?from=invalid", null, 400);
        request(port, auditor, "GET", API + "/audit" + query + "&to=2026-01-01T10:00:00.000000Z", null, 422);
        request(port, auditor, "GET", API + "/audit?limit=101", null, 422);
        request(port, auditor, "GET", API + "/audit/export?limit=1001", null, 422);
        request(port, agent(author).secret(), "GET", API + "/audit/export", null, 403);
    }

    private void fixtureAudit(String tenant, String service, String requestId, String releaseId, String target, String result,
                              LocalDateTime createdAt) {
        jdbc.update("""
                INSERT INTO emp_audit(tenant, subject, service, request_id, release_id, action, target, result, created_at)
                VALUES(?, 'author', ?, ?, ?, 'MCP_CALL', ?, ?, ?)
                """, tenant, service, requestId, releaseId, target, result, database.timestamp(createdAt.toInstant(ZoneOffset.UTC)));
    }

    @Test
    void revocationOperationsAreTenantScopedAndDistinguishReviewerEvidence() throws Exception {
        String subject = slug("revocation-employee");
        String connection = "erp-employee-test";
        String pending = fixtureRevocation("acme", connection, subject, "PENDING");
        String attention = fixtureRevocation("acme", connection, subject, "ATTENTION");
        String otherTenant = fixtureRevocation("nova", connection, subject, "ATTENTION");
        String path = "/employee-revocations";
        String query = path + "?connection=" + connection + "&subject=" + subject;
        request(port, author, "GET", API + query, null, 403);
        request(port, agent(author).secret(), "GET", API + query, null, 403);
        request(port, reviewer, "GET", API + path + "?before=0", null, 422);
        request(port, reviewer, "GET", API + path + "?state=UNKNOWN", null, 400);
        assertThat(data(novaReviewer, "GET", query, null, 200).at("/items/0/grantId").textValue()).isEqualTo(otherTenant);

        JsonNode first = data(auditor, "GET", query + "&limit=1", null, 200);
        assertThat(first.path("items")).hasSize(1);
        assertThat(first.at("/items/0/grantId").textValue()).isEqualTo(attention);
        JsonNode second = data(reviewer, "GET", query + "&before=" + first.path("nextCursor").asText(), null, 200);
        assertThat(second.path("items")).hasSize(1);
        assertThat(second.at("/items/0/grantId").textValue()).isEqualTo(pending);
        assertThat(second.at("/items/0/nextAttemptAt").isTextual()).isTrue();
        assertThat(second.toString()).doesNotContain("providerHash", "refreshToken", "leaseToken", "fixture-secret");

        var form = Map.of("reference", "ERP-TICKET-420");
        String reconcile = path + "/" + attention + "/reconciliation";
        request(port, auditor, "POST", API + reconcile, form, 403);
        request(port, novaReviewer, "POST", API + reconcile, form, 404);
        request(port, reviewer, "POST", API + path + "/" + pending + "/reconciliation", form, 409);
        request(port, reviewer, "POST", API + reconcile, Map.of("reference", "not an ERP reference"), 422);
        JsonNode recorded = data(reviewer, "POST", reconcile, form, 200);
        assertThat(recorded.path("state").textValue()).isEqualTo("RECONCILED");
        assertThat(recorded.at("/reconciliation/reference").textValue()).isEqualTo("ERP-TICKET-420");
        assertThat(recorded.at("/reconciliation/reviewer").textValue()).isEqualTo("reviewer");
        assertThat(recorded.path("nextAttemptAt").isNull()).isTrue();
        request(port, reviewer, "POST", API + reconcile, form, 409);
        String auditId = recorded.at("/reconciliation/requestId").textValue();
        JsonNode events = data(auditor, "GET", "/audit?requestId=" + auditId, null, 200).path("items");
        assertThat(events).hasSize(1);
        assertThat(events.get(0).path("action").textValue()).isEqualTo("EMPLOYEE_OAUTH_ERP_RECONCILE");
        assertThat(events.get(0).path("target").textValue()).isEqualTo(connection + "/" + subject);
        assertThat(data(auditor, "GET", query + "&state=ATTENTION", null, 200).path("items")).isEmpty();
        assertThat(data(auditor, "GET", query + "&state=RECONCILED", null, 200).at("/items/0")).isEqualTo(recorded);
    }

    private String fixtureRevocation(String tenant, String connection, String subject, String state) {
        String grant = UUID.randomUUID().toString();
        Instant now = Instant.now();
        jdbc.update("""
                INSERT INTO emp_employee_oauth_revocation
                (grant_id,tenant,connection_key,subject,account,requested_by,request_id,provider_hash,refresh_token,state,
                next_attempt_at,deadline_at)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?)
                """, grant, tenant, connection, subject, "ERP-EMPLOYEE", "reviewer", UUID.randomUUID().toString(),
                "f".repeat(64), state.equals("PENDING") ? "fixture-secret".getBytes(java.nio.charset.StandardCharsets.UTF_8) : null,
                state, database.timestamp(now.plus(Duration.ofHours(1))), database.timestamp(now.plus(Duration.ofDays(1))));
        return grant;
    }

    @Test
    void sdkInitializesDiscoversAndUsesFourCapabilityKinds() throws Exception {
        String service = slug("inventory");
        setupDraft(author, service, "巡检指南 v1", sampleCapabilities(true));
        JsonNode release = publish(author, reviewer, service, "1.0.0", 1, 0);
        Agent agent = agent(author);
        grant(author, service, agent, List.of(scope("TOOL", TOOL, ASSET), scope("RESOURCE", RESOURCE),
                scope("TEMPLATE", TEMPLATE, ASSET), scope("PROMPT", PROMPT)));

        try (McpSyncClient client = client("acme", service, agent.secret())) {
            var initialized = client.initialize();
            assertThat(initialized.protocolVersion()).isEqualTo(VERSION);
            assertThat(initialized.serverInfo().version()).isEqualTo("1.0.0");
            assertThat(client.listTools().tools()).extracting(McpSchema.Tool::name).containsExactly(TOOL);
            var result = client.callTool(new McpSchema.CallToolRequest(TOOL, Map.of("asset_id", ASSET)));
            assertThat(result.isError()).isFalse();
            JsonNode output = mapper.valueToTree(result.structuredContent());
            assertThat(output.path("usage_percent").intValue()).isEqualTo(68);
            assertThat(output.path("asset_id").asText()).isEqualTo(ASSET);
            assertThat(output.has("internalTag")).isFalse();
            assertThat(client.listResources().resources()).extracting(McpSchema.Resource::uri).containsExactly(RESOURCE);
            assertThat(client.listResourceTemplates().resourceTemplates()).extracting(McpSchema.ResourceTemplate::uriTemplate)
                    .containsExactly(TEMPLATE);
            var resource = client.readResource(new McpSchema.ReadResourceRequest(RESOURCE));
            assertThat(((McpSchema.TextResourceContents) resource.contents().getFirst()).text()).isEqualTo("巡检指南 v1");
            var dynamic = client.readResource(new McpSchema.ReadResourceRequest("inventory://assets/" + ASSET));
            assertThat(((McpSchema.TextResourceContents) dynamic.contents().getFirst()).text()).contains("\"usage_percent\":68");
            assertThat(client.listPrompts().prompts()).extracting(McpSchema.Prompt::name).containsExactly(PROMPT);
            var prompt = client.getPrompt(new McpSchema.GetPromptRequest(PROMPT, Map.of("asset_group", "示例组")));
            assertThat(((McpSchema.TextContent) prompt.messages().getFirst().content()).text()).isEqualTo("请巡检示例组");
        }

        JsonNode rows = data(auditor, "GET", "/audit?service=" + service, null, 200).path("items");
        assertThat(rows.toString()).contains("MCP_CALL", "STARTED", release.get("id").asText(), "RELEASE_ACTIVATE")
                .doesNotContain(ASSET, "internalTag", agent.secret());
    }

    @Test
    void draftEditsStayOfflineAndRollbackKeepsPolicyAndSuspension() throws Exception {
        String service = slug("stable");
        setupDraft(author, service, "v1", sampleCapabilities(false));
        JsonNode first = publish(author, reviewer, service, "1.0.0", 1, 0);
        Agent agent = agent(author);
        grant(author, service, agent, List.of(scope("RESOURCE", RESOURCE), scope("TOOL", TOOL, ASSET)));

        save(author, service, 1, "v2", sampleCapabilities(false), 200);
        assertThat(resource(port, "acme", service, agent.secret())).isEqualTo("v1");
        publish(author, reviewer, service, "1.1.0", 2, 1);
        assertThat(resource(port, "acme", service, agent.secret())).isEqualTo("v2");

        grant(author, service, agent, List.of(scope("RESOURCE", RESOURCE)));
        data(reviewer, "PUT", MANAGE + service + "/suspension", Map.of("suspended", true, "reason", "maintenance"), 200);
        JsonNode rolled = data(reviewer, "POST", MANAGE + service + "/rollback", Map.of(
                "releaseId", first.path("id").asText(), "expectedEpoch", 2, "reason", "restore guide"), 200);
        assertThat(rolled.path("status").asText()).isEqualTo("SUSPENDED");
        assertThat(rolled.path("activationEpoch").longValue()).isEqualTo(3);
        assertThat(rpc(port, "acme", service, agent.secret(), "tools/list", Map.of()).statusCode()).isEqualTo(404);
        data(reviewer, "PUT", MANAGE + service + "/suspension", Map.of("suspended", false, "reason", "maintenance completed"), 200);
        assertThat(resource(port, "acme", service, agent.secret())).isEqualTo("v1");
        assertThat(rpcResult(port, "acme", service, agent.secret(), "tools/list", Map.of()).path("tools")).isEmpty();
    }

    @Test
    void releaseImpactComparesFrozenContractsAndCountsTheCurrentTenantGrants() throws Exception {
        String service = slug("release-impact");
        String caseVariant = "emp://inventory/Guide";
        String longTemplate = "inventory://demo/" + "a".repeat(64) + "/" + "b".repeat(64) + "/" + "c".repeat(53) + "/{asset_id}";
        var baselineCapabilities = List.of(tool(TOOL),
                Map.of("kind", "RESOURCE", "key", RESOURCE, "title", "Guide", "text", "v1"),
                Map.of("kind", "RESOURCE", "key", caseVariant, "title", "Other guide", "text", "v1"),
                Map.of("kind", "TEMPLATE", "key", longTemplate, "title", "Asset details", "operation", DemoInventory.OPERATION,
                        "outputSchema", OUTPUT, "sampleAsset", ASSET));
        setupDraft(author, service, "guide", baselineCapabilities);
        JsonNode first = freeze(author, service, "1.0.0", 1, 0);
        var initial = data(reviewer, "GET", releasePath(service, first) + "/impact", null, 200);
        assertThat(initial.path("baseline").isNull()).isTrue();
        assertThat(initial.path("changes").findValuesAsText("reason")).containsOnly("CAPABILITY_ADDED");
        review(reviewer, service, first);
        data(author, "POST", releasePath(service, first) + "/activate", activation(first, 0), 200);

        String added = "added_inventory";
        ObjectNode changed = mapper.valueToTree(tool(TOOL));
        ((ObjectNode) changed.at("/inputSchema/properties/asset_id")).put("maxLength", ASSET.length());
        ((ObjectNode) changed.at("/outputSchema/properties/usage_percent")).put("maximum", 101);
        ((ObjectNode) changed.at("/outputSchema/properties")).remove("mount");
        ((ObjectNode) changed.path("outputSchema")).putArray("required").add("asset_id").add("usage_percent");
        save(author, service, 1, "", List.of(changed, tool(added)), 200);
        JsonNode candidate = freeze(author, service, "2.0.0", 2, 1);
        save(author, service, 2, "later draft", baselineCapabilities, 200);

        Agent enabled = agent(author);
        Agent disabled = agent(author);
        grant(author, service, enabled, List.of(scope("TOOL", TOOL, ASSET), scope("RESOURCE", RESOURCE),
                scope("TEMPLATE", longTemplate, ASSET)));
        grant(author, service, disabled, List.of(scope("RESOURCE", RESOURCE)));
        data(author, "PUT", "/subjects/" + disabled.slug() + "/status",
                Map.of("enabled", false, "reason", "Retired fixture"), 200);
        setupDraft(novaAuthor, service, "other tenant", baselineCapabilities);
        grant(novaAuthor, service, agent(novaAuthor), List.of(scope("TOOL", TOOL, ASSET), scope("RESOURCE", RESOURCE)));

        String route = releasePath(service, candidate) + "/impact";
        request(port, enabled.secret(), "GET", API + route, null, 403);
        request(port, novaReviewer, "GET", API + route, null, 404);
        int visits = demo.requestCount();
        var report = data(reviewer, "GET", route, null, 200);
        assertThat(report.at("/baseline/id")).isEqualTo(first.path("id"));
        assertThat(report.at("/target/id")).isEqualTo(candidate.path("id"));
        assertThat(report.path("activationEpoch").longValue()).isEqualTo(1);
        assertThat(report.path("unavailableTargets")).isEmpty();
        var toolChange = impactChange(report, TOOL);
        assertThat(toolChange.path("severity").textValue()).isEqualTo("BREAKING");
        assertThat(toolChange.path("grantedAgents").longValue()).isEqualTo(1);
        assertThat(toolChange.path("findings").findValuesAsText("reason"))
                .containsExactlyInAnyOrder("INPUT_NARROWED", "OUTPUT_WIDENED", "OUTPUT_REMOVED");
        assertThat(impactChange(report, RESOURCE).path("grantedAgents").longValue()).isEqualTo(1);
        assertThat(impactChange(report, caseVariant).path("grantedAgents").longValue()).isZero();
        assertThat(impactChange(report, longTemplate).path("grantedAgents").longValue()).isEqualTo(1);
        assertThat(impactChange(report, added).path("severity").textValue()).isEqualTo("COMPATIBLE");
        assertThat(demo.requestCount()).isEqualTo(visits);

        review(reviewer, service, candidate);
        data(author, "POST", releasePath(service, candidate) + "/activate", activation(candidate, 1), 200);
        var rollback = data(reviewer, "GET", releasePath(service, first) + "/impact", null, 200);
        assertThat(rollback.at("/baseline/id")).isEqualTo(candidate.path("id"));
        assertThat(impactChange(rollback, TOOL).path("findings").findValuesAsText("reason")).contains("OUTPUT_ADDED");
    }

    private JsonNode impactChange(JsonNode report, String key) {
        for (JsonNode change : report.path("changes")) {
            if (key.equals(change.path("key").textValue())) return change;
        }
        throw new AssertionError("Missing release change for " + key);
    }

    @Test
    void connectorImpactUsesActiveManifestsAndPagesThroughUnaffectedServices() throws Exception {
        String prefix = slug("catalog-impact");
        String unaffected = prefix + "-a";
        String affected = prefix + "-b";
        String unpublished = prefix + "-c";
        setupDraft(author, unaffected, "guide",
                List.of(Map.of("kind", "RESOURCE", "key", RESOURCE, "title", "Guide", "text", "guide")));
        publish(author, reviewer, unaffected, "1.0.0", 1, 0);
        setupDraft(author, affected, "guide", List.of(tool(TOOL), writeTool(),
                Map.of("kind", "TEMPLATE", "key", TEMPLATE, "title", "Asset details", "operation", DemoInventory.OPERATION,
                        "outputSchema", OUTPUT, "sampleAsset", ASSET)));
        var active = publish(author, reviewer, affected, "1.0.0", 1, 0);
        data(reviewer, "PUT", MANAGE + affected + "/suspension",
                Map.of("suspended", true, "reason", "Fixture maintenance"), 200);
        save(author, affected, 1, "", List.of(tool("draft_only")), 200);
        setupDraft(author, unpublished, "", List.of(tool("unpublished_tool")));
        setupDraft(novaAuthor, affected, "", List.of(tool("nova_only")));
        publish(novaAuthor, novaReviewer, affected, "2.0.0", 1, 0);

        ObjectNode report = mapper.createObjectNode().put("ok", true).put("writesEnabled", false);
        var operations = report.putArray("operations");
        var read = operations.addObject().put("entry", 1).put("key", DemoInventory.OPERATION)
                .put("state", "CHECKED").put("fingerprint", "0".repeat(64));
        read.putArray("tenants").add("acme");
        operations.addObject().put("entry", 2).put("key", DemoInventory.WRITE_OPERATION).put("state", "DISABLED_WRITE")
                .putNull("fingerprint").putArray("tenants");
        report.putArray("changes");
        report.putArray("issues");
        String route = "/operations/impact";
        int upstreamRequests = demo.requestCount();

        request(port, agent(author).secret(), "POST", API + route, report, 403);
        request(port, null, "POST", API + route, report, 401);
        var invalid = report.deepCopy().put("ok", false);
        request(port, auditor, "POST", API + route, invalid, 422);

        var first = data(auditor, "POST", route + "?limit=1&after=" + prefix, report, 200);
        assertThat(first.path("checkedServices").asInt()).isEqualTo(1);
        assertThat(first.path("items")).isEmpty();
        assertThat(first.path("nextCursor").asText()).isEqualTo(unaffected);
        var second = data(auditor, "POST", route + "?limit=1&after=" + unaffected, report, 200);
        var item = second.path("items").get(0);
        assertThat(item.path("service").asText()).isEqualTo(affected);
        assertThat(item.path("releaseId")).isEqualTo(active.path("id"));
        assertThat(item.path("version").asText()).isEqualTo("1.0.0");
        assertThat(item.path("suspended").asBoolean()).isTrue();
        assertThat(item.path("capabilities").findValuesAsText("key")).containsExactlyInAnyOrder(TOOL, WRITE_TOOL, TEMPLATE);
        assertThat(item.path("capabilities").findValuesAsText("reason"))
                .containsExactlyInAnyOrder("FINGERPRINT_CHANGED", "DISABLED_WRITE", "FINGERPRINT_CHANGED");
        assertThat(item.at("/capabilities/0/currentBindingAvailable").asBoolean()).isTrue();

        var other = data(novaReviewer, "POST", route + "?limit=1&after=" + prefix, report, 200);
        assertThat(other.path("tenant").asText()).isEqualTo("nova");
        assertThat(other.at("/items/0/version").asText()).isEqualTo("2.0.0");
        assertThat(other.at("/items/0/capabilities/0/reason").asText()).isEqualTo("TENANT_UNAVAILABLE");
        assertThat(other.at("/items/0/capabilities/0/key").asText()).isEqualTo("nova_only");

        String fingerprint = data(author, "GET", releasePath(affected, active), null, 200)
                .path("manifest").path("operationFingerprints").path(DemoInventory.OPERATION).asText();
        read.put("fingerprint", fingerprint);
        var compatible = data(auditor, "POST", route + "?limit=1&after=" + unaffected, report, 200);
        assertThat(compatible.at("/items/0/capabilities").findValuesAsText("key")).containsExactly(WRITE_TOOL);
        assertThat(demo.requestCount()).isEqualTo(upstreamRequests);
    }

    @Test
    void grantsAndAssetScopeAreRecheckedBeforeAnyDownstreamRequest() throws Exception {
        String service = slug("access");
        setupDraft(author, service, "guide", sampleCapabilities(false));
        publish(author, reviewer, service, "1.0.0", 1, 0);
        Agent visible = agent(author);
        Agent hidden = agent(author);
        grant(author, service, visible, List.of(scope("TOOL", TOOL, ASSET)));
        grant(author, service, hidden, List.of());

        int visits = demo.requestCount();
        assertThat(rpcResult(port, "acme", service, hidden.secret(), "tools/list", Map.of()).path("tools")).isEmpty();
        JsonNode denied = call(port, "acme", service, hidden.secret(), TOOL, Map.of("asset_id", ASSET));
        JsonNode nonexistent = call(port, "acme", service, hidden.secret(), "unknown_tool", Map.of("asset_id", ASSET));
        assertThat(denied).isEqualTo(nonexistent);
        assertThat(call(port, "acme", service, visible.secret(), TOOL, Map.of("asset_id", "SERVER-002")).toString())
                .contains("ASSET_UNAVAILABLE");
        assertThat(call(port, "acme", service, visible.secret(), TOOL, Map.of("asset_id", List.of(ASSET))).toString())
                .contains("INVALID_ARGUMENTS");
        assertThat(call(port, "acme", service, visible.secret(), TOOL, Map.of("asset_id", ASSET, "other", true)).toString())
                .contains("INVALID_ARGUMENTS");
        assertThat(demo.requestCount()).isEqualTo(visits);

        grant(author, service, visible, List.of(scope("TOOL", TOOL, "SERVER-999")));
        assertThat(call(port, "acme", service, visible.secret(), TOOL, Map.of("asset_id", "SERVER-999")).toString())
                .contains("ASSET_UNAVAILABLE");
        assertThat(demo.requestCount()).isEqualTo(visits + 1);
    }

    @Test
    void accessReadinessUsesTheActiveReleaseAndExplainsIndependentGrants() throws Exception {
        String service = slug("access-readiness");
        setupDraft(author, service, "guide", sampleCapabilities(true));
        Agent agent = agent(author);
        String servicePath = MANAGE + service;
        String check = servicePath + "/grants/" + agent.slug() + "/check";
        var draft = data(auditor, "GET", check, null, 200);
        assertThat(draft.path("connectionIssues")).containsExactly(
                mapper.getNodeFactory().textNode("SERVICE_UNPUBLISHED"), mapper.getNodeFactory().textNode("CONNECTION_NOT_GRANTED"));
        assertThat(draft.path("capabilities")).isEmpty();

        var release = publish(author, reviewer, service, "1.0.0", 1, 0);
        var unpublished = new java.util.ArrayList<>(sampleCapabilities(true));
        unpublished.add(tool("draft_only_tool"));
        save(author, service, 1, "changed draft", unpublished, 200);
        grant(author, service, agent, List.of(
                Map.of("kind", "TOOL", "key", TOOL, "discover", true, "use", false, "allowedAssets", List.of(ASSET)),
                Map.of("kind", "RESOURCE", "key", RESOURCE, "discover", false, "use", true, "allowedAssets", List.of()),
                scope("TEMPLATE", TEMPLATE, ASSET)));
        request(port, agent.secret(), "GET", API + check, null, 403);
        data(novaAuthor, "POST", "/services", Map.of("slug", service, "name", "Other tenant service"), 201);
        request(port, novaReviewer, "GET", API + check, null, 404);
        request(port, auditor, "GET", API + check + "?asset=bad.asset", null, 422);

        int visits = demo.requestCount();
        var report = data(auditor, "GET", check + "?asset=" + ASSET, null, 200);
        assertThat(report.path("releaseId")).isEqualTo(release.path("id"));
        assertThat(report.path("releaseVersion").textValue()).isEqualTo("1.0.0");
        assertThat(report.path("activationEpoch").longValue()).isEqualTo(1);
        assertThat(report.path("policyEpoch")).isEqualTo(data(author, "GET", servicePath, null, 200).path("policyEpoch"));
        assertThat(report.path("connectionIssues")).isEmpty();
        assertThat(report.path("capabilities").findValuesAsText("key")).containsExactly(TOOL, RESOURCE, TEMPLATE, PROMPT);
        assertThat(accessVerdict(report, TOOL, "discovery")).isEqualTo("ALLOWED");
        assertThat(accessVerdict(report, TOOL, "invocation")).isEqualTo("INVOCATION_NOT_GRANTED");
        assertThat(accessVerdict(report, RESOURCE, "discovery")).isEqualTo("DISCOVERY_NOT_GRANTED");
        assertThat(accessVerdict(report, RESOURCE, "invocation")).isEqualTo("ALLOWED");
        assertThat(accessVerdict(report, TEMPLATE, "invocation")).isEqualTo("ALLOWED");
        assertThat(accessVerdict(data(auditor, "GET", check, null, 200), TEMPLATE, "invocation")).isEqualTo("ASSET_REQUIRED");
        assertThat(accessVerdict(data(auditor, "GET", check + "?asset=SERVER-002", null, 200), TEMPLATE, "invocation"))
                .isEqualTo("ASSET_NOT_GRANTED");

        assertThat(rpcResult(port, "acme", service, agent.secret(), "tools/list", Map.of()).path("tools")).hasSize(1);
        assertThat(call(port, "acme", service, agent.secret(), TOOL, Map.of("asset_id", ASSET)).toString())
                .contains("CAPABILITY_UNAVAILABLE");
        assertThat(resource(port, "acme", service, agent.secret())).isEqualTo("guide");
        assertThat(demo.requestCount()).isEqualTo(visits);

        data(reviewer, "PUT", servicePath + "/suspension", Map.of("suspended", true, "reason", "Integration fixture"), 200);
        data(author, "PUT", "/subjects/" + agent.slug() + "/status", Map.of("enabled", false, "reason", "Fixture disabled"), 200);
        var blocked = data(auditor, "GET", check, null, 200);
        assertThat(blocked.path("connectionIssues")).containsExactly(
                mapper.getNodeFactory().textNode("SERVICE_SUSPENDED"), mapper.getNodeFactory().textNode("AGENT_DISABLED"));
        assertThat(accessVerdict(blocked, RESOURCE, "invocation")).isEqualTo("CONNECTION_BLOCKED");
    }

    private String accessVerdict(JsonNode report, String key, String action) {
        for (JsonNode capability : report.path("capabilities")) {
            if (key.equals(capability.path("key").textValue())) {
                return capability.path(action).textValue();
            }
        }
        throw new AssertionError("Missing capability in access report: " + key);
    }

    @Test
    void tenantsCanPublishSameServiceWithoutSharingDataOrKeys() throws Exception {
        String service = slug("tenant");
        setupDraft(author, service, "acme", sampleCapabilities(false));
        setupDraft(novaAuthor, service, "nova", sampleCapabilities(false));
        publish(author, reviewer, service, "1.0.0", 1, 0);
        publish(novaAuthor, novaReviewer, service, "1.0.0", 1, 0);
        Agent acme = agent(author);
        Agent nova = agent(novaAuthor);
        grant(author, service, acme, List.of(scope("TOOL", TOOL, ASSET)));
        grant(novaAuthor, service, nova, List.of(scope("TOOL", TOOL, ASSET)));

        assertThat(call(port, "acme", service, acme.secret(), TOOL, Map.of("asset_id", ASSET))
                .path("structuredContent").path("usage_percent").intValue()).isEqualTo(68);
        assertThat(call(port, "nova", service, nova.secret(), TOOL, Map.of("asset_id", ASSET))
                .path("structuredContent").path("usage_percent").intValue()).isEqualTo(24);
        assertThat(rpc(port, "nova", service, acme.secret(), "tools/list", Map.of()).statusCode()).isEqualTo(404);
        request(port, author, "GET", API + MANAGE + service + "/grants/" + nova.slug(), null, 404);
        request(port, author, "POST", API + "/api-keys/" + nova.keyId() + "/revoke", null, 404);
        request(port, nova.secret(), "GET", API + "/session", null, 403);
    }

    @Test
    void activationIsCompareAndSwapAndApprovalUsesIndependentRole() throws Exception {
        String service = slug("activation");
        setupDraft(author, service, "guide", sampleCapabilities(false));
        JsonNode a = freeze(author, service, "1.0.0", 1, 0);
        JsonNode b = freeze(author, service, "1.1.0", 1, 0);
        String route = releasePath(service, a);
        request(port, author, "POST", API + route + "/review", reviewForm(a), 403);
        request(port, reviewer, "POST", API + route + "/review",
                Map.of("manifestHash", "wrong", "approve", true, "note", "verified"), 409);
        review(reviewer, service, a);
        review(reviewer, service, b);
        try (var threads = Executors.newFixedThreadPool(2)) {
            var first = threads.submit(() -> send(port, author, "POST", API + route + "/activate",
                    activation(a, 0), Map.of()).statusCode());
            var second = threads.submit(() -> send(port, author, "POST", API + releasePath(service, b) + "/activate",
                    activation(b, 0), Map.of()).statusCode());
            assertThat(List.of(first.get(12, TimeUnit.SECONDS), second.get(12, TimeUnit.SECONDS))).containsExactlyInAnyOrder(200, 409);
        }
        assertThat(data(author, "GET", MANAGE + service, null, 200).path("activationEpoch").intValue()).isEqualTo(1);
        assertThat(data(auditor, "GET", "/audit?service=" + service, null, 200).path("items"))
                .filteredOn(row -> "RELEASE_ACTIVATE".equals(row.path("action").asText())).hasSize(1);
    }

    @Test
    void revalidatesTheActiveReleaseWithoutReplacingADraft() throws Exception {
        String service = slug("revalidate");
        String route = MANAGE + service;
        String revalidate = route + "/releases/revalidate";
        setupDraft(author, service, "", List.of(tool(TOOL)));
        JsonNode active = publish(author, reviewer, service, "1.0.0", 1, 0);
        String sourceId = active.path("id").asText();
        save(author, service, 1, "", List.of(tool("draft_only")), 200);
        JsonNode draft = data(author, "GET", route, null, 200).path("draft");
        JsonNode draftReport = data(author, "POST", route + "/tests", Map.of("expectedDraftVersion", 2), 201);
        var form = Map.of("sourceReleaseId", sourceId, "expectedEpoch", 1, "version", "1.0.1", "summary", "Recheck the connector");
        request(port, reviewer, "POST", API + revalidate, form, 403);
        request(port, novaAuthor, "POST", API + revalidate, form, 404);
        ObjectNode stale = mapper.valueToTree(form);
        request(port, author, "POST", API + revalidate, stale.put("expectedEpoch", 0), 409);
        request(port, author, "POST", API + revalidate, stale.put("expectedEpoch", 1)
                .put("sourceReleaseId", UUID.randomUUID().toString()), 409);

        int visits = demo.requestCount();
        JsonNode result = data(author, "POST", revalidate, form, 201);
        JsonNode report = result.path("report");
        JsonNode candidate = result.path("candidate");
        assertThat(report.path("passed").asBoolean()).isTrue();
        assertThat(report.path("draftVersion").isNull()).isTrue();
        assertThat(report.path("sourceReleaseId").textValue()).isEqualTo(sourceId);
        assertThat(report.path("sourceReleaseVersion").textValue()).isEqualTo("1.0.0");
        assertThat(candidate.path("reportId")).isEqualTo(report.path("id"));
        assertThat(candidate.path("state").textValue()).isEqualTo("CANDIDATE");
        assertThat(data(reviewer, "GET", route + "/tests/" + report.path("id").textValue(), null, 200)).isEqualTo(report);
        assertThat(data(author, "GET", route + "/tests/latest", null, 200)).isEqualTo(draftReport);
        assertThat(data(author, "GET", releasePath(service, candidate), null, 200).path("manifest"))
                .isEqualTo(data(author, "GET", releasePath(service, active), null, 200).path("manifest"));
        assertThat(data(author, "GET", route, null, 200).path("activeReleaseId").textValue()).isEqualTo(sourceId);
        request(port, author, "POST", API + revalidate, form, 409);
        request(port, author, "POST", API + route + "/releases", freezeForm("1.0.2", 2, 1, report), 409);
        request(port, author, "POST", API + releasePath(service, candidate) + "/activate", activation(candidate, 1), 409);
        assertThat(data(auditor, "GET", "/audit?service=" + service, null, 200).path("items"))
                .filteredOn(row -> "RELEASE_REVALIDATE".equals(row.path("action").asText())).hasSize(1);
        assertThat(demo.requestCount()).isEqualTo(visits);

        review(reviewer, service, candidate);
        data(author, "POST", releasePath(service, candidate) + "/activate", activation(candidate, 1), 200);
        JsonNode after = data(author, "GET", route, null, 200);
        assertThat(after.path("activeReleaseId")).isEqualTo(candidate.path("id"));
        assertThat(after.path("draftVersion").intValue()).isEqualTo(2);
        assertThat(after.path("draft")).isEqualTo(draft);
    }

    @Test
    void oldAndFailedFixtureReportsCannotFreezeANewDraft() throws Exception {
        String service = slug("fixture");
        setupDraft(author, service, "guide", sampleCapabilities(false));
        JsonNode report = data(author, "POST", MANAGE + service + "/tests", Map.of("expectedDraftVersion", 1), 201);
        assertThat(report.path("passed").asBoolean()).isTrue();
        save(author, service, 0, "stale", sampleCapabilities(false), 409);
        ObjectNode tool = (ObjectNode) mapper.valueToTree(tool(TOOL));
        ((ObjectNode) tool.path("outputSchema").path("properties").path("usage_percent")).put("minimum", 99);
        save(author, service, 1, "new", List.of(tool), 200);
        request(port, author, "POST", API + MANAGE + service + "/releases", freezeForm("1.0.0", 2, 0, report), 409);
        JsonNode failed = data(author, "POST", MANAGE + service + "/tests", Map.of("expectedDraftVersion", 2), 201);
        assertThat(failed.path("passed").asBoolean()).isFalse();
        assertThat(failed.path("cases").get(0).path("code").asText()).isEqualTo("INVALID_UPSTREAM_RESULT");
        request(port, author, "POST", API + MANAGE + service + "/releases", freezeForm("1.0.0", 2, 0, failed), 409);
    }

    @Test
    void grantChangesAndReleaseChangesInvalidateOpaqueCursors() throws Exception {
        String service = slug("paged");
        var capabilities = java.util.stream.IntStream.range(0, 53)
                .mapToObj(index -> tool("disk_" + String.format("%02d", index))).toList();
        setupDraft(author, service, "guide", capabilities);
        publish(author, reviewer, service, "1.0.0", 1, 0);
        Agent agent = agent(author);
        var scopes = capabilities.stream().map(tool -> scope("TOOL", (String) tool.get("key"), ASSET)).toList();
        grant(author, service, agent, scopes);
        JsonNode first = rpcResult(port, "acme", service, agent.secret(), "tools/list", Map.of());
        assertThat(first.path("tools")).hasSize(50);
        String cursor = first.path("nextCursor").asText();
        JsonNode next = rpcResult(port, "acme", service, agent.secret(), "tools/list", Map.of("cursor", cursor));
        assertThat(next.path("tools")).hasSize(3);
        assertThat(json(rpc(port, "acme", service, agent.secret(), "tools/list", Map.of("cursor", cursor + "0")))
                .path("error").path("message").asText()).isEqualTo("INVALID_CURSOR");

        grant(author, service, agent, scopes.subList(0, 52));
        assertThat(json(rpc(port, "acme", service, agent.secret(), "tools/list", Map.of("cursor", cursor)))
                .path("error").path("message").asText()).isEqualTo("INVALID_CURSOR");
        String current = rpcResult(port, "acme", service, agent.secret(), "tools/list", Map.of()).path("nextCursor").asText();
        save(author, service, 1, "new", capabilities, 200);
        publish(author, reviewer, service, "1.1.0", 2, 1);
        assertThat(json(rpc(port, "acme", service, agent.secret(), "tools/list", Map.of("cursor", current)))
                .path("error").path("message").asText()).isEqualTo("INVALID_CURSOR");
    }

    @Test
    void revokedKeyIsDeniedByIndependentRuntimeReadingTheSameDatabase() throws Exception {
        String service = slug("replica");
        setupDraft(author, service, "persisted", sampleCapabilities(false));
        publish(author, reviewer, service, "1.0.0", 1, 0);
        Agent agent = agent(author);
        grant(author, service, agent, List.of(scope("RESOURCE", RESOURCE), scope("TOOL", TOOL, ASSET)));
        try (var second = new SpringApplicationBuilder(PublisherApplication.class).run("--server.port=0")) {
            int secondPort = ((ServletWebServerApplicationContext) second).getWebServer().getPort();
            assertThat(resource(secondPort, "acme", service, agent.secret())).isEqualTo("persisted");
            data(reviewer, "PUT", MANAGE + service + "/suspension", Map.of("suspended", true, "reason", "pause"), 200);
            assertThat(rpc(secondPort, "acme", service, agent.secret(), "tools/list", Map.of()).statusCode()).isEqualTo(404);
            data(reviewer, "PUT", MANAGE + service + "/suspension", Map.of("suspended", false, "reason", "resume"), 200);
            grant(author, service, agent, List.of(scope("RESOURCE", RESOURCE)));
            assertThat(rpcResult(secondPort, "acme", service, agent.secret(), "tools/list", Map.of()).path("tools")).isEmpty();
            request(port, author, "POST", API + "/api-keys/" + agent.keyId() + "/revoke", null, 204);
            assertThat(rpc(secondPort, "acme", service, agent.secret(), "tools/list", Map.of()).statusCode()).isEqualTo(401);
        }
        assertThat(rpc(port, "acme", service, agent.secret(), "tools/list", Map.of()).statusCode()).isEqualTo(401);
    }

    @Test
    void ingressRejectsWrongProtocolOriginAndOversizedBodies() throws Exception {
        String service = slug("ingress");
        setupDraft(author, service, "guide", sampleCapabilities(false));
        publish(author, reviewer, service, "1.0.0", 1, 0);
        Agent agent = agent(author);
        grant(author, service, agent, List.of());
        String endpoint = endpoint("acme", service);
        Map<String, Object> message = Map.of("jsonrpc", "2.0", "id", 7, "method", "tools/list");
        Map<String, String> accept = Map.of("Accept", "application/json, text/event-stream");
        assertThat(send(port, agent.secret(), "POST", endpoint, message, Map.of(
                "Accept", accept.get("Accept"), "Origin", "https://console.example.test")).statusCode()).isEqualTo(403);
        assertThat(send(port, agent.secret(), "POST", endpoint, message, Map.of(
                "Accept", accept.get("Accept"), "MCP-Protocol-Version", "2026-07-28")).statusCode()).isEqualTo(400);
        assertThat(send(port, agent.secret(), "GET", endpoint, null, accept).statusCode()).isEqualTo(405);
        assertThat(send(port, agent.secret(), "POST", endpoint, Map.of("value", "a".repeat(270000)), accept)
                .statusCode()).isEqualTo(413);
        assertThat(send(port, agent.secret(), "POST", endpoint, Map.of("jsonrpc", "1.0", "id", 1, "method", "ping"), accept)
                .statusCode()).isEqualTo(400);
        assertThat(send(port, null, "POST", endpoint, message, accept).statusCode()).isEqualTo(401);
        assertThat(send(port, author, "POST", endpoint, message, accept).statusCode()).isEqualTo(403);
    }

    @Test
    void unregisteredOperationsAndUnsupportedSchemaKeywordsAreRejected() throws Exception {
        String service = slug("schema");
        data(author, "POST", "/services", Map.of("slug", service, "name", "schema"), 201);
        ObjectNode tool = mapper.valueToTree(tool(TOOL));
        tool.put("operation", "unregistered_operation");
        save(author, service, 0, "invalid", List.of(tool), 422);
        tool.put("operation", DemoInventory.OPERATION);
        ((ObjectNode) tool.get("inputSchema")).put("$ref", "#/unsupported");
        save(author, service, 0, "invalid", List.of(tool), 422);
        assertThat(data(author, "GET", MANAGE + service, null, 200).path("draftVersion").intValue()).isZero();
    }

    @Test
    void staleGrantFormCannotRestoreRevokedAccess() throws Exception {
        String service = slug("policy");
        setupDraft(author, service, "guide", sampleCapabilities(false));
        publish(author, reviewer, service, "1.0.0", 1, 0);
        Agent agent = agent(author);
        grant(author, service, agent, List.of(scope("TOOL", TOOL, ASSET)));
        String path = MANAGE + service + "/grants/" + agent.slug();
        long epoch = data(author, "GET", path, null, 200).path("policyEpoch").longValue();
        data(author, "PUT", path, Map.of("expectedPolicyEpoch", epoch, "connect", false, "capabilities", List.of()), 200);
        request(port, author, "PUT", API + path, Map.of("expectedPolicyEpoch", epoch,
                "connect", true, "capabilities", List.of(scope("TOOL", TOOL, ASSET))), 409);
        assertThat(rpc(port, "acme", service, agent.secret(), "tools/list", Map.of()).statusCode()).isEqualTo(404);
    }

    @Test
    void modernDiscoveryReportsInvocationGrantsWithoutChangingDiscoveryVisibility() throws Exception {
        String service = slug("discovery-grant");
        setupDraft(author, service, "guide", sampleCapabilities(false));
        publish(author, reviewer, service, "1.0.0", 1, 0);
        Agent agent = agent(author);
        grant(author, service, agent, List.of(Map.of(
                "kind", "TOOL", "key", TOOL, "discover", true, "use", false, "allowedAssets", List.of(ASSET))));
        var transport = HttpClientMcpTransport.builder("http://127.0.0.1:" + port + "/mcp/acme/" + service + "/modern")
                .requestCustomizer(McpHttpRequestCustomizer.fromSync((request, headers, ctx) ->
                        headers.set("Authorization", "Bearer " + agent.secret()))).build();
        var client = io.modelcontextprotocol.modern.client.McpClient.sync(transport).build();
        var discovered = client.tools().list().tools().getFirst();
        assertThat(discovered.name()).isEqualTo(TOOL);
        assertThat(discovered.meta()).containsOnly(Map.entry("io.enterprisemcp/invocationGranted", false));
        assertThat(client.tool(TOOL).arguments(Map.of("asset_id", ASSET)).call().isError()).isTrue();

        grant(author, service, agent, List.of(scope("TOOL", TOOL, ASSET)));
        assertThat(client.tools().list().tools().getFirst().meta())
                .containsOnly(Map.entry("io.enterprisemcp/invocationGranted", true));
        assertThat(client.tool(TOOL).arguments(Map.of("asset_id", ASSET)).call().isError()).isFalse();
    }

    @Test
    void modernSdkDiscoversCallsAndEnforcesWireHeaders() throws Exception {
        String service = slug("modern");
        setupDraft(author, service, "modern guide", sampleCapabilities(true));
        publish(author, reviewer, service, "1.0.0", 1, 0);
        Agent agent = agent(author);
        grant(author, service, agent, List.of(scope("TOOL", TOOL, ASSET), scope("RESOURCE", RESOURCE),
                scope("TEMPLATE", TEMPLATE, ASSET), scope("PROMPT", PROMPT)));
        String route = "/mcp/acme/" + service + "/modern";
        var transport = HttpClientMcpTransport.builder("http://127.0.0.1:" + port + route)
                .requestCustomizer(McpHttpRequestCustomizer.fromSync((request, headers, ctx) ->
                        headers.set("Authorization", "Bearer " + agent.secret()))).build();
        var client = io.modelcontextprotocol.modern.client.McpClient.sync(transport).build();
        var discovery = client.discover();
        assertThat(discovery.supportedVersions()).containsExactly("2026-07-28");
        assertThat(discovery.ttlMs()).isZero();
        assertThat(discovery.cacheScope().toString()).isEqualToIgnoringCase("private");
        assertThat(discovery.instructions()).isEqualTo("只读巡检");
        assertThat(client.tools().list().tools()).hasSize(1);
        assertThat(client.tool(TOOL).arguments(Map.of("asset_id", ASSET)).call().isError()).isFalse();
        assertThat(client.resources().list().resources()).hasSize(1);
        assertThat(client.resourceTemplates().list().resourceTemplates()).hasSize(1);
        assertThat(client.resource(RESOURCE).read().contents()).hasSize(1);
        assertThat(client.prompts().list().prompts()).hasSize(1);
        assertThat(client.prompt(PROMPT).arguments(Map.of("asset_group", "team")).get().messages()).hasSize(1);

        var modern = io.modelcontextprotocol.modern.McpSchema.MetaKeys.PROTOCOL_VERSION;
        Map<String, Object> params = Map.of("_meta", Map.of(modern, "2026-07-28",
                io.modelcontextprotocol.modern.McpSchema.MetaKeys.CLIENT_CAPABILITIES, Map.of()));
        var result = send(port, agent.secret(), "POST", route, Map.of("method", "tools/list", "jsonrpc", "2.0", "id", 1,
                "params", params), Map.of("Mcp-Method", "resources/list", "MCP-Protocol-Version", "2026-07-28"));
        assertThat(result.statusCode()).isEqualTo(400);
        assertThat(json(result).path("error").path("message").asText()).contains("header");
        assertThat(send(port, agent.secret(), "GET", route, null, Map.of()).statusCode()).isEqualTo(405);
    }

    @Test
    void oauthMetadataAndBearerRequireIssuerSubjectAudienceScopeAndTokenType() throws Exception {
        String service = slug("oauth");
        setupDraft(author, service, "guide", sampleCapabilities(false));
        publish(author, reviewer, service, "1.0.0", 1, 0);
        Agent agent = agent(author);
        grant(author, service, agent, List.of(scope("TOOL", TOOL, ASSET)));
        String ext = slug("external");
        String identityPath = "/subjects/" + agent.slug() + "/external-identity";
        request(port, author, "PUT", API + identityPath, Map.of(
                "issuer", OAuthFixture.ISSUER, "externalSubject", ext, "bind", true), 204);
        String path = endpoint("acme", service);
        String resource = OAuthFixture.ORIGIN + path;
        String metadata = "/.well-known/oauth-protected-resource" + path;
        var challenge = rpc(port, "acme", service, null, "tools/list", Map.of());
        assertThat(challenge.statusCode()).isEqualTo(401);
        assertThat(challenge.headers().allValues("WWW-Authenticate").toString()).contains(OAuthFixture.ORIGIN + metadata);
        var document = json(request(port, null, "GET", metadata, null, 200));
        assertThat(document.path("resource").asText()).isEqualTo(resource);
        assertThat(document.path("authorization_servers").toString()).contains(OAuthFixture.ISSUER);
        String key = IDP.access(OAuthFixture.ISSUER, ext, resource, "mcp:access", null, "at+jwt", 120);
        assertThat(rpcResult(port, "acme", service, key, "tools/list", Map.of()).path("tools")).hasSize(1);
        assertThat(rpc(port, "acme", service, IDP.access(OAuthFixture.ISSUER, ext, resource + "/other", "mcp:access", null, "at+jwt", 120),
                "tools/list", Map.of()).statusCode()).isEqualTo(401);
        assertThat(rpc(port, "acme", service, IDP.access(OAuthFixture.ISSUER, ext, resource, "profile", null, "at+jwt", 120),
                "tools/list", Map.of()).statusCode()).isEqualTo(403);
        assertThat(rpc(port, "acme", service, IDP.access(OAuthFixture.ISSUER, ext, resource, "mcp:access", null, "JWT", 120),
                "tools/list", Map.of()).statusCode()).isEqualTo(401);
        assertThat(rpc(port, "acme", service, IDP.access(OAuthFixture.ISSUER, ext, resource, "mcp:access", null, "at+jwt", -1),
                "tools/list", Map.of()).statusCode()).isEqualTo(401);
        assertThat(rpc(port, "acme", service, IDP.access("https://other.example.test", ext, resource, "mcp:access", null, "at+jwt", 120),
                "tools/list", Map.of()).statusCode()).isEqualTo(401);
        data(author, "PUT", "/subjects/" + agent.slug() + "/status", Map.of("enabled", false, "reason", "Operator suspension"), 200);
        assertThat(rpc(port, "acme", service, key, "tools/list", Map.of()).statusCode()).isEqualTo(401);
        assertThat(rpc(port, "acme", service, agent.secret(), "tools/list", Map.of()).statusCode()).isEqualTo(401);
        data(author, "PUT", "/subjects/" + agent.slug() + "/status", Map.of("enabled", true, "reason", "Operator restoration"), 200);
        request(port, author, "PUT", API + identityPath,
                Map.of("issuer", OAuthFixture.ISSUER, "externalSubject", ext, "bind", false), 204);
        assertThat(rpc(port, "acme", service, key, "tools/list", Map.of()).statusCode()).isEqualTo(401);

        String externalAuthor = slug("operator");
        identities.bind("acme", "author", OAuthFixture.ISSUER, externalAuthor);
        String management = IDP.access(OAuthFixture.ISSUER, externalAuthor, OAuthFixture.ORIGIN + API, "emp:admin", null, "at+jwt", 120);
        assertThat(data(management, "GET", "/session", null, 200).path("role").asText()).isEqualTo("AUTHOR");
        request(port, key, "GET", API + "/session", null, 401);
    }

    @Test
    void dpopRejectsReplayAcrossInstancesAndCannotDowngradeToBearer() throws Exception {
        String service = slug("dpop");
        setupDraft(author, service, "guide", sampleCapabilities(false));
        publish(author, reviewer, service, "1.0.0", 1, 0);
        Agent agent = agent(author);
        grant(author, service, agent, List.of(scope("TOOL", TOOL, ASSET)));
        String ext = slug("proof-agent");
        identities.bind("acme", agent.slug(), OAuthFixture.DPOP_ISSUER, ext);
        var proofKey = IDP.proofKey();
        String path = endpoint("acme", service);
        String resource = OAuthFixture.ORIGIN + path;
        String token = IDP.access(OAuthFixture.DPOP_ISSUER, ext, resource, "mcp:access", proofKey, "at+jwt", 120);
        String proof = IDP.proof(proofKey, token, "POST", resource);
        assertThat(rpc(port, "acme", service, token, "tools/list", Map.of()).statusCode()).isEqualTo(401);
        assertThat(dpop(port, path, token, IDP.proof(proofKey, token, "GET", resource)).statusCode()).isEqualTo(401);
        assertThat(dpop(port, path, token, IDP.proof(proofKey, token, "POST", resource + "/different")).statusCode()).isEqualTo(401);
        assertThat(dpop(port, path, token, IDP.proof(proofKey, "test-token", "POST", resource)).statusCode()).isEqualTo(401);
        assertThat(dpop(port, path, token, IDP.proof(IDP.proofKey(), token, "POST", resource)).statusCode()).isEqualTo(401);
        assertThat(dpop(port, path, token, proof).statusCode()).isEqualTo(200);
        try (var second = new SpringApplicationBuilder(PublisherApplication.class).run("--server.port=0",
                "--EMP_PUBLIC_ORIGIN=" + OAuthFixture.ORIGIN, "--EMP_OAUTH_CONFIG_FILE=" + IDP.configPath)) {
            int listener = ((ServletWebServerApplicationContext) second).getWebServer().getPort();
            var replay = dpop(listener, path, token, proof);
            assertThat(replay.statusCode()).isEqualTo(401);
            assertThat(json(replay).path("code").asText()).isEqualTo("INVALID_DPOP_PROOF");
            assertThat(dpop(listener, path, token, IDP.proof(proofKey, token, "POST", resource)).statusCode()).isEqualTo(200);
        }
    }

    @Test
    void approvedWriteIsIndependentlyReviewedAndSentAtMostOnce() throws Exception {
        String service = slug("write");
        setupDraft(author, service, "guide", List.of(writeTool()));
        publish(author, reviewer, service, "1.0.0", 1, 0);
        Agent agent = agent(author);
        grant(author, service, agent, List.of(scope("TOOL", WRITE_TOOL, ASSET)));
        String check = MANAGE + service + "/grants/" + agent.slug() + "/check?asset=" + ASSET;
        int visits = demo.requestCount();
        assertThat(accessVerdict(data(reviewer, "GET", check, null, 200), WRITE_TOOL, "invocation"))
                .isEqualTo("WRITE_SUBMISSION_NOT_GRANTED");
        Map<String, Object> arguments = writeArgs();
        int calls = demo.writeCount();
        assertThat(call(port, "acme", service, agent.secret(), WRITE_TOOL, arguments).toString()).contains("CAPABILITY_UNAVAILABLE");
        assertThat(writeRows(service).path("items")).isEmpty();
        grant(author, service, agent, List.of(writeScope()));
        assertThat(accessVerdict(data(reviewer, "GET", check, null, 200), WRITE_TOOL, "invocation"))
                .isEqualTo("WRITE_APPROVAL_REQUIRED");
        assertThat(writeRows(service).path("items")).isEmpty();
        assertThat(demo.requestCount()).isEqualTo(visits);
        var requested = call(port, "acme", service, agent.secret(), WRITE_TOOL, arguments);
        assertThat(requested.toString()).contains("WRITE_APPROVAL_REQUIRED");
        var row = writeRows(service).path("items").get(0);
        String id = row.path("id").asText();
        assertThat(requested.toString()).contains(id);
        assertThat(call(port, "acme", service, agent.secret(), WRITE_TOOL, arguments).toString()).contains(id);
        assertThat(writeRows(service).path("items")).hasSize(1);
        assertThat(demo.writeCount()).isEqualTo(calls);
        String path = MANAGE + service + "/write-requests/" + id;
        assertThat(data(author, "GET", path, null, 200).path("arguments").isNull()).isTrue();
        assertThat(data(reviewer, "GET", path, null, 200).path("arguments").path("note").asText()).isEqualTo("Schedule inspection");
        request(port, novaReviewer, "GET", API + path, null, 404);
        request(port, author, "POST", API + path + "/decision", reviewWrite(row), 403);
        request(port, reviewer, "POST", API + path + "/decision",
                Map.of("payloadHash", "other", "approve", true, "note", "Incorrect evidence"), 409);
        data(reviewer, "POST", path + "/decision", reviewWrite(row), 200);
        try (var threads = Executors.newFixedThreadPool(2)) {
            var first = threads.submit(() -> call(port, "acme", service, agent.secret(), WRITE_TOOL, arguments));
            var second = threads.submit(() -> call(port, "acme", service, agent.secret(), WRITE_TOOL, arguments));
            var results = List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS));
            assertThat(results).anyMatch(result -> !result.path("isError").asBoolean());
            assertThat(demo.writeCount()).isEqualTo(calls + 1);
        }
        JsonNode completed = call(port, "acme", service, agent.secret(), WRITE_TOOL, arguments);
        assertThat(completed.path("structuredContent").path("maintenance_id").asText()).isEqualTo(id);
        assertThat(demo.writeCount()).isEqualTo(calls + 1);
        var changed = new java.util.HashMap<>(arguments);
        changed.put("note", "Different work");
        assertThat(call(port, "acme", service, agent.secret(), WRITE_TOOL, changed).toString()).contains("WRITE_KEY_CONFLICT");
        assertThat(data(auditor, "GET", "/audit?service=" + service, null, 200).toString())
                .contains("WRITE_EXECUTE", "SUCCEEDED").doesNotContain("Schedule inspection");
    }

    @Test
    void modernSubmitRegistersOnlyEvenWhenConcurrentRetriesFindAnApprovedWrite() throws Exception {
        String service = slug("submit-only");
        setupDraft(author, service, "guide", List.of(writeTool()));
        publish(author, reviewer, service, "1.0.0", 1, 0);
        Agent agent = agent(author);
        grant(author, service, agent, List.of(scope("TOOL", WRITE_TOOL, ASSET)));
        var arguments = writeArgs();
        int visits = demo.requestCount();
        int calls = demo.writeCount();
        assertThat(submitOnly(service, agent, arguments).path("code").asText())
                .isEqualTo("CAPABILITY_UNAVAILABLE");
        assertThat(writeRows(service).path("items")).isEmpty();

        grant(author, service, agent, List.of(writeScope()));
        var pending = submitOnly(service, agent, arguments);
        assertThat(pending.path("state").asText()).isEqualTo("PENDING");
        assertThat(submitOnly(service, agent, arguments)).isEqualTo(pending);
        var changed = new java.util.HashMap<>(arguments);
        changed.put("note", "Different work");
        assertThat(submitOnly(service, agent, changed).path("code").asText()).isEqualTo("WRITE_KEY_CONFLICT");
        var rows = writeRows(service).path("items");
        assertThat(rows).hasSize(1);
        var row = rows.get(0);
        String id = row.path("id").asText();
        assertThat(pending.path("id").asText()).isEqualTo(id);
        data(reviewer, "POST", MANAGE + service + "/write-requests/" + id + "/decision", reviewWrite(row), 200);

        try (var threads = Executors.newFixedThreadPool(2)) {
            var first = threads.submit(() -> submitOnly(service, agent, arguments));
            var second = threads.submit(() -> submitOnly(service, agent, arguments));
            for (var approved : List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS))) {
                assertThat(approved.path("state").asText()).isEqualTo("APPROVED");
                assertThat(approved.path("id").asText()).isEqualTo(id);
            }
        }
        assertThat(demo.requestCount()).isEqualTo(visits);
        assertThat(demo.writeCount()).isEqualTo(calls);
        var result = call(port, "acme", service, agent.secret(), WRITE_TOOL, arguments);
        assertThat(result.path("structuredContent").path("maintenance_id").asText()).isEqualTo(id);
        assertThat(submitOnly(service, agent, arguments).path("state").asText()).isEqualTo("SUCCEEDED");
        assertThat(demo.writeCount()).isEqualTo(calls + 1);
        assertThat(timelineEvents(service, agent, arguments.get("request_key").toString()))
                .containsExactly("SUBMITTED", "APPROVED", "EXECUTION_STARTED", "RECEIPT_RECORDED");
        assertThat(demo.writeCount()).isEqualTo(calls + 1);
    }

    private JsonNode submitOnly(String service, Agent agent, Map<String, Object> arguments) throws Exception {
        return modernWrite(service, agent, "io.enterprisemcp/writeRequests/submit",
                Map.of("name", WRITE_TOOL, "arguments", arguments));
    }

    private JsonNode withdraw(String service, Agent agent, String key, String asset) throws Exception {
        return modernWrite(service, agent, "io.enterprisemcp/writeRequests/withdraw",
                Map.of("name", WRITE_TOOL, "request_key", key, "asset_id", asset));
    }

    private JsonNode modernWrite(String service, Agent agent, String method, Map<String, Object> input) throws Exception {
        String version = "2026-07-28";
        var params = new java.util.HashMap<>(input);
        params.put("_meta", Map.of(
                "io.modelcontextprotocol/protocolVersion", version,
                "io.modelcontextprotocol/clientCapabilities", Map.of()));
        var response = send(port, agent.secret(), "POST", "/mcp/acme/" + service + "/modern",
                Map.of("jsonrpc", "2.0", "id", 1, "method", method, "params", params),
                Map.of("Accept", "application/json, text/event-stream", "MCP-Protocol-Version", version,
                        "Mcp-Method", method));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        var message = json(response);
        assertThat(message.has("result")).as(message.toString()).isTrue();
        return message.at("/result/structuredContent");
    }

    @Test
    void ownerWithdrawsWithoutAnyBusinessCallAndOnlyOneConcurrentActionWins() throws Exception {
        String service = slug("withdraw");
        setupDraft(author, service, "withdrawal guide", List.of(writeTool()));
        publish(author, reviewer, service, "1.0.0", 1, 0);
        Agent agent = agent(author);
        Agent other = agent(author);
        grant(author, service, agent, List.of(writeScope()));
        grant(author, service, other, List.of(writeScope()));
        int calls = demo.writeCount();

        var pending = writeArgs();
        var submitted = submitOnly(service, agent, pending);
        String pendingId = submitted.path("id").asText();
        String pendingKey = (String) pending.get("request_key");
        String pendingPath = MANAGE + service + "/write-requests/" + pendingId;
        var row = data(reviewer, "GET", pendingPath, null, 200).path("request");
        assertThat(withdraw(service, other, pendingKey, ASSET).path("code").asText()).isEqualTo("CAPABILITY_UNAVAILABLE");
        assertThat(withdraw(service, agent, pendingKey, "SERVER-OTHER").path("code").asText()).isEqualTo("CAPABILITY_UNAVAILABLE");
        var withdrawn = withdraw(service, agent, pendingKey, ASSET);
        assertThat(withdrawn.path("state").asText()).isEqualTo("WITHDRAWN");
        assertThat(withdrawn.path("id").asText()).isEqualTo(pendingId);
        assertThat(withdraw(service, agent, pendingKey, ASSET)).isEqualTo(withdrawn);
        assertThat(writeStatus(service, agent, pendingKey).path("state").asText()).isEqualTo("WITHDRAWN");
        assertThat(timelineEvents(service, agent, pendingKey)).containsExactly("SUBMITTED", "WITHDRAWN");
        assertThat(submitOnly(service, agent, pending)).isEqualTo(withdrawn);
        request(port, reviewer, "POST", API + pendingPath + "/decision", reviewWrite(row), 409);
        assertThat(call(port, "acme", service, agent.secret(), WRITE_TOOL, pending).toString()).contains("WRITE_WITHDRAWN");
        assertThat(demo.writeCount()).isEqualTo(calls);
        assertThat(data(auditor, "GET", "/audit?service=" + service, null, 200).toString())
                .contains("WRITE_WITHDRAW", "WITHDRAWN").doesNotContain("Schedule inspection");

        var approved = writeArgs();
        String key = (String) approved.get("request_key");
        String id = submitOnly(service, agent, approved).path("id").asText();
        String path = MANAGE + service + "/write-requests/" + id;
        var approvedRow = data(reviewer, "GET", path, null, 200).path("request");
        data(reviewer, "POST", path + "/decision", reviewWrite(approvedRow), 200);
        try (var threads = Executors.newFixedThreadPool(2)) {
            var withdrawal = threads.submit(() -> withdraw(service, agent, key, ASSET));
            var execution = threads.submit(() -> call(port, "acme", service, agent.secret(), WRITE_TOOL, approved));
            var withdrawalResult = withdrawal.get(10, TimeUnit.SECONDS);
            var executionResult = execution.get(10, TimeUnit.SECONDS);
            if (withdrawalResult.path("state").asText().equals("WITHDRAWN")) {
                assertThat(executionResult.toString()).contains("WRITE_WITHDRAWN");
                assertThat(demo.writeCount()).isEqualTo(calls);
            } else {
                assertThat(withdrawalResult.path("code").asText()).isEqualTo("WRITE_WITHDRAWAL_CONFLICT");
                assertThat(executionResult.path("structuredContent").path("maintenance_id").asText()).isEqualTo(id);
                assertThat(demo.writeCount()).isEqualTo(calls + 1);
                assertThat(withdraw(service, agent, key, ASSET).path("code").asText()).isEqualTo("WRITE_WITHDRAWAL_CONFLICT");
            }
        }
    }

    @Test
    void procurementWritesOnlyAfterIndependentApproval() throws Exception {
        var path = java.nio.file.Path.of("../docs/examples/procurement.capability.json");
        if (!java.nio.file.Files.exists(path)) {
            path = java.nio.file.Path.of("docs/examples/procurement.capability.json");
        }
        JsonNode tool = mapper.readTree(path.toFile());
        String name = tool.path("key").textValue();
        Map<String, Object> args = mapper.convertValue(tool.get("sampleArguments"),
                new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {});
        var service = slug("procurement");
        setupDraft(author, service, "procurement smoke", List.of(tool));
        publish(author, reviewer, service, "1.0.0", 1, 0);
        Agent employee = agent(author);
        grant(author, service, employee, List.of(Map.of("kind", "TOOL", "key", name,
                "discover", true, "use", true, "allowedAssets", List.of("CC-OPS"), "submitWrite", true)));
        int before = demo.procurementCount();
        JsonNode submitted = call(port, "acme", service, employee.secret(), name, args);
        assertThat(submitted.at("/structuredContent/code").textValue()).isEqualTo("WRITE_APPROVAL_REQUIRED");
        JsonNode pending = writeRows(service).at("/items/0");
        String id = pending.path("id").textValue();
        assertThat(submitted.at("/structuredContent/write_request_id").textValue()).isEqualTo(id);
        assertThat(demo.procurementCount()).isEqualTo(before);
        String decision = MANAGE + service + "/write-requests/" + id + "/decision";
        request(port, author, "POST", API + decision, reviewWrite(pending), 403);
        data(reviewer, "POST", decision, reviewWrite(pending), 200);
        JsonNode applied = call(port, "acme", service, employee.secret(), name, args);
        assertThat(applied.at("/structuredContent/requisition_id").textValue()).isEqualTo("PR-" + id);
        JsonNode observed = writeStatus(service, employee, args.get("request_key").toString());
        assertThat(observed.path("state").textValue()).isEqualTo("SUCCEEDED");
        assertThat(observed.path("receipt")).isEqualTo(applied.path("structuredContent"));
        assertThat(demo.procurementCount()).isEqualTo(before + 1);
        assertThat(call(port, "acme", service, employee.secret(), name, args)).isEqualTo(applied);
        assertThat(demo.procurementCount()).isEqualTo(before + 1);
    }

    @Test
    void suspendingOneConnectionInvalidatesOnlyItsOutstandingApprovals() throws Exception {
        String connections = "/business-connections";
        String testState = connections + "/erp-test/state";
        var registered = data(auditor, "GET", connections, null, 200);
        assertThat(registered).hasSize(3);
        assertThat(registered.toString()).contains("PRODUCTION", "TEST").doesNotContain("CREDENTIAL", "example.internal");
        assertThat(data(novaReviewer, "GET", connections, null, 200)).isEmpty();
        var testConnection = registered.valueStream().filter(item -> "erp-test".equals(item.path("key").asText()))
                .findFirst().orElseThrow();
        if (!testConnection.path("enabled").asBoolean()) {
            testConnection = data(reviewer, "PUT", testState,
                    Map.of("enabled", true, "expectedEpoch", testConnection.path("epoch").longValue()), 200);
        }
        long initialEpoch = testConnection.path("epoch").longValue();
        var pause = Map.of("enabled", false, "expectedEpoch", initialEpoch);
        data(author, "PUT", testState, pause, 403);
        data(novaReviewer, "PUT", testState, pause, 404);

        ObjectNode testTool = (ObjectNode) mapper.readTree(Path.of("..", "docs", "examples", "procurement.capability.json").toFile());
        testTool.put("key", "purchase_test").put("operation", "erp_test_purchase_requisition_create");
        ObjectNode prodTool = testTool.deepCopy().put("key", "purchase_production")
                .put("operation", "erp_production_purchase_requisition_create");
        String service = slug("erp-isolation");
        setupDraft(author, service, "ERP connection fixture", List.of(testTool, prodTool));
        publish(author, reviewer, service, "1.0.0", 1, 0);
        Agent agent = agent(author);
        grant(author, service, agent, List.of(
                Map.of("kind", "TOOL", "key", "purchase_test", "discover", true, "use", true,
                        "allowedAssets", List.of("CC-OPS"), "submitWrite", true),
                Map.of("kind", "TOOL", "key", "purchase_production", "discover", true, "use", true,
                        "allowedAssets", List.of("CC-OPS"), "submitWrite", true)));
        Map<String, Object> args = mapper.convertValue(testTool.path("sampleArguments"),
                new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {});
        String testKey = args.get("request_key").toString();
        assertThat(call(port, "acme", service, agent.secret(), "purchase_test", args).toString())
                .contains("WRITE_APPROVAL_REQUIRED");
        var pending = writeRows(service).at("/items/0");
        assertThat(pending.path("connectionKey").asText()).isEqualTo("erp-test");
        data(reviewer, "POST", MANAGE + service + "/write-requests/" + pending.path("id").asText() + "/decision",
                reviewWrite(pending), 200);
        args.put("request_key", UUID.randomUUID().toString());
        assertThat(call(port, "acme", service, agent.secret(), "purchase_test", args).toString())
                .contains("WRITE_APPROVAL_REQUIRED");
        var awaiting = writeRows(service).at("/items/0");
        String reviewQueue = "/write-queue?queue=REVIEW&service=" + service;
        assertThat(data(reviewer, "GET", reviewQueue, null, 200).path("items")).hasSize(1);

        assertThat(data(reviewer, "PUT", testState, pause, 200).path("enabled").booleanValue()).isFalse();
        data(reviewer, "PUT", testState, Map.of("enabled", true, "expectedEpoch", initialEpoch), 409);
        data(reviewer, "POST", MANAGE + service + "/write-requests/" + awaiting.path("id").asText() + "/decision",
                reviewWrite(awaiting), 409);
        assertThat(data(reviewer, "GET", reviewQueue, null, 200).path("items")).isEmpty();
        assertThat(rpcResult(port, "acme", service, agent.secret(), "tools/list", Map.of()).toString())
                .contains("purchase_production").doesNotContain("purchase_test");
        args.put("request_key", testKey);
        assertThat(call(port, "acme", service, agent.secret(), "purchase_test", args).toString())
                .contains("CAPABILITY_UNAVAILABLE");
        assertThat(writeStatus(service, agent, testKey).path("state").asText()).isEqualTo("STALE");
        args.put("request_key", UUID.randomUUID().toString());
        assertThat(call(port, "acme", service, agent.secret(), "purchase_production", args).toString())
                .contains("WRITE_APPROVAL_REQUIRED");
        assertThat(writeRows(service).at("/items/0/connectionKey").asText()).isEqualTo("erp-production");

        data(reviewer, "PUT", testState, Map.of("enabled", true, "expectedEpoch", initialEpoch + 1), 200);
        assertThat(data(reviewer, "GET", reviewQueue, null, 200).path("items")).hasSize(1);
        args.put("request_key", testKey);
        assertThat(call(port, "acme", service, agent.secret(), "purchase_test", args).toString())
                .contains("WRITE_REQUEST_STALE");
        assertThat(writeStatus(service, agent, testKey).path("state").asText()).isEqualTo("STALE");
        assertThat(data(auditor, "GET", "/audit?target=erp-test", null, 200).toString())
                .contains("CONNECTION_SUSPEND", "CONNECTION_ENABLE").doesNotContain("erp-production");
        assertThat(data(auditor, "GET", "/audit?target=erp-production", null, 200).toString()).contains("MCP_CONNECTION");
    }

    @Test
    void employeeDelegationPinsTheWorkloadAndGrantThroughApprovalAndRevocation() throws Exception {
        String service = slug("employee-erp");
        ObjectNode capability = (ObjectNode) mapper.readTree(Path.of("..", "docs", "examples", "procurement.capability.json").toFile());
        capability.put("operation", "erp_employee_purchase_requisition_create");
        String tool = capability.path("key").textValue();
        setupDraft(author, service, "Employee approval", List.of(capability));
        publish(author, reviewer, service, "1.0.0", 1, 0);
        Agent alice = agent(author);
        Agent bob = agent(author);
        for (Agent employee : List.of(alice, bob)) {
            grant(author, service, employee, List.of(Map.of("kind", "TOOL", "key", tool, "discover", true,
                    "use", true, "submitWrite", true, "allowedAssets", List.of("CC-OPS", "CC-HR"))));
        }
        identities.bind("acme", alice.slug(), OAuthFixture.ISSUER, "employee-alice");
        identities.bind("acme", alice.slug(), OAuthFixture.ISSUER, "employee-alternate");
        identities.bind("acme", bob.slug(), OAuthFixture.ISSUER, "employee-bob");
        String root = "/business-connections/erp-employee-test/employee-accounts/";
        String expiry = Instant.now().plusSeconds(3600).toString();
        var form = Map.of("issuer", OAuthFixture.ISSUER, "clientId", "employee-alice", "account", "ERP_ALICE",
                "credentialRef", "EMP_UPSTREAM_DELEGATED_ERP_TEST_ALICE", "assets", List.of("CC-OPS"), "expiresAt", expiry);
        data(author, "PUT", root + alice.slug(), form, 403);
        data(novaReviewer, "PUT", root + alice.slug(), form, 404);
        JsonNode binding = data(reviewer, "PUT", root + alice.slug(), form, 200);
        assertThat(binding.toString()).doesNotContain("fixture-employee-alice", "credentialRef");
        var bobForm = new java.util.HashMap<String, Object>(form);
        bobForm.put("clientId", "employee-bob");
        data(reviewer, "PUT", root + bob.slug(), bobForm, 409);
        bobForm.put("account", "ERP_BOB");
        bobForm.put("credentialRef", "EMP_UPSTREAM_DELEGATED_ERP_TEST_BOB");
        data(reviewer, "PUT", root + bob.slug(), bobForm, 200);

        String aliceToken = employeeAccess("employee-alice", service, "legacy");
        String bobToken = employeeAccess("employee-bob", service, "legacy");
        assertThat(rpcResult(port, "acme", service, alice.secret(), "tools/list", Map.of()).path("tools")).isEmpty();
        assertThat(rpcResult(port, "acme", service, aliceToken, "tools/list", Map.of()).path("tools")).hasSize(1);
        Map<String, Object> args = mapper.convertValue(capability.path("sampleArguments"),
                new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {});
        String key = args.get("request_key").toString();
        String alternate = employeeAccess("employee-alternate", service, "legacy");
        assertThat(call(port, "acme", service, alternate, tool, args).toString()).contains("EMPLOYEE_DELEGATION_REQUIRED");
        args.put("asset_id", "CC-HR");
        assertThat(call(port, "acme", service, aliceToken, tool, args).toString()).contains("EMPLOYEE_DELEGATION_REQUIRED");
        args.put("asset_id", "CC-OPS");
        assertThat(call(port, "acme", service, aliceToken, tool, args).toString()).contains("WRITE_APPROVAL_REQUIRED");
        var pending = writeRows(service).at("/items/0");
        assertThat(pending.path("executionAccount").textValue()).isEqualTo("ERP_ALICE");
        data(reviewer, "POST", MANAGE + service + "/write-requests/" + pending.path("id").asText() + "/decision",
                reviewWrite(pending), 200);
        String grantId = binding.path("id").textValue();
        request(port, reviewer, "DELETE", API + root + alice.slug() + "?expectedId=" + grantId, null, 204);
        Agent aliceModern = new Agent(alice.slug(), alice.keyId(), employeeAccess("employee-alice", service, "modern"));
        Agent alternateModern = new Agent(alice.slug(), alice.keyId(), employeeAccess("employee-alternate", service, "modern"));
        assertThat(writeStatus(service, aliceModern, key).path("state").textValue()).isEqualTo("STALE");
        assertThat(writeStatusReply(service, alternateModern, key).path("error").isObject()).isTrue();
        var restored = data(reviewer, "PUT", root + alice.slug(), form, 200);
        assertThat(restored.path("id").textValue()).isNotEqualTo(grantId);
        assertThat(call(port, "acme", service, aliceToken, tool, args).toString()).contains("WRITE_REQUEST_STALE");
        assertThat(call(port, "acme", service, bobToken, tool, args).toString()).contains("WRITE_APPROVAL_REQUIRED");
        assertThat(writeRows(service).at("/items/0/executionAccount").textValue()).isEqualTo("ERP_BOB");
    }

    private String employeeAccess(String client, String service, String protocol) throws Exception {
        return IDP.accessForClient(OAuthFixture.ISSUER, client, OAuthFixture.ORIGIN + "/mcp/acme/" + service + "/" + protocol,
                "mcp:access", null, "at+jwt", 120, client);
    }

    @Test
    void uncertainWriteNeverRetriesAndPolicyChangesInvalidateApproval() throws Exception {
        String service = slug("uncertain");
        setupDraft(author, service, "guide", List.of(writeTool()));
        publish(author, reviewer, service, "1.0.0", 1, 0);
        Agent agent = agent(author);
        grant(author, service, agent, List.of(writeScope()));
        var arguments = writeArgs();
        assertThat(call(port, "acme", service, agent.secret(), WRITE_TOOL, arguments).toString()).contains("WRITE_APPROVAL_REQUIRED");
        var row = writeRows(service).path("items").get(0);
        String path = MANAGE + service + "/write-requests/" + row.path("id").asText();
        data(reviewer, "POST", path + "/decision", reviewWrite(row), 200);
        int calls = demo.writeCount();
        demo.loseNextWriteReply();
        assertThat(call(port, "acme", service, agent.secret(), WRITE_TOOL, arguments).toString()).contains("WRITE_OUTCOME_UNKNOWN");
        assertThat(call(port, "acme", service, agent.secret(), WRITE_TOOL, arguments).toString()).contains("WRITE_OUTCOME_UNKNOWN");
        assertThat(demo.writeCount()).isEqualTo(calls + 1);
        String queue = "/write-queue?queue=RECONCILE&service=" + service;
        assertThat(data(reviewer, "GET", queue, null, 200).at("/items/0/request/state").textValue()).isEqualTo("UNKNOWN");
        var resolved = data(reviewer, "POST", path + "/reconciliation", Map.of("outcome", "APPLIED",
                "evidence", "The fixture confirms the maintenance request exists"), 200);
        assertThat(resolved.path("state").asText()).isEqualTo("RECONCILED");
        assertThat(data(reviewer, "GET", queue, null, 200).path("items")).isEmpty();
        assertThat(call(port, "acme", service, agent.secret(), WRITE_TOOL, arguments).toString()).contains("WRITE_RECONCILED");
        var newer = writeArgs();
        assertThat(call(port, "acme", service, agent.secret(), WRITE_TOOL, newer).toString()).contains("WRITE_APPROVAL_REQUIRED");
        var pending = writeRows(service).path("items").get(0);
        grant(author, service, agent, List.of(writeScope()));
        request(port, reviewer, "POST", API + MANAGE + service + "/write-requests/" + pending.path("id").asText()
                + "/decision", reviewWrite(pending), 409);
        assertThat(writeStatus(service, agent, newer.get("request_key").toString()).path("state").textValue())
                .isEqualTo("STALE");
        assertThat(call(port, "acme", service, agent.secret(), WRITE_TOOL, newer).toString()).contains("WRITE_REQUEST_STALE");
        assertThat(demo.writeCount()).isEqualTo(calls + 1);
    }

    @Test
    void writeStatusReportsReconciliationWithoutReservingOrExecutingWrites() throws Exception {
        String service = slug("write-status");
        setupDraft(author, service, "guide", List.of(writeTool()));
        publish(author, reviewer, service, "1.0.0", 1, 0);
        Agent submitter = agent(author);
        Agent colleague = agent(author);
        grant(author, service, submitter, List.of(writeScope()));
        grant(author, service, colleague, List.of(writeScope()));
        var arguments = writeArgs();
        String key = arguments.get("request_key").toString();
        int before = demo.writeCount();
        assertThat(writeStatusReply(service, submitter, key).at("/error/code").intValue()).isEqualTo(-32002);
        assertThat(writeRows(service).path("items")).isEmpty();
        call(port, "acme", service, submitter.secret(), WRITE_TOOL, arguments);
        var request = writeRows(service).path("items").get(0);
        String path = MANAGE + service + "/write-requests/" + request.path("id").asText();
        assertThat(writeStatusReply(service, colleague, key).at("/error/code").intValue()).isEqualTo(-32002);
        assertThat(writeResourceReply(service, colleague, "timeline", key).at("/error/code").intValue()).isEqualTo(-32002);
        var pendingStatus = writeStatus(service, submitter, key);
        assertThat(pendingStatus.path("state").textValue()).isEqualTo("PENDING");
        assertThat(Instant.parse(pendingStatus.path("expires_at").textValue()))
                .isEqualTo(Instant.parse(request.path("expiresAt").textValue()));
        var approvalTtl = Duration.between(Instant.parse(request.path("createdAt").textValue()),
                Instant.parse(request.path("expiresAt").textValue()));
        assertThat(approvalTtl).isBetween(Duration.ofSeconds(1198), Duration.ofSeconds(1201));
        String reconcileMethod = "io.enterprisemcp/writeRequests/requestReconciliation";
        var input = Map.<String, Object>of("name", WRITE_TOOL, "request_key", key, "asset_id", ASSET);
        assertThat(modernWrite(service, submitter, reconcileMethod, input).path("code").asText())
                .isEqualTo("WRITE_RECONCILIATION_NOT_NEEDED");
        data(reviewer, "POST", path + "/decision", reviewWrite(request), 200);
        assertThat(writeStatus(service, submitter, key).path("state").textValue()).isEqualTo("APPROVED");
        assertThat(demo.writeCount()).isEqualTo(before);

        demo.loseNextWriteReply();
        call(port, "acme", service, submitter.secret(), WRITE_TOOL, arguments);
        assertThat(writeStatus(service, submitter, key).path("state").textValue()).isEqualTo("UNKNOWN");
        assertThat(modernWrite(service, colleague, reconcileMethod, input).path("code").asText())
                .isEqualTo("CAPABILITY_UNAVAILABLE");
        String requestedAt;
        try (var requests = Executors.newFixedThreadPool(2)) {
            var first = requests.submit(() -> modernWrite(service, submitter, reconcileMethod, input));
            var second = requests.submit(() -> modernWrite(service, submitter, reconcileMethod, input));
            var requested = first.get(10, TimeUnit.SECONDS);
            assertThat(second.get(10, TimeUnit.SECONDS)).isEqualTo(requested);
            assertThat(requested.path("state").asText()).isEqualTo("UNKNOWN");
            assertThat(requested.path("id")).isEqualTo(request.path("id"));
            requestedAt = requested.path("reconciliation_requested_at").asText();
            assertThat(Instant.parse(requestedAt)).isBeforeOrEqualTo(Instant.now());
        }
        var queued = data(reviewer, "GET", "/write-queue?queue=RECONCILE&service=" + service, null, 200);
        assertThat(Instant.parse(queued.at("/items/0/request/reconciliationRequestedAt").asText()))
                .isEqualTo(Instant.parse(requestedAt));
        var unmarked = submitOnly(service, submitter, writeArgs());
        String unmarkedId = unmarked.path("id").asText();
        jdbc.update("UPDATE emp_write_request SET state='UNKNOWN' WHERE id=?", unmarkedId);
        String page = "/write-queue?queue=RECONCILE&limit=1&service=" + service;
        String filteredPage = page + "&requestedOnly=true";
        assertThat(data(reviewer, "GET", page, null, 200).at("/items/0/request/id").asText()).isEqualTo(unmarkedId);
        var filtered = data(reviewer, "GET", filteredPage, null, 200);
        assertThat(filtered.at("/items/0/request/id")).isEqualTo(request.path("id"));
        assertThat(filtered.path("nextCursor").isNull()).isTrue();
        assertThat(data(novaReviewer, "GET", filteredPage, null, 200).path("items")).isEmpty();
        request(port, author, "GET", API + filteredPage, null, 403);
        String approvalId = request.path("id").asText();
        String exact = filteredPage + "&approvalId=" + approvalId;
        assertThat(data(reviewer, "GET", exact, null, 200).at("/items/0/request/id").asText()).isEqualTo(approvalId);
        assertThat(data(reviewer, "GET", filteredPage + "&approvalId=" + unmarkedId, null, 200).path("items")).isEmpty();
        assertThat(data(novaReviewer, "GET", exact, null, 200).path("items")).isEmpty();
        request(port, reviewer, "GET", API + page + "&approvalId=not-a-uuid", null, 422);
        request(port, reviewer, "GET", API + "/write-queue?queue=REVIEW&requestedOnly=true", null, 422);
        assertThat(demo.writeCount()).isEqualTo(before + 1);
        data(reviewer, "POST", path + "/reconciliation", Map.of("evidence", "No selected outcome"), 422);
        data(reviewer, "POST", path + "/reconciliation", Map.of("outcome", "APPLIED",
                "evidence", "Private operator evidence"), 200);
        data(reviewer, "POST", path + "/reconciliation", Map.of("outcome", "NOT_APPLIED",
                "evidence", "The record already has a conclusion"), 409);
        var status = writeStatus(service, submitter, key);
        assertThat(data(reviewer, "GET", filteredPage, null, 200).path("items")).isEmpty();
        String reference = "/write-requests/" + approvalId + "/reference";
        assertThat(data(reviewer, "GET", reference, null, 200))
                .isEqualTo(mapper.valueToTree(Map.of("service", service, "approvalId", approvalId)));
        request(port, novaReviewer, "GET", API + reference, null, 404);
        request(port, author, "GET", API + reference, null, 403);
        request(port, reviewer, "GET", API + "/write-requests/invalid/reference", null, 404);
        assertThat(status.path("state").textValue()).isEqualTo("RECONCILED");
        assertThat(status.path("tool").textValue()).isEqualTo(WRITE_TOOL);
        assertThat(status.path("reconciliation").textValue()).isEqualTo("APPLIED");
        assertThat(status.path("id").textValue()).isEqualTo(request.path("id").textValue());
        assertThat(status.toString()).doesNotContain("Private operator evidence", "reviewNote", "payloadHash");
        assertThat(status.path("receipt").isNull()).isTrue();
        assertThat(status.path("reconciliation_requested_at").asText()).isEqualTo(requestedAt);
        var repeated = modernWrite(service, submitter, reconcileMethod, input);
        assertThat(repeated.path("reconciliation_requested_at").asText()).isEqualTo(requestedAt);
        assertThat(repeated.path("state").asText()).isEqualTo("RECONCILED");
        assertThat(repeated.path("reconciliation").asText()).isEqualTo("APPLIED");
        assertThat(timelineEvents(service, submitter, key)).containsExactly(
                "SUBMITTED", "APPROVED", "EXECUTION_STARTED", "OUTCOME_UNKNOWN", "RECONCILIATION_REQUESTED", "RECONCILED_APPLIED");
        assertThat(demo.writeCount()).isEqualTo(before + 1);

        var narrower = new java.util.HashMap<>(writeScope());
        narrower.put("allowedAssets", List.of("SERVER-004"));
        grant(author, service, submitter, List.of(narrower));
        assertThat(writeStatusReply(service, submitter, key).at("/error/code").intValue()).isEqualTo(-32002);
        assertThat(writeResourceReply(service, submitter, "timeline", key).at("/error/code").intValue()).isEqualTo(-32002);
        assertThat(modernWrite(service, submitter, reconcileMethod, input).path("code").asText())
                .isEqualTo("CAPABILITY_UNAVAILABLE");
    }

    @Test
    void crossServiceWriteQueueFiltersByTenantAndEffectiveStateBeforePaging() throws Exception {
        String service = slug("review-queue");
        String other = slug("review-queue");
        Agent acme = agent(author);
        Agent nova = agent(novaAuthor);
        for (String slug : List.of(other, service)) {
            setupDraft(author, slug, "guide", List.of(writeTool()));
            publish(author, reviewer, slug, "1.0.0", 1, 0);
            grant(author, slug, acme, List.of(writeScope()));
        }
        setupDraft(novaAuthor, service, "guide", List.of(writeTool()));
        publish(novaAuthor, novaReviewer, service, "1.0.0", 1, 0);
        grant(novaAuthor, service, nova, List.of(writeScope()));

        JsonNode older = pendingWrite("acme", reviewer, other, acme);
        JsonNode newer = pendingWrite("acme", reviewer, service, acme);
        String expiredId = pendingWrite("acme", reviewer, service, acme).path("id").textValue();
        jdbc.update("UPDATE emp_write_request SET expires_at=? WHERE tenant='acme' AND id=?",
                database.timestamp(Instant.now().minusSeconds(1)), expiredId);
        JsonNode foreign = pendingWrite("nova", novaReviewer, service, nova);
        String review = "/write-queue?queue=REVIEW";
        String filtered = review + "&service=" + service;
        request(port, author, "GET", API + review, null, 403);
        request(port, auditor, "GET", API + review, null, 403);
        request(port, acme.secret(), "GET", API + review, null, 403);
        assertThat(json(request(port, reviewer, "GET", API + "/write-queue", null, 400)).path("code").textValue())
                .isEqualTo("INVALID_REQUEST");
        request(port, reviewer, "GET", API + "/write-queue?queue=invalid", null, 400);
        request(port, reviewer, "GET", API + review + "&limit=101", null, 422);
        request(port, reviewer, "GET", API + review + "&before=0", null, 422);
        request(port, reviewer, "GET", API + review + "&service=INVALID", null, 422);
        JsonNode first = data(reviewer, "GET", review + "&limit=1", null, 200);
        assertThat(first.path("items")).hasSize(1);
        assertThat(first.at("/items/0/service").textValue()).isEqualTo(service);
        assertThat(first.at("/items/0/request")).isEqualTo(newer);
        assertThat(first.toString()).doesNotContain("arguments", "Schedule inspection");
        String cursor = first.path("nextCursor").textValue();
        assertThat(cursor).isEqualTo(newer.path("cursor").textValue());
        JsonNode second = data(reviewer, "GET", review + "&limit=1&before=" + cursor, null, 200);
        assertThat(second.at("/items/0/service").textValue()).isEqualTo(other);
        assertThat(second.at("/items/0/request")).isEqualTo(older);
        JsonNode onlyService = data(reviewer, "GET", filtered + "&limit=1", null, 200);
        assertThat(onlyService.path("items")).isEqualTo(first.path("items"));
        assertThat(onlyService.path("nextCursor").isNull()).isTrue();
        assertThat(data(novaReviewer, "GET", filtered, null, 200).at("/items/0/request")).isEqualTo(foreign);

        String base = MANAGE + service + "/write-requests/";
        data(reviewer, "POST", base + newer.path("id").textValue() + "/decision",
                Map.of("approve", false, "payloadHash", newer.path("payloadHash").textValue(), "note", "Maintenance postponed"), 200);
        assertThat(data(reviewer, "GET", filtered, null, 200).path("items")).isEmpty();

        String stalledId = pendingWrite("acme", reviewer, service, acme).path("id").textValue();
        String runningId = pendingWrite("acme", reviewer, service, acme).path("id").textValue();
        jdbc.update("""
                UPDATE emp_write_request SET state='EXECUTING', started_at=?
                WHERE tenant='acme' AND id=?
                """, database.timestamp(Instant.now().minusSeconds(31)), stalledId);
        jdbc.update("""
                UPDATE emp_write_request SET state='EXECUTING', started_at=?
                WHERE tenant='acme' AND id=?
                """, database.timestamp(Instant.now()), runningId);
        String reconcile = "/write-queue?queue=RECONCILE&service=" + service;
        JsonNode uncertain = data(reviewer, "GET", reconcile + "&limit=1", null, 200);
        assertThat(uncertain.path("items")).hasSize(1);
        assertThat(uncertain.at("/items/0/request/id").textValue()).isEqualTo(stalledId);
        assertThat(uncertain.at("/items/0/request/state").textValue()).isEqualTo("UNKNOWN");
        assertThat(uncertain.path("nextCursor").isNull()).isTrue();
        data(reviewer, "POST", base + stalledId + "/reconciliation",
                Map.of("outcome", "NOT_APPLIED", "evidence", "Ticket search found no matching maintenance"), 200);
        assertThat(data(reviewer, "GET", reconcile, null, 200).path("items")).isEmpty();
    }

    private JsonNode pendingWrite(String tenant, String approver, String service, Agent agent) throws Exception {
        var response = call(port, tenant, service, agent.secret(), WRITE_TOOL, writeArgs());
        var row = data(approver, "GET", MANAGE + service + "/write-requests", null, 200).at("/items/0");
        assertThat(response.toString()).contains("WRITE_APPROVAL_REQUIRED", row.path("id").textValue());
        return row;
    }

    private HttpResponse<String> dpop(int listener, String path, String access, String proof) throws Exception {
        return send(listener, null, "POST", path, Map.of("jsonrpc", "2.0", "id", 1, "method", "tools/list", "params", Map.of()),
                Map.of("Authorization", "DPoP " + access, "DPoP", proof, "Accept", "application/json, text/event-stream"));
    }

    private Map<String, Object> writeArgs() {
        return Map.of("asset_id", ASSET, "request_key", UUID.randomUUID().toString(), "note", "Schedule inspection");
    }

    private Map<String, Object> writeScope() {
        return Map.of("kind", "TOOL", "key", WRITE_TOOL, "discover", true, "use", true, "allowedAssets", List.of(ASSET),
                "submitWrite", true);
    }

    private Map<String, Object> writeTool() {
        var fields = Map.of("asset_id", Map.of("type", "string"), "request_key", Map.of("type", "string"),
                "note", Map.of("type", "string", "maxLength", 256));
        var outputs = Map.of("asset_id", Map.of("type", "string"), "maintenance_id", Map.of("type", "string"),
                "status", Map.of("type", "string"));
        return Map.of("kind", "TOOL", "key", WRITE_TOOL, "title", "维护工单", "operation", DemoInventory.WRITE_OPERATION,
                "inputSchema", Map.of("type", "object", "properties", fields, "required", fields.keySet(), "additionalProperties", false),
                "outputSchema", Map.of("type", "object", "properties", outputs, "required", outputs.keySet(), "additionalProperties", false),
                "sampleArguments", writeArgs());
    }

    private JsonNode writeRows(String service) throws Exception {
        return data(reviewer, "GET", MANAGE + service + "/write-requests", null, 200);
    }

    private Map<String, Object> reviewWrite(JsonNode row) {
        return Map.of("payloadHash", row.path("payloadHash").asText(), "approve", true, "note", "Checked the targeted operation");
    }

    private McpSyncClient client(String tenant, String service, String key) {
        var transport = HttpClientStreamableHttpTransport.builder("http://127.0.0.1:" + port)
                .endpoint(endpoint(tenant, service))
                .supportedProtocolVersions(List.of(VERSION))
                .httpRequestCustomizer((builder, method, uri, body, context) -> builder.header("Authorization", "Bearer " + key))
                .build();
        return McpClient.sync(transport).requestTimeout(Duration.ofSeconds(10)).build();
    }

    private List<Map<String, Object>> sampleCapabilities(boolean all) {
        Map<String, Object> resource = Map.of("kind", "RESOURCE", "key", RESOURCE, "title", "巡检指南", "text", "fixture");
        if (!all) {
            return List.of(tool(TOOL), resource);
        }
        return List.of(tool(TOOL), resource, Map.of("kind", "TEMPLATE", "key", TEMPLATE, "title", "资产模板",
                "operation", DemoInventory.OPERATION, "outputSchema", OUTPUT, "sampleAsset", ASSET),
                Map.of("kind", "PROMPT", "key", PROMPT, "title", "巡检报告", "message", "请巡检${asset_group}",
                        "arguments", List.of(Map.of("name", "asset_group", "description", "组名", "required", true))));
    }

    private Map<String, Object> tool(String name) {
        return Map.of("kind", "TOOL", "key", name, "title", "磁盘查询", "operation", DemoInventory.OPERATION,
                "inputSchema", INPUT, "outputSchema", OUTPUT, "sampleArguments", Map.of("asset_id", ASSET));
    }

    private void setupDraft(String operator, String service, String text, List<?> capabilities) throws Exception {
        data(operator, "POST", "/services", Map.of("slug", service, "name", "巡检服务"), 201);
        save(operator, service, 0, text, capabilities, 200);
    }

    private void save(String operator, String service, int version, String text, List<?> capabilities, int status) throws Exception {
        var draft = capabilities.stream().map(capability -> {
            ObjectNode entry = mapper.valueToTree(capability);
            if ("RESOURCE".equals(entry.path("kind").asText())) {
                entry.put("text", text);
            }
            return entry;
        }).toList();
        request(port, operator, "PUT", API + MANAGE + service + "/draft", Map.of("expectedDraftVersion", version,
                "draft", Map.of("name", "资产巡检", "description", "虚拟资产", "instructions", "只读巡检", "capabilities", draft)), status);
    }

    private JsonNode publish(String writer, String approver, String service, String version, int draft, long epoch) throws Exception {
        JsonNode candidate = freeze(writer, service, version, draft, epoch);
        review(approver, service, candidate);
        data(writer, "POST", releasePath(service, candidate) + "/activate", activation(candidate, epoch), 200);
        return candidate;
    }

    private JsonNode freeze(String writer, String service, String version, int draft, long epoch) throws Exception {
        JsonNode report = data(writer, "POST", MANAGE + service + "/tests", Map.of("expectedDraftVersion", draft), 201);
        assertThat(report.path("passed").asBoolean()).isTrue();
        return data(writer, "POST", MANAGE + service + "/releases", freezeForm(version, draft, epoch, report), 201);
    }

    private Map<String, Object> freezeForm(String version, int draft, long epoch, JsonNode report) {
        return Map.of("version", version, "expectedDraftVersion", draft, "expectedEpoch", epoch,
                "reportId", report.path("id").asText(), "summary", "Publish the verified read-only fixture");
    }

    private void review(String approver, String service, JsonNode release) throws Exception {
        data(approver, "POST", releasePath(service, release) + "/review", reviewForm(release), 200);
    }

    private Map<String, Object> reviewForm(JsonNode release) {
        return Map.of("manifestHash", release.path("manifestHash").asText(), "approve", true, "note", "Fixture evidence verified");
    }

    private Map<String, Object> activation(JsonNode release, long epoch) {
        return Map.of("manifestHash", release.path("manifestHash").asText(), "expectedEpoch", epoch);
    }

    private String releasePath(String service, JsonNode release) {
        return MANAGE + service + "/releases/" + release.path("id").asText();
    }

    private record Agent(String slug, String keyId, String secret) {}

    private Agent agent(String operator) throws Exception {
        String slug = slug("agent");
        data(operator, "POST", "/subjects", Map.of("slug", slug, "name", "Fixture agent"), 201);
        JsonNode key = data(operator, "POST", "/subjects/" + slug + "/api-keys", Map.of("days", 1), 201);
        return new Agent(slug, key.path("id").asText(), key.path("secret").asText());
    }

    private Map<String, Object> scope(String kind, String key, String... assets) {
        return Map.of("kind", kind, "key", key, "discover", true, "use", true, "allowedAssets", List.of(assets));
    }

    private void grant(String operator, String service, Agent agent, List<?> scopes) throws Exception {
        String path = MANAGE + service + "/grants/" + agent.slug();
        long epoch = data(operator, "GET", path, null, 200).path("policyEpoch").longValue();
        data(operator, "PUT", path, Map.of("expectedPolicyEpoch", epoch, "connect", true, "capabilities", scopes), 200);
    }

    private String resource(int listener, String tenant, String service, String key) throws Exception {
        return rpcResult(listener, tenant, service, key, "resources/read", Map.of("uri", RESOURCE))
                .path("contents").get(0).path("text").asText();
    }

    private JsonNode writeStatus(String service, Agent agent, String key) throws Exception {
        var message = writeStatusReply(service, agent, key);
        assertThat(message.has("result")).isTrue();
        return mapper.readTree(message.at("/result/contents/0/text").textValue());
    }

    private JsonNode writeStatusReply(String service, Agent agent, String key) throws Exception {
        return writeResourceReply(service, agent, "status", key);
    }

    private List<String> timelineEvents(String service, Agent agent, String key) throws Exception {
        var message = writeResourceReply(service, agent, "timeline", key);
        var timeline = mapper.readTree(message.at("/result/contents/0/text").textValue());
        assertThat(timeline.properties()).extracting(Map.Entry::getKey).containsExactlyInAnyOrder("id", "tool", "asset", "events");
        var events = new java.util.ArrayList<String>();
        for (var event : timeline.path("events")) {
            assertThat(event.properties()).extracting(Map.Entry::getKey).containsExactlyInAnyOrder("event", "at");
            assertThat(Instant.parse(event.path("at").asText())).isBeforeOrEqualTo(Instant.now());
            events.add(event.path("event").asText());
        }
        return events;
    }

    private JsonNode writeResourceReply(String service, Agent agent, String resource, String key) throws Exception {
        String uri = "emp://write-requests/" + resource + "?key=" + key;
        String method = "resources/read";
        String version = "2026-07-28";
        var params = Map.of("uri", uri, "_meta", Map.of(
                "io.modelcontextprotocol/protocolVersion", version,
                "io.modelcontextprotocol/clientCapabilities", Map.of()));
        var reply = send(port, agent.secret(), "POST", "/mcp/acme/" + service + "/modern",
                Map.of("jsonrpc", "2.0", "id", 1, "method", method, "params", params),
                Map.of("Accept", "application/json, text/event-stream", "MCP-Protocol-Version", version,
                        "Mcp-Method", method, "Mcp-Name", uri));
        assertThat(reply.statusCode()).as(reply.body()).isEqualTo(200);
        assertThat(reply.headers().firstValue("Cache-Control")).contains("no-store");
        return json(reply);
    }

    private JsonNode call(int listener, String tenant, String service, String key, String tool, Map<String, ?> arguments) throws Exception {
        return rpcResult(listener, tenant, service, key, "tools/call", Map.of("name", tool, "arguments", arguments));
    }

    private JsonNode rpcResult(int listener, String tenant, String service, String key, String method, Map<String, ?> params) throws Exception {
        var response = rpc(listener, tenant, service, key, method, params);
        assertThat(response.statusCode()).as(method + ": " + response.body()).isEqualTo(200);
        JsonNode message = json(response);
        assertThat(message.has("result")).as(method + ": " + message).isTrue();
        return message.get("result");
    }

    private HttpResponse<String> rpc(int listener, String tenant, String service, String key, String method, Map<String, ?> params) throws Exception {
        return send(listener, key, "POST", endpoint(tenant, service), Map.of("jsonrpc", "2.0", "id", 1, "method", method, "params", params),
                Map.of("Accept", "application/json, text/event-stream", "MCP-Protocol-Version", VERSION));
    }

    private static String endpoint(String tenant, String service) {
        return "/mcp/" + tenant + "/" + service + "/legacy";
    }

    private JsonNode data(String key, String method, String url, Object body, int status) throws Exception {
        return json(request(port, key, method, API + url, body, status)).path("data");
    }

    private HttpResponse<String> request(int listener, String key, String method, String url, Object body, int status) throws Exception {
        var response = send(listener, key, method, url, body, Map.of());
        assertThat(response.statusCode()).as(method + " " + url + ", response code " + safeCode(response)).isEqualTo(status);
        return response;
    }

    private HttpResponse<String> send(int listener, String key, String method, String url, Object body,
                                      Map<String, String> headers) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + listener + url)).timeout(Duration.ofSeconds(10));
        if (key != null) {
            request.header("Authorization", "Bearer " + key);
        }
        headers.forEach(request::header);
        if (body != null) {
            request.header("Content-Type", "application/json");
        }
        return HTTP.send(request.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body))).build(), HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode json(HttpResponse<String> response) throws Exception {
        return mapper.readTree(response.body());
    }

    private String safeCode(HttpResponse<String> response) {
        try {
            return json(response).path("code").asText();
        } catch (Exception ignored) {
            return "";
        }
    }

    private static String slug(String prefix) {
        return prefix + "-" + UUID.randomUUID().toString().substring(0, 10);
    }

    private static String secret(TenantSeed[] tenants, String tenant, String subject) {
        return Arrays.stream(tenants).filter(seed -> seed.slug().equals(tenant)).findFirst().orElseThrow()
                .operators().stream().filter(seed -> seed.slug().equals(subject)).findFirst().orElseThrow().secret();
    }
}
