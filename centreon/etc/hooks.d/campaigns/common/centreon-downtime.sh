#!/bin/bash
# Rudder campaign hook: sets (pre-hook) then removes (post-hook) a Centreon downtime.
# HOOK_WARN_TIMEOUT = 2m
# HOOK_KILL_TIMEOUT = 10m
#
# Must run on the Rudder root server: the campaign and its nodes are read from
# the local Rudder API, with the system token.
# The same script goes in pre-hooks/ and post-hooks/: Rudder only sets
# CAMPAIGN_NEXT_STATE for post-hooks.
# A failure never blocks the campaign: the hook only returns a warning.
# Dependencies: curl, jq

CONF="${CENTREON_CONF:-/opt/rudder/etc/centreon.conf}"
TOKEN_DIR="${RUDDER_TOKEN_DIR:-/var/rudder/run}"
RUDDER_URL="${RUDDER_URL:-https://localhost/rudder/api/latest}"
DOWNTIME_MINUTES="${DOWNTIME_MINUTES:-240}"  # must cover the whole campaign window

if [ -n "${CAMPAIGN_NEXT_STATE:-}" ]; then PHASE=post; else PHASE=pre; fi

log() { echo "[centreon-hook][$PHASE] $*" >&2; }

# Rudder exit codes: 1-31 = error (stops), 32-63 = warning (continues)
die() {
  log "ERROR: $*"
  exit 32
}

# Run the real work in a child process so that any failure, including a timeout
# (shorter than HOOK_KILL_TIMEOUT), is turned into a warning
if [ "${1:-}" != "--run" ]; then
  timeout -k 10 9m bash "$0" --run && exit 0
  log "hook failed, the campaign continues"
  exit 32
fi

[ -n "${CAMPAIGN_ID:-}" ] && [ -n "${CAMPAIGN_EVENT_ID:-}" ] || die "missing CAMPAIGN_* variables"
command -v curl >/dev/null && command -v jq >/dev/null || die "curl and jq are required"
[ -r "$CONF" ] || die "cannot read configuration: $CONF"

# Read a key from the [CENTREON] section without sourcing the file
conf_get() {
  awk -v key="$1" '
    /^[[:space:]]*\[/ { in_s = ($0 ~ /^[[:space:]]*\[CENTREON\]/); next }
    in_s && !/^[[:space:]]*[#;]/ && (i = index($0, "=")) {
      k = substr($0, 1, i - 1); v = substr($0, i + 1)
      gsub(/^[ \t]+|[ \t\r]+$/, "", k); gsub(/^[ \t]+|[ \t\r]+$/, "", v)
      if (k == key) { print v; exit }
    }' "$CONF"
}

CENTREON_USER=$(conf_get username)
CENTREON_PASSWORD=$(conf_get password)
CENTREON_URL=$(conf_get centreonWebserviceURL)
[ -n "$CENTREON_USER" ] && [ -n "$CENTREON_PASSWORD" ] && [ -n "$CENTREON_URL" ] ||
  die "username, password or centreonWebserviceURL missing from $CONF"
CENTREON_URL="${CENTREON_URL%/}/api/latest"

# Unique marker: lets the post-hook find the downtimes of this event
TAG="[rudder-event:${CAMPAIGN_EVENT_ID}]"

CURL=(curl -sS -f --connect-timeout 10 --max-time 60)
CENTREON_TLS=()
case "$(conf_get verify)" in [Ff]alse) CENTREON_TLS=(-k) ;; esac

# Authentication (the password goes through stdin, not the command line)
TOKEN=$(U="$CENTREON_USER" P="$CENTREON_PASSWORD" \
  jq -n '{security:{credentials:{login:env.U,password:env.P}}}' |
  "${CURL[@]}" "${CENTREON_TLS[@]}" -H 'Content-Type: application/json' -d @- "$CENTREON_URL/login" |
  jq -er '.security.token') || die "Centreon authentication failed"

# api METHOD PATH [curl options...]
api() {
  local method=$1 path=$2; shift 2
  "${CURL[@]}" "${CENTREON_TLS[@]}" -X "$method" \
    -H @<(printf 'X-AUTH-TOKEN: %s\n' "$TOKEN") \
    -H 'Content-Type: application/json' \
    "$@" "$CENTREON_URL$path"
}

trap 'api GET /logout >/dev/null 2>&1' EXIT

# rudder PATH: local call with the Rudder system token (readable by root only).
# -k only towards localhost, whose certificate does not carry that name.
rudder() {
  local header tls=()
  case "$RUDDER_URL" in https://localhost/*) tls=(-k) ;; esac
  if [ -r "$TOKEN_DIR/api-token-header" ]; then
    header=$(<"$TOKEN_DIR/api-token-header")
  else
    header="X-API-Token: $(<"$TOKEN_DIR/api-token")" || return 1
  fi
  "${CURL[@]}" "${tls[@]}" -H @<(printf '%s\n' "$header") "$RUDDER_URL$1"
}

