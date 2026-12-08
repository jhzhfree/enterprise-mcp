package io.enterprisemcp.runtime;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.enterprisemcp.config.JsonSupport;
import io.enterprisemcp.domain.Checks;
import io.enterprisemcp.runtime.OperationCatalog.CheckedOperation;
import io.enterprisemcp.runtime.OperationCatalog.Definition;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Resolves the deployment catalog before either runtime or offline validation uses it. */
final class ConnectionDefinitions {
    enum Stage { TEST, PRODUCTION }
    enum AccountMode { EMPLOYEE_DELEGATION }

    record Ref(String key, String system, Stage environment,
               @JsonInclude(JsonInclude.Include.NON_NULL) AccountMode accountMode,
               @JsonInclude(JsonInclude.Include.NON_NULL) String employeeCredentialPrefix) {
        boolean delegated() { return accountMode == AccountMode.EMPLOYEE_DELEGATION; }
    }
    record SystemEntry(String key, String tenant, String name) {}
    record Connection(String key, String tenant, String system, Stage environment, String origin,
                      String pinnedIpv4, boolean allowPrivate, String assertionKeyEnv, String credentialEnv,
                      AccountMode accountMode, String employeeCredentialPrefix) {
        Ref ref() { return new Ref(key, system, environment, accountMode, employeeCredentialPrefix); }
    }
    record Document(List<SystemEntry> systems, List<Connection> connections, JsonNode operations) {}
    record Catalog(JsonNode operations, Map<String, SystemEntry> systems, Map<String, Connection> connections,
                   boolean structured) {

        Row row(ObjectMapper mapper, JsonNode node) throws JsonProcessingException {
            Checks.demand(node.isObject(), "A registered operation must be an object.");
            if (!node.has("connection")) {
                return new Row(mapper.treeToValue(node, Definition.class), null);
            }
            Checks.demand(structured, "Connection bindings require the structured catalog format.");
            String key = node.path("connection").textValue();
            Connection connection = key == null ? null : connections.get(key);
            Checks.demand(connection != null, "The operation must reference a registered connection.");
            Checks.demand(CONNECTION_FIELDS.stream().noneMatch(node::has),
                    "A bound operation cannot override connection fields.");
            ObjectNode resolved = node.deepCopy();
            resolved.remove("connection");
            resolved.putArray("tenants").add(connection.tenant());
            resolved.put("origin", connection.origin()).put("pinnedIpv4", connection.pinnedIpv4())
                    .put("allowPrivate", connection.allowPrivate()).put("assertionKeyEnv", connection.assertionKeyEnv())
                    .put("credentialEnv", connection.credentialEnv());
            return new Row(mapper.treeToValue(resolved, Definition.class), connection);
        }
    }
    record Row(Definition definition, Connection connection) {
        CheckedOperation check(JsonSupport json) {
            CheckedOperation operation = OperationCatalog.validate(definition, json);
            if (connection == null) {
                return operation;
            }
            Ref ref = connection.ref();
            return new CheckedOperation(definition, operation.origin(), operation.address(),
                    json.hash(List.of(operation.fingerprint(), ref)), ref);
        }
    }

    private static final Set<String> CONNECTION_FIELDS = Set.of("tenants", "origin", "pinnedIpv4", "allowPrivate",
            "assertionKeyEnv", "credentialEnv");

    static Catalog read(ObjectMapper mapper, JsonNode root) throws JsonProcessingException {
        if (root != null && root.isArray()) {
            checkOperations(root);
            return new Catalog(root, Map.of(), Map.of(), false);
        }
        Checks.demand(root != null && root.isObject(), "Use an operation array or a structured business catalog.");
        Document document = mapper.treeToValue(root, Document.class);
        checkOperations(document.operations());
        Checks.demand(document.systems() != null && document.systems().size() <= 100
                && document.connections() != null && document.connections().size() <= 100,
                "Register up to 100 business systems and 100 connections.");
        Map<String, SystemEntry> systems = new HashMap<>();
        for (SystemEntry system : document.systems()) {
            Checks.demand(system != null && Checks.slug(system.tenant()) && Checks.slug(system.key()),
                    "Business systems require a tenant and a valid system key.");
            Checks.text(system.name(), 120, "Business system name");
            Checks.demand(systems.putIfAbsent(system.tenant() + "/" + system.key(), system) == null,
                    "Duplicate business system key for this tenant.");
        }
        Map<String, Connection> connections = new HashMap<>();
        Set<String> credentialRefs = new HashSet<>();
        Set<String> employeePrefixes = new HashSet<>();
        for (Connection connection : document.connections()) {
            Checks.demand(connection != null && Checks.slug(connection.tenant()) && Checks.slug(connection.key())
                            && Checks.slug(connection.system()) && connection.environment() != null
                            && systems.containsKey(connection.tenant() + "/" + connection.system()),
                    "Connections require a key, environment and registered system in the same tenant.");
            var origin = OperationCatalog.checkedOrigin(connection.origin());
            OperationCatalog.checkedAddress(origin.getHost(), connection.pinnedIpv4(), connection.allowPrivate());
            uniqueRef(credentialRefs, connection.assertionKeyEnv());
            Checks.demand(!connection.ref().delegated() || connection.credentialEnv() == null,
                    "An employee-delegated connection cannot register a fixed credential.");
            String prefix = connection.employeeCredentialPrefix();
            if (connection.ref().delegated()) {
                Checks.demand(prefix != null && prefix.matches("EMP_UPSTREAM_DELEGATED_[A-Z0-9_]{1,48}_")
                                && employeePrefixes.stream().noneMatch(other -> other.startsWith(prefix) || prefix.startsWith(other)),
                        "An employee-delegated connection needs a dedicated credential namespace.");
                employeePrefixes.add(prefix);
            } else {
                Checks.demand(prefix == null, "Employee credential namespaces require employee delegation.");
            }
            if (connection.credentialEnv() != null) {
                uniqueRef(credentialRefs, connection.credentialEnv());
            }
            Checks.demand(connections.putIfAbsent(connection.key(), connection) == null, "Duplicate connection key.");
        }
        return new Catalog(document.operations(), Map.copyOf(systems), Map.copyOf(connections), true);
    }

    private static void checkOperations(JsonNode operations) {
        Checks.demand(operations != null && operations.isArray() && operations.size() <= 100,
                "Use an array of at most 100 connector definitions.");
    }

    private static void uniqueRef(Set<String> refs, String key) {
        OperationCatalog.checkRef(key);
        Checks.demand(refs.add(key), "Each connection requires dedicated secret references.");
    }
}
