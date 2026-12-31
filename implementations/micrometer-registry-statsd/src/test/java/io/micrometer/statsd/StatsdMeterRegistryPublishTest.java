/*
 * Copyright 2020 VMware, Inc.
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

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.micrometer.common.util.internal.logging.InternalLogLevel;
import io.micrometer.common.util.internal.logging.LogEvent;
import io.micrometer.common.util.internal.logging.MockLogger;
import io.micrometer.common.util.internal.logging.MockLoggerFactory;
import io.micrometer.core.Issue;
import io.micrometer.core.instrument.Clock;
import io.micrometer.core.instrument.Counter;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.unix.DomainSocketAddress;
import io.netty.handler.logging.LogLevel;
import io.netty.handler.logging.LoggingHandler;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.slf4j.LoggerFactory;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.netty.Connection;
import reactor.netty.DisposableChannel;
import reactor.netty.tcp.TcpServer;
import reactor.netty.udp.UdpServer;

import java.io.File;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.PortUnreachableException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Tests {@link StatsdMeterRegistry} metrics publishing functionality.
 *
 * @author Tommy Ludwig
 * @author Johnny Lim
 */
class StatsdMeterRegistryPublishTest {

    private static final String UDS_DATAGRAM_SOCKET_PATH = "/tmp/test-server.sock";

    private final AtomicInteger serverMetricReadCount = new AtomicInteger();

    private volatile boolean bound = false;

    @ParameterizedTest
    @EnumSource
    void receiveAllBufferedMetricsAfterCloseSuccessfully(StatsdProtocol protocol) throws InterruptedException {
        skipUdsTestOnWindows(protocol);
        CountDownLatch serverLatch = new CountDownLatch(3);
        DisposableChannel server = startServer(protocol, 0, serverLatch);

        final int port = getPort(server, protocol);
        StatsdMeterRegistry meterRegistry = new StatsdMeterRegistry(getBufferedConfig(protocol, port), Clock.SYSTEM);
        startRegistryAndWaitForClient(meterRegistry);
        Counter counter = Counter.builder("my.counter").register(meterRegistry);
        counter.increment();
        counter.increment();
        counter.increment();
        meterRegistry.close();
        assertThat(serverLatch.await(5, TimeUnit.SECONDS)).isTrue();

        server.disposeNow();
    }

    @ParameterizedTest
    @EnumSource
    void receiveMetricsSuccessfully(StatsdProtocol protocol) throws InterruptedException {
        skipUdsTestOnWindows(protocol);
        CountDownLatch serverLatch = new CountDownLatch(3);
        DisposableChannel server = startServer(protocol, 0, serverLatch);

        final int port = getPort(server, protocol);

        StatsdMeterRegistry meterRegistry = new StatsdMeterRegistry(getUnbufferedConfig(protocol, port), Clock.SYSTEM);
        startRegistryAndWaitForClient(meterRegistry);
        Counter counter = Counter.builder("my.counter").register(meterRegistry);
        counter.increment();
        counter.increment();
        counter.increment();
        assertThat(serverLatch.await(3, TimeUnit.SECONDS)).isTrue();

        meterRegistry.close();
        server.disposeNow();
    }

    @ParameterizedTest
    @EnumSource
    @SuppressWarnings("ReferenceEquality")
    void resumeSendingMetrics_whenServerIntermittentlyFails(StatsdProtocol protocol) throws InterruptedException {
        skipUdsTestOnWindows(protocol);
        CountDownLatch serverLatch = new CountDownLatch(1);
        AtomicInteger writeCount = new AtomicInteger();
        DisposableChannel server = startServer(protocol, 0, serverLatch);

        final int port = getPort(server, protocol);

        StatsdMeterRegistry meterRegistry = new StatsdMeterRegistry(getUnbufferedConfig(protocol, port), Clock.SYSTEM);
        startRegistryAndWaitForClient(meterRegistry);
        trackWritesForUdpClient(meterRegistry, protocol, writeCount);
        Counter counter = Counter.builder("my.counter").register(meterRegistry);
        counter.increment(1);
        assertThat(serverLatch.await(5, TimeUnit.SECONDS)).isTrue();

        Disposable firstClient = meterRegistry.statsdConnection.get();

        server.disposeNow();
        CountDownLatch server2Latch = new CountDownLatch(3);
        // client will try to send but server is down
        IntStream.range(2, 5).forEach(counter::increment);
        if (protocol == StatsdProtocol.UDP) {
            await().until(() -> writeCount.get() == 4);
        }
        server = startServer(protocol, port, server2Latch);
        assertThat(server2Latch.getCount()).isEqualTo(3);

        await().until(() -> bound);

        // Note that this guarantees this test to be passed.
        // For TCP, this will help trigger replacing client. If this triggered replacing,
        // this change will be lost.
        // For UDP, the first change seems to be lost frequently somehow.
        Counter.builder("another.counter").register(meterRegistry).increment();

        if (protocol == StatsdProtocol.TCP || protocol == StatsdProtocol.UDS_DATAGRAM) {
            await().until(() -> meterRegistry.statsdConnection.get() != firstClient);
        }

        counter.increment(5);
        counter.increment(6);
        counter.increment(7);
        assertThat(server2Latch.await(3, TimeUnit.SECONDS)).isTrue();

        meterRegistry.close();
        server.disposeNow();
    }

