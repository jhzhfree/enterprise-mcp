package io.enterprisemcp.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.enterprisemcp.config.JsonSupport;
import io.enterprisemcp.domain.Checks;
import io.enterprisemcp.domain.Models.Actor;
import io.enterprisemcp.domain.Problem;
import io.enterprisemcp.runtime.OperationCatalog.Operation;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.classic.methods.HttpPost;
import org.apache.hc.client5.http.classic.methods.HttpUriRequestBase;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.io.entity.StringEntity;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.net.URIBuilder;
import org.apache.hc.core5.util.Timeout;
import org.springframework.stereotype.Component;

@Component
public class RestExecutor {
    private static final int RESPONSE_BYTES = 128 * 1024;
    private final ObjectMapper mapper;
    private final JsonSupport json;
    private final Map<String, CloseableHttpClient> clients = new ConcurrentHashMap<>();
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();

    public RestExecutor(ObjectMapper mapper, JsonSupport json) {
        this.mapper = mapper;
        this.json = json;
    }

    public URI target(Operation operation, JsonNode arguments) {
        String asset = arguments.path("asset_id").asText(null);
        if (!arguments.path("asset_id").isTextual() || !Checks.asset(asset)) {
            throw Problem.input();
        }
        URIBuilder uri = new URIBuilder(operation.origin())
                .setPath(operation.definition().path().replace("{asset}", asset));
        if (operation.definition().assetQuery() != null) {
            uri.addParameter(operation.definition().assetQuery(), asset);
        }
        operation.definition().query().forEach((parameter, argument) -> {
            JsonNode value = arguments.get(argument);
            if (value != null) {
                if (!(value.isTextual() || value.isBoolean() || value.isNumber()) || value.asText().length() > 256) {
                    throw Problem.input();
                }
                uri.addParameter(parameter, value.asText());
            }
        });
        try {
            return uri.build();
        } catch (URISyntaxException e) {
            throw Problem.input();
        }
    }

    JsonNode execute(Operation operation, Actor actor, JsonNode arguments, JsonNode outputSchema,
                     EmployeeAccounts.Execution execution) {
        if (operation.definition().writes()) {
            throw new IllegalStateException("Write operations must use the approval ledger");
        }
        return exchange(operation, actor, arguments, outputSchema, new HttpGet(target(operation, arguments)), null, null, execution);
    }

    JsonNode executeApproved(Operation operation, Actor actor, JsonNode arguments, JsonNode outputSchema, String operationId,
                             EmployeeAccounts.Execution execution) {
        if (!operation.definition().writes() || !Checks.uuid(operationId)) {
            throw new IllegalStateException("A reserved write request is required");
        }
        HttpPost request = new HttpPost(target(operation, arguments));
        String payload = json.write(requestBody(operation, arguments));
        request.setEntity(new StringEntity(payload, ContentType.APPLICATION_JSON));
        request.setHeader("Idempotency-Key", operationId);
        return exchange(operation, actor, arguments, outputSchema, request, operationId,
                IdentityAssertion.bodyHash(payload.getBytes(java.nio.charset.StandardCharsets.UTF_8)), execution);
    }

    JsonNode requestBody(Operation operation, JsonNode arguments) {
        var body = mapper.createObjectNode();
        operation.definition().body().forEach((field, argument) -> {
            JsonNode value = arguments.get(argument);
            if (value != null) {
                body.set(field, value);
            }
        });
        return body;
    }

