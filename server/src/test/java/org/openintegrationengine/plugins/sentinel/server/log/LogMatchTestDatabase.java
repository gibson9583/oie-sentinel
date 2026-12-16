/*
 * OIE Sentinel — channel monitoring & alerting plugin.
 *
 * Published under the terms of the Mozilla Public License 2.0.
 */
package org.openintegrationengine.plugins.sentinel.server.log;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Instant;
import java.util.UUID;

import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.datasource.unpooled.UnpooledDataSource;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.session.SqlSessionManager;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.apache.ibatis.type.JdbcType;
import org.mockito.MockedStatic;

import com.mirth.connect.server.controllers.ConfigurationController;
import com.mirth.connect.server.util.SqlConfig;

import org.openintegrationengine.plugins.sentinel.server.db.MonitorRepository;
import org.openintegrationengine.plugins.sentinel.server.db.SentinelMigrator;
import org.openintegrationengine.plugins.sentinel.shared.SentinelServletInterface;
import org.openintegrationengine.plugins.sentinel.shared.model.Monitor;
import org.openintegrationengine.plugins.sentinel.shared.model.MonitorType;
import org.openintegrationengine.plugins.sentinel.shared.model.ScopeType;
import org.openintegrationengine.plugins.sentinel.shared.model.Severity;

/**
 * An in-memory Derby schema built by the real migrator, behind the shipped
 * Derby mapper, with the engine's {@code SqlConfig} and
 * {@code ConfigurationController} replaced. {@link #setting(String, int)}
 * provides a property both in Derby for Log evaluation and to the mock controller.
 */
public final class LogMatchTestDatabase implements AutoCloseable {

    private static final String CONFIGURATION_MAPPER = """
            <?xml version="1.0" encoding="UTF-8"?>
            <!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN" "http://mybatis.org/dtd/mybatis-3-mapper.dtd">
            <mapper namespace="Configuration">
                <select id="selectFilteredPropertiesForCategory" parameterType="java.util.Map"
                        resultType="com.mirth.connect.server.mybatis.KeyValuePair">
                    SELECT NAME AS "key", VALUE AS "value"
                    FROM CONFIGURATION
                    WHERE CATEGORY = #{category}
                    AND NAME IN
                    <foreach item="item" index="index" collection="propertyKeys" open="(" separator="," close=")">
                        #{item}
                    </foreach>
                </select>
            </mapper>
            """;

    private final String url;
    private final SqlSessionManager sessions;
    private final MockedStatic<SqlConfig> sqlConfig;
    private final MockedStatic<ConfigurationController> controllers;
    private final ConfigurationController controller = mock(ConfigurationController.class);

    public LogMatchTestDatabase() throws Exception {
        url = "jdbc:derby:memory:logMatch" + UUID.randomUUID().toString().replace("-", "");
        controllers = mockStatic(ConfigurationController.class);
        controllers.when(ConfigurationController::getInstance).thenReturn(controller);
        try (Connection connection = DriverManager.getConnection(url + ";create=true")) {
            SentinelMigrator migrator = new SentinelMigrator();
            migrator.setConnection(connection);
            migrator.setDatabaseType("derby");
            migrator.migrate();
            try (var sql = connection.createStatement()) {
                sql.execute("CREATE TABLE CONFIGURATION (CATEGORY VARCHAR(255) NOT NULL, NAME VARCHAR(255) NOT NULL, "
                        + "VALUE VARCHAR(255), PRIMARY KEY (CATEGORY, NAME))");
            }
        }
        Configuration mapping = new Configuration(new Environment("log-match", new JdbcTransactionFactory(),
                new UnpooledDataSource("org.apache.derby.jdbc.EmbeddedDriver", url, null, null)));
        mapping.setJdbcTypeForNull(JdbcType.VARCHAR); // Engine SqlMapConfig.xml.
        try (InputStream in = getClass().getResourceAsStream("/mapper/derby-sqlmap.xml")) {
            new XMLMapperBuilder(in, mapping, "derby", mapping.getSqlFragments()).parse();
        }
        // The released engine keeps its mapper in the server distribution, outside the dependency jar.
        try (InputStream in = new ByteArrayInputStream(CONFIGURATION_MAPPER.getBytes(StandardCharsets.UTF_8))) {
            new XMLMapperBuilder(in, mapping, "engine-derby-configuration", mapping.getSqlFragments()).parse();
        }
        sessions = SqlSessionManager.newInstance(new SqlSessionFactoryBuilder().build(mapping));
        SqlConfig engine = mock(SqlConfig.class);
        when(engine.getSqlSessionManager()).thenReturn(sessions);
        sqlConfig = mockStatic(SqlConfig.class);
        sqlConfig.when(SqlConfig::getInstance).thenReturn(engine);
    }

    /** Makes {@code SettingsService.get()} report this collector interval. */
    public void collectorIntervalSeconds(int seconds) {
        setting("collector.interval.seconds", seconds);
    }

    /** Stores a property for both the controller and the strict Log settings read. */
    public void setting(String key, int value) {
        setting(key, String.valueOf(value));
    }

    public void setting(String key, String value) {
        String group = SentinelServletInterface.PLUGIN_POINT;
        when(controller.getProperty(group, key)).thenReturn(value);
        try (Connection connection = connection();
                PreparedStatement update = connection.prepareStatement(
                        "UPDATE CONFIGURATION SET VALUE = ? WHERE CATEGORY = ? AND NAME = ?")) {
            update.setString(1, value);
            update.setString(2, group);
            update.setString(3, key);
            if (update.executeUpdate() == 0) {
                try (PreparedStatement insert = connection.prepareStatement(
                        "INSERT INTO CONFIGURATION (CATEGORY, NAME, VALUE) VALUES (?, ?, ?)")) {
                    insert.setString(1, group);
                    insert.setString(2, key);
                    insert.setString(3, value);
                    insert.executeUpdate();
                }
            }
        } catch (SQLException failure) {
            throw new AssertionError("Could not set test property " + key, failure);
        }
    }

    /** Inserts an enabled LOG_EVENTS monitor and returns it with its id. */
    public Monitor logMonitor(String name, String configJson) {
        Monitor monitor = new Monitor();
        monitor.setName(name);
        monitor.setMonitorType(MonitorType.LOG_EVENTS);
        monitor.setScopeType(ScopeType.ALL);
        monitor.setSeverity(Severity.HIGH);
        monitor.setConfigJson(configJson);
        monitor.setEnabled(true);
        monitor.setMinConsecutiveBreaches(1);
        monitor.setCreatedTime(Instant.parse("2026-11-21T00:00:00Z"));
        return MonitorRepository.insertMonitor(monitor);
    }

    /** Opens a plain JDBC connection to the same database, for direct reads. */
    public Connection connection() throws SQLException {
        return DriverManager.getConnection(url);
    }

    @Override
    public void close() throws Exception {
        try {
            sqlConfig.close();
            controllers.close();
            if (sessions.isManagedSessionStarted()) sessions.close();
        } finally {
            SQLException dropped = assertThrows(SQLException.class, () -> DriverManager.getConnection(url + ";drop=true"));
            assertEquals("08006", dropped.getSQLState());
        }
    }
}
