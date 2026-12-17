#!/usr/bin/env bash
# Delete the SHP k3d cluster. With --purge-data also remove /srv/shp.
# Touches only the cluster "shp" (k3d-shp-* objects). Never prunes, never touches other names.
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=lib.sh
# shellcheck source=lib.sh disable=SC1091
source "${HERE}/lib.sh"

PURGE=0
for arg in "$@"; do
  case "${arg}" in
    --purge-data) PURGE=1 ;;
    --plan) export SHP_PLAN=1 ;;
    *) die "unknown argument ${arg}" ;;
  esac
done

if cluster_exists; then
  run k3d cluster delete "${SHP_CLUSTER}"
else
  log "cluster ${SHP_CLUSTER} does not exist; nothing to delete"
fi

if [[ "${PURGE}" == "1" ]]; then
  # Guard: refuse any path that is not an absolute dedicated SHP directory.
  case "${SHP_ROOT}" in
    /srv/shp | /srv/shp/* | /tmp/*/shp | /tmp/*/shp/*) ;;
    *) die "refusing to purge ${SHP_ROOT}" ;;
  esac
  run rm -rf --one-file-system -- "${SHP_ROOT}"
else
  log "data in ${SHP_ROOT} kept (use --purge-data to remove)"
fi
