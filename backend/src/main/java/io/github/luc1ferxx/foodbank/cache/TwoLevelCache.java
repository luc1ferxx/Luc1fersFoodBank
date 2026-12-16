package io.github.luc1ferxx.foodbank.cache;


import com.github.benmanes.caffeine.cache.AsyncCache;
import com.github.benmanes.caffeine.cache.Cache;
import org.springframework.cache.interceptor.CacheErrorHandler;
import org.springframework.cache.support.AbstractValueAdaptingCache;
import org.springframework.util.Assert;


import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;


/**
 * A Spring {@link org.springframework.cache.Cache} with a per-instance Caffeine L1 in front of a shared
 * L2 (Redis).
 * <ul>
 *     <li>Reads check L1, then L2, then run the loader; an L2 hit or a loaded value is copied into L1.</li>
 *     <li>{@link #get(Object, Callable)} (used by {@code @Cacheable(sync = true)}) is single-flight per key
 *     and instance: a burst of misses for the same key costs one L2 read and at most one database load. The
 *     first caller puts an empty future into L1 and fills it itself, outside Caffeine's map lock; the others
 *     wait on that future. No Redis or database call runs inside {@code ConcurrentHashMap.compute}, where a
 *     virtual thread would pin its carrier and stall every miss or write of a key in the same bin. The waiters
 *     of a failed load get its exception instead of each retrying the load in turn; the next call loads again.
 *     A loaded value is written back to L2 after the future is completed, so the waiters are not held for the
 *     Redis write.</li>
 *     <li>Nothing else waits for a load in flight: {@link #get(Object)} reads L2 instead, and {@link #put},
 *     {@link #evict}, {@link #clear}, {@link #invalidateLocal} and {@link #clearLocal} replace or drop the
 *     pending entry at once. A value whose entry was dropped or replaced during its load still goes to the
 *     callers already waiting, but is neither kept in L1 nor written back to L2.</li>
 *     <li>Writes and evictions go to L2 first, then L1, then are broadcast so other instances drop their
 *     L1 copy.</li>
 *     <li>L2 or broadcast failures never fail the caller: they are reported to the {@link CacheErrorHandler}
 *     (logged and counted), a failed read is a miss, and L1 keeps working while Redis is down.</li>
 *     <li>After an L2 failure the shared {@link RemoteCacheCircuitBreaker} makes reads and write-backs skip
 *     L2 for a while, so a hung Redis costs one command timeout per open period instead of one or two per
 *     L1 miss. Evictions, clears and explicit puts always go to L2.</li>
 * </ul>
 * Null values are not cached; callers that need negative caching must cache an explicit empty value.
 */
public class TwoLevelCache extends AbstractValueAdaptingCache {

    private final String name;
    private final AsyncCache<String, Object> asyncLocalCache;
    /** The synchronous view of {@link #asyncLocalCache}: it never waits for a load in flight. */
    private final Cache<String, Object> localCache;
    private final RemoteCacheStore remoteStore;
    private final CacheInvalidationPublisher invalidationPublisher;
    private final CacheErrorHandler errorHandler;
    private final RemoteCacheCircuitBreaker circuitBreaker;

    private final LongAdder coalesced = new LongAdder();
    private final AtomicInteger waiters = new AtomicInteger();
    private final LongAdder remoteHits = new LongAdder();
    private final LongAdder remoteMisses = new LongAdder();
    private final LongAdder remoteErrors = new LongAdder();
    private final LongAdder remoteSkips = new LongAdder();
    private final LongAdder sourceLoads = new LongAdder();
    private final LongAdder sourceLoadFailures = new LongAdder();
    private final LongAdder remotePuts = new LongAdder();
    private final LongAdder remoteEvictions = new LongAdder();
    private final LongAdder remoteInvalidationsReceived = new LongAdder();


    public TwoLevelCache(
            String name,
            AsyncCache<String, Object> localCache,
            RemoteCacheStore remoteStore,
            CacheInvalidationPublisher invalidationPublisher,
            CacheErrorHandler errorHandler
    ) {
        this(name, localCache, remoteStore, invalidationPublisher, errorHandler, RemoteCacheCircuitBreaker.disabled());
    }


    public TwoLevelCache(
            String name,
            AsyncCache<String, Object> localCache,
            RemoteCacheStore remoteStore,
            CacheInvalidationPublisher invalidationPublisher,
            CacheErrorHandler errorHandler,
            RemoteCacheCircuitBreaker circuitBreaker
    ) {
        super(false);
        Assert.hasText(name, "Cache name must not be empty");
        this.name = name;
        this.asyncLocalCache = localCache;
        this.localCache = localCache.synchronous();
        this.remoteStore = remoteStore;
        this.invalidationPublisher = invalidationPublisher;
        this.errorHandler = errorHandler;
        this.circuitBreaker = circuitBreaker;
    }


