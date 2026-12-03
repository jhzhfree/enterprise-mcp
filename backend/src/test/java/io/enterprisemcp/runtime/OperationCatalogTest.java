package io.enterprisemcp.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.enterprisemcp.domain.Problem;
import org.junit.jupiter.api.Test;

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
}
