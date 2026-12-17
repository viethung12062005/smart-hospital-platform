#!/usr/bin/env bash
# Shared helpers for the SHP bootstrap scripts. Sourced, never executed.
# Rule: act only on objects named k3d-shp-* or labelled app=shp. Never prune, never call OCI.

SHP_CLUSTER="${SHP_CLUSTER:-shp}"
SHP_ROOT="${SHP_ROOT:-/srv/shp}"
SHP_PREFIX="k3d-shp"
SHP_PLAN="${SHP_PLAN:-0}"

log() { printf '[shp] %s\n' "$*"; }
die() {
  printf '[shp] ERROR: %s\n' "$*" >&2
  exit 1
}

# Print what will be done; run it unless SHP_PLAN=1.
run() {
  log "+ $*"
  if [[ "${SHP_PLAN:-0}" == "1" ]]; then
    return 0
  fi
  "$@"
}

cluster_exists() {
  k3d cluster list --no-headers 2>/dev/null | awk '{print $1}' | grep -qx "${SHP_CLUSTER}"
}

# True when something other than k3d-shp-serverlb listens on the TCP port.
port_held_by_other() {
  local port="$1"
  if ! ss -ltnH "sport = :${port}" 2>/dev/null | grep -q .; then
    return 1
  fi
  if docker ps --filter "name=^${SHP_PREFIX}-serverlb\$" --format '{{.Ports}}' 2>/dev/null | grep -q ":${port}->"; then
    return 1
  fi
  return 0
}

port_holder() {
  ss -ltnpH "sport = :$1" 2>/dev/null | head -n 1
}

# Refuse, naming the holder, when 80 or 443 belong to something that is not SHP.
require_ports_free() {
  local port
  for port in 80 443; do
    if port_held_by_other "${port}"; then
      die "port ${port} is held by another process (not ${SHP_PREFIX}-serverlb): $(port_holder "${port}"). Not touching it."
    fi
  done
}
