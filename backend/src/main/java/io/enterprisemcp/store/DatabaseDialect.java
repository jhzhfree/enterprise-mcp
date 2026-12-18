package io.enterprisemcp.store;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class DatabaseDialect {
    private static final String SQLITE_PREFIX = "jdbc:sqlite:";
    private static final DateTimeFormatter SQLITE_TIME = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss.SSSSSS");
    private final boolean sqlite;

    public DatabaseDialect(@Value("${spring.datasource.url:}") String url) {
        sqlite = isSqliteUrl(url);
    }

    public static boolean isSqliteUrl(String url) {
        return url.regionMatches(true, 0, SQLITE_PREFIX, 0, SQLITE_PREFIX.length());
    }

    public static void requireSqliteFile(String url) {
        String[] parts = url.substring(SQLITE_PREFIX.length()).trim().split("\\?", 2);
        String path = parts[0];
        if (path.startsWith("file:")) {
            path = URLDecoder.decode(path.substring(5), StandardCharsets.UTF_8);
        }
        boolean memory = parts.length == 2 && Arrays.stream(parts[1].split("&"))
                .map(option -> URLDecoder.decode(option, StandardCharsets.UTF_8)).anyMatch("mode=memory"::equals);
        if (path.isBlank() || path.equals(":memory:") || path.startsWith(":resource:") || memory) {
            throw new IllegalStateException("Configure SQLite with a persistent database file");
        }
    }

    public boolean sqlite() {
        return sqlite;
    }

    public String now() {
        return sqlite ? "(strftime('%Y-%m-%d %H:%M:%f','now') || '000')" : "UTC_TIMESTAMP(6)";
    }

    public String forUpdate() {
        return sqlite ? "" : " FOR UPDATE";
    }

    public String forShare() {
        return sqlite ? "" : " FOR SHARE";
    }

    public String ignoreDuplicate(String key, String unchangedColumn) {
        return sqlite ? " ON CONFLICT (" + key + ") DO NOTHING"
                : " ON DUPLICATE KEY UPDATE " + unchangedColumn + "=" + unchangedColumn;
    }

    public Object timestamp(Instant instant) {
        LocalDateTime value = LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
        return sqlite ? SQLITE_TIME.format(value) : value;
    }

    public Instant instant(ResultSet row, String column) throws SQLException {
        if (sqlite) {
            String time = row.getString(column);
            return time == null ? null : LocalDateTime.parse(time, SQLITE_TIME).toInstant(ZoneOffset.UTC);
        }
        LocalDateTime time = row.getObject(column, LocalDateTime.class);
        return time == null ? null : time.toInstant(ZoneOffset.UTC);
    }
}
