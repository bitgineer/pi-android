# Bundled Pi Extension

The single built-in extension in this directory is precompiled into `app/src/main/assets/guest/sdk-host/host.bundle.mjs` via `node tools/sdk-host/build-bundle.mjs` and loaded through official Pi SDK `DefaultResourceLoader` (`builtin: true, replaceable: true`) with zero jiti/Babel cold-start overhead.

- `pi-android-bridge/`: Registers 4 standard direct native Android tools across 4 opt-in capability groups (`media_library`, `studio`, `web_browser`, and `android_shizuku`) backed by the local loopback bridge (`127.0.0.1:3175`). Consumes 0 prompt tokens when all capability groups are off.
