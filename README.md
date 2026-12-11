# 5D Downloader

YouTube (and many other sites) downloader with a 3D/4D/5D animated UI. Two ways to use it:

* **Phone app (Android 7.0+, any CPU)**: yt-dlp, ffmpeg and aria2c run *on the phone*, no server needed.
  Share a link to the app, pick quality (real sizes shown), saved in `Downloads/5D-Downloader`.
* **PC version**: `pip install -r requirements.txt && python webapp.py`, open `http://localhost:8000`
  (same UI, `www/index.html`). Works in GitHub Codespaces too.

## Features

| | |
|---|---|
| **Exact quality + size** | Every quality chip shows the real size of the video + audio streams that will be downloaded, e.g. `720p · H.264 · 30fps · 19.1 MB + audio AAC 130k · 3.1 MB`. Sizes shown with `≈` are estimates. What you see is what you get: the app sends the exact stream ids it showed to the engine. |
| **Video** | Resolution chips (only those the video really has), container `mp4 / mkv / webm / original`. mp4 prefers H.264 + AAC (plays everywhere); mkv/webm/original can give Opus audio (~160k). |
| **Audio** | `mp3 / m4a / opus / ogg / flac / wav / original`, plus bitrate chips (never above the source bitrate), each with its size. |
| **Live progress** | One overall percentage across video + audio + merge, with `downloaded / total`, speed and ETA. Never goes backwards. Preparing / merging / saving are shown as their own stages. |
| **Fast start** | The video is read only once. Download and Watch reuse that data (cached 20 min), so they start in about a second instead of reading the video again. |
| **Fast save** | The last step (work folder → `Downloads/5D-Downloader`) used to copy in tiny 64 KB writes, one file after another. Now files are moved in 8 MB pieces (kernel-assisted when the phone allows it), up to 3 files at once, and finished files are saved **while the rest of a playlist / link list is still downloading**. Failed background saves are retried at the end; a half-written file is never left behind. |
| **Speed** | A download starts from the links the fetch step already found (no second YouTube extraction). aria2c now really uses 16 connections per file (the library was silently overriding our settings). Python is warmed up at launch, caption lists nobody needs are skipped, and a title shows on the fetch screen immediately. |
| **Cookies that stay** | The cookies.txt you add is saved on the phone and used automatically (before, it was forgotten at every restart, which is why playlists said “cookies not uploaded”). ◍ shows the state and can remove it. |
| **Fewer bot checks** | YouTube starts are spaced out, at most 3–4 yt-dlp processes run at once across all downloads, and a “confirm you’re not a bot” answer triggers a cool-down and retry instead of failing the item. |
| **Cover art** | mp3 / m4a get tags and cover art embedded (switches itself off if embedding fails). |
| **Downloads dock** | Download no longer blocks the screen: it adds a job to the dock and you can paste the next link right away. Each job has its own progress, PAUSE / RESUME, CANCEL (tap twice), a DETAILS view (speed graph, per-file rows) and Open / Share buttons when it is saved. Jobs reappear after the page reloads. |
| **Parallel workers** | Several links, or the selected items of a playlist, download side by side (up to 3 yt-dlp workers, each multi-connection). The playlist list read while probing is reused, so there is no second fetch. One failed item no longer stops the rest. |
| **Big lists** | Compact list with thumbnails + duration, a search box, ALL / NONE, and a ▶ button on every row to watch that item. |
| **Watch player** | Quality menu, audio language / track menu, captions (YouTube captions or your own .srt/.vtt), speed, seek. Video and audio are separate streams that are kept in sync. |
| **Many links / playlists** | Paste several links (up to 20) or a playlist. Each video is read in parallel; for playlists the sizes start as estimates and are replaced by exact sizes in the background (first 30 selected videos). |
| **Multi-connection downloads** | Android uses aria2c (16 connections). Pause / resume / cancel, keeps running in the background (notification). |
| **Spotify** | Track / album / playlist links: the track list is read from Spotify and each song is found and downloaded as audio from YouTube (Spotify audio itself is DRM-protected). |
| **Layout** | Buttons never overlap: screens scroll when there is a lot to show, and the hover "magnet" effect is tiny and mouse-only. |


