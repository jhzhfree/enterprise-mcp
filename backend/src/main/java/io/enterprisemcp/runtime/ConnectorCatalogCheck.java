package io.enterprisemcp.runtime;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.enterprisemcp.config.JsonSupport;
import io.enterprisemcp.domain.Checks;
import io.enterprisemcp.domain.ConnectorCatalogReport;
import io.enterprisemcp.domain.ConnectorCatalogReport.Change;
import io.enterprisemcp.domain.ConnectorCatalogReport.Entry;
import io.enterprisemcp.domain.ConnectorCatalogReport.Issue;
import io.enterprisemcp.domain.ConnectorCatalogReport.State;
import io.enterprisemcp.domain.Problem;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.boot.env.ConfigTreePropertySource;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.StandardEnvironment;

/** Offline entry point for checking the connector catalog used at startup. */
public final class ConnectorCatalogCheck {
    private static final Set<String> OPTIONS = Set.of("catalog", "baseline", "secrets-dir", "writes", "baseline-writes");
    private static final String HELP = """
            java -jar enterprise-mcp.jar check-connectors [--catalog=FILE] [--baseline=FILE]
                [--secrets-dir=DIRECTORY] [--writes=true|false] [--baseline-writes=true|false]
            Defaults use EMP_CONNECTORS_FILE, EMP_ENABLE_WRITES and the mounted /run/secrets directory.
            The JSON report uses exit code 0 for a valid check and 1 for configuration errors.
            """;

    private record Scan(List<Entry> operations, List<Issue> issues) {
        Map<String, Entry> enabled() {
            return operations.stream().filter(entry -> entry.state() == State.CHECKED)
                    .collect(Collectors.toMap(Entry::key, entry -> entry));
        }
    }
    private final ConfigurableEnvironment environment;
    private final ObjectMapper mapper = new ObjectMapper().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
    private final JsonSupport json = new JsonSupport(mapper);

    private ConnectorCatalogCheck(ConfigurableEnvironment environment) {
        this.environment = environment;
        JsonSupport.configureReadLimits(mapper);
    }

    public static int run(String[] args, PrintStream output) {
        return run(args, new StandardEnvironment(), output);
    }

    static int run(String[] args, ConfigurableEnvironment environment, PrintStream output) {
        if (args.length == 1 && "--help".equals(args[0])) {
            output.print(HELP);
            return 0;
        }
        var check = new ConnectorCatalogCheck(environment);
        ConnectorCatalogReport report;
        try {
            report = check.report(options(args));
        } catch (Problem problem) {
            report = failedOptions(problem.getMessage());
        } catch (RuntimeException e) {
            report = failedOptions("Could not read the check options or deployment settings.");
        }
        output.println(check.json.write(report));
        return report.ok() ? 0 : 1;
    }

    private static Map<String, String> options(String[] args) {
        Map<String, String> options = new HashMap<>();
        for (String arg : args) {
            int split = arg.indexOf('=');
            Checks.demand(arg.startsWith("--") && split > 2 && split < arg.length() - 1,
                    "Use --name=value for connector check options.");
            String name = arg.substring(2, split);
            String value = arg.substring(split + 1);
            Checks.demand(!value.isBlank(), "Supply a value for each connector check option.");
            Checks.demand(OPTIONS.contains(name) && options.putIfAbsent(name, value) == null,
                    "Use supported connector check options only once.");
        }
        Checks.demand(!options.containsKey("baseline-writes") || options.containsKey("baseline"),
                "Use --baseline-writes with --baseline.");
        return options;
    }

    private ConnectorCatalogReport report(Map<String, String> options) {
        environment.setConversionService(new ApplicationConversionService());
        Path secrets = Path.of(options.getOrDefault("secrets-dir", "/run/secrets"));
        if (options.containsKey("secrets-dir") || Files.exists(secrets)) {
            Checks.demand(Files.isDirectory(secrets), "The connector secrets directory is unavailable.");
            environment.getPropertySources().addLast(new ConfigTreePropertySource("connector-check-secrets", secrets,
                    ConfigTreePropertySource.Option.AUTO_TRIM_TRAILING_NEW_LINE));
        }
        String configuredCatalog = options.containsKey("catalog") ? options.get("catalog")
                : environment.getProperty("EMP_CONNECTORS_FILE", "");
        Path catalog = configuredCatalog.isBlank() ? null : Path.of(configuredCatalog);
        Path baseline = options.containsKey("baseline") ? Path.of(options.get("baseline")) : null;
        boolean writes = options.containsKey("writes") ? writeFlag(options.get("writes"))
                : environment.getProperty("EMP_ENABLE_WRITES", Boolean.class, false);
        boolean baselineWrites = options.containsKey("baseline-writes") ? writeFlag(options.get("baseline-writes")) : writes;

        Scan candidate = scan(catalog, "candidate", writes, true);
        Scan previous = scan(baseline, "baseline", baselineWrites, false);
        List<Issue> issues = new ArrayList<>(candidate.issues());
        issues.addAll(previous.issues());
        List<Change> changes = issues.isEmpty() && baseline != null ? compare(previous.enabled(), candidate.enabled()) : List.of();
        return new ConnectorCatalogReport(issues.isEmpty(), writes, candidate.operations(), changes, issues);
    }

