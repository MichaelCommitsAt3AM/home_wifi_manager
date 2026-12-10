#!/usr/bin/env bash
# One-step phone setup: expose the backend on your tailnet over HTTPS (if it is not yet),
# then print a one-time pairing code and a QR code containing the server address.
#
# Run on the server, in this backend/ directory (works over SSH on a headless server):
#   ./pair.sh                 # code valid for 10 minutes
#   ./pair.sh --minutes 30    # longer validity (1-60)
#   ./pair.sh --no-qr         # code and address only
#   ./pair.sh --print-url     # only show the HTTPS address; no code is created
set -euo pipefail
cd "$(dirname "$0")"

HTTPS_PORT="${HTTPS_PORT:-8443}"                 # tailnet port phones connect to
BACKEND="${BACKEND:-http://127.0.0.1:18765}"     # where compose.yaml publishes the backend
print_url=0
pair_args=()
while [ $# -gt 0 ]; do
  case "$1" in
    --print-url) print_url=1 ;;
    --no-qr) pair_args+=(--no-qr) ;;
    --minutes) [ $# -ge 2 ] || { echo "--minutes needs a number" >&2; exit 2; }; pair_args+=(--minutes "$2"); shift ;;
    -h|--help) sed -n '2,9p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) echo "Unknown option: $1 (see ./pair.sh --help)" >&2; exit 2 ;;
  esac
  shift
done

fail() { echo "Error: $*" >&2; exit 1; }
command -v tailscale >/dev/null || fail "Tailscale is not installed. See https://tailscale.com/download/linux"
command -v python3 >/dev/null || fail "python3 is required to read Tailscale's status."
command -v docker >/dev/null || fail "Docker is not installed."

state=$(tailscale status --json 2>/dev/null | python3 -c 'import json,sys; print(json.load(sys.stdin).get("BackendState",""))' || true)
[ "$state" = "Running" ] || fail "Tailscale is not connected on this server (state: ${state:-unknown}). Run: sudo tailscale up"

# HTTPS address of an existing Serve entry that forwards to the backend, if any.
find_url() {
  tailscale serve status --json 2>/dev/null | BACKEND="$BACKEND" python3 -c '
import json, os, sys
try:
    web = json.load(sys.stdin).get("Web") or {}
except ValueError:
    web = {}
for hostport, conf in web.items():
    for handler in (conf.get("Handlers") or {}).values():
        if handler.get("Proxy", "").rstrip("/") == os.environ["BACKEND"].rstrip("/"):
            host, _, port = hostport.rpartition(":")
            print(f"https://{host}/" if port == "443" else f"https://{hostport}/")
            sys.exit()
'
}

url=$(find_url)
if [ -z "$url" ]; then
  echo "Exposing the backend on your tailnet: tailscale serve --bg --https=$HTTPS_PORT $BACKEND"
  echo "(tailnet only; nothing is opened to the internet)"
  if ! tailscale serve --bg --https="$HTTPS_PORT" "$BACKEND" >/dev/null 2>&1; then
    sudo tailscale serve --bg --https="$HTTPS_PORT" "$BACKEND" >/dev/null \
      || fail "Could not set up Tailscale Serve. If Tailscale printed a link to enable HTTPS, open it, then run ./pair.sh again."
  fi
  url=$(find_url)
  [ -n "$url" ] || fail "Tailscale Serve did not report the new address. Check: tailscale serve status"
fi

if [ "$print_url" = 1 ]; then
  echo "$url"
  exit 0
fi

[ -n "$(docker compose ps --status running -q backend 2>/dev/null)" ] \
  || fail "The backend container is not running. Start it with: docker compose up -d --build"

exec docker compose exec backend python -m app.pair --url "$url" "${pair_args[@]}"
