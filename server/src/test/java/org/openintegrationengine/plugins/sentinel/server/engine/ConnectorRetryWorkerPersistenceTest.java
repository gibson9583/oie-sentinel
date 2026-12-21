package org.openintegrationengine.plugins.sentinel.server.engine;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.io.InputStream;
import java.lang.reflect.Field;
import java.sql.*;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

import com.mirth.connect.donkey.model.event.ConnectionStatusEventType;
import com.mirth.connect.donkey.server.channel.Channel;
import com.mirth.connect.donkey.server.event.ConnectorCountEvent;
import com.mirth.connect.server.controllers.*;
import com.mirth.connect.server.util.SqlConfig;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.datasource.unpooled.UnpooledDataSource;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.*;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.apache.ibatis.type.JdbcType;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;
import org.openintegrationengine.plugins.sentinel.server.alert.*;
import org.openintegrationengine.plugins.sentinel.server.db.*;
import org.openintegrationengine.plugins.sentinel.server.evaluate.*;
import org.openintegrationengine.plugins.sentinel.server.service.*;
import org.openintegrationengine.plugins.sentinel.server.util.Json;
import org.openintegrationengine.plugins.sentinel.shared.model.*;

/** A heartbeat-triggered JDBC retry must not become the node's liveness clock. */
class ConnectorRetryWorkerPersistenceTest {
    private static final String CHANNEL = "00000000-0000-0000-0000-000000000082";
    private final Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
    private final Instant deployed = now.minusSeconds(300);
    private final Map<String, Object> originalLifecycle = new LinkedHashMap<>();
    private final List<MockedStatic<?>> mocks = new ArrayList<>();
    private final CountDownLatch entered = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);
    private final AtomicInteger attempts = new AtomicInteger();
    private final AtomicReference<Throwable> workerFailure = new AtomicReference<>();
    private String url;
    private SqlSessionManager sessions;
    private SqlConfig sql;
    private ControllerFactory factory;
    private EngineController engine;
    private ExecutorService ownedWorker;
    private MockedStatic<ActionDispatcher> dispatch;
    private Monitor monitor;

    @BeforeEach
    void setup() throws Exception {
        assertNull(field(SentinelLeadership.class, "heartbeatExecutor").get(null));
        assertFalse(PendingConnectorObservations.isPending(CHANNEL, 0));
        for (String name : List.of("standingDown", "leadershipEngaged", "lifecycleGeneration",
                "leadershipEpoch", "leadershipValidUntilNanos")) {
            originalLifecycle.put(name, field(SentinelLeadership.class, name).get(null));
        }
        field(SentinelLeadership.class, "standingDown").set(null, false);
        field(SentinelLeadership.class, "leadershipEngaged").set(null, false);
        field(SentinelLeadership.class, "lifecycleGeneration").set(null, 8200L);
        field(SentinelLeadership.class, "leadershipEpoch").set(null, null);
        field(SentinelLeadership.class, "leadershipValidUntilNanos").set(null, 0L);
        CollectorState.getInstance().forgetChannel(CHANNEL);
        url = "jdbc:derby:memory:retryworker" + UUID.randomUUID().toString().replace("-", "");
        try (Connection connection = DriverManager.getConnection(url + ";create=true");
                MockedStatic<ConfigurationController> controllers = mockStatic(ConfigurationController.class)) {
            controllers.when(ConfigurationController::getInstance).thenReturn(mock(ConfigurationController.class));
            SentinelMigrator migrator = new SentinelMigrator();
            migrator.setConnection(connection); migrator.setDatabaseType("derby"); migrator.migrate();
        }
        Configuration cfg = new Configuration(new Environment("test", new JdbcTransactionFactory(),
                new UnpooledDataSource("org.apache.derby.jdbc.EmbeddedDriver", url, null, null)));
        cfg.setJdbcTypeForNull(JdbcType.VARCHAR);
        try (InputStream in = getClass().getResourceAsStream("/mapper/derby-sqlmap.xml")) {
            new XMLMapperBuilder(in, cfg, "derby", cfg.getSqlFragments()).parse();
        }
        sessions = SqlSessionManager.newInstance(new SqlSessionFactoryBuilder().build(cfg));
        sql = mock(SqlConfig.class); when(sql.getSqlSessionManager()).thenReturn(sessions);
        ownStatic(SqlConfig.class).when(SqlConfig::getInstance).thenReturn(sql);
        dispatch = ownStatic(ActionDispatcher.class);
        ownStatic(AlertPayload.class); ownStatic(SentinelAuditLog.class);
        Channel channel = mock(Channel.class); when(channel.getMetaDataIds()).thenReturn(List.of(0));
        Calendar date = Calendar.getInstance(); date.setTimeInMillis(deployed.toEpochMilli());
        when(channel.getDeployDate()).thenReturn(date);
        engine = mock(EngineController.class); when(engine.getDeployedIds()).thenReturn(Set.of(CHANNEL));
        when(engine.getDeployedChannel(CHANNEL)).thenReturn(channel);
        factory = mock(ControllerFactory.class); when(factory.createEngineController()).thenReturn(engine);
        ownStatic(ControllerFactory.class).when(ControllerFactory::getFactory).thenReturn(factory);
        monitor = new Monitor(); monitor.setName("blocked retry retention");
        monitor.setMonitorType(MonitorType.CONNECTION_STATUS); monitor.setScopeType(ScopeType.ALL);
        monitor.setSeverity(Severity.WARNING); monitor.setEnabled(true); monitor.setMinConsecutiveBreaches(1);
        monitor.setConfigJson("{}"); monitor.setCreatedTime(now); monitor.setUpdatedTime(now);
        MonitorRepository.insertMonitor(monitor);
        ScopeResolver.ChannelResolution resolution = new ScopeResolver.ChannelResolution();
        resolution.targets.add(new ScopeResolver.ChannelTarget(CHANNEL, "blocked retry channel"));
        ownStatic(ScopeResolver.class).when(() -> ScopeResolver.resolveScopedChannelSet(monitor)).thenReturn(resolution);
    }

    @AfterEach
    void cleanup() throws Exception {
        release.countDown();
        SentinelLeadership.stopHeartbeat();
        if (ownedWorker != null) {
            ownedWorker.shutdownNow();
            assertTrue(ownedWorker.awaitTermination(5, TimeUnit.SECONDS), "owned retry worker must exit before database cleanup");
        }
        // A failed assertion can leave deliberate retry intent after stop.
        // Once our only worker has exited, remove only this fixture's identity
        // so failed cases also release their in-memory state before DB cleanup.
        @SuppressWarnings("unchecked")
        Map<Object, PendingConnectorObservations.PendingObservation> pending =
                (Map<Object, PendingConnectorObservations.PendingObservation>)
                field(PendingConnectorObservations.class, "pending").get(null);
        pending.entrySet().removeIf(entry -> CHANNEL.equals(entry.getValue().row().getChannelId()));
        @SuppressWarnings("unchecked")
        Map<Object, PendingConnectorObservations.WriteConfirmation> confirmations =
                (Map<Object, PendingConnectorObservations.WriteConfirmation>)
                field(PendingConnectorObservations.class, "confirmations").get(null);
        confirmations.entrySet().removeIf(entry -> CHANNEL.equals(entry.getValue().row().getChannelId()));
        assertFalse(PendingConnectorObservations.isPending(CHANNEL, 0));
        CollectorState.getInstance().forgetChannel(CHANNEL);
        if (url != null) System.out.println("Final isolated blocked-retry rows before database drop: " + snapshot());
        Collections.reverse(mocks); mocks.forEach(MockedStatic::close);
        if (sessions != null && sessions.isManagedSessionStarted()) sessions.close();
        for (var entry : originalLifecycle.entrySet()) {
            field(SentinelLeadership.class, entry.getKey()).set(null, entry.getValue());
        }
        if (url != null) {
            SQLException dropped = assertThrows(SQLException.class, () -> DriverManager.getConnection(url + ";drop=true"));
            assertEquals("08006", dropped.getSQLState());
        }
        assertNull(workerFailure.get());
    }

    @Test
    void sustainedTrafficResolvesDisconnectOnlyAfterDurableRecovery() {
        Long incident = openIncident(false);
        String node = SentinelLeadership.nodeId();
        PendingConnectorObservations.observe(row(node, "IDLE", 30), () -> true);
        TriggerEvaluatorJob.evaluateMonitor(monitor, now);
        assertEquals(AlertStatus.PROBLEM, AlertEventRepository.getAlertEvent(incident).getStatus());

        for (int tick = 0; tick < 5; tick++) {
            PendingConnectorObservations.flush();
            PendingConnectorObservations.observe(row(node, "RECEIVING", 20 - tick * 2), () -> true);
            if (tick % 2 == 0) {
                PendingConnectorObservations.observe(row(node, "IDLE", 19 - tick * 2), () -> true);
            }
            assertTrue(PendingConnectorObservations.isPending(CHANNEL, 0));
            TriggerEvaluatorJob.evaluateMonitor(monitor, now.plusSeconds(tick + 1));
            assertEquals(TriggerStatus.OK, TriggerStateRepository.getTriggerState(monitor.getId(), CHANNEL, 0).getState());
            assertEquals(AlertStatus.RESOLVED, AlertEventRepository.getAlertEvent(incident).getStatus());
        }
        dispatch.verify(() -> ActionDispatcher.onAlertResolved(any(), any()), times(1));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void sustainedTrafficCountsUnanimousImmediateBreachesTowardOneIncident(boolean includeReceiving) {
        monitor.setConfigJson(includeReceiving ? "{\"alertOnStates\":[\"IDLE\",\"RECEIVING\"]}"
                : "{\"alertOnStates\":[\"IDLE\"]}");
        monitor.setMinConsecutiveBreaches(2);
        String node = SentinelLeadership.nodeId();
        SentinelLeadership.heartbeat(8200L);
        PendingConnectorObservations.observe(row(node, "IDLE", 30), () -> true);
        for (int tick = 0; tick < 5; tick++) {
            PendingConnectorObservations.flush();
            PendingConnectorObservations.observe(row(node, "RECEIVING", 20 - tick * 2), () -> true);
            if (!includeReceiving || tick % 2 == 1) {
                PendingConnectorObservations.observe(row(node, "IDLE", 19 - tick * 2), () -> true);
            }
            assertTrue(PendingConnectorObservations.isPending(CHANNEL, 0));
            TriggerEvaluatorJob.evaluateMonitor(monitor, now.plusSeconds(tick));
            var state = TriggerStateRepository.getTriggerState(monitor.getId(), CHANNEL, 0);
            if (tick == 0) {
                assertEquals(1, state.getConsecutiveBreachCount());
                assertNull(state.getOpenAlertEventId());
            } else {
                assertEquals(TriggerStatus.PROBLEM, state.getState());
                assertEquals(AlertStatus.PROBLEM, AlertEventRepository.getAlertEvent(state.getOpenAlertEventId()).getStatus());
            }
        }
        dispatch.verify(() -> ActionDispatcher.onAlertOpened(any(), any()), times(1));
    }

    @Test
    void sustainedTrafficResolvesIdleAfterDurableRecoveryBelowDurationThreshold() {
        Long incident = openIdleIncident();
        String node = SentinelLeadership.nodeId();
        PendingConnectorObservations.observe(row(node, "RECEIVING", 45), () -> true);
        PendingConnectorObservations.observe(row(node, "IDLE", 44), () -> true);
        TriggerEvaluatorJob.evaluateMonitor(monitor, now);
        assertEquals(TriggerStatus.INSUFFICIENT_DATA, TriggerStateRepository.getTriggerState(monitor.getId(), CHANNEL, 0).getState());
        assertEquals(AlertStatus.PROBLEM, AlertEventRepository.getAlertEvent(incident).getStatus());

        for (int tick = 0; tick < 5; tick++) {
            PendingConnectorObservations.flush();
            PendingConnectorObservations.observe(row(node, "RECEIVING", 40 - tick * 2), () -> true);
            if (tick % 2 == 0) {
                PendingConnectorObservations.observe(row(node, "IDLE", 39 - tick * 2), () -> true);
            }
            assertTrue(PendingConnectorObservations.isPending(CHANNEL, 0));
            TriggerEvaluatorJob.evaluateMonitor(monitor, now.plusSeconds(tick + 1));
            assertEquals(TriggerStatus.OK, TriggerStateRepository.getTriggerState(monitor.getId(), CHANNEL, 0).getState());
            assertEquals(AlertStatus.RESOLVED, AlertEventRepository.getAlertEvent(incident).getStatus());
        }
        dispatch.verify(() -> ActionDispatcher.onAlertResolved(any(), any()), times(1));
    }

    @Test
    void pendingIdleBlocksDurableRecoveryAtDurationThreshold() {
        Long incident = openIdleIncident();
        String node = SentinelLeadership.nodeId();
        PendingConnectorObservations.observe(row(node, "RECEIVING", 120), () -> true);
        PendingConnectorObservations.flush();
        Instant evaluatedAt = now.truncatedTo(ChronoUnit.SECONDS);
        ConnectorStatusEvent idle = row(node, "IDLE", 60);
        idle.setChangedTime(evaluatedAt.minusSeconds(60));
        PendingConnectorObservations.observe(idle, () -> true);

        assertEquals(EvaluationOutcome.Result.OK,
                ConnectionStatusEvaluator.evaluate(monitor, CHANNEL, evaluatedAt.minusSeconds(1)).get(0).outcome.getResult());
        TriggerEvaluatorJob.evaluateMonitor(monitor, evaluatedAt);
        assertEquals(TriggerStatus.INSUFFICIENT_DATA, TriggerStateRepository.getTriggerState(monitor.getId(), CHANNEL, 0).getState());
        assertEquals(AlertStatus.PROBLEM, AlertEventRepository.getAlertEvent(incident).getStatus());
        dispatch.verify(() -> ActionDispatcher.onAlertResolved(any(), any()), never());
    }

    @ParameterizedTest
    @ValueSource(longs = {59_000, 59_999, 60_000})
    void overlappingIdlePreservesDurableRecoveryOnlyBelowDurationThreshold(long ageMillis) throws Exception {
        Long incident = openIdleIncident();
        String node = SentinelLeadership.nodeId();
        PendingConnectorObservations.observe(row(node, "RECEIVING", 120), () -> true);
        PendingConnectorObservations.flush();
        Instant evaluatedAt = now.truncatedTo(ChronoUnit.SECONDS);
        ConnectorStatusEvent idle = row(node, "IDLE", 60);
        idle.setChangedTime(evaluatedAt.minusMillis(ageMillis));
        Future<?> write = startBlockedWrite(idle);
        PendingConnectorObservations.observe(row(node, "RECEIVING", 30), () -> true);

        TriggerEvaluatorJob.evaluateMonitor(monitor, evaluatedAt);
        // A fractional onset just below 60 seconds may be rounded down by the database.
        boolean safe = ageMillis == 59_000;
        assertEquals(safe ? TriggerStatus.OK : TriggerStatus.INSUFFICIENT_DATA,
                TriggerStateRepository.getTriggerState(monitor.getId(), CHANNEL, 0).getState());
        assertEquals(safe ? AlertStatus.RESOLVED : AlertStatus.PROBLEM,
                AlertEventRepository.getAlertEvent(incident).getStatus());
        dispatch.verify(() -> ActionDispatcher.onAlertResolved(any(), any()), times(safe ? 1 : 0));

        release.countDown();
        write.get(3, TimeUnit.SECONDS);
    }

    @Test
    void peerUsesHeartbeatSummaryForBlockedWriteAfterItsAdmissionIsSuperseded() throws Exception {
        Long incident = openIncidentWithUnevaluatedRecovery();
        String node = SentinelLeadership.nodeId();
        startBlockedHeartbeatWrite(row(node, "DISCONNECTED", 20));
        SentinelLeadership.heartbeat(generation());
        assertTrue(NodeLeaseRepository.listHealthyObservationNodeIds().contains(node));
        assertNotNull(NodeLeaseRepository.listActiveConnectorDeployments(CHANNEL).get(0).get(node).pendingStatus());
        assertPeerRetainsIncident(incident);

        PendingConnectorObservations.observe(row(node, "CONNECTED", 19), () -> true);
        SentinelLeadership.heartbeat(generation());
        assertPeerRetainsIncident(incident);
        release.countDown();
        ownedWorker.submit(() -> { }).get(3, TimeUnit.SECONDS);
        assertPeerRetainsIncident(incident);

        PendingConnectorObservations.flush();
        // One second of apparent order cannot establish supersession on every backend.
        assertPeerRetainsIncident(incident);
        PendingConnectorObservations.observe(row(node, "IDLE", 10), () -> true);
        PendingConnectorObservations.flush();
        evaluateAsPeer();
        assertEquals(AlertStatus.RESOLVED, AlertEventRepository.getAlertEvent(incident).getStatus());
        dispatch.verify(() -> ActionDispatcher.onAlertResolved(any(), any()), times(1));

        SentinelLeadership.heartbeat(generation());
        assertNull(NodeLeaseRepository.listActiveConnectorDeployments(CHANNEL).get(0).get(node).pendingStatus());
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void peerSeesDisconnectAdmittedDuringHeartbeat(boolean expireHealth, boolean afterPresence) throws Exception {
        Long incident = openIncidentWithUnevaluatedRecovery();
        String node = SentinelLeadership.nodeId();
        if (expireHealth) {
            try (Connection c = DriverManager.getConnection(url); Statement sql = c.createStatement()) {
                assertEquals(1, sql.executeUpdate("UPDATE sentinel_node_lease SET expires_time = "
                        + "TIMESTAMP('2000-01-01 00:00:00') WHERE lease_name LIKE 'sentinel-observation-%'"));
            }
        }
        try (var admissions = mockStatic(PendingConnectorObservations.class, CALLS_REAL_METHODS);
                var leases = mockStatic(NodeLeaseRepository.class, CALLS_REAL_METHODS)) {
            if (!afterPresence) {
                admissions.when(() -> PendingConnectorObservations.snapshotForPresence(any())).thenAnswer(call -> {
                    Object snapshot = call.callRealMethod();
                    startBlockedHeartbeatWrite(row(node, "DISCONNECTED", 0));
                    return snapshot;
                }).thenCallRealMethod();
            }
            leases.when(() -> NodeLeaseRepository.refreshNodePresence(anyString(), anyString(), anyInt(),
                    any(), any(), any())).thenAnswer(call -> {
                Object result = call.callRealMethod();
                if (afterPresence) {
                    startBlockedHeartbeatWrite(row(node, "DISCONNECTED", 0));
                } else if (!expireHealth) {
                    // A peer may read the new presence with the prior, still-live health lease.
                    assertPeerRetainsIncident(incident);
                }
                return result;
            });
            SentinelLeadership.heartbeat(generation());
        }
        assertPeerRetainsIncident(incident);
        var deployment = NodeLeaseRepository.listActiveConnectorDeployments(CHANNEL).get(0).get(node);
        assertTrue(deployment.observationHealthy(), "fresh work must not suppress unrelated connectors");
        assertTrue(deployment.pendingStatus().contains("DISCONNECTED"));
        release.countDown();
        awaitRetryComplete();
        SentinelLeadership.heartbeat(generation());
        assertNull(NodeLeaseRepository.listActiveConnectorDeployments(CHANNEL).get(0).get(node).pendingStatus());
    }

    @ParameterizedTest
    @CsvSource({"false,2", "false,3", "true,3"})
    void peerSeesDisconnectReplacingSafeStateDuringReconciliation(boolean expireHealth, int replaceAt) throws Exception {
        Long incident = openIncidentWithUnevaluatedRecovery();
        String node = SentinelLeadership.nodeId();
        if (expireHealth) expireThisNodesLeases();
        AtomicInteger captures = new AtomicInteger();
        try (var admissions = mockStatic(PendingConnectorObservations.class, CALLS_REAL_METHODS);
                var leases = mockStatic(NodeLeaseRepository.class, CALLS_REAL_METHODS)) {
            admissions.when(() -> PendingConnectorObservations.snapshotForPresence(any())).thenAnswer(call -> {
                // Capture 1 inserts inventory, 2 reconciles presence, 3 reconciles health
                // when presence was unchanged. Replace the safe sample before its UPDATE.
                int index = captures.incrementAndGet();
                if (index == replaceAt) PendingConnectorObservations.observe(row(node, "RECEIVING", 1), () -> true);
                Object snapshot = call.callRealMethod();
                if (index == replaceAt) startBlockedHeartbeatWrite(row(node, "DISCONNECTED", 0));
                return snapshot;
            });
            leases.when(() -> NodeLeaseRepository.refreshNodePresence(anyString(), anyString(), anyInt(),
                    any(), any(), any())).thenAnswer(call -> {
                Object result = call.callRealMethod();
                if (replaceAt == 2) assertPeerRetainsIncident(incident); // prior health is still live
                return result;
            });
            SentinelLeadership.heartbeat(generation());
        }
        assertTrue(captures.get() > replaceAt);
        var deployment = NodeLeaseRepository.listActiveConnectorDeployments(CHANNEL).get(0).get(node);
        assertTrue(deployment.observationHealthy());
        assertTrue(deployment.pendingStatus().contains("DISCONNECTED"));
        assertPeerRetainsIncident(incident);
        release.countDown();
        awaitRetryComplete();
    }

    @ParameterizedTest
    @ValueSource(longs = {20, 350, 1000})
    void peerRecoveryDoesNotRequireAQuietIntervalDuringReconciliation(long intervalMillis) throws Exception {
        Long incident = openIncidentWithUnevaluatedRecovery();
        String node = SentinelLeadership.nodeId();
        startBlockedHeartbeatWrite(row(node, "RECEIVING", 20));
        AtomicInteger captures = new AtomicInteger();
        try (var admissions = mockStatic(PendingConnectorObservations.class, CALLS_REAL_METHODS)) {
            admissions.when(() -> PendingConnectorObservations.snapshotForPresence(any())).thenAnswer(call -> {
                int index = captures.incrementAndGet();
                assertTrue(index <= 10, "repeated safe states must not keep the heartbeat in SQL");
                ConnectorStatusEvent next = row(node, index % 2 == 0 ? "RECEIVING" : "IDLE", 20);
                next.setChangedTime(now.minusSeconds(20).plusMillis(index * intervalMillis + (index % 2) * 5));
                PendingConnectorObservations.observe(next, () -> true);
                return call.callRealMethod();
            });
            SentinelLeadership.heartbeat(generation());
        }
        assertTrue(captures.get() <= 10);
        var deployment = NodeLeaseRepository.listActiveConnectorDeployments(CHANNEL).get(0).get(node);
        assertTrue(deployment.observationHealthy());
        assertTrue(deployment.pendingStatus().contains("RECEIVING"));
        assertTrue(deployment.pendingStatus().contains("IDLE"));
        var summary = Json.read(deployment.pendingStatus(), NodeLeaseRepository.PendingConnectorStatus.class);
        assertNotNull(summary.through(), "ordinary jitter must not lose the ordering bound");
        assertFalse(summary.through().isBefore(PendingConnectorObservations.pendingState(CHANNEL, 0).changedTime()));
        evaluateAsPeer();
        assertEquals(AlertStatus.RESOLVED, AlertEventRepository.getAlertEvent(incident).getStatus());
        dispatch.verify(() -> ActionDispatcher.onAlertResolved(any(), any()), times(1));
        assertImmediateBreachRequiresAgreement();
        release.countDown();
        ownedWorker.submit(() -> { }).get(3, TimeUnit.SECONDS);
        PendingConnectorObservations.flush();
    }

    @ParameterizedTest
    @CsvSource({"1000,0,false", "1001,0,true", "1020,1000,false", "1021,1001,true", "1460,1440,true",
            "8000,5000,true", "12000,5000,false"})
    void peerRecoveryMustStrictlySupersedeAllMergedOnsets(long idleAgeMillis, long repeatAgeMillis,
            boolean superseded) throws Exception {
        Long incident = openIdleIncident(1);
        String node = SentinelLeadership.nodeId();
        AtomicInteger captures = new AtomicInteger();
        try (var admissions = mockStatic(PendingConnectorObservations.class, CALLS_REAL_METHODS)) {
            admissions.when(() -> PendingConnectorObservations.snapshotForPresence(any())).thenAnswer(call -> {
                int index = captures.incrementAndGet();
                assertTrue(index <= 8, "reconciliation must converge even after a late repetition");
                if (index == 3) PendingConnectorObservations.observe(row(node, "RECEIVING", 20), () -> true);
                if (index == 4) {
                    ConnectorStatusEvent idle = row(node, "IDLE", 0);
                    idle.setChangedTime(now.minusMillis(idleAgeMillis));
                    if (repeatAgeMillis > 0) PendingConnectorObservations.observe(idle, () -> true);
                    else startBlockedHeartbeatWrite(idle);
                }
                if (index == 5 && repeatAgeMillis > 0) {
                    // A durable recovery supersedes both earliest onsets, but the same
                    // alertable state has returned after that recovery.
                    ConnectorStatusEvent receiving = row(node, "RECEIVING", 0);
                    receiving.setChangedTime(now.minusMillis(repeatAgeMillis + 1));
                    PendingConnectorObservations.observe(receiving, () -> true);
                    PendingConnectorObservations.flush();
                    ConnectorStatusEvent repeated = row(node, "IDLE", 0);
                    repeated.setChangedTime(now.minusMillis(repeatAgeMillis));
                    startBlockedHeartbeatWrite(repeated);
                }
                return call.callRealMethod();
            });
            SentinelLeadership.heartbeat(generation());
        }
        assertTrue(captures.get() >= 5 && captures.get() <= 8);
        var deployment = NodeLeaseRepository.listActiveConnectorDeployments(CHANNEL).get(0).get(node);
        assertTrue(deployment.observationHealthy());
        assertTrue(deployment.pendingStatus().contains("overlapping"));
        assertPeerRetainsIncident(incident);
        release.countDown();
        ownedWorker.submit(() -> { }).get(3, TimeUnit.SECONDS);
        PendingConnectorObservations.observe(row(node, "RECEIVING", 0), () -> true);
        PendingConnectorObservations.observe(row(node, "IDLE", 0), () -> true);
        PendingConnectorObservations.flush();
        assertEquals(now, ConnectorStatusRepository.listLatestConnectorStatusEvents(CHANNEL).get(0).getChangedTime());
        if (!superseded) {
            // A one-second tie or a repetition beyond the bounded interval needs a fresh heartbeat.
            assertPeerRetainsIncident(incident);
            SentinelLeadership.heartbeat(generation());
        }
        evaluateAsPeer();
        assertEquals(AlertStatus.RESOLVED, AlertEventRepository.getAlertEvent(incident).getStatus());
        dispatch.verify(() -> ActionDispatcher.onAlertResolved(any(), any()), times(1));
    }

    @ParameterizedTest
    @CsvSource({"2,false", "2,true", "3,false", "3,true"})
    void canceledRenewalWithdrawsLiveHealthBeforeOrAfterSummaryUpdate(int cancelAt, boolean recoverDuringCancel)
            throws Exception {
        Long incident = openIncidentWithUnevaluatedRecovery();
        String node = SentinelLeadership.nodeId();
        String health = (String) field(SentinelLeadership.class, "OBSERVATION_LEASE_NAME").get(null);
        long epoch = NodeLeaseRepository.getNodeLease(health).getLeaseEpoch();
        assertTrue(NodeLeaseRepository.listHealthyObservationNodeIds().contains(node));
        startBlockedHeartbeatWrite(row(node, "RECEIVING", 7));
        AtomicInteger checks = new AtomicInteger();
        try (var admissions = mockStatic(PendingConnectorObservations.class, CALLS_REAL_METHODS)) {
            admissions.when(PendingConnectorObservations::hasUnhealthyObservations).thenAnswer(call -> {
                // The first check follows presence. The next two follow the health
                // lease lock and the late DISCONNECTED summary UPDATE respectively.
                int check = checks.incrementAndGet();
                if (check == 1) PendingConnectorObservations.observe(row(node, "DISCONNECTED", 0), () -> true);
                if (check == cancelAt) {
                    // Advance the pending age across the stall threshold without sleeping.
                    @SuppressWarnings("unchecked")
                    var pending = (Map<Object, PendingConnectorObservations.PendingObservation>)
                            field(PendingConnectorObservations.class, "pending").get(null);
                    pending.replaceAll((key, value) -> CHANNEL.equals(value.row().getChannelId())
                            ? new PendingConnectorObservations.PendingObservation(value.row(), value.observedThrough(),
                                    System.nanoTime() - TimeUnit.SECONDS.toNanos(5), false) : value);
                }
                Object unhealthy = call.callRealMethod();
                if (check == cancelAt && recoverDuringCancel) {
                    release.countDown();
                    ownedWorker.submit(() -> { }).get(3, TimeUnit.SECONDS);
                    PendingConnectorObservations.flush();
                }
                return unhealthy;
            });
            SentinelLeadership.heartbeat(generation());
        }
        assertEquals(cancelAt, checks.get());
        assertEquals(recoverDuringCancel, !PendingConnectorObservations.isPending(CHANNEL, 0));
        var deployment = NodeLeaseRepository.listActiveConnectorDeployments(CHANNEL).get(0).get(node);
        assertEquals(deployed, deployment.deployedTime());
        assertFalse(deployment.observationHealthy());
        assertEquals(epoch + 1, NodeLeaseRepository.getNodeLease(health).getLeaseEpoch());
        assertPeerRetainsIncident(incident);

        release.countDown();
        ownedWorker.submit(() -> { }).get(3, TimeUnit.SECONDS);
        PendingConnectorObservations.flush();
        SentinelLeadership.heartbeat(generation());
        assertTrue(NodeLeaseRepository.listHealthyObservationNodeIds().contains(node));
        evaluateAsPeer();
        TriggerState trigger = TriggerStateRepository.getTriggerState(monitor.getId(), CHANNEL, 0);
        assertEquals(TriggerStatus.PROBLEM, trigger.getState());
        assertEquals(incident, trigger.getOpenAlertEventId());
        assertEquals(AlertStatus.PROBLEM, AlertEventRepository.getAlertEvent(incident).getStatus());
        dispatch.verify(() -> ActionDispatcher.onAlertResolved(any(), any()), never());
        dispatch.verify(() -> ActionDispatcher.onAlertOpened(any(), any()), never());
    }

    @Test
    void retiredHeartbeatCannotExpireLiveHealthOrPublishLateSummary() throws Exception {
        openIncidentWithUnevaluatedRecovery();
        String node = SentinelLeadership.nodeId();
        String health = (String) field(SentinelLeadership.class, "OBSERVATION_LEASE_NAME").get(null);
        NodeLease live = NodeLeaseRepository.getNodeLease(health);
        long generation = generation();
        startBlockedHeartbeatWrite(row(node, "RECEIVING", 7));
        AtomicInteger checks = new AtomicInteger();
        try (var admissions = mockStatic(PendingConnectorObservations.class, CALLS_REAL_METHODS)) {
            admissions.when(PendingConnectorObservations::hasUnhealthyObservations).thenAnswer(call -> {
                int check = checks.incrementAndGet();
                if (check == 1) PendingConnectorObservations.observe(row(node, "DISCONNECTED", 0), () -> true);
                if (check == 3) {
                    field(SentinelLeadership.class, "lifecycleGeneration").setLong(null, generation + 1);
                    return true;
                }
                return false;
            });
            SentinelLeadership.heartbeat(generation);
        }
        assertEquals(generation + 1, generation());
        NodeLease retained = NodeLeaseRepository.getNodeLease(health);
        assertEquals(live.getLeaseEpoch(), retained.getLeaseEpoch());
        assertEquals(live.getExpiresTime(), retained.getExpiresTime());
        var deployment = NodeLeaseRepository.listActiveConnectorDeployments(CHANNEL).get(0).get(node);
        assertTrue(deployment.observationHealthy());
        assertTrue(deployment.pendingStatus().contains("RECEIVING"));
        assertFalse(deployment.pendingStatus().contains("DISCONNECTED"));
        release.countDown();
        ownedWorker.submit(() -> { }).get(3, TimeUnit.SECONDS);
    }

    @Test
    void peerCannotCombineOlderPendingSummaryWithRestoredHealth() throws Exception {
        Long incident = openIncident(false);
        String node = SentinelLeadership.nodeId();
        long generation = generation();
        PendingConnectorObservations.observe(row(node, "IDLE", 30), () -> true);
        try (var failed = mockStatic(ConnectorStatusRepository.class)) {
            failed.when(() -> ConnectorStatusRepository.insertConnectorStatusEvent(any()))
                    .thenThrow(new IllegalStateException("first recovery write failed"));
            PendingConnectorObservations.flush();
        }

        Field retryInFlight = field(PendingConnectorObservations.class, "retryInFlight");
        assertFalse(retryInFlight.getBoolean(null));
        retryInFlight.setBoolean(null, true);
        try {
            SentinelLeadership.heartbeat(generation);
        } finally {
            retryInFlight.setBoolean(null, false);
        }
        assertFalse(NodeLeaseRepository.listHealthyObservationNodeIds().contains(node));
        PendingConnectorObservations.flush();
        assertEquals("IDLE", ConnectorStatusRepository.listLatestConnectorStatusEvents(CHANNEL).get(0).getNewState());
        startBlockedHeartbeatWrite(row(node, "DISCONNECTED", 0));

        try (var leases = mockStatic(NodeLeaseRepository.class, CALLS_REAL_METHODS)) {
            leases.when(() -> NodeLeaseRepository.listActiveConnectorDeployments(CHANNEL)).thenAnswer(invocation -> {
                Object previousSnapshot = invocation.callRealMethod();
                SentinelLeadership.heartbeat(generation);
                assertTrue(NodeLeaseRepository.listHealthyObservationNodeIds().contains(node));
                return previousSnapshot;
            });
            assertPeerRetainsIncident(incident);
        }
        var nextSnapshot = NodeLeaseRepository.listActiveConnectorDeployments(CHANNEL).get(0).get(node);
        assertTrue(nextSnapshot.observationHealthy());
        assertTrue(nextSnapshot.pendingStatus().contains("DISCONNECTED"));
        release.countDown();
        ownedWorker.submit(() -> { }).get(3, TimeUnit.SECONDS);
    }

    @Test
    void peerCannotMixPriorPresenceWithLateRecoveryCommit() throws Exception {
        Long incident = openIncident(false);
        String node = SentinelLeadership.nodeId();
        SentinelConnectorStatusListener listener = new SentinelConnectorStatusListener();
        try {
            listener.processEvent(new ConnectorCountEvent(CHANNEL, 0, "TCP",
                    ConnectionStatusEventType.IDLE, "", (Boolean) null));
            createBlockedWorker();
            field(PendingConnectorObservations.class, "retryExecutor").set(null, ownedWorker);
            PendingConnectorObservations.requestFlush(generation(), false);
            assertTrue(entered.await(3, TimeUnit.SECONDS));

            AtomicBoolean published = new AtomicBoolean();
            try (var leases = mockStatic(NodeLeaseRepository.class, CALLS_REAL_METHODS)) {
                leases.when(() -> NodeLeaseRepository.listActiveConnectorDeployments(CHANNEL)).thenAnswer(call -> {
                    Object snapshot = call.callRealMethod();
                    if (published.compareAndSet(false, true)) {
                        // Complete the recovery before admitting the disconnect. The
                        // row's confirmation alone cannot know about this later callback.
                        release.countDown();
                        ownedWorker.submit(() -> { }).get(3, TimeUnit.SECONDS);
                        var recovery = ConnectorStatusRepository.listLatestConnectorStatusEvents(CHANNEL).get(0);
                        assertEquals("IDLE", recovery.getNewState());
                        assertEquals("null", recovery.writeConfirmation());
                        listener.processEvent(new ConnectorCountEvent(CHANNEL, 0, "TCP",
                                ConnectionStatusEventType.DISCONNECTED, "", false));
                        Field retryInFlight = field(PendingConnectorObservations.class, "retryInFlight");
                        retryInFlight.setBoolean(null, true);
                        try {
                            SentinelLeadership.heartbeat(generation());
                        } finally {
                            retryInFlight.setBoolean(null, false);
                        }
                        var deployment = NodeLeaseRepository.listActiveConnectorDeployments(CHANNEL).get(0).get(node);
                        assertTrue(deployment.observationHealthy());
                        assertTrue(deployment.pendingStatus().contains("DISCONNECTED"));
                        assertEquals("IDLE", ConnectorStatusRepository.getLatestConnectorStatusEvent(CHANNEL, 0).getNewState());
                        assertEquals("DISCONNECTED", PendingConnectorObservations.pendingState(CHANNEL, 0).state());
                    }
                    return snapshot;
                });
                evaluateAsPeer(Instant.now());
            }
            assertTrue(published.get());
            TriggerState retained = TriggerStateRepository.getTriggerState(monitor.getId(), CHANNEL, 0);
            assertEquals(TriggerStatus.INSUFFICIENT_DATA, retained.getState());
            assertEquals(incident, retained.getOpenAlertEventId());
            assertEquals(AlertStatus.PROBLEM, AlertEventRepository.getAlertEvent(incident).getStatus());
            dispatch.verify(() -> ActionDispatcher.onAlertResolved(any(), any()), never());
        } finally {
            listener.shutdown();
            release.countDown();
        }
    }

    @Test
    void peerAllowsBriefAlertableStatesOnRecoveredConnectorWhileAnotherConnectorIsPending() throws Exception {
        when(engine.getDeployedChannel(CHANNEL).getMetaDataIds()).thenReturn(List.of(0, 1));
        Long incident = openIdleIncident();
        String node = SentinelLeadership.nodeId();
        PendingConnectorObservations.observe(row(node, "RECEIVING", 120), () -> true);
        PendingConnectorObservations.flush();
        ConnectorStatusEvent destination = row(node, "CONNECTED", 120);
        destination.setMetadataId(1);
        ConnectorStatusRepository.insertConnectorStatusEvent(destination);

        startBlockedHeartbeatWrite(row(node, "IDLE", 30));
        ConnectorStatusEvent pendingDestination = row(node, "IDLE", 90);
        pendingDestination.setMetadataId(1);
        PendingConnectorObservations.observe(pendingDestination, () -> true);
        SentinelLeadership.heartbeat(generation());

        evaluateAsPeer();
        assertEquals(TriggerStatus.OK, TriggerStateRepository.getTriggerState(monitor.getId(), CHANNEL, 0).getState());
        assertEquals(TriggerStatus.INSUFFICIENT_DATA, TriggerStateRepository.getTriggerState(monitor.getId(), CHANNEL, 1).getState());
        assertEquals(AlertStatus.RESOLVED, AlertEventRepository.getAlertEvent(incident).getStatus());
        dispatch.verify(() -> ActionDispatcher.onAlertResolved(any(), any()), times(1));

        release.countDown();
        ownedWorker.submit(() -> { }).get(3, TimeUnit.SECONDS);
    }

    private void evaluateAsPeer() {
        evaluateAsPeer(now);
    }

    private void evaluateAsPeer(Instant evaluationTime) {
        try (var peer = mockStatic(SentinelLeadership.class, CALLS_REAL_METHODS)) {
            peer.when(SentinelLeadership::nodeId).thenReturn("retry-test-peer");
            TriggerEvaluatorJob.evaluateMonitor(monitor, evaluationTime);
        }
    }

    @ParameterizedTest
    @CsvSource({"DISCONNECTED,false,false", "DISCONNECTED,true,true", "RECEIVING,false,true", "RECEIVING,true,false"})
    void peerRetainsIncidentWhenDisconnectSupersedesRecoveryAfterHeartbeat(String previousState,
            boolean failDisconnect, boolean beginCommit) throws Exception {
        Long incident = openIncident(false);
        String node = SentinelLeadership.nodeId();
        PendingConnectorObservations.observe(row(node, previousState, 30), () -> true);
        PendingConnectorObservations.flush();
        SentinelConnectorStatusListener listener = new SentinelConnectorStatusListener();
        try {
            listener.processEvent(new ConnectorCountEvent(CHANNEL, 0, "TCP",
                    ConnectionStatusEventType.IDLE, "", (Boolean) null));
            createBlockedWorker(beginCommit);
            field(PendingConnectorObservations.class, "retryExecutor").set(null, ownedWorker);
            PendingConnectorObservations.requestFlush(generation(), false);
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            SentinelLeadership.heartbeat(generation());
            var deployment = NodeLeaseRepository.listActiveConnectorDeployments(CHANNEL).get(0).get(node);
            assertTrue(deployment.observationHealthy());
            assertTrue(deployment.pendingStatus().contains("IDLE"));
            listener.processEvent(new ConnectorCountEvent(CHANNEL, 0, "TCP",
                    ConnectionStatusEventType.DISCONNECTED, "", false));
        } finally {
            listener.shutdown();
            release.countDown();
        }
        ownedWorker.submit(() -> { }).get(3, TimeUnit.SECONDS);
        if (failDisconnect) {
            try (var failed = mockStatic(ConnectorStatusRepository.class)) {
                failed.when(() -> ConnectorStatusRepository.insertConnectorStatusEvent(any()))
                        .thenThrow(new IllegalStateException("disconnect write unavailable"));
                PendingConnectorObservations.flush();
            }
            assertTrue(PendingConnectorObservations.pendingState(CHANNEL, 0).unhealthy());
        }
        var durable = ConnectorStatusRepository.getLatestConnectorStatusEvent(CHANNEL, 0);
        assertEquals("IDLE", durable.getNewState());
        assertEquals(previousState, durable.getPreviousState());
        assertEquals("DISCONNECTED", PendingConnectorObservations.pendingState(CHANNEL, 0).state());

        evaluateAsPeer(Instant.now());
        TriggerState retained = TriggerStateRepository.getTriggerState(monitor.getId(), CHANNEL, 0);
        assertEquals(TriggerStatus.INSUFFICIENT_DATA, retained.getState());
        assertEquals(incident, retained.getOpenAlertEventId());
        assertEquals(AlertStatus.PROBLEM, AlertEventRepository.getAlertEvent(incident).getStatus());
        dispatch.verify(() -> ActionDispatcher.onAlertResolved(any(), any()), never());

        PendingConnectorObservations.flush();
        assertEquals("DISCONNECTED", ConnectorStatusRepository.getLatestConnectorStatusEvent(CHANNEL, 0).getNewState());
        ConnectorStatusEvent recovery = row(node, "CONNECTED", 0);
        recovery.setChangedTime(Instant.now());
        PendingConnectorObservations.observe(recovery, () -> true);
        PendingConnectorObservations.flush();
        SentinelLeadership.heartbeat(generation());
        evaluateAsPeer(Instant.now());
        assertEquals(AlertStatus.RESOLVED, AlertEventRepository.getAlertEvent(incident).getStatus());
        dispatch.verify(() -> ActionDispatcher.onAlertResolved(any(), any()), times(1));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void peerRetainsIncidentWhenDisconnectArrivesDuringRecoveryPublication(boolean failLookup) throws Exception {
        Long incident = openIncident(false);
        String node = SentinelLeadership.nodeId();
        startBlockedHeartbeatWrite(row(node, "IDLE", 30));
        SentinelLeadership.heartbeat(generation());
        var deployment = NodeLeaseRepository.listActiveConnectorDeployments(CHANNEL).get(0).get(node);
        assertTrue(deployment.observationHealthy());
        assertTrue(deployment.pendingStatus().contains("IDLE"));

        // The writer has already checked deployment before INSERT. Admit the next
        // transition during its second check, after commit and before cache publication.
        var disconnect = row(node, "DISCONNECTED", 10);
        Channel channel = engine.getDeployedChannel(CHANNEL);
        when(engine.getDeployedChannel(CHANNEL)).thenAnswer(call -> {
            PendingConnectorObservations.observe(disconnect, () -> true);
            if (failLookup) throw new IllegalStateException("deployment lookup unavailable");
            return channel;
        }).thenReturn(channel);
        release.countDown();
        ownedWorker.submit(() -> { }).get(3, TimeUnit.SECONDS);

        var durable = ConnectorStatusRepository.listLatestConnectorStatusEvents(CHANNEL).get(0);
        assertEquals("IDLE", durable.getNewState());
        assertEquals("DISCONNECTED", PendingConnectorObservations.pendingState(CHANNEL, 0).state());
        assertPeerRetainsIncident(incident);
        assertEquals(new NodeLeaseRepository.ConnectorStatusOnset("DISCONNECTED", disconnect.getChangedTime()),
                Json.read(durable.writeConfirmation(), NodeLeaseRepository.ConnectorStatusOnset.class));

        PendingConnectorObservations.flush();
        SentinelLeadership.heartbeat(generation());
        evaluateAsPeer();
        assertEquals(incident, TriggerStateRepository.getTriggerState(monitor.getId(), CHANNEL, 0).getOpenAlertEventId());
        dispatch.verify(() -> ActionDispatcher.onAlertOpened(any(), any()), never());
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 101})
    void peerAllowsEarlierDurableIdleDuringAdjacentSafeTraffic(int offsetMillis) throws Exception {
        Long incident = openIncident(false);
        String node = SentinelLeadership.nodeId();
        Instant onset = now.minusSeconds(2).truncatedTo(ChronoUnit.SECONDS).plusMillis(offsetMillis);
        ConnectorStatusEvent idle = row(node, "IDLE", 0);
        idle.setChangedTime(onset);
        PendingConnectorObservations.observe(idle, () -> true);
        PendingConnectorObservations.flush();
        ConnectorStatusEvent receiving = row(node, "RECEIVING", 0);
        receiving.setChangedTime(onset.plusMillis(125));
        PendingConnectorObservations.observe(receiving, () -> true);
        ConnectorStatusEvent nextIdle = row(node, "IDLE", 0);
        nextIdle.setChangedTime(onset.plusMillis(250));
        startBlockedHeartbeatWrite(nextIdle);
        SentinelLeadership.heartbeat(generation());

        assertEquals(onset, ConnectorStatusRepository.getLatestConnectorStatusEvent(CHANNEL, 0).getChangedTime());
        evaluateAsPeer();
        assertEquals(AlertStatus.RESOLVED, AlertEventRepository.getAlertEvent(incident).getStatus());
        dispatch.verify(() -> ActionDispatcher.onAlertResolved(any(), any()), times(1));
    }

    private void assertPeerRetainsIncident(Long incident) {
        evaluateAsPeer();
        TriggerState retained = TriggerStateRepository.getTriggerState(monitor.getId(), CHANNEL, 0);
        assertEquals(TriggerStatus.INSUFFICIENT_DATA, retained.getState());
        assertEquals(incident, retained.getOpenAlertEventId());
        assertEquals(AlertStatus.PROBLEM, AlertEventRepository.getAlertEvent(incident).getStatus());
        dispatch.verify(() -> ActionDispatcher.onAlertResolved(any(), any()), never());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void alertableWriteOverlappingReadCannotResolveIncident(boolean commitAfterRead) throws Exception {
        Long incident = openIncidentWithUnevaluatedRecovery();
        String node = SentinelLeadership.nodeId();
        Future<?> write = startBlockedWrite(row(node, "DISCONNECTED", 20));

        if (commitAfterRead) {
            try (var repository = mockStatic(ConnectorStatusRepository.class, CALLS_REAL_METHODS)) {
                repository.when(() -> ConnectorStatusRepository.listLatestConnectorStatusEvents(CHANNEL))
                        .thenAnswer(invocation -> {
                            Object persisted = invocation.callRealMethod();
                            release.countDown();
                            write.get(3, TimeUnit.SECONDS);
                            PendingConnectorObservations.observe(row(node, "CONNECTED", 10), () -> true);
                            return persisted;
                        });
                TriggerEvaluatorJob.evaluateMonitor(monitor, now);
            }
        } else {
            PendingConnectorObservations.observe(row(node, "CONNECTED", 10), () -> true);
            TriggerEvaluatorJob.evaluateMonitor(monitor, now);
            release.countDown();
            write.get(3, TimeUnit.SECONDS);
        }

        TriggerState retained = TriggerStateRepository.getTriggerState(monitor.getId(), CHANNEL, 0);
        assertEquals(TriggerStatus.INSUFFICIENT_DATA, retained.getState());
        assertEquals(incident, retained.getOpenAlertEventId());
        assertEquals(AlertStatus.PROBLEM, AlertEventRepository.getAlertEvent(incident).getStatus());
        dispatch.verify(() -> ActionDispatcher.onAlertResolved(any(), any()), never());

        PendingConnectorObservations.flush();
        TriggerEvaluatorJob.evaluateMonitor(monitor, now.plusSeconds(1));
        assertEquals(AlertStatus.RESOLVED, AlertEventRepository.getAlertEvent(incident).getStatus());
        dispatch.verify(() -> ActionDispatcher.onAlertResolved(any(), any()), times(1));
    }

    @Test
    void selectedDisconnectCannotResolveIncidentWhileWriterChecksInventory() {
        Long incident = openIncidentWithUnevaluatedRecovery();
        String node = SentinelLeadership.nodeId();
        Channel channel = engine.getDeployedChannel(CHANNEL);
        when(engine.getDeployedChannel(CHANNEL)).thenAnswer(invocation -> {
            PendingConnectorObservations.observe(row(node, "CONNECTED", 10), () -> true);
            TriggerEvaluatorJob.evaluateMonitor(monitor, now);
            return channel;
        }).thenReturn(channel);

        PendingConnectorObservations.observe(row(node, "DISCONNECTED", 20), () -> true);
        PendingConnectorObservations.flush();

        assertEquals("DISCONNECTED", ConnectorStatusRepository.listLatestConnectorStatusEvents(CHANNEL).get(0).getNewState());
        TriggerState retained = TriggerStateRepository.getTriggerState(monitor.getId(), CHANNEL, 0);
        assertEquals(TriggerStatus.INSUFFICIENT_DATA, retained.getState());
        assertEquals(incident, retained.getOpenAlertEventId());
        assertEquals(AlertStatus.PROBLEM, AlertEventRepository.getAlertEvent(incident).getStatus());
        dispatch.verify(() -> ActionDispatcher.onAlertResolved(any(), any()), never());

        PendingConnectorObservations.flush();
        TriggerEvaluatorJob.evaluateMonitor(monitor, now.plusSeconds(1));
        assertEquals(AlertStatus.RESOLVED, AlertEventRepository.getAlertEvent(incident).getStatus());
        dispatch.verify(() -> ActionDispatcher.onAlertResolved(any(), any()), times(1));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1})
    void safeOrUnrelatedOverlapPreservesDurableRecovery(int writingMetadataId) throws Exception {
        when(engine.getDeployedChannel(CHANNEL).getMetaDataIds()).thenReturn(List.of(0, 1));
        Long incident = openIncidentWithUnevaluatedRecovery();
        String state = writingMetadataId == 0 ? "RECEIVING" : "DISCONNECTED";
        ConnectorStatusEvent writing = row(SentinelLeadership.nodeId(), state, 20);
        writing.setMetadataId(writingMetadataId);
        Future<?> write = startBlockedWrite(writing);

        TriggerEvaluatorJob.evaluateMonitor(monitor, now);
        assertEquals(TriggerStatus.OK, TriggerStateRepository.getTriggerState(monitor.getId(), CHANNEL, 0).getState());
        assertEquals(AlertStatus.RESOLVED, AlertEventRepository.getAlertEvent(incident).getStatus());
        dispatch.verify(() -> ActionDispatcher.onAlertResolved(any(), any()), times(1));

        release.countDown();
        write.get(3, TimeUnit.SECONDS);
    }

    @Test
    void selectedWriteAndReplacementMustBothPreserveAnImmediateBreach() throws Exception {
        String node = SentinelLeadership.nodeId();
        ConnectorStatusRepository.insertConnectorStatusEvent(row(node, "IDLE", 120));
        startBlockedHeartbeatWrite(row(node, "RECEIVING", 30));
        PendingConnectorObservations.observe(row(node, "IDLE", 20), () -> true);
        SentinelLeadership.heartbeat(generation());
        assertImmediateBreachRequiresAgreement();
        release.countDown();
        ownedWorker.submit(() -> { }).get(3, TimeUnit.SECONDS);
        PendingConnectorObservations.flush();
    }

    private void assertImmediateBreachRequiresAgreement() {
        // Check both an in-process read and a peer with only the heartbeat summary.
        for (boolean peer : List.of(false, true)) {
            try (var leadership = mockStatic(SentinelLeadership.class, CALLS_REAL_METHODS)) {
                if (peer) leadership.when(SentinelLeadership::nodeId).thenReturn("retry-test-peer");
                monitor.setConfigJson("{\"alertOnStates\":[\"IDLE\",\"RECEIVING\"]}");
                assertEquals(EvaluationOutcome.Result.BREACH,
                        ConnectionStatusEvaluator.evaluate(monitor, CHANNEL, now).get(0).outcome.getResult());
                monitor.setConfigJson("{\"alertOnStates\":[\"IDLE\"]}");
                assertEquals(EvaluationOutcome.Result.INSUFFICIENT_DATA,
                        ConnectionStatusEvaluator.evaluate(monitor, CHANNEL, now).get(0).outcome.getResult());
                monitor.setConfigJson("{\"alertOnStates\":[\"IDLE\",\"RECEIVING\"],\"minDurationSeconds\":1}");
                assertEquals(EvaluationOutcome.Result.INSUFFICIENT_DATA,
                        ConnectionStatusEvaluator.evaluate(monitor, CHANNEL, now).get(0).outcome.getResult());
            }
        }
    }

    @Test
    void laterMatchingWriteCannotEraseAConflictingWriteDuringTheRead() {
        monitor.setConfigJson("{\"alertOnStates\":[\"IDLE\"]}");
        String node = SentinelLeadership.nodeId();
        SentinelLeadership.heartbeat(8200L);
        ConnectorStatusRepository.insertConnectorStatusEvent(row(node, "IDLE", 120));
        try (var repository = mockStatic(ConnectorStatusRepository.class, CALLS_REAL_METHODS)) {
            repository.when(() -> ConnectorStatusRepository.listLatestConnectorStatusEvents(CHANNEL)).thenAnswer(call -> {
                Object persisted = call.callRealMethod();
                PendingConnectorObservations.observe(row(node, "RECEIVING", 30), () -> true);
                PendingConnectorObservations.flush();
                PendingConnectorObservations.observe(row(node, "IDLE", 20), () -> true);
                PendingConnectorObservations.flush();
                assertFalse(PendingConnectorObservations.isPending(CHANNEL, 0));
                return persisted;
            });
            assertEquals(EvaluationOutcome.Result.INSUFFICIENT_DATA,
                    ConnectionStatusEvaluator.evaluate(monitor, CHANNEL, now).get(0).outcome.getResult());
        }
        assertEquals(EvaluationOutcome.Result.BREACH,
                ConnectionStatusEvaluator.evaluate(monitor, CHANNEL, now).get(0).outcome.getResult());
    }

    @Test
    void pendingTrafficCannotMaskAlertableStatesOrFailedWrites() {
        String node = SentinelLeadership.nodeId();
        SentinelLeadership.heartbeat(8200L);
        PendingConnectorObservations.observe(row(node, "IDLE", 30), () -> true);
        PendingConnectorObservations.flush();
        PendingConnectorObservations.observe(row(node, "RECEIVING", 20), () -> true);
        for (String state : List.of("RECEIVING", "IDLE")) {
            monitor.setConfigJson("{\"alertOnStates\":[\"" + state + "\"]}");
            assertEquals(EvaluationOutcome.Result.INSUFFICIENT_DATA,
                    ConnectionStatusEvaluator.evaluate(monitor, CHANNEL, now).get(0).outcome.getResult());
        }
        monitor.setConfigJson("{}");
        try (var failed = mockStatic(ConnectorStatusRepository.class)) {
            failed.when(() -> ConnectorStatusRepository.insertConnectorStatusEvent(any()))
                    .thenThrow(new IllegalStateException("write failed"));
            PendingConnectorObservations.flush();
        }
        assertEquals(EvaluationOutcome.Result.INSUFFICIENT_DATA,
                ConnectionStatusEvaluator.evaluate(monitor, CHANNEL, now).get(0).outcome.getResult());
        monitor.setConfigJson("{\"alertOnStates\":[\"IDLE\",\"RECEIVING\"]}");
        assertEquals(EvaluationOutcome.Result.INSUFFICIENT_DATA,
                ConnectionStatusEvaluator.evaluate(monitor, CHANNEL, now).get(0).outcome.getResult());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void blockedHeartbeatRetryDoesNotExpireInventoryOrResolveIncident(boolean healthyPeer) throws Exception {
        Long incident = openIncident(healthyPeer);
        stageAndStartBlockedRetry();
        try (MockedStatic<PendingConnectorObservations> remoteView = mockStatic(PendingConnectorObservations.class, CALLS_REAL_METHODS)) {
            // Model a peer evaluator: it cannot inspect this node's local dirty map.
            remoteView.when(() -> PendingConnectorObservations.pendingState(CHANNEL, 0)).thenReturn(null);
            for (int pass = 0; pass < 3; pass++) {
                expireThisNodesLeases();
                assertTimeout(Duration.ofSeconds(2), () -> SentinelLeadership.heartbeat(generation()));
                assertEquals(1, attempts.get(), "no queued or parallel retry may accumulate behind blocked JDBC");
                assertTrue(NodeLeaseRepository.listActiveDeployedChannelIds().contains(CHANNEL), this::snapshot);
                assertTrue(NodeLeaseRepository.listActiveConnectorDeployments(CHANNEL).get(0)
                        .containsKey(SentinelLeadership.nodeId()));
                assertFalse(NodeLeaseRepository.listHealthyObservationNodeIds().contains(SentinelLeadership.nodeId()));
                NodeLease leader = NodeLeaseRepository.getNodeLease("sentinel-engine");
                assertEquals(SentinelLeadership.nodeId(), leader.getNodeId());
                assertTrue(leader.getExpiresTime().isAfter(NodeLeaseRepository.getDatabaseTime()), this::snapshot);
                assertEquals(EvaluationOutcome.Result.INSUFFICIENT_DATA,
                        ConnectionStatusEvaluator.evaluate(monitor, CHANNEL, now.plusSeconds(91 + pass)).get(0).outcome.getResult());
                TriggerEvaluatorJob.evaluateMonitor(monitor, now.plusSeconds(91 + pass));
                TriggerState retained = TriggerStateRepository.getTriggerState(monitor.getId(), CHANNEL, 0);
                assertEquals(incident, retained.getOpenAlertEventId());
                assertEquals(TriggerStatus.INSUFFICIENT_DATA, retained.getState());
                assertEquals(AlertStatus.PROBLEM, AlertEventRepository.getAlertEvent(incident).getStatus());
            }
            dispatch.verify(() -> ActionDispatcher.onAlertResolved(any(), any()), never());
        }
        release.countDown();
        awaitRetryComplete();
        SentinelLeadership.heartbeat(generation());
        TriggerEvaluatorJob.evaluateMonitor(monitor, now.plusSeconds(96));
        TriggerEvaluatorJob.evaluateMonitor(monitor, now.plusSeconds(97));
        assertEquals(AlertStatus.RESOLVED, AlertEventRepository.getAlertEvent(incident).getStatus());
        dispatch.verify(() -> ActionDispatcher.onAlertResolved(any(), any()), times(1));
    }

    @Test
    void observationTimerPersistsWhileHeartbeatWaitsForPresenceLock() throws Exception {
        createBlockedWorker();
        release.countDown();
        field(PendingConnectorObservations.class, "retryExecutor").set(null, ownedWorker);
        SentinelLeadership.startHeartbeat();
        long generation = generation();
        ScheduledExecutorService scheduler = (ScheduledExecutorService)
                field(SentinelLeadership.class, "heartbeatExecutor").get(null);
        CountDownLatch heartbeatReachedInventory = new CountDownLatch(1);

        try (Connection lock = DriverManager.getConnection(url); Statement statement = lock.createStatement()) {
            lock.setAutoCommit(false);
            statement.executeUpdate("LOCK TABLE sentinel_channel_presence IN EXCLUSIVE MODE");
            // Run a real pass on the scheduled executor without waiting for the
            // 30-second recurring heartbeat interval.
            Future<?> heartbeat = scheduler.submit(() -> {
                try (var controllers = mockStatic(ControllerFactory.class);
                        var sqlConfig = mockStatic(SqlConfig.class)) {
                    controllers.when(ControllerFactory::getFactory).thenAnswer(invocation -> {
                        heartbeatReachedInventory.countDown();
                        return factory;
                    });
                    sqlConfig.when(SqlConfig::getInstance).thenReturn(sql);
                    SentinelLeadership.heartbeat(generation);
                }
            });
            try {
                assertTrue(heartbeatReachedInventory.await(3, TimeUnit.SECONDS));
                PendingConnectorObservations.observe(row(SentinelLeadership.nodeId(), "DISCONNECTED", 10), () -> true);
                assertTrue(entered.await(3, TimeUnit.SECONDS),
                        "the observation timer must dispatch while the heartbeat waits for the presence lock");
                awaitRetryComplete();
                assertFalse(heartbeat.isDone(), "the heartbeat must still be blocked during the observation write");
                assertEquals("DISCONNECTED", ConnectorStatusRepository.listLatestConnectorStatusEvents(CHANNEL).get(0)
                        .getNewState());
                assertEquals(1, attempts.get());
            } finally {
                lock.rollback();
                heartbeat.get(5, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    void repeatedStopRestartCannotMultiplyBlockedWorkersOrPublishOldGeneration() throws Exception {
        openIncident(true);
        stageAndStartBlockedRetry();
        for (int restart = 0; restart < 3; restart++) {
            SentinelLeadership.stopHeartbeat();
            SentinelLeadership.startHeartbeat();
            assertSame(ownedWorker, field(PendingConnectorObservations.class, "retryExecutor").get(null),
                    "restart must retain the blocked worker instead of creating another JDBC writer");
            assertEquals(1, attempts.get());
            assertTrue(PendingConnectorObservations.isPending(CHANNEL, 0));
            assertFalse(NodeLeaseRepository.listHealthyObservationNodeIds().contains(SentinelLeadership.nodeId()));
        }
        release.countDown();
        assertTrue(ownedWorker.awaitTermination(5, TimeUnit.SECONDS));
        assertTrue(PendingConnectorObservations.isPending(CHANNEL, 0), "old lifecycle cannot clear current retry intent");
        assertNull(CollectorState.getInstance().getConnectorState(CHANNEL, 0), "old lifecycle cannot publish cache state");
        // Complete retained intent synchronously on the current generation;
        // this test's worker intentionally ignores stop interrupts until released.
        PendingConnectorObservations.flush();
        assertFalse(PendingConnectorObservations.isPending(CHANNEL, 0));
        assertEquals("CONNECTED", CollectorState.getInstance().getConnectorState(CHANNEL, 0).state.name());
    }

    private Long openIncident(boolean healthyPeer) {
        ConnectorStatusRepository.insertConnectorStatusEvent(row(SentinelLeadership.nodeId(), "DISCONNECTED", 60));
        SentinelLeadership.heartbeat(8200L);
        if (healthyPeer) {
            NodeLeaseRepository.refreshNodePresence("sentinel-presence-retry-peer", "retry-peer", 90,
                    Map.of(CHANNEL, new NodeLeaseRepository.ChannelDeployment(Set.of(0), deployed)), () -> true);
            NodeLeaseRepository.refreshObservationHealth("sentinel-observation-retry-peer", "retry-peer", 90, () -> true);
            ConnectorStatusRepository.insertConnectorStatusEvent(row("retry-peer", "CONNECTED", 60));
        }
        TriggerEvaluatorJob.evaluateMonitor(monitor, now);
        Long incident = TriggerStateRepository.getTriggerState(monitor.getId(), CHANNEL, 0).getOpenAlertEventId();
        assertNotNull(incident); dispatch.reset(); return incident;
    }

    private Long openIdleIncident() {
        return openIdleIncident(60);
    }

    private Long openIdleIncident(int minDurationSeconds) {
        monitor.setConfigJson("{\"alertOnStates\":[\"IDLE\"],\"minDurationSeconds\":" + minDurationSeconds + "}");
        ConnectorStatusRepository.insertConnectorStatusEvent(row(SentinelLeadership.nodeId(), "IDLE", 240));
        SentinelLeadership.heartbeat(8200L);
        TriggerEvaluatorJob.evaluateMonitor(monitor, now.minusSeconds(150));
        Long incident = TriggerStateRepository.getTriggerState(monitor.getId(), CHANNEL, 0).getOpenAlertEventId();
        assertNotNull(incident);
        dispatch.reset();
        return incident;
    }

    private Long openIncidentWithUnevaluatedRecovery() {
        Long incident = openIncident(false);
        PendingConnectorObservations.observe(row(SentinelLeadership.nodeId(), "IDLE", 30), () -> true);
        PendingConnectorObservations.flush();
        return incident;
    }

    private void startBlockedHeartbeatWrite(ConnectorStatusEvent observation) throws Exception {
        PendingConnectorObservations.observe(observation, () -> true);
        createBlockedWorker();
        field(PendingConnectorObservations.class, "retryExecutor").set(null, ownedWorker);
        PendingConnectorObservations.requestFlush(generation(), true);
        assertTrue(entered.await(3, TimeUnit.SECONDS), "isolated JDBC writer must reach the insert");
    }

    private Future<?> startBlockedWrite(ConnectorStatusEvent observation) throws InterruptedException {
        PendingConnectorObservations.observe(observation, () -> true);
        createBlockedWorker();
        Future<?> write = ownedWorker.submit(PendingConnectorObservations::flush);
        assertTrue(entered.await(3, TimeUnit.SECONDS), "isolated JDBC writer must reach the insert");
        return write;
    }

    private void stageAndStartBlockedRetry() throws Exception {
        try (MockedStatic<ConnectorStatusRepository> insert = mockStatic(ConnectorStatusRepository.class)) {
            insert.when(() -> ConnectorStatusRepository.insertConnectorStatusEvent(any()))
                    .thenThrow(new IllegalStateException("first write unavailable"));
            PendingConnectorObservations.observe(row(SentinelLeadership.nodeId(), "CONNECTED", 5), () -> true);
            PendingConnectorObservations.flush();
        }
        assertTrue(PendingConnectorObservations.isPending(CHANNEL, 0));
        createBlockedWorker();
        field(PendingConnectorObservations.class, "retryExecutor").set(null, ownedWorker);
        SentinelLeadership.startHeartbeat();
        assertTrue(entered.await(3, TimeUnit.SECONDS), "heartbeat must schedule its retry on the isolated worker");
    }

    private void createBlockedWorker() {
        createBlockedWorker(false);
    }

    private void createBlockedWorker(boolean pauseBeforeCommit) {
        ownedWorker = Executors.newSingleThreadExecutor(task -> new Thread(() -> {
            try (MockedStatic<ControllerFactory> controllers = mockStatic(ControllerFactory.class);
                    MockedStatic<SqlConfig> sqlConfig = mockStatic(SqlConfig.class);
                    MockedStatic<ConnectorStatusRepository> repository = mockStatic(ConnectorStatusRepository.class, CALLS_REAL_METHODS)) {
                controllers.when(ControllerFactory::getFactory).thenReturn(factory);
                sqlConfig.when(SqlConfig::getInstance).thenReturn(sql);
                repository.when(() -> ConnectorStatusRepository.insertConnectorStatusEvent(any())).thenAnswer(invocation -> {
                    attempts.incrementAndGet();
                    if (pauseBeforeCommit) sessions.startManagedSession(false);
                    try {
                        if (pauseBeforeCommit) invocation.callRealMethod();
                        entered.countDown();
                        boolean released = false;
                        while (!released) {
                            try { release.await(); released = true; }
                            catch (InterruptedException ignored) { /* model a JDBC call that ignores interruption */ }
                        }
                        if (!pauseBeforeCommit) return invocation.callRealMethod();
                        sessions.commit();
                        return null;
                    } finally {
                        if (pauseBeforeCommit) sessions.close();
                    }
                });
                task.run();
            } catch (Throwable failure) { workerFailure.set(failure); }
        }, "sentinel-blocked-retry-test"));
    }

    private void awaitRetryComplete() throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (PendingConnectorObservations.isPending(CHANNEL, 0) && System.nanoTime() < deadline) Thread.sleep(10);
        assertFalse(PendingConnectorObservations.isPending(CHANNEL, 0), this::snapshot);
        assertNull(workerFailure.get());
    }

    private ConnectorStatusEvent row(String node, String state, long age) {
        ConnectorStatusEvent event = new ConnectorStatusEvent(); event.setChannelId(CHANNEL); event.setMetadataId(0);
        event.setNodeId(node); event.setNewState(state); event.setChangedTime(now.minusSeconds(age));
        event.setDeploymentTime(deployed); return event;
    }
    private void expireThisNodesLeases() throws Exception {
        try (Connection c = DriverManager.getConnection(url); PreparedStatement statement = c.prepareStatement(
                "UPDATE sentinel_node_lease SET expires_time = TIMESTAMP('2000-01-01 00:00:00') WHERE node_id = ?")) {
            statement.setString(1, SentinelLeadership.nodeId()); statement.executeUpdate();
        }
    }
    private String snapshot() {
        try (Connection c = DriverManager.getConnection(url); Statement statement = c.createStatement();
                ResultSet rows = statement.executeQuery("SELECT lease_name,node_id,expires_time FROM sentinel_node_lease")) {
            List<String> result = new ArrayList<>();
            while (rows.next()) result.add(rows.getString(1) + "/" + rows.getString(2) + "/" + rows.getTimestamp(3));
            try (ResultSet incidents = statement.executeQuery("SELECT id,status,resolution_pending FROM sentinel_alert_event")) {
                while (incidents.next()) result.add("incident=" + incidents.getLong(1) + "/" + incidents.getString(2)
                        + "/resolutionPending=" + incidents.getBoolean(3));
            }
            return result.toString();
        } catch (SQLException error) { return error.toString(); }
    }
    private long generation() throws Exception { return (long) field(SentinelLeadership.class, "lifecycleGeneration").get(null); }
    private <T> MockedStatic<T> ownStatic(Class<T> type) {
        MockedStatic<T> result = mockStatic(type); mocks.add(result); return result;
    }
    private static Field field(Class<?> type, String name) throws Exception {
        Field result = type.getDeclaredField(name); result.setAccessible(true); return result;
    }

    @ParameterizedTest
    @ValueSource(ints = {10, 101})
    void samePhaseSafeTrafficMustEventuallyResolve(int millis) throws Exception {
        String owner = SentinelLeadership.nodeId();
        Instant start = now.minusSeconds(250).truncatedTo(ChronoUnit.SECONDS).plusMillis(millis);
        ConnectorStatusRepository.insertConnectorStatusEvent(row(owner, "DISCONNECTED", 270));
        SentinelLeadership.heartbeat(generation());
        TriggerEvaluatorJob.evaluateMonitor(monitor, start.minusSeconds(3));
        Long incident = TriggerStateRepository.getTriggerState(monitor.getId(), CHANNEL, 0).getOpenAlertEventId();
        assertNotNull(incident);
        dispatch.reset();
        createBlockedWorker();
        field(PendingConnectorObservations.class, "retryExecutor").set(null, ownedWorker);
        release.countDown();
        for (int beat = 0; beat < 8; beat++) {
            Instant heartbeat = start.plusSeconds(30L * beat);
            for (int i = beat == 0 ? 6 : 119; i >= 0; i--) {
                ConnectorStatusEvent receiving = row(owner, "RECEIVING", 0);
                receiving.setChangedTime(heartbeat.minusMillis(50 + i * 250));
                PendingConnectorObservations.observe(receiving, () -> true);
                ConnectorStatusEvent idle = row(owner, "IDLE", 0);
                idle.setChangedTime(heartbeat.minusMillis(10 + i * 250));
                PendingConnectorObservations.observe(idle, () -> true);
                if (i != 0) PendingConnectorObservations.flush();
            }
            SentinelLeadership.heartbeat(generation());
            ownedWorker.submit(() -> {}).get(3, TimeUnit.SECONDS);
            assertFalse(PendingConnectorObservations.isPending(CHANNEL, 0));
            var published = NodeLeaseRepository.listActiveConnectorDeployments(CHANNEL).get(0).get(owner);
            assertTrue(published.observationHealthy());
            var durable = ConnectorStatusRepository.getLatestConnectorStatusEvent(CHANNEL, 0);
            assertEquals("IDLE", durable.getNewState());
            if (beat % 2 == 0) {
                evaluateAsPeer(heartbeat.plusMillis(70));
            }
        }
        assertEquals(AlertStatus.RESOLVED, AlertEventRepository.getAlertEvent(incident).getStatus());
        dispatch.verify(() -> ActionDispatcher.onAlertResolved(any(), any()), times(1));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void peerDoesNotOpenIncidentWhenReconnectSupersedesDisconnect(boolean publishPending) throws Exception {
        String node = SentinelLeadership.nodeId();
        ConnectorStatusRepository.insertConnectorStatusEvent(row(node, "CONNECTED", 60));
        SentinelLeadership.heartbeat(generation());
        TriggerEvaluatorJob.evaluateMonitor(monitor, now);
        dispatch.reset();
        startBlockedHeartbeatWrite(row(node, "DISCONNECTED", 20));
        if (publishPending) SentinelLeadership.heartbeat(generation());
        PendingConnectorObservations.observe(row(node, "CONNECTED", 10), () -> true);
        release.countDown();
        ownedWorker.submit(() -> { }).get(3, TimeUnit.SECONDS);
        assertEquals("DISCONNECTED", ConnectorStatusRepository.getLatestConnectorStatusEvent(CHANNEL, 0).getNewState());
        assertEquals("CONNECTED", PendingConnectorObservations.pendingState(CHANNEL, 0).state());

        evaluateAsPeer();
        TriggerState retained = TriggerStateRepository.getTriggerState(monitor.getId(), CHANNEL, 0);
        assertEquals(TriggerStatus.INSUFFICIENT_DATA, retained.getState());
        assertNull(retained.getOpenAlertEventId());
        dispatch.verify(() -> ActionDispatcher.onAlertOpened(any(), any()), never());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void confirmationFailureLeavesLocalRecoveryAvailableAndRetriesWithoutDuplicateRow(boolean omitGeneratedId) {
        Long incident = openIncident(false);
        PendingConnectorObservations.observe(row(SentinelLeadership.nodeId(), "IDLE", 30), () -> true);
        try (var repository = mockStatic(ConnectorStatusRepository.class, CALLS_REAL_METHODS)) {
            if (omitGeneratedId) {
                repository.when(() -> ConnectorStatusRepository.insertConnectorStatusEvent(any())).thenAnswer(call -> {
                    call.callRealMethod();
                    call.<ConnectorStatusEvent>getArgument(0).setId(null);
                    return null;
                });
            }
            repository.when(() -> ConnectorStatusRepository.confirmConnectorStatusEvent(any(), any()))
                    .thenThrow(new IllegalStateException("confirmation unavailable"));
            PendingConnectorObservations.flush();
        }
        assertFalse(PendingConnectorObservations.isPending(CHANNEL, 0));
        var event = ConnectorStatusRepository.listLatestConnectorStatusEvents(CHANNEL).get(0);
        assertEquals("IDLE", event.getNewState());
        assertTrue(ConnectorStatusRepository.isUnconfirmed(event.writeConfirmation()));
        assertEquals(EvaluationOutcome.Result.OK,
                ConnectionStatusEvaluator.evaluate(monitor, CHANNEL, now).get(0).outcome.getResult());
        assertPeerRetainsIncident(incident);

        PendingConnectorObservations.flush();
        var recovered = ConnectorStatusRepository.listLatestConnectorStatusEvents(CHANNEL).get(0);
        assertEquals(event.getId(), recovered.getId());
        assertFalse(ConnectorStatusRepository.isUnconfirmed(recovered.writeConfirmation()));
        evaluateAsPeer();
        assertEquals(AlertStatus.RESOLVED, AlertEventRepository.getAlertEvent(incident).getStatus());
        dispatch.verify(() -> ActionDispatcher.onAlertResolved(any(), any()), times(1));
    }
}
