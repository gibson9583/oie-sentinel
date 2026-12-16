/*
 * OIE Sentinel — channel monitoring & alerting plugin.
 *
 * Published under the terms of the Mozilla Public License 2.0.
 */
package org.openintegrationengine.plugins.sentinel.server.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import com.mirth.connect.server.controllers.ConfigurationController;

import org.openintegrationengine.plugins.sentinel.server.db.ActivityRepository;
import org.openintegrationengine.plugins.sentinel.server.db.AlertEventRepository;
import org.openintegrationengine.plugins.sentinel.server.db.ConnectorStatusRepository;
import org.openintegrationengine.plugins.sentinel.server.db.LeaseFence;
import org.openintegrationengine.plugins.sentinel.server.db.MatchSample;
import org.openintegrationengine.plugins.sentinel.server.db.MatchSampleRepository;
import org.openintegrationengine.plugins.sentinel.server.log.LogMatchTestDatabase;
import org.openintegrationengine.plugins.sentinel.server.log.LogNotifications;
import org.openintegrationengine.plugins.sentinel.server.service.SettingsService;
import org.openintegrationengine.plugins.sentinel.shared.SentinelServletInterface;
import org.openintegrationengine.plugins.sentinel.shared.model.SentinelSettings;

/** Log match samples are pruned with the raw-sample retention, under the leader's fence, like the rows beside them. */
class RetentionPruneLogMatchTest {

    @Test
    void logMatchSamplesOlderThanTheSampleRetentionArePrunedWithTheFence() {
        LeaseFence fence = new LeaseFence("sentinel-engine", "node-a", 7L);
        AtomicReference<Instant> cutoff = new AtomicReference<>();
        Instant before = Instant.now();
        try (MockedStatic<SentinelLeadership> leadership = mockStatic(SentinelLeadership.class);
                MockedStatic<SettingsService> settings = mockStatic(SettingsService.class);
                MockedStatic<ActivityRepository> activity = mockStatic(ActivityRepository.class);
                MockedStatic<AlertEventRepository> alerts = mockStatic(AlertEventRepository.class);
                MockedStatic<ConnectorStatusRepository> status = mockStatic(ConnectorStatusRepository.class);
                MockedStatic<MatchSampleRepository> logMatches = mockStatic(MatchSampleRepository.class)) {
            leadership.when(SentinelLeadership::captureFence).thenReturn(fence);
            leadership.when(() -> SentinelLeadership.recheckFence(fence)).thenReturn(true);
            settings.when(SettingsService::readRetentionSettings).thenReturn(retention(3));
            logMatches.when(() -> MatchSampleRepository.deleteSamplesOlderThan(any(Instant.class), eq(fence)))
                    .thenAnswer(call -> {
                        cutoff.set(call.getArgument(0));
                        return 4;
                    });

            new RetentionPruneJob().execute(null);

            logMatches.verify(() -> MatchSampleRepository.deleteSamplesOlderThan(any(Instant.class), eq(fence)));
        }
        Instant expectedLow = before.minus(Duration.ofDays(3));
        Instant expectedHigh = Instant.now().minus(Duration.ofDays(3));
        assertFalse(cutoff.get().isBefore(expectedLow), cutoff.get() + " is before " + expectedLow);
        assertFalse(cutoff.get().isAfter(expectedHigh), cutoff.get() + " is after " + expectedHigh);
    }

    @Test
    void aLostFenceStopsThePruneBeforeTheLogMatchSamples() {
        LeaseFence fence = new LeaseFence("sentinel-engine", "node-a", 7L);
        try (MockedStatic<SentinelLeadership> leadership = mockStatic(SentinelLeadership.class);
                MockedStatic<SettingsService> settings = mockStatic(SettingsService.class);
                MockedStatic<ActivityRepository> activity = mockStatic(ActivityRepository.class);
                MockedStatic<AlertEventRepository> alerts = mockStatic(AlertEventRepository.class);
                MockedStatic<ConnectorStatusRepository> status = mockStatic(ConnectorStatusRepository.class);
                MockedStatic<MatchSampleRepository> logMatches = mockStatic(MatchSampleRepository.class)) {
            leadership.when(SentinelLeadership::captureFence).thenReturn(fence);
            // Held through the first three units, lost before the fourth recheck.
            leadership.when(() -> SentinelLeadership.recheckFence(fence)).thenReturn(true, true, true, false);
            settings.when(SettingsService::readRetentionSettings).thenReturn(retention(7));

            new RetentionPruneJob().execute(null);

            status.verify(() -> ConnectorStatusRepository.deleteConnectorStatusEventsOlderThan(any(), eq(fence)));
            logMatches.verifyNoInteractions();
        }
    }

    @Test
    void aFailedRetentionReadLeavesCountsAndPendingNotificationsForTheNextPrune() throws Exception {
        try (var database = new LogMatchTestDatabase(); var connection = database.connection();
                var sql = connection.createStatement()) {
            database.setting("retention.sample.days", 30);
            database.setting("retention.resolvedalert.days", 30);
            var monitor = database.logMonitor("heartbeat", "{}");
            Instant now = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
            Instant recent = now.minus(Duration.ofDays(10));
            Instant expired = now.minus(Duration.ofDays(40));
            MatchSampleRepository.insertSamples(List.of(
                    new MatchSample(null, "node-a", monitor.getId(), null, recent, 1, null, true),
                    new MatchSample(null, "node-a", monitor.getId(), null, expired, 1, null, true)));
            var pending = AlertEventRepository.insertAlertEvent(LogNotifications.notification(monitor, "recent", "{}", recent));
            var oldPending = AlertEventRepository.insertAlertEvent(LogNotifications.notification(monitor, "old", "{}", expired));
            for (String property : List.of("retention.sample.days", "retention.resolvedalert.days")) {
                when(ConfigurationController.getInstance().getProperty(SentinelServletInterface.PLUGIN_POINT, property))
                        .thenReturn(null);
            }

            sql.execute("RENAME TABLE CONFIGURATION TO unavailable_settings");
            try {
                new RetentionPruneJob().execute(null);
                assertEquals(2, MatchSampleRepository.listCountRows(monitor.getId(), expired, now).size());
                assertTrue(AlertEventRepository.getAlertEvent(pending.getId()).isProblemPending());
                assertTrue(AlertEventRepository.getAlertEvent(oldPending.getId()).isProblemPending());
            } finally {
                sql.execute("RENAME TABLE unavailable_settings TO CONFIGURATION");
            }

            new RetentionPruneJob().execute(null);
            assertEquals(List.of(recent), MatchSampleRepository.listCountRows(monitor.getId(), expired, now)
                    .stream().map(MatchSample::sampleTime).toList());
            assertTrue(AlertEventRepository.getAlertEvent(pending.getId()).isProblemPending());
            assertNull(AlertEventRepository.getAlertEvent(oldPending.getId()));
        }
    }

    @Test
    void aNonLeaderPrunesNothing() {
        try (MockedStatic<SentinelLeadership> leadership = mockStatic(SentinelLeadership.class);
                MockedStatic<MatchSampleRepository> logMatches = mockStatic(MatchSampleRepository.class)) {
            leadership.when(SentinelLeadership::captureFence).thenReturn(null);
            new RetentionPruneJob().execute(null);
            logMatches.verifyNoInteractions();
        }
    }

    private static SentinelSettings retention(int sampleDays) {
        SentinelSettings settings = new SentinelSettings();
        settings.setSampleRetentionDays(sampleDays);
        return settings;
    }
}
