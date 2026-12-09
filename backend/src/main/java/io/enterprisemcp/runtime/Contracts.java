package io.enterprisemcp.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.BooleanNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.enterprisemcp.domain.Checks;
import io.enterprisemcp.domain.Problem;
import java.math.BigDecimal;
import java.util.HashSet;
import java.util.Set;

public final class Contracts {
    private static final String DIALECT = "https://json-schema.org/draft/2020-12/schema";
    private static final Set<String> ROOT = Set.of("$schema", "type", "properties", "required", "additionalProperties");
    private static final Set<String> BASIC = Set.of("type", "description", "enum", "default");
    private static final Set<String> STRING = Set.of("minLength", "maxLength");
    private static final Set<String> NUMBER = Set.of("minimum", "maximum");
    private static final Set<String> ARRAY = Set.of("type", "items", "maxItems", "description");
    private static final BigDecimal BOUND = new BigDecimal("1000000000000");

    private Contracts() {}

    public static void check(JsonNode schema, String label) {
        checkObject(schema, label, false);
    }

    static void checkOutput(JsonNode schema, String label) {
        checkObject(schema, label, true);
    }

    private static void checkObject(JsonNode schema, String label, boolean allowArrays) {
        Checks.demand(schema != null && schema.isObject() && "object".equals(schema.path("type").textValue())
                && schema.path("properties").isObject() && schema.path("properties").size() <= 24
                && schema.path("additionalProperties").isBoolean() && !schema.path("additionalProperties").booleanValue(),
                label + " must be an object schema with explicit properties and additionalProperties=false.");
        Checks.demand(!schema.has("$schema") || DIALECT.equals(schema.path("$schema").textValue()), label + " has an unsupported dialect.");
        schema.fieldNames().forEachRemaining(field -> Checks.demand(ROOT.contains(field), label + " has an unsupported root keyword."));
        JsonNode properties = schema.get("properties");
        properties.properties().forEach(field -> {
            Checks.demand(Checks.name(field.getKey()), label + " contains an invalid property name.");
            JsonNode value = field.getValue();
            if (allowArrays && "array".equals(value.path("type").textValue())) {
                checkRows(value, label);
            } else {
                checkScalar(value, label);
            }
        });
        if (schema.has("required")) {
            JsonNode required = schema.get("required");
            Checks.demand(required.isArray() && required.size() <= properties.size(), label + " has an invalid required list.");
            Set<String> keys = new HashSet<>();
            required.forEach(item -> Checks.demand(item.isTextual() && properties.has(item.textValue()) && keys.add(item.textValue()),
                    label + " has an unknown or repeated required field."));
        }
    }

    private static void checkRows(JsonNode schema, String label) {
        schema.fieldNames().forEachRemaining(field -> Checks.demand(ARRAY.contains(field),
                label + " contains an unsupported array keyword."));
        JsonNode max = schema.path("maxItems");
        Checks.demand(max.isIntegralNumber() && max.canConvertToInt() && max.intValue() >= 1 && max.intValue() <= 10,
                label + " arrays require a maxItems from 1 to 10.");
        checkDescription(schema, label);
        check(schema.get("items"), label + " array items");
    }

    private static void checkScalar(JsonNode schema, String label) {
        String type = schema.path("type").asText("");
        Checks.demand(schema.isObject() && Set.of("string", "boolean", "number", "integer").contains(type),
                label + " only supports scalar properties.");
        Set<String> constraints = "string".equals(type) ? STRING : "boolean".equals(type) ? Set.of() : NUMBER;
        schema.fieldNames().forEachRemaining(field -> Checks.demand(BASIC.contains(field) || constraints.contains(field),
                label + " contains an unsupported property keyword."));
        checkDescription(schema, label);
        if ("string".equals(type)) {
            int min = length(schema, "minLength", 0);
            int max = length(schema, "maxLength", 256);
            Checks.demand(min <= max, label + " has inconsistent string bounds.");
        } else if (constraints.equals(NUMBER)) {
            BigDecimal min = bound(schema, "minimum", BOUND.negate());
            BigDecimal max = bound(schema, "maximum", BOUND);
            Checks.demand(min.compareTo(max) <= 0, label + " has inconsistent numeric bounds.");
        }
        if (schema.has("enum")) {
            JsonNode values = schema.get("enum");
            Checks.demand(values.isArray() && !values.isEmpty() && values.size() <= 32, label + " has an invalid enum.");
            Set<JsonNode> unique = new HashSet<>();
            values.forEach(value -> Checks.demand(fitsScalar(schema, value) && unique.add(value),
                    label + " has a repeated or invalid enum value."));
        }
        Checks.demand(!schema.has("default") || conformsScalar(schema, schema.get("default")), label + " has an invalid default.");
    }

    private static void checkDescription(JsonNode schema, String label) {
        Checks.demand(!schema.has("description") || (schema.get("description").isTextual()
                && schema.get("description").textValue().length() <= 400), label + " has an invalid property description.");
    }

    private static int length(JsonNode schema, String name, int fallback) {
        JsonNode value = schema.get(name);
        if (value == null) {
            return fallback;
        }
        Checks.demand(value.isIntegralNumber() && value.canConvertToInt() && value.intValue() >= 0
                && value.intValue() <= 256, "Invalid string bound.");
        return value.intValue();
    }

    private static BigDecimal bound(JsonNode schema, String name, BigDecimal fallback) {
        JsonNode value = schema.get(name);
        if (value == null) {
            return fallback;
        }
        Checks.demand(validNumber(value), "Invalid numeric bound.");
        return value.decimalValue();
    }