    private static boolean writeFlag(String value) {
        Checks.demand(value.equals("true") || value.equals("false"), "Use true or false for the write flags.");
        return Boolean.parseBoolean(value);
    }

    private static ConnectorCatalogReport failedOptions(String detail) {
        return new ConnectorCatalogReport(false, false, List.of(), List.of(),
                List.of(new Issue("options", null, null, "INVALID_OPTIONS", detail)));
    }

    private Scan scan(Path file, String input, boolean writes, boolean bindSecrets) {
        if (file == null) {
            return new Scan(List.of(), List.of());
        }
        JsonNode root;
        try (var stream = Files.newInputStream(file)) {
            root = mapper.readTree(stream);
        } catch (JsonProcessingException e) {
            return fileIssue(input, "INVALID_JSON", "Use a valid JSON connector catalog.");
        } catch (IOException e) {
            return fileIssue(input, "CATALOG_UNREADABLE", "The connector catalog could not be read.");
        }
        ConnectionDefinitions.Catalog catalog;
        try {
            catalog = ConnectionDefinitions.read(mapper, root);
        } catch (JsonProcessingException e) {
            return fileIssue(input, "INVALID_CATALOG", "The business system or connection fields are invalid.");
        } catch (Problem problem) {
            return fileIssue(input, "INVALID_CATALOG", problem.getMessage());
        }

        List<Entry> operations = new ArrayList<>();
        List<Issue> issues = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (int index = 0; index < catalog.operations().size(); index++) {
            JsonNode row = catalog.operations().get(index);
            int entry = index + 1;
            String label = row.path("key").textValue();
            String key = Checks.name(label) ? label : null;
            try {
                var registered = catalog.row(mapper, row);
                var definition = registered.definition();
                if (definition.writes() && !writes) {
                    operations.add(new Entry(entry, key, State.DISABLED_WRITE, List.of(), null));
                    continue;
                }
                if (key != null && !seen.add(key)) {
                    issues.add(new Issue(input, entry, key, "DUPLICATE_OPERATION", "Duplicate operation key."));
                    continue;
                }
                var checked = registered.check(json);
                if (bindSecrets) {
                    checked.bind(environment::getProperty);
                }
                operations.add(new Entry(entry, definition.key(), State.CHECKED, tenants(definition), checked.fingerprint()));
            } catch (JsonProcessingException | IllegalArgumentException e) {
                issues.add(new Issue(input, entry, key, "INVALID_OPERATION", "The connector fields do not match the catalog format."));
            } catch (Problem problem) {
                issues.add(new Issue(input, entry, key, problem.code(), problem.getMessage()));
            }
        }
        return new Scan(operations, issues);
    }

    private static Scan fileIssue(String input, String code, String detail) {
        return new Scan(List.of(), List.of(new Issue(input, null, null, code, detail)));
    }

    private static List<String> tenants(OperationCatalog.Definition definition) {
        return definition.tenants().stream().sorted().toList();
    }

    private static List<Change> compare(Map<String, Entry> baseline, Map<String, Entry> candidate) {
        Set<String> keys = new TreeSet<>(baseline.keySet());
        keys.addAll(candidate.keySet());
        List<Change> changes = new ArrayList<>();
        for (String key : keys) {
            Entry previous = baseline.get(key);
            Entry current = candidate.get(key);
            if (previous == null) {
                changes.add(new Change(key, "ADDED", List.of(), current.tenants()));
            } else if (current == null) {
                changes.add(new Change(key, "REMOVED", previous.tenants(), List.of()));
            } else if (!previous.fingerprint().equals(current.fingerprint())) {
                changes.add(new Change(key, "CHANGED", previous.tenants(), current.tenants()));
            }
        }
        return changes;
    }
}
