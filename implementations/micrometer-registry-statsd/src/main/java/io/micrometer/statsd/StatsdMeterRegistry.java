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
package io.micrometer.statsd;

import io.micrometer.common.util.internal.logging.WarnThenDebugLogger;
import io.micrometer.core.annotation.Incubating;
import io.micrometer.core.instrument.*;
import io.micrometer.core.instrument.config.NamingConvention;
import io.micrometer.core.instrument.distribution.DistributionStatisticConfig;
import io.micrometer.core.instrument.distribution.HistogramGauges;
import io.micrometer.core.instrument.distribution.pause.PauseDetector;
import io.micrometer.core.instrument.internal.DefaultMeter;
import io.micrometer.core.instrument.util.HierarchicalNameMapper;
import io.micrometer.statsd.internal.*;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.unix.DomainSocketAddress;
import io.netty.util.AttributeKey;
import org.jspecify.annotations.Nullable;
import org.reactivestreams.Publisher;
import org.reactivestreams.Subscriber;
import org.reactivestreams.Subscription;
import reactor.core.Disposable;
import reactor.core.Disposables;
import reactor.core.publisher.Flux;
import reactor.core.publisher.FluxSink;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.netty.Connection;
import reactor.netty.tcp.TcpClient;
import reactor.netty.udp.UdpClient;
import reactor.util.context.Context;
import reactor.util.context.ContextView;
import reactor.util.retry.Retry;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.PortUnreachableException;
import java.net.SocketAddress;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.Arrays;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.*;
import java.util.stream.DoubleStream;

/**
 * {@link MeterRegistry} for StatsD.
 * <p>
 * The following StatsD line protocols are supported:
 *
 * <ul>
 * <li>Datadog (default)</li>
 * <li>Etsy</li>
 * <li>Telegraf</li>
 * <li>Sysdig</li>
 * </ul>
 * <p>
 * See {@link StatsdFlavor} for more details.
 *
 * @author Jon Schneider
 * @author Johnny Lim
 * @author Tommy Ludwig
 * @since 1.0.0
 */
public class StatsdMeterRegistry extends MeterRegistry {

    private static final WarnThenDebugLogger failedMeterPollingLogger = new WarnThenDebugLogger(
            StatsdMeterRegistry.class);

    private final WarnThenDebugLogger portUnreachableLogger = new WarnThenDebugLogger(StatsdMeterRegistry.class);

    private final WarnThenDebugLogger hostResolutionLogger = new WarnThenDebugLogger(StatsdMeterRegistry.class);

    private final StatsdConfig statsdConfig;

    private final HierarchicalNameMapper nameMapper;

    private final Map<Meter.Id, StatsdPollable> pollableMeters = new ConcurrentHashMap<>();

    private final AtomicBoolean started = new AtomicBoolean();

    @SuppressWarnings("deprecation")
    reactor.core.publisher.DirectProcessor<String> processor = reactor.core.publisher.DirectProcessor.create();

    FluxSink<String> sink = new NoopFluxSink();

    Disposable.Swap statsdConnection = Disposables.swap();

    /**
     * The most recent attempt to connect, including any retries waiting out their
     * backoff. Kept so that {@link #stop()} can cancel it.
     */
    private final Disposable.Swap connecting = Disposables.swap();

    /**
     * The subscription of the line sink, if there is one, to the lines of this registry.
     * Kept so that {@link #stop()} can cancel it.
     */
    private final Disposable.Swap lineSinkSubscription = Disposables.swap();

    /**
     * The periodic host resolution, if enabled. Kept so that {@link #stop()} can cancel
     * it.
     */
    private final Disposable.Swap hostResolution = Disposables.swap();

    private @Nullable Channel flushableChannel;

    private Disposable.Swap meterPoller = Disposables.swap();

    private @Nullable BiFunction<Meter.Id, DistributionStatisticConfig, StatsdLineBuilder> lineBuilderFunction;

    private @Nullable Consumer<String> lineSink;

    /**
     * Resolves the host when checking whether its address has changed. See
     * {@link StatsdConfig#hostResolutionInterval()}. Replaceable for tests.
     */
    volatile HostResolver hostResolver = InetAddress::getByName;

    /**
     * Set on a connection's channel by whoever first decides what happens after that
     * connection disconnects. See {@link #claimDisconnect(Connection)}.
     */
    private static final AttributeKey<Boolean> DISCONNECT_CLAIMED = AttributeKey.valueOf("statsdDisconnectClaimed");

