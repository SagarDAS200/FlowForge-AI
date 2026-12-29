#!/usr/bin/env bash
# Exercise the shipped container, not a replacement JVM, under the free memory
# limit with disposable TLS-enabled PostgreSQL and RabbitMQ on a private network.
set -euo pipefail
root="$(pwd)"
work="$(mktemp -d)"
network="flowforge-render-ci"
mq_volume="flowforge-render-ci-rabbit-data"
cleanup() {
  rc=$?
  if (( rc != 0 )); then
    for container in ff-render ff-render-rabbit ff-render-postgres; do
      docker logs --tail 100 "$container" 2>/dev/null || true
    done
  fi
  docker rm -fv ff-render ff-render-rabbit ff-render-postgres >/dev/null 2>&1 || true
  docker network rm "$network" >/dev/null 2>&1 || true
  docker volume rm "$mq_volume" >/dev/null 2>&1 || true
  rm -rf "$work"
}
trap cleanup EXIT
chmod 755 "$work"
mkdir -m 755 "$work"/{pg,mq,trust}
openssl req -x509 -newkey rsa:2048 -nodes -days 2 -subj /CN=FlowForge-Disposable-CI-CA \
  -keyout "$work/ca.key" -out "$work/ca.crt" >/dev/null 2>&1
for item in pg:postgres mq:rabbitmq; do
  dir="${item%:*}"; host="${item#*:}"
  openssl req -newkey rsa:2048 -nodes -subj "/CN=$host" \
    -keyout "$work/$dir/server.key" -out "$work/$dir/server.csr" >/dev/null 2>&1
  printf 'subjectAltName=DNS:%s\nextendedKeyUsage=serverAuth\n' "$host" > "$work/$dir/ext"
  openssl x509 -req -days 2 -in "$work/$dir/server.csr" -CA "$work/ca.crt" \
    -CAkey "$work/ca.key" -CAcreateserial -extfile "$work/$dir/ext" \
    -out "$work/$dir/server.crt" >/dev/null 2>&1
  cp "$work/ca.crt" "$work/$dir/ca.crt"
done
# Only ephemeral test certs; PostgreSQL requires a suitably owned private key.
docker run --rm --user 0 --entrypoint sh -v "$work/pg:/tls" postgres:15-alpine \
  -c 'chown postgres:postgres /tls/server.key && chmod 600 /tls/server.key'
# Prepare a disposable data volume and owner-only cookie before starting the
# broker. Never let a root diagnostic process generate the cookie concurrently.
docker volume create "$mq_volume" >/dev/null
cookie="$(openssl rand -hex 32)"
printf '::add-mask::%s\n' "$cookie"
docker run --rm --user 0 --entrypoint sh \
  -e CI_ERLANG_COOKIE="$cookie" -v "$mq_volume:/var/lib/rabbitmq" -v "$work/mq:/tls" rabbitmq:4.4-alpine \
  -ec 'umask 077
       chown -R rabbitmq:rabbitmq /var/lib/rabbitmq
       chmod 700 /var/lib/rabbitmq
       printf "%s" "$CI_ERLANG_COOKIE" > /var/lib/rabbitmq/.erlang.cookie
       chown rabbitmq:rabbitmq /var/lib/rabbitmq/.erlang.cookie /tls/server.key
       chmod 400 /var/lib/rabbitmq/.erlang.cookie
       chmod 600 /tls/server.key'
unset cookie
# Confirm the same unprivileged user can read both files; do not print them.
docker run --rm --user rabbitmq --entrypoint sh \
  -v "$mq_volume:/var/lib/rabbitmq:ro" -v "$work/mq:/tls:ro" rabbitmq:4.4-alpine \
  -ec 'test -r /var/lib/rabbitmq/.erlang.cookie && test -s /var/lib/rabbitmq/.erlang.cookie && test -r /tls/server.key'
# Add ONLY our ephemeral CA to the actual image's trusted CA bundle.
docker run --rm --entrypoint cat flowforge-render:ci /etc/ssl/certs/java/cacerts > "$work/trust/cacerts"
chmod 644 "$work/trust/cacerts"
keytool -importcert -noprompt -alias flowforge-ci -file "$work/ca.crt" \
  -keystore "$work/trust/cacerts" -storepass changeit >/dev/null
db_secret="$(openssl rand -hex 24)"
mq_secret="$(openssl rand -hex 24)"
admin_secret="$(openssl rand -hex 24)"
# Test-only secrets masked if any dependency startup errors in public CI.
for secret in "$db_secret" "$mq_secret" "$admin_secret"; do
  printf '::add-mask::%s\n' "$secret"
done
cat > "$work/mq/rabbitmq.conf" <<'CONF'
listeners.tcp = none
listeners.ssl.default = 5671
ssl_options.cacertfile = /tls/ca.crt
ssl_options.certfile = /tls/server.crt
ssl_options.keyfile = /tls/server.key
ssl_options.verify = verify_none
ssl_options.fail_if_no_peer_cert = false
vm_memory_high_watermark.absolute = 350MiB
CONF
docker network create "$network" >/dev/null
docker run -d --name ff-render-postgres --network "$network" --network-alias postgres \
  -e POSTGRES_PASSWORD="$admin_secret" -e FLOWFORGE_DB_PASSWORD="$db_secret" \
  -v "$work/pg:/tls:ro" \
  -v "$root/ops/init-cloud-db.sql.sh:/docker-entrypoint-initdb.d/10-flowforge.sh:ro" \
  postgres:15-alpine postgres -c ssl=on -c ssl_cert_file=/tls/server.crt -c ssl_key_file=/tls/server.key >/dev/null
