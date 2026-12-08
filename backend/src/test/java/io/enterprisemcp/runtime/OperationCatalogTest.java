package io.enterprisemcp.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.enterprisemcp.config.JsonSupport;
import io.enterprisemcp.domain.Problem;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;

class OperationCatalogTest {
    @Test
    void onlyHttpsOriginsWithoutRequestPartsAreAllowed() {
        assertThat(OperationCatalog.checkedOrigin("https://inventory.example.internal:443").getHost())
                .isEqualTo("inventory.example.internal");
        assertThatThrownBy(() -> OperationCatalog.checkedOrigin("http://inventory.example.internal"))
                .isInstanceOf(Problem.class);
        assertThatThrownBy(() -> OperationCatalog.checkedOrigin("https://inventory.example.internal/assets"))
                .isInstanceOf(Problem.class);
    }

    @Test
    void privateAddressesRequireAnExplicitGrantAndLoopbackRemainsUnavailable() {
        String host = "inventory.example.internal";
        assertThat(OperationCatalog.checkedAddress(host, "10.42.0.12", true).getHostAddress())
                .isEqualTo("10.42.0.12");
        assertThatThrownBy(() -> OperationCatalog.checkedAddress(host, "10.42.0.12", false))
                .isInstanceOf(Problem.class);
        assertThatThrownBy(() -> OperationCatalog.checkedAddress(host, "127.0.0.1", true))
                .isInstanceOf(Problem.class);
        assertThatThrownBy(() -> OperationCatalog.checkedAddress(host, "169.254.1.1", true))
                .isInstanceOf(Problem.class);
    }

    @Test
    void queryAssetBindingRejectsCompetingMappingsAndRequiresAFixedPath(@TempDir Path temporary) throws Exception {
        var mapper = new ObjectMapper();
        var json = new JsonSupport(mapper);
        var demo = new DemoInventory(mapper, false);
        var env = new MockEnvironment().withProperty("EMP_UPSTREAM_INVENTORY_ASSERTION",
                Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]));
        var file = temporary.resolve("connectors.json");
        var definitions = mapper.readTree(Path.of("..", "docs", "examples", "inventory-query.connectors.json").toFile());
        var definition = (ObjectNode) definitions.get(0);
        Files.writeString(file, definitions.toString());
        var catalog = new OperationCatalog(mapper, json, demo, env, file.toString(), false);
        assertThat(catalog.find("acme", DemoInventory.LOOKUP_OPERATION).definition().assetQuery()).isEqualTo("assetId");

        definition.putObject("query").put("AssetId", "other_asset");
        Files.writeString(file, definitions.toString());
        assertThatThrownBy(() -> new OperationCatalog(mapper, json, demo, env, file.toString(), false))
                .isInstanceOf(Problem.class).hasMessageContaining("unique query name");

        definition.putObject("query");
        definition.put("path", "/inventory/{asset}");
        Files.writeString(file, definitions.toString());
        assertThatThrownBy(() -> new OperationCatalog(mapper, json, demo, env, file.toString(), false))
                .isInstanceOf(Problem.class).hasMessageContaining("Invalid operation path");
    }

    @Test
    void productionExamplesBindApprovedWritesAndPreserveUpstreamFieldCase(@TempDir Path temporary) throws Exception {
        var mapper = new ObjectMapper();
        var json = new JsonSupport(mapper);
        var demo = new DemoInventory(mapper, false);
        var env = new MockEnvironment();
        var entries = mapper.createArrayNode();
        for (String name : new String[]{"procurement.connectors.json", "oa-wms.connectors.json"}) {
            entries.addAll((ArrayNode) mapper.readTree(Path.of("..", "docs", "examples", name).toFile()));
        }
        for (var entry : entries) {
            env.setProperty(entry.get("assertionKeyEnv").textValue(),
                    Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]));
            env.setProperty(entry.get("credentialEnv").textValue(), "catalog-fixture-token");
        }
        var file = temporary.resolve("connectors.json");
        Files.writeString(file, entries.toString());
        var catalog = new OperationCatalog(mapper, json, demo, env, file.toString(), true);
        assertThat(catalog.find("acme", "erp_purchase_requisition_create").definition().body())
                .containsEntry("amountMinor", "amount_minor");
        assertThat(catalog.find("acme", "oa_task_close").definition().writes()).isTrue();
        assertThat(catalog.find("acme", "wms_stock_read").definition().assetQuery()).isEqualTo("warehouse");
        ((ObjectNode) entries.get(0).get("body")).put("unexpected/path", "reason");
        Files.writeString(file, entries.toString());
        assertThatThrownBy(() -> new OperationCatalog(mapper, json, demo, env, file.toString(), true))
                .isInstanceOf(Problem.class).hasMessageContaining("closed JSON body mapping");
    }
}
