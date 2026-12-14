package io.enterprisemcp.runtime;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.enterprisemcp.config.JsonSupport;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.stream.StreamSupport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;

class ConnectorCatalogCheckTest {
    private static final String KEY = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
    private static final String CREDENTIAL = "fixture-bearer-value";
    private final ObjectMapper mapper = new ObjectMapper();
    @TempDir Path temporary;

    @Test
    void checksMountedSecretsAndMatchesTheRuntimeFingerprint() throws Exception {
        Path file = write("connectors.json", sample());
        Path secrets = Files.createDirectory(temporary.resolve("secrets"));
        Files.writeString(secrets.resolve("EMP_UPSTREAM_INVENTORY_ASSERTION"), KEY + "\n");
        Files.writeString(secrets.resolve("EMP_UPSTREAM_INVENTORY_READ_ASSERTION"), KEY);
        Files.writeString(secrets.resolve("EMP_UPSTREAM_INVENTORY_TOKEN"), "invalid bearer");
        var env = new MockEnvironment().withProperty("EMP_CONNECTORS_FILE", file.toString())
                .withProperty("EMP_UPSTREAM_INVENTORY_TOKEN", CREDENTIAL);

        JsonNode report = run(0, env, "--secrets-dir=" + secrets);
        var runtime = new OperationCatalog(mapper, new JsonSupport(mapper), new DemoInventory(mapper, false),
                env, file.toString(), false);
        assertThat(report.path("ok").asBoolean()).isTrue();
        assertThat(report.path("operations")).hasSize(2);
        for (JsonNode entry : report.path("operations")) {
            assertThat(entry.path("state").asText()).isEqualTo("CHECKED");
            assertThat(entry.path("fingerprint").asText())
                    .isEqualTo(runtime.find("acme", entry.path("key").asText()).fingerprint());
        }
        assertThat(report.toString()).doesNotContain(KEY, CREDENTIAL);
    }

    @Test
    void reportsSeveralBadEntriesWithoutPrintingTheirValues() throws Exception {
        ArrayNode definitions = sample();
        var unknown = (ObjectNode) definitions.get(0);
        unknown.put("unexpected", "raw-value-to-keep-out-of-the-report");
        var path = (ObjectNode) definitions.get(1);
        path.put("path", "/invalid/{asset}");
        var missing = ((ObjectNode) sample().get(0)).deepCopy();
        missing.put("assertionKeyEnv", "EMP_UPSTREAM_MISSING_KEY");
        definitions.add(missing).add(missing.deepCopy());
        Path file = write("invalid.json", definitions);

        JsonNode report = run(1, bindings(), "--catalog=" + file);
        assertThat(report.path("ok").asBoolean()).isFalse();
        assertThat(report.path("issues")).hasSize(4);
        assertThat(report.path("issues").get(0).path("code").asText()).isEqualTo("INVALID_OPERATION");
        assertThat(report.path("issues").get(1).path("message").asText()).contains("Invalid operation path");
        assertThat(report.path("issues").get(2).path("message").asText()).contains("EMP_UPSTREAM_MISSING_KEY");
        assertThat(report.path("issues").get(3).path("code").asText()).isEqualTo("DUPLICATE_OPERATION");
        assertThat(report.toString()).doesNotContain("raw-value-to-keep-out-of-the-report", CREDENTIAL);
    }

    @Test
    void comparesNormalizedDefinitionsWithoutResolvingHistoricalSecrets() throws Exception {
        ArrayNode candidate = sample();
        ArrayNode baseline = candidate.deepCopy();
        ((ObjectNode) candidate.get(0)).put("timeoutMs", 2200).putArray("tenants").add("acme").add("nova");
        ((ObjectNode) candidate.get(1)).putArray("tenants").add("acme").add("nova");
        ((ObjectNode) baseline.get(1)).putArray("tenants").add("nova").add("acme");
        var added = ((ObjectNode) candidate.get(1)).deepCopy();
        candidate.add(added.put("key", "inventory_added"));
        var removed = ((ObjectNode) baseline.get(1)).deepCopy();
        baseline.add(removed.put("key", "inventory_removed").put("assertionKeyEnv", "EMP_UPSTREAM_HISTORICAL_KEY"));

        JsonNode report = run(0, bindings(), "--catalog=" + write("candidate.json", candidate),
                "--baseline=" + write("baseline.json", baseline));
        var changes = StreamSupport.stream(report.path("changes").spliterator(), false)
                .map(change -> change.path("key").asText() + " " + change.path("change").asText()).toList();
        assertThat(changes).containsExactly("inventory_added ADDED", "inventory_disk_read CHANGED", "inventory_removed REMOVED");
        assertThat(report.path("changes").get(1).path("currentTenants")).hasSize(2);
    }

