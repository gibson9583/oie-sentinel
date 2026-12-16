/*
 * OIE Sentinel — channel monitoring & alerting plugin.
 *
 * Published under the terms of the Mozilla Public License 2.0.
 */
package org.openintegrationengine.plugins.sentinel.server.log;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.Logger;
import org.apache.logging.log4j.core.Appender;
import org.apache.logging.log4j.core.Filter;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.async.AsyncLoggerConfig;
import org.apache.logging.log4j.core.config.Configuration;
import org.apache.logging.log4j.core.config.ConfigurationSource;
import org.apache.logging.log4j.core.config.LoggerConfig;
import org.apache.logging.log4j.core.config.Property;
import org.apache.logging.log4j.core.config.properties.PropertiesConfigurationFactory;
import org.apache.logging.log4j.core.filter.AbstractFilter;
import org.apache.logging.log4j.core.filter.CompositeFilter;
import org.apache.logging.log4j.core.impl.Log4jLogEvent;
import org.apache.logging.log4j.message.Message;
import org.apache.logging.log4j.message.SimpleMessage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.mirth.connect.server.logging.MirthLog4jFilter;

import org.openintegrationengine.plugins.sentinel.server.alert.ActionDispatcher;

/**
 * The appender on a real log4j2 context configured like the engine: the
 * rootLogger line and logger levels are copied from the
 * {@code conf/log4j2.properties} OIE 4.6.0 and 4.7.0 ship, with Null
 * appenders so nothing is written, unless a test puts its own in their place.
 */
class LogEventAppenderTest {

    static final String ENGINE_PROPERTIES = String.join("\n",
            "rootLogger = ERROR,stdout,fout",
            "appender.console.type = Null",
            "appender.console.name = stdout",
            "appender.rolling.type = Null",
            "appender.rolling.name = fout",
            "logger.mirth.name = com.mirth.connect.server.Mirth",
            "logger.mirth.level = INFO",
            "logger.transformer.name = transformer",
            "logger.transformer.level = DEBUG",
            "logger.db-connector.name = db-connector",
            "logger.db-connector.level = DEBUG",
            "");

    private static final AtomicInteger CONTEXTS = new AtomicInteger();

    private LoggerContext context;

    static LoggerContext engineLikeContext() throws Exception {
        LoggerContext context = new LoggerContext("sentinel-log-test-" + CONTEXTS.incrementAndGet());
        context.start(engineConfiguration(context));
        return context;
    }

    static Configuration engineConfiguration(LoggerContext context) throws Exception {
        ConfigurationSource source = new ConfigurationSource(
                new ByteArrayInputStream(ENGINE_PROPERTIES.getBytes(StandardCharsets.UTF_8)));
        return new PropertiesConfigurationFactory().getConfiguration(context, source);
    }

    /** Sentinel's filters on the root logger config, plus any appender of Sentinel's in the root's appender list. */
    static long sentinelHooks(LoggerContext context) {
        LoggerConfig root = context.getConfiguration().getRootLogger();
        Filter filter = root.getFilter();
        List<Filter> filters = filter instanceof CompositeFilter composite ? List.of(composite.getFiltersArray())
                : filter == null ? List.of() : List.of(filter);
        return filters.stream().filter(part -> part.getClass().getName().startsWith(LogEventAppender.NAME)).count()
                + root.getAppenders().keySet().stream().filter(LogEventAppender.NAME::equals).count();
    }

    @BeforeEach
    void setup() throws Exception {
        LogEventAppender.detach();
        context = engineLikeContext();
    }

    @AfterEach
    void cleanup() {
        LogEventAppender.detach();
        context.stop();
    }