    @ParameterizedTest
    @EnumSource
    @Issue("#1676")
    void stopAndStartMeterRegistrySendsMetrics(StatsdProtocol protocol) throws InterruptedException {
        skipUdsTestOnWindows(protocol);
        CountDownLatch serverLatch = new CountDownLatch(3);
        DisposableChannel server = startServer(protocol, 0, serverLatch);
        final int port = getPort(server, protocol);

        StatsdMeterRegistry meterRegistry = new StatsdMeterRegistry(getUnbufferedConfig(protocol, port), Clock.SYSTEM);
        startRegistryAndWaitForClient(meterRegistry);
        Counter counter = Counter.builder("my.counter").register(meterRegistry);
        counter.increment();
        await().until(() -> serverLatch.getCount() == 2);
        meterRegistry.stop();
        await().until(() -> !isClientReady(meterRegistry));
        // These increments shouldn't be sent
        IntStream.range(0, 3).forEach(i -> counter.increment());
        startRegistryAndWaitForClient(meterRegistry);
        assertThat(serverLatch.getCount()).isEqualTo(2);
        counter.increment();
        counter.increment();
        assertThat(serverLatch.await(1, TimeUnit.SECONDS)).isTrue();

        meterRegistry.close();
        server.disposeNow();
    }

    @Test
    @Issue("#1676")
    void stopAndStartMeterRegistryWithLineSink() throws InterruptedException {
        CountDownLatch latch = new CountDownLatch(3);
        StatsdMeterRegistry meterRegistry = StatsdMeterRegistry.builder(StatsdConfig.DEFAULT)
            .lineSink(s -> latch.countDown())
            .build();
        Counter counter = Counter.builder("my.counter").register(meterRegistry);
        counter.increment();
        meterRegistry.stop();
        // These increments shouldn't be processed
        IntStream.range(0, 3).forEach(i -> counter.increment());
        meterRegistry.start();
        assertThat(latch.getCount()).isEqualTo(2);
        counter.increment();
        counter.increment();
        assertThat(latch.await(1, TimeUnit.SECONDS)).isTrue();

        meterRegistry.close();
    }

    @Test
    @Issue("#8307")
    void stopAndStartMeterRegistryWithLineSinkDoesNotSendLinesMoreThanOnce() {
        List<String> lines = new CopyOnWriteArrayList<>();
        StatsdMeterRegistry meterRegistry = StatsdMeterRegistry.builder(StatsdConfig.DEFAULT)
            .lineSink(lines::add)
            .build();
        Counter counter = Counter.builder("my.counter").register(meterRegistry);
        counter.increment();
        meterRegistry.stop();
        meterRegistry.start();
        meterRegistry.stop();
        meterRegistry.start();
        counter.increment();

        // one line before the restarts and one after them, not one more per restart
        assertThat(lines).hasSize(2);

        meterRegistry.close();
    }