    private JsonNode exchange(Operation operation, Actor actor, JsonNode arguments, JsonNode outputSchema,
                              HttpUriRequestBase request, String operationId, String bodySha256, EmployeeAccounts.Execution execution) {
        if (operation.delegated() != (execution != null)) {
            throw new IllegalStateException("The execution account must match the published connection policy");
        }
        request.setHeader("Accept", "application/json");
        request.setHeader(IdentityAssertion.HEADER, IdentityAssertion.sign(json, operation.assertionKey(), actor,
                operation.definition().key(), arguments.get("asset_id").textValue(), operationId, bodySha256,
                execution == null ? null : execution.account()));
        String credential = execution == null ? operation.serviceCredential() : execution.bearer();
        if (credential != null) {
            request.setHeader("Authorization", "Bearer " + credential);
        }
        var client = clients.computeIfAbsent(operation.definition().key(), key -> createClient(operation));
        var pending = workers.submit(() -> client.execute(request, response -> {
            int status = response.getCode();
            if (status == 403 || status == 404) {
                throw new Problem(404, "ASSET_UNAVAILABLE", "The requested asset is unavailable.");
            }
            if ((status != 200 && (operationId == null || status != 201)) || response.getEntity() == null) {
                throw upstream("UPSTREAM_UNAVAILABLE");
            }
            try (var input = response.getEntity().getContent()) {
                byte[] body = input.readNBytes(RESPONSE_BYTES + 1);
                if (body.length > RESPONSE_BYTES) {
                    request.cancel();
                    throw upstream("INVALID_UPSTREAM_RESULT");
                }
                return project(operation, mapper.readTree(body), outputSchema, arguments.get("asset_id").textValue());
            }
        }));
        try {
            return pending.get(operation.definition().timeoutMs(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            request.cancel();
            pending.cancel(true);
            throw upstream("UPSTREAM_TIMEOUT");
        } catch (InterruptedException e) {
            request.cancel();
            pending.cancel(true);
            Thread.currentThread().interrupt();
            throw upstream("UPSTREAM_UNAVAILABLE");
        } catch (ExecutionException e) {
            if (e.getCause() instanceof Problem problem) {
                throw problem;
            }
            throw upstream("UPSTREAM_UNAVAILABLE");
        }
    }

    public JsonNode project(Operation operation, JsonNode raw, JsonNode outputSchema, String asset) {
        var result = mapper.createObjectNode();
        if (raw == null || !raw.isObject()) {
            throw upstream("INVALID_UPSTREAM_RESULT");
        }
        for (var entry : outputSchema.path("properties").properties()) {
            String field = entry.getKey();
            String pointer = operation.definition().output().get(field);
            if (pointer == null) {
                throw upstream("INVALID_UPSTREAM_RESULT");
            }
            JsonNode value = raw.at(pointer);
            if (!value.isMissingNode() && "array".equals(entry.getValue().path("type").textValue())) {
                projectRows(result, field, value, entry.getValue(), operation.definition().rowFields(field));
            } else {
                projectScalar(result, field, value);
            }
        }
        if (!asset.equals(result.path("asset_id").textValue()) || !Contracts.conformsOutput(outputSchema, result)
                || json.write(result).length() > 8192) {
            throw upstream("INVALID_UPSTREAM_RESULT");
        }
        return result;
    }

    private static void projectRows(ObjectNode result, String field, JsonNode value, JsonNode schema,
                                    Map<String, String> mapping) {
        if (!value.isArray() || value.size() > schema.path("maxItems").intValue() || mapping.isEmpty()) {
            throw upstream("INVALID_UPSTREAM_RESULT");
        }
        var rows = result.putArray(field);
        for (JsonNode item : value) {
            if (!item.isObject()) throw upstream("INVALID_UPSTREAM_RESULT");
            var row = rows.addObject();
            schema.path("items").path("properties").fieldNames().forEachRemaining(name -> {
                String pointer = mapping.get(name);
                if (pointer == null) throw upstream("INVALID_UPSTREAM_RESULT");
                projectScalar(row, name, item.at(pointer));
            });
        }
    }

    private static void projectScalar(ObjectNode output, String field, JsonNode value) {
        if (value.isTextual() || value.isNumber() || value.isBoolean()) {
            output.set(field, value);
        } else if (!value.isMissingNode()) {
            throw upstream("INVALID_UPSTREAM_RESULT");
        }
    }

    private CloseableHttpClient createClient(Operation operation) {
        var timeout = Timeout.ofMilliseconds(operation.definition().timeoutMs());
        var manager = PoolingHttpClientConnectionManagerBuilder.create()
                .setDnsResolver(new PinnedResolver(operation.origin().getHost(), operation.address()))
                .setMaxConnTotal(16)
                .setMaxConnPerRoute(16)
                .setDefaultConnectionConfig(ConnectionConfig.custom().setConnectTimeout(timeout).setSocketTimeout(timeout).build())
                .build();
        return HttpClients.custom().setConnectionManager(manager)
                .setDefaultRequestConfig(RequestConfig.custom().setConnectionRequestTimeout(timeout).setResponseTimeout(timeout).build())
                .disableRedirectHandling().disableAutomaticRetries().disableContentCompression().disableCookieManagement()
                .build();
    }

    private record PinnedResolver(String host, InetAddress address) implements DnsResolver {
        @Override
        public InetAddress[] resolve(String name) throws UnknownHostException {
            requireHost(name);
            return new InetAddress[]{address};
        }

        @Override
        public String resolveCanonicalHostname(String name) throws UnknownHostException {
            requireHost(name);
            return host;
        }

        private void requireHost(String name) throws UnknownHostException {
            if (!host.equalsIgnoreCase(name)) {
                throw new UnknownHostException("Unregistered host");
            }
        }
    }

    private static Problem upstream(String code) {
        return new Problem(502, code, "The upstream operation could not return a valid result.");
    }

    @PreDestroy
    public void close() throws IOException {
        workers.shutdownNow();
        for (CloseableHttpClient client : clients.values()) {
            client.close();
        }
    }
}
