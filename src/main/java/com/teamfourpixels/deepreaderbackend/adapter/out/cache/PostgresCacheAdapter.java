package com.teamfourpixels.deepreaderbackend.adapter.out.cache;

import com.teamfourpixels.deepreaderbackend.domain.model.CacheType;
import com.teamfourpixels.deepreaderbackend.port.out.CachePort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;

@Component
public class PostgresCacheAdapter implements CachePort {

    private static final Logger log = LoggerFactory.getLogger(PostgresCacheAdapter.class);

    private final JdbcTemplate jdbc;

    public PostgresCacheAdapter(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Optional<CachedValue> lookup(String key, String action) {
        return getEntry(key).map(Entry::toCachedValue);
    }

    Optional<Entry> getEntry(String key) {
        String sql = "SELECT response_data, expires_at FROM ai_cache_entries WHERE hash_key = ? AND expires_at > NOW()";
        List<Entry> results = jdbc.query(sql, (rs, row) -> new Entry(rs.getString("response_data"),
                rs.getObject("expires_at", OffsetDateTime.class).toInstant()), key);
        return results.stream().findFirst();
    }

    @Override
    public void put(String key, String value, CacheType type, Duration ttl) {
        putEntry(key, value, type, ttl);
    }

    Entry putEntry(String key, String value, CacheType type, Duration ttl) {
        OffsetDateTime expiresAt = OffsetDateTime.now().plus(ttl).truncatedTo(ChronoUnit.MICROS);
        if (update(key, value, type, expiresAt) == 0) {
            try {
                jdbc.update("""
                        INSERT INTO ai_cache_entries (hash_key, cache_type, response_data, expires_at, created_at)
                        VALUES (?, ?, ?, ?, now())
                        """, key, type.name(), value, expiresAt);
            } catch (DuplicateKeyException ex) {
                if (update(key, value, type, expiresAt) == 0) throw ex;
            }
        }
        log.atDebug().log("L2 Cache PUT: type={}, expires={}", type, expiresAt);
        return new Entry(value, expiresAt.toInstant());
    }

    private int update(String key, String value, CacheType type, OffsetDateTime expiresAt) {
        return jdbc.update("""
                UPDATE ai_cache_entries
                SET response_data = ?, expires_at = ?, cache_type = ?, created_at = now()
                WHERE hash_key = ?
                """, value, expiresAt, type.name(), key);
    }

    @Override
    public void evict(String key) {
        jdbc.update("DELETE FROM ai_cache_entries WHERE hash_key = ?", key);
    }

    @Override
    public void evictIfValueMatches(String key, String value) {
        jdbc.update("DELETE FROM ai_cache_entries WHERE hash_key = ? AND response_data = ?", key, value);
    }

    @Scheduled(cron = "0 0 * * * *")
    public void cleanupExpired() {
        int deleted = jdbc.update("DELETE FROM ai_cache_entries WHERE expires_at < NOW()");
        if (deleted > 0) {
            log.atInfo().log("L2 Cache cleanup: удалено {} просроченных записей", deleted);
        }
    }

    public void cleanupExpiredEntries() {
        cleanupExpired();
    }

    record Entry(String value, Instant expiresAt) {
        CachedValue toCachedValue() {
            return new CachedValue(value, expiresAt);
        }
    }
}
