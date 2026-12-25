#!/usr/bin/env bash
# Looks for private data in files before they leave this computer.
#
#   tools/private-check.sh --staged          what the next commit would contain
#   tools/private-check.sh --objects         git objects, ids on standard input (used by the pre-push hook)
#   tools/private-check.sh --dir <folder>    every file in a folder, such as an unpacked installer
#   EXPLAIN=1 in front                       also lists which settings are compared and which are not
#
# Two kinds of check:
#   1. Shapes: private keys, webhook addresses, API tokens, file names such as .env or *.key.
#   2. The farm's real values: every setting, access code, token, key and order number in the live folder, plus
#      your git e-mail. It is found through BAMBUFARM_PROD or prod-path.txt, like deploy.ps1 does.
#
# A finding names the setting and the file, never the value. The values stay in memory: they are not written to
# disk or printed. Exit: 0 clean, 1 something private found, 2 the check itself could not run.
set -uo pipefail
export LC_ALL=C
root="$(cd "$(dirname "$0")/.." && pwd)"
mode="${1:-}"; [[ "$mode" == --staged || "$mode" == --objects || "$mode" == --dir ]] || { sed -n '2,9p' "$0"; exit 2; }
work="$(mktemp -d)" || exit 2; trap 'rm -rf "$work"' EXIT
# The hooks run with GIT_DIR and GIT_INDEX_FILE set by git, which is what the calls below need.

# ---- what to look at ----
case "$mode" in
  --dir) target="$(cd "${2:?folder}" && pwd)" || exit 2 ;;
  --staged)
    target="$work/files"; mkdir "$target"
    git -c core.autocrlf=false -c core.quotepath=off diff --cached --name-only -z --diff-filter=d > "$work/list" || exit 2
    git -c core.autocrlf=false checkout-index -z --stdin --prefix="$target/" < "$work/list" || exit 2 ;;
  --objects)
    target="$work/files"; mkdir "$target"
    # "<id> <path>" lines from git rev-list --objects. Commit and tag messages count too.
    while read -r id path; do
      type="$(git cat-file -t "$id")" || exit 2
      [[ "$type" == tree ]] && continue
      d="$target/$id"; [[ "$type" == blob ]] && d="$target/$id/$path"
      mkdir -p "$(dirname "$d")" && git cat-file "$type" "$id" > "$d" || exit 2
    done ;;
esac
bad=0
show() { sed "s|^$target/||; s|^[0-9a-f]\{40\}/||"; }

# ---- 1. shapes ----
names="$(cd "$target" && find . -type f | grep -iE '/(\.env[^/]*|[^/]*\.(pem|key|crt|pfx|p12|jks|srl)|bambu-[a-z-]*\.json|printers\.(list|env)|mediamtx\.env|prod-path\.txt|private-words\.txt|application\.log[^/]*)$' | grep -vE '/example - |/jre/')"
[[ -n "$names" ]] && { echo "Private file:"; echo "$names" | show; bad=1; }
# Made-up codes such as 12345678 in the tests are skipped. Library classes that read keys hold the words "BEGIN PRIVATE KEY" themselves, so those files are skipped below.
shapes='-----BEGIN [A-Z ]*PRIVATE KEY-----.?$
discord(app)?\.com/api/webhooks/[0-9]{15,}/[A-Za-z0-9_-]{30,}
\b(ghp|gho|ghs|github_pat)_[A-Za-z0-9_]{30,}
\bsk-[A-Za-z0-9_-]{32,}
\bAKIA[0-9A-Z]{16}\b
\bEZ[AT]K[A-Za-z0-9]{40,}
\bshippo_(live|test)_[0-9a-f]{30,}
\beyJ[A-Za-z0-9_-]{15,}\.eyJ[A-Za-z0-9_-]{15,}\.
\b(PRD|SBX)-[0-9a-f]{12}-
([Aa]ccess|ACCESS)[_-]?([Cc]ode|CODE)[^A-Za-z0-9]{1,4}[0-9a-f]{8}\b'
hits="$(grep -rnaE -f <(echo "$shapes") "$target" --exclude=private-check.sh --exclude-dir=jre 2>/dev/null | grep -avE '12345678|98765432|87654321|11223344' | cut -d: -f1,2 | grep -avE '/(io|org)/[^:]*\.class:' | sort -u)"
[[ -n "$hits" ]] && { echo "Looks like a key, token or webhook:"; echo "$hits" | show; bad=1; }