    @Override
    public String getName() {
        return name;
    }


    @Override
    public Cache<String, Object> getNativeCache() {
        return localCache;
    }


    @Override
    protected Object lookup(Object key) {
        String cacheKey = cacheKey(key);
        Object value = localCache.getIfPresent(cacheKey);
        if (value != null) {
            return value;
        }
        value = getRemote(key, cacheKey);
        if (value != null) {
            localCache.put(cacheKey, value);
        }
        return value;
    }


    @Override
    @SuppressWarnings("unchecked")
    public <T> T get(Object key, Callable<T> valueLoader) {
        String cacheKey = cacheKey(key);
        CompletableFuture<Object> mine = new CompletableFuture<>();
        // Caffeine runs this mapping function inside ConcurrentHashMap.compute, so it only hands over the empty
        // future. The Redis read and the database load below run outside the map lock, on the calling thread rather
        // than Caffeine's executor, so they keep the request's transaction, replica routing and trace context.
        CompletableFuture<Object> future = asyncLocalCache.get(cacheKey, (ignored, executor) -> mine);
        if (future == mine) {
            Object loaded = null;
            try {
                Object value = getRemote(key, cacheKey);
                if (value == null) {
                    loaded = load(key, valueLoader);
                    value = loaded;
                }
                mine.complete(value);
            } catch (RuntimeException | Error ex) {
                mine.completeExceptionally(ex);
                throw ex;
            }
            // The write-back happens after the future is completed, so callers waiting for this key are not held
            // for it. It is skipped when the entry was evicted or replaced in the meantime (an eviction after a
            // commit, or one from another instance): writing the value back would then put data the writer just
            // deleted back into Redis.
            if (loaded != null && asyncLocalCache.asMap().get(cacheKey) == mine) {
                writeBack(key, cacheKey, loaded);
            }
        } else if (!future.isDone()) {
            // Caffeine calls both a finished L1 hit and joining a pending load a hit. Count only
            // callers that observe a pending entry. The loader can finish just before join().
            coalesced.increment();
            waiters.incrementAndGet();
            try {
                return (T) fromStoreValue(join(future));
            } finally {
                waiters.decrementAndGet();
            }
        }
        return (T) fromStoreValue(join(future));
    }


    @Override
    public void put(Object key, Object value) {
        Object storeValue = toStoreValue(value);
        String cacheKey = cacheKey(key);
        putRemote(key, cacheKey, storeValue);
        localCache.put(cacheKey, storeValue);
        publishEvict(key, cacheKey);
    }


    /**
     * Deletes the entry from L2, then from this instance's L1, then tells the other instances to drop
     * theirs. L2 goes first so a concurrent reader on this instance cannot refill L1 from the old L2 entry.
     */
    @Override
    public void evict(Object key) {
        String cacheKey = cacheKey(key);
        evictRemote(key, cacheKey);
        localCache.invalidate(cacheKey);
        publishEvict(key, cacheKey);
    }


    @Override
    public void clear() {
        long start = System.nanoTime();
        try {
            remoteStore.clear();
            circuitBreaker.onSuccess(System.nanoTime() - start);
        } catch (RuntimeException ex) {
            circuitBreaker.onError(ex, System.nanoTime() - start);
            errorHandler.handleCacheClearError(ex, this);
        }
        localCache.invalidateAll();
        start = System.nanoTime();
        try {
            invalidationPublisher.publishClear(name);
            circuitBreaker.onSuccess(System.nanoTime() - start);
        } catch (RuntimeException ex) {
            circuitBreaker.onError(ex, System.nanoTime() - start);
            errorHandler.handleCacheClearError(ex, this);
        }
    }


    /**
     * Applies an invalidation published by another instance: drops one L1 entry, or the whole L1 copy when
     * {@code cacheKey} is null (a remote clear). Redis is not touched; the publisher already updated it.
     */
    public void invalidateLocal(String cacheKey) {
        if (cacheKey == null) {
            localCache.invalidateAll();
        } else {
            localCache.invalidate(cacheKey);
        }
        // Counted after the drop, so whoever sees the count (the tests wait on it) also sees the entry gone.
        remoteInvalidationsReceived.increment();
    }


    /**
     * Drops this instance's whole L1 copy without touching Redis, e.g. after the invalidation channel
     * (re)subscribes, since messages may have been missed while it was down.
     */
    public void clearLocal() {
        localCache.invalidateAll();
    }


    /**
     * Whether this instance's L1 currently holds a value for the key; a load still in flight does not count.
     * Does not count as a cache access in the stats.
     */
    public boolean isCachedLocally(Object key) {
        return localCache.asMap().containsKey(cacheKey(key));
    }


