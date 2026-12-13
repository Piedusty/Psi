<div align="center">
  <img src="https://github.com/user-attachments/assets/f4979419-de66-401f-b69b-6ec9ae59bc33" alt="Psi Logo" width="96" height="96" />
  <h1>Psi (ψ)</h1>
  <p><strong>A fast, unified Anime, Manhwa, Manga &amp; Manhua streaming and reading platform for Web and Android.</strong></p>

  <p>
    <a href="./dist/Psi.apk">
      <img src="https://img.shields.io/badge/Download-Android%20APK-ff7722?style=for-the-badge&logo=android&logoColor=white" alt="Download Android APK" />
    </a>
    <img src="https://img.shields.io/badge/Java-17%2B-orange?style=for-the-badge&logo=openjdk&logoColor=white" alt="Java 17+" />
    <img src="https://img.shields.io/badge/Android-8.0%2B%20(API%2026)-3ddc84?style=for-the-badge&logo=android&logoColor=white" alt="Android 8.0+" />
  </p>
</div>

---

## Preview

https://github.com/user-attachments/assets/79fd9221-5401-4817-8044-63f17d195ece

### Themes — Yotsuba Dark &amp; Yotsuba Light

<table>
  <tr>
    <td align="center"><strong>Yotsuba Dark</strong></td>
    <td align="center"><strong>Yotsuba Light</strong></td>
  </tr>
  <tr>
    <td>
      <img width="1352" height="632" alt="Psi Yotsuba Dark Theme" src="https://github.com/user-attachments/assets/4a883454-7c09-4c7c-999f-dd15038ec4fb" />
    </td>
    <td>
      <img width="1352" height="633" alt="Psi Yotsuba Light Theme" src="https://github.com/user-attachments/assets/94d7196e-f61c-49b3-a159-818e74055a99" />
    </td>
  </tr>
</table>

---

## Features

- **Anime Streaming &amp; Offline Downloads** — Adaptive HLS playback (`hls.js`), Subtitled &amp; Dubbed audio track switching, quality/mirror selector, +85s intro skip, Theater mode, and local episode downloads for offline viewing.
- **Manhwa, Manga &amp; Manhua Reader** — Multi-server catalog with long-strip webtoon mode and paged (`LTR` / `RTL`) manga mode, scanlation group filtering &amp; chapter group locking, double-tap immersive HUD, auto-scroll autoplay, and reader appearance controls (width, strip margin, dim, greyscale).
- **Live Scoped Search Suggestions** — Instant as-you-type autocomplete filtered dynamically by `All`, `Anime`, `Manhwa`, `Manga`, or `Manhua`.
- **Library &amp; Release Radar** — Synced *Continue Watching &amp; Reading* history, bookmarks with one-click removal, offline download manager, and upcoming episode countdowns.
- **Responsive Across All Screens** — Full desktop top navigation and thumb-friendly mobile bottom icon dock with Yotsuba Dark &amp; Light themes.
- **Zero-Dependency Backend + Standalone Android App** — Pure Java 17 embedded HTTP server shared between Desktop and Android (`API 26+`), requiring no Node.js or Python runtime.

---

## Download Android App

- **Direct APK**: [**Download Psi.apk**](./dist/Psi.apk) *(Android 8.0+ / API 26+, self-contained with embedded local server)*
  1. Download `dist/Psi.apk` onto your Android device.
  2. Open the APK and allow **Install unknown apps** if prompted.
  3. Launch **Psi** — the local server starts automatically inside the app.

---

## Running on Desktop

**Requirements:** Java 17 or newer (`javac` &amp; `java`).

```powershell
# Windows
.\start.ps1
# or double-click start.bat
```

Manual compile &amp; run:

```bash
javac -encoding UTF-8 --release 17 -d out src/*.java
java -cp out AniCliWebServer 4862
```

Then open [http://127.0.0.1:4862](http://127.0.0.1:4862) in your browser.

---

## Building the Android APK

`build-apk.ps1` compiles the shared Java backend (`src/*.java`), Android wrapper (`android/src/...`), and frontend (`public/*`) using the JDK 17+ compiler and Android SDK build-tools (`aapt2`, `d8`, `zipalign`, `apksigner`):

```powershell
powershell -ExecutionPolicy Bypass -File .\build-apk.ps1
```

The signed package is written to `dist/Psi.apk`.

---

## Project Structure

```text
Psi/
├── src/             # Pure-Java HTTP server, media & metadata clients, download manager
├── public/          # Responsive HTML/CSS/JS frontend, Yotsuba themes, hls.min.js
├── android/         # Android WebView launcher Activity, adaptive icon, manifest & resources
├── dist/Psi.apk     # Signed standalone Android APK
├── build-apk.ps1    # Android APK build & signing script
├── start.ps1        # Desktop launcher (PowerShell)
└── start.bat        # Desktop launcher (Batch)
```