    @ParameterizedTest
    @EnumSource
    @Issue("#8307")
    @SuppressWarnings("ReferenceEquality") // intentionally checking connection identity
    void stopAndImmediatelyStartMeterRegistryDoesNotSendLinesMoreThanOnce(StatsdProtocol protocol)
            throws InterruptedException {
        skipUdsTestOnWindows(protocol);
        DisposableChannel server = startServer(protocol, 0, new CountDownLatch(0));
        final int port = getPort(server, protocol);

        StatsdMeterRegistry meterRegistry = new StatsdMeterRegistry(getUnbufferedConfig(protocol, port), Clock.SYSTEM);
        startRegistryAndWaitForClient(meterRegistry);
        Counter counter = Counter.builder("my.counter").register(meterRegistry);
        Disposable connectionBeforeRestart = meterRegistry.statsdConnection.get();

        // unlike in stopAndStartMeterRegistrySendsMetrics, do not wait for the
        // disconnect from stop() to be fully processed before starting again
        meterRegistry.stop();
        meterRegistry.start();
        await().until(
                () -> meterRegistry.statsdConnection.get() != connectionBeforeRestart && isClientReady(meterRegistry));
        // leave time for a stale reconnect to complete before sending anything
        Thread.sleep(500);

        counter.increment();
        await().until(() -> serverMetricReadCount.get() >= 1);
        // a second connection would send the same line again; give it time to show up
        await().during(Duration.ofMillis(500))
            .atMost(Duration.ofSeconds(5))
            .until(() -> serverMetricReadCount.get() == 1);

        meterRegistry.close();
        server.disposeNow();
    }

    // UDP is not covered: connecting a UDP client does not fail while the backend is
    // down, so there is no connect attempt waiting to retry
    @ParameterizedTest
    @EnumSource(value = StatsdProtocol.class, names = { "TCP", "UDS_DATAGRAM" })
    @Issue("#8307")
    void stopAndStartWhileBackendDownDoesNotLeaveStaleConnectAttemptRunning(StatsdProtocol protocol)
            throws InterruptedException {
        skipUdsTestOnWindows(protocol);
        // start a server to secure an open port (or socket path), then take it down
        DisposableChannel server = startServer(protocol, 0, new CountDownLatch(0));
        final int port = getPort(server, protocol);
        server.disposeNow();

        long constructedAt = System.nanoTime();
        StatsdMeterRegistry meterRegistry = new StatsdMeterRegistry(getUnbufferedConfig(protocol, port), Clock.SYSTEM);
        Counter counter = Counter.builder("my.counter").register(meterRegistry);
        // restart while the first connection attempt is failing or waiting out its
        // backoff
        meterRegistry.stop();
        meterRegistry.start();

        server = startServer(protocol, port, new CountDownLatch(0));
        await().atMost(Duration.ofSeconds(10)).until(() -> isClientReady(meterRegistry));

        // An attempt left over from before the restart retries after a backoff of 1
        // second with up to 50% jitter, and would then connect since the backend is up.
        // Wait until that can no longer be pending (with a margin) before checking that
        // it did not.
        Duration sinceConstruction = Duration.ofNanos(System.nanoTime() - constructedAt);
        Duration remaining = Duration.ofSeconds(2).minus(sinceConstruction);
        if (!remaining.isNegative()) {
            Thread.sleep(remaining.toMillis());
        }

        counter.increment();
        await().until(() -> serverMetricReadCount.get() >= 1);
        await().during(Duration.ofMillis(500))
            .atMost(Duration.ofSeconds(5))
            .until(() -> serverMetricReadCount.get() == 1);

        meterRegistry.close();
        server.disposeNow();
    }

    @ParameterizedTest
    @EnumSource
    void whenBackendInitiallyDown_metricsSentAfterBackendStarts(StatsdProtocol protocol) throws InterruptedException {
        skipUdsTestOnWindows(protocol);
        AtomicInteger writeCount = new AtomicInteger();
        CountDownLatch serverLatch = new CountDownLatch(3);
        // start server to secure an open port
        DisposableChannel server = startServer(protocol, 0, serverLatch);
        final int port = getPort(server, protocol);
        server.disposeNow();
        StatsdMeterRegistry meterRegistry = new StatsdMeterRegistry(getUnbufferedConfig(protocol, port), Clock.SYSTEM);
        meterRegistry.start();
        trackWritesForUdpClient(meterRegistry, protocol, writeCount);
        Counter counter = Counter.builder("my.counter").register(meterRegistry);
        IntStream.range(1, 4).forEach(counter::increment);
        if (protocol == StatsdProtocol.UDP) {
            await().until(() -> writeCount.get() == 3);
        }
        assertThat(serverLatch.getCount()).isEqualTo(3);

        CountDownLatch server2Latch = new CountDownLatch(3);
        server = startServer(protocol, port, server2Latch);
        if (protocol == StatsdProtocol.TCP || protocol == StatsdProtocol.UDS_DATAGRAM) {
            waitForClientReady(meterRegistry);
        }
        assertThat(server2Latch.getCount()).isEqualTo(3);

        if (protocol == StatsdProtocol.UDP) {
            // Note that this guarantees this test to be passed.
            // For UDP, the first change seems to be lost frequently somehow.
            Counter.builder("another.counter").register(meterRegistry).increment();
        }

        counter.increment();
        counter.increment();
        counter.increment();
        assertThat(server2Latch.await(1, TimeUnit.SECONDS)).isTrue();

        meterRegistry.close();
        server.disposeNow();
    }

