package io.enterprisemcp.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import io.enterprisemcp.config.JsonSupport;
import io.enterprisemcp.domain.Checks;
import io.enterprisemcp.domain.Models.*;
import io.enterprisemcp.domain.Problem;
import io.enterprisemcp.runtime.OperationCatalog.Operation;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

@Component
public class CapabilityContracts {
    private static final String TEMPLATE_ARGUMENT = "{asset_id}";
    private static final Pattern URI_PREFIX = Pattern.compile("[a-z][a-z0-9+.-]{1,24}://[a-z][a-z0-9-]{1,40}(?:/[a-zA-Z0-9_-]{1,64})*");
    private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{([a-z][a-z0-9_]{1,63})}");
    private final OperationCatalog catalog;
    private final RestExecutor rest;
    private final JsonSupport json;
    private final BusinessConnections connections;

    public CapabilityContracts(OperationCatalog catalog, RestExecutor rest, JsonSupport json, BusinessConnections connections) {
        this.catalog = catalog;
        this.rest = rest;
        this.json = json;
        this.connections = connections;
    }

    public Manifest freeze(String tenant, Draft draft) {
        Checks.text(draft.name(), 120, "Service name");
        Checks.optionalText(draft.description(), 400, "Service description");
        Checks.optionalText(draft.instructions(), 2400, "Service instructions");
        Checks.demand(draft.capabilities() != null && draft.capabilities().size() <= 100,
                "A service can contain up to 100 capabilities.");
        Map<String, String> fingerprints = new HashMap<>();
        Set<CapabilityRef> unique = new HashSet<>();
        List<Resource> resources = new ArrayList<>();
        List<Template> templates = new ArrayList<>();
        for (Capability capability : draft.capabilities()) {
            Checks.demand(capability != null && unique.add(new CapabilityRef(capability.kind(), capability.key())),
                    "Capability keys must be unique within their kind.");
            Checks.text(capability.title(), 120, "Capability title");
            Checks.optionalText(capability.description(), 600, "Capability description");
            switch (capability) {
                case Tool tool -> {
                    Checks.demand(Checks.name(tool.key()), "Invalid tool name.");
                    Operation operation = catalog.find(tenant, tool.operation());
                    validateTool(tool, operation);
                    fingerprints.put(tool.operation(), operation.fingerprint());
                }
                case Resource resource -> {
                    Checks.demand(uri(resource.key()), "Invalid resource URI.");
                    Checks.text(resource.text(), 8192, "Resource text");
                    resources.add(resource);
                }
                case Template template -> {
                    Checks.demand(templateUri(template.key()) && Checks.asset(template.sampleAsset()),
                            "A resource template needs a valid URI ending with /{asset_id} and a sample asset.");
                    Operation operation = catalog.find(tenant, template.operation());
                    Checks.demand(!operation.definition().writes(), "Resource templates require a read-only operation.");
                    validateOutput(template.outputSchema(), operation);
                    fingerprints.put(template.operation(), operation.fingerprint());
                    templates.add(template);
                }
                case Prompt prompt -> validatePrompt(prompt);
            }
        }
        for (Resource resource : resources) {
            Checks.demand(templates.stream().noneMatch(template -> assetFrom(template, resource.key()) != null),
                    "A static resource URI overlaps a resource template.");
        }
        Draft normalized = new Draft(draft.name(), draft.description() == null ? "" : draft.description(),
                draft.instructions() == null ? "" : draft.instructions(), List.copyOf(draft.capabilities()));
        Checks.demand(json.write(normalized).length() <= 192_000, "The combined draft is too large.");
        return new Manifest(normalized, Map.copyOf(fingerprints));
    }

    public void requireCurrentOperations(String tenant, Manifest manifest) {
        manifest.operationFingerprints().forEach((key, fingerprint) -> {
            if (!catalog.matches(tenant, key, fingerprint)) {
                throw Problem.conflict("A registered operation changed. Revalidate and publish a new candidate.");
            }
        });
    }