    @Test
    void reportsWritesDisabledByTheDeploymentFlag() throws Exception {
        ArrayNode definitions = sample();
        ((ObjectNode) definitions.get(0)).put("mode", "APPROVED_WRITE")
                .put("assertionKeyEnv", "EMP_UPSTREAM_WRITE_KEY").putObject("body").put("note", "note");
        Path file = write("writes.json", definitions);
        JsonNode report = run(0, bindings(), "--catalog=" + file, "--baseline=" + file, "--baseline-writes=true");
        assertThat(report.path("operations").get(0).path("state").asText()).isEqualTo("DISABLED_WRITE");
        assertThat(report.path("changes").get(0).path("change").asText()).isEqualTo("REMOVED");
        assertThat(run(1, bindings(), "--catalog=" + file, "--writes=true").path("issues").get(0)
                .path("message").asText()).contains("EMP_UPSTREAM_WRITE_KEY");
    }

    @Test
    void bindsConnectionsAndPreviewsOnlyTheAffectedEnvironment() throws Exception {
        var path = Path.of("..", "docs", "examples", "erp-environments.connectors.json");
        var document = (ObjectNode) mapper.readTree(path.toFile());
        var env = bindings();
        for (JsonNode connection : document.path("connections")) {
            env.setProperty(connection.path("assertionKeyEnv").textValue(), KEY);
            env.setProperty(connection.path("credentialEnv").textValue(), CREDENTIAL);
        }
        ((ArrayNode) document.path("operations")).add(sample().get(0));
        Path baseline = write("baseline.json", document);
        ((ObjectNode) document.at("/connections/0")).put("pinnedIpv4", "10.42.0.43");
        Path candidate = write("candidate.json", document);
        JsonNode report = run(0, env, "--catalog=" + candidate, "--baseline=" + baseline, "--writes=true");
        assertThat(report.path("changes")).hasSize(1);
        assertThat(report.at("/changes/0/key").textValue()).isEqualTo("erp_test_purchase_requisition_create");
        var runtime = new OperationCatalog(mapper, new JsonSupport(mapper), new DemoInventory(mapper, false),
                env, candidate.toString(), true);
        for (JsonNode operation : report.path("operations")) {
            var registered = runtime.find("acme", operation.path("key").textValue());
            assertThat(registered.fingerprint()).isEqualTo(operation.path("fingerprint").textValue());
        }
        assertThat(runtime.find("acme", "erp_test_purchase_requisition_create").connectionKey()).isEqualTo("erp-test");
        assertThat(runtime.find("acme", "erp_production_purchase_requisition_create").origin().getHost())
                .isEqualTo("erp-production.example.internal");
        assertThat(report.toString()).doesNotContain(CREDENTIAL, KEY);

        ((ObjectNode) document.at("/operations/0")).put("origin", "https://erp-production.example.internal");
        JsonNode override = run(1, env, "--catalog=" + write("override.json", document), "--writes=true");
        assertThat(override.at("/issues/0/message").textValue()).contains("cannot override connection fields");

        ((ObjectNode) document.at("/connections/0")).put("tenant", "nova");
        JsonNode crossTenant = run(1, env, "--catalog=" + write("cross-tenant.json", document), "--writes=true");
        assertThat(crossTenant.at("/issues/0/message").textValue()).contains("same tenant");

        ((ObjectNode) document.at("/connections/0")).put("tenant", "acme").put("credentialEnv",
                document.at("/connections/1/credentialEnv").textValue());
        JsonNode reused = run(1, env, "--catalog=" + write("reused.json", document), "--writes=true");
        assertThat(reused.at("/issues/0/message").textValue()).contains("dedicated secret references");
    }