    public StatsdMeterRegistry(StatsdConfig config, Clock clock) {
        this(config, HierarchicalNameMapper.DEFAULT, clock);
    }

    /**
     * Use this constructor for Etsy-flavored StatsD when you need to influence the way
     * Micrometer's dimensional {@link io.micrometer.core.instrument.Meter.Id Meter.Id} is
     * written to a flat hierarchical name.
     * @param config The StatsD configuration.
     * @param nameMapper A strategy for flattening dimensional IDs.
     * @param clock The clock to use for timing and polling certain types of meters.
     */
    public StatsdMeterRegistry(StatsdConfig config, HierarchicalNameMapper nameMapper, Clock clock) {
        this(config, nameMapper, namingConventionFromFlavor(config.flavor()), clock, null, null);
    }

    private StatsdMeterRegistry(StatsdConfig config, HierarchicalNameMapper nameMapper,
            NamingConvention namingConvention, Clock clock,
            @Nullable BiFunction<Meter.Id, DistributionStatisticConfig, StatsdLineBuilder> lineBuilderFunction,
            @Nullable Consumer<String> lineSink) {
        super(clock);

        config.requireValid();

        this.statsdConfig = config;
        this.nameMapper = nameMapper;
        this.lineBuilderFunction = lineBuilderFunction;
        this.lineSink = lineSink;

        config().namingConvention(namingConvention);

        config().onMeterRemoved(meter -> meter.use(this::removePollableMeter, c -> ((StatsdCounter) c).shutdown(),
                t -> ((StatsdTimer) t).shutdown(), d -> ((StatsdDistributionSummary) d).shutdown(),
                this::removePollableMeter, this::removePollableMeter, this::removePollableMeter,
                this::removePollableMeter, m -> {
                    for (Measurement measurement : m.measure()) {
                        pollableMeters.remove(m.getId().withTag(measurement.getStatistic()));
                    }
                }));

        if (config.enabled()) {
            @SuppressWarnings("deprecation")
            FluxSink<String> fluxSink = processor.sink();
            this.sink = fluxSink;
            start();
        }
    }

    public static Builder builder(StatsdConfig config) {
        return new Builder(config);
    }

    private static NamingConvention namingConventionFromFlavor(StatsdFlavor flavor) {
        switch (flavor) {
            case DATADOG:
            case SYSDIG:
                return NamingConvention.dot;
            case TELEGRAF:
                return NamingConvention.snakeCase;
            default:
                return NamingConvention.camelCase;
        }
    }

    private <M extends Meter> void removePollableMeter(M m) {
        pollableMeters.remove(m.getId());
    }

    void poll() {
        for (Map.Entry<Meter.Id, StatsdPollable> pollableMeter : pollableMeters.entrySet()) {
            try {
                pollableMeter.getValue().poll();
            }
            catch (RuntimeException e) {
                failedMeterPollingLogger.log(() -> "Failed to poll a meter '" + pollableMeter.getKey().getName() + "'.",
                        e);
            }
        }
    }

    public void start() {
        if (started.compareAndSet(false, true)) {
            if (lineSink != null) {
                this.processor.subscribe(new Subscriber<String>() {
                    @Override
                    public void onSubscribe(Subscription s) {
                        // keep it so stop() can cancel it, otherwise every start() adds
                        // another subscriber and each line reaches the line sink again
                        lineSinkSubscription.update(s::cancel);
                        s.request(Long.MAX_VALUE);
                    }

                    @Override
                    // for performance reasons we don't want to check when we know
                    // lineSink isn't null
                    @SuppressWarnings("NullAway")
                    public void onNext(String line) {
                        if (started.get()) {
                            lineSink.accept(line);
                        }
                    }

                    @Override
                    public void onError(Throwable t) {
                    }

                    @Override
                    public void onComplete() {
                        meterPoller.dispose();
                    }
                });

                startPolling();
            }
            else {
                final Publisher<String> publisher;
                if (statsdConfig.buffered()) {
                    publisher = BufferingFlux
                        .create(Flux.from(this.processor), "\n", statsdConfig.maxPacketLength(),
                                statsdConfig.pollingFrequency().toMillis())
                        .onBackpressureLatest();
                }
                else {
                    publisher = this.processor;
                }
                if (statsdConfig.protocol() == StatsdProtocol.UDP) {
                    AtomicReference<SocketAddress> remoteAddress = new AtomicReference<>(
                            InetSocketAddress.createUnresolved(statsdConfig.host(), statsdConfig.port()));
                    prepareUdpClient(publisher, remoteAddress::get);
                    startHostResolution(remoteAddress);
                }
                else if (statsdConfig.protocol() == StatsdProtocol.UDS_DATAGRAM) {
                    prepareUdpClient(publisher, () -> new DomainSocketAddress(statsdConfig.host()));
                }
                else if (statsdConfig.protocol() == StatsdProtocol.TCP) {
                    prepareTcpClient(publisher);
                }
            }
        }
    }

