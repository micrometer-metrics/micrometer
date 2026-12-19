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
package io.micrometer.core.instrument.binder.tomcat;

import io.micrometer.core.instrument.*;
import io.micrometer.core.instrument.binder.BaseUnits;
import io.micrometer.core.instrument.binder.MeterBinder;
import org.apache.catalina.Manager;
import org.jspecify.annotations.Nullable;

import javax.management.*;
import java.lang.management.ManagementFactory;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;

/**
 * {@link MeterBinder} for Tomcat.
 * <p>
 * Note: the {@link #close()} method should be called when the application shuts down to
 * clean up listeners this binder registers.
 *
 * @author Clint Checketts
 * @author Jon Schneider
 * @author Johnny Lim
 */
public class TomcatMetrics implements MeterBinder, AutoCloseable {

    private static final String JMX_DOMAIN_EMBEDDED = "Tomcat";

    private static final String JMX_DOMAIN_STANDALONE = "Catalina";

    private static final String OBJECT_NAME_SERVER_SUFFIX = ":type=Server";

    private static final String OBJECT_NAME_SERVER_EMBEDDED = JMX_DOMAIN_EMBEDDED + OBJECT_NAME_SERVER_SUFFIX;

    private static final String OBJECT_NAME_SERVER_STANDALONE = JMX_DOMAIN_STANDALONE + OBJECT_NAME_SERVER_SUFFIX;

    // The :type=GlobalRequestProcessor,name=*,Upgrade=* ObjectName shape is shared by
    // RequestGroupInfo (HTTP/1.1 + HTTP/2 per-connector aggregator) and UpgradeGroupInfo
    // (servlet upgrades such as WebSocket). They expose different attribute sets, so we
    // only register meters for the former. Tomcat wraps RequestGroupInfo in a
    // BaseModelMBean, so MBeanServer.isInstanceOf and className comparison both fail;
    // we discriminate on the presence of "requestCount" (defining attribute of
    // RequestGroupInfo, absent from UpgradeGroupInfo which exposes
    // msgsReceived/msgsSent).
    private static final String REQUEST_GROUP_INFO_ATTRIBUTE = "requestCount";

    private final @Nullable Manager manager;

    private final MBeanServer mBeanServer;

    private final Iterable<Tag> tags;

    private final Set<NotificationListener> notificationListeners = ConcurrentHashMap.newKeySet();

    private volatile @Nullable String jmxDomain;

    public TomcatMetrics(@Nullable Manager manager, Iterable<Tag> tags) {
        this(manager, tags, getMBeanServer());
    }

    public TomcatMetrics(@Nullable Manager manager, Iterable<Tag> tags, MBeanServer mBeanServer) {
        this.manager = manager;
        this.tags = tags;
        this.mBeanServer = mBeanServer;

        if (manager != null) {
            this.jmxDomain = manager.getContext().getDomain();
        }
    }

    public static void monitor(MeterRegistry registry, @Nullable Manager manager, String... tags) {
        monitor(registry, manager, Tags.of(tags));
    }

    public static void monitor(MeterRegistry registry, @Nullable Manager manager, Iterable<Tag> tags) {
        new TomcatMetrics(manager, tags).bindTo(registry);
    }

    public static MBeanServer getMBeanServer() {
        List<MBeanServer> mBeanServers = MBeanServerFactory.findMBeanServer(null);
        if (!mBeanServers.isEmpty()) {
            return mBeanServers.get(0);
        }
        return ManagementFactory.getPlatformMBeanServer();
    }

    @Override
    public void bindTo(MeterRegistry registry) {
        registerGlobalRequestMetrics(registry);
        registerServletMetrics(registry);
        registerCacheMetrics(registry);
        registerThreadPoolMetrics(registry);
        registerSessionMetrics(registry);
    }

