#!/bin/sh
# Starts nginx for the farm, and loads a certificate that was added on the app's Certificate page.
#
# The app writes certificate.pem (certificate, chain and key in one file) into the folder mounted at /farm-https. This
# script tests it with nginx and loads it. A file nginx refuses is ignored, and nginx goes on with the certificate it
# has. With no file there, or when the farm's own certificate file is newer, it uses the farm's own, which is the one
# reverse-proxy.conf names. So replacing cert.pem by hand still works, after "docker compose restart nginx".
#
# reverse-proxy.conf is never changed: nginx runs on a copy in the container that points to $live.
set -u
umask 077
added=/farm-https/certificate.pem
live=/etc/nginx/farm
rm -rf "$live"; mkdir -p "$live/conf.d"

say() { echo "farm certificate: $*" >&2; }
named() { sed -n "s/^[[:space:]]*$1[[:space:]]\{1,\}\([^;[:space:]]*\)[[:space:]]*;.*/\1/p" /etc/nginx/conf.d/*.conf | head -n 1; }

cert="$(named ssl_certificate)"
key="$(named ssl_certificate_key)"
if [ -z "$cert" ] || [ -z "$key" ]; then
    say "reverse-proxy.conf names no certificate, so there is nothing to look after"
    exec nginx -g 'daemon off;'
fi
for f in /etc/nginx/conf.d/*.conf; do
    sed -e "s|\(^[[:space:]]*ssl_certificate[[:space:]]\{1,\}\)$cert[[:space:]]*;|\1$live/cert.pem;|" \
        -e "s|\(^[[:space:]]*ssl_certificate_key[[:space:]]\{1,\}\)$key[[:space:]]*;|\1$live/key.pem;|" \
        "$f" > "$live/conf.d/$(basename "$f")"
done
sed "s|/etc/nginx/conf\.d/|$live/conf.d/|" /etc/nginx/nginx.conf > "$live/nginx.conf"

wanted() { if [ -s "$added" ] && ! [ "$cert" -nt "$added" ]; then echo added; else echo own; fi; }
state() { echo "$(wanted) $({ cksum < "$added"; } 2>/dev/null)"; }

name() { if [ "$1" = added ]; then echo "the one added in the app"; else echo "the farm's own"; fi; }

# use added|own: puts it in place if nginx accepts it.
use() {
    for f in cert key; do [ -f "$live/$f.pem" ] && cp "$live/$f.pem" "$live/$f.old"; done
    if [ "$1" = added ]; then cp "$added" "$live/cert.pem" && cp "$added" "$live/key.pem"
    else cp "$cert" "$live/cert.pem" && cp "$key" "$live/key.pem"; fi &&
        nginx -t -q -c "$live/nginx.conf" && { rm -f "$live"/*.old; return 0; }
    for f in cert key; do [ -f "$live/$f.old" ] && mv "$live/$f.old" "$live/$f.pem"; done
    return 1
}

watch() {
    seen="$1"
    while sleep 2; do
        now="$(state)"
        [ "$now" = "$seen" ] && continue
        seen="$now"
        if use "${now%% *}"; then
            nginx -c "$live/nginx.conf" -s reload && say "now using $(name "${now%% *}")"
        else
            say "nginx refused $(name "${now%% *}"), so nothing changed"
        fi
    done
}

start="$(state)"
if [ "${start%% *}" = added ] && use added; then say "starting with the one added in the app"
else use own || say "nginx has a problem with the farm's own certificate or with reverse-proxy.conf"; fi
watch "$start" &
exec nginx -c "$live/nginx.conf" -g 'daemon off;'
