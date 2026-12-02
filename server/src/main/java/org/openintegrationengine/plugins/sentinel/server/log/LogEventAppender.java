/*
 * OIE Sentinel — channel monitoring & alerting plugin.
 *
 * Published under the terms of the Mozilla Public License 2.0.
 */
package org.openintegrationengine.plugins.sentinel.server.log;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.Appender;
import org.apache.logging.log4j.core.Filter;
import org.apache.logging.log4j.core.LifeCycle2;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.AbstractConfiguration;
import org.apache.logging.log4j.core.config.Configuration;
import org.apache.logging.log4j.core.config.LoggerConfig;
import org.apache.logging.log4j.core.config.Property;
import org.apache.logging.log4j.core.filter.AbstractFilter;
import org.apache.logging.log4j.core.filter.CompositeFilter;

/**
 * The log4j2 appender that copies the lines reaching the engine's root logger
 * into the {@link LogQueue}. It runs inside the logging call of whatever
 * thread logged, so it never throws and never logs (a line logged here would
 * come straight back, and the engine routes standard error into log4j too).
 *
 * <p>Why the root: the engine's {@code conf/log4j2.properties} (the same in
 * OIE 4.6.0 and 4.7.0) puts the root at ERROR and the script loggers at DEBUG
 * with no additivity flags. A logger's own level decides whether an event is
 * created, and the event then reaches every ancestor, so the root sees what
 * {@code mirth.log} receives, script DEBUG lines included.</p>
 *
 * <p>Why it runs first: the root's appenders run one after another on the
 * logging thread, and the engine's ({@code stdout}, then {@code fout}) come
 * first in its list. A console that blocks (a full pipe, a stalled container
 * log driver) would hold a line back from an appender after them for as long
 * as it blocks, past the margin the flush allows ({@link
 * LogPipeline#APPENDER_MARGIN_MILLIS}). So the appender is not put in the
 * root's list. A filter on the root logger config hands it each event
 * first: log4j checks a logger config's filter before calling its appenders,
 * for events from child loggers too (they reach the root through its {@code
 * log} method, as {@code LoggerConfig} does in 2.17.2, 2.25.3 and 2.26.1).
 * The filter returns what the root's own filter, if it has one, decides, and
 * copies only what that filter lets through, so the appender sees exactly
 * the events the root's appenders do. The engine's {@code MirthLog4jFilter},
 * on its appenders, is applied by the matcher thread. A configuration with
 * an asynchronous logger config runs the root's filter twice for one event,
 * so there the appender goes in the root's list instead (see {@link
 * #hasAsyncLoggerConfig}); OIE's own configuration has none.</p>
 *
 * <p>A log4j reconfiguration drops what was added in code, so the flush job
 * calls {@link #ensureAttached()} on every run. Every log4j call here is in
 * the 2.17.2 API the plugin compiles against and in the 2.25.3 and 2.26.1 jars
 * OIE 4.6.0 and 4.7.0 ship.</p>
 */
public final class LogEventAppender extends AbstractAppender {

    /** The appender's name in the engine's configuration, and how it is found again. */
    public static final String NAME = LogEventAppender.class.getName();

    private static final String ASYNC_LOGGER_CONFIG = "org.apache.logging.log4j.core.async.AsyncLoggerConfig";

    private static LoggerContext attachedContext;
    private static LogQueue attachedQueue;

    private final LogQueue queue;

    private LogEventAppender(LogQueue queue) {
        super(NAME, null, null, true, Property.EMPTY_ARRAY);
        this.queue = queue;
    }

    @Override
    public void append(LogEvent event) {
        try {
            queue.offer(event);
        } catch (Throwable t) {
            queue.internalError();
        }
    }

    /**
     * Attaches to the engine's logging context. The plugin's classes share the
     * engine's class loader, so the default selector returns the engine's
     * context, as it does for the engine's own {@code ServerLogProvider}.
     *
     * @throws IllegalStateException if log4j is not backed by log4j-core here
     */
    static synchronized void attachToEngine(LogQueue queue) {
        attach(engineContext(), queue);
    }

    static LoggerContext engineContext() {
        org.apache.logging.log4j.spi.LoggerContext context = LogManager.getContext(false);
        if (context instanceof LoggerContext core) {
            return core;
        }
        throw new IllegalStateException("The engine's logging context is "
                + (context == null ? "missing" : context.getClass().getName())
                + ", not log4j-core, so Log monitors cannot see log lines");
    }

    /** @return whether an appender was added; {@code false} when one feeding this queue was already there */
    static synchronized boolean attach(LoggerContext context, LogQueue queue) {
        if (attachedContext != null && (attachedContext != context || attachedQueue != queue)) {
            detachFrom(attachedContext);
        }
        attachedContext = context;
        attachedQueue = queue;
        return attachIfMissing(context, queue);
    }

    /** @return whether the appender had to be put back after a reconfiguration dropped it */
    public static synchronized boolean ensureAttached() {
        return attachedContext != null && attachIfMissing(attachedContext, attachedQueue);
    }

    /** @return whether the appender is on the remembered context's current root logger */
    public static synchronized boolean isAttached() {
        return attachedContext != null && isAttached(attachedContext);
    }

