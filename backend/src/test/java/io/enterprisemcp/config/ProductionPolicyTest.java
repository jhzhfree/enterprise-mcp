package io.enterprisemcp.config;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProductionPolicyTest {
    @Test
    void allowsPersistentSqliteFiles() {
        ProductionPolicy.validateDatabaseUrl("jdbc:sqlite:/var/lib/enterprise-mcp/enterprise-mcp.db");
        assertThatThrownBy(() -> ProductionPolicy.validateDatabaseUrl("jdbc:sqlite::memory:"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("persistent database file");
        assertThatThrownBy(() -> ProductionPolicy.validateDatabaseUrl("jdbc:sqlite:file:emp?mode=memory&cache=shared"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("persistent database file");
    }

    @Test
    void requiresVerifiedTlsAndKeepsDatabaseSecretsOutsideTheUrl() {
        ProductionPolicy.validateDatabaseUrl("jdbc:mysql://database:3306/emp?sslMode=VERIFY_IDENTITY&connectionTimeZone=UTC");
        assertThatThrownBy(() -> ProductionPolicy.validateDatabaseUrl("jdbc:mysql://database/emp?sslMode=REQUIRED"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("VERIFY_IDENTITY");
        assertThatThrownBy(() -> ProductionPolicy.validateDatabaseUrl("jdbc:mysql://database/emp?sslMode=VERIFY_IDENTITY&password=example"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("outside the JDBC URL");
        assertThatThrownBy(() -> ProductionPolicy.validateDatabaseUrl("jdbc:mysql://database/emp?sslMode=VERIFY_IDENTITY&sslMode=DISABLED"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("Duplicate");
    }
}