    private void prepareUdpClient(Publisher<String> publisher, Supplier<SocketAddress> remoteAddress) {
        AtomicReference<UdpClient> udpClientReference = new AtomicReference<>();
        UdpClient udpClient = UdpClient.create()
            .remoteAddress(remoteAddress)
            .doOnConnected(connection -> connection.addHandlerLast("portUnreachableLogger",
                    new PortUnreachableLoggingHandler(portUnreachableLogger)))
            .handle((in, out) -> out.sendString(publisher)
                .neverComplete()
                .retryWhen(Retry.indefinitely().filter(throwable -> throwable instanceof PortUnreachableException)))
            .doOnDisconnected(connection -> {
                if (claimDisconnect(connection)) {
                    connectAndSubscribe(Objects.requireNonNull(udpClientReference.get()));
                }
            });
        udpClientReference.set(udpClient);
        connectAndSubscribe(udpClient);
    }

    private void prepareTcpClient(Publisher<String> publisher) {
        AtomicReference<TcpClient> tcpClientReference = new AtomicReference<>();
        TcpClient tcpClient = TcpClient.create()
            .host(statsdConfig.host())
            .port(statsdConfig.port())
            .handle((in, out) -> out.sendString(publisher).neverComplete())
            .doOnDisconnected(connection -> {
                if (claimDisconnect(connection)) {
                    connectAndSubscribe(Objects.requireNonNull(tcpClientReference.get()));
                }
            });
        tcpClientReference.set(tcpClient);
        connectAndSubscribe(tcpClient);
    }

    /**
     * Claim the decision of what to do after the given connection disconnects. Only the
     * first caller for a connection gets {@code true}; the others must not reconnect.
     * <p>
     * This is needed for two reasons. Reactor Netty can call {@code doOnDisconnected}
     * more than once for the same connection (#2177), which must not start more than one
     * reconnect. And {@link #stop()} claims the disconnect it causes on purpose: the
     * callback runs asynchronously and can run after {@link #start()} has been called
     * again, at which point {@code started} no longer tells it that the disconnect was
     * intentional.
     */
    private static boolean claimDisconnect(Connection connection) {
        return !Boolean.TRUE.equals(connection.channel().attr(DISCONNECT_CLAIMED).getAndSet(Boolean.TRUE));
    }

    private void connectAndSubscribe(TcpClient tcpClient) {
        retryReplaceClient(Mono.defer(() -> {
            if (started.get()) {
                return tcpClient.connect();
            }
            return Mono.empty();
        }));
    }

    private void connectAndSubscribe(UdpClient udpClient) {
        retryReplaceClient(Mono.defer(() -> {
            if (started.get()) {
                return udpClient.connect();
            }
            return Mono.empty();
        }));
    }

    private void retryReplaceClient(Mono<? extends Connection> connectMono) {
        connectMono.retryWhen(Retry.backoff(Long.MAX_VALUE, Duration.ofSeconds(1)).maxBackoff(Duration.ofMinutes(1)))
            .doOnSubscribe(subscription -> this.connecting.update(subscription::cancel))
            .subscribe(connection -> {
                this.flushableChannel = connection.channel();
                this.statsdConnection.replace(connection);

                // now that we're connected, start polling gauges and other pollable
                // meter types
                startPolling();
            });
    }

    /**
     * Resolve the host again every {@link StatsdConfig#hostResolutionInterval()} and, if
     * it resolves to a different address than the current connection's, send to the new
     * address from then on.
     */
    private void startHostResolution(AtomicReference<SocketAddress> remoteAddress) {
        Duration interval = statsdConfig.hostResolutionInterval();
        if (interval.isZero() || interval.isNegative()) {
            return;
        }
        // resolving the host can block, so keep it off the Netty event loop
        hostResolution.update(Flux.interval(interval, Schedulers.boundedElastic())
            .subscribe(tick -> switchIfHostAddressChanged(remoteAddress)));
    }