    private static boolean validNumber(JsonNode value) {
        if (!value.isNumber() || (value.isFloatingPointNumber() && !Double.isFinite(value.doubleValue()))) {
            return false;
        }
        BigDecimal number = value.decimalValue();
        return number.abs().compareTo(BOUND) <= 0 && number.scale() <= 12 && number.scale() >= -12;
    }

    private static boolean fitsScalar(JsonNode schema, JsonNode value) {
        return switch (schema.get("type").textValue()) {
            case "string" -> {
                if (!value.isTextual()) {
                    yield false;
                }
                String text = value.textValue();
                int size = text.codePointCount(0, text.length());
                yield size >= schema.path("minLength").asInt(0) && size <= schema.path("maxLength").asInt(256);
            }
            case "boolean" -> value.isBoolean();
            case "integer", "number" -> validNumber(value)
                    && (!"integer".equals(schema.get("type").textValue()) || value.decimalValue().stripTrailingZeros().scale() <= 0)
                    && value.decimalValue().compareTo(bound(schema, "minimum", BOUND.negate())) >= 0
                    && value.decimalValue().compareTo(bound(schema, "maximum", BOUND)) <= 0;
            default -> false;
        };
    }

    private static boolean conformsScalar(JsonNode schema, JsonNode value) {
        if (!fitsScalar(schema, value)) {
            return false;
        }
        JsonNode values = schema.get("enum");
        if (values == null) {
            return true;
        }
        for (JsonNode candidate : values) {
            if (candidate.equals(value) || (value.isNumber() && candidate.decimalValue().compareTo(value.decimalValue()) == 0)) {
                return true;
            }
        }
        return false;
    }

    public static boolean conforms(JsonNode schema, JsonNode value) {
        return conformsObject(schema, value, false);
    }

    static boolean conformsOutput(JsonNode schema, JsonNode value) {
        return conformsObject(schema, value, true);
    }

    private static boolean conformsObject(JsonNode schema, JsonNode value, boolean allowArrays) {
        if (value == null || !value.isObject()) {
            return false;
        }
        JsonNode properties = schema.get("properties");
        for (var field : value.properties()) {
            JsonNode definition = properties.get(field.getKey());
            if (definition == null || !conformsField(definition, field.getValue(), allowArrays)) {
                return false;
            }
        }
        for (JsonNode required : schema.path("required")) {
            if (!value.has(required.textValue())) {
                return false;
            }
        }
        return true;
    }

    private static boolean conformsField(JsonNode schema, JsonNode value, boolean allowArrays) {
        if (!allowArrays || !"array".equals(schema.path("type").textValue())) {
            return conformsScalar(schema, value);
        }
        if (!value.isArray() || value.size() > schema.path("maxItems").intValue()) {
            return false;
        }
        for (JsonNode row : value) {
            if (!conforms(schema.get("items"), row)) return false;
        }
        return true;
    }

    public static ObjectNode normalize(JsonNode schema, JsonNode input) {
        if (!(input instanceof ObjectNode object)) {
            throw Problem.input();
        }
        ObjectNode normalized = object.deepCopy();
        schema.get("properties").properties().forEach(field -> {
            if (!normalized.has(field.getKey()) && field.getValue().has("default")) {
                normalized.set(field.getKey(), field.getValue().get("default"));
            }
        });
        if (!conforms(schema, normalized)) {
            throw Problem.input();
        }
        return normalized;
    }

    static boolean includesScalarValues(JsonNode accepting, JsonNode offered) {
        if (offered.has("enum")) {
            for (JsonNode value : offered.get("enum")) {
                if (!conformsScalar(accepting, value)) return false;
            }
            return true;
        }
        String type = offered.path("type").textValue();
        if ("boolean".equals(type)) {
            return conformsScalar(accepting, BooleanNode.FALSE) && conformsScalar(accepting, BooleanNode.TRUE);
        }
        if (accepting.has("enum")) return false;
        String acceptedType = accepting.path("type").textValue();
        if (!type.equals(acceptedType) && !("integer".equals(type) && "number".equals(acceptedType))) {
            return false;
        }
        if ("string".equals(type)) {
            return accepting.path("minLength").asInt(0) <= offered.path("minLength").asInt(0)
                    && accepting.path("maxLength").asInt(256) >= offered.path("maxLength").asInt(256);
        }
        return bound(accepting, "minimum", BOUND.negate()).compareTo(bound(offered, "minimum", BOUND.negate())) <= 0
                && bound(accepting, "maximum", BOUND).compareTo(bound(offered, "maximum", BOUND)) >= 0;
    }

    static boolean includesOutputValues(JsonNode accepting, JsonNode offered) {
        boolean acceptsRows = "array".equals(accepting.path("type").textValue());
        boolean offersRows = "array".equals(offered.path("type").textValue());
        if (!acceptsRows && !offersRows) return includesScalarValues(accepting, offered);
        if (!(acceptsRows && offersRows) || accepting.path("maxItems").intValue() < offered.path("maxItems").intValue()) {
            return false;
        }
        JsonNode acceptingRow = accepting.path("items");
        JsonNode offeredRow = offered.path("items");
        for (JsonNode field : acceptingRow.path("required")) {
            if (!required(offeredRow, field.textValue())) return false;
        }
        for (var field : offeredRow.path("properties").properties()) {
            JsonNode accepted = acceptingRow.path("properties").get(field.getKey());
            if (accepted == null || !includesScalarValues(accepted, field.getValue())) return false;
        }
        return true;
    }

    static boolean required(JsonNode schema, String field) {
        for (JsonNode value : schema.path("required")) {
            if (field.equals(value.textValue())) {
                return true;
            }
        }
        return false;
    }
}
