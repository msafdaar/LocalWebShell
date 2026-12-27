# LocalWebShell (WebShell)

An Android shell app that turns any local folder containing `index.html` into a real embedded HTTP server on `http://127.0.0.1:<port>/` and renders it fullscreen by default.

## Key Features

- **Real Embedded HTTP/1.1 Server (`127.0.0.1`)** — No `file://` limitations! `<script type="module">`, `fetch()`, `XMLHttpRequest`, dynamic `import()`, CSS `@import`, Web Workers, `localStorage`, and `IndexedDB` all work like a real web server.
- **Zero CORS Issues** — Every response includes permissive CORS headers (`Access-Control-Allow-Origin: *`, `Cross-Origin-Resource-Policy: cross-origin`, `Access-Control-Allow-Methods`, `Access-Control-Allow-Headers`) and `OPTIONS` preflight requests return `204 No Content`.
- **Live Edits & Auto-Reload** — Every response disables caching (`Cache-Control: no-store`). An optional snapshot-based `FolderWatcher` detects edits, new files, and deletions (even from editors that do atomic rename-saves) and refreshes automatically — including the moment you switch back from your editor app.
- **Persistent Setup** — On first run, grants storage permission and lets you pick a folder. On every launch after that, WebShell immediately starts the server and renders `index.html` fullscreen.
- **Works Across Android 7–15 (API 24–35)** — Uses direct filesystem access when `MANAGE_EXTERNAL_STORAGE` (or legacy `READ_EXTERNAL_STORAGE`) is granted, and seamlessly falls back to Storage Access Framework (`ACTION_OPEN_DOCUMENT_TREE`) persisted URIs otherwise.
- **Full Static Server Features**:
  - Comprehensive MIME types (HTML, CSS, JS/MJS, JSON, SVG, PNG/WebP/AVIF, WOFF2/TTF, MP3/WAV/OGG, MP4/WebM, WASM, GLTF/GLB, PDF, etc.)
  - HTTP `Range` (`206 Partial Content`) support for smooth HTML5 audio/video seeking
  - Trailing-slash redirects for subdirectories and `index.html`/`index.htm` lookup
  - Optional SPA fallback routing (unknown extensionless routes → `index.html`)
  - Optional directory listing when a folder has no `index.html`
  - Strict path-traversal protection and RFC 3986 path decoding
- **Unobtrusive Shell Controls** — Small draggable floating menu button (edge-snapping, semi-transparent). Even if you hide it in settings, a **3-finger tap anywhere** always opens the server control sheet.
- **Stable Port** — Reuses the preferred port (default `8080`, falling back to `8081..8100`) so `localStorage`, `IndexedDB`, and cookies persist across restarts.

## Project Structure

- `app/src/main/java/com/webshell/app/LocalHttpServer.kt` — Pure-Kotlin loopback HTTP/1.1 server
- `app/src/main/java/com/webshell/app/ResourceProvider.kt` — Direct `File` + SAF `DocumentsContract` providers
- `app/src/main/java/com/webshell/app/StorageHelper.kt` — API 24–35 permission handling & URI-to-path resolver
- `app/src/main/java/com/webshell/app/FolderWatcher.kt` — Live file-change detector for auto-reload
- `app/src/main/java/com/webshell/app/MainActivity.kt` — Setup screen, fullscreen WebView shell & control sheet
- `sample_site/` — Ready-to-copy demo site (`index.html`, `style.css`, `app.js`, `data.json`)

## Building & Testing

```bash
# Run unit tests for the embedded HTTP server & folder watcher
gradle testDebugUnitTest

# Build debug APK
gradle assembleDebug
```

The debug APK is generated at:
`app/build/outputs/apk/debug/app-debug.apk`

## Quick Test on Device

1. Copy the `sample_site/` folder onto your phone (e.g. `Internal storage/WebDemo/`).
2. Install and open **WebShell**.
3. Tap **Grant Permission** (recommended for fastest direct file access & auto-reload).
4. Tap **Choose Folder** and select `WebDemo/`.
5. WebShell automatically launches and renders `index.html` from `http://127.0.0.1:8080/`.
6. Edit `index.html`, `style.css`, or add new JS/CSS/image files in any text editor and switch back — WebShell picks up changes automatically.