    public boolean writes(String tenant, Capability capability) {
        return capability instanceof Tool tool && catalog.writes(tenant, tool.operation());
    }

    public record Permissions(Scope scope, boolean operationAvailable) {
        public boolean discover() { return operationAvailable && scope != null && scope.discover(); }
        public boolean use() { return operationAvailable && scope != null && scope.use(); }
    }

    public Permissions permissions(String tenant, Manifest manifest, Capability capability, Scope scope) {
        return new Permissions(scope, operationAvailable(tenant, manifest, capability));
    }

    public boolean operationAvailable(String tenant, Manifest manifest, Capability capability) {
        if (!bindingAvailable(tenant, manifest, capability)) {
            return false;
        }
        String connection = connectionKey(tenant, capability);
        return connection == null || connections.state(tenant, connection, false).enabled();
    }

    boolean bindingAvailable(String tenant, Manifest manifest, Capability capability) {
        return switch (capability) {
            case Tool tool -> catalog.matches(tenant, tool.operation(), manifest.operationFingerprints().get(tool.operation()));
            case Template template -> catalog.matches(tenant, template.operation(), manifest.operationFingerprints().get(template.operation()));
            default -> true;
        };
    }

    String connectionKey(String tenant, Capability capability) {
        return switch (capability) {
            case Tool tool -> catalog.connectionKey(tenant, tool.operation());
            case Template template -> catalog.connectionKey(tenant, template.operation());
            default -> null;
        };
    }

    public List<TestCase> verifyFixture(String tenant, Draft draft) {
        return draft.capabilities().stream().map(capability -> {
            try {
                switch (capability) {
                    case Tool tool -> {
                        Operation operation = catalog.find(tenant, tool.operation());
                        JsonNode args = Contracts.normalize(tool.inputSchema(), tool.sampleArguments());
                        rest.target(operation, args);
                        if (operation.definition().writes()) {
                            Checks.demand(Checks.uuid(args.path("request_key").textValue()), "Write sample request_key must be a UUID.");
                            rest.requestBody(operation, args);
                        }
                        rest.project(operation, operation.definition().fixture(), tool.outputSchema(),
                                args.path("asset_id").textValue());
                    }
                    case Template template -> {
                        Operation operation = catalog.find(tenant, template.operation());
                        rest.target(operation, assetArguments(template.sampleAsset()));
                        rest.project(operation, operation.definition().fixture(), template.outputSchema(), template.sampleAsset());
                    }
                    case Prompt prompt -> {
                        Map<String, String> arguments = new HashMap<>();
                        prompt.arguments().forEach(arg -> arguments.put(arg.name(), "sample"));
                        render(prompt, arguments);
                    }
                    case Resource resource -> Checks.text(resource.text(), 8192, "Resource text");
                }
                return new TestCase(capability.kind(), capability.key(), true, "OK");
            } catch (Problem failure) {
                return new TestCase(capability.kind(), capability.key(), false, failure.code());
            }
        }).toList();
    }

    private void validateTool(Tool tool, Operation operation) {
        Contracts.check(tool.inputSchema(), "inputSchema");
        JsonNode fields = tool.inputSchema().get("properties");
        Checks.demand("string".equals(fields.path("asset_id").path("type").textValue())
                && Contracts.required(tool.inputSchema(), "asset_id") && !fields.path("asset_id").has("default"),
                "Tools require an explicit string asset_id.");
        Set<String> mapped = new HashSet<>(operation.definition().query().values());
        mapped.add("asset_id");
        if (operation.definition().writes()) {
            mapped.add("request_key");
            mapped.addAll(operation.definition().body().values());
            Checks.demand("string".equals(fields.path("request_key").path("type").textValue())
                    && Contracts.required(tool.inputSchema(), "request_key") && !fields.path("request_key").has("default"),
                    "Approved writes require an explicit string request_key.");
            for (String argument : operation.definition().body().values()) {
                Checks.demand(fields.has(argument) && Contracts.required(tool.inputSchema(), argument),
                        "Approved writes require every configured body argument.");
            }
        }
        fields.fieldNames().forEachRemaining(field -> Checks.demand(mapped.contains(field),
                "An input property is missing a registered request mapping."));
        Checks.demand(tool.sampleArguments() != null && tool.sampleArguments().isObject(), "Tool sample arguments are required.");
        validateOutput(tool.outputSchema(), operation);
    }