    @Test
    @Issue("#2624")
    @EnabledIf(value = "io.netty.channel.epoll.Epoll#isAvailable",
            disabledReason = "unreachable port errors are only reported to the client with epoll, which is only available on Linux")
    void whenUdpBackendDown_doNotLogWarningForEachPacket() {
        AtomicInteger portUnreachableCount = new AtomicInteger();
        // start server to secure an open port
        DisposableChannel server = startServer(StatsdProtocol.UDP, 0, new CountDownLatch(0));
        final int port = getPort(server, StatsdProtocol.UDP);
        server.disposeNow();
        Logger fluxReceiveLogger = (Logger) LoggerFactory.getLogger("reactor.netty.channel.FluxReceive");
        ListAppender<ILoggingEvent> fluxReceiveAppender = new ListAppender<>();
        fluxReceiveAppender.start();
        fluxReceiveLogger.addAppender(fluxReceiveAppender);
        MockLoggerFactory loggerFactory = new MockLoggerFactory();
        MockLogger registryLogger = loggerFactory.getLogger(StatsdMeterRegistry.class);
        StatsdMeterRegistry meterRegistry = loggerFactory
            .injectLogger(() -> new StatsdMeterRegistry(getUnbufferedConfig(StatsdProtocol.UDP, port), Clock.SYSTEM));
        try {
            await().until(() -> meterRegistry.statsdConnection.get() != null);
            ((Connection) meterRegistry.statsdConnection.get()).addHandlerFirst(new ChannelInboundHandlerAdapter() {
                @Override
                public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) throws Exception {
                    if (cause instanceof PortUnreachableException) {
                        portUnreachableCount.incrementAndGet();
                    }
                    super.exceptionCaught(ctx, cause);
                }
            });
            Counter counter = Counter.builder("my.counter").register(meterRegistry);
            for (int i = 1; i <= 5; i++) {
                counter.increment();
                int expectedCount = i;
                await().until(() -> portUnreachableCount.get() == expectedCount);
            }
            assertThat(fluxReceiveAppender.list).isEmpty();
            await().until(() -> registryLogger.getLogEvents().size() == 5);
            List<LogEvent> logEvents = registryLogger.getLogEvents();
            assertThat(logEvents.get(0).getLevel()).isSameAs(InternalLogLevel.WARN);
            assertThat(logEvents.get(0).getMessage()).startsWith("Failed to send metrics to ")
                .endsWith(":" + port
                        + ". Is the StatsD server running? Note that subsequent logs will be logged at debug level.");
            assertThat(logEvents.get(0).getCause()).isInstanceOf(PortUnreachableException.class);
            assertThat(logEvents.subList(1, logEvents.size())).extracting(LogEvent::getLevel)
                .containsOnly(InternalLogLevel.DEBUG);
        }
        finally {
            meterRegistry.close();
            fluxReceiveLogger.detachAppender(fluxReceiveAppender);
        }
    }

    @ParameterizedTest
    @EnumSource
    void whenRegistryStopped_doNotConnectToBackend(StatsdProtocol protocol) throws InterruptedException {
        skipUdsTestOnWindows(protocol);
        CountDownLatch serverLatch = new CountDownLatch(3);
        // start server to secure an open port
        DisposableChannel server = startServer(protocol, 0, serverLatch);
        final int port = getPort(server, protocol);
        StatsdMeterRegistry meterRegistry = new StatsdMeterRegistry(getUnbufferedConfig(protocol, port), Clock.SYSTEM);
        startRegistryAndWaitForClient(meterRegistry);
        server.disposeNow();
        meterRegistry.stop();
        await().until(() -> !isClientReady(meterRegistry));
        assertThat(serverLatch.getCount()).isEqualTo(3);

        CountDownLatch server2Latch = new CountDownLatch(3);
        startServer(protocol, port, server2Latch);
        Counter counter = Counter.builder("my.counter").register(meterRegistry);
        IntStream.range(0, 100).forEach(counter::increment);
        assertThat(server2Latch.await(1, TimeUnit.SECONDS)).isFalse();

        meterRegistry.close();
    }

    @ParameterizedTest
    @EnumSource
    @Issue("#2177")
    void whenSendError_reconnectsAndWritesNewMetrics(StatsdProtocol protocol) throws InterruptedException {
        skipUdsTestOnWindows(protocol);
        CountDownLatch serverLatch = new CountDownLatch(3);
        DisposableChannel server = startServer(protocol, 0, serverLatch);
        final int port = getPort(server, protocol);
        StatsdMeterRegistry meterRegistry = new StatsdMeterRegistry(getUnbufferedConfig(protocol, port), Clock.SYSTEM);
        startRegistryAndWaitForClient(meterRegistry);
        ((Connection) meterRegistry.statsdConnection.get()).addHandlerFirst("writeFailure",
                new ChannelOutboundHandlerAdapter() {
                    @Override
                    public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
                        throw new RuntimeException("write error for testing purposes");
                    }
                });
        Counter counter = Counter.builder("my.counter").register(meterRegistry);
        // write will cause error
        counter.increment();
        // wait for reconnect
        waitForClientReady(meterRegistry);
        // remove write exception handler
        ((Connection) meterRegistry.statsdConnection.get()).removeHandler("writeFailure");
        IntStream.range(1, 4).forEach(counter::increment);
        assertThat(serverLatch.await(3, TimeUnit.SECONDS)).isTrue();
        await().pollDelay(Duration.ofSeconds(1))
            .atMost(Duration.ofSeconds(3))
            .until(() -> serverMetricReadCount.get() == 3);

        meterRegistry.close();
        server.disposeNow();
    }

    @Issue("#2880")
    @ParameterizedTest
    @EnumSource
    void receiveParallelMetricsSuccessfully(StatsdProtocol protocol) throws InterruptedException {
        final int n = 10;

        skipUdsTestOnWindows(protocol);
        CountDownLatch serverLatch = new CountDownLatch(n);
        DisposableChannel server = startServer(protocol, 0, serverLatch);
        final int port = getPort(server, protocol);

        StatsdMeterRegistry meterRegistry = new StatsdMeterRegistry(getUnbufferedConfig(protocol, port), Clock.SYSTEM);
        startRegistryAndWaitForClient(meterRegistry);
        Counter counter = Counter.builder("my.counter").register(meterRegistry);

        IntStream.range(0, n).parallel().forEach(ignored -> counter.increment());

        assertThat(serverLatch.await(3, TimeUnit.SECONDS)).isTrue();

        meterRegistry.close();
        server.disposeNow();
    }

    @Test
    void counterIncrementWorksWithSleepAfterRegistryStart() throws InterruptedException {
        CountDownLatch serverLatch = new CountDownLatch(1);
        DisposableChannel server = startServer(StatsdProtocol.UDP, 0, serverLatch);
        final int port = getPort(server, StatsdProtocol.UDP);

        StatsdMeterRegistry registry = new StatsdMeterRegistry(getBufferedConfig(StatsdProtocol.UDP, port),
                Clock.SYSTEM);
        Thread.sleep(1000);

        Counter counter = Counter.builder("my.counter").register(registry);
        counter.increment();

        registry.close();

        assertThat(serverLatch.await(1, TimeUnit.SECONDS)).isTrue();

        server.disposeNow();
    }

    @Test
    void counterIncrementDoesNotWorkWithoutSleepAfterRegistryStart() throws InterruptedException {
        CountDownLatch serverLatch = new CountDownLatch(1);
        DisposableChannel server = startServer(StatsdProtocol.UDP, 0, serverLatch);
        final int port = getPort(server, StatsdProtocol.UDP);

        StatsdMeterRegistry registry = new StatsdMeterRegistry(getBufferedConfig(StatsdProtocol.UDP, port),
                Clock.SYSTEM);

        Counter counter = Counter.builder("my.counter").register(registry);
        counter.increment();

        registry.close();

        assertThat(serverLatch.await(1, TimeUnit.SECONDS)).isFalse();

        server.disposeNow();
    }

    @Test
    @Issue("#1252")
    void whenUdpHostResolvesToNewAddress_metricsSentToNewAddress() throws Exception {
        InetAddress oldAddress = InetAddress.getByName("127.0.0.1");
        CountDownLatch oldServerLatch = new CountDownLatch(1);
        DisposableChannel oldServer = startUdpServer(new InetSocketAddress(oldAddress, 0), oldServerLatch);
        int port = ((InetSocketAddress) oldServer.address()).getPort();
        CountDownLatch newServerLatch = new CountDownLatch(1);
        // Linux routes all of 127.0.0.0/8 to the loopback interface, other systems
        // usually only 127.0.0.1, so fall back to the IPv6 loopback address there
        InetAddress newAddress = InetAddress.getByName("127.0.0.2");
        DisposableChannel newServer = tryStartUdpServer(new InetSocketAddress(newAddress, port), newServerLatch);
        if (newServer == null) {
            newAddress = InetAddress.getByName("::1");
            newServer = tryStartUdpServer(new InetSocketAddress(newAddress, port), newServerLatch);
        }
        if (newServer == null) {
            oldServer.disposeNow();
            assumeTrue(false, "neither 127.0.0.2 nor ::1 is available");
            return;
        }

        AtomicReference<InetAddress> resolvedAddress = new AtomicReference<>(oldAddress);
        StatsdMeterRegistry meterRegistry = new StatsdMeterRegistry(getHostResolutionConfig(port), Clock.SYSTEM);
        meterRegistry.hostResolver = host -> resolvedAddress.get();
        waitForClientReady(meterRegistry);
        Counter counter = Counter.builder("my.counter").register(meterRegistry);
        counter.increment();
        assertThat(oldServerLatch.await(3, TimeUnit.SECONDS)).isTrue();

        resolvedAddress.set(newAddress);

        await().atMost(Duration.ofSeconds(5)).until(() -> {
            counter.increment();
            return newServerLatch.getCount() == 0;
        });

        meterRegistry.close();
        oldServer.disposeNow();
        newServer.disposeNow();
    }

    private @Nullable DisposableChannel tryStartUdpServer(InetSocketAddress address, CountDownLatch serverLatch) {
        try {
            return startUdpServer(address, serverLatch);
        }
        catch (RuntimeException e) {
            return null;
        }
    }

    private DisposableChannel startUdpServer(InetSocketAddress address, CountDownLatch serverLatch) {
        return UdpServer.create()
            .bindAddress(() -> address)
            .handle((in, out) -> in.receive().asString().flatMap(packet -> {
                serverLatch.countDown();
                return Flux.never();
            }))
            .bindNow(Duration.ofSeconds(2));
    }

    private StatsdConfig getHostResolutionConfig(int port) {
        return new StatsdConfig() {
            @Override
            public @Nullable String get(String key) {
                return null;
            }

            @Override
            public String host() {
                return "127.0.0.1";
            }

            @Override
            public int port() {
                return port;
            }

            @Override
            public StatsdProtocol protocol() {
                return StatsdProtocol.UDP;
            }

            @Override
            public boolean buffered() {
                return false;
            }

            @Override
            public Duration hostResolutionInterval() {
                return Duration.ofMillis(100);
            }
        };
    }

    private void skipUdsTestOnWindows(StatsdProtocol protocol) {
        if (protocol == StatsdProtocol.UDS_DATAGRAM)
            assumeTrue(!OS.WINDOWS.isCurrentOs());
    }

    private int getPort(DisposableChannel server, StatsdProtocol protocol) {
        if (protocol == StatsdProtocol.UDS_DATAGRAM)
            return 0;
        return ((InetSocketAddress) server.address()).getPort();
    }

    private void trackWritesForUdpClient(StatsdMeterRegistry meterRegistry, StatsdProtocol protocol,
            AtomicInteger writeCount) {
        if (protocol == io.micrometer.statsd.StatsdProtocol.UDP) {
            await().until(() -> meterRegistry.statsdConnection.get() != null);
            ((Connection) meterRegistry.statsdConnection.get())
                .addHandlerFirst(new LoggingHandler("testudpclient", LogLevel.INFO))
                .addHandlerFirst(new ChannelOutboundHandlerAdapter() {
                    @Override
                    public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
                        writeCount.incrementAndGet();
                        super.write(ctx, msg, promise);
                    }
                });
        }
    }

    private void startRegistryAndWaitForClient(StatsdMeterRegistry meterRegistry) {
        meterRegistry.start();
        waitForClientReady(meterRegistry);
    }

    private void waitForClientReady(StatsdMeterRegistry meterRegistry) {
        await().until(() -> isClientReady(meterRegistry));
    }

    private boolean isClientReady(StatsdMeterRegistry meterRegistry) {
        Disposable connection = meterRegistry.statsdConnection.get();
        return connection != null && !connection.isDisposed();
    }

    private DisposableChannel startServer(StatsdProtocol protocol, int port, CountDownLatch serverLatch) {
        this.serverMetricReadCount.set(0);
        this.bound = false;
        if (protocol == StatsdProtocol.UDP || protocol == StatsdProtocol.UDS_DATAGRAM) {
            return UdpServer.create()
                .bindAddress(() -> protocol == StatsdProtocol.UDP
                        ? InetSocketAddress.createUnresolved("localhost", port) : newDomainSocketAddress())
                .handle((in, out) -> in.receive()
                    .asString()
                    .flatMap(packet -> Flux.just(packet.split("\n")))
                    .flatMap(packetLine -> {
                        serverLatch.countDown();
                        serverMetricReadCount.getAndIncrement();
                        return Flux.never();
                    }))
                .doOnBound((server) -> bound = true)
                .doOnUnbound((server) -> bound = false)
                .wiretap("udpserver", LogLevel.INFO)
                .bindNow(Duration.ofSeconds(2));
        }
        else if (protocol == StatsdProtocol.TCP) {
            AtomicReference<DisposableChannel> channel = new AtomicReference<>();
            return TcpServer.create()
                .host("localhost")
                .port(port)
                .handle((in, out) -> in.receive()
                    .asString()
                    .flatMap(packet -> Flux.just(packet.split("\n")))
                    .flatMap(packetLine -> {
                        IntStream.range(0, packetLine.split("my.counter").length - 1).forEach(i -> {
                            serverLatch.countDown();
                            serverMetricReadCount.getAndIncrement();
                        });
                        in.withConnection(channel::set);
                        return Flux.never();
                    }))
                .doOnBound((server) -> bound = true)
                .doOnUnbound((server) -> {
                    bound = false;
                    if (channel.get() != null) {
                        channel.get().dispose();
                    }
                })
                .wiretap("tcpserver", LogLevel.INFO)
                .bindNow(Duration.ofSeconds(5));
        }
        else {
            throw new IllegalArgumentException(
                    "test implementation does not currently support the protocol " + protocol);
        }
    }

    private static DomainSocketAddress newDomainSocketAddress() {
        try {
            File tempFile = new File(UDS_DATAGRAM_SOCKET_PATH);
            tempFile.delete();
            tempFile.deleteOnExit();
            return new DomainSocketAddress(tempFile);
        }
        catch (Exception e) {
            throw new RuntimeException("Error creating a temporary file", e);
        }
    }

    private StatsdConfig getUnbufferedConfig(StatsdProtocol protocol, int port) {
        return getConfig(protocol, port, false);
    }

    private StatsdConfig getBufferedConfig(StatsdProtocol protocol, int port) {
        return getConfig(protocol, port, true);
    }

    private StatsdConfig getConfig(StatsdProtocol protocol, int port, boolean buffered) {
        return new StatsdConfig() {
            @Override
            public @Nullable String get(String key) {
                return null;
            }

            @Override
            public String host() {
                return protocol == StatsdProtocol.UDS_DATAGRAM ? UDS_DATAGRAM_SOCKET_PATH : "localhost";
            }

            @Override
            public int port() {
                return port;
            }

            @Override
            public StatsdProtocol protocol() {
                return protocol;
            }

            @Override
            public boolean buffered() {
                return buffered;
            }
        };
    }

}
