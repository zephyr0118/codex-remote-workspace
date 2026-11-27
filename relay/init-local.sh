#!/bin/sh
set -eu
cd "$(dirname "$0")"
mkdir -p artifacts
if [ -e .env.relay ]; then
    printf '%s\n' 'Existing .env.relay kept.'
    exit 0
fi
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
