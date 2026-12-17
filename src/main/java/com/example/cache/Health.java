package com.example.cache;

import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.ExceptionMapper;
import jakarta.ws.rs.ext.Provider;

import java.io.UncheckedIOException;
import java.util.Map;

@Path("/readyz")
public class Health {
    private final CacheStore store;

    Health(CacheStore store) {
        this.store = store;
    }

    @GET
    public Response ready() {
        return store.isReady() ? Response.noContent().build() : Response.status(503).build();
    }

    @Provider
    public static class NotAnIntegerMapper implements ExceptionMapper<CacheStore.NotAnInteger> {
        @Override
        public Response toResponse(CacheStore.NotAnInteger e) {
            return Response.status(409).type(MediaType.APPLICATION_JSON).entity(Map.of("error", e.getMessage())).build();
        }
    }

    @Provider
    public static class UnavailableMapper implements ExceptionMapper<UncheckedIOException> {
        @Override
        public Response toResponse(UncheckedIOException e) {
            return Response.status(503).type(MediaType.APPLICATION_JSON).entity(Map.of("error", "CefasDB unavailable")).build();
        }
    }
}
