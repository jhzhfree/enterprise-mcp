package io.enterprisemcp.runtime;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.enterprisemcp.config.JsonSupport;
import io.enterprisemcp.domain.Checks;
import io.enterprisemcp.domain.Problem;
import io.enterprisemcp.runtime.ConnectionDefinitions.Ref;
import io.enterprisemcp.security.Credentials;
import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

@Component
public class OperationCatalog {
    private static final Pattern HOST = Pattern.compile("(?i)(?:[a-z][a-z0-9-]{0,62}\\.)+[a-z][a-z0-9-]{0,62}");
    private static final Pattern ASSET_PATH = Pattern.compile("/(?:[a-zA-Z0-9_-]+/)*\\{asset}(?:/[a-zA-Z0-9_-]+)*");
    private static final Pattern FIXED_PATH = Pattern.compile("/(?:[a-zA-Z0-9_-]+(?:/[a-zA-Z0-9_-]+)*)?");
    private static final Pattern POINTER = Pattern.compile("(?:/[a-zA-Z0-9_-]{1,64}){1,8}");
    private static final Pattern ENV = Pattern.compile("EMP_UPSTREAM_[A-Z0-9_]{1,64}");

    public enum Mode { APPROVED_WRITE }

    public record Definition(String key, String title, Set<String> tenants, String origin, String pinnedIpv4,
                             boolean allowPrivate, String path, Map<String, String> query,
                             Map<String, String> output, String assertionKeyEnv, String credentialEnv,
                             int timeoutMs, JsonNode fixture,
                             @JsonInclude(JsonInclude.Include.NON_NULL) Mode mode,
                             @JsonInclude(JsonInclude.Include.NON_NULL) Map<String, String> body,
                             @JsonInclude(JsonInclude.Include.NON_NULL) String assetQuery,
                             @JsonInclude(JsonInclude.Include.NON_NULL) Map<String, Map<String, String>> rowOutput) {
        public boolean writes() { return mode == Mode.APPROVED_WRITE; }
        Map<String, String> rowFields(String field) {
            return rowOutput == null ? Map.of() : rowOutput.getOrDefault(field, Map.of());
        }
    }

    public record Operation(Definition definition, URI origin, InetAddress address, String fingerprint,
                            byte[] assertionKey, String serviceCredential, Ref connection) {
        String connectionKey() { return connection == null ? null : connection.key(); }
        boolean delegated() { return connection != null && connection.delegated(); }
    }

    public record OperationView(String key, String title, Set<String> queryArguments, Set<String> outputFields,
                                boolean approvalRequired, Set<String> bodyArguments,
                                @JsonInclude(JsonInclude.Include.NON_NULL) Ref connection) {}

    record ConnectionView(Ref ref, String systemName, String binding) {}

    private final Map<String, Operation> operations;
    private final Map<String, ConnectionView> connections;
    private final Map<String, String> connectionTenants;
    public OperationCatalog(ObjectMapper mapper, JsonSupport json, DemoInventory demo, Environment environment,
                            @Value("${EMP_CONNECTORS_FILE:}") String file,
                            @Value("${EMP_ENABLE_WRITES:false}") boolean writesEnabled) throws IOException {
        Map<String, Operation> loaded = new HashMap<>();
        if (demo.enabled()) {
            registerDemo(loaded, demo, demo.operation(), json);
            registerDemo(loaded, demo, demo.lookupOperation(), json);
            if (writesEnabled) {
                registerDemo(loaded, demo, demo.writeOperation(), json);
                registerDemo(loaded, demo, demo.procurementOperation(), json);
            }
        }
        Map<String, ConnectionView> declared = new HashMap<>();
        Map<String, String> owners = new HashMap<>();
        if (!file.isBlank()) {
            try (var input = Files.newInputStream(Path.of(file))) {
                var definitions = ConnectionDefinitions.read(mapper, mapper.readTree(input));
                definitions.connections().forEach((key, connection) -> {
                    var system = definitions.systems().get(connection.tenant() + "/" + connection.system());
                    declared.put(key, new ConnectionView(connection.ref(), system.name(), json.hash(connection)));
                    owners.put(key, connection.tenant());
                });
                for (JsonNode node : definitions.operations()) {
                    var row = definitions.row(mapper, node);
                    Definition definition = row.definition();
                    if (definition.writes() && !writesEnabled) {
                        continue;
                    }
                    Operation operation = row.check(json).bind(environment::getProperty);
                    Checks.demand(loaded.putIfAbsent(definition.key(), operation) == null, "Duplicate operation key.");
                }
            } catch (IOException e) {
                throw new IOException("Unable to read EMP_CONNECTORS_FILE");
            }
        }
        operations = Map.copyOf(loaded);
        connections = Map.copyOf(declared);
        connectionTenants = Map.copyOf(owners);
    }

