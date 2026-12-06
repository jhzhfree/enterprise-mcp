package io.enterprisemcp.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.enterprisemcp.config.JsonSupport;
import io.enterprisemcp.domain.Checks;
import io.enterprisemcp.domain.Models.Draft;
import io.enterprisemcp.domain.Models.Tool;
import io.enterprisemcp.domain.Problem;
import io.enterprisemcp.runtime.OperationCatalog.Definition;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

@Component
public class OpenApiDrafts {
    private static final int PREVIEW_BYTES = 512 * 1024;
    private static final List<String> METHODS = List.of("get", "head", "options", "post", "put", "patch", "delete", "trace");
    private static final Pattern ASSET_PARAMETER = Pattern.compile("\\{([A-Za-z0-9_-]{1,64})}");
    private static final Set<String> OBJECT_KEYWORDS = Set.of("type", "properties", "required", "additionalProperties",
            "description", "title", "example", "examples", "externalDocs", "deprecated", "nullable", "readOnly", "writeOnly");
    private final OperationCatalog catalog;
    private final CapabilityContracts contracts;
    private final ObjectMapper mapper;
    private final JsonSupport json;

    public record Entry(String method, String path, String operationId, String summary, Tool tool, String issue) {}

    public OpenApiDrafts(OperationCatalog catalog, CapabilityContracts contracts, ObjectMapper mapper, JsonSupport json) {
        this.catalog = catalog;
        this.contracts = contracts;
        this.mapper = mapper;
        this.json = json;
    }

    public List<Entry> preview(String tenant, JsonNode document) {
        String version = document.path("openapi").textValue();
        Checks.demand(version != null && version.matches("3\\.[01]\\.[0-9]+"), "Upload an OpenAPI 3.0 or 3.1 JSON document.");
        Checks.demand(document.findValues("$ref").stream().allMatch(ref -> ref.isTextual() && ref.textValue().startsWith("#/"))
                        && document.findValue("$dynamicRef") == null && document.findValue("$recursiveRef") == null,
                "The document contains an external or dynamic reference.");
        JsonNode paths = document.path("paths");
        Checks.demand(paths.isObject() && paths.size() <= 100, "OpenAPI paths must be an object with at most 100 entries.");
        var entries = new ArrayList<Entry>();
        var ids = new HashSet<String>();
        int bytes = 2;
        for (var path : paths.properties()) {
            if (path.getKey().startsWith("x-")) {
                continue;
            }
            Checks.demand(path.getKey().startsWith("/") && path.getKey().length() <= 512, "Invalid OpenAPI path.");
            JsonNode item = resolve(document, path.getValue(), "pathItems");
            Checks.demand(item.isObject(), "Each OpenAPI path item must be an object.");
            for (String method : METHODS) {
                if (item.has(method)) {
                    Checks.demand(entries.size() < 100, "Preview supports up to 100 operations per document.");
                    String id = item.path(method).path("operationId").textValue();
                    Checks.demand(id == null || ids.add(id), "Document operationId values must be unique.");
                    Entry entry = entry(tenant, document, path.getKey(), item, method);
                    bytes += json.write(entry).getBytes(StandardCharsets.UTF_8).length + 1;
                    Checks.demand(bytes <= PREVIEW_BYTES, "The generated preview is too large. Select a smaller contract document.");
                    entries.add(entry);
                }
            }
        }
        return List.copyOf(entries);
    }

    private Entry entry(String tenant, JsonNode document, String path, JsonNode item, String method) {
        JsonNode spec = item.path(method);
        String operationId = spec.path("operationId").textValue();
        String label = text(spec.path("summary"), 120);
        String displayId = text(spec.path("operationId"), 96);
        try {
            Checks.demand("get".equals(method), "Only GET operations approved as read-only in the registered catalog can be imported.");
            Checks.demand(spec.isObject() && !spec.has("$ref"), "The GET operation must be an inline operation object.");
            Checks.demand(Checks.name(operationId), "Use the registered operation key as operationId.");
            Definition definition = catalog.readDefinition(tenant, operationId);
            Checks.demand(definition != null, "No read-only operation with this key is registered for the tenant.");
            Checks.demand(!spec.has("requestBody"), "The registered GET operation does not accept a request body.");
            Tool tool = tool(document, item, spec, definition, assetBinding(path, definition), label);
            Draft draft = new Draft(definition.title(), "", "", List.of(tool));
            contracts.freeze(tenant, draft);
            Checks.demand(contracts.verifyFixture(tenant, draft).getFirst().passed(),
                    "The imported contract or its sample does not match the registered fixture.");
            return new Entry(method, path, displayId, label, tool, null);
        } catch (Problem problem) {
            return new Entry(method, path, displayId, label, null, problem.getMessage());
        }
    }

