package com.example.cache;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Cache-aside demo. The "source of truth" is a slow in-memory catalog (simulating a database call);
 * reads go through the CefasDB cache and writes invalidate the cached entry.
 */
@Path("/products")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
public class ProductsResource {
    public record Product(String id, String name, long priceCents) {
    }

    public record ProductUpdate(String name, Long priceCents) {
    }

    private final Map<String, Product> source = new ConcurrentHashMap<>();
    private final CacheStore cache;
    private final ObjectMapper json;
    private final Duration ttl;
    private final Duration latency;

    ProductsResource(CacheStore cache, ObjectMapper json,
                     @ConfigProperty(name = "cache.products-ttl", defaultValue = "30s") Duration ttl,
                     @ConfigProperty(name = "products.source-latency", defaultValue = "200ms") Duration latency) {
        this.cache = cache;
        this.json = json;
        this.ttl = ttl;
        this.latency = latency;
        for (int i = 1; i <= 100; i++) {
            String id = Integer.toString(i);
            source.put(id, new Product(id, "Product " + i, 1000L + i));
        }
    }

    @GET
    @Path("{id}")
    public Response get(@PathParam("id") String id) throws Exception {
        CacheResource.checkKey(id);
        String key = "product:" + id;
        Optional<CacheStore.Entry> cached = cache.get(key);
        if (cached.isPresent()) {
            return Response.ok(cached.get().value()).header("X-Cache", "HIT").build();
        }
        Product product = load(id).orElseThrow(NotFoundException::new);
        String body = json.writeValueAsString(product);
        cache.set(key, body, ttl, CacheStore.Mode.ALWAYS);
        return Response.ok(body).header("X-Cache", "MISS").build();
    }

    @PUT
    @Path("{id}")
    public Product update(@PathParam("id") String id, ProductUpdate update) {
        CacheResource.checkKey(id);
        if (update == null || update.name() == null || update.name().isBlank() || update.priceCents() == null || update.priceCents() < 0) {
            throw new BadRequestException("name and a non-negative priceCents are required");
        }
        Product product = new Product(id, update.name(), update.priceCents());
        source.put(id, product);
        cache.delete("product:" + id);
        return product;
    }

    private Optional<Product> load(String id) {
        try {
            Thread.sleep(latency);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return Optional.ofNullable(source.get(id));
    }
}
