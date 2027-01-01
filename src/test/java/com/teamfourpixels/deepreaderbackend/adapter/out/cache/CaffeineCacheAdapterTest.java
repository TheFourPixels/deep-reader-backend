package com.teamfourpixels.deepreaderbackend.adapter.out.cache;

import com.github.benmanes.caffeine.cache.Ticker;
import com.teamfourpixels.deepreaderbackend.adapter.out.cache.PostgresCacheAdapter.Entry;
import com.teamfourpixels.deepreaderbackend.domain.model.CacheType;
import com.teamfourpixels.deepreaderbackend.infrastructure.metrics.DeepReaderMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class CaffeineCacheAdapterTest {
    private static final String KEY = "key";
    private final PostgresCacheAdapter l2 = mock(PostgresCacheAdapter.class);
    private final ManualTime time = new ManualTime();
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final CaffeineCacheAdapter cache = new CaffeineCacheAdapter(l2, new DeepReaderMetrics(registry),
            10, Duration.ofHours(1), time, time);

    @Test
    void promotesL2ForRemainingLifetimeAndDoesNotExtendItOnHit() {
        when(l2.getEntry(KEY)).thenReturn(Optional.of(entry("old", Duration.ofMinutes(10))), Optional.empty());
        assertThat(cache.get(KEY, "explain")).contains("old");
        time.advance(Duration.ofMinutes(9));
        assertThat(cache.get(KEY, "explain")).contains("old");
        verify(l2).getEntry(KEY);
        time.advance(Duration.ofMinutes(1));
        assertThat(cache.get(KEY, "explain")).isEmpty();
        verify(l2, times(2)).getEntry(KEY);
        assertThat(registry.get("ai.cache.requests.total").tags("action", "explain", "level", "L2", "result", "hit")
                .counter().count()).isEqualTo(1);
    }

    @Test
    void appliesOneHourCapEvenWhenL2LastsLonger() {
        when(l2.getEntry(KEY)).thenReturn(Optional.of(entry("stored", Duration.ofHours(2))));
        assertThat(cache.get(KEY)).contains("stored");
        time.advance(Duration.ofMinutes(59));
        assertThat(cache.get(KEY)).contains("stored");
        verify(l2).getEntry(KEY);
        time.advance(Duration.ofMinutes(1));
        assertThat(cache.get(KEY)).contains("stored");
        verify(l2, times(2)).getEntry(KEY);
    }

    @Test
    void neverReturnsEntryThatExpiredBetweenDatabaseReadAndPromotion() {
        when(l2.getEntry(KEY)).thenReturn(Optional.of(entry("expired", Duration.ZERO)));
        assertThat(cache.get(KEY)).isEmpty();
    }

    @Test
    void initialWriteAndUpdateUseThePersistedExpiration() {
        Duration initialTtl = Duration.ofMinutes(20);
        when(l2.putEntry(KEY, "first", CacheType.EXPLAIN, initialTtl)).thenReturn(entry("first", initialTtl));
        cache.put(KEY, "first", CacheType.EXPLAIN, initialTtl);
        assertThat(cache.get(KEY)).contains("first");
        time.advance(Duration.ofMinutes(10));
        Duration updatedTtl = Duration.ofMinutes(25);
        when(l2.putEntry(KEY, "second", CacheType.EXPLAIN, updatedTtl)).thenReturn(entry("second", updatedTtl));
        cache.put(KEY, "second", CacheType.EXPLAIN, updatedTtl);
        time.advance(Duration.ofMinutes(24));
        assertThat(cache.get(KEY)).contains("second");
        verify(l2, never()).getEntry(KEY);
        time.advance(Duration.ofMinutes(1));
        assertThat(cache.get(KEY)).isEmpty();
        verify(l2).getEntry(KEY);
    }

    @Test
    void doesNotPopulateL1WhenL2WriteFails() {
        Duration ttl = Duration.ofMinutes(5);
        when(l2.putEntry(KEY, "value", CacheType.EXPLAIN, ttl)).thenThrow(new IllegalStateException("L2 unavailable"));
        assertThatThrownBy(() -> cache.put(KEY, "value", CacheType.EXPLAIN, ttl)).isInstanceOf(IllegalStateException.class);
        assertThat(cache.get(KEY)).isEmpty();
    }

    @Test
    void invalidatesOnlyTheValueThatWasRead() {
        when(l2.getEntry(KEY)).thenReturn(Optional.of(entry("current", Duration.ofMinutes(5))), Optional.empty());
        assertThat(cache.get(KEY)).contains("current");
        cache.evictIfValueMatches(KEY, "stale");
        assertThat(cache.get(KEY)).contains("current");
        cache.evictIfValueMatches(KEY, "current");
        assertThat(cache.get(KEY)).isEmpty();
        verify(l2).evictIfValueMatches(KEY, "stale");
        verify(l2).evictIfValueMatches(KEY, "current");
    }

    private Entry entry(String value, Duration duration) {
        return new Entry(value, time.instant().plus(duration));
    }

    private static final class ManualTime extends Clock implements Ticker {
        private static final Instant START = Instant.parse("2026-12-29T00:00:00Z");
        private Duration elapsed = Duration.ZERO;

        void advance(Duration duration) {
            elapsed = elapsed.plus(duration);
        }

        @Override
        public ZoneId getZone() { return ZoneOffset.UTC; }

        @Override
        public Clock withZone(ZoneId zone) { return Clock.fixed(instant(), zone); }

        @Override
        public Instant instant() { return START.plus(elapsed); }

        @Override
        public long read() { return elapsed.toNanos(); }
    }
}