    private void registerSessionMetrics(MeterRegistry registry) {
        if (manager == null) {
            // If the binder is created but unable to find the session manager don't
            // register those metrics
            return;
        }

        Gauge.builder("tomcat.sessions.active.max", manager, Manager::getMaxActive)
            .description("The maximum number of sessions that have been active at the same time")
            .tags(tags)
            .baseUnit(BaseUnits.SESSIONS)
            .register(registry);

        Gauge.builder("tomcat.sessions.active.current", manager, Manager::getActiveSessions)
            .description("The current number of active sessions")
            .tags(tags)
            .baseUnit(BaseUnits.SESSIONS)
            .register(registry);

        FunctionCounter.builder("tomcat.sessions.created", manager, Manager::getSessionCounter)
            .description("The number of sessions created")
            .tags(tags)
            .baseUnit(BaseUnits.SESSIONS)
            .register(registry);

        FunctionCounter.builder("tomcat.sessions.expired", manager, Manager::getExpiredSessions)
            .description("The number of sessions that expired, not including explicit invalidations")
            .tags(tags)
            .baseUnit(BaseUnits.SESSIONS)
            .register(registry);

        FunctionCounter.builder("tomcat.sessions.rejected", manager, Manager::getRejectedSessions)
            .description("The number of sessions rejected because the maximum number of active sessions was reached")
            .tags(tags)
            .baseUnit(BaseUnits.SESSIONS)
            .register(registry);

        TimeGauge.builder("tomcat.sessions.alive.max", manager, TimeUnit.SECONDS, Manager::getSessionMaxAliveTime)
            .description("The longest time an expired session had been alive")
            .tags(tags)
            .register(registry);
    }

    private void registerThreadPoolMetrics(MeterRegistry registry) {
        registerMetricsEventually(":type=ThreadPool,name=*", (name, allTags) -> {
            Gauge
                .builder("tomcat.threads.config.max", mBeanServer,
                        s -> safeDouble(() -> s.getAttribute(name, "maxThreads")))
                .description("The configured maximum number of threads in the pool")
                .tags(allTags)
                .baseUnit(BaseUnits.THREADS)
                .register(registry);

            Gauge
                .builder("tomcat.threads.busy", mBeanServer,
                        s -> safeDouble(() -> s.getAttribute(name, "currentThreadsBusy")))
                .description("The number of threads in the pool that are in use")
                .tags(allTags)
                .baseUnit(BaseUnits.THREADS)
                .register(registry);

            Gauge
                .builder("tomcat.threads.current", mBeanServer,
                        s -> safeDouble(() -> s.getAttribute(name, "currentThreadCount")))
                .description("The current number of threads in the pool")
                .tags(allTags)
                .baseUnit(BaseUnits.THREADS)
                .register(registry);

            Gauge
                .builder("tomcat.connections.current", mBeanServer,
                        s -> safeDouble(() -> s.getAttribute(name, "connectionCount")))
                .description("The current number of connections")
                .tags(allTags)
                .baseUnit(BaseUnits.CONNECTIONS)
                .register(registry);

            Gauge
                .builder("tomcat.connections.keepalive.current", mBeanServer,
                        s -> safeDouble(() -> s.getAttribute(name, "keepAliveCount")))
                .description("The current number of keep-alive connections")
                .tags(allTags)
                .baseUnit(BaseUnits.CONNECTIONS)
                .register(registry);

            Gauge
                .builder("tomcat.connections.config.max", mBeanServer,
                        s -> safeDouble(() -> s.getAttribute(name, "maxConnections")))
                .description("The configured maximum number of connections")
                .tags(allTags)
                .baseUnit(BaseUnits.CONNECTIONS)
                .register(registry);
        });
    }

    private void registerCacheMetrics(MeterRegistry registry) {
        registerMetricsEventually(":type=StringCache", (name, allTags) -> {
            FunctionCounter
                .builder("tomcat.cache.access", mBeanServer, s -> safeDouble(() -> s.getAttribute(name, "accessCount")))
                .description("The number of string cache lookups")
                .tags(allTags)
                .register(registry);

            FunctionCounter
                .builder("tomcat.cache.hit", mBeanServer, s -> safeDouble(() -> s.getAttribute(name, "hitCount")))
                .description("The number of string cache hits")
                .tags(allTags)
                .register(registry);
        });
    }

    private void registerServletMetrics(MeterRegistry registry) {
        registerMetricsEventually(":j2eeType=Servlet,name=*,*", (name, allTags) -> {
            FunctionCounter
                .builder("tomcat.servlet.error", mBeanServer, s -> safeDouble(() -> s.getAttribute(name, "errorCount")))
                .tags(allTags)
                .register(registry);

            FunctionTimer
                .builder("tomcat.servlet.request", mBeanServer,
                        s -> safeLong(() -> s.getAttribute(name, "requestCount")),
                        s -> safeDouble(() -> s.getAttribute(name, "processingTime")), TimeUnit.MILLISECONDS)
                .tags(allTags)
                .register(registry);

            TimeGauge
                .builder("tomcat.servlet.request.max", mBeanServer, TimeUnit.MILLISECONDS,
                        s -> safeDouble(() -> s.getAttribute(name, "maxTime")))
                .tags(allTags)
                .register(registry);
        });
    }

