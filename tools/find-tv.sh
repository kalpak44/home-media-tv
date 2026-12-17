#!/usr/bin/env bash
# Finds Android TVs with network ADB open on this /24 and saves the first to tools/.tv_host.
set -uo pipefail
cd "$(dirname "$0")"
ip=$(ipconfig getifaddr en0 2>/dev/null || ipconfig getifaddr en1 2>/dev/null || hostname -I | awk '{print $1}')
[ -n "$ip" ] || { echo "No LAN address on this machine." >&2; exit 1; }
net=${ip%.*}
echo "Scanning $net.0/24 for ADB on 5555 …"
found=$(for i in $(seq 1 254); do (nc -z -G 1 -w 1 "$net.$i" 5555 2>/dev/null && echo "$net.$i") & done; wait)
found=$(echo "$found" | sed '/^$/d' | sort -t. -k4 -n)
[ -n "$found" ] || { echo "None. On the TV: Developer options → USB debugging (or Network debugging)." >&2; exit 1; }
echo "ADB open on: $(echo $found)"
echo "$found" | head -1 > .tv_host
echo "Saved $(cat .tv_host) to tools/.tv_host"
