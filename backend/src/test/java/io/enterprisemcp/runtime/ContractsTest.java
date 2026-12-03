package io.enterprisemcp.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.enterprisemcp.domain.Models.Prompt;
import io.enterprisemcp.domain.Models.PromptArgument;
import io.enterprisemcp.domain.Problem;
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
}
