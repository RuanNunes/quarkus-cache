# CefasDB + Quarkus: Redis-style distributed cache on a 3-node cluster

A Redis-like cache service built on [CefasDB](https://github.com/CefasDB/cefasdb-core) running as a 3-node cluster: every shard is replicated to all three nodes (RF=3), so the cache survives losing one node. A Quarkus app exposes the usual Redis commands over HTTP and includes a cache-aside example.

| Redis | This service | Notes |
| --- | --- | --- |
| `SET k v [EX s \| PX ms]` | `PUT /cache/{k}?ttl=s` or `?px=ms` | value is the raw request body |
| `SET k v NX` / `XX` | `PUT /cache/{k}?mode=nx` / `mode=xx` | `409` if NX finds a live key, `404` if XX finds none |
| `GET k` | `GET /cache/{k}` | `404` on miss; header `X-Cache-TTL-Ms` |
| `DEL k` | `DELETE /cache/{k}` | `204` deleted, `404` missing |
| `PTTL k` / `TTL k` | `GET /cache/{k}/ttl` | `-2` missing, `-1` no expiration |
| `EXPIRE` / `PEXPIRE` | `POST /cache/{k}/expire?ttl=s` or `?px=ms` | |
| `PERSIST k` | `POST /cache/{k}/persist` | |
| `INCR` / `INCRBY k n` | `POST /cache/{k}/incr?by=n` | atomic across every app instance; `409` if the value is not an integer |
| `MGET k1 k2 ...` | `POST /cache/mget` with `["k1","k2"]` | missing keys map to `null` (max 100 keys) |

Keys match `[A-Za-z0-9._:-]{1,200}`, for example `user:42:session`. Values are UTF-8 strings of at most 256 KiB.

## Run with Docker Compose

With Docker and Compose running, from this project directory:

```sh
docker compose up -d --build --wait
curl -fsS http://127.0.0.1:8088/readyz
```

This starts `cefas-1`, `cefas-2` and `cefas-3` (CefasDB v0.9.4, 4 shards, RF=3, [cefasdb/cefasdb.yml](cefasdb/cefasdb.yml)) and `app` on `127.0.0.1:8088`. Set `APP_PORT` to change the host port. The database is only reachable on the Compose network.

```sh
curl -i -X PUT --data-binary 'hello' 'http://127.0.0.1:8088/cache/greeting?ttl=60'
curl -i http://127.0.0.1:8088/cache/greeting
curl -s http://127.0.0.1:8088/cache/greeting/ttl
curl -s -X POST 'http://127.0.0.1:8088/cache/page:views/incr?by=1'
curl -s -X POST -H 'Content-Type: application/json' -d '["greeting","page:views","nope"]' http://127.0.0.1:8088/cache/mget

# distributed lock: only one caller gets 204, others get 409 until the TTL ends or the key is deleted
curl -i -X PUT --data-binary 'worker-a' 'http://127.0.0.1:8088/cache/lock:report?mode=nx&ttl=30'
```

Stop with `docker compose down`. Add `-v` to delete the three data volumes.

### Cache-aside example

`GET /products/{id}` reads through the cache. The source of truth is an in-memory catalog (ids `1`–`100`) with 200 ms of simulated latency. The first read is a `MISS` that loads the source and caches it for 30 s; later reads are `HIT`s. `PUT /products/{id}` updates the source and deletes the cached entry, so the next read sees the new data.

```sh
curl -si http://127.0.0.1:8088/products/7 | grep -i x-cache   # X-Cache: MISS  (~217 ms)
curl -si http://127.0.0.1:8088/products/7 | grep -i x-cache   # X-Cache: HIT   (~8 ms)
curl -s -X PUT -H 'Content-Type: application/json' -d '{"name":"Lamp","priceCents":4990}' http://127.0.0.1:8088/products/7
```

## Configuration

Properties live in [application.properties](src/main/resources/application.properties) and can be overridden with environment variables (`CACHE_READ_CONSISTENCY`, `CACHE_DEFAULT_TTL`, ...). Compose passes the first two through.

| Property | Default | Meaning |
| --- | --- | --- |
| `cache.read-consistency` | `strong` | `strong`: reads go to the shard leader (read-your-writes, like reading a Redis primary). `eventual`: any replica answers, which is faster but may return stale data for a moment |
| `cache.default-ttl` | `0s` | TTL used by `SET` without `ttl`/`px` (`0s` = never expires) |
| `cache.max-value-bytes` | `262144` | Largest accepted value |
| `cache.products-ttl` | `30s` | TTL of the cache-aside example |
| `products.source-latency` | `200ms` | Simulated latency of the product source |
| `cefas.urls` | the 3 nodes | Comma-separated CefasDB nodes |

`eventual` is a real trade-off: with it, the verification script saw a key that was just deleted still served as a `HIT` and a key that was just written not seen yet. Keep `strong` unless stale reads are acceptable.

## How it works

Table `cache` (pk `cacheKey`) with attributes `value`, `rev` (a random token rewritten on every write), `expiresAtMs`, and `expiresAt` (epoch seconds, the table's `ttlAttribute`).

- **Expiration works like Redis: lazy plus active.** Every read compares `expiresAtMs` with the clock and treats expired rows as missing, so expiry is precise to the millisecond. In the background, the CefasDB TTL reaper (`storage.ttlReaperEnabled: true`, every 5 s) physically deletes expired rows.
- **NX / XX** are single conditional writes, for example `attribute_not_exists(cacheKey) OR NOT (expiresAtMs = :zero OR expiresAtMs > :now)`. The condition is evaluated on the shard leader under a per-key lock, so exactly one concurrent `SET NX` wins. That makes it usable as a lock with a TTL.
- **INCR / EXPIRE / PERSIST** are compare-and-set loops: read with strong consistency, then write with `rev = :rev`. Concurrent increments from any number of app instances are never lost. If a write's outcome is ambiguous (timeout or retry), the app re-reads the row and counts the write as done only if `rev` is the one it wrote, so an increment is never applied twice.
- **Cluster access.** The client spreads requests over the three nodes and follows the `307` a follower returns for writes to the shard leader. It fails over on connection errors or `503`.

## Tested scenarios

`scripts/verify.sh` runs 31 end-to-end checks against the running stack: SET, GET and DEL; NX and XX; 20 concurrent `SET NX` with exactly one winner; TTL, expiry, EXPIRE and PERSIST; 200 concurrent `INCR` adding up to exactly 200; INCR on a non-integer; MGET; cache-aside MISS, HIT and invalidation; and physical deletion by the reaper, checked directly in CefasDB. It needs bash, curl and Docker Compose.

```sh
bash scripts/verify.sh
```

| Scenario | Result |
| --- | --- |
| `scripts/verify.sh` with all nodes up | 31/31 OK |
| `scripts/verify.sh` with `cefas-2` stopped | 31/31 OK |
| Stack restarted (data in volumes) | 31/31 OK |
| `CACHE_READ_CONSISTENCY=wrong` | Startup fails with a config error |
| k6, 5 VUs for 30 s | 4,039 requests, 100% checks, p95 12 ms |

### Load test

```sh
docker compose --profile loadtest run --rm k6
LOAD_VUS=20 LOAD_DURATION=1m docker compose --profile loadtest run --rm k6
```

Each iteration runs SET with TTL, GET, SET NX (expects `409`), INCR on a shared counter, a cache-aside product read, DEL, and a GET that expects `404`. The run fails if any check fails, more than 1% of requests fail, or p95 exceeds `LOAD_P95_MS` (default 500 ms).

## Limits compared with Redis

This is a demo of CefasDB as a replicated cache, not a drop-in Redis replacement:

- values are strings only (no lists, hashes, sets or sorted sets) and there is no pub/sub or Lua;
- latency is that of a replicated, durable write (milliseconds), not Redis's in-memory microseconds; the gain is that the data survives node and process loss;
- no eviction policy such as LRU: keys live until their TTL or a `DEL`, so set TTLs on cached data;
- the HTTP API has no authentication and binds to `127.0.0.1` only.
