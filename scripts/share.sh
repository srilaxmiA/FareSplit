#!/bin/sh
# Give the running FareSplit app a temporary public address through a Cloudflare quick tunnel.
# Start the app first (./mvnw spring-boot:run), then run:  sh scripts/share.sh
# Open the printed address on the presenting laptop: the home page then shows a QR code for it.
# The address changes on every start and stops working when you press Ctrl+C.
# Anyone with the address can run searches on your API keys, so close it after the demo.
PORT="${1:-8080}"
CF="$(command -v cloudflared || echo "$HOME/.local/bin/cloudflared")"
[ -x "$CF" ] || { echo "cloudflared not found. Get it from https://github.com/cloudflare/cloudflared/releases"; exit 1; }
curl -s -o /dev/null -m 3 "http://localhost:$PORT/app.html" || { echo "Nothing is running on port $PORT. Start the app first."; exit 1; }
exec "$CF" tunnel --no-autoupdate --url "http://localhost:$PORT"
