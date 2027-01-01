package com.teamfourpixels.deepreaderbackend.adapter.out.cache;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Expiry;
import com.github.benmanes.caffeine.cache.Ticker;
import com.teamfourpixels.deepreaderbackend.adapter.out.cache.PostgresCacheAdapter.Entry;
import com.teamfourpixels.deepreaderbackend.domain.model.CacheType;
import com.teamfourpixels.deepreaderbackend.infrastructure.metrics.DeepReaderMetrics;
import com.teamfourpixels.deepreaderbackend.port.out.CachePort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.util.Optional;

@Primary
@Component
public class CaffeineCacheAdapter implements CachePort {

    private static final Logger log = LoggerFactory.getLogger(CaffeineCacheAdapter.class);

    private final PostgresCacheAdapter l2;
    private final DeepReaderMetrics metrics;
    private final Clock clock;
    private final Duration localTtl;
    private final Cache<String, Entry> l1;

    @Autowired
    public CaffeineCacheAdapter(PostgresCacheAdapter l2,
                                DeepReaderMetrics metrics,
                                @Value("${app.cache.l1-max-size:10000}") int maxSize,
                                @Value("${app.cache.l1-ttl-hours:1}") int ttlHours) {
        this(l2, metrics, maxSize, Duration.ofHours(ttlHours), Clock.systemUTC(), Ticker.systemTicker());
    }

    CaffeineCacheAdapter(PostgresCacheAdapter l2, DeepReaderMetrics metrics, int maxSize,
                         Duration localTtl, Clock clock, Ticker ticker) {
        if (localTtl.isNegative()) throw new IllegalArgumentException("L1 cache lifetime must not be negative");
        this.l2 = l2;
        this.metrics = metrics;
        this.clock = clock;
        this.localTtl = localTtl;
        this.l1 = Caffeine.newBuilder()
                .maximumSize(maxSize)
                .ticker(ticker)
                .expireAfter(new Expiry<String, Entry>() {
                    @Override
                    public long expireAfterCreate(String key, Entry value, long currentTime) {
                        return remainingNanos(value);
                    }

                    @Override
                    public long expireAfterUpdate(String key, Entry value, long currentTime, long currentDuration) {
                        return remainingNanos(value);
                    }

                    @Override
                    public long expireAfterRead(String key, Entry value, long currentTime, long currentDuration) {
                        return currentDuration;
                    }
                })
                .build();
        log.atInfo().log("L1 Caffeine cache инициализирован: maxSize={}, ttl={}", maxSize, localTtl);
    }

    @Override
    public Optional<CachedValue> lookup(String key, String action) {
        Entry l1Hit = l1.getIfPresent(key);
        if (l1Hit != null && isCurrent(l1Hit)) {
            metrics.recordCacheRequest(action, "L1", "hit");
            log.atDebug().log("L1 Cache HIT: action={}", action);
            return Optional.of(l1Hit.toCachedValue());
        }
        if (l1Hit != null) l1.asMap().remove(key, l1Hit);
        metrics.recordCacheRequest(action, "L1", "miss");

        Entry stored = l2.getEntry(key).orElse(null);
        if (stored != null && isCurrent(stored)) {
            l1.put(key, stored);
            if (isCurrent(stored)) {
                metrics.recordCacheRequest(action, "L2", "hit");
                log.atDebug().log("L2 Cache HIT (promo to L1): action={}", action);
                return Optional.of(stored.toCachedValue());
            }
        }
        metrics.recordCacheRequest(action, "L2", "miss");
        return Optional.empty();
    }

    @Override
    public void put(String key, String value, CacheType type, Duration ttl) {
        Entry entry = l2.putEntry(key, value, type, ttl);
        l1.put(key, entry);
    }

    @Override
    public void evict(String key) {
        l2.evict(key);
        l1.invalidate(key);
    }

    @Override
    public void evictIfValueMatches(String key, String value) {
        l2.evictIfValueMatches(key, value);
        Entry entry = l1.getIfPresent(key);
        if (entry != null && entry.value().equals(value)) l1.asMap().remove(key, entry);
    }

    private boolean isCurrent(Entry entry) {
        return entry.expiresAt().isAfter(clock.instant());
    }

    private long remainingNanos(Entry entry) {
        Duration remaining = Duration.between(clock.instant(), entry.expiresAt());
        if (remaining.isNegative()) return 0;
        return (remaining.compareTo(localTtl) < 0 ? remaining : localTtl).toNanos();
    }
}
