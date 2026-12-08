package io.enterprisemcp.runtime;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import io.enterprisemcp.config.JsonSupport;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;

class OpenApiDraftsTest {
    @Test
    void usesRegisteredQueryAliasAndReportsRequiredParameterWithoutMapping(@TempDir Path temporary) throws Exception {
        var mapper = new ObjectMapper();
        var json = new JsonSupport(mapper);
        Path configuration = temporary.resolve("operations.json");
        Files.writeString(configuration, """
                [{"key":"inventory_read","title":"Inventory","tenants":["acme"],
                  "origin":"https://inventory.example.invalid","pinnedIpv4":"10.42.0.12","allowPrivate":true,
                  "path":"/inventory/{asset}","query":{"extended":"include_details"},
                  "output":{"asset_id":"/assetId","label":"/label"},"assertionKeyEnv":"EMP_UPSTREAM_FIXTURE_KEY",
                  "timeoutMs":1000,"fixture":{"assetId":"SERVER-001","label":"A1"}}]
                """);
        var environment = new MockEnvironment().withProperty("EMP_UPSTREAM_FIXTURE_KEY",
                Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]));
        var catalog = new OperationCatalog(mapper, json, new DemoInventory(mapper, false), environment, configuration.toString(), false);
        var rest = new RestExecutor(mapper, json);
        try {
            var document = mapper.readTree("""
                    {"openapi":"3.0.3","paths":{"/inventory/{assetId}":{"get":{
                      "operationId":"inventory_read","parameters":[
                        {"name":"assetId","in":"path","required":true,"schema":{"type":"string"}},
                        {"name":"extended","in":"query","required":true,"example":true,"schema":{"type":"boolean"}}
                      ],"responses":{"200":{"content":{"application/json":{"schema":{
                        "type":"object","required":["assetId"],
                        "properties":{"assetId":{"type":"string"},"label":{"type":"string"}}
                      }}}}}}}}}
                    """);
            var importer = new OpenApiDrafts(catalog,
                    new CapabilityContracts(catalog, rest, json, org.mockito.Mockito.mock(BusinessConnections.class)), mapper, json);
            var entry = importer.preview("acme", document).getFirst();
            assertThat(entry.issue()).isNull();
            assertThat(entry.tool().sampleArguments().path("include_details").booleanValue()).isTrue();
            assertThat(entry.tool().inputSchema().path("properties").has("extended")).isFalse();
            assertThat(rest.target(catalog.find("acme", "inventory_read"), entry.tool().sampleArguments()).getRawQuery())
                    .isEqualTo("extended=true");
            assertThat(importer.preview("nova", document).getFirst().tool()).isNull();

            var parameters = (ArrayNode) document.at("/paths/~1inventory~1{assetId}/get/parameters");
            parameters.addObject().put("name", "unmapped").put("in", "query").put("required", true)
                    .putObject("schema").put("type", "string");
            var blocked = importer.preview("acme", document).getFirst();
            assertThat(blocked.tool()).isNull();
            assertThat(blocked.issue()).contains("no registered request mapping");
        } finally {
            rest.close();
        }
    }
}
