package app.morphe.extension.bare.bookmarks;

import android.app.Activity;
import android.content.ContentResolver;
import android.net.Uri;
import android.util.Log;

import java.io.InputStream;
import java.io.OutputStream;

@SuppressWarnings("unused")
public final class IncognitoVaultSafHandler {
    private static final String TAG = "IncognitoBookmarks";

    private IncognitoVaultSafHandler() {
    }

    /**
     * Handles SAF document picker results for the Incognito Vault.
     *
     * @param isImport non-zero for HTML import (OPEN_DOCUMENT), 0 for HTML export (CREATE_DOCUMENT)
     * @return status message for the Snackbar, or null if activity/uri is missing
     */
    public static String handleSafResult(Activity activity, Uri uri, byte isImport) {
        if (activity == null || uri == null) {
            return null;
        }

        IncognitoBookmarkStore.ensureInitialized(activity);
        ContentResolver resolver = activity.getContentResolver();
        if (resolver == null) {
            return isImport != 0 ? "Failed to import bookmarks" : "Failed to export bookmarks";
        }

        if (isImport != 0) {
            try (InputStream in = resolver.openInputStream(uri)) {
                if (in == null) {
                    return "Failed to import bookmarks";
                }
                int importedCount = IncognitoBookmarkStore.importFromHtml(in);
                return formatImportCountMessage(importedCount);
            } catch (Exception e) {
                Log.e(TAG, "Failed to import incognito bookmarks HTML.", e);
                return "Failed to import bookmarks";
            }
        } else {
            try (OutputStream out = openOutputStreamCompat(resolver, uri)) {
                if (out == null) {
                    return "Failed to export bookmarks";
                }
                IncognitoBookmarkStore.exportToHtml(out);
                return "Bookmarks exported";
            } catch (Exception e) {
                Log.e(TAG, "Failed to export incognito bookmarks HTML.", e);
                return "Failed to export bookmarks";
            }
        }
    }

    public static String formatImportCountMessage(int count) {
        if (count <= 0) {
            return "No new bookmarks to import";
        }
        if (count == 1) {
            return "Imported 1 bookmark";
        }
        return "Imported " + count + " bookmarks";
    }

    private static OutputStream openOutputStreamCompat(ContentResolver resolver, Uri uri) throws Exception {
        try {
            OutputStream truncated = resolver.openOutputStream(uri, "wt");
            if (truncated != null) {
                return truncated;
            }
        } catch (Exception ignored) {
            // Some document providers reject "wt"; fall back to default write mode.
        }
        return resolver.openOutputStream(uri);
    }
}
