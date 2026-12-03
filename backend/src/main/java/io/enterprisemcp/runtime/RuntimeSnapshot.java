package io.enterprisemcp.runtime;

import io.enterprisemcp.domain.Checks;
import io.enterprisemcp.domain.Models.*;
import io.enterprisemcp.domain.Problem;
import io.enterprisemcp.store.PublisherStore;
import io.enterprisemcp.store.PublisherStore.ServicePointer;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Component
public class RuntimeSnapshot {
    public record View(RequestContext request, String slug, ServicePointer pointer, FrozenRelease frozen,
                       Map<CapabilityRef, Scope> scopes) {
        public Actor actor() { return request.actor(); }
        public String tenant() { return actor().tenant(); }
        public String releaseId() { return pointer.releaseId(); }
        public Draft draft() { return frozen.manifest().draft(); }
    }

    private final PublisherStore store;

    public RuntimeSnapshot(PublisherStore store) {
        this.store = store;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public View open(RequestContext request, String tenant, String slug) {
        request.actor().require(Role.AGENT);
        if (!request.actor().tenant().equals(tenant) || !Checks.slug(slug)) {
            throw Problem.missing();
        }
        ServicePointer pointer = store.pointer(tenant, slug);
        if (pointer.suspended() || pointer.releaseId() == null) {
            throw Problem.missing();
        }
        Access access = store.access(tenant, slug, request.actor().subject());
        if (!access.connect()) {
            throw Problem.missing();
        }
        FrozenRelease frozen = store.frozen(tenant, slug, pointer.releaseId());
        Map<CapabilityRef, Scope> scopes = access.capabilities().stream()
                .collect(Collectors.toUnmodifiableMap(Scope::ref, scope -> scope));
        return new View(request, slug, pointer, frozen, scopes);
    }
}
