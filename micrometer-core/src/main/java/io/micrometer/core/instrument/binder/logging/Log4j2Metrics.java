/*
 * Copyright 2017 VMware, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.micrometer.core.instrument.binder.logging;

import io.micrometer.common.util.internal.logging.InternalLogger;
import io.micrometer.common.util.internal.logging.InternalLoggerFactory;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.binder.BaseUnits;
import io.micrometer.core.instrument.binder.MeterBinder;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.Filter;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.config.Configuration;
import org.apache.logging.log4j.core.config.LoggerConfig;
import org.apache.logging.log4j.core.filter.AbstractFilter;
import org.apache.logging.log4j.core.filter.CompositeFilter;

import java.beans.PropertyChangeListener;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.LongAdder;

import static java.util.Collections.emptyList;

/**
 * {@link MeterBinder} for Apache Log4j 2. Please use at least 2.21.0 since there was a
 * bug in earlier versions that prevented Micrometer to increment its counters correctly.
 * <p>
 * Note: the {@link #close()} method should be called when the application shuts down to
 * clean up the {@code LoggerContext} property change listener and the metrics filters
 * this binder registers.
 *
 * @see <a href=
 * "https://github.com/apache/logging-log4j2/issues/1550">logging-log4j2#1550</a>
 * @see <a href=
 * "https://github.com/micrometer-metrics/micrometer/issues/2176">micrometer#2176</a>
 * @author Steven Sheehy
 * @author Johnny Lim
 * @since 1.1.0
 */
@SuppressWarnings("ReferenceEquality")
public class Log4j2Metrics implements MeterBinder, AutoCloseable {

    private static final String METER_NAME = "log4j2.events";

    private static final String METER_DESCRIPTION = "Number of log events";

    private static final InternalLogger logger = InternalLoggerFactory.getInstance(Log4j2Metrics.class);

    private final Iterable<Tag> tags;

    private final LoggerContext loggerContext;

    private final ConcurrentMap<MeterRegistry, MetricsFilter> metricsFilters = new ConcurrentHashMap<>();

    private final List<PropertyChangeListener> changeListeners = new CopyOnWriteArrayList<>();

    public Log4j2Metrics() {
        this(emptyList());
    }

    public Log4j2Metrics(Iterable<Tag> tags) {
        this(tags, (LoggerContext) LogManager.getContext(false));
    }

    public Log4j2Metrics(Iterable<Tag> tags, LoggerContext loggerContext) {
        this.tags = tags;
        this.loggerContext = loggerContext;
    }

    @Override
    public void bindTo(MeterRegistry registry) {
        if (metricsFilters.containsKey(registry)) {
            logger.warn("This Log4j2Metrics instance has already been bound to the registry {}", registry);
            return;
        }
        Configuration configuration = loggerContext.getConfiguration();
        registerMetricsFilter(configuration, registry);
        loggerContext.updateLoggers(configuration);

        PropertyChangeListener changeListener = listener -> {
            if (listener.getNewValue() instanceof Configuration) {
                Configuration newConfiguration = (Configuration) listener.getNewValue();
                if (registerMetricsFilter(newConfiguration, registry)) {
                    loggerContext.updateLoggers(newConfiguration);
                }
                if (listener.getOldValue() != listener.getNewValue()
                        && listener.getOldValue() instanceof Configuration) {
                    removeMetricsFilter((Configuration) listener.getOldValue());
                }
            }
        };

        changeListeners.add(changeListener);
        loggerContext.addPropertyChangeListener(changeListener);
    }

    private boolean registerMetricsFilter(Configuration configuration, MeterRegistry registry) {
        MetricsFilter metricsFilter = getOrCreateMetricsFilterAndStart(registry);
        LoggerConfig rootLoggerConfig = configuration.getRootLogger();
        boolean changed = addFilterIfAbsent(rootLoggerConfig, metricsFilter);

        for (LoggerConfig loggerConfig : configuration.getLoggers().values()) {
            if (loggerConfig != rootLoggerConfig && !loggerConfig.isAdditive()) {
                changed |= addFilterIfAbsent(loggerConfig, metricsFilter);
            }
        }

        return changed;
    }