    private String assetBinding(String path, Definition definition) {
        if (definition.assetQuery() != null) {
            Checks.demand(definition.path().equals(path), "The path must match the registered route.");
            return "query:" + definition.assetQuery();
        }
        var asset = ASSET_PARAMETER.matcher(path);
        Checks.demand(asset.find(), "The path must contain one asset parameter.");
        String assetParameter = asset.group(1);
        Checks.demand(definition.path().equals(asset.replaceFirst("{asset}")), "The path must match the registered route.");
        return "path:" + assetParameter;
    }

    private Tool tool(JsonNode document, JsonNode item, JsonNode spec, Definition definition, String assetBinding, String label) {
        var input = schema();
        var sample = mapper.createObjectNode();
        Map<String, JsonNode> parameters = parameters(document, item.path("parameters"));
        parameters.putAll(parameters(document, spec.path("parameters")));
        Checks.demand(parameters.containsKey(assetBinding), "Declare the registered asset parameter in the OpenAPI document.");
        definition.query().keySet().forEach(name -> Checks.demand(parameters.containsKey("query:" + name),
                "The OpenAPI document is missing a registered query parameter."));
        for (var entry : parameters.entrySet()) {
            JsonNode parameter = entry.getValue();
            String location = parameter.path("in").textValue();
            String name = parameter.path("name").textValue();
            boolean asset = assetBinding.equals(entry.getKey());
            boolean required = flag(parameter, "required");
            String argument = asset ? "asset_id" : "query".equals(location) ? definition.query().get(name) : null;
            if (argument == null) {
                Checks.demand(!required && !"path".equals(location), "A required parameter has no registered request mapping.");
                continue;
            }
            String style = "path".equals(location) ? "simple" : "form";
            Checks.demand((!parameter.has("style") || style.equals(parameter.path("style").textValue()))
                    && !parameter.has("content") && !flag(parameter, "allowReserved"), "Unsupported parameter serialization.");
            JsonNode source = resolve(document, parameter.path("schema"), "schemas");
            ObjectNode property = scalar(source, "readOnly");
            if (asset) {
                Checks.demand(required && "string".equals(property.path("type").textValue()),
                        "The asset parameter must be a required string.");
                property.remove("default");
                sample.set(argument, definition.fixture().at(definition.output().getOrDefault("asset_id", "/asset_id")));
            } else if (required) {
                sample.set(argument, example(parameter, source));
                property.remove("default");
            }
            addProperty(input, argument, property, required);
        }
        ObjectNode output = output(document, spec, definition);
        return new Tool(definition.key(), label.isBlank() ? definition.title() : label,
                text(spec.path("description"), 600), definition.key(), input, output, sample);
    }

    private ObjectNode output(JsonNode document, JsonNode spec, Definition definition) {
        JsonNode response = resolve(document, spec.path("responses").path("200"), "responses");
        JsonNode root = response.path("content").path("application/json").path("schema");
        Checks.demand(!root.isMissingNode(), "Document the HTTP 200 application/json response schema.");
        ObjectNode output = schema();
        for (var mapping : new TreeMap<>(definition.output()).entrySet()) {
            JsonNode node = root;
            boolean required = true;
            for (String key : mapping.getValue().substring(1).split("/")) {
                node = resolve(document, node, "schemas");
                Checks.demand("object".equals(node.path("type").textValue()) && node.path("properties").isObject()
                                && node.properties().stream().allMatch(field -> OBJECT_KEYWORDS.contains(field.getKey()))
                                && !flag(node, "nullable") && !flag(node, "writeOnly"), "Unsupported response object schema.");
                Checks.demand(!node.has("required") || node.path("required").isArray(), "Response required fields must be an array.");
                required = required && Contracts.required(node, key);
                node = node.path("properties").path(key);
                Checks.demand(!node.isMissingNode(), "A registered output field is missing from the HTTP 200 response schema.");
            }
            ObjectNode property = scalar(resolve(document, node, "schemas"), "writeOnly");
            property.remove("default");
            addProperty(output, mapping.getKey(), property, required);
        }
        return output;
    }