    private void switchIfHostAddressChanged(AtomicReference<SocketAddress> remoteAddress) {
        InetAddress resolvedAddress;
        try {
            resolvedAddress = hostResolver.resolve(statsdConfig.host());
        }
        catch (UnknownHostException e) {
            hostResolutionLogger.log(() -> "Failed to resolve StatsD host " + statsdConfig.host(), e);
            return;
        }
        Disposable connection = statsdConnection.get();
        if (!(connection instanceof Connection) || connection.isDisposed()) {
            return;
        }
        SocketAddress connectedAddress = ((Connection) connection).channel().remoteAddress();
        if (connectedAddress instanceof InetSocketAddress
                && resolvedAddress.equals(((InetSocketAddress) connectedAddress).getAddress())) {
            return;
        }
        // the next connection goes to the new address; closing this one makes the
        // disconnect callback connect again
        remoteAddress.set(new InetSocketAddress(resolvedAddress, statsdConfig.port()));
        connection.dispose();
    }

    private void startPolling() {
        meterPoller.update(Flux.interval(statsdConfig.pollingFrequency()).doOnEach(n -> poll()).subscribe());
    }

    public void stop() {
        if (started.compareAndSet(true, false)) {
            // cancel an attempt to connect that is still in progress or waiting to retry,
            // so it cannot connect after this registry is stopped (or started again)
            Disposable connectAttempt = connecting.get();
            if (connectAttempt != null) {
                connectAttempt.dispose();
            }
            Disposable lineSinkSub = lineSinkSubscription.get();
            if (lineSinkSub != null) {
                lineSinkSub.dispose();
            }
            Disposable resolution = hostResolution.get();
            if (resolution != null) {
                resolution.dispose();
            }
            if (this.flushableChannel != null) {
                this.flushableChannel.flush();
            }
            Disposable connection = statsdConnection.get();
            if (connection != null) {
                if (connection instanceof Connection) {
                    // we are disconnecting on purpose; the disconnect callback must not
                    // reconnect
                    claimDisconnect((Connection) connection);
                }
                connection.dispose();
            }
            Disposable poller = meterPoller.get();
            if (poller != null) {
                poller.dispose();
            }
        }
    }

    @Override
    public void close() {
        if (!isClosed()) {
            poll();
            this.sink.complete();
        }
        stop();
        super.close();
    }

    @Override
    protected <T> Gauge newGauge(Meter.Id id, T obj, ToDoubleFunction<T> valueFunction) {
        StatsdGauge<T> gauge = new StatsdGauge<>(id, lineBuilder(id), this.sink, obj, valueFunction,
                statsdConfig.publishUnchangedMeters());
        pollableMeters.put(id, gauge);
        return gauge;
    }

    private StatsdLineBuilder lineBuilder(Meter.Id id) {
        return lineBuilder(id, null);
    }

    private StatsdLineBuilder lineBuilder(Meter.Id id,
            @Nullable DistributionStatisticConfig distributionStatisticConfig) {
        if (lineBuilderFunction == null) {
            lineBuilderFunction = (id2, dsc2) -> {
                switch (statsdConfig.flavor()) {
                    case DATADOG:
                        return new DatadogStatsdLineBuilder(id2, config(), dsc2);
                    case TELEGRAF:
                        return new TelegrafStatsdLineBuilder(id2, config());
                    case SYSDIG:
                        return new SysdigStatsdLineBuilder(id2, config());
                    case ETSY:
                    default:
                        return new EtsyStatsdLineBuilder(id2, config(), nameMapper);
                }
            };
        }
        return lineBuilderFunction.apply(id, distributionStatisticConfig);
    }

    private DistributionStatisticConfig addInfBucket(DistributionStatisticConfig config) {
        double[] serviceLevelObjectives = config.getServiceLevelObjectiveBoundaries() == null
                ? new double[] { Double.POSITIVE_INFINITY }
                : DoubleStream
                    .concat(Arrays.stream(config.getServiceLevelObjectiveBoundaries()),
                            DoubleStream.of(Double.POSITIVE_INFINITY))
                    .toArray();
        return DistributionStatisticConfig.builder()
            .serviceLevelObjectives(serviceLevelObjectives)
            .build()
            .merge(config);
    }

