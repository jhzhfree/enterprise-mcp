package io.enterprisemcp.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.enterprisemcp.domain.Checks;
import io.enterprisemcp.domain.Models.Role;
import io.enterprisemcp.domain.Models.Subject;
import io.enterprisemcp.security.Credentials;
import io.enterprisemcp.security.ExternalIdentities;
import io.enterprisemcp.security.OAuthAuthorities;
import io.enterprisemcp.store.PublisherStore;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
public class Bootstrap implements ApplicationRunner {
    public record TenantSeed(String slug, String name, List<OperatorSeed> operators) {}
    public record OperatorSeed(String slug, String name, Role role, String secret, Instant expiresAt,
                               String externalIssuer, String externalSubject) {}

    private final PublisherStore store;
    private final Credentials credentials;
    private final ObjectMapper mapper;
    private final ExternalIdentities identities;
    private final OAuthAuthorities authorities;
    private final String file;

    public Bootstrap(PublisherStore store, Credentials credentials, ObjectMapper mapper,
                     ExternalIdentities identities, OAuthAuthorities authorities,
                     @Value("${EMP_BOOTSTRAP_FILE:}") String file) {
        this.store = store;
        this.credentials = credentials;
        this.mapper = mapper;
        this.file = file;
        this.identities = identities;
        this.authorities = authorities;
    }

    @Override
    @Transactional
    public void run(ApplicationArguments args) throws IOException {
        if (file.isBlank()) {
            return;
        }
        TenantSeed[] seeds;
        try (var input = Files.newInputStream(Path.of(file))) {
            seeds = mapper.readValue(input, TenantSeed[].class);
        } catch (IOException e) {
            throw new IOException("Unable to read EMP_BOOTSTRAP_FILE");
        }
        for (TenantSeed tenant : seeds) {
            Checks.demand(Checks.slug(tenant.slug()), "Invalid bootstrap tenant slug.");
            Checks.text(tenant.name(), 120, "Tenant name");
            store.bootstrapTenant(tenant.slug(), tenant.name());
            for (OperatorSeed operator : tenant.operators()) {
                Checks.demand(Checks.slug(operator.slug()) && operator.role() != null && operator.role() != Role.AGENT
                        && (operator.secret() != null || operator.externalIssuer() != null)
                        && (operator.secret() == null) == (operator.expiresAt() == null)
                        && (operator.externalIssuer() == null) == (operator.externalSubject() == null), "Invalid bootstrap operator.");
                Checks.text(operator.name(), 120, "Operator name");
                store.bootstrapSubject(tenant.slug(), new Subject(operator.slug(), operator.name(), operator.role(), true));
                if (operator.secret() != null) {
                    credentials.bootstrap(tenant.slug(), operator.slug(), operator.secret(), operator.expiresAt());
                }
                if (operator.externalIssuer() != null) {
                    authorities.requireIssuer(tenant.slug(), operator.externalIssuer());
                    identities.bootstrap(tenant.slug(), operator.slug(), operator.externalIssuer(), operator.externalSubject());
                }
            }
        }
    }
}