# ---- 2. the farm's real values ----
prod="${BAMBUFARM_PROD:-}"
[[ -z "$prod" && -f "$root/prod-path.txt" ]] && prod="$(head -1 "$root/prod-path.txt" | tr -d '\r\357\273\277')"
if [[ -n "$prod" ]] && command -v cygpath >/dev/null; then prod="$(cygpath -u "$prod")"; fi
if [[ -z "$prod" || ! -f "$prod/data/.env" ]]; then
  echo "Can't compare with the farm's real settings: no data/.env in '${prod:-(no prod-path.txt or BAMBUFARM_PROD)}'."
  [[ $bad == 1 ]] && exit 1
  [[ "${BAMBUFARM_NO_FARM:-}" == 1 ]] && { echo "Shapes only (BAMBUFARM_NO_FARM=1): nothing found."; exit 0; }
  exit 2
fi

# Lines of "setting<TAB>value". Left out by name: settings whose value is public or the same on every farm.
harmless='(^|[._-])(model|prompt|format|enabled|timelapse|use-ams|currency[a-z-]*|interval|timeout|level|cron|theme|events|crop|types?|roles?|port|path|fallback-model|scopes?|marketplace[a-z-]*|site-id|history-file|mediamtx-api-user|hlsvariant)$|[.]names?$'
# Addresses that are the same on every farm: only a login inside them is private.
harmless_url='(mediamtx-api-url|mediamtx-rtsp-url|stream[.]url|usps[.]base-url)$'
settings_of() { tr -d '\r' < "$1" | grep -aE '^[[:space:]]*(- |export )?[A-Za-z0-9_."-]+[[:space:]]*[=:]' |
  sed -E "s/^[[:space:]]*(- |export )?//; s/^([A-Za-z0-9_.\"-]+)[[:space:]]*[=:][[:space:]]*/\1\t/; s/\t[\"'](.*)[\"']\$/\t\1/; s/[[:space:]]+#.*\$//"; }
