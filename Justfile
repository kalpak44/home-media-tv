# home-media-tv: `just` alone lists the recipes.

tv := "tools/venv/bin/python -I tools/tv.py"
pkg := "tv.homemedia.client"
apk := "tv-client/build/home-media.apk"

default:
    @just --list --unsorted

# --- Setup ----------------------------------------------------------------------------

# Python ADB client, plus the JDK 17 and Android SDK pieces the TV build needs
setup:
    python3 -m venv tools/venv
    tools/venv/bin/pip install -q --no-cache-dir -r tools/requirements.txt
    brew list openjdk@17 >/dev/null 2>&1 || brew install openjdk@17
    @[ -f "${ANDROID_HOME:-$HOME/Library/Android/sdk}/platforms/android-34/android.jar" ] \
      || { brew list --cask android-commandlinetools >/dev/null 2>&1 || brew install --cask android-commandlinetools; \
           yes | JAVA_HOME=/opt/homebrew/opt/openjdk@17 sdkmanager --sdk_root=/opt/homebrew/share/android-commandlinetools \
             "platforms;android-34" "build-tools;34.0.0" >/dev/null; }
    @echo "Ready. Next: just find-tv"

# Scan the LAN for a TV with network ADB and remember it
find-tv:
    tools/find-tv.sh

# Model, Android version, display, memory and HDMI modes of the TV
probe:
    {{tv}} --probe

# --- TV client ------------------------------------------------------------------------

# Re-render the TV banner from tv-client/art/banner.svg (needs rsvg-convert)
banner:
    rsvg-convert -w 640 -h 360 tv-client/art/banner.svg -o tv-client/res/drawable-xhdpi/banner.png

# Build the APK; server defaults come from tv-client/.env, the environment or Vault
build:
    tv-client/build.sh

# Build, install over the current copy (data kept) and open the app
install: build
    {{tv}} --install {{apk}}
    just run

# Open the app on the TV
run:
    {{tv}} am start -n {{pkg}}/.MainActivity

# Force-stop the app
stop:
    {{tv}} am force-stop {{pkg}}

# Stop and reopen, e.g. after changing the server
restart: stop run

# Wipe the app's data: Settings, resume points, last folder
reset:
    {{tv}} pm clear {{pkg}}

# Remove the app; needed once when reinstalling a build signed by another checkout
uninstall:
    {{tv}} pm uninstall {{pkg}}

# Stream the app's log, crashes and the media stack's verdicts (Ctrl-C to stop); or pass filters
logs *filters:
    {{tv}} --logcat {{filters}}

# Screenshot the TV into shots/<name>.png and print the path
shot name="tv":
    @mkdir -p shots
    {{tv}} --shot shots/{{name}}.png

# Press remote keys: up down left right ok back home menu play rew ff, or a keycode
key +keys:
    {{tv}} --key {{keys}}

# Type into the focused field on the TV (opens no keyboard; focus the field first)
type text:
    {{tv}} input text "$(printf %s '{{text}}' | sed 's/ /%s/g')"

# Any shell command on the TV
shell *cmd:
    {{tv}} {{cmd}}

# Which hardware decoders the TV has, to judge what will play natively
codecs:
    {{tv}} "dumpsys media.player 2>/dev/null | grep -iE 'decoder|codec' | head -40; ls /system/etc/media_codecs*.xml"

# --- Media server ---------------------------------------------------------------------

# Run the server from source, writable, against a folder (default: media-server/sample)
server dir="media-server/sample" port="8090":
    cd media-server && MEDIA_ROOT="$(cd .. && cd '{{dir}}' && pwd)" LISTEN=":{{port}}" MEDIA_WRITE=1 go run .

# Vet and test the server
server-test:
    cd media-server && gofmt -l . | (! grep .) && go vet ./... && go test ./...

# Build and run the server image as it ships, with its memory and CPU limits
server-docker dir="./sample":
    cd media-server && MEDIA_DIR="{{dir}}" docker compose up --build

# Fill media-server/sample with a playable clip, photos and a 500-file folder for paging
sample:
    #!/usr/bin/env bash
    set -euo pipefail
    d=media-server/sample
    mkdir -p "$d/Movies" "$d/Photos" "$d/Big folder" "$d/Music"
    [ -f "$d/Movies/Test pattern 4K.mp4" ] || ffmpeg -loglevel error -f lavfi -i testsrc2=size=3840x2160:rate=30 \
      -f lavfi -i sine=frequency=440 -t 90 -c:v libx264 -pix_fmt yuv420p -preset veryfast -c:a aac \
      "$d/Movies/Test pattern 4K.mp4"
    [ -f "$d/Movies/Test pattern 1080p.mkv" ] || ffmpeg -loglevel error -f lavfi -i smptebars=size=1920x1080:rate=25 \
      -f lavfi -i sine=frequency=880 -t 600 -c:v libx264 -pix_fmt yuv420p -preset ultrafast -c:a aac \
      "$d/Movies/Test pattern 1080p.mkv"
    [ -f "$d/Music/Tone.mp3" ] || ffmpeg -loglevel error -f lavfi -i sine=frequency=330 -t 120 "$d/Music/Tone.mp3"
    for c in red orange green blue purple; do
      [ -f "$d/Photos/$c.jpg" ] || ffmpeg -loglevel error -f lavfi -i "color=c=$c:size=3000x2000" -frames:v 1 "$d/Photos/$c.jpg"
    done
    for i in $(seq 1 500); do : > "$d/Big folder/Episode $i.mkv"; done
    echo "Sample media in $d"

# Call the server's API, e.g. `just api /Movies` (MEDIA_URL, MEDIA_TOKEN from the env)
api path="/":
    curl -fsS ${MEDIA_TOKEN:+-H "Authorization: Bearer $MEDIA_TOKEN"} \
      "${MEDIA_URL:-http://localhost:8090}/api/list?path=$(python3 -c 'import sys,urllib.parse;print(urllib.parse.quote(sys.argv[1]))' '{{path}}')&limit=20" | jq .
