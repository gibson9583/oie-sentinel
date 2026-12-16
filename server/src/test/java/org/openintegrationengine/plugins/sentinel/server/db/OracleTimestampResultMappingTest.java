/* OIE Sentinel — Published under the Mozilla Public License 2.0. */
package org.openintegrationengine.plugins.sentinel.server.db;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.ResultSet;
import java.sql.Timestamp;

import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Oracle getObject can return oracle.sql.TIMESTAMP, which repositories cannot cast to Timestamp. */
class OracleTimestampResultMappingTest {
    private static final Configuration MAPPER = new Configuration();

    @BeforeAll
    static void loadMapper() throws Exception {
        String resource = "/mapper/oracle-sqlmap.xml";
        try (var input = OracleTimestampResultMappingTest.class.getResourceAsStream(resource)) {
            assertNotNull(input);
            new XMLMapperBuilder(input, MAPPER, resource, MAPPER.getSqlFragments()).parse();
        }
    }

    @ParameterizedTest
    @CsvSource({
        "monitorResult, created_time updated_time",
        "alertEventResult, opened_time resolved_time acknowledged_time",
        "triggerStateResult, last_change_time last_evaluated_time",
        "activitySampleResult, sample_time",
        "activityTrendResult, hour_bucket",
        "connectorStatusEventResult, changed_time deployment_time",
        "actionResult, created_time updated_time",
        "actionDispatchLogResult, dispatch_time",
        "maintenanceWindowResult, active_from active_until created_time",
        "nodeLeaseResult, acquired_time expires_time",
        "connectorPresenceResult, deployed_time",
        "matchSampleResult, sample_time",
        "matchCountResult, sample_time"
    })
    void readsJdbcTimestampsIncludingNulls(String resultMap, String columns) throws Exception {
        var mappings = MAPPER.getResultMap("Sentinel." + resultMap).getResultMappings();
        Timestamp time = Timestamp.valueOf("2026-10-15 12:34:56.123456");
        for (String column : columns.split(" ")) {
            var mapping = mappings.stream().filter(m -> column.equals(m.getProperty())).findFirst().orElseThrow();
            assertEquals(column, mapping.getColumn());
            ResultSet row = mock(ResultSet.class);
            when(row.getTimestamp(column)).thenReturn(time, (Timestamp) null);
            when(row.wasNull()).thenReturn(false, true);
            assertEquals(time, mapping.getTypeHandler().getResult(row, column), column);
            assertNull(mapping.getTypeHandler().getResult(row, column), column);
            verify(row, never()).getObject(column);
        }
    }
}
