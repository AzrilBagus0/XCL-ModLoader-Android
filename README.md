# XCL Mod Loader (Android)

Android port of X-Change Life Mod Loader. It patches game HTML and now also installs external mod assets into a user-selected game directory.

## Features

- Builds a modded game HTML from the original game HTML and selected mods.
- Supports `.xcl`, `.zip`, `.twee` and `.js` mods.
- Reads ZIP script/passage entries using random access, avoiding decompression of large media files during HTML patching.
- Registers character initializers before add-on scripts to improve mod load-order compatibility.
- **Copies external ZIP/XCL mod assets** (images, video, audio, fonts, CSS, JSON and other non-code resources) recursively into a selected game folder.
- Preserves archive-relative paths, matching the official desktop loader's extraction behavior.
- Streams asset data in 64 KiB chunks instead of loading complete files into memory.
- Rejects unsafe archive paths (`..`, absolute paths) and skips executable installers/scripts.
- Logs per-file copy failures and a final copied/skipped/failed summary.
- Supports Android Storage Access Framework folder selection.

## How to use

1. Install the APK.
2. Choose the original X-Change Life HTML file.
3. Choose the **game folder** that contains the game resources. Grant folder access when Android asks.
4. Add `.zip` / `.xcl` / `.twee` / `.js` mods and arrange load order.
5. Tap **Patch HTML + install assets**.
6. When asked where to save the patched HTML, save it **inside the same game folder** selected in step 3. This is important: the HTML's relative asset paths must resolve from that folder.
7. Open the patched HTML in JoiPlay or a compatible browser.

### Asset path behavior

Asset paths are copied as stored in each mod archive. For example, an archive entry `characters/custom/portrait.webp` is copied to `GAME_FOLDER/characters/custom/portrait.webp`. The loader does not guess or rewrite mod paths. If a mod author packages assets under an extra top-level directory, that directory is preserved too; the mod must reference that same path.

Existing destination files with the same path are replaced by the mod asset. If multiple enabled mods contain the same path, later mods in the selected load order replace earlier copies.

Standalone `.twee` and `.js` files do not contain an asset directory to extract; assets need to be packaged in `.zip` or `.xcl` archives.

## Build

GitHub Actions builds the APK on every push. Download the `xcl-mod-loader-apk` artifact from the latest workflow run.

Local build:

```bash
./gradlew assembleDebug
```

APK output: `app/build/outputs/apk/debug/app-debug.apk`.

## Notes

- Keep a backup of the original game folder before installing mods.
- The game folder picker needs write permission to the selected folder.
- Some Android providers/SD-card implementations may restrict writes. Choose a writable folder.
- This is an Android community port and is not affiliated with the X-Change Life developers or mod authors.
