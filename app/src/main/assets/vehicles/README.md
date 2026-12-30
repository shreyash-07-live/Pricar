# PriCar Offline Vehicle Asset Structure

All vehicle assets live **inside the Android APK** under `app/src/main/assets/vehicles/` so the launcher works 100% offline (including airplane mode) with zero runtime downloads.

## Folder Layout

```text
app/src/main/assets/vehicles/
  manifest.json            # Full 7-brand / 109-model metadata & asset index
  catalog.js               # Offline JS copy loaded by WebView (file:// safe)
  <brand-slug>/
    <model-slug>/
      hero.webp            # Main exterior photograph (recommended 1280x720, <= 120 KB)
      thumb.webp           # Compact thumbnail (recommended 400x225, <= 30 KB)
      interior.webp        # Optional interior cabin photo (shows INTERIOR tab when present)
      open.webp            # Optional doors/boot open photo (shows OPEN tab when present)
      exterior/
        frame_01.webp      # Sequential 360° frames (36 or 72 frames, ordered clockwise)
        frame_02.webp
        ...
        frame_36.webp
```

Supported image formats: `.webp` (recommended for APK size), `.jpg`, `.jpeg`, `.png`.

## Syncing Assets Automatically

After placing genuine photographs or 36/72-frame sequences into any vehicle folder, run:

```bash
node scripts/sync-vehicle-manifest.mjs
```

This scans `app/src/main/assets/vehicles/` and updates both `manifest.json` and `catalog.js` automatically. Only vehicles with real bundled frames enable the sequential 360° drag viewer; only vehicles with `interior.*` or `open.*` show those tabs.
