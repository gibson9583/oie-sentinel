package org.openintegrationengine.plugins.sentinel.server.db;

import static org.junit.jupiter.api.Assertions.*;
import java.io.InputStream;
import java.util.Map;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.type.JdbcType;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ObservationHealthMapperContractTest {
    @ParameterizedTest
    @ValueSource(strings = {"derby", "mysql", "oracle", "postgres", "sqlserver"})
    void healthUsesDatabaseClockAndDoesNotFilterDeploymentInventory(String vendor) throws Exception {
        Configuration configuration = new Configuration();
        try (InputStream mapper = getClass().getResourceAsStream("/mapper/" + vendor + "-sqlmap.xml")) {
            new XMLMapperBuilder(mapper, configuration, vendor, configuration.getSqlFragments()).parse();
        }
        String health = configuration.getMappedStatement("Sentinel.listHealthyObservationNodeIds")
                .getBoundSql(Map.of()).getSql();
        String clock = Map.of("derby", "CURRENT_TIMESTAMP", "mysql", "UTC_TIMESTAMP()",
                "oracle", "SYS_EXTRACT_UTC(SYSTIMESTAMP)", "postgres", "clock_timestamp() AT TIME ZONE 'UTC'",
                "sqlserver", "GETUTCDATE()").get(vendor);
        assertTrue(health.contains("sentinel-observation-%"));
        assertTrue(health.contains("expires_time >")); assertTrue(health.contains(clock));
        assertFalse(health.contains("sentinel-presence-%"));
        for (String query : new String[] {"listActiveDeployedChannelIds", "listActiveDeployedNodeIds"}) {
            String inventory = configuration.getMappedStatement("Sentinel." + query)
                    .getBoundSql(Map.of("channelId", "test")).getSql();
            assertTrue(inventory.contains("sentinel-presence-%"));
            assertFalse(inventory.contains("sentinel-observation-%"), "telemetry expiry must not imply departure");
        }
        var insertPresence = configuration.getMappedStatement("Sentinel.insertChannelPresence").getBoundSql(Map.of());
        assertTrue(insertPresence.getSql().contains("pending_status"));
        assertTrue(insertPresence.getParameterMappings().stream().anyMatch(parameter ->
                "pendingStatus".equals(parameter.getProperty()) && parameter.getJdbcType() == JdbcType.VARCHAR));
        var update = configuration.getMappedStatement("Sentinel.updatePendingStatus").getBoundSql(Map.of());
        assertEquals("UPDATE sentinel_channel_presence SET pending_status = ? "
                + "WHERE node_id = ? AND channel_id = ? AND metadata_id = ?", update.getSql().replaceAll("\\s+", " "));
        assertEquals(java.util.List.of("pendingStatus", "nodeId", "channelId", "metadataId"),
                update.getParameterMappings().stream().map(parameter -> parameter.getProperty()).toList());
        var selectPresence = configuration.getMappedStatement("Sentinel.listActiveConnectorNodes");
        String inventory = selectPresence.getBoundSql(Map.of()).getSql();
        assertTrue(inventory.contains("presence.pending_status"));
        assertTrue(inventory.contains("observation.lease_name"));
        int observationJoin = inventory.indexOf("LEFT JOIN sentinel_node_lease observation");
        int where = inventory.indexOf("WHERE");
        assertTrue(observationJoin >= 0 && where > observationJoin);
        String healthJoin = inventory.substring(observationJoin, where);
        if (vendor.equals("derby")) {
            assertTrue(healthJoin.contains("observation.node_id = lease.node_id"));
            assertTrue(healthJoin.contains("presence.node_id = lease.node_id"));
        } else {
            assertTrue(healthJoin.contains("observation.node_id = presence.node_id"));
        }
        assertTrue(healthJoin.contains("observation.lease_name LIKE 'sentinel-observation-%'"));
        assertTrue(healthJoin.contains("observation.expires_time >") && healthJoin.contains(clock));
        assertFalse(inventory.substring(where).contains("observation."));
        if (vendor.equals("derby")) assertTrue(inventory.stripTrailing().endsWith("WITH RS"));
        if (vendor.equals("sqlserver")) assertTrue(inventory.contains("presence WITH (REPEATABLEREAD)"));
        assertTrue(selectPresence.getResultMaps().get(0).getResultMappings().stream().anyMatch(result ->
                "pending_status".equals(result.getProperty()) && "pending_status".equals(result.getColumn())
                        && result.getJavaType() == String.class));
        assertTrue(selectPresence.getResultMaps().get(0).getResultMappings().stream().anyMatch(result ->
                "lease_name".equals(result.getProperty()) && "lease_name".equals(result.getColumn())
                        && result.getJavaType() == String.class));
    }
}