    private void registerDemo(Map<String, Operation> loaded, DemoInventory demo, Definition definition, JsonSupport json) {
        loaded.put(definition.key(), new Operation(definition, demo.origin(), demo.address(),
                fingerprint(json, definition), demo.signingKey(), null, null));
    }

    public List<OperationView> visible(String tenant) {
        return operations.values().stream()
                .filter(operation -> operation.definition().tenants().contains(tenant))
                .sorted(Comparator.comparing(operation -> operation.definition().key()))
                .map(operation -> {
                    Definition definition = operation.definition();
                    return new OperationView(definition.key(), definition.title(),
                            Set.copyOf(definition.query().values()), Set.copyOf(definition.output().keySet()), definition.writes(),
                            definition.body() == null ? Set.of() : Set.copyOf(definition.body().values()), operation.connection());
                })
                .toList();
    }

    List<ConnectionView> connections(String tenant) {
        return connections.values().stream().filter(view -> tenant.equals(connectionTenants.get(view.ref().key())))
                .sorted(Comparator.comparing(view -> view.ref().key())).toList();
    }

    ConnectionView connection(String tenant, String key) {
        if (!tenant.equals(connectionTenants.get(key))) {
            throw Problem.missing();
        }
        return connections.get(key);
    }

    String connectionKey(String tenant, String operationKey) {
        Operation operation = operationKey == null ? null : operations.get(operationKey);
        return operation == null || !operation.definition().tenants().contains(tenant) ? null : operation.connectionKey();
    }

    boolean delegated(String tenant, String connectionKey) {
        return connectionKey != null && tenant.equals(connectionTenants.get(connectionKey))
                && connections.get(connectionKey).ref().delegated();
    }

    public Operation find(String tenant, String key) {
        Operation operation = key == null ? null : operations.get(key);
        if (operation == null || !operation.definition().tenants().contains(tenant)) {
            throw Problem.invalid("The selected operation is unavailable for this tenant.");
        }
        return operation;
    }

    Definition readDefinition(String tenant, String key) {
        Operation operation = operations.get(key);
        return operation == null || !operation.definition().tenants().contains(tenant) || operation.definition().writes()
                ? null : operation.definition();
    }

    public boolean writes(String tenant, String key) {
        Operation operation = key == null ? null : operations.get(key);
        return operation != null && operation.definition().tenants().contains(tenant) && operation.definition().writes();
    }

    public boolean matches(String tenant, String key, String expected) {
        Operation operation = operations.get(key);
        return operation != null && operation.definition().tenants().contains(tenant)
                && operation.fingerprint().equals(expected);
    }

    static CheckedOperation validate(Definition definition, JsonSupport json) {
        Checks.demand(Checks.name(definition.key()), "Invalid operation key.");
        Checks.text(definition.title(), 120, "Operation title");
        Checks.demand(definition.tenants() != null && !definition.tenants().isEmpty()
                && definition.tenants().stream().allMatch(Checks::slug), "Invalid operation tenant scope.");
        String assetQuery = definition.assetQuery();
        Pattern path = assetQuery == null ? ASSET_PATH : FIXED_PATH;
        Checks.demand(definition.path() != null && path.matcher(definition.path()).matches(), "Invalid operation path.");
        Checks.demand(definition.timeoutMs() >= 100 && definition.timeoutMs() <= 5000, "Invalid operation timeout.");
        Checks.demand(definition.query() != null && definition.query().size() <= 12
                && definition.query().entrySet().stream()
                .allMatch(entry -> Checks.asset(entry.getKey()) && Checks.name(entry.getValue())
                        && !Set.of("asset_id", "request_key").contains(entry.getValue())), "Invalid operation query mapping.");
        Checks.demand(assetQuery == null || (Checks.asset(assetQuery)
                        && definition.query().keySet().stream().noneMatch(assetQuery::equalsIgnoreCase)),
                "The asset query parameter must have a unique query name.");
        if (definition.writes()) {
            Checks.demand(definition.body() != null && !definition.body().isEmpty() && definition.body().size() <= 16
                    && definition.body().entrySet().stream().allMatch(entry -> Checks.asset(entry.getKey())
                    && Checks.name(entry.getValue()) && !"request_key".equals(entry.getValue())),
                    "Approved writes require a closed JSON body mapping.");
        } else {
            Checks.demand(definition.body() == null, "A read-only operation cannot have a request body.");
        }
        Checks.demand(validProjection(definition.output()), "Invalid operation output mapping.");
        var rows = definition.rowOutput();
        Checks.demand(rows == null || (!definition.writes() && !rows.isEmpty()
                && rows.entrySet().stream().allMatch(entry -> !"asset_id".equals(entry.getKey())
                && definition.output().containsKey(entry.getKey()) && validProjection(entry.getValue()))),
                "Invalid operation row output mapping.");
        Checks.demand(definition.fixture() != null && definition.fixture().isObject(), "An operation test fixture is required.");
        URI origin = checkedOrigin(definition.origin());
        InetAddress address = checkedAddress(origin.getHost(), definition.pinnedIpv4(), definition.allowPrivate());
        checkRef(definition.assertionKeyEnv());
        if (definition.credentialEnv() != null) {
            checkRef(definition.credentialEnv());
        }
        return new CheckedOperation(definition, origin, address, fingerprint(json, definition), null);
    }

