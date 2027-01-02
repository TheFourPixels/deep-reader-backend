package com.teamfourpixels.deepreaderbackend.port.out;

import com.teamfourpixels.deepreaderbackend.domain.model.CacheType;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

public interface CachePort {

    default Optional<String> get(String key) {
        return get(key, "explain");
    }

    default Optional<String> get(String key, String action) {
        return lookup(key, action).map(CachedValue::value);
    }

    Optional<CachedValue> lookup(String key, String action);

    void put(String key, String value, CacheType type, Duration ttl);

    void evict(String key);

    void evictIfValueMatches(String key, String value);

    record CachedValue(String value, Instant expiresAt) {}
}