    private void validateOutput(JsonNode schema, Operation operation) {
        Contracts.checkOutput(schema, "outputSchema");
        JsonNode fields = schema.get("properties");
        for (var field : fields.properties()) {
            Checks.demand(operation.definition().output().containsKey(field.getKey()),
                    "An output property is outside the operation's allowlist.");
            var rowFields = operation.definition().rowFields(field.getKey());
            if ("array".equals(field.getValue().path("type").textValue())) {
                Checks.demand(!rowFields.isEmpty() && field.getValue().path("items").path("properties").properties().stream()
                        .allMatch(item -> rowFields.containsKey(item.getKey())),
                        "An output array requires an allowlist for its item properties.");
            } else {
                Checks.demand(rowFields.isEmpty(), "An operation row output requires an array schema.");
            }
        }
        Checks.demand("string".equals(fields.path("asset_id").path("type").textValue()) && Contracts.required(schema, "asset_id"),
                "Operation output requires a string asset_id.");
    }

    private void validatePrompt(Prompt prompt) {
        Checks.demand(Checks.name(prompt.key()), "Invalid prompt name.");
        Checks.text(prompt.message(), 4096, "Prompt message");
        Checks.demand(prompt.arguments() != null && prompt.arguments().size() <= 12, "A prompt can have up to 12 arguments.");
        Set<String> names = new HashSet<>();
        for (PromptArgument argument : prompt.arguments()) {
            Checks.demand(argument != null && Checks.name(argument.name()) && names.add(argument.name()), "Invalid prompt argument.");
            Checks.optionalText(argument.description(), 240, "Prompt argument description");
        }
        Matcher matcher = PLACEHOLDER.matcher(prompt.message());
        while (matcher.find()) {
            Checks.demand(names.contains(matcher.group(1)), "The template references an undeclared prompt argument.");
        }
        Checks.demand(!PLACEHOLDER.matcher(prompt.message()).replaceAll("").contains("${"), "Invalid prompt interpolation.");
    }

    public static String render(Prompt prompt, Map<String, String> arguments) {
        Set<String> known = new HashSet<>();
        for (PromptArgument arg : prompt.arguments()) {
            known.add(arg.name());
            String value = arguments.get(arg.name());
            if ((arg.required() && (value == null || value.isBlank())) || (value != null && value.length() > 256)) {
                throw Problem.input();
            }
        }
        if (!known.containsAll(arguments.keySet())) {
            throw Problem.input();
        }
        Matcher matcher = PLACEHOLDER.matcher(prompt.message());
        String rendered = matcher.replaceAll(match -> Matcher.quoteReplacement(arguments.getOrDefault(match.group(1), "")));
        if (rendered.length() > 8192) {
            throw Problem.input();
        }
        return rendered;
    }

    public static JsonNode assetArguments(String asset) {
        return JsonNodeFactory.instance.objectNode().put("asset_id", asset);
    }

    public static String assetFrom(Template template, String uri) {
        String prefix = template.key().substring(0, template.key().length() - TEMPLATE_ARGUMENT.length());
        if (!uri.startsWith(prefix)) {
            return null;
        }
        String asset = uri.substring(prefix.length());
        return Checks.asset(asset) ? asset : null;
    }

    private static boolean uri(String value) {
        return value != null && value.length() <= 200 && URI_PREFIX.matcher(value).matches();
    }

    private static boolean templateUri(String value) {
        return value != null && value.endsWith("/" + TEMPLATE_ARGUMENT)
                && uri(value.substring(0, value.length() - TEMPLATE_ARGUMENT.length() - 1));
    }
}