    @Test
    void appendQueuesACopyWithoutMatchingAndNeverThrows() {
        LogPipeline pipeline = new LogPipeline(new MirthLog4jFilter(), System::nanoTime);
        pipeline.refresh(List.of(LogMatchCounterTest.monitor(1, "{\"pattern\": \"((x+)+)+y\"}")));
        LogEventAppender.attach(context, pipeline.queue());
        Logger logger = context.getLogger("db");

        logger.error("Query on {} failed", "ADT in", new SQLException("ORA-00942: table or view does not exist"));
        logger.error("m".repeat(10_000));
        LogQueue.Line copied = pipeline.queue().poll();
        assertEquals(Level.ERROR, copied.level());
        assertEquals("db", copied.logger());
        assertEquals("Query on ADT in failed\njava.sql.SQLException: ORA-00942: table or view does not exist",
                copied.text());
        assertEquals(LogQueue.MAX_TEXT_CHARS, pipeline.queue().poll().message().length());

        // Matching on this thread would take at least 30 x the 20 ms limit.
        long started = System.nanoTime();
        for (int i = 0; i < 30; i++) {
            logger.error("x".repeat(40));
        }
        long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        assertTrue(elapsedMillis < 300, "30 lines took " + elapsedMillis + " ms on the logging thread");
        assertEquals(30, pipeline.queue().depth());
        assertEquals(Map.of(), pipeline.counter().drainTimedOut(), "nothing matched yet");
        assertEquals(30, pipeline.matcher().processQueued());
        assertEquals(Map.of(1, 30L), pipeline.counter().drainTimedOut(), "the matcher thread ran the pattern");

        LogEvent hostile = mock(LogEvent.class);
        when(hostile.getLevel()).thenThrow(new IllegalStateException("broken event"));
        LogEventAppender appender = (LogEventAppender) context.getConfiguration().getAppender(LogEventAppender.NAME);
        assertDoesNotThrow(() -> appender.append(hostile));
        assertEquals(1, pipeline.queue().drainInternalErrors());
    }

    @Test
    void aLineLoggedOnASentinelDeliveryThreadIsNotQueuedAndTheSameLineFromAnotherThreadIs() throws Exception {
        LogQueue queue = new LogQueue(100);
        queue.setGate(List.of(LogQueueTest.matcher("{}")));
        LogEventAppender.attach(context, queue);
        // What the engine logs on the calling thread when a Channel action routes to an undeployed channel.
        Logger router = context.getLogger("com.mirth.connect.server.userutil.VMRouter");
        Runnable failedRoute = () -> router.error("Error routing message to channel id: 00000000-0000-0000-0000-000000000001");

        // The dispatcher's own thread factories, so a renamed thread fails here.
        runOn(deliveryThread("newTransportThread", failedRoute));
        runOn(deliveryThread("newDispatchThread", failedRoute));
        assertEquals(0, queue.depth());

        runOn(new Thread(failedRoute, "qtp1234-56"));
        failedRoute.run();
        assertEquals(2, queue.depth());
        assertEquals("com.mirth.connect.server.userutil.VMRouter", queue.poll().logger());
    }

    private static Thread deliveryThread(String factory, Runnable task) throws Exception {
        Method method = ActionDispatcher.class.getDeclaredMethod(factory, Runnable.class);
        method.setAccessible(true);
        return (Thread) method.invoke(null, task);
    }

    private static void runOn(Thread thread) throws InterruptedException {
        thread.start();
        thread.join(5_000);
        assertFalse(thread.isAlive());
    }

