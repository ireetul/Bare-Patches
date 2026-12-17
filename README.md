# Morphe Patches

repository for Morphe Patches for Bare Browser.

## ❓ About

Patches such as always on immersive mode (also error weird solid block at status fix) Change Name And App icon (Fixed the Png zoom Error, this also apply icon to Notifications and other Places), Currently working on Floating address bar.

### How to use these patches

Click the button below, or manually add this repo url to Morphe Manager: https://github.com/ireetul/Bare-Patches

<a href="https://morphe.software/add-source?github=ireetul/Bare-Patches">
  <img src=".github/assets/add-to-morphe.svg" alt="Add to Morphe" height="48">
</a>

## 🩹 Patches list

<!-- PATCHES_START -->
> **[v1.1.0-dev.1](https://github.com/ireetul/Bare-Patches/releases/tag/v1.1.0-dev.1)**&nbsp;&nbsp;&middot;&nbsp;&nbsp;`dev`&nbsp;&nbsp;&middot;&nbsp;&nbsp;**4 patches** across **1 app**&nbsp;&nbsp;&middot;&nbsp;&nbsp;[Full details](PATCHES.md)

| # | App | Patches | Version | Package |
|---|---|---|---|---|
| 1 | [**Bare Browser**](PATCHES.md#bare-browser-orgbarebrowser) | 2 | 2.1.0 | [`org.barebrowser`](https://play.google.com/store/apps/details?id=org.barebrowser) |
| 2 | [**Universal**](PATCHES.md#universal) | 2 | — | — |
<!-- PATCHES_END -->

### 🛠️ Building locally

- Run `./gradlew buildAndroid`
- The built patches .mpp file is found in `patches/build/libs/patches-*.mpp`
- Patch the mpp file using [Morphe-Desktop](https://github.com/MorpheApp/morphe-desktop)
  like any other patch bundle.

See the [Morphe documentation](https://github.com/MorpheApp/morphe-documentation) for more information.

## 📜 License

UserXYZ Patches are licensed under the [GNU General Public License v3.0](LICENSE)