    private boolean addFilterIfAbsent(LoggerConfig loggerConfig, MetricsFilter metricsFilter) {
        Filter existingFilter = loggerConfig.getFilter();
        if (existingFilter == metricsFilter || (existingFilter instanceof CompositeFilter
                && Arrays.asList(((CompositeFilter) existingFilter).getFiltersArray()).contains(metricsFilter))) {
            return false;
        }

        loggerConfig.addFilter(metricsFilter);
        return true;
    }

    private MetricsFilter getOrCreateMetricsFilterAndStart(MeterRegistry registry) {
        return metricsFilters.computeIfAbsent(registry, r -> {
            MetricsFilter metricsFilter = new MetricsFilter(r, tags);
            metricsFilter.start();
            return metricsFilter;
        });
    }

    @Override
    public void close() {
        changeListeners.forEach(loggerContext::removePropertyChangeListener);
        changeListeners.clear();

        if (!metricsFilters.isEmpty()) {
            Configuration configuration = loggerContext.getConfiguration();
            removeMetricsFilter(configuration);
            loggerContext.updateLoggers(configuration);

            metricsFilters.values().forEach(MetricsFilter::stop);
            metricsFilters.clear();
        }
    }

    private void removeMetricsFilter(Configuration configuration) {
        LoggerConfig rootLoggerConfig = configuration.getRootLogger();
        metricsFilters.values().forEach(rootLoggerConfig::removeFilter);

        configuration.getLoggers()
            .values()
            .stream()
            .filter(loggerConfig -> !loggerConfig.isAdditive())
            .forEach(loggerConfig -> {
                if (loggerConfig != rootLoggerConfig) {
                    metricsFilters.values().forEach(loggerConfig::removeFilter);
                }
            });
    }

    static class MetricsFilter extends AbstractFilter {

        private final LongAdder fatalCount = new LongAdder();

        private final LongAdder errorCount = new LongAdder();

        private final LongAdder warnCount = new LongAdder();

        private final LongAdder infoCount = new LongAdder();

        private final LongAdder debugCount = new LongAdder();

        private final LongAdder traceCount = new LongAdder();

        MetricsFilter(MeterRegistry registry, Iterable<Tag> tags) {
            FunctionCounter.builder(METER_NAME, fatalCount, LongAdder::doubleValue)
                .tags(tags)
                .tags("level", "fatal")
                .description(METER_DESCRIPTION)
                .baseUnit(BaseUnits.EVENTS)
                .register(registry);

            FunctionCounter.builder(METER_NAME, errorCount, LongAdder::doubleValue)
                .tags(tags)
                .tags("level", "error")
                .description(METER_DESCRIPTION)
                .baseUnit(BaseUnits.EVENTS)
                .register(registry);

            FunctionCounter.builder(METER_NAME, warnCount, LongAdder::doubleValue)
                .tags(tags)
                .tags("level", "warn")
                .description(METER_DESCRIPTION)
                .baseUnit(BaseUnits.EVENTS)
                .register(registry);

            FunctionCounter.builder(METER_NAME, infoCount, LongAdder::doubleValue)
                .tags(tags)
                .tags("level", "info")
                .description(METER_DESCRIPTION)
                .baseUnit(BaseUnits.EVENTS)
                .register(registry);

            FunctionCounter.builder(METER_NAME, debugCount, LongAdder::doubleValue)
                .tags(tags)
                .tags("level", "debug")
                .description(METER_DESCRIPTION)
                .baseUnit(BaseUnits.EVENTS)
                .register(registry);

            FunctionCounter.builder(METER_NAME, traceCount, LongAdder::doubleValue)
                .tags(tags)
                .tags("level", "trace")
                .description(METER_DESCRIPTION)
                .baseUnit(BaseUnits.EVENTS)
                .register(registry);
        }

        @Override
        public Result filter(LogEvent event) {
            incrementCounter(event);
            return Result.NEUTRAL;
        }

        private void incrementCounter(LogEvent event) {
            switch (event.getLevel().getStandardLevel()) {
                case FATAL:
                    fatalCount.increment();
                    break;
                case ERROR:
                    errorCount.increment();
                    break;
                case WARN:
                    warnCount.increment();
                    break;
                case INFO:
                    infoCount.increment();
                    break;
                case DEBUG:
                    debugCount.increment();
                    break;
                case TRACE:
                    traceCount.increment();
                    break;
                default:
                    break;
            }
        }

    }

}