    /** Removes the appender and forgets the context. Safe when nothing is attached. */
    public static synchronized void detach() {
        LoggerContext context = attachedContext;
        attachedContext = null;
        attachedQueue = null;
        if (context != null) {
            detachFrom(context);
        }
    }

    static boolean isAttached(LoggerContext context) {
        LoggerConfig root = context.getConfiguration().getRootLogger();
        RunFirst first = runFirstOn(root);
        if (first != null) {
            return first.appender.isStarted();
        }
        Appender listed = root.getAppenders().get(NAME);
        return listed != null && listed.isStarted();
    }

    private static boolean attachIfMissing(LoggerContext context, LogQueue queue) {
        if (isAttached(context)) {
            return false;
        }
        // A stopped instance can only be left by a failure part way through; clear it first.
        detachFrom(context);
        Configuration config = context.getConfiguration();
        LogEventAppender appender = new LogEventAppender(queue);
        appender.start();
        // Registered with the configuration, as the engine does, so a reconfiguration stops it.
        config.addAppender(appender);
        LoggerConfig root = config.getRootLogger();
        if (hasAsyncLoggerConfig(config)) {
            // An asynchronous logger config passes each event through its
            // parents twice, once for the synchronous appenders and once on
            // its background thread, and the root's filter runs both times
            // while its appenders run once. In that configuration Sentinel's
            // appender goes in the root's list, so each line is copied once.
            root.addAppender(appender, null, null);
            return true;
        }
        Filter rootFilter = root.getFilter();
        RunFirst first = new RunFirst(appender, rootFilter);
        first.start();
        root.removeFilter(rootFilter);
        root.addFilter(first);
        return true;
    }

    /**
     * Whether any logger config, the root's included, is an {@code
     * AsyncLoggerConfig} ({@code <AsyncLogger>} or {@code <AsyncRoot>}). OIE's
     * {@code log4j2.properties} has none. Compared by class name, so this
     * never loads log4j's asynchronous classes, which need a library the
     * engine doesn't ship.
     */
    static boolean hasAsyncLoggerConfig(Configuration config) {
        List<LoggerConfig> configs = new ArrayList<>(config.getLoggers().values());
        configs.add(config.getRootLogger());
        for (LoggerConfig loggerConfig : configs) {
            for (Class<?> type = loggerConfig.getClass(); type != null; type = type.getSuperclass()) {
                if (ASYNC_LOGGER_CONFIG.equals(type.getName())) {
                    return true;
                }
            }
        }
        return false;
    }

    private static void detachFrom(LoggerContext context) {
        Configuration config = context.getConfiguration();
        LoggerConfig root = config.getRootLogger();
        RunFirst first = runFirstOn(root);
        if (first != null) {
            root.removeFilter(first);
            root.addFilter(first.rootFilter); // the root's own filter, if it had one
        }
        Appender present = config.getAppender(NAME);
        root.removeAppender(NAME); // where earlier builds put it
        if (config instanceof AbstractConfiguration abstractConfig) {
            abstractConfig.removeAppender(NAME);
        }
        if (present != null && present.isStarted()) {
            present.stop();
        }
    }

    /** Sentinel's filter on a root logger config, alone or inside a composite filter, or {@code null}. */
    private static RunFirst runFirstOn(LoggerConfig root) {
        Filter filter = root.getFilter();
        if (filter instanceof RunFirst first) {
            return first;
        }
        if (filter instanceof CompositeFilter composite) {
            for (Filter part : composite.getFiltersArray()) {
                if (part instanceof RunFirst first) {
                    return first;
                }
            }
        }
        return null;
    }

    /**
     * The root logger config's filter: hands each event the root's own filter
     * lets through to the appender before the root's appenders run, and
     * returns that filter's decision. Stopping it (a reconfiguration stops
     * the old configuration's filters) stops the root's own filter too.
     *
     * <p>Like log4j's {@code AppenderControl}, it doesn't call the appender
     * again for an event logged while the appender is running on the same
     * thread. The appender never logs, so this only guards against a log
     * call reaching it from code it runs (such as a message's {@code
     * toString} while the line is formatted), which would otherwise recurse
     * on the logging thread.</p>
     */
    private static final class RunFirst extends AbstractFilter {
        private static final ThreadLocal<Boolean> APPENDING = new ThreadLocal<>();

        final LogEventAppender appender;
        /** The root's own filter when Sentinel attached, or {@code null}. */
        final Filter rootFilter;

        RunFirst(LogEventAppender appender, Filter rootFilter) {
            this.appender = appender;
            this.rootFilter = rootFilter;
        }

        @Override
        public Result filter(LogEvent event) {
            Result decided = rootFilter == null ? Result.NEUTRAL : rootFilter.filter(event);
            if (decided != Result.DENY && appender.isStarted() && APPENDING.get() == null) {
                APPENDING.set(Boolean.TRUE);
                try {
                    appender.append(event);
                } finally {
                    APPENDING.remove();
                }
            }
            return decided;
        }

        @Override
        public boolean stop(long timeout, TimeUnit timeUnit) {
            if (rootFilter instanceof LifeCycle2 lifeCycle) {
                lifeCycle.stop(timeout, timeUnit);
            } else if (rootFilter != null) {
                rootFilter.stop();
            }
            return super.stop(timeout, timeUnit);
        }
    }
}
