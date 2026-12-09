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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class DemoInventory {
    public static final String OPERATION = "inventory_disk_read";
    public static final String LOOKUP_OPERATION = "inventory_disk_lookup";
    public static final String WRITE_OPERATION = "maintenance_request_create";
    static final String PROCUREMENT_OPERATION = "erp_purchase_requisition_create";
    private static final String PROCUREMENT_SUFFIX = "/purchase-requisitions";
    private static final String WRITE_SUFFIX = "/maintenance-requests";
    private static final String PREFIX = "/inventory/assets/";
    private static final String SUFFIX = "/disk";
    private static final String LOOKUP_PATH = PREFIX + "disk-usage";
    private static final String LOOKUP_PARAMETER = "assetId";
    private static final Map<String, Map<String, Integer>> INVENTORY = Map.of(
            "acme", Map.of("SERVER-001", 68, "SERVER-002", 31),
            "nova", Map.of("SERVER-001", 24, "SERVER-003", 44));

    private final ObjectMapper mapper;
    private final HttpServer server;
    private final ExecutorService executor;
    private final byte[] signingKey = new byte[32];
    private final AtomicInteger requests = new AtomicInteger();
    private final Map<String, Ticket> tickets = new ConcurrentHashMap<>();
    private final Map<String, Ticket> requisitions = new ConcurrentHashMap<>();
    private final AtomicBoolean loseReply = new AtomicBoolean();

    private record Ticket(String tenant, String asset, String note, JsonNode response) {}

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
    public int writeCount() { return tickets.size(); }
    public int procurementCount() { return requisitions.size(); }
    public void loseNextWriteReply() { loseReply.set(true); }

    public Definition operation() {
        return readOperation(OPERATION, "模拟资产磁盘查询", PREFIX + "{asset}" + SUFFIX, null);
    }

    Definition lookupOperation() {
        return readOperation(LOOKUP_OPERATION, "模拟资产编号查询", LOOKUP_PATH, LOOKUP_PARAMETER);
    }

    private Definition readOperation(String key, String title, String path, String assetQuery) {
        return new Definition(key, title, INVENTORY.keySet(), "demo:inventory", "127.0.0.1",
                false, path, Map.of(), Map.of("asset_id", "/assetId",
                "mount", "/disk/mount", "usage_percent", "/disk/usedPercent"),
                null, null, 1800, fixture("SERVER-001", 68), null, null, assetQuery, null);
    }

    Definition writeOperation() {
        return new Definition(WRITE_OPERATION, "模拟维护工单", INVENTORY.keySet(), "demo:inventory", "127.0.0.1",
                false, PREFIX + "{asset}" + WRITE_SUFFIX, Map.of(), Map.of("asset_id", "/assetId",
                "maintenance_id", "/maintenanceId", "status", "/status"),
                null, null, 1800, ticketResult("SERVER-001", "sample-ticket"), OperationCatalog.Mode.APPROVED_WRITE,
                Map.of("note", "note"), null, null);
    }

    Definition procurementOperation() {
        return new Definition(PROCUREMENT_OPERATION, "模拟采购请购单", Set.of("acme"),
                "demo:inventory", "127.0.0.1", false, PREFIX + "{asset}" + PROCUREMENT_SUFFIX,
                Map.of(), Map.of("asset_id", "/costCenter", "requisition_id", "/requisitionId", "status", "/status"),
                null, null, 1800, requisitionResult("CC-OPS", "sample-procurement"),
                OperationCatalog.Mode.APPROVED_WRITE, Map.of("itemCode", "item_code", "quantity", "quantity",
                "amountMinor", "amount_minor", "currency", "currency", "reason", "reason",
                "requestedBy", "requested_by"), null, null);
    }

    private JsonNode requisitionResult(String center, String id) {
        return mapper.valueToTree(Map.of("costCenter", center, "requisitionId", "PR-" + id, "status", "created"));
    }

    private JsonNode ticketResult(String asset, String id) {
        return mapper.valueToTree(Map.of("assetId", asset, "maintenanceId", id, "status", "queued"));
    }

    private JsonNode fixture(String asset, int used) {
        return mapper.valueToTree(Map.of("assetId", asset, "disk", Map.of("mount", "/", "usedPercent", used),
                "internalTag", "fixture-internal-only"));
    }

    private void response(HttpExchange exchange) throws IOException {
        requests.incrementAndGet();
        try (exchange) {
            String path = exchange.getRequestURI().getRawPath();
            String method = exchange.getRequestMethod();
            boolean lookup = "GET".equals(method) && LOOKUP_PATH.equals(path);
            boolean write = "POST".equals(method) && (path.endsWith(WRITE_SUFFIX) || path.endsWith(PROCUREMENT_SUFFIX));
            String asset;
            String audience;
            if (lookup) {
                asset = lookupAsset(exchange.getRequestURI().getRawQuery());
                audience = LOOKUP_OPERATION;
            } else {
                String suffix = write && path.endsWith(PROCUREMENT_SUFFIX) ? PROCUREMENT_SUFFIX : write ? WRITE_SUFFIX : SUFFIX;
                if ((!write && !"GET".equals(method)) || !path.endsWith(suffix)
                        || path.length() <= PREFIX.length() + suffix.length()) {
                    exchange.sendResponseHeaders(404, -1);
                    return;
                }
                asset = path.substring(PREFIX.length(), path.length() - suffix.length());
                audience = PROCUREMENT_SUFFIX.equals(suffix) ? PROCUREMENT_OPERATION : write ? WRITE_OPERATION : OPERATION;
            }
            if (!Checks.asset(asset)) {
                exchange.sendResponseHeaders(404, -1);
                return;
            }
            var claims = IdentityAssertion.verify(mapper, signingKey, exchange.getRequestHeaders().getFirst(IdentityAssertion.HEADER),
                    audience, asset);
            if (claims == null || claims.tenant() == null) {
                exchange.sendResponseHeaders(404, -1);
                return;
            }
            if (PROCUREMENT_OPERATION.equals(audience)) {
                if (!"acme".equals(claims.tenant()) || !"CC-OPS".equals(asset)) {
                    exchange.sendResponseHeaders(404, -1);
                    return;
                }
                createRequisition(exchange, claims, asset);
                return;
            }
            Integer used = INVENTORY.getOrDefault(claims.tenant(), Map.of()).get(asset);
            if (used == null) {
                exchange.sendResponseHeaders(404, -1);
                return;
            }
            if (write) {
                createTicket(exchange, claims, asset);
            } else {
                respond(exchange, 200, fixture(asset, used));
            }
        }
    }

    private String lookupAsset(String query) {
        String parameter = LOOKUP_PARAMETER + "=";
        return query != null && query.startsWith(parameter) ? query.substring(parameter.length()) : null;
    }

    private void createTicket(HttpExchange exchange, IdentityAssertion.Claims claims, String asset) throws IOException {
        String key = exchange.getRequestHeaders().getFirst("Idempotency-Key");
        byte[] body = exchange.getRequestBody().readNBytes(1025);
        if (!Checks.uuid(key) || !key.equals(claims.operationId()) || body.length > 1024
                || !IdentityAssertion.bodyHash(body).equals(claims.bodySha256())) {
            exchange.sendResponseHeaders(400, -1);
            return;
        }
        JsonNode input = mapper.readTree(body);
        String note = input == null ? null : input.path("note").textValue();
        if (note == null || note.isBlank() || note.length() > 256) {
            exchange.sendResponseHeaders(400, -1);
            return;
        }
        var candidate = new Ticket(claims.tenant(), asset, note, ticketResult(asset, key));
        Ticket stored = tickets.putIfAbsent(key, candidate);
        if (stored != null && !stored.equals(candidate)) {
            exchange.sendResponseHeaders(409, -1);
        } else if (loseReply.compareAndSet(true, false)) {
            exchange.sendResponseHeaders(503, -1);
        } else {
            respond(exchange, stored == null ? 201 : 200, candidate.response());
        }
    }

    private void createRequisition(HttpExchange exchange, IdentityAssertion.Claims claims, String center)
            throws IOException {
        String key = exchange.getRequestHeaders().getFirst("Idempotency-Key");
        byte[] body = exchange.getRequestBody().readNBytes(4097);
        if (!Checks.uuid(key) || !key.equals(claims.operationId()) || body.length > 4096
                || !IdentityAssertion.bodyHash(body).equals(claims.bodySha256())) {
            exchange.sendResponseHeaders(400, -1);
            return;
        }
        JsonNode payload = mapper.readTree(body);
        if (payload == null || !payload.isObject() || payload.path("itemCode").asText().isBlank()
                || payload.path("quantity").asInt() < 1 || payload.path("amountMinor").asInt() < 1
                || !"CNY".equals(payload.path("currency").asText())
                || payload.path("requestedBy").asText().isBlank()) {
            exchange.sendResponseHeaders(400, -1);
            return;
        }
        var proposal = new Ticket(claims.tenant(), center, claims.bodySha256(), requisitionResult(center, key));
        var existing = requisitions.putIfAbsent(key, proposal);
        if (existing != null && !existing.equals(proposal)) {
            exchange.sendResponseHeaders(409, -1);
            return;
        }
        respond(exchange, existing == null ? 201 : 200, proposal.response());
    }

    private void respond(HttpExchange exchange, int status, JsonNode result) throws IOException {
        byte[] body = mapper.writeValueAsBytes(result);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, body.length);
        exchange.getResponseBody().write(body);
    }

    @PreDestroy
    public void close() {
        if (server != null) {
            server.stop(0);
            executor.shutdownNow();
        }
    }
}
