#!/usr/bin/env bash
# Smoke test of the optimized Keycloak image (IAM-01): PostgreSQL, `start --optimized` with the arguments and the memory
# limit of the shp-gitops deployment, import of the prod realm. All passwords are random and live only for this run.
# Usage: tools/identity/smoke-optimized.sh <image>
set -euo pipefail
image=${1:?usage: smoke-optimized.sh <image>}
root=$(cd "$(dirname "$0")/../.." && pwd)
net=shp-kc-smoke
db_password=$(openssl rand -hex 16)
admin_password=$(openssl rand -hex 16)

cleanup() {
  status=$?
  [ "$status" = 0 ] || docker logs kc 2>&1 | tail -n 80
  docker rm -f kc kc-db >/dev/null 2>&1 || true
  docker network rm "$net" >/dev/null 2>&1 || true
  exit "$status"
}
trap cleanup EXIT

docker network create "$net" >/dev/null
docker run -d --name kc-db --network "$net" -e POSTGRES_DB=keycloak -e POSTGRES_USER=keycloak \
  -e POSTGRES_PASSWORD="$db_password" postgres:16-alpine >/dev/null
for _ in $(seq 60); do docker exec kc-db pg_isready -h 127.0.0.1 -U keycloak >/dev/null 2>&1 && break; sleep 1; done

docker run -d --name kc --network "$net" --memory 896m -p 127.0.0.1:8080:8080 -p 127.0.0.1:9000:9000 \
  -v "$root/identity/realm/dist/realm-shp-prod.json:/opt/keycloak/data/import/realm-shp.json:ro" \
  -v "$root/identity/realm/breached-passwords.txt:/opt/keycloak/data/password-blacklists/breached-passwords.txt:ro" \
  -e KC_DB_PASSWORD="$db_password" -e KC_BOOTSTRAP_ADMIN_USERNAME=admin -e KC_BOOTSTRAP_ADMIN_PASSWORD="$admin_password" \
  -e JAVA_OPTS_KC_HEAP="-XX:MaxRAMPercentage=55 -XX:InitialRAMPercentage=35" -e JAVA_OPTS_APPEND=-Djgroups.dns.query=kc \
  -e SHP_PUBLIC_HOST=shp.example.org -e SHP_K8S_OIDC_ISSUER=https://kubernetes.default.svc.cluster.local \
  -e SHP_SMTP_HOST=smtp.example.org -e SHP_SMTP_PORT=587 -e SHP_SMTP_FROM=no-reply@example.org \
  -e SHP_SMTP_USER=ci -e SHP_SMTP_PASSWORD=unused \
  "$image" start --optimized --import-realm --db=postgres --db-url-host=kc-db --db-url-port=5432 \
  --db-url-database=keycloak --db-username=keycloak --http-enabled=true --http-port=8080 --http-relative-path=/idp \
  --hostname=https://shp.example.org/idp --proxy-headers=xforwarded --health-enabled=true --metrics-enabled=true \
  --cache=ispn --cache-stack=kubernetes >/dev/null

started=$SECONDS
until curl -fsS http://127.0.0.1:9000/idp/health/ready >/dev/null 2>&1; do
  [ "$(docker inspect -f '{{.State.Running}}' kc)" = true ] || { echo "Keycloak exited"; exit 1; }
  [ $((SECONDS - started)) -lt 300 ] || { echo "not ready after 300 s"; exit 1; }
  sleep 3
done
echo "ready after $((SECONDS - started)) s"
curl -fsS http://127.0.0.1:8080/idp/realms/shp/.well-known/openid-configuration |
  grep -q '"issuer":"https://shp.example.org/idp/realms/shp"'
echo "realm shp imported, issuer as configured"
docker stats --no-stream --format 'memory after import: {{.MemUsage}}' kc