# Print the hostnames of the targeted nodes (included groups minus excluded ones)
campaign_nodes() {
  local campaign targets nodes side t ids inc="" exc=""
  campaign=$(rudder "/campaigns/$CAMPAIGN_ID") || return 1
  targets=$(jq -c 'first(.data | .. | objects | .targets? // empty)' <<<"$campaign") || return 1
  [ -n "$targets" ] || { log "no target in campaign $CAMPAIGN_ID"; return 1; }
  nodes=$(rudder /nodes) || return 1

  for side in include exclude; do
    while IFS= read -r t; do
      case "$t" in
        "") continue ;;
        special:all) ids=$(jq -r '.data.nodes[].id' <<<"$nodes") || return 1 ;;
        special:*|policyServer:*) log "unsupported target: $t"; return 1 ;;
        *) ids=$(rudder "/groups/${t#group:}" | jq -er '.data.groups[0].nodeIds[]?, ""') ||
             { log "cannot read group: $t"; return 1; } ;;
      esac
      if [ "$side" = include ]; then inc+="$ids"$'\n'; else exc+="$ids"$'\n'; fi
    done < <(jq -r --arg s "$side" '
      def leaves: if type == "string" then .
        elif type == "array" then .[] | leaves
        elif has("include") or has("exclude") then empty
        else (.or // .and // error("unknown format")) | leaves end;
      def walk_t: if type == "array" then .[] | walk_t
        elif type == "object" and (has("include") or has("exclude")) then (.[$s] // empty) | leaves
        elif $s == "include" then leaves
        else empty end;
      walk_t' <<<"$targets" || echo "special:unknown-target-format")
  done

  jq -r --arg inc "$inc" --arg exc "$exc" '
    ($inc | split("\n")) as $i | ($exc | split("\n")) as $e
    | .data.nodes[] | select((.id | IN($i[])) and (.id | IN($e[]) | not)) | .hostname' <<<"$nodes"
}

# Look up the Centreon host by full name, then by short name
centreon_host_id() {
  local name search id
  for name in "$1" "${1%%.*}"; do
    search=$(jq -cn --arg h "$name" '{"host.name":$h}')
    id=$(api GET /monitoring/hosts -G --data-urlencode "search=$search" |
      jq -r --arg h "$name" 'first(.result[] | select(.name == $h) | .id) // empty') || return 1
    [ -n "$id" ] && { echo "$id"; return 0; }
  done
  return 1
}

set_downtimes() {
  local nodes start end body host id errors=0

  nodes=$(campaign_nodes) || die "cannot determine the campaign nodes"
  [ -n "$nodes" ] || { log "no targeted node, nothing to do"; return 0; }

  start=$(date -u +%Y-%m-%dT%H:%M:%SZ)
  end=$(date -u -d "+${DOWNTIME_MINUTES} minutes" +%Y-%m-%dT%H:%M:%SZ)
  body=$(jq -n --arg c "Rudder campaign ${CAMPAIGN_NAME:-$CAMPAIGN_ID} $TAG" \
    --arg s "$start" --arg e "$end" --argjson d "$((DOWNTIME_MINUTES * 60))" \
    '{comment:$c, start_time:$s, end_time:$e, is_fixed:true, duration:$d, with_services:true}')

  while IFS= read -r host; do
    id=$(centreon_host_id "$host") ||
      { log "host not found in Centreon: $host"; errors=$((errors + 1)); continue; }

    if api POST "/monitoring/hosts/$id/downtimes" -d "$body" >/dev/null; then
      log "downtime set on $host until $end"
    else
      log "failed to set downtime on $host"; errors=$((errors + 1))
    fi
  done <<<"$nodes"

  [ "$errors" -eq 0 ] || die "$errors host(s) failed"
}

cancel_downtimes() {
  local page=1 response ids="" total id errors=0

  # Collect all ids before deleting, so that pagination does not shift
  while :; do
    response=$(api GET "/monitoring/downtimes?limit=100&page=$page") || die "cannot read downtimes"
    ids+=" $(jq -r --arg t "$TAG" '.result[]
      | select((.comment // "" | contains($t)) and .is_cancelled != true and .deletion_time == null)
      | .id' <<<"$response")"
    total=$(jq -r '.meta.total // 0' <<<"$response")
    [ $((page * 100)) -lt "$total" ] || break
    page=$((page + 1))
  done

  for id in $ids; do
    api DELETE "/monitoring/downtimes/$id" >/dev/null ||
      { log "failed to delete downtime $id"; errors=$((errors + 1)); }
  done

  log "$(wc -w <<<"$ids") downtime(s) processed, $errors failure(s)"
  [ "$errors" -eq 0 ] || die "some downtimes are still active"
}

if [ "$PHASE" = pre ]; then set_downtimes; else cancel_downtimes; fi
exit 0