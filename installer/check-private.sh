#!/usr/bin/env bash
# Stops the build if anything that belongs to the farm's owner is in the files about to be packed.
# Looks at file names, and at the text inside the program files and inside the app's jar.
set -euo pipefail
stage="$1"; tmp="$(mktemp -d)"; trap 'rm -rf "$tmp"' EXIT; bad=0
unzip -q -o "$stage/app/bambu-web.jar" -d "$tmp/jar"
names="$(cd "$stage" && find . "$tmp/jar" -type f | grep -v "/jre/" | grep -i -E '(^|/)(\.env[^/]*|[^/]*\.(pem|key|pfx|p12|jks|log)|bambu-[a-z-]*\.json|printers\.(list|env)|prod-path\.txt|running\.json|settings\.json)$' || true)"
if [[ -n "$names" ]]; then echo "PRIVATE FILE NAMES:"; echo "$names"; bad=1; fi
# Libraries carry their own sample addresses and test keys, so only the app's own code and resources count.
# Own patterns (host names, e-mail, shop names) go in private-words.txt beside this script, which is neither packed nor in git.
patterns=(-e 'discord(app)?\.com/api/webhooks/[0-9]+' -e '-----BEGIN [A-Z ]*PRIVATE KEY' -e 'rtsps://bblp:[0-9A-Za-z]{8}@')
words="$(dirname "$0")/private-words.txt"
[[ -s "$words" ]] || echo "Note: no private-words.txt here, so host names, e-mail and shop names are not looked for."
if [[ -s "$words" ]]; then while IFS= read -r w; do [[ -n "$w" ]] && patterns+=(-e "$w"); done < "$words"; fi
own=("$stage/BambuFarm.exe")
while IFS= read -r d; do own+=("$d"); done < <(find "$tmp/jar" -maxdepth 1 -mindepth 1 \( -name 'META-INF' -o -name 'com' -o -name 'etsystudio' -o -name 'hms' -o -name 'application.properties' \))
hits="$(grep -r -a -o -i -E "${patterns[@]}" "${own[@]}" | sort | uniq -c | head -50 || true)"
if [[ -n "$hits" ]]; then echo "PRIVATE TEXT:"; echo "$hits"; bad=1; fi
[[ $bad == 0 ]] && echo "private-data check passed"
exit $bad