    /**
     * The engine's console can block (a full pipe, a stalled container log
     * driver). A line, here from a child logger at DEBUG, is in Sentinel's
     * queue before the engine's appenders write it, so a blocked console
     * doesn't hold it back.
     */
    @Test
    void aLineReachesTheQueueBeforeTheEnginesAppendersWriteIt() throws Exception {
        CountDownLatch writing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger queuedWhileWriting = new AtomicInteger(-1);
        LogQueue queue = new LogQueue(100);
        queue.setGate(List.of(LogQueueTest.matcher("{\"minLevel\": \"TRACE\"}")));
        Appender stdout = new AbstractAppender("stdout", null, null, true, Property.EMPTY_ARRAY) {
            @Override
            public void append(LogEvent event) {
                queuedWhileWriting.set(queue.depth());
                writing.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        replaceEngineAppenders(stdout);
        LogEventAppender.attach(context, queue);

        Thread script = new Thread(() -> context.getLogger("transformer").debug("from a channel script"), "script");
        script.start();
        assertTrue(writing.await(5, TimeUnit.SECONDS), "the engine's appender is writing the line");
        assertEquals(1, queuedWhileWriting.get(), "queued before the engine's appender started");
        assertEquals(1, queue.depth(), "and still there while it blocks");
        release.countDown();
        script.join(5_000);
        assertEquals("from a channel script", queue.poll().message());
    }

    /** A filter on the root logger config still decides; Sentinel copies only what it lets through and puts it back. */
    @Test
    void theRootsOwnFilterStillDecidesAndIsPutBackOnDetach() throws Exception {
        List<String> written = new ArrayList<>();
        replaceEngineAppenders(new AbstractAppender("stdout", null, null, true, Property.EMPTY_ARRAY) {
            @Override
            public void append(LogEvent event) {
                written.add(event.getMessage().getFormattedMessage());
            }
        });
        Filter rootFilter = new AbstractFilter() {
            @Override
            public Result filter(LogEvent event) {
                String message = event.getMessage().getFormattedMessage();
                return message.contains("secret") ? Result.DENY : message.contains("always") ? Result.ACCEPT
                        : Result.NEUTRAL;
            }
        };
        LoggerConfig root = context.getConfiguration().getRootLogger();
        root.addFilter(rootFilter);
        LogQueue queue = new LogQueue(100);
        queue.setGate(List.of(LogQueueTest.matcher("{}")));
        LogEventAppender.attach(context, queue);

        Logger logger = context.getLogger("com.example.Engine");
        logger.error("a secret line");
        logger.error("always this line");
        logger.error("a plain line");
        assertEquals(List.of("always this line", "a plain line"), written);
        assertEquals("always this line", queue.poll().message());
        assertEquals("a plain line", queue.poll().message());
        assertNull(queue.poll(), "the root's filter denied the secret line for both");

        LogEventAppender.detach();
        assertSame(rootFilter, root.getFilter());
        logger.error("a secret line");
        assertEquals(2, written.size());
    }

    /**
     * A message that logs while it is formatted. The appender formats a line
     * on the logging thread, so without a guard each copy would log again
     * and the logging thread would recurse until its stack ran out.
     */
    @Test
    void aLineLoggedWhileTheAppenderRunsIsNotCopiedAgainOnThatThread() {
        LogQueue queue = new LogQueue(100);
        queue.setGate(List.of(LogQueueTest.matcher("{\"minLevel\": \"TRACE\"}")));
        LogEventAppender.attach(context, queue);
        Logger logger = context.getLogger("com.example.Engine");
        AtomicInteger formatted = new AtomicInteger();
        logger.error(new LoggingMessage(logger, formatted));
        assertEquals(1, formatted.get(), "the line logged while formatting was not copied, so it wasn't formatted");
        assertEquals(1, queue.depth());
    }

    /** Logs one more of itself each time it is formatted, up to a cap that stands in for a stack overflow. */
    private record LoggingMessage(Logger logger, AtomicInteger formatted) implements Message {
        @Override
        public String getFormattedMessage() {
            if (formatted.incrementAndGet() < 50) {
                logger.error(new LoggingMessage(logger, formatted));
            }
            return "formatted " + formatted.get();
        }

        @Override
        public String getFormat() {
            return "";
        }

        @Override
        public Object[] getParameters() {
            return new Object[0];
        }

        @Override
        public Throwable getThrowable() {
            return null;
        }
    }

    /**
     * An asynchronous logger config passes an event through the root twice,
     * once for synchronous appenders and once on its background thread, and
     * the root's filter runs both times. So with one in the configuration
     * Sentinel's appender goes in the root's list, where it runs once.
     * Here the two passes are made directly, as the background thread
     * would; log4j's asynchronous loggers need a library OIE doesn't ship.
     */
    @Test
    void withAnAsynchronousLoggerConfigEachLineIsCopiedOnce() throws Exception {
        LogQueue queue = new LogQueue(100);
        queue.setGate(List.of(LogQueueTest.matcher("{\"minLevel\": \"TRACE\"}")));
        LoggerConfig root = context.getConfiguration().getRootLogger();
        LogEventAppender.attach(context, queue);
        twoPasses(root, "filter mode");
        assertEquals(2, queue.depth(), "the root's filter runs on both passes");

        LogEventAppender.detach();
        context.getConfiguration().addLogger("async.child", mock(AsyncLoggerConfig.class));
        try {
            LogQueue appenderQueue = new LogQueue(100);
            appenderQueue.setGate(List.of(LogQueueTest.matcher("{\"minLevel\": \"TRACE\"}")));
            assertTrue(LogEventAppender.attach(context, appenderQueue));
            assertTrue(LogEventAppender.isAttached(context));
            assertEquals(1, sentinelHooks(context), "in the root's list, not its filter");
            assertNull(root.getFilter());
            twoPasses(root, "appender mode");
            assertEquals(1, appenderQueue.depth(), "the root's appenders run on one pass only");
            assertFalse(LogEventAppender.attach(context, appenderQueue), "already attached");
        } finally {
            context.getConfiguration().removeLogger("async.child"); // a mock can't be stopped with the context
        }
    }

    /** What an asynchronous child logger config does with one event: a synchronous pass, then one in the background. */
    private static void twoPasses(LoggerConfig root, String message) throws Exception {
        LogEvent event = Log4jLogEvent.newBuilder().setLoggerName("async.child").setLevel(Level.ERROR)
                .setMessage(new SimpleMessage(message)).build();
        // LoggerConfigPredicate and this log method are protected; reach them as the async config does.
        Class<?> predicate = Class.forName(LoggerConfig.class.getName() + "$LoggerConfigPredicate");
        Method log = LoggerConfig.class.getDeclaredMethod("log", LogEvent.class, predicate);
        log.setAccessible(true);
        for (Object pass : predicate.getEnumConstants()) {
            if (pass.toString().equals("SYNCHRONOUS_ONLY") || pass.toString().equals("ASYNCHRONOUS_ONLY")) {
                log.invoke(root, event, pass);
            }
        }
    }

    /** Swaps the engine-like configuration's Null appenders for one test appender in the root's list. */
    private void replaceEngineAppenders(Appender appender) {
        Configuration config = context.getConfiguration();
        LoggerConfig root = config.getRootLogger();
        root.removeAppender("stdout");
        root.removeAppender("fout");
        appender.start();
        config.addAppender(appender);
        root.addAppender(appender, null, null);
    }

    @Test
    void attachIsIdempotentSeesChildLoggersAndComesBackAfterAReconfiguration() throws Exception {
        LogQueue queue = new LogQueue(100);
        queue.setGate(List.of(LogQueueTest.matcher("{\"minLevel\": \"TRACE\"}")));
        assertTrue(LogEventAppender.attach(context, queue));
        assertFalse(LogEventAppender.attach(context, queue));
        assertEquals(1, sentinelHooks(context));

        context.getLogger("transformer").debug("passes the transformer logger's DEBUG though the root is ERROR");
        context.getLogger("transformer").trace("below the transformer logger's level");
        context.getLogger("com.example.Engine").info("no logger of its own, so the root's ERROR applies");
        assertEquals(1, queue.depth());

        context.setConfiguration(engineConfiguration(context));
        assertFalse(LogEventAppender.isAttached(), "log4j drops appenders added in code");
        assertTrue(LogEventAppender.ensureAttached());
        assertFalse(LogEventAppender.ensureAttached());
        assertEquals(1, sentinelHooks(context));

        LogEventAppender.detach();
        LogEventAppender.detach();
        assertEquals(0, sentinelHooks(context));
        assertNull(context.getConfiguration().getRootLogger().getFilter(), "the root had no filter of its own");
        assertNull(context.getConfiguration().getAppender(LogEventAppender.NAME));
        assertFalse(LogEventAppender.ensureAttached(), "nothing to put back once detached");
    }
}
