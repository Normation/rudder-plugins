#!/bin/bash
# Rudder campaign hook: sets (pre-hook) then removes (post-hook) a Centreon downtime.
# HOOK_WARN_TIMEOUT = 2m
# HOOK_KILL_TIMEOUT = 10m
#
# Must run on the Rudder root server: the campaign is read from its JSON file
# and the nodes from the local LDAP. No Rudder API or token is needed.
# The same script goes in pre-hooks/ and post-hooks/: Rudder only sets
# CAMPAIGN_NEXT_STATE for post-hooks.
# A failure never blocks the campaign: the hook only returns a warning.
# Dependencies: curl, jq, ldapsearch (shipped with Rudder)

CONF="${CENTREON_CONF:-/opt/rudder/etc/centreon.conf}"
CAMPAIGN_DIR="${RUDDER_CAMPAIGN_DIR:-/var/rudder/configuration-repository/campaigns}"
RUDDER_PROPS="${RUDDER_PROPS:-/opt/rudder/etc/rudder-web.properties}"
LDAPSEARCH="${LDAPSEARCH:-/opt/rudder/bin/ldapsearch}"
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

# Read a property from the Rudder configuration
prop_get() {
  sed -n "s/^[[:space:]]*${1//./\\.}[[:space:]]*=[[:space:]]*//p" "$RUDDER_PROPS" |
    tail -n 1 | tr -d '\r'
}

# ldap_query BASE FILTER ATTRIBUTES...: query the local Rudder directory
ldap_query() {
  local base=$1 filter=$2 host port dn pw; shift 2
  host=$(prop_get ldap.host); port=$(prop_get ldap.port)
  dn=$(prop_get ldap.authdn); pw=$(prop_get ldap.authpw)
  [ -n "$dn" ] && [ -n "$pw" ] || { log "LDAP credentials missing from $RUDDER_PROPS"; return 1; }
  # -y keeps the password out of the process list
  "$LDAPSEARCH" -x -LLL -o ldif-wrap=no -H "ldap://${host:-localhost}:${port:-389}" \
    -D "$dn" -y <(printf '%s' "$pw") -b "$base" "$filter" "$@"
}

# Print the node ids of a group (fails if the group does not exist)
group_node_ids() {
  local out
  [[ $1 =~ ^[A-Za-z0-9_-]+$ ]] || return 1
  out=$(ldap_query "cn=rudder-configuration" "(nodeGroupId=$1)" nodeId) || return 1
  grep -q '^dn:' <<<"$out" || return 1
  sed -n 's/^nodeId: //p' <<<"$out"
}

# Print the hostnames of the targeted nodes (included groups minus excluded ones)
campaign_nodes() {
  local file targets nodes side t ids inc="" exc=""
  file="$CAMPAIGN_DIR/$CAMPAIGN_ID.json"
  [ -r "$file" ] || { log "cannot read campaign: $file"; return 1; }
  targets=$(jq -c 'first(.. | objects | .targets? // empty)' "$file") || return 1
  [ -n "$targets" ] || { log "no target in $file"; return 1; }

  # Accepted nodes, as "node_id hostname"
  nodes=$(ldap_query "ou=Accepted Inventories,ou=Inventories,cn=rudder-configuration" \
    "(nodeHostname=*)" nodeId nodeHostname |
    awk '/^nodeId: /{id=$2} /^nodeHostname: /{h=$2}
         /^$/{if (id != "" && h != "") print id, h; id=h=""}
         END{if (id != "" && h != "") print id, h}') || return 1
  [ -n "$nodes" ] || { log "no node found in LDAP"; return 1; }

  for side in include exclude; do
    while IFS= read -r t; do
      case "$t" in
        "") continue ;;
        special:all) ids=$(awk '{print $1}' <<<"$nodes") ;;
        special:*|policyServer:*) log "unsupported target: $t"; return 1 ;;
        *) ids=$(group_node_ids "${t#group:}") || { log "cannot read group: $t"; return 1; } ;;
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

  awk -v inc="$inc" -v exc="$exc" '
    BEGIN { n = split(inc, a, "\n"); for (k = 1; k <= n; k++) i[a[k]] = 1
            n = split(exc, b, "\n"); for (k = 1; k <= n; k++) e[b[k]] = 1 }
    ($1 in i) && !($1 in e) { print $2 }' <<<"$nodes"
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