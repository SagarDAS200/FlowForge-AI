#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
if [[ -z "${FLOWFORGE_API_KEY:-}" ]]; then
  if [[ ! -f .flowforge-local-key ]]; then (umask 077; openssl rand -hex 32 > .flowforge-local-key); fi
  export FLOWFORGE_API_KEY="$(tr -d '\r\n' < .flowforge-local-key)"
fi
docker compose up -d --wait postgres rabbitmq
jar=dist/flowforge-api.jar
if [[ ! -f "$jar" ]]; then
  mvn -B -DskipTests package
  jar=target/flowforge-api-1.0.0-SNAPSHOT.jar
fi
echo "Dashboard: http://localhost:8080"
echo "Local API key (keep private): $FLOWFORGE_API_KEY"
exec java -Xms128m -Xmx384m -XX:+UseG1GC -jar "$jar"
