#!/usr/bin/env bash
# End-to-end checks of the Redis-like semantics against the running Compose stack.
# Usage: scripts/verify.sh   (requires bash, curl and Docker Compose)
set -euo pipefail
cd "$(dirname "$0")/.."

BASE_URL=${BASE_URL:-http://127.0.0.1:${APP_PORT:-8088}}
P="verify-$(date +%s)-$RANDOM"
failures=0

check() { # name expected actual
  if [ "$2" == "$3" ]; then echo "ok   $1"; else echo "FAIL $1: expected '$2', got '$3'"; failures=$((failures + 1)); fi
}
code() { curl -s -o /dev/null -w '%{http_code}' "$@"; }
body() { curl -fsS "$@"; }
db_get() { # raw GetItem straight on a CefasDB node, bypassing the app
  docker compose exec -T cefas-1 wget -qO- --header 'content-type: application/json' \
    --post-data "{\"table\":\"cache\",\"key\":{\"cacheKey\":{\"S\":\"$1\"}},\"consistency\":\"strong\"}" \
    http://127.0.0.1:8080/v1/GetItem </dev/null
}

echo "== SET / GET / DEL"
check "SET" 204 "$(code -X PUT --data-binary 'hello cefas' "$BASE_URL/cache/$P:greeting")"
check "GET" "hello cefas" "$(body "$BASE_URL/cache/$P:greeting")"
check "TTL without expiration" -1 "$(body "$BASE_URL/cache/$P:greeting/ttl" | sed -n 's/.*"ttlMs":\([0-9-]*\).*/\1/p')"
check "DEL" 204 "$(code -X DELETE "$BASE_URL/cache/$P:greeting")"
check "DEL missing" 404 "$(code -X DELETE "$BASE_URL/cache/$P:greeting")"
check "GET missing" 404 "$(code "$BASE_URL/cache/$P:greeting")"

echo "== SET NX / XX"
check "SET XX on missing key" 404 "$(code -X PUT --data-binary v1 "$BASE_URL/cache/$P:lock?mode=xx")"
check "SET NX first" 204 "$(code -X PUT --data-binary owner-a "$BASE_URL/cache/$P:lock?mode=nx&ttl=30")"
check "SET NX second" 409 "$(code -X PUT --data-binary owner-b "$BASE_URL/cache/$P:lock?mode=nx&ttl=30")"
check "lock keeps first owner" owner-a "$(body "$BASE_URL/cache/$P:lock")"
check "SET XX on existing key" 204 "$(code -X PUT --data-binary owner-c "$BASE_URL/cache/$P:lock?mode=xx")"
winners=$(seq 1 20 | xargs -P 20 -I{} curl -s -o /dev/null -w '%{http_code}\n' -X PUT --data-binary 'w{}' "$BASE_URL/cache/$P:race?mode=nx&ttl=30" | grep -c 204 || true)
check "20 concurrent SET NX -> exactly 1 winner" 1 "$winners"

echo "== TTL / EXPIRE / PERSIST"
check "SET px=1500" 204 "$(code -X PUT --data-binary temp "$BASE_URL/cache/$P:temp?px=1500")"
ttl=$(body "$BASE_URL/cache/$P:temp/ttl" | sed -n 's/.*"ttlMs":\([0-9-]*\).*/\1/p')
check "PTTL between 1 and 1500" yes "$([ "$ttl" -gt 0 ] && [ "$ttl" -le 1500 ] && echo yes || echo "no ($ttl)")"
sleep 2
check "GET after expiry" 404 "$(code "$BASE_URL/cache/$P:temp")"
check "TTL after expiry" -2 "$(body "$BASE_URL/cache/$P:temp/ttl" | sed -n 's/.*"ttlMs":\([0-9-]*\).*/\1/p')"
check "SET NX over expired key" 204 "$(code -X PUT --data-binary again "$BASE_URL/cache/$P:temp?mode=nx")"
check "EXPIRE" 204 "$(code -X POST "$BASE_URL/cache/$P:temp/expire?ttl=100")"
check "PERSIST" 204 "$(code -X POST "$BASE_URL/cache/$P:temp/persist")"
check "TTL after PERSIST" -1 "$(body "$BASE_URL/cache/$P:temp/ttl" | sed -n 's/.*"ttlMs":\([0-9-]*\).*/\1/p')"
check "EXPIRE missing" 404 "$(code -X POST "$BASE_URL/cache/$P:nope/expire?ttl=10")"

echo "== INCR"
seq 1 200 | xargs -P 25 -I{} curl -fsS -o /dev/null -X POST "$BASE_URL/cache/$P:counter/incr"
check "200 concurrent INCR" 200 "$(body "$BASE_URL/cache/$P:counter")"
check "INCR by=-50" '{"value":150}' "$(body -X POST "$BASE_URL/cache/$P:counter/incr?by=-50")"
curl -fsS -o /dev/null -X PUT --data-binary abc "$BASE_URL/cache/$P:text"
check "INCR on non-integer" 409 "$(code -X POST "$BASE_URL/cache/$P:text/incr")"

echo "== MGET"
check "MGET" "{\"$P:counter\":\"150\",\"$P:text\":\"abc\",\"$P:none\":null}" \
  "$(body -X POST -H 'content-type: application/json' -d "[\"$P:counter\",\"$P:text\",\"$P:none\"]" "$BASE_URL/cache/mget")"

echo "== cache-aside /products"
id=$((RANDOM % 100 + 1))
curl -fsS -o /dev/null -X PUT -H 'content-type: application/json' -d "{\"name\":\"Pen $P\",\"priceCents\":100}" "$BASE_URL/products/$id"
check "first read is a MISS" MISS "$(curl -fsS -D - -o /dev/null "$BASE_URL/products/$id" | sed -n 's/^[Xx]-[Cc]ache: \([A-Z]*\).*/\1/p')"
check "second read is a HIT" HIT "$(curl -fsS -D - -o /dev/null "$BASE_URL/products/$id" | sed -n 's/^[Xx]-[Cc]ache: \([A-Z]*\).*/\1/p')"
curl -fsS -o /dev/null -X PUT -H 'content-type: application/json' -d "{\"name\":\"Pen v2 $P\",\"priceCents\":200}" "$BASE_URL/products/$id"
check "update invalidates the cache" MISS "$(curl -fsS -D - -o /dev/null "$BASE_URL/products/$id" | sed -n 's/^[Xx]-[Cc]ache: \([A-Z]*\).*/\1/p')"
check "read after update sees new data" yes "$(body "$BASE_URL/products/$id" | grep -q "Pen v2 $P" && echo yes || echo no)"

echo "== TTL reaper (physical deletion, never read through the app)"
curl -fsS -o /dev/null -X PUT --data-binary reaped "$BASE_URL/cache/$P:reaped?ttl=1"
check "row stored in CefasDB" yes "$(db_get "$P:reaped" | grep -q '"found":true' && echo yes || echo no)"
reaped=no
for _ in $(seq 1 15); do
  sleep 2
  if db_get "$P:reaped" | grep -q '"found":false'; then reaped=yes; break; fi
done
check "row physically removed by the reaper" yes "$reaped"

echo
if [ "$failures" -ne 0 ]; then echo "FAIL ($failures)"; exit 1; fi
echo "OK"
