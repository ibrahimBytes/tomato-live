#!/bin/sh
set -eu
# Separate dedicated Redis is preferred; loopback mode enables a single free
# evaluation container without sharing other projects' infrastructure.
if [ "${REDIS_EMBEDDED:-false}" != "true" ]; then
    exec java -XX:MaxRAMPercentage=65.0 -jar /app/app.jar
fi
export REDIS_URL=redis://127.0.0.1:6379
redis-server --bind 127.0.0.1 --protected-mode yes --port 6379 --save "" --appendonly no --maxmemory 32mb --maxmemory-policy noeviction &
redis_pid=$!
java -XX:MaxRAMPercentage=55.0 -XX:ActiveProcessorCount=1 -Dio.netty.eventLoopThreads=2 -Xss512k -jar /app/app.jar &
app_pid=$!
trap 'kill -TERM "$app_pid" "$redis_pid" 2>/dev/null || true; wait "$app_pid" || true; exit 143' TERM INT
set +e
wait "$app_pid"
status=$?
kill -TERM "$redis_pid" 2>/dev/null || true
wait "$redis_pid" 2>/dev/null
exit "$status"
