package io.enterprisemcp.config;

import com.zaxxer.hikari.HikariDataSource;
import io.enterprisemcp.store.DatabaseDialect;
import java.sql.Connection;
import java.sql.SQLException;
import javax.sql.DataSource;
import org.sqlite.SQLiteConfig;
import org.sqlite.SQLiteDataSource;
import org.sqlite.SQLiteErrorCode;
import org.sqlite.SQLiteException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.jdbc.support.SQLExceptionSubclassTranslator;
import org.springframework.transaction.TransactionDefinition;

@Configuration(proxyBeanMethods = false)
@Conditional(SqliteConfiguration.SqliteUrl.class)
class SqliteConfiguration {
    static class SqliteUrl implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return DatabaseDialect.isSqliteUrl(context.getEnvironment().getProperty("spring.datasource.url", ""));
        }
    }

    @Bean
    @ConfigurationProperties("spring.datasource.hikari")
    HikariDataSource dataSource(@Value("${spring.datasource.url}") String url) {
        DatabaseDialect.requireSqliteFile(url);
        var config = new SQLiteConfig();
        config.enforceForeignKeys(true);
        config.setJournalMode(SQLiteConfig.JournalMode.WAL);
        config.setSynchronous(SQLiteConfig.SynchronousMode.FULL);
        config.setBusyTimeout(5_000);
        config.setTransactionMode(SQLiteConfig.TransactionMode.DEFERRED);
        var sqlite = new SQLiteDataSource(config);
        sqlite.setUrl(url);
        var pool = new HikariDataSource();
        pool.setDataSource(sqlite);
        return pool;
    }

    @Bean
    JdbcTransactionManager transactionManager(DataSource dataSource) {
        return new JdbcTransactionManager(dataSource) {
            @Override
            protected void prepareTransactionalConnection(Connection connection, TransactionDefinition definition)
                    throws SQLException {
                super.prepareTransactionalConnection(connection, definition);
                if (!definition.isReadOnly()) {
                    // Reserve the database writer before any reads that would take a row lock on MySQL.
                    try (var statement = connection.createStatement()) {
                        statement.executeUpdate("UPDATE emp_tenant SET name=name WHERE 0");
                    }
                }
            }
        };
    }

    @Bean
    static BeanPostProcessor sqliteExceptionTranslation() {
        return new BeanPostProcessor() {
            @Override
            public Object postProcessAfterInitialization(Object bean, String name) {
                if (bean instanceof JdbcTemplate jdbc) {
                    var translator = new SQLExceptionSubclassTranslator();
                    translator.setCustomTranslator(SqliteConfiguration::translate);
                    jdbc.setExceptionTranslator(translator);
                }
                return bean;
            }
        };
    }

    private static DataAccessException translate(String task, String sql, SQLException failure) {
        if (failure instanceof SQLiteException sqlite) {
            return switch (sqlite.getResultCode()) {
                case SQLITE_CONSTRAINT_PRIMARYKEY, SQLITE_CONSTRAINT_UNIQUE -> new DuplicateKeyException(task, failure);
                default -> switch (SQLiteErrorCode.getErrorCode(failure.getErrorCode())) {
                    case SQLITE_CONSTRAINT -> new DataIntegrityViolationException(task, failure);
                    case SQLITE_BUSY, SQLITE_LOCKED -> new CannotAcquireLockException(task, failure);
                    default -> null;
                };
            };
        }
        return null;
    }
}