    private static boolean validProjection(Map<String, String> projection) {
        return projection != null && !projection.isEmpty() && projection.size() <= 24
                && projection.entrySet().stream().allMatch(entry -> Checks.name(entry.getKey())
                && entry.getValue() != null && POINTER.matcher(entry.getValue()).matches());
    }

    record CheckedOperation(Definition definition, URI origin, InetAddress address, String fingerprint, Ref connection) {
        Operation bind(Function<String, String> secrets) {
            String assertionSecret = readRef(secrets, definition.assertionKeyEnv());
            String credential = definition.credentialEnv() == null ? null : readRef(secrets, definition.credentialEnv());
            Checks.demand(credential == null || credential.matches("[A-Za-z0-9._~+/=-]{1,4096}"),
                    "The operation credential must be a valid bearer value.");
            byte[] key;
            try {
                key = Credentials.secretBytes(assertionSecret);
            } catch (IllegalStateException e) {
                throw Problem.invalid("The operation assertion key must be base64url-encoded and 32 bytes.");
            }
            return new Operation(definition, origin, address, fingerprint, key, credential, connection);
        }
    }

    private static String fingerprint(JsonSupport json, Definition definition) {
        Definition stable = new Definition(definition.key(), definition.title(), new TreeSet<>(definition.tenants()),
                definition.origin(), definition.pinnedIpv4(), definition.allowPrivate(), definition.path(),
                definition.query(), definition.output(), definition.assertionKeyEnv(), definition.credentialEnv(),
                definition.timeoutMs(), definition.fixture(), definition.mode(), definition.body(), definition.assetQuery(),
                definition.rowOutput());
        return json.hash(stable);
    }

    static URI checkedOrigin(String value) {
        URI origin;
        try {
            origin = URI.create(value == null ? "" : value);
        } catch (IllegalArgumentException e) {
            throw Problem.invalid("Invalid upstream HTTPS origin.");
        }
        Checks.demand("https".equals(origin.getScheme()) && origin.getHost() != null
                && HOST.matcher(origin.getHost()).matches() && origin.getUserInfo() == null
                && origin.getRawPath().isEmpty() && origin.getRawQuery() == null && origin.getRawFragment() == null
                && (origin.getPort() == -1 || (origin.getPort() > 0 && origin.getPort() <= 65535)),
                "Upstream origin must be a fixed HTTPS host with no path, credentials or query.");
        return origin;
    }

    static InetAddress checkedAddress(String host, String ipv4, boolean allowPrivate) {
        Checks.demand(ipv4 != null && ipv4.matches("(?:[0-9]{1,3}\\.){3}[0-9]{1,3}"), "A pinned IPv4 address is required.");
        List<Integer> octets = new ArrayList<>(4);
        for (String octet : ipv4.split("\\.")) {
            int number = Integer.parseInt(octet);
            Checks.demand(number < 256 && Integer.toString(number).equals(octet), "Invalid pinned IPv4 address.");
            octets.add(number);
        }
        int first = octets.get(0);
        int second = octets.get(1);
        boolean privateNetwork = first == 10 || (first == 172 && second >= 16 && second <= 31)
                || (first == 192 && second == 168);
        boolean prohibited = first == 0 || first == 127 || first >= 224 || (first == 169 && second == 254)
                || (first == 100 && second >= 64 && second <= 127) || (first == 198 && (second == 18 || second == 19))
                || (first == 192 && second == 0);
        Checks.demand(!prohibited && (!privateNetwork || allowPrivate), "The pinned address is outside the allowed network.");
        byte[] address = {octets.get(0).byteValue(), octets.get(1).byteValue(), octets.get(2).byteValue(), octets.get(3).byteValue()};
        try {
            return InetAddress.getByAddress(host, address);
        } catch (UnknownHostException e) {
            throw new IllegalStateException(e);
        }
    }

    static void checkRef(String ref) {
        Checks.demand(ref != null && ENV.matcher(ref).matches() && !ref.startsWith("EMP_UPSTREAM_DELEGATED_"),
                "Invalid operation secret reference.");
    }

    private static String readRef(Function<String, String> secrets, String ref) {
        String value;
        try {
            value = secrets.apply(ref);
        } catch (RuntimeException e) {
            throw Problem.invalid("The operation secret binding " + ref + " could not be read.");
        }
        Checks.demand(value != null && !value.isBlank(), "The operation secret binding " + ref + " is missing.");
        return value;
    }
}