docker run -d --name ff-render-rabbit --user rabbitmq --hostname rabbitmq --network "$network" --network-alias rabbitmq \
  -e HOME=/var/lib/rabbitmq -e RABBITMQ_DEFAULT_USER=flowforge -e RABBITMQ_DEFAULT_PASS="$mq_secret" \
  -e RABBITMQ_DEFAULT_VHOST=flowforge_test \
  -e 'RABBITMQ_SERVER_ADDITIONAL_ERL_ARGS=+S 2:2 +A 4' \
  -v "$mq_volume:/var/lib/rabbitmq" -v "$work/mq:/tls:ro" -v "$work/mq/rabbitmq.conf:/etc/rabbitmq/conf.d/95-render-ci.conf:ro" \
  rabbitmq:4.4-alpine >/dev/null
for ((i=0;i<80;i++)); do
  for dependency in ff-render-postgres ff-render-rabbit; do
    if [ "$(docker inspect -f '{{.State.Running}}' "$dependency")" != true ]; then
      echo "$dependency stopped during startup" >&2; exit 1
    fi
  done
  if docker exec ff-render-postgres pg_isready -h 127.0.0.1 -U flowforge -d flowforge_demo >/dev/null 2>&1 \
    && docker exec --user rabbitmq ff-render-rabbit rabbitmq-diagnostics -q check_port_connectivity >/dev/null 2>&1; then
    break
  fi
  sleep 2
done
docker exec ff-render-postgres pg_isready -h 127.0.0.1 -U flowforge -d flowforge_demo
docker exec --user rabbitmq ff-render-rabbit rabbitmq-diagnostics -q check_port_connectivity
# Prove the launch guard rejects an unverified JDBC configuration.
if docker run --rm \
  -e 'FLOWFORGE_DB_URL=jdbc:postgresql://postgres/flowforge_demo?sslmode=require' \
  -e FLOWFORGE_DB_USER=flowforge -e FLOWFORGE_DB_PASSWORD="$db_secret" \
  -e FLOWFORGE_RABBIT_USER=flowforge -e FLOWFORGE_RABBIT_PASSWORD="$mq_secret" \
  -e FLOWFORGE_RABBIT_HOST=rabbitmq -e FLOWFORGE_RABBIT_VHOST=flowforge_test flowforge-render:ci > "$work/refused.log" 2>&1; then
  echo "FAIL: launch accepted unverified TLS"; exit 1
fi
grep -F "Refusing database URL without certificate and hostname verification" "$work/refused.log"
# No host port for the advisor; the only mapped port is the Java API.
docker run -d --name ff-render --network "$network" \
  --memory 512m --memory-swap 512m --cpus 0.5 --security-opt no-new-privileges --cap-drop ALL \
  -p 127.0.0.1:18080:8080 -e PORT=8080 \
  -e 'FLOWFORGE_DB_URL=jdbc:postgresql://postgres:5432/flowforge_demo?sslmode=verify-full&sslfactory=org.postgresql.ssl.DefaultJavaSSLFactory' \
  -e FLOWFORGE_DB_USER=flowforge -e FLOWFORGE_DB_PASSWORD="$db_secret" \
  -e FLOWFORGE_RABBIT_USER=flowforge -e FLOWFORGE_RABBIT_PASSWORD="$mq_secret" \
  -e FLOWFORGE_RABBIT_HOST=rabbitmq -e FLOWFORGE_RABBIT_VHOST=flowforge_test \
  -e FLOWFORGE_DEMO_DAILY_LIMIT=4 -e FLOWFORGE_DEMO_TOTAL_LIMIT=20 \
  -v "$work/trust:/ci-trust:ro" -e 'JAVA_TOOL_OPTIONS=-Djavax.net.ssl.trustStore=/ci-trust/cacerts -Djavax.net.ssl.trustStorePassword=changeit' \
  flowforge-render:ci >/dev/null
ready() {
  for ((i=0;i<150;i++)); do
    if curl -fsS --max-time 4 http://127.0.0.1:18080/healthz >/dev/null; then return 0; fi
    test "$(docker inspect -f '{{.State.Running}}' ff-render)" = true
    sleep 2
  done
  return 1
}
ready
# Fake tenant data in the isolated sample DB, exactly like the existing cloud CI.
docker exec -i -e PGPASSWORD="$db_secret" ff-render-postgres psql -U flowforge -d flowforge_demo -v ON_ERROR_STOP=1 < ops/cloud_test_fixture.sql
python3 ops/cloud_smoke.py --fixture
# Advisor binds loopback; other containers cannot invoke it over the Docker network.
docker exec ff-render python -c 'import socket; s=socket.create_connection(("127.0.0.1",8001),3); s.close()'
docker exec ff-render python -c 'import socket; s=socket.socket(); s.settimeout(3); assert s.connect_ex((socket.gethostbyname(socket.gethostname()),8001)) != 0'
docker exec -e PGPASSWORD="$db_secret" ff-render-postgres psql -U flowforge -d flowforge_demo -v ON_ERROR_STOP=1 -c "UPDATE audit_logs SET timestamp=now()-interval '6 minutes' WHERE action LIKE 'demo.run.%';"
python3 ops/cloud_smoke.py --quota
docker restart ff-render >/dev/null
ready
python3 ops/cloud_smoke.py --quota
docker stats --no-stream ff-render
test "$(docker inspect -f '{{.State.OOMKilled}}' ff-render)" = false
echo "PASS: secure demo, TLS connections, persistence across restart, 512 MiB container limit"
