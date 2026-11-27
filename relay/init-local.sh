#!/bin/sh
set -eu
cd "$(dirname "$0")"
mkdir -p artifacts
if [ -e .env.relay ]; then
    printf '%s\n' 'Existing .env.relay kept.'
else
    umask 077
    desktop_token="$(openssl rand -hex 32)"
    phone_token="$(openssl rand -hex 32)"
    download_token="$(openssl rand -hex 32)"
    set -C
    {
        printf 'RELAY_DESKTOP_TOKEN=%s\n' "$desktop_token"
        printf 'RELAY_PHONE_TOKEN=%s\n' "$phone_token"
        printf 'RELAY_DOWNLOAD_TOKEN=%s\n' "$download_token"
    } > .env.relay
    printf '%s\n' 'Created .env.relay with separate desktop, phone and download tokens.'
fi

if command -v ip >/dev/null 2>&1; then
    addresses="$(ip -4 addr show scope global 2>/dev/null | awk '/inet / { sub(/\/.*/, "", $2); print $2 }')"
else
    addresses="$(hostname -I 2>/dev/null || true)"
fi
port="${RELAY_PORT:-18765}"
case "$port" in ''|*[!0-9]*) port=18765 ;; esac
for address in $addresses; do
    if printf '%s\n' "$address" | awk -F. 'NF == 4 &&
        ($1 == 10 || ($1 == 172 && $2 >= 16 && $2 <= 31) ||
        ($1 == 192 && $2 == 168) || ($1 == 100 && $2 >= 64 && $2 <= 127)) { found=1 } END { exit !found }'; then
        printf 'LAN relay origin: ws://%s:%s\n' "$address" "$port"
        printf 'Set RELAY_BIND_IP=%s in the Compose environment to listen on this LAN interface.\n' "$address"
        break
    fi
done
