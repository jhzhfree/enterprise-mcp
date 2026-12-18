package io.enterprisemcp.config;

import io.enterprisemcp.store.DatabaseDialect;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;

@Configuration(proxyBeanMethods = false)
@Profile("production")
class ProductionPolicy {
    private static final Set<String> SECRET_FIELDS = Set.of("user", "password", "password1", "password2", "password3",
            "trustcertificatekeystorepassword", "clientcertificatekeystorepassword");

    @Bean
    static BeanFactoryPostProcessor productionPreflight(Environment env) {
        return beans -> validateEnvironment(env);
    }

    private static void validateEnvironment(Environment env) {
        var endpoints = new PublicEndpoints(env.getProperty("EMP_PUBLIC_ORIGIN", ""), false);
        boolean oauth = !env.getProperty("EMP_OAUTH_CONFIG_FILE", "").isBlank();
        require(!env.getProperty("EMP_DEMO", Boolean.class, false), "The production profile requires EMP_DEMO=false");
        require(endpoints.configured(), "The production profile requires EMP_PUBLIC_ORIGIN");
        require(env.getProperty("server.ssl.enabled", Boolean.class, false), "The production listener requires TLS");
        require(env.getProperty("management.server.port", Integer.class, 9091)
                != env.getProperty("server.port", Integer.class, 8443), "Production management requires a separate port");
        require(oauth || env.getProperty("EMP_ADMIN_API_KEYS", Boolean.class, false),
                "Configure OAuth or enable the management API Key channel before startup");
        require(oauth || env.getProperty("EMP_MCP_API_KEYS", Boolean.class, false),
                "Configure OAuth or enable the MCP API Key channel before startup");
        validateDatabaseUrl(env.getProperty("spring.datasource.url", ""));
    }

    static void validateDatabaseUrl(String databaseUrl) {
        if (DatabaseDialect.isSqliteUrl(databaseUrl)) {
            DatabaseDialect.requireSqliteFile(databaseUrl);
            return;
        }
        Map<String, String> fields = new HashMap<>();
        try {
            URI uri = URI.create(databaseUrl.startsWith("jdbc:mysql://") ? databaseUrl.substring(5) : "");
            require(uri.getHost() != null && uri.getRawUserInfo() == null && uri.getRawFragment() == null
                    && uri.getRawQuery() != null, "Configure a SQLite file or a verified MySQL TLS connection");
            for (String field : uri.getRawQuery().split("&")) {
                String[] pair = field.split("=", 2);
                require(pair.length == 2, "Invalid production database option");
                String name = URLDecoder.decode(pair[0], StandardCharsets.UTF_8).toLowerCase(Locale.ROOT);
                require(!SECRET_FIELDS.contains(name), "Supply database secrets outside the JDBC URL");
                require(fields.putIfAbsent(name, URLDecoder.decode(pair[1], StandardCharsets.UTF_8)) == null,
                        "Duplicate production database option");
            }
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("Invalid production database URL");
        }
        require("VERIFY_IDENTITY".equals(fields.get("sslmode")), "Production MySQL requires sslMode=VERIFY_IDENTITY");
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new IllegalStateException(message);
        }
    }
}
