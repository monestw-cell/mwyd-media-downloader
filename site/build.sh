#!/bin/sh
# Builds the MWYD download site (mwyd.vercel.app). Vercel runs this on every push to main.
# It copies the APKs of the MWYD release onto the site, so the buttons download from the
# site itself. If main has a new version whose GitHub release is still being built by CI,
# it waits for that release (up to 25 minutes), then falls back to the latest release.
set -eu
API="https://api.github.com/repos/monestw-cell/mwyd-media-downloader/releases"
rm -rf public && mkdir -p public/download public/img
cp index.html favicon.svg public/ && cp img/logo.svg public/img/

# Version on this commit, from app/build.gradle (e.g. 1.8.9.6)
G=../app/build.gradle
v() { sed -n "s/^def $1 = \([0-9]*\).*/\1/p" "$G" | head -n1; }
WANT="$(v versionMajor).$(v versionMinor).$(v versionPatch)"
B="$(v versionBuild)"; [ -n "$B" ] && [ "$B" -gt 0 ] && WANT="$WANT.$B"
echo "version on this commit: $WANT"

# Read the release from GitHub (writes rel.env)
read_release() {
  node --input-type=module - "$1" > rel.env <<'JS'
const url = process.argv[2];
const r = await fetch(url, { headers: { "User-Agent": "mwyd-site-build", "Accept": "application/vnd.github+json" } });
if (!r.ok) { console.error("GitHub API " + r.status + " " + url); process.exit(1); }
const j = await r.json();
const find = re => (j.assets || []).find(a => re.test(a.name));
const m = find(/arm64-v8a.*\.apk$/), o = find(/armeabi-v7a.*\.apk$/);
if (!m || !o) { console.error("release " + j.tag_name + " has no APKs yet"); process.exit(1); }
const mb = n => Math.round(n / 1048576);
console.log(`TAG=${j.tag_name}\nVER=${j.tag_name.replace(/^v/, "")}\nMODERN=${m.name}\nMSIZE=${m.size}\nMMB=${mb(m.size)}\nOLD=${o.name}\nOSIZE=${o.size}\nOMB=${mb(o.size)}`);
JS
}
i=0
until read_release "$API/tags/v$WANT"; do
  i=$((i+1)); if [ "$i" -ge 50 ]; then echo "release v$WANT not ready, using latest"; read_release "$API/latest"; break; fi
  echo "waiting for release v$WANT ($i)"; sleep 30
done
. ./rel.env
cat rel.env
[ "$MODERN" = "MWYD-$VER-modern-arm64-v8a-github.apk" ] && [ "$OLD" = "MWYD-$VER-old-armeabi-v7a-github.apk" ] || { echo "unexpected asset names"; exit 1; }

BASE="https://github.com/monestw-cell/mwyd-media-downloader/releases/download/$TAG"
fetch() { curl -fsSL --retry 4 --retry-delay 3 -o "public/download/$1" "$BASE/$1"; s=$(wc -c < "public/download/$1"); [ "$s" -eq "$2" ] || { echo "size mismatch $1: $s"; exit 1; }; echo "ok $1 $s"; }
fetch "$MODERN" "$MSIZE"
fetch "$OLD" "$OSIZE"
(cd public/download && sha256sum *.apk > SHA256SUMS.txt && cat SHA256SUMS.txt)

# Point the page at this release (index.html is written for 1.8.9.5)
P=public/index.html
sed -i "s/1\.8\.9\.5/$VER/g" "$P"
sed -i "s#id=\"sizeModern\">APK · [0-9]* MB#id=\"sizeModern\">APK · $MMB MB#; s#id=\"sizeOld\">APK · [0-9]* MB#id=\"sizeOld\">APK · $OMB MB#" "$P"
sed -i 's/الملف بينزل مباشرة من صفحة إصدارات GitHub\./الملف بينزل مباشرة من هالموقع./; s/The file downloads straight from the GitHub releases page\./The file downloads straight from this site./' "$P"
grep -q "/download/$MODERN" "$P" && grep -q "/download/$OLD" "$P" && grep -q "SERVED = \"$TAG\"" "$P" && grep -q 'هالموقع' "$P" || { echo "page check failed"; exit 1; }
rm -f rel.env
