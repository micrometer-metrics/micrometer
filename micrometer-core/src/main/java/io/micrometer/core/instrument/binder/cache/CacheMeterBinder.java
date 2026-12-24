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
package io.micrometer.core.instrument.binder.cache;

import io.micrometer.core.instrument.*;
import io.micrometer.core.instrument.binder.MeterBinder;
import io.micrometer.core.instrument.noop.NoopMeter;
import org.jspecify.annotations.Nullable;

import java.lang.ref.WeakReference;
import java.util.Collections;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

/**
 * A common base class for cache metrics that ensures that all caches are instrumented
 * with the same basic set of metrics while allowing for additional detail that is
 * specific to an individual implementation.
 * <p>
 * Having this common base set of metrics ensures that you can reason about basic cache
 * performance in a dimensional slice that spans different cache implementations in your
 * application.
 *
 * @author Jon Schneider
 */
public abstract class CacheMeterBinder<C> implements MeterBinder {

    private static final String DESCRIPTION_CACHE_GETS = "The number of times cache lookup methods have returned a cached (hit) or uncached (newly loaded or null) value (miss).";

    static final long UNSUPPORTED = -1L;

    private final WeakReference<C> cacheRef;

    private final Iterable<Tag> tags;

    private final Map<MeterRegistry, Set<Meter.Id>> registeredMeterIds = Collections
        .synchronizedMap(new WeakHashMap<>());

    public CacheMeterBinder(C cache, String cacheName, Iterable<Tag> tags) {
        this.tags = Tags.concat(tags, "cache", cacheName);
        this.cacheRef = new WeakReference<>(cache);
    }

    protected @Nullable C getCache() {
        return cacheRef.get();
    }

    @Override
    public final synchronized void bindTo(MeterRegistry registry) {
        C cache = getCache();
        if (cache == null) {
            return;
        }
        if (size() != null) {
            trackMeter(registry, Gauge.builder("cache.size", cache, c -> {
                Long size = size();
                return size == null ? 0 : size;
            })
                .tags(tags)
                .description(
                        "The number of entries in this cache. This may be an approximation, depending on the type of cache.")
                .register(registry));
        }

        if (missCount() != null) {
            trackMeter(registry, FunctionCounter.builder("cache.gets", cache, c -> {
                Long misses = missCount();
                return misses == null ? 0 : misses;
            }).tags(tags).tag("result", "miss").description(DESCRIPTION_CACHE_GETS).register(registry));
        }

        if (hitCount() != UNSUPPORTED) {
            trackMeter(registry,
                    FunctionCounter.builder("cache.gets", cache, c -> hitCount())
                        .tags(tags)
                        .tag("result", "hit")
                        .description(DESCRIPTION_CACHE_GETS)
                        .register(registry));
        }

        if (putCount() != UNSUPPORTED) {
            trackMeter(registry,
                    FunctionCounter.builder("cache.puts", cache, c -> putCount())
                        .tags(tags)
                        .description("The number of entries added to the cache")
                        .register(registry));
        }

        if (evictionCount() != null) {
            trackMeter(registry, FunctionCounter.builder("cache.evictions", cache, c -> {
                Long evictions = evictionCount();
                return evictions == null ? 0 : evictions;
            }).tags(tags).description("The number of times the cache was evicted.").register(registry));
        }

        bindImplementationSpecificMetrics(registry);
    }

    /**
     * Track a meter registered by this binder so it can be removed by {@link #unbind}.
     * Subclasses should call this for meters registered in
     * {@link #bindImplementationSpecificMetrics(MeterRegistry)}.
     * @param registry the registry the meter was registered with
     * @param meter the meter returned when registering
     * @param <M> the meter type
     * @return the meter passed in
     * @since 1.19.0
     */
    protected final <M extends Meter> M trackMeter(MeterRegistry registry, M meter) {
        if (!(meter instanceof NoopMeter)) {
            synchronized (registeredMeterIds) {
                registeredMeterIds.computeIfAbsent(registry, key -> new HashSet<>()).add(meter.getId());
            }
        }
        return meter;
    }

    /**
     * Remove the meters this binder registered from the given registry.
     * @param registry the registry to remove meters from
     * @since 1.19.0
     */
    public final synchronized void unbind(MeterRegistry registry) {
        Set<Meter.Id> meterIds = registeredMeterIds.remove(registry);
        if (meterIds != null) {
            meterIds.forEach(registry::remove);
        }
    }

    /**
     * MOST cache implementations provide a means of retrieving the number of entries.
     * Even if
     * @return Total number of cache entries. This value may go up or down with puts,
     * removes, and evictions. Returns {@code null} if the cache implementation does not
     * provide a way to track cache size.
     */
    protected abstract @Nullable Long size();

    /**
     * @return Get requests that resulted in a "hit" against an existing cache entry.
     * Monotonically increasing hit count. Returns -1 if the cache implementation does not
     * support this.
     */
    protected abstract long hitCount();

    /**
     * @return Get requests that resulted in a "miss", or didn't match an existing cache
     * entry. Monotonically increasing count. Returns {@code null} if the cache
     * implementation does not provide a way to track miss count, especially in
     * distributed caches.
     */
    protected abstract @Nullable Long missCount();

    /**
     * @return Total number of entries that have been evicted from the cache.
     * Monotonically increasing eviction count. Returns {@code null} if the cache
     * implementation does not support eviction, or does not provide a way to track the
     * eviction count.
     */
    protected abstract @Nullable Long evictionCount();

    /**
     * The put mechanism is unimportant - this count applies to entries added to the cache
     * according to a pre-defined load function such as exists in Guava/Caffeine caches as
     * well as manual puts. Note that Guava/Caffeine caches don't count manual puts.
     * Returns -1 if the cache implementation does not support this.
     * @return Total number of entries added to the cache. Monotonically increasing count.
     */
    protected abstract long putCount();

    /**
     * Bind detailed metrics that are particular to the cache implementation, e.g. load
     * duration for Caffeine caches, heap and disk size for EhCache caches. These metrics
     * are above and beyond the basic set of metrics that is common to all caches.
     * @param registry The registry to bind metrics to.
     */
    protected abstract void bindImplementationSpecificMetrics(MeterRegistry registry);

    protected Iterable<Tag> getTagsWithCacheName() {
        return tags;
    }

}