    /**
     * The breaker shared by every cache on the same Redis.
     */
    public RemoteCacheCircuitBreaker getRemoteCircuitBreaker() {
        return circuitBreaker;
    }


    long coalescedCount() {
        return coalesced.sum();
    }


    int waitingCallers() {
        return waiters.get();
    }


    long remoteHitCount() {
        return remoteHits.sum();
    }


    long remoteMissCount() {
        return remoteMisses.sum();
    }


    long remoteErrorCount() {
        return remoteErrors.sum();
    }


    long remoteSkipCount() {
        return remoteSkips.sum();
    }


    long sourceLoadCount() {
        return sourceLoads.sum();
    }


    long sourceLoadFailureCount() {
        return sourceLoadFailures.sum();
    }


    long remotePutCount() {
        return remotePuts.sum();
    }


    long remoteEvictionCount() {
        return remoteEvictions.sum();
    }


    long remoteInvalidationsReceivedCount() {
        return remoteInvalidationsReceived.sum();
    }


    /**
     * Keys become part of the Redis key and of the invalidation message, so they must render the same way
     * on every instance. Strings and numbers do; arbitrary objects (including {@code SimpleKey}) are
     * rejected instead of silently producing keys such as {@code SimpleKey []}.
     */
    static String cacheKey(Object key) {
        Assert.notNull(key, "Cache key must not be null");
        if (key instanceof CharSequence || key instanceof Number || key instanceof Enum<?> || key instanceof UUID) {
            String rendered = key.toString();
            Assert.hasText(rendered, "Cache key must not be empty");
            return rendered;
        }
        throw new IllegalArgumentException(
                "Two-level cache keys must be strings, numbers, enums or UUIDs, got " + key.getClass().getName()
        );
    }


    /**
     * Waits for the load and rethrows the loading caller's own exception (a {@link ValueRetrievalException} from
     * the loader), not the {@link CompletionException} around it, as if this caller had loaded.
     */
    private static Object join(CompletableFuture<Object> future) {
        try {
            return future.join();
        } catch (CompletionException ex) {
            if (ex.getCause() instanceof RuntimeException cause) {
                throw cause;
            }
            if (ex.getCause() instanceof Error cause) {
                throw cause;
            }
            throw ex;
        }
    }


    private Object load(Object key, Callable<?> valueLoader) {
        Object loaded;
        try {
            loaded = valueLoader.call();
        } catch (Exception ex) {
            sourceLoadFailures.increment();
            throw new ValueRetrievalException(key, valueLoader, ex);
        }
        sourceLoads.increment();
        return loaded;
    }


    private Object getRemote(Object key, String cacheKey) {
        if (!circuitBreaker.allowRequest()) {
            remoteSkips.increment();
            return null;
        }
        long start = System.nanoTime();
        Object value;
        try {
            value = remoteStore.get(cacheKey);
        } catch (RuntimeException ex) {
            circuitBreaker.onError(ex, System.nanoTime() - start);
            remoteErrors.increment();
            errorHandler.handleCacheGetError(ex, this, key);
            return null;
        }
        circuitBreaker.onSuccess(System.nanoTime() - start);
        if (value == null) {
            remoteMisses.increment();
        } else {
            remoteHits.increment();
        }
        return value;
    }


    /**
     * Fills L2 with a value just loaded from the source. Unlike {@link #putRemote}, this is only an
     * optimization, so it is skipped while the circuit breaker is open.
     */
    private void writeBack(Object key, String cacheKey, Object value) {
        if (circuitBreaker.allowRequest()) {
            putRemote(key, cacheKey, value);
        }
    }


    private void putRemote(Object key, String cacheKey, Object value) {
        long start = System.nanoTime();
        try {
            remoteStore.put(cacheKey, value);
            circuitBreaker.onSuccess(System.nanoTime() - start);
            remotePuts.increment();
        } catch (RuntimeException ex) {
            circuitBreaker.onError(ex, System.nanoTime() - start);
            errorHandler.handleCachePutError(ex, this, key, value);
        }
    }


    private void evictRemote(Object key, String cacheKey) {
        long start = System.nanoTime();
        try {
            remoteStore.evict(cacheKey);
            circuitBreaker.onSuccess(System.nanoTime() - start);
            remoteEvictions.increment();
        } catch (RuntimeException ex) {
            circuitBreaker.onError(ex, System.nanoTime() - start);
            errorHandler.handleCacheEvictError(ex, this, key);
        }
    }


    private void publishEvict(Object key, String cacheKey) {
        long start = System.nanoTime();
        try {
            invalidationPublisher.publishEvict(name, cacheKey);
            circuitBreaker.onSuccess(System.nanoTime() - start);
        } catch (RuntimeException ex) {
            circuitBreaker.onError(ex, System.nanoTime() - start);
            errorHandler.handleCacheEvictError(ex, this, key);
        }
    }
}