    private void registerGlobalRequestMetrics(MeterRegistry registry) {
        // The trailing ",*" lets the pattern also match the per-upgrade MBean that
        // Tomcat registers for HTTP/2 (an extra Upgrade="h2c" key). Without it, HTTP/2
        // traffic is silently dropped from the tomcat.global.* meters.
        registerMetricsEventually(":type=GlobalRequestProcessor,name=*,*", (name, allTags) -> {
            // Skip UpgradeGroupInfo (e.g., the WebSocket servlet-upgrade aggregator)
            // which shares this ObjectName shape but exposes a different attribute set;
            // registering meters against it would produce NaN/0 series.
            if (!isRequestGroupInfo(name)) {
                return;
            }
            // The Upgrade key disambiguates the HTTP/2 RequestGroupInfo from the
            // HTTP/1.1 one that shares the same connector name; surface it as a tag so
            // both series can register and stay distinguishable.
            Tags tagsWithUpgrade = Tags.concat(allTags, "upgrade", upgradeTagValue(name));

            FunctionCounter
                .builder("tomcat.global.sent", mBeanServer, s -> safeDouble(() -> s.getAttribute(name, "bytesSent")))
                .description("The amount of data sent")
                .tags(tagsWithUpgrade)
                .baseUnit(BaseUnits.BYTES)
                .register(registry);

            FunctionCounter
                .builder("tomcat.global.received", mBeanServer,
                        s -> safeDouble(() -> s.getAttribute(name, "bytesReceived")))
                .description("The amount of data received")
                .tags(tagsWithUpgrade)
                .baseUnit(BaseUnits.BYTES)
                .register(registry);

            FunctionCounter
                .builder("tomcat.global.error", mBeanServer, s -> safeDouble(() -> s.getAttribute(name, "errorCount")))
                .description("The number of requests that resulted in an error")
                .tags(tagsWithUpgrade)
                .register(registry);

            FunctionTimer
                .builder("tomcat.global.request", mBeanServer,
                        s -> safeLong(() -> s.getAttribute(name, "requestCount")),
                        s -> safeDouble(() -> s.getAttribute(name, "processingTime")), TimeUnit.MILLISECONDS)
                .description("The number of requests processed and the time spent on them")
                .tags(tagsWithUpgrade)
                .register(registry);

            TimeGauge
                .builder("tomcat.global.request.max", mBeanServer, TimeUnit.MILLISECONDS,
                        s -> safeDouble(() -> s.getAttribute(name, "maxTime")))
                .description("The maximum time spent processing a request")
                .tags(tagsWithUpgrade)
                .register(registry);
        });
    }

    private static String upgradeTagValue(ObjectName name) {
        String upgrade = name.getKeyProperty("Upgrade");
        if (upgrade == null) {
            return "none";
        }
        return unquoteKeyProperty(upgrade);
    }

    /**
     * Strip the optional surrounding quotes from an {@link ObjectName} key-property
     * value. JMX only quotes values that contain reserved characters, so unquoted values
     * are returned as-is; quoted values are unescaped through {@link ObjectName#unquote}
     * so backslash escapes survive the round-trip.
     */
    private static String unquoteKeyProperty(String value) {
        if (value.length() >= 2 && value.charAt(0) == '"' && value.charAt(value.length() - 1) == '"') {
            return ObjectName.unquote(value);
        }
        return value;
    }

    private boolean isRequestGroupInfo(ObjectName name) {
        try {
            // Tomcat's modeler exposes the attribute as "requestCount" (lowercase, per
            // its mbean-descriptors), whereas a Standard MBean derived from a getter
            // exposes it as "RequestCount" (capitalized JavaBean convention). Accept
            // either casing so both forms are recognized.
            for (MBeanAttributeInfo attribute : mBeanServer.getMBeanInfo(name).getAttributes()) {
                if (REQUEST_GROUP_INFO_ATTRIBUTE.equalsIgnoreCase(attribute.getName())) {
                    return true;
                }
            }
            return false;
        }
        catch (InstanceNotFoundException | IntrospectionException | ReflectionException ex) {
            // The MBean was unregistered or its metadata is unavailable; treat it as a
            // non-match so the callback skips it.
            return false;
        }
    }

