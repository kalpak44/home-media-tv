#!/usr/bin/env bash
# Builds build/home-media.apk with the bare SDK tools; no Gradle, as the launcher does.
#
# The server the app opens with comes from HMTV_SERVER / HMTV_TOKEN, read from the environment,
# then tv-client/.env, then Vault (secret/home-media-tv-secrets). Unset is fine: the app then
# points at Settings, which also overrides whatever is baked in here.
set -euo pipefail
cd "$(dirname "$0")"

# build-tools 34's d8 crashes on classes from a newer javac, so JDK 17 wins when it's installed.
[ -d /opt/homebrew/opt/openjdk@17 ] && JAVA_HOME=/opt/homebrew/opt/openjdk@17
export JAVA_HOME="${JAVA_HOME:?set JAVA_HOME to a JDK 17}"
export PATH="$JAVA_HOME/bin:$PATH"
SDK="${ANDROID_HOME:-}"
for d in "$HOME/Library/Android/sdk" /opt/homebrew/share/android-commandlinetools; do
  [ -n "$SDK" ] || { [ -f "$d/platforms/android-34/android.jar" ] && SDK="$d"; }
done
[ -n "$SDK" ] || { echo "No Android SDK with platform 34; run \`just setup\`" >&2; exit 1; }
BT="$SDK/build-tools/34.0.0"
JAR="$SDK/platforms/android-34/android.jar"
B=build

if [ -f .env ]; then set -a; . ./.env; set +a; fi
if [ -z "${HMTV_SERVER:-}" ] && command -v vault >/dev/null && [ -n "${VAULT_ADDR:-}" ]; then
  if v=$(vault kv get -format=json secret/home-media-tv-secrets 2>/dev/null); then
    HMTV_SERVER=$(jq -r '.data.data["server-url"] // empty' <<<"$v")
    HMTV_TOKEN=$(jq -r '.data.data["media-token"] // empty' <<<"$v")
  fi
fi

rm -rf "$B" && mkdir -p "$B/gen" "$B/classes" "$B/dex" "$B/res-gen/values"
# Through Python so a token with & < ' or a leading @ survives as a literal string.
HMTV_SERVER="${HMTV_SERVER:-}" HMTV_TOKEN="${HMTV_TOKEN:-}" \
python3 -I - "$B/res-gen/values/server.xml" <<'EOF'
import os, sys
from xml.sax.saxutils import escape
def res(v):
    v = escape(v).replace("'", "\\'").replace('"', '\\"')
    return "\\" + v if v[:1] in ("@", "?") else v
keys = {"server_url": "HMTV_SERVER", "server_token": "HMTV_TOKEN"}
with open(sys.argv[1], "w") as f:
    f.write('<?xml version="1.0" encoding="utf-8"?>\n<resources>\n')
    for name, env in keys.items():
        f.write(f'    <string name="{name}" translatable="false">{res(os.environ[env])}</string>\n')
    f.write("</resources>\n")
EOF
echo "server: ${HMTV_SERVER:-<none, set it in Settings>}${HMTV_TOKEN:+ (with token)}"

"$BT/aapt2" compile --dir res -o "$B/res.zip"
"$BT/aapt2" compile --dir "$B/res-gen" -o "$B/res-gen.zip"
"$BT/aapt2" link -o "$B/base.apk" -I "$JAR" --manifest AndroidManifest.xml --java "$B/gen" \
  -A assets --min-sdk-version 26 --target-sdk-version 30 "$B/res.zip" "$B/res-gen.zip"
javac -nowarn -Xlint:-options --release 11 -classpath "$JAR" -d "$B/classes" \
  $(find src "$B/gen" -name '*.java')
"$BT/d8" --min-api 26 --lib "$JAR" --output "$B/dex" $(find "$B/classes" -name '*.class')
cp "$B/base.apk" "$B/unsigned.apk"
(cd "$B/dex" && zip -q -u ../unsigned.apk classes.dex)
"$BT/zipalign" -f 4 "$B/unsigned.apk" "$B/aligned.apk"
# One key per checkout; reinstalling over a build signed elsewhere needs `just uninstall` first.
[ -f debug.keystore ] || keytool -genkeypair -keystore debug.keystore -storepass android -keypass android \
  -alias homemedia -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=home-media-tv" >/dev/null 2>&1
"$BT/apksigner" sign --ks debug.keystore --ks-pass pass:android --out "$B/home-media.apk" "$B/aligned.apk"
echo "built $B/home-media.apk ($(wc -c < "$B/home-media.apk" | tr -d ' ') bytes)"
