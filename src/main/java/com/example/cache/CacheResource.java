package com.example.cache;

import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.regex.Pattern;

/** Redis-style commands over HTTP. Values are opaque UTF-8 strings. */
@Path("/cache")
public class CacheResource {
    static final Pattern KEY = Pattern.compile("[A-Za-z0-9._:\\-]{1,200}");
    private static final int MAX_MGET = 100;

    private final CacheStore store;
    private final Duration defaultTtl;
    private final int maxValueBytes;

    CacheResource(CacheStore store,
                  @ConfigProperty(name = "cache.default-ttl", defaultValue = "0s") Duration defaultTtl,
                  @ConfigProperty(name = "cache.max-value-bytes", defaultValue = "262144") int maxValueBytes) {
        this.store = store;
        this.defaultTtl = defaultTtl;
        this.maxValueBytes = maxValueBytes;
    }

    /** SET key value [EX ttl | PX px] [NX | XX] */
    @PUT
    @Path("{key}")
    @Consumes(MediaType.WILDCARD)
    public Response set(@PathParam("key") String key, String value, @QueryParam("ttl") Long ttlSeconds,
                        @QueryParam("px") Long ttlMs, @QueryParam("mode") String mode) {
        checkKey(key);
        if (value == null || value.getBytes(StandardCharsets.UTF_8).length > maxValueBytes) {
            throw new BadRequestException("value is required and must be at most " + maxValueBytes + " bytes");
        }
        Duration ttl = ttl(ttlSeconds, ttlMs, defaultTtl);
        CacheStore.Mode m = mode == null ? CacheStore.Mode.ALWAYS : switch (mode.toLowerCase(Locale.ROOT)) {
            case "nx" -> CacheStore.Mode.NX;
            case "xx" -> CacheStore.Mode.XX;
            default -> throw new BadRequestException("mode must be nx or xx");
        };
        if (store.set(key, value, ttl, m)) {
            return Response.noContent().build();
        }
        // NX: the key already exists. XX: the key does not exist.
        return Response.status(m == CacheStore.Mode.NX ? 409 : 404)
                .type(MediaType.APPLICATION_JSON).entity(Map.of("set", false)).build();
    }

    /** GET key */
    @GET
    @Path("{key}")
    @Produces(MediaType.TEXT_PLAIN)
    public Response get(@PathParam("key") String key) {
        checkKey(key);
        CacheStore.Entry entry = store.get(key).orElseThrow(NotFoundException::new);
        return Response.ok(entry.value()).header("X-Cache-TTL-Ms", entry.ttlMs(System.currentTimeMillis())).build();
    }

    /** DEL key */
    @DELETE
    @Path("{key}")
    public Response delete(@PathParam("key") String key) {
        checkKey(key);
        return Response.status(store.delete(key) ? 204 : 404).build();
    }

    /** PTTL key: -2 when the key does not exist, -1 when it has no expiration. */
    @GET
    @Path("{key}/ttl")
    @Produces(MediaType.APPLICATION_JSON)
    public Map<String, Long> ttl(@PathParam("key") String key) {
        checkKey(key);
        long ttlMs = store.get(key).map(e -> e.ttlMs(System.currentTimeMillis())).orElse(-2L);
        return Map.of("ttlMs", ttlMs, "ttlSeconds", ttlMs < 0 ? ttlMs : (ttlMs + 999) / 1000);
    }

    /** EXPIRE key seconds | PEXPIRE key ms */
    @POST
    @Path("{key}/expire")
    public Response expire(@PathParam("key") String key, @QueryParam("ttl") Long ttlSeconds, @QueryParam("px") Long ttlMs) {
        checkKey(key);
        Duration ttl = ttl(ttlSeconds, ttlMs, Duration.ZERO);
        if (ttl.isZero()) {
            throw new BadRequestException("ttl or px is required");
        }
        return Response.status(store.expire(key, ttl) ? 204 : 404).build();
    }

    /** PERSIST key */
    @POST
    @Path("{key}/persist")
    public Response persist(@PathParam("key") String key) {
        checkKey(key);
        return Response.status(store.expire(key, null) ? 204 : 404).build();
    }

    /** INCRBY key delta (atomic across every app instance). */
    @POST
    @Path("{key}/incr")
    @Produces(MediaType.APPLICATION_JSON)
    public Map<String, Long> incr(@PathParam("key") String key, @QueryParam("by") Long by) {
        checkKey(key);
        return Map.of("value", store.incrBy(key, by == null ? 1 : by));
    }

    /** MGET key [key ...]: missing keys map to null. */
    @POST
    @Path("mget")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public Map<String, String> mget(List<String> keys) throws Exception {
        if (keys == null || keys.isEmpty() || keys.size() > MAX_MGET) {
            throw new BadRequestException("send 1 to " + MAX_MGET + " keys");
        }
        keys.forEach(CacheResource::checkKey);
        Map<String, String> out = new LinkedHashMap<>();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<String>> values = new ArrayList<>();
            for (String key : keys) {
                values.add(pool.submit(() -> store.get(key).map(CacheStore.Entry::value).orElse(null)));
            }
            for (int i = 0; i < keys.size(); i++) {
                out.put(keys.get(i), values.get(i).get());
            }
        }
        return out;
    }

    static void checkKey(String key) {
        if (key == null || !KEY.matcher(key).matches()) {
            throw new BadRequestException("key must match " + KEY.pattern());
        }
    }

    private static Duration ttl(Long seconds, Long millis, Duration fallback) {
        if (seconds != null && millis != null) {
            throw new BadRequestException("use ttl or px, not both");
        }
        Long value = seconds != null ? seconds : millis;
        if (value == null) {
            return fallback;
        }
        if (value <= 0) {
            throw new BadRequestException("ttl must be positive");
        }
        return seconds != null ? Duration.ofSeconds(seconds) : Duration.ofMillis(millis);
    }
}
