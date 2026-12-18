package io.enterprisemcp.runtime;

import io.enterprisemcp.domain.Checks;
import io.enterprisemcp.domain.Models.RequestContext;
import io.enterprisemcp.domain.Models.Role;
import io.enterprisemcp.domain.Problem;
import io.enterprisemcp.runtime.OperationCatalog.ConnectionView;
import io.enterprisemcp.store.DatabaseDialect;
import io.enterprisemcp.store.PublisherStore;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class BusinessConnections {
    private static final State INITIAL = new State(true, 0);

    public record View(String key, String system, String systemName, String environment, boolean enabled, long epoch,
                       String accountMode) {}
    record State(boolean enabled, long epoch) {}

    private final OperationCatalog catalog;
    private final PublisherStore store;
    private final JdbcTemplate jdbc;
    private final DatabaseDialect database;

    BusinessConnections(OperationCatalog catalog, PublisherStore store, JdbcTemplate jdbc, DatabaseDialect database) {
        this.catalog = catalog;
        this.store = store;
        this.jdbc = jdbc;
        this.database = database;
    }

    public List<View> list(String tenant) {
        var declared = catalog.connections(tenant);
        if (declared.isEmpty()) {
            return List.of();
        }
        Map<String, State> states = new HashMap<>();
        jdbc.query("SELECT connection_key,enabled,epoch FROM emp_business_connection_state WHERE tenant=?", rows -> {
            states.put(rows.getString("connection_key"), new State(rows.getBoolean("enabled"), rows.getLong("epoch")));
        }, tenant);
        return declared.stream().map(item -> view(item, states.getOrDefault(item.ref().key(), INITIAL))).toList();
    }

    @Transactional
    public View setEnabled(RequestContext request, String key, Boolean enabled, Long expectedEpoch) {
        request.actor().require(Role.REVIEWER);
        Checks.demand(enabled != null && expectedEpoch != null && expectedEpoch >= 0,
                "Supply the desired state and the connection epoch.");
        String tenant = request.actor().tenant();
        ConnectionView connection = catalog.connection(tenant, key);
        State current = state(tenant, key, true);
        if (current.epoch() != expectedEpoch) {
            throw Problem.conflict("The connection changed. Reload before retrying.");
        }
        if (current.enabled() == enabled) {
            return view(connection, current);
        }
        jdbc.update("UPDATE emp_business_connection_state SET enabled=?,epoch=epoch+1 WHERE tenant=? AND connection_key=?",
                enabled, tenant, key);
        store.audit(request, null, null, enabled ? "CONNECTION_ENABLE" : "CONNECTION_SUSPEND", key, "OK", 0);
        return view(connection, new State(enabled, current.epoch() + 1));
    }

    State state(String tenant, String key, boolean lock) {
        if (key == null) {
            return INITIAL;
        }
        // Materialize the row before taking a lock so a concurrent pause and write admission share one row.
        if (lock) {
            jdbc.update("""
                    INSERT INTO emp_business_connection_state(tenant,connection_key) VALUES(?,?)
                    """ + database.ignoreDuplicate("tenant,connection_key", "connection_key"), tenant, key);
        }
        return jdbc.query("SELECT enabled,epoch FROM emp_business_connection_state WHERE tenant=? AND connection_key=?"
                        + (lock ? database.forUpdate() : ""),
                (rs, row) -> new State(rs.getBoolean("enabled"), rs.getLong("epoch")), tenant, key)
                .stream().findFirst().orElse(INITIAL);
    }

    private static View view(ConnectionView connection, State state) {
        var ref = connection.ref();
        return new View(ref.key(), ref.system(), connection.systemName(), ref.environment().name(), state.enabled(), state.epoch(),
                ref.delegated() ? "EMPLOYEE_DELEGATION" : "SERVICE_ACCOUNT");
    }
}
