package io.enterprisemcp.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.enterprisemcp.domain.Models.Draft;
import io.enterprisemcp.domain.Models.Manifest;
import io.enterprisemcp.domain.Models.Prompt;
import io.enterprisemcp.domain.Models.PromptArgument;
import io.enterprisemcp.domain.Models.Tool;
import io.enterprisemcp.domain.Problem;
import io.enterprisemcp.domain.ReleaseImpact.Finding;
import io.enterprisemcp.domain.ReleaseImpact.Reason;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ContractsTest {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void allowedDefaultsAreNormalizedWithoutMutatingTheClientInput() throws Exception {
        var contract = mapper.readTree("""
                {"type":"object","properties":{"include_tmpfs":{"type":"boolean","default":false}},
                 "required":["include_tmpfs"],"additionalProperties":false}
                """);
        Contracts.check(contract, "inputSchema");
        var original = mapper.createObjectNode();
        assertThat(Contracts.normalize(contract, original).path("include_tmpfs").booleanValue()).isFalse();
        assertThat(original.isEmpty()).isTrue();
        assertThatThrownBy(() -> Contracts.normalize(contract, mapper.createObjectNode().put("include_tmpfs", "false")))
                .isInstanceOf(Problem.class);
    }

    @Test
    void promptParametersAreLiteralAndRequiredArgumentsAreEnforced() {
        var prompt = new Prompt("inspection_report", "Report", "", List.of(new PromptArgument("group_name", "", true)),
                "Inspect ${group_name}");
        assertThat(CapabilityContracts.render(prompt, Map.of("group_name", "${literal}")))
                .isEqualTo("Inspect ${literal}");
        assertThatThrownBy(() -> CapabilityContracts.render(prompt, Map.of())).isInstanceOf(Problem.class);
    }

    @Test
    void closedRowArraysAreBoundedAndOnlyAvailableToOutputContracts() throws Exception {
        var schema = mapper.readTree("""
                {"type":"object","properties":{"issues":{"type":"array","maxItems":1,
                  "items":{"type":"object","properties":{"key":{"type":"string"}},
                    "required":["key"],"additionalProperties":false}}},
                 "required":["issues"],"additionalProperties":false}
                """);
        Contracts.checkOutput(schema, "outputSchema");
        assertThatThrownBy(() -> Contracts.check(schema, "inputSchema")).isInstanceOf(Problem.class);
        assertThat(Contracts.conformsOutput(schema, mapper.readTree("{\"issues\":[{\"key\":\"PLAT-42\"}]}"))).isTrue();
        for (String value : List.of("{\"issues\":[{}]}", "{\"issues\":[{\"key\":\"PLAT-42\",\"private\":true}]}",
                "{\"issues\":[{\"key\":\"PLAT-42\"},{\"key\":\"PLAT-43\"}]}")) {
            assertThat(Contracts.conformsOutput(schema, mapper.readTree(value))).isFalse();
        }
        var extended = (ObjectNode) schema.deepCopy();
        ((ObjectNode) extended.at("/properties/issues")).put("maxItems", 11);
        assertThatThrownBy(() -> Contracts.checkOutput(extended, "outputSchema")).isInstanceOf(Problem.class);
        ((ObjectNode) extended.at("/properties/issues")).put("maxItems", 2);
        assertThat(Contracts.includesOutputValues(extended.at("/properties/issues"), schema.at("/properties/issues"))).isTrue();
        assertThat(Contracts.includesOutputValues(schema.at("/properties/issues"), extended.at("/properties/issues"))).isFalse();
    }

    @Test
    void releaseComparisonUsesScalarContainmentForEnumsTypesAndBounds() throws Exception {
        var limitedIntegers = mapper.readTree("{\"type\":\"integer\",\"minimum\":0,\"maximum\":100}");
        var numbers = mapper.readTree("{\"type\":\"number\"}");
        assertThat(Contracts.includesScalarValues(numbers, limitedIntegers)).isTrue();
        assertThat(Contracts.includesScalarValues(limitedIntegers, numbers)).isFalse();
        var countRange = mapper.readTree("{\"type\":\"integer\",\"enum\":[1,4,100]}");
        assertThat(Contracts.includesScalarValues(limitedIntegers, countRange)).isTrue();
        assertThat(Contracts.includesScalarValues(countRange, limitedIntegers)).isFalse();
        var flags = mapper.readTree("{\"type\":\"boolean\",\"enum\":[false,true]}");
        assertThat(Contracts.includesScalarValues(flags, mapper.readTree("{\"type\":\"boolean\"}"))).isTrue();
        var text = mapper.readTree("{\"type\":\"string\"}");
        var shorter = mapper.readTree("{\"type\":\"string\",\"maxLength\":64}");
        assertThat(Contracts.includesScalarValues(text, shorter)).isTrue();
        assertThat(Contracts.includesScalarValues(shorter, text)).isFalse();
    }

    @Test
    void releaseComparisonDetectsDefaultRemovalTighterOutputAndBindingChanges() throws Exception {
        var input = mapper.readTree("""
                {"type":"object","properties":{"asset_id":{"type":"string"},"region":{"type":"string","default":"east"}},
                 "required":["asset_id","region"],"additionalProperties":false}
                """);
        var output = mapper.readTree("""
                {"type":"object","properties":{"asset_id":{"type":"string"},"status":{"type":"string"}},
                 "required":["asset_id"],"additionalProperties":false}
                """);
        ObjectNode nextInput = input.deepCopy();
        ((ObjectNode) nextInput.at("/properties/region")).remove("default");
        ObjectNode nextOutput = output.deepCopy();
        nextOutput.putArray("required").add("asset_id").add("status");
        ((ObjectNode) nextOutput.at("/properties/status")).put("maxLength", 16);

        String operation = "inventory_read";
        var previous = new Tool(operation, "Inventory", "", operation, input, output, mapper.createObjectNode());
        var target = new Tool(operation, "Inventory", "", operation, nextInput, nextOutput, mapper.createObjectNode());
        var baseline = new Manifest(new Draft("Inventory", "", "", List.of(previous)), Map.of(operation, "old-definition"));
        var next = new Manifest(new Draft("Inventory", "", "", List.of(target)), Map.of(operation, "new-definition"));
        var change = ReleaseImpactAnalysis.compare(baseline, next, Map.of()).getFirst();
        assertThat(change.findings()).extracting(Finding::reason).containsExactlyInAnyOrder(
                Reason.INPUT_DEFAULT_CHANGED, Reason.INPUT_REQUIRED, Reason.OUTPUT_REQUIRED, Reason.OUTPUT_NARROWED, Reason.BINDING_CHANGED);
    }
}