    private Map<String, JsonNode> parameters(JsonNode document, JsonNode declarations) {
        var parameters = new LinkedHashMap<String, JsonNode>();
        if (!declarations.isMissingNode()) {
            Checks.demand(declarations.isArray() && declarations.size() <= 32, "A parameter list can contain up to 32 entries.");
        }
        for (JsonNode declaration : declarations) {
            JsonNode parameter = resolve(document, declaration, "parameters");
            String location = parameter.path("in").asText("");
            String name = parameter.path("name").textValue();
            Checks.demand(name != null && !name.isBlank() && Set.of("path", "query", "header", "cookie").contains(location),
                    "Each parameter needs a name and valid location.");
            Checks.demand(parameters.putIfAbsent(location + ':' + name, parameter) == null, "A parameter is declared more than once.");
        }
        return parameters;
    }

    private static JsonNode resolve(JsonNode document, JsonNode node, String category) {
        String prefix = "#/components/" + category + '/';
        var visited = new HashSet<String>();
        while (node.has("$ref")) {
            String ref = node.path("$ref").textValue();
            Checks.demand(ref != null && ref.startsWith(prefix) && ref.substring(prefix.length()).matches("[A-Za-z0-9._-]+")
                            && node.size() == 1, "Use a local " + category + " component reference without adjacent keywords.");
            Checks.demand(visited.size() < 8 && visited.add(ref), "The component reference is cyclic or too deep.");
            node = document.at(ref.substring(1));
            Checks.demand(!node.isMissingNode(), "The referenced component does not exist.");
        }
        return node;
    }

    private static ObjectNode scalar(JsonNode source, String forbiddenAccess) {
        Checks.demand(source.isObject() && !flag(source, "nullable") && !flag(source, forbiddenAccess),
                "A mapped field needs a supported non-null scalar schema.");
        ObjectNode field = (ObjectNode) source.deepCopy();
        field.remove(List.of("nullable", "readOnly", "writeOnly", "title", "example", "examples", "deprecated", "externalDocs"));
        return field;
    }

    private static JsonNode example(JsonNode parameter, JsonNode schema) {
        for (JsonNode value : List.of(parameter.path("example"), schema.path("example"), schema.path("default"), schema.path("enum").path(0))) {
            if (!value.isMissingNode()) {
                return value;
            }
        }
        throw Problem.invalid("Give each required mapped query parameter a scalar example, default, or enum.");
    }

    private ObjectNode schema() {
        ObjectNode schema = mapper.createObjectNode().put("type", "object").put("additionalProperties", false);
        schema.putObject("properties");
        schema.putArray("required");
        return schema;
    }

    private static void addProperty(ObjectNode schema, String name, ObjectNode value, boolean required) {
        var properties = (ObjectNode) schema.path("properties");
        Checks.demand(!properties.has(name), "Several parameters map to the same tool field.");
        properties.set(name, value);
        if (required) {
            schema.withArray("required").add(name);
        }
    }

    private static boolean flag(JsonNode node, String key) {
        JsonNode value = node.path(key);
        Checks.demand(value.isMissingNode() || value.isBoolean(), "A contract flag must be boolean.");
        return value.asBoolean(false);
    }

    private static String text(JsonNode node, int limit) {
        String text = node.isTextual() ? node.textValue() : "";
        if (text.length() <= limit) {
            return text;
        }
        return text.substring(0, Character.isHighSurrogate(text.charAt(limit - 1)) ? limit - 1 : limit);
    }
}
