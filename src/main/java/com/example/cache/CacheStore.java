package com.example.cache;

import com.fasterxml.jackson.databind.JsonNode;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.net.URI;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Redis-like key/value operations on a CefasDB table.
 * <ul>
 *   <li>Expiration is checked on every read (lazy, like Redis) and expired rows are physically removed by the
 *   CefasDB TTL reaper through the {@code expiresAt} attribute.</li>
 *   <li>Every write stores a fresh random {@code rev}; read-modify-write commands (INCR, EXPIRE) are
 *   compare-and-set loops on it, so concurrent updates from any number of app instances never get lost.</li>
 * </ul>
 */
@ApplicationScoped
public class CacheStore {
    public record Entry(String key, String value, long expiresAtMs, String rev) {
        boolean expired(long now) {
            return expiresAtMs > 0 && expiresAtMs <= now;
        }

        /** Remaining TTL in ms, or -1 when the key has no expiration (Redis PTTL semantics). */
        public long ttlMs(long now) {
            return expiresAtMs == 0 ? -1 : Math.max(0, expiresAtMs - now);
        }
    }

    public enum Mode {ALWAYS, NX, XX}

    public static class NotAnInteger extends RuntimeException {
        NotAnInteger(String key) {
            super("value of '" + key + "' is not an integer");
        }
    }

    private static final Logger LOG = Logger.getLogger(CacheStore.class);
    static final String TABLE = "cache";
    private static final int MAX_CAS_ATTEMPTS = 100;
    private static final String LIVE = "(expiresAtMs = :zero OR expiresAtMs > :now)";

    private final CefasClient cefas;
    private final String consistency;
    private final CountDownLatch ready = new CountDownLatch(1);

    CacheStore(CefasClient cefas, @ConfigProperty(name = "cache.read-consistency", defaultValue = "strong") String consistency) {
        if (!consistency.equals("strong") && !consistency.equals("eventual")) {
            throw new IllegalArgumentException("cache.read-consistency must be strong or eventual, got " + consistency);
        }
        this.cefas = cefas;
        this.consistency = consistency;
    }

    void onStart(@Observes StartupEvent event) {
        Thread.ofPlatform().name("cache-table-init").daemon().start(this::initTable);
    }

    public boolean isReady() {
        return ready.getCount() == 0;
    }

    /** GET. Expired entries are treated as missing and removed in the background. */
    public Optional<Entry> get(String key) {
        Optional<Entry> entry = read(key, consistency);
        if (entry.isPresent() && entry.get().expired(System.currentTimeMillis())) {
            evict(entry.get());
            return Optional.empty();
        }
        return entry;
    }

    /** SET key value [PX ttl] [NX|XX]. Returns false when the NX/XX condition was not met. */
    public boolean set(String key, String value, Duration ttl, Mode mode) {
        long now = System.currentTimeMillis();
        Entry entry = new Entry(key, value, expiresAt(ttl, now), newRev());
        return switch (mode) {
            case ALWAYS -> put(entry, null, Map.of());
            case NX -> put(entry, "attribute_not_exists(cacheKey) OR NOT " + LIVE, live(now));
            case XX -> put(entry, "attribute_exists(cacheKey) AND " + LIVE, live(now));
        };
    }

    /** DEL. Returns true if a live key was removed. */
    public boolean delete(String key) {
        CefasClient.Response r = cefas.post("/v1/DeleteItem", Map.of(
                "table", TABLE, "key", key(key),
                "condition", "attribute_exists(cacheKey) AND " + LIVE,
                "binds", live(System.currentTimeMillis())));
        return switch (r.status()) {
            case 200, 204 -> true;
            case 412 -> false;
            default -> throw new IllegalStateException("DeleteItem failed: " + r.status() + " " + r.body());
        };
    }

    /** INCRBY. Missing or expired keys start at 0; the TTL of an existing key is kept. */
    public long incrBy(String key, long delta) {
        for (int attempt = 0; attempt < MAX_CAS_ATTEMPTS; attempt++) {
            long now = System.currentTimeMillis();
            Optional<Entry> current = read(key, "strong");
            Entry next;
            boolean committed;
            if (current.isEmpty() || current.get().expired(now)) {
                next = new Entry(key, Long.toString(delta), 0, newRev());
                committed = current.isEmpty()
                        ? putResolving(next, "attribute_not_exists(cacheKey)", Map.of())
                        : putResolving(next, "rev = :rev", Map.of("rev", s(current.get().rev())));
            } else {
                long value;
                try {
                    value = Long.parseLong(current.get().value());
                } catch (NumberFormatException e) {
                    throw new NotAnInteger(key);
                }
                next = new Entry(key, Long.toString(Math.addExact(value, delta)), current.get().expiresAtMs(), newRev());
                committed = putResolving(next, "rev = :rev", Map.of("rev", s(current.get().rev())));
            }
            if (committed) {
                return Long.parseLong(next.value());
            }
            backoff(attempt);
        }
        throw new IllegalStateException("INCR on '" + key + "' gave up after " + MAX_CAS_ATTEMPTS + " conflicts");
    }