## Build 11 — "any website" fixes
| Area | What changed |
|---|---|
| **Fetch (other websites)** | If yt-dlp cannot read a link the app now tries, in order: **page scan** (video files, `og:video`, `<video>/<source>`, **HLS `.m3u8` / DASH `.mpd` streams** hidden in scripts, one level of **iframes**) → yt-dlp's **generic extractor only** → a **hidden browser** that loads the page, presses play and records the video / stream requests it makes. The page is sent along as `Referer` (many CDNs return 403 without it). `list=` only means "playlist" on YouTube now. |
| **"Requested format is not available"** | The format selector now always ends in something that matches whatever the site has; format ids with `( ) [ ] , /` or spaces (which made yt-dlp reject the whole selector) are no longer sent; a failed selector is retried once with the most flexible one. Sites that report no codec / no height (plain `<video>` pages, HLS) are classified correctly instead of as "audio only". |
| **Watch without downloading** | The stream-token store used to be wiped (`clear()`) after 40–60 entries, killing the video that was playing → now a bounded LRU. Redirects (http→https), media types, `Range` and `Referer` are handled; an expired link answers "gone" so the player refreshes itself. **HLS** plays through hls.js via an in-app proxy that rewrites playlists (headers, keys, segments). When something fails the player tries: another link → refreshed links → a lower quality → shows the real reason. A failing separate audio stream falls back to a single file with sound. Info cache is 20 min (was unlimited, so stale links). |
| **Download** | Direct files: HTML "error pages" are no longer saved as `.mp4`, servers that reject Range probes are retried, endless reconnect loops are capped. The yt-dlp updater no longer starts while a fetch / watch is running. |
| **PC version** | Same fallbacks (generic extractor, page scan, iframes, HLS), relaxed selector, and a download that produced no file is now reported as an error instead of "complete". |

New file `www/hls.min.js` (hls.js 1.5.17) ships with the UI update; `android/.../PageScan.kt` holds the page-scan / HLS-rewrite logic.


## Build 12 — browser, smoothness, ads
- **🌐 Built-in browser** (button in the top bar; also offered when a link cannot be read). Browse any site, play the video: a bar at the bottom shows *"N videos detected"* with a **Download** button → pick the video → pick the quality (sizes shown) → the normal download engine. Pop-up / ad-network requests are blocked, the page's longest `<video>` is marked ★ (ads are short), and the browser's login cookies are used. File downloads started by a page (zip, apk, pdf, mp4 …) are taken over by the app (cookies + Referer kept).
- **Smoother UI:** the endless background/height animations on every running download (repainted every frame) are gone, progress bars move with GPU transforms, polling is lighter and pauses when the screen is off.
- **Streaming:** YouTube-style 10 MB range pieces (no throttling → no endless buffering), servers that ignore `Range` are handled by the app so seeking never restarts from 0, audio/video drift is corrected by nudging speed instead of seeking. **Changing quality keeps the sound playing and the last picture on screen and resumes at the same second; changing the audio track does not touch the video at all.**
- **Ads instead of the video:** scanned streams are probed and ranked by duration, files by size; short ones (ads / previews / pre-rolls) are dropped, ad-ish URLs are ignored.
- **Downloads:** all fragment threads go to a single download (`-N 16`), aria2c disk cache, lighter job updates. `http://` links now work (cleartext allowed).

## Which APK?
| File | For | Size |
|---|---|---|
| `5D-Downloader.apk` | **Universal.** Android 7.0+ and every CPU type (arm64, armv7, x86, x86_64). Use this if unsure. | ~150 MB |
| `5D-Downloader-arm64.apk` | Smaller build for most phones made since ~2017 (64-bit ARM). | ~50 MB |

