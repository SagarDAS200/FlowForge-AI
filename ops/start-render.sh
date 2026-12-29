#!/bin/sh
# One free instance: two unprivileged processes, loopback-only Python.
# Exit if either process dies; Render can restart the entire container.
set -eu
cd /app
: "${FLOWFORGE_DB_URL:?Set the dedicated demo JDBC URL}"
: "${FLOWFORGE_DB_USER:?Set the dedicated demo DB role}"
: "${FLOWFORGE_DB_PASSWORD:?Set the dedicated demo DB password}"
: "${FLOWFORGE_RABBIT_HOST:?Set the dedicated RabbitMQ host}"
: "${FLOWFORGE_RABBIT_USER:?Set the dedicated RabbitMQ user}"
: "${FLOWFORGE_RABBIT_PASSWORD:?Set the dedicated RabbitMQ password}"
: "${FLOWFORGE_RABBIT_VHOST:?Set the dedicated RabbitMQ virtual host}"
case "$FLOWFORGE_DB_URL" in
  jdbc:postgresql://*\?sslmode=verify-full\&sslfactory=org.postgresql.ssl.DefaultJavaSSLFactory) ;;
  *) echo 'Refusing database URL without certificate and hostname verification' >&2; exit 1 ;;
esac
# The profile is not selected through externally configurable dashboard input.
export SPRING_PROFILES_ACTIVE=cloud,render
export FLOWFORGE_AI_URL=http://127.0.0.1:8001
export FLOWFORGE_API_KEY=
# No LLM calls, optional ML stack, tokens, or paid AI endpoints in the free demo.
unset FLOWFORGE_LLM_ENDPOINT FLOWFORGE_LLM_KEY FLOWFORGE_LLM_MODEL
api="" advisor=""
cleanup() {
  trap - TERM INT EXIT
  [ -z "$api" ] || kill "$api" 2>/dev/null || true
  [ -z "$advisor" ] || kill "$advisor" 2>/dev/null || true
  [ -z "$api" ] || wait "$api" 2>/dev/null || true
  [ -z "$advisor" ] || wait "$advisor" 2>/dev/null || true
}
trap 'cleanup; exit 143' TERM INT
trap cleanup EXIT
python -m uvicorn main:app --host 127.0.0.1 --port 8001 --limit-concurrency 8 --no-access-log &
advisor=$!
# Bound heap, metaspace, JIT code cache and processor count as well as container RAM.
java -Xms64m -Xmx192m -XX:+UseSerialGC -XX:ActiveProcessorCount=1 \
  -XX:MaxMetaspaceSize=128m -XX:ReservedCodeCacheSize=40m -XX:MaxDirectMemorySize=24m \
  -Xss512k -XX:+ExitOnOutOfMemoryError -Djava.awt.headless=true \
  -jar /app/flowforge.jar &
api=$!
while kill -0 "$api" 2>/dev/null && kill -0 "$advisor" 2>/dev/null; do
  sleep 2
done
echo 'A required FlowForge process exited; stopping the service.' >&2
exit 1
