package app.morphe.extension.bare.bookmarks;

import android.app.Activity;

@SuppressWarnings("unused")
public final class IncognitoVaultBridge {
    private IncognitoVaultBridge() {
    }

    /**
     * Body populated at patch time in IncognitoBookmarksPatch.kt.
     * Runs BookmarkBridge.morpheImportFromNormalModel(Profile) and displays the result Snackbar.
     */
    public static void runNormalImport(
            Activity activity,
            Object incognitoProfile,
            Object snackbarManager
    ) {
        // Replaced by bytecode patch.
    }

    /**
     * Body populated at patch time in IncognitoBookmarksPatch.kt.
     * Builds a notification Snackbar via Chromium's Snackbar.make(...) and displays it on SnackbarManager.
     */
    public static void showSnackbar(Object snackbarManager, String message) {
        // Replaced by bytecode patch.
    }
}