collect() {
  local f
  # Old copies (.bak, update-backups) count: an access code in one of them is often still in use.
  while IFS= read -r f; do settings_of "$f"; done < <(find "$prod" -maxdepth 5 -type f \( -name '.env*' -o -name '*.env' -o -name '*.env.*' \) | sort -u)
  while IFS= read -r f; do settings_of "$f" | grep -aiE '^([a-z_]*(access_code|_host|_id|password|token|secret|fingerprint)|pass)'$'\t''|^source'$'\t''.*://'
  done < <(find "$prod" -maxdepth 5 -type f \( -name 'compose.y*ml*' -o -name 'mediamtx.yml*' \) | sort -u)
  # printers.list: every word on every line
  find "$prod" -maxdepth 5 -name 'printers.list*' -type f -exec cat {} + | tr -d '\r' | grep -v '^#' | tr -s ' \t,;|=' '\n' | grep -vE '^printer[0-9]+$' | sed 's/^/printers.list entry\t/'
  # certificates and keys, here and beside the code: every line of them
  find "$prod" "$root" -maxdepth 3 -type f \( -name '*.key*' -o -name '*.pem*' -o -name '*.crt*' \) -exec cat {} + | tr -d '\r' | grep -aE '^[A-Za-z0-9+/=]{40,}$' | sed 's/^/key or certificate line\t/'
  # the app's own data: logins, buyers, the pickup address, order numbers
  find "$prod/data" -maxdepth 1 -type f -name '*.json*' -exec cat {} + |
    grep -aoiE '"[a-z_]*(token|secret|password|buyer|customer|recipient|first_?name|last_?name|full_?name|email|street|phone|address|city|zip|postal|serial|access_?code|webhook|tracking|shop_?id|user_?id)[a-z_0-9]*"[[:space:]]*:[[:space:]]*"[^"]{4,}"' |
    sed -E 's/^"([^"]*)"[[:space:]]*:[[:space:]]*"(.*)"$/data file \1\t\2/'
  find "$prod/data" -maxdepth 1 -type f -name '*remember-me*' -exec cat {} + | grep -aoE '[A-Za-z0-9+/_=$.-]{20,}' | sed 's/^/remembered login\t/'
  find "$prod/data" -maxdepth 1 -type f -name '*.json*' -exec cat {} + |
    grep -aoE '\b[34][0-9]{9}\b|\b[0-9]{2}-[0-9]{5}-[0-9]{5}\b' | sed 's/^/order number\t/'
  # buyers named in the text of alerts and timelines: "New order #1 from Name: ..", "Etsy order #1 (Name)"
  find "$prod/data" -maxdepth 1 -type f -name '*.json*' -exec cat {} + |
    grep -aoE '(rder #?[0-9-]+ from |Received from |rder #?[0-9-]+ [(])[^:()"\\]+[:)]' |
    sed -E 's/^(rder #?[0-9-]+ from |Received from |rder #?[0-9-]+ [(])//; s/[:)]$//' | sort -u | sed 's/^/buyer in an alert\t/'
  git -C "$root" config --get-all user.email | grep -v 'noreply' | sed 's/^/git e-mail\t/'
  git -C "$root" config --get-all user.name | grep -vix -e claude -e TheBasedDoge | sed 's/^/git name\t/'
  [[ -n "${USERNAME:-}" ]] && printf 'Windows user folder\tUsers\\%s\n' "$USERNAME"
}
values="$(collect | awk -F'\t' -v harmless="$harmless" -v harmless_url="$harmless_url" -v skipped="$work/skipped" '
  # No {n,} in these patterns: some awks ignore it without saying so.
  function put(k, v,   ok) {
    if (v ~ /^[0-9]+$/) ok = length(v) >= 7
    else if (v ~ /^[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+$/) ok = v !~ /^(127|0)\./
    else ok = length(v) >= 6 && v !~ /^printer[0-9]+$/ && v !~ /^(disabled|enabled|localhost|[0-9.]+[smhd]?)$/
    if (!ok) { if (length(v) > 3 && v !~ /^(true|false|[0-9.]+[smhd]?)$/ || k ~ /(code|pass|secret|token|key)/) print k > skipped; return }
    if (!(v in seen)) { seen[v] = 1; print k "\t" v }
  }
  NF >= 2 {
    k = $1; v = substr($0, length($1) + 2)
    if (tolower(k) ~ harmless) { print k > skipped; next }
    same = tolower(k) ~ harmless_url
    if (!same) put(k, v)
    if (v ~ /@/ && v !~ /:\/\//) { m = v; sub(/@.*/, "", m); put(k " (before the @)", m) }
    if (v ~ /:\/\//) {                      # an address: also its host, its domain, and any login or long part in it
      u = v; sub(/^[a-z+]*:\/\//, "", u); h = u; sub(/[\/?].*/, "", h)
      if (h ~ /@/) { a = h; sub(/@.*/, "", a); n = split(a, p, ":"); for (i = 1; i <= n; i++) put(k " (login)", p[i]); sub(/.*@/, "", h) }
      sub(/:[0-9]+$/, "", h)
      if (!same && h !~ /(discord|etsy|ebay|shippo|goshippo|easypost|github|google|usps|bambulab)[a-z]*\.com$/) {
        put(k " (host)", h); n = split(h, p, "."); if (n > 2 && h ~ /[a-z]$/) put(k " (domain)", p[n-1] "." p[n]) }
      n = split(u, p, /[\/?&=]/); for (i = 2; i <= n; i++) if (length(p[i]) >= 16 && p[i] ~ /[0-9A-Z]/) put(k " (part)", p[i])
    }
  }')"
count="$(grep -c . <<< "$values")"
[[ "$count" -ge 5 ]] || { echo "Only $count values found in $prod: that can't be right, so nothing was compared."; exit 2; }

if [[ "${EXPLAIN:-}" == 1 ]]; then   # names only: what is compared, and what is left out as too short or not private
  echo "Compared:"; cut -f1 <<< "$values" | sort | uniq -c
  echo "Not compared:"; sort "$work/skipped" 2>/dev/null | uniq -c; echo
fi

# Every setting that was found is listed, with its first five places, so that a common one can't push out a rare one.
brief() { awk -F'\t' '{ if (++n[$1] <= 5) print; else more[$1]++ } END { for (k in more) print k "\t(and " more[k] " more places)" }' | sort; }

# grep -o prints "file:line:value"; awk swaps the value for the setting's name.
find_values() { grep -rnaoiFH -f <(cut -f2- <<< "$values") "$1" 2>/dev/null |
  awk 'NR == FNR { i = index($0, "\t"); name[tolower(substr($0, i + 1))] = substr($0, 1, i - 1); next }
    { r = $0; f = r; sub(/:[0-9]+:.*/, "", f); r = substr(r, length(f) + 2); l = r; sub(/:.*/, "", l); v = tolower(substr(r, length(l) + 2))
      print (v in name ? name[v] : "a setting") "\t" f ":" l }' <(printf '%s\n' "$values") - | sort -u; }
hits="$(find_values "$target" | sed "s|\t$target/|\t|; s|\t[0-9a-f]\{40\}/|\t|")"
if [[ -n "$hits" ]]; then echo "The farm's own values:"; brief <<< "$hits"; bad=1; fi

# Windows programs also store text as two bytes per letter.
wide="$work/wide"
while IFS= read -r f; do
  d="$wide/${f#"$target"/}"; mkdir -p "$(dirname "$d")"; tr -d '\000' < "$f" > "$d"
done < <(find "$target" -type f \( -iname '*.exe' -o -iname '*.dll' -o -iname '*.ini' -o -iname '*.inc' -o -iname '*.reg' \))
if [[ -d "$wide" ]]; then
  hits="$(find_values "$wide" | sed "s|\t$wide/|\t|")"
  if [[ -n "$hits" ]]; then echo "The farm's own values, in a program:"; brief <<< "$hits"; bad=1; fi
fi

[[ $bad == 0 ]] && echo "Nothing private found (compared with $count real values from the farm)."
exit $bad