    @Test
    void loadsThePublishedCustomOaCatalogInBothWriteModes() throws Exception {
        var catalog = Path.of("..", "docs", "examples", "oa-work-orders.connectors.json");
        var env = new MockEnvironment().withProperty("EMP_UPSTREAM_OA_WORK_ORDERS_ASSERTION", KEY);

        JsonNode readOnly = run(0, env, "--catalog=" + catalog, "--writes=false");
        assertThat(readOnly.at("/operations/0/key").textValue()).isEqualTo("oa_work_order_read");
        assertThat(readOnly.at("/operations/0/state").textValue()).isEqualTo("CHECKED");
        assertThat(readOnly.at("/operations/1/key").textValue()).isEqualTo("oa_work_order_process");
        assertThat(readOnly.at("/operations/1/state").textValue()).isEqualTo("DISABLED_WRITE");

        JsonNode withWrites = run(0, env, "--catalog=" + catalog, "--writes=true");
        assertThat(withWrites.at("/operations/1/state").textValue()).isEqualTo("CHECKED");
        assertThat(withWrites.path("issues")).isEmpty();
    }

    @Test
    void validatesGitLabTestDeliveryContractsAndFixtures() throws Exception {
        var examples = Path.of("..", "docs", "examples");
        var catalog = examples.resolve("gitlab-delivery.connectors.json");
        var env = new MockEnvironment().withProperty("EMP_UPSTREAM_GITLAB_DELIVERY_ASSERTION", KEY)
                .withProperty("EMP_UPSTREAM_GITLAB_DELIVERY_TOKEN", CREDENTIAL);
        assertThat(run(0, env, "--catalog=" + catalog, "--writes=true").path("issues")).isEmpty();
        var json = new JsonSupport(mapper);
        var runtime = new OperationCatalog(mapper, json, new DemoInventory(mapper, false),
                env, catalog.toString(), true);
        var executor = new RestExecutor(mapper, json);
        for (String action : new String[]{"source", "commit", "pipeline", "status"}) {
            var capability = mapper.readTree(examples.resolve("gitlab-delivery-" + action + ".capability.json").toFile());
            var operation = runtime.find("acme", capability.path("operation").asText());
            var input = capability.path("inputSchema");
            var output = capability.path("outputSchema");
            Contracts.check(input, "Test delivery input");
            Contracts.checkOutput(output, "Test delivery output");
            assertThat(Contracts.conforms(input, capability.path("sampleArguments"))).isTrue();
            assertThat(executor.project(operation, operation.definition().fixture(), output, "101").path("asset_id").asText())
                    .isEqualTo("101");
            assertThat(operation.definition().writes()).isEqualTo(action.equals("commit") || action.equals("pipeline"));
        }
    }

    @Test
    void rejectsDuplicateJsonPropertiesAndInvalidOptionsSafely() throws Exception {
        Path file = temporary.resolve("duplicate.json");
        Files.writeString(file, "[{\"key\":\"read_one\",\"key\":\"read_two\"}]");
        assertThat(run(1, bindings(), "--catalog=" + file).path("issues").get(0).path("code").asText())
                .isEqualTo("INVALID_JSON");
        assertThat(run(1, bindings(), "--baseline-writes=true").path("issues").get(0).path("code").asText())
                .isEqualTo("INVALID_OPTIONS");
        assertThat(run(1, bindings(), "--catalog= ").path("issues").get(0).path("code").asText())
                .isEqualTo("INVALID_OPTIONS");
    }

    private ArrayNode sample() throws Exception {
        return (ArrayNode) mapper.readTree(Path.of("..", "docs", "examples", "inventory-adapter.connectors.json").toFile());
    }

    private Path write(String name, JsonNode content) throws Exception {
        return Files.writeString(temporary.resolve(name), content.toString());
    }

    private static MockEnvironment bindings() {
        return new MockEnvironment().withProperty("EMP_UPSTREAM_INVENTORY_ASSERTION", KEY)
                .withProperty("EMP_UPSTREAM_INVENTORY_READ_ASSERTION", KEY)
                .withProperty("EMP_UPSTREAM_INVENTORY_TOKEN", CREDENTIAL);
    }

    private JsonNode run(int status, MockEnvironment env, String... args) throws Exception {
        var bytes = new ByteArrayOutputStream();
        int result = ConnectorCatalogCheck.run(args, env, new PrintStream(bytes, true, StandardCharsets.UTF_8));
        String raw = bytes.toString(StandardCharsets.UTF_8);
        assertThat(result).withFailMessage(raw).isEqualTo(status);
        return mapper.readTree(raw);
    }
}
