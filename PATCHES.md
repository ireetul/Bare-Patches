# Patches

> Generated from `patches-list.json` — **v1.1.0-dev.52** (`dev`) · **20 patches** across **3 apps** · back to [README](README.md)

---

## Bare Browser (org.barebrowser)

| Patch | Details |
|---|---|
| **Always lock Incognito** | Requires screen-lock or biometric authentication even when opening a brand-new Incognito tab. Stays unlocked while Bare remains in the foreground and re-locks on app background or screen lock (requires Bare's 'Lock Incognito tabs' setting to be enabled). |
| **Decouple Incognito screenshot blocking** | Separates 'Block screenshots in Incognito' from 'Lock Incognito tabs' so screenshot blocking stays independently toggleable and only activates when explicitly enabled. |
| **Disable launch splash animation** | Removes Bare's launch leaf overlays, startup progress screen, and splash icon while matching the opening backdrop to Bare's in-app theme (light surface in Light mode, pure black in Dark/AMOLED mode). |
| **Disable pull-to-refresh** | Disables the pull-to-refresh overscroll gesture while keeping edge navigation gestures intact. |
| **Fix Bare menu bottom bar backdrop** | Restores a solid backdrop behind the bottom address bar while the Bare menu is open. |
| **Fix immersive status bar layout glitches** | Prevents display cutout resets in the Tab Switcher and on background resume, and extends the 3-dot menu dim backdrop into the cutout area. |
| **Hide status bar by default** | Enables Bare Browser's built-in immersive status bar mode on launch. |
| **New Tab Page clock** | Adds a centered 24-hour clock to the regular New Tab Page with automatic light/dark contrast. |
| **Non-blocking long-press menu pill** | Replaces the blocking long-press context menu dialog with a 5-second frosted 'Open Menu' pill above the address bar so website hold gestures (e.g. YouTube Shorts 2x speed) stay uninterrupted. |
| **Redesign address bar** | Styles the address bar as a shorter, circular frosted pill with border, hides the website icon, displays the page title instead of the URL, and centers the text. |
| **Remove blue touch indicator** | Removes Chromium's default blue tap highlight by adding a gentle rule to Blink's built-in User-Agent stylesheet. |
| **Remove bottom address bar block** | Removes the solid bottom address bar backdrop and disables Java/C++ bottom viewport clipping so webpages render edge-to-edge. |
| **Swipe to hide bottom address bar** | Hides the bottom address bar on an upward finger swipe and restores it on a downward swipe across all pages, including unscrollable pages and nested scrollers. |

---

## QuickDic (de.reimardoeffinger.quickdic)

| Patch | Details |
|---|---|
| **Enable immersive mode** | Hides the status and navigation bars across all QuickDic screens using sticky immersive mode. |

---

## ZArchiver Pro (ru.zdevs.zarchiver.pro)

**Supported versions:** `1.0.10`

| Patch | Details |
|---|---|
| **AMOLED pure black with borders** | Turns Solid color background, AMOLED Settings, dialogs, options menus, and the Black toolbar pure #000000 with 1dp borders. |
| **Black toolbar color option** | Turns the 'Dark Grey' entry in Toolbar color into 'Black' (#000000) with a pure-black swatch. |
| **Immersive mode (hide status bar)** | Hides the status bar across ZArchiver Pro screens while extending into the display cutout. |

---

## Universal

| Patch | Details |
|---|---|
| **Change app icon** | Changes the Android launcher icon using a custom PNG image.<br><sub>Options: Custom app icon</sub> |
| **Change app name** | Changes the app name shown by Android launchers. Set the desired name in the patch options.<br><sub>Options: App name</sub> |
| **Remove internet permission** | Removes internet access from apps that can still work offline. |
