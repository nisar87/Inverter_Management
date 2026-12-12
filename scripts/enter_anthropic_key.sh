#!/usr/bin/env bash
# Owner-only helper: type the Anthropic (Claude) API key on the SERVER. Nothing is echoed, printed, logged or put on a command line.
# It only STORES the key (file mode 0600). It does not turn on any AI feature and makes no request.
set -u
umask 077
D="${SOLAR_PRIVATE_DIR:-$HOME/solar-master-private}"
mkdir -p "$D" && chmod 700 "$D"
F="$D/anthropic.env"
if [ -e "$F" ]; then echo "A saved key already exists. Delete it yourself first if you want to replace it."; exit 1; fi
read -r -s -p "Anthropic API key (nothing will show as you type): " K; echo
read -r -s -p "Type it again to confirm: " K2; echo
if [ "$K" != "$K2" ]; then echo "The two entries did not match. Nothing saved."; exit 1; fi
if ! [[ "$K" =~ ^sk-ant-[[:graph:]]{20,300}$ ]]; then echo "That does not look like an Anthropic key (it starts with sk-ant-). Nothing saved."; exit 1; fi
T="$(mktemp "$D/.tmp.XXXXXX")"
printf 'ANTHROPIC_API_KEY=%s\n' "$K" > "$T"
chmod 600 "$T" && mv "$T" "$F" && sync
unset K K2
echo "Saved to $F (mode 600). Nothing was displayed and no request was made."
ls -l "$F" | awk '{print $1, $5" bytes"}'
