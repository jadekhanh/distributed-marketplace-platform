#!/usr/bin/env bash
# Isolated Compose network validation. Never reads the development .env, never
# touches existing marketplace-* / ev_* resources: it uses a unique project name
# (task09-<random>), synthetic random secrets and an explicit --env-file.
#
#   validate-network.sh config            render + static checks only (nothing started)
#   validate-network.sh up SERVICE...     start the named services AND their depends_on chain, wait until healthy
#   validate-network.sh up-nodeps SERVICE...   start only the named services (no dependencies)
#   validate-network.sh exec SERVICE CMD...
#   validate-network.sh down              remove ONLY this run's containers/network/volumes
#
# VALIDATION_HOST_LISTENER=1 additionally publishes Kafka's HOST listener on 127.0.0.1:$KAFKA_HOST_PORT
# (KAFKA_HOST_PORT is read from the synthetic env file).
# State lives in $VALIDATION_DIR (default: <tmp>/task09-validation); delete after `down`.
set -euo pipefail
REPO="$(cd "$(dirname "$0")/../.." && pwd)"
DIR="${VALIDATION_DIR:-${TMPDIR:-/tmp}/task09-validation}"
mkdir -p "$DIR"; chmod 700 "$DIR"
ENVF="$DIR/synthetic.env"; PROJ_F="$DIR/project"
if [ ! -f "$PROJ_F" ]; then echo "task09-$(LC_ALL=C tr -dc 'a-z0-9' </dev/urandom | head -c 8)" >"$PROJ_F"; fi
PROJECT="$(cat "$PROJ_F")"
rnd() { LC_ALL=C tr -dc 'A-Za-z0-9' </dev/urandom | head -c 40; }
if [ ! -f "$ENVF" ]; then
  umask 077
  { for v in MYSQL_ROOT_PASSWORD $(for x in AUTH CART CATALOG INVENTORY NOTIFICATION ORDER PAYMENT REVIEW SELLER; do echo MYSQL_${x}_APP_PASSWORD MYSQL_${x}_MIGRATION_PASSWORD; done) JWT_SECRET INTERNAL_AUTH_KEY_ORDER_SERVICE INTERNAL_AUTH_KEY_CART_SERVICE \
             INTERNAL_AUTH_KEY_CATALOG_SERVICE INTERNAL_AUTH_KEY_SELLER_SERVICE INTERNAL_AUTH_KEY_REVIEW_SERVICE; do
      echo "$v=$(rnd)"; done
    echo "AWS_REGION=us-east-2"; echo "AWS_S3_BUCKET=synthetic-unused-bucket"; } >"$ENVF"
fi
# Sanitized environment: nothing from the caller's shell (e.g. exported secrets) reaches compose.
dc() { env -i PATH="$PATH" HOME="$HOME" DOCKER_CONFIG="${DOCKER_CONFIG:-$HOME/.docker}" \
  docker compose -p "$PROJECT" --project-directory "$REPO" --env-file "$ENVF" \
  -f "$REPO/docker-compose.yml" -f "$REPO/scripts/validation/compose.validate.yml" \
  ${VALIDATION_HOST_LISTENER:+-f "$REPO/scripts/validation/compose.host-listener.yml"} "$@"; }
case "${1:-}" in
  config)
    dc config --quiet && echo "compose config resolves (project=$PROJECT)"
    # shipped file alone (loopback-publishing rules) and with the override (nothing published)
    env -i PATH="$PATH" HOME="$HOME" DOCKER_CONFIG="${DOCKER_CONFIG:-$HOME/.docker}" docker compose -p "$PROJECT" \
      --project-directory "$REPO" --env-file "$ENVF" -f "$REPO/docker-compose.yml" config --format json \
      | python3 -I "$REPO/scripts/validation/check_compose.py" "$REPO" --base
    dc config --format json | python3 -I "$REPO/scripts/validation/check_compose.py" "$REPO" --validate ;;
  up)   shift; dc up -d --no-build --wait "$@" ;;          # honours depends_on / health conditions
  up-nodeps) shift; dc up -d --no-build --no-deps "$@" ;;
  exec) shift; dc exec -T "$@" ;;
  ps)   dc ps ;;
  compose) shift; dc "$@" ;;                                 # raw docker compose passthrough for this project
  down)
    # `down -v` leaves anonymous volumes (Kafka/Redis images declare VOLUMEs); collect this
    # project's volume names from ITS containers first, then remove exactly those.
    VOLS="$(docker ps -a -q --filter "label=com.docker.compose.project=$PROJECT" \
      | xargs -r docker inspect --format '{{range .Mounts}}{{if eq .Type "volume"}}{{.Name}} {{end}}{{end}}' 2>/dev/null || true)"
    dc down -v --remove-orphans
    for v in $VOLS; do docker volume rm "$v" >/dev/null 2>&1 && echo " Volume ${v:0:12} removed (anonymous, project-owned)"; done || true ;;
  *) echo "usage: $0 config|up SERVICE...|up-nodeps SERVICE...|exec SERVICE CMD...|ps|compose ...|down" >&2; exit 2 ;;
esac
