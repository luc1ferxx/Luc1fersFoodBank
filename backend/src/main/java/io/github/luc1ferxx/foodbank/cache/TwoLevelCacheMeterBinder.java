package io.github.luc1ferxx.foodbank.cache;


import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.binder.MeterBinder;
import io.micrometer.core.instrument.binder.cache.CaffeineCacheMetrics;
import org.springframework.boot.cache.metrics.CacheMeterBinderProvider;


/**
 * Publishes both levels under Micrometer's standard cache meter names, told apart by a {@code level} tag:
 * <ul>
 *     <li>{@code cache.gets{level=l1,result=hit|miss}}, {@code cache.puts}, {@code cache.evictions} and
 *     {@code cache.size} for L1 (from Caffeine's own stats; an L1 miss is filled from L2 or the database);</li>
 *     <li>{@code cache.gets{level=l2,result=hit|miss|error|skipped}} for Redis reads: {@code error} is a read
 *     that failed or timed out, {@code skipped} one not attempted because the circuit breaker is open;</li>
 *     <li>{@code cache.load{level=l2,result=success|failure}}: values loaded from the database because
 *     neither level had them. This, not the L2 miss count, is the database load: during a Redis outage
 *     every L1 miss is an L2 error or skip followed by a load;</li>
 *     <li>{@code cache.puts{level=l2}} and {@code cache.evictions{level=l2}} (explicit deletes) for Redis;</li>
 *     <li>{@code onlineorder.cache.invalidations.received} for L1 drops requested by other instances.</li>
 * </ul>
 * Redis errors of every operation are also counted by {@code onlineorder.cache.errors}.
 */
public class TwoLevelCacheMeterBinder implements MeterBinder {

    private final TwoLevelCache cache;
    private final Tags tags;


    public TwoLevelCacheMeterBinder(TwoLevelCache cache, Iterable<Tag> tags) {
        this.cache = cache;
        this.tags = Tags.of(tags).and("cache", cache.getName());
    }


    @Override
    public void bindTo(MeterRegistry registry) {
        new CaffeineCacheMetrics<>(cache.getNativeCache(), cache.getName(), tags.and("level", "l1")).bindTo(registry);

        // Aggregate by cache, never by a menu or restaurant ID.
        FunctionCounter.builder("onlineorder.cache.coalesced", cache, TwoLevelCache::coalescedCount)
                .tags(tags)
                .description("Calls that observed a pending same-key load on this instance")
                .register(registry);
        Gauge.builder("onlineorder.cache.waiters", cache, TwoLevelCache::waitingCallers)
                .tags(tags)
                .description("Calls joining a pending same-key load on this instance")
                .register(registry);

        Tags remoteTags = tags.and("level", "l2");
        FunctionCounter.builder("cache.gets", cache, TwoLevelCache::remoteHitCount)
                .tags(remoteTags.and("result", "hit"))
                .description("Redis (L2) reads that found the entry")
                .register(registry);
        FunctionCounter.builder("cache.gets", cache, TwoLevelCache::remoteMissCount)
                .tags(remoteTags.and("result", "miss"))
                .description("Redis (L2) reads that found no entry")
                .register(registry);
        FunctionCounter.builder("cache.gets", cache, TwoLevelCache::remoteErrorCount)
                .tags(remoteTags.and("result", "error"))
                .description("Redis (L2) reads that failed or timed out")
                .register(registry);
        FunctionCounter.builder("cache.gets", cache, TwoLevelCache::remoteSkipCount)
                .tags(remoteTags.and("result", "skipped"))
                .description("Redis (L2) reads skipped because the Redis circuit breaker was open")
                .register(registry);
        FunctionCounter.builder("cache.load", cache, TwoLevelCache::sourceLoadCount)
                .tags(remoteTags.and("result", "success"))
                .description("Values loaded from the database because neither cache level had them")
                .register(registry);
        FunctionCounter.builder("cache.load", cache, TwoLevelCache::sourceLoadFailureCount)
                .tags(remoteTags.and("result", "failure"))
                .description("Database loads for this cache that failed")
                .register(registry);
        FunctionCounter.builder("cache.puts", cache, TwoLevelCache::remotePutCount)
                .tags(remoteTags)
                .description("Entries written to Redis (L2)")
                .register(registry);
        FunctionCounter.builder("cache.evictions", cache, TwoLevelCache::remoteEvictionCount)
                .tags(remoteTags)
                .description("Entries explicitly deleted from Redis (L2)")
                .register(registry);
        FunctionCounter.builder("onlineorder.cache.invalidations.received", cache, TwoLevelCache::remoteInvalidationsReceivedCount)
                .tags(tags)
                .description("L1 entries or whole L1 caches dropped because another instance changed them")
                .register(registry);
    }


    /**
     * Lets Spring Boot's cache metrics auto-configuration bind every {@link TwoLevelCache} at startup, with
     * the same {@code cache} and {@code cache.manager} tags it uses for the built-in cache types.
     */
    public static class Provider implements CacheMeterBinderProvider<TwoLevelCache> {

        @Override
        public MeterBinder getMeterBinder(TwoLevelCache cache, Iterable<Tag> tags) {
            return new TwoLevelCacheMeterBinder(cache, tags);
        }
    }
}