    /**
     * If the Tomcat MBeans already exist, register metrics immediately. Otherwise
     * register an MBean registration listener with the MBeanServer and register metrics
     * when/if the MBeans becomes available.
     */
    private void registerMetricsEventually(String namePatternSuffix, BiConsumer<ObjectName, Iterable<Tag>> perObject) {
        if (getJmxDomain() != null) {
            Set<ObjectName> objectNames = this.mBeanServer.queryNames(getNamePattern(namePatternSuffix), null);
            if (!objectNames.isEmpty()) {
                // MBeans are present, so we can register metrics now.
                objectNames.forEach(objectName -> perObject.accept(objectName, Tags.concat(tags, nameTag(objectName))));
                return;
            }
        }

        // MBean isn't yet registered, so we'll set up a notification to wait for them to
        // be present and register
        // metrics later.
        NotificationListener notificationListener = new NotificationListener() {
            @Override
            public void handleNotification(Notification notification, Object handback) {
                MBeanServerNotification mBeanServerNotification = (MBeanServerNotification) notification;
                ObjectName objectName = mBeanServerNotification.getMBeanName();
                perObject.accept(objectName, Tags.concat(tags, nameTag(objectName)));
                if (getNamePattern(namePatternSuffix).isPattern()) {
                    // patterns can match multiple MBeans so don't remove listener
                    return;
                }
                try {
                    mBeanServer.removeNotificationListener(MBeanServerDelegate.DELEGATE_NAME, this);
                    notificationListeners.remove(this);
                }
                catch (InstanceNotFoundException | ListenerNotFoundException ex) {
                    throw new RuntimeException(ex);
                }
            }
        };
        notificationListeners.add(notificationListener);

        NotificationFilter notificationFilter = (NotificationFilter) notification -> {
            if (!MBeanServerNotification.REGISTRATION_NOTIFICATION.equals(notification.getType())) {
                return false;
            }

            // we can safely downcast now
            ObjectName objectName = ((MBeanServerNotification) notification).getMBeanName();
            return getNamePattern(namePatternSuffix).apply(objectName);
        };

        try {
            mBeanServer.addNotificationListener(MBeanServerDelegate.DELEGATE_NAME, notificationListener,
                    notificationFilter, null);
        }
        catch (InstanceNotFoundException e) {
            // should never happen
            throw new RuntimeException("Error registering MBean listener", e);
        }
    }

    private ObjectName getNamePattern(String namePatternSuffix) {
        try {
            return new ObjectName(getJmxDomain() + namePatternSuffix);
        }
        catch (MalformedObjectNameException e) {
            // should never happen
            throw new RuntimeException("Error registering Tomcat JMX based metrics", e);
        }
    }

    private @Nullable String getJmxDomain() {
        if (this.jmxDomain == null) {
            if (hasObjectName(OBJECT_NAME_SERVER_EMBEDDED)) {
                this.jmxDomain = JMX_DOMAIN_EMBEDDED;
            }
            else if (hasObjectName(OBJECT_NAME_SERVER_STANDALONE)) {
                this.jmxDomain = JMX_DOMAIN_STANDALONE;
            }
        }
        return this.jmxDomain;
    }

    /**
     * Set JMX domain. If unset, default values will be used as follows:
     *
     * <ul>
     * <li>Embedded Tomcat: "Tomcat"</li>
     * <li>Standalone Tomcat: "Catalina"</li>
     * </ul>
     * @param jmxDomain JMX domain to be used
     * @since 1.0.11
     */
    public void setJmxDomain(String jmxDomain) {
        this.jmxDomain = jmxDomain;
    }

    private boolean hasObjectName(String name) {
        try {
            return this.mBeanServer.queryNames(new ObjectName(name), null).size() == 1;
        }
        catch (MalformedObjectNameException ex) {
            throw new RuntimeException(ex);
        }
    }

    private double safeDouble(Callable<Object> callable) {
        try {
            return Double.parseDouble(callable.call().toString());
        }
        catch (Exception e) {
            return Double.NaN;
        }
    }

    private long safeLong(Callable<Object> callable) {
        try {
            return Long.parseLong(callable.call().toString());
        }
        catch (Exception e) {
            return 0;
        }
    }

    private Iterable<Tag> nameTag(ObjectName name) {
        String nameTagValue = name.getKeyProperty("name");
        if (nameTagValue != null) {
            return Tags.of("name", unquoteKeyProperty(nameTagValue));
        }
        return Collections.emptyList();
    }

    @Override
    public void close() {
        for (NotificationListener notificationListener : this.notificationListeners) {
            try {
                this.mBeanServer.removeNotificationListener(MBeanServerDelegate.DELEGATE_NAME, notificationListener);
            }
            catch (InstanceNotFoundException | ListenerNotFoundException ignore) {
            }
        }
        this.notificationListeners.clear();
    }

}