    @Override
    protected Counter newCounter(Meter.Id id) {
        return new StatsdCounter(id, lineBuilder(id), this.sink);
    }

    @Override
    protected LongTaskTimer newLongTaskTimer(Meter.Id id, DistributionStatisticConfig distributionStatisticConfig) {
        StatsdLongTaskTimer ltt = new StatsdLongTaskTimer(id, lineBuilder(id, distributionStatisticConfig), this.sink,
                clock, statsdConfig.publishUnchangedMeters(), distributionStatisticConfig, getBaseTimeUnit());
        HistogramGauges.registerWithCommonFormat(ltt, this);
        pollableMeters.put(id, ltt);
        return ltt;
    }

    @Override
    protected Timer newTimer(Meter.Id id, DistributionStatisticConfig distributionStatisticConfig,
            PauseDetector pauseDetector) {

        // Adds an infinity bucket for SLO violation calculation
        if (distributionStatisticConfig.getServiceLevelObjectiveBoundaries() != null) {
            distributionStatisticConfig = addInfBucket(distributionStatisticConfig);
        }

        Timer timer = new StatsdTimer(id, lineBuilder(id, distributionStatisticConfig), this.sink, clock,
                distributionStatisticConfig, pauseDetector, getBaseTimeUnit(), statsdConfig.step().toMillis());
        HistogramGauges.registerWithCommonFormat(timer, this);
        return timer;
    }

    @Override
    protected DistributionSummary newDistributionSummary(Meter.Id id,
            DistributionStatisticConfig distributionStatisticConfig, double scale) {

        // Adds an infinity bucket for SLO violation calculation
        if (distributionStatisticConfig.getServiceLevelObjectiveBoundaries() != null) {
            distributionStatisticConfig = addInfBucket(distributionStatisticConfig);
        }

        DistributionSummary summary = new StatsdDistributionSummary(id, lineBuilder(id, distributionStatisticConfig),
                this.sink, clock, distributionStatisticConfig, scale);
        HistogramGauges.registerWithCommonFormat(summary, this);
        return summary;
    }

    @Override
    protected <T> FunctionCounter newFunctionCounter(Meter.Id id, T obj, ToDoubleFunction<T> countFunction) {
        StatsdFunctionCounter<T> fc = new StatsdFunctionCounter<>(id, obj, countFunction, lineBuilder(id), this.sink);
        pollableMeters.put(id, fc);
        return fc;
    }

    @Override
    protected <T> FunctionTimer newFunctionTimer(Meter.Id id, T obj, ToLongFunction<T> countFunction,
            ToDoubleFunction<T> totalTimeFunction, TimeUnit totalTimeFunctionUnit) {
        StatsdFunctionTimer<T> ft = new StatsdFunctionTimer<>(id, obj, countFunction, totalTimeFunction,
                totalTimeFunctionUnit, getBaseTimeUnit(), lineBuilder(id), this.sink);
        pollableMeters.put(id, ft);
        return ft;
    }

    @Override
    protected Meter newMeter(Meter.Id id, Meter.Type type, Iterable<Measurement> measurements) {
        measurements.forEach(ms -> {
            StatsdLineBuilder line = lineBuilder(id);
            Statistic stat = ms.getStatistic();
            switch (stat) {
                case COUNT:
                case TOTAL:
                case TOTAL_TIME:
                    pollableMeters.put(id.withTag(stat), () -> this.sink.next(line.count((long) ms.getValue(), stat)));
                    break;
                case VALUE:
                case ACTIVE_TASKS:
                case DURATION:
                case UNKNOWN:
                    pollableMeters.put(id.withTag(stat), () -> this.sink.next(line.gauge(ms.getValue(), stat)));
                    break;
                default:
                    break;
            }
        });
        return new DefaultMeter(id, type, measurements);
    }

    @Override
    protected TimeUnit getBaseTimeUnit() {
        return TimeUnit.MILLISECONDS;
    }

    @Override
    protected DistributionStatisticConfig defaultHistogramConfig() {
        return DistributionStatisticConfig.builder()
            .expiry(statsdConfig.step())
            .build()
            .merge(DistributionStatisticConfig.DEFAULT);
    }

