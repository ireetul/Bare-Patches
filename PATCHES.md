# Patches

> Generated from `patches-list.json` — **v1.1.0-dev.17** (`dev`) · **9 patches** across **1 app** · back to [README](README.md)

---

## Bare Browser (org.barebrowser)

| Patch | Details |
|---|---|
| **Fix bottom address bar transition flash** | Helper for Remove bottom address bar block. Disables the C++ EdgeToEdgeBottomChinSceneLayer (Lgz1) so it does not draw a solid block during Tab Switcher transitions. |
| **Fix immersive status bar layout glitches** | Prevents display cutout resets in the Tab Switcher and on background resume, and extends the 3-dot menu dim backdrop into the cutout area. |
| **Floating frosted address bar** | Styles Bare Browser's bottom address bar as a floating frosted capsule with adaptive stroke and shadow. |
| **Hide status bar by default** | Enables Bare Browser's built-in immersive status bar mode on launch. |
| **Remove bottom address bar block** | Removes the solid bottom address bar backdrop and disables Java/C++ bottom viewport clipping so webpages render edge-to-edge. |
| **Swipe to hide bottom address bar** | Hides the bottom address bar on an upward finger swipe and restores it on a downward swipe across all pages, including unscrollable pages and nested scrollers. |

---

## Universal

| Patch | Details |
|---|---|
| **Change app icon** | Changes the Android launcher icon using a custom PNG image.<br><sub>Options: Custom app icon</sub> |
| **Change app name** | Changes the app name shown by Android launchers. Set the desired name in the patch options.<br><sub>Options: App name</sub> |
| **Remove internet permission** | Removes internet access from apps that can still work offline. |
