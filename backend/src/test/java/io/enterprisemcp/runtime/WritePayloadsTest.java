package io.enterprisemcp.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.enterprisemcp.config.JsonSupport;
import io.enterprisemcp.domain.Checks;
import io.enterprisemcp.domain.Problem;
import io.enterprisemcp.security.Credentials;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class WritePayloadsTest {
    @Test
    void operationIdentitySurvivesAProcessRestartAndPayloadsAreBoundToOneRequest() {
        String key = Credentials.base64(new byte[32]);
        var mapper = new ObjectMapper();
        var json = new JsonSupport(mapper);
        var first = new WritePayloads(json, true, key);
        var restarted = new WritePayloads(json, true, key);
        String requestKey = UUID.randomUUID().toString();
        String id = first.operationId("acme", "service", "agent", requestKey);
        assertThat(Checks.uuid(id)).isTrue();
        assertThat(restarted.operationId("acme", "service", "agent", requestKey)).isEqualTo(id);
        assertThat(restarted.operationId("nova", "service", "agent", requestKey)).isNotEqualTo(id);
        var data = mapper.createObjectNode().put("note", "Test value");
        byte[] sealed = first.seal("acme", "service", id, "arguments", data);
        assertThat(restarted.open("acme", "service", id, "arguments", sealed)).isEqualTo(data);
        assertThatThrownBy(() -> restarted.open("acme", "service", id, "result", sealed)).isInstanceOf(Problem.class);
    }
}