    /**
     * @return constant {@literal -1}
     * @deprecated queue size is no longer available since 1.4.0
     */
    @Deprecated
    public int queueSize() {
        return -1;
    }

    /**
     * @return constant {@literal -1}
     * @deprecated queue capacity is no longer available since 1.4.0
     */
    @Deprecated
    public int queueCapacity() {
        return -1;
    }

    /**
     * A builder for configuration of less common knobs on {@link StatsdMeterRegistry}.
     */
    @Incubating(since = "1.0.1")
    public static class Builder {

        private final StatsdConfig config;

        private Clock clock = Clock.SYSTEM;

        private NamingConvention namingConvention;

        private HierarchicalNameMapper nameMapper = HierarchicalNameMapper.DEFAULT;

        private @Nullable BiFunction<Meter.Id, DistributionStatisticConfig, StatsdLineBuilder> lineBuilderFunction = null;

        private @Nullable Consumer<String> lineSink;

        Builder(StatsdConfig config) {
            this.config = config;
            this.namingConvention = namingConventionFromFlavor(config.flavor());
        }

        public Builder clock(Clock clock) {
            this.clock = clock;
            return this;
        }

        /**
         * Used for completely customizing the StatsD line format. Intended for use by
         * custom, proprietary StatsD flavors.
         * @param lineBuilderFunction A mapping from a meter ID and a Distribution
         * statistic configuration to a StatsD line generator that knows how to write
         * counts, gauges timers, and histograms in the proprietary format.
         * @return This builder.
         * @since 1.8.0
         */
        public Builder lineBuilder(
                BiFunction<Meter.Id, DistributionStatisticConfig, StatsdLineBuilder> lineBuilderFunction) {
            this.lineBuilderFunction = lineBuilderFunction;
            return this;
        }

        /**
         * Used for completely customizing the StatsD line format. Intended for use by
         * custom, proprietary StatsD flavors.
         * @param lineBuilderFunction A mapping from a meter ID to a StatsD line generator
         * that knows how to write counts, gauges timers, and histograms in the
         * proprietary format.
         * @return This builder.
         * @deprecated Use {@link #lineBuilder(BiFunction)} instead since 1.8.0.
         */
        @Deprecated
        public Builder lineBuilder(Function<Meter.Id, StatsdLineBuilder> lineBuilderFunction) {
            this.lineBuilderFunction = (id, dsc) -> lineBuilderFunction.apply(id);
            return this;
        }

        public Builder nameMapper(HierarchicalNameMapper nameMapper) {
            this.nameMapper = nameMapper;
            return this;
        }

        public Builder lineSink(Consumer<String> lineSink) {
            this.lineSink = lineSink;
            return this;
        }

        public StatsdMeterRegistry build() {
            return new StatsdMeterRegistry(config, nameMapper, namingConvention, clock, lineBuilderFunction, lineSink);
        }

    }

    @FunctionalInterface
    interface HostResolver {

        InetAddress resolve(String host) throws UnknownHostException;

    }

    private static final class PortUnreachableLoggingHandler extends ChannelInboundHandlerAdapter {

        private final WarnThenDebugLogger logger;

        PortUnreachableLoggingHandler(WarnThenDebugLogger logger) {
            this.logger = logger;
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) throws Exception {
            // otherwise Reactor Netty logs a warning for each packet
            if (cause instanceof PortUnreachableException) {
                logger.log(() -> "Failed to send metrics to " + ctx.channel().remoteAddress()
                        + ". Is the StatsD server running?", cause);
            }
            else {
                super.exceptionCaught(ctx, cause);
            }
        }

    }

    private static final class NoopFluxSink implements FluxSink<String> {

        @Override
        public FluxSink<String> next(String s) {
            return this;
        }

        @Override
        public void complete() {
        }

        @Override
        public void error(Throwable e) {
        }

        @Deprecated
        @Override
        public Context currentContext() {
            return Context.empty();
        }

        @Override
        public ContextView contextView() {
            return Context.empty();
        }

        @Override
        public long requestedFromDownstream() {
            return 0;
        }

        @Override
        public boolean isCancelled() {
            return false;
        }

        @Override
        public FluxSink<String> onRequest(LongConsumer consumer) {
            return this;
        }

        @Override
        public FluxSink<String> onCancel(Disposable d) {
            return this;
        }

        @Override
        public FluxSink<String> onDispose(Disposable d) {
            return this;
        }

    }

}
