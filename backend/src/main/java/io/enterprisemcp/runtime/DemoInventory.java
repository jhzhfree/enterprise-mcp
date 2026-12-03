package io.enterprisemcp.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.enterprisemcp.domain.Checks;
import io.enterprisemcp.runtime.OperationCatalog.Definition;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.security.SecureRandom;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class DemoInventory {
    public static final String OPERATION = "inventory_disk_read";
    private static final String PREFIX = "/inventory/assets/";
    private static final String SUFFIX = "/disk";
    private static final Map<String, Map<String, Integer>> INVENTORY = Map.of(
            "acme", Map.of("SERVER-001", 68, "SERVER-002", 31),
            "nova", Map.of("SERVER-001", 24, "SERVER-003", 44));

    private final ObjectMapper mapper;
    private final HttpServer server;
    private final ExecutorService executor;
    private final byte[] signingKey = new byte[32];
    private final AtomicInteger requests = new AtomicInteger();

    public DemoInventory(ObjectMapper mapper, @Value("${EMP_DEMO:false}") boolean enabled) throws IOException {
        this.mapper = mapper;
        if (!enabled) {
            server = null;
            executor = null;
            return;
        }
        new SecureRandom().nextBytes(signingKey);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 16);
        executor = Executors.newVirtualThreadPerTaskExecutor();
        server.setExecutor(executor);
        server.createContext(PREFIX, this::response);
        server.start();
    }

    public boolean enabled() { return server != null; }
    public InetAddress address() { return server.getAddress().getAddress(); }
    public byte[] signingKey() { return signingKey.clone(); }
    public URI origin() { return URI.create("http://127.0.0.1:" + server.getAddress().getPort()); }
    public int requestCount() { return requests.get(); }

    public Definition operation() {
        return new Definition(OPERATION, "模拟资产磁盘查询", INVENTORY.keySet(), "demo:inventory", "127.0.0.1",
                false, PREFIX + "{asset}" + SUFFIX, Map.of(), Map.of("asset_id", "/assetId",
                "mount", "/disk/mount", "usage_percent", "/disk/usedPercent"),
                null, null, 1800, fixture("SERVER-001", 68));
    }

    private JsonNode fixture(String asset, int used) {
        return mapper.valueToTree(Map.of("assetId", asset, "disk", Map.of("mount", "/", "usedPercent", used),
                "internalTag", "fixture-internal-only"));
    }

    private void response(HttpExchange exchange) throws IOException {
        requests.incrementAndGet();
        try (exchange) {
            String path = exchange.getRequestURI().getRawPath();
            if (!"GET".equals(exchange.getRequestMethod()) || !path.endsWith(SUFFIX)
                    || path.length() <= PREFIX.length() + SUFFIX.length()) {
                exchange.sendResponseHeaders(404, -1);
                return;
            }
            String asset = path.substring(PREFIX.length(), path.length() - SUFFIX.length());
            var claims = IdentityAssertion.verify(mapper, signingKey, exchange.getRequestHeaders().getFirst(IdentityAssertion.HEADER),
                    OPERATION, asset);
            if (claims == null || !Checks.asset(asset) || claims.tenant() == null) {
                exchange.sendResponseHeaders(404, -1);
                return;
            }
            Integer used = INVENTORY.getOrDefault(claims.tenant(), Map.of()).get(asset);
            if (used == null) {
                exchange.sendResponseHeaders(404, -1);
                return;
            }
            byte[] body = mapper.writeValueAsBytes(fixture(asset, used));
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
        }
    }

    @PreDestroy
    public void close() {
        if (server != null) {
            server.stop(0);
            executor.shutdownNow();
        }
    }
}