    /** EXPIRE / PERSIST (ttl = null). Returns false when the key does not exist. */
    public boolean expire(String key, Duration ttl) {
        for (int attempt = 0; attempt < MAX_CAS_ATTEMPTS; attempt++) {
            long now = System.currentTimeMillis();
            Optional<Entry> current = read(key, "strong");
            if (current.isEmpty() || current.get().expired(now)) {
                return false;
            }
            Entry next = new Entry(key, current.get().value(), expiresAt(ttl, now), newRev());
            if (putResolving(next, "rev = :rev", Map.of("rev", s(current.get().rev())))) {
                return true;
            }
            backoff(attempt);
        }
        throw new IllegalStateException("EXPIRE on '" + key + "' gave up after " + MAX_CAS_ATTEMPTS + " conflicts");
    }

    /** Raw row, including expired ones: INCR/EXPIRE need an expired row's rev to overwrite it. */
    private Optional<Entry> read(String key, String readConsistency) {
        CefasClient.Response r = cefas.post("/v1/GetItem", Map.of("table", TABLE, "key", key(key), "consistency", readConsistency));
        if (r.status() != 200) {
            throw new IllegalStateException("GetItem failed: " + r.status() + " " + r.body());
        }
        return r.body().path("found").asBoolean() ? Optional.of(fromItem(r.body().path("item"))) : Optional.empty();
    }

    private void evict(Entry expired) {
        Thread.ofVirtual().start(() -> {
            try {
                cefas.post("/v1/DeleteItem", Map.of("table", TABLE, "key", key(expired.key()),
                        "condition", "rev = :rev", "binds", Map.of("rev", s(expired.rev()))));
            } catch (RuntimeException e) {
                LOG.debugf("lazy eviction of %s failed: %s", expired.key(), e.getMessage());
            }
        });
    }

    /** Conditional put that treats "412 but the row already holds my rev" as success (retried writes). */
    private boolean putResolving(Entry entry, String condition, Map<String, Object> binds) {
        try {
            if (put(entry, condition, binds)) {
                return true;
            }
        } catch (RuntimeException e) {
            LOG.debugf("ambiguous write for %s: %s", entry.key(), e.getMessage());
        }
        return read(entry.key(), "strong").map(current -> entry.rev().equals(current.rev())).orElse(false);
    }

    private boolean put(Entry entry, String condition, Map<String, Object> binds) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("cacheKey", s(entry.key()));
        item.put("value", s(entry.value()));
        item.put("rev", s(entry.rev()));
        item.put("expiresAtMs", n(entry.expiresAtMs()));
        if (entry.expiresAtMs() > 0) {
            // TTL attribute read by the CefasDB reaper (epoch seconds, rounded up).
            item.put("expiresAt", n((entry.expiresAtMs() + 999) / 1000));
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("table", TABLE);
        body.put("item", item);
        if (condition != null) {
            body.put("condition", condition);
            if (!binds.isEmpty()) {
                body.put("binds", binds);
            }
        }
        CefasClient.Response r = cefas.post("/v1/PutItem", body);
        return switch (r.status()) {
            case 200 -> true;
            case 412 -> false;
            default -> throw new IllegalStateException("PutItem failed: " + r.status() + " " + r.body());
        };
    }

    private void initTable() {
        Map<String, Object> table = Map.of(
                "name", TABLE,
                "keySchema", Map.of("pk", "cacheKey"),
                "ttlAttribute", "expiresAt");
        while (true) {
            try {
                int status = cefas.post("/v1/tables", table).status();
                if ((status == 201 || status == 409) && visibleOnAllNodes()) {
                    ready.countDown();
                    LOG.infof("table %s is ready on %d nodes (reads: %s)", TABLE, cefas.nodes().size(), consistency);
                    return;
                }
            } catch (RuntimeException e) {
                LOG.debugf("waiting for CefasDB: %s", e.getMessage());
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    // The table catalog replicates asynchronously, so wait until every node knows the table.
    private boolean visibleOnAllNodes() {
        for (URI node : cefas.nodes()) {
            try {
                boolean found = false;
                for (JsonNode t : cefas.get(node, "/v1/tables").body()) {
                    found |= TABLE.equals(t.path("name").asText());
                }
                if (!found) {
                    return false;
                }
            } catch (Exception e) {
                return false;
            }
        }
        return true;
    }

    private static Entry fromItem(JsonNode item) {
        JsonNode exp = item.path("expiresAtMs").path("N");
        return new Entry(item.path("cacheKey").path("S").asText(), item.path("value").path("S").asText(),
                exp.isMissingNode() ? 0 : Long.parseLong(exp.asText()), item.path("rev").path("S").asText());
    }

    private static long expiresAt(Duration ttl, long now) {
        return ttl == null || ttl.isZero() ? 0 : now + ttl.toMillis();
    }

    private static Map<String, Object> live(long now) {
        return Map.of("zero", n(0), "now", n(now));
    }

    private static Map<String, Object> key(String key) {
        return Map.of("cacheKey", s(key));
    }

    private static String newRev() {
        return UUID.randomUUID().toString();
    }

    private static Map<String, String> s(String value) {
        return Map.of("S", value);
    }

    private static Map<String, String> n(long value) {
        return Map.of("N", Long.toString(value));
    }

    private static void backoff(int attempt) {
        try {
            Thread.sleep(ThreadLocalRandom.current().nextInt(1, 5 + Math.min(attempt, 20) * 2));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
