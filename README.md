# home-media-tv

Serves the home server's downloads to the TV: a small read-only media server and an Android TV
client styled after the [tv-home](../tv-home) launcher.

| Path | What it is |
|---|---|
| [media-server/](media-server/) | Go, standard library only, on `scratch` (about 9 MB, under 64 MB of memory). Paged listings, Range streaming, image thumbnails |
| [tv-client/](tv-client/) | Plain Android, no Gradle or AndroidX. Folder browser, 4K player with resume, photo viewer, server Settings |
| [tools/](tools/) | ADB over Wi-Fi without the `adb` binary, which macOS blocks on the LAN |

## Develop

```bash
just setup            # ADB client, JDK 17, Android SDK
just find-tv          # or reuse ../tv-home's pairing automatically
just sample && just server      # sample media served on :8090
HMTV_SERVER=http://$(ipconfig getifaddr en0):8090 just install
just logs             # app log, crashes, player errors
just shot browse      # screenshot into shots/
```

`just` alone lists every recipe: remote keys, typing, codecs, API calls, the server image.

## Media server API

| Endpoint | Returns |
|---|---|
| `GET /api/list?path=/x&sort=name\|date\|size&offset=0&limit=60&reach=/x/y&hidden=1&type=video\|image\|audio` | `{path, total, dirs, offset, items[]}`, folders first, natural order; `reach` extends the page to include that path |
| `GET /api/raw?path=/x/y.mkv` | The file, with Range support for seeking |
| `GET /api/thumb?path=/x/y.jpg` | A 480-pixel-wide JPEG |
| `GET /api/tracks?path=/x/y.mkv` | A Matroska file's audio and subtitle tracks with their own names, languages and codecs, in player order |
| `GET /api/health` | `{ok, version}`, never needs the token |
| `POST /api/rotate?path=/x.jpg&dir=cw\|ccw` | Turns a JPEG by its EXIF orientation: lossless, usually two bytes in place |
| `POST /api/trash?path=/x.jpg` | Moves a file or folder into `/.trash`, which listings never show |
| `POST /api/rename?path=/x/a.mkv&name=b.mkv` | Renames within the same folder; 409 when the name is taken |
| `GET /api/trash` | `{files, bytes, keepDays, writable}` |
| `DELETE /api/trash` | Empties the trash now |

With `MEDIA_TOKEN` set, every endpoint but health needs `Authorization: Bearer <token>` or
`?token=<token>`. The write endpoints answer 403 unless `MEDIA_WRITE=1` (and the media is
mounted read-write); the trash empties files older than `MEDIA_TRASH_DAYS` (30) hourly. It runs on the Docker host as the `media` Portainer stack, published by CI as
`ghcr.io/kalpak44/home-media-tv-server:<short sha>`.

## TV remote

| Where | Key | Does |
|---|---|---|
| Browser | OK / Back | Open / up a folder |
| Browser | Menu | Open the file in another installed player |
| Browser | Channel or Page ± | Ten rows at a time |
| Browser | Hold OK (or Menu) | Ring of actions: ↑ filter the folder to videos, photos or music, ← rename, → info (EXIF, codec, duration, a frame), ↓ delete (OK twice) |
| Player | OK | Play / pause |
| Player | Left / Right | Seek 10 s, then 30 s and 60 s while held |
| Player | Down | Focus the progress bar: Left/Right move, OK jumps |
| Player | Up, or hold OK | Ring: audio and subtitles (each its own list, with the tracks' own names), start over, next, another app |
| Player | OK on Up next | Play the next video in the folder now; Back stops |
| Photos | Left / Right | Previous / next photo |
| Photos | Hold OK (or Menu) | Ring of actions: ← rotate left, → rotate right, ↓ delete (OK twice) |

## Credits

The TV client's backdrop is *Cirrus front over Austnesfjorden, Lofoten* by Ximonic (Simo
Räsänen), CC BY-SA 3.0, via
[Wikimedia Commons](https://commons.wikimedia.org/wiki/File%3ACirrus_front_over_Austnesfjorden%2C_Austv%C3%A5g%C3%B8ya%2C_Lofoten%2C_Norway%2C_2015_April.jpg).
`tools/tv.py` is adapted from tv-home's (MIT, Copyright (c) 2026 Mihir Gupta).