* **Android 10+**: files are saved with MediaStore (no permission asked).
* **Android 7–9**: the app asks for storage permission once and saves to `Downloads/5D-Downloader`; if you refuse, files go to the app's own folder (`Android/data/com.ixrrohitt.fived/files/Download`).
* The UI runs in the system WebView; on Android 7–9 keep **Android System WebView / Chrome** updated from the Play Store.

## Install the phone app
1. Push this repo to GitHub (`main`). The **Actions** tab builds the APK (~5 min).
2. Open **Releases → 5D Downloader (latest)** on your phone, download **`5D-Downloader.apk`** (universal: works on every phone), install
   (allow "install unknown apps" for your browser once).
3. In YouTube: **Share → 5D Downloader**.

### "App not installed / package appears to be invalid"
The released APK is signed and valid, so this is almost always one of these:
1. **Incomplete download.** The APK is ~75 MB; the release page shows its exact size in bytes (and a `.sha256` file). Re-download on a stable connection and compare the size.
2. **An older copy signed with a different key** (e.g. built locally in Android Studio). Uninstall the old 5D Downloader once, then install. Saved files in `Downloads/5D-Downloader` are not deleted.
3. **Android 6 or older.** The app needs Android 7.0+ (API 24).
4. **Installer quirks on some custom ROMs / GSIs.** Builds are now signed with v1+v2+v3; also try opening the APK from a file manager instead of the browser download notification.
5. Open the APK from **Downloads**, not from inside a zip or a "preview".

## Updating (no reinstall needed for UI changes)
| What you changed | What to do | In the app |
|---|---|---|
| `www/index.html` (UI / script) | bump `"version"` in `version.json`, push | **⟳ → UPDATE NOW** |
| yt-dlp stopped working | nothing to push | **⟳ → UPDATE YT-DLP ENGINE** |
| anything in `android/` (Kotlin, manifest…) | bump `"apk_version"` in `version.json` (it is also used as the Android `versionCode`), push | Actions builds a new APK → **⟳ → NEW APP BUILD** |

`version.json` also has `min_apk`: the UI update is only offered to phones whose app build is at least that number (this UI needs build 9: the dock and the player talk to new engine calls).

If a pushed UI is broken, the app falls back to its bundled UI automatically after ~12 s
(or use **⟳ → reset to bundled UI**).

Note: UI-only updates are compatible with older APKs, but the live-progress fix lives in the Kotlin engine
(`Engine.kt`), so install the new APK to get it.

## PC version
```
pip install -r requirements.txt
python webapp.py          # http://localhost:8000   (PORT=9000 python webapp.py to change the port)
```
* Needs `ffmpeg` (installed automatically through `imageio-ffmpeg`).
* `USE_ARIA2=1` enables aria2c turbo mode for multi-file jobs if `aria2c` is installed. It is **off by default**
  because aria2c gives no live progress.
* The PC server has no pause / Watch (those buttons are hidden there).

## How it works (short)
1. **Probe**: yt-dlp reads the video once. The page analyses the format list and decides, per quality, which video + audio stream to use and their size.
2. **Download**: the engine gets the chosen stream ids (`video_id`, `audio_id`) and `expected_bytes`, falls back to a generic selector if those ids are not available, and reports progress from yt-dlp / aria2c output.
3. **Save**: merged / converted with ffmpeg, then moved to `Downloads/5D-Downloader` (phone) or `downloads/` (PC).

## Files
```
www/index.html   UI + stream/size analysis (shared by phone + PC)
version.json     update manifest (UI version + APK version)
webapp.py        PC server (yt-dlp Python API)
requirements.txt PC dependencies
android/         Kotlin app: WebView + Engine.kt (yt-dlp, aria2c, ffmpeg, progress, Watch)
.github/         GitHub Action that builds the APK
```
