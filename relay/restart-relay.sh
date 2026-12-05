#!/bin/bash
# Restart the House-Link relay.
# Place this file (and relay.py, token.txt, device-token.txt) in ~/house-link/
# on the server, then run: bash restart-relay.sh
cd ~/house-link || exit 1
OLD=$(pgrep -f 'python3 relay\.py' | grep -v $$ || true)
if [ -n "$OLD" ]; then kill $OLD 2>/dev/null; sleep 1; fi
setsid nohup python3 relay.py > relay.log 2>&1 < /dev/null &
sleep 2
curl -s http://127.0.0.1:18797/agent/v1/health -H "Authorization: Bearer $(cat token.txt)"
echo
pgrep -af 'python3 relay\.py'
