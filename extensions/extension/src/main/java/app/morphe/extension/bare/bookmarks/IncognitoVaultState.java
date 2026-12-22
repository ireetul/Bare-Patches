package app.morphe.extension.bare.bookmarks;

import android.app.Activity;
import android.app.Application;
import android.content.res.Configuration;
import android.os.Bundle;
import android.view.Window;
import android.view.WindowManager;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.WeakHashMap;

@SuppressWarnings("unused")
public final class IncognitoVaultState {
    private static final String BOOKMARK_ACTIVITY =
            "org.chromium.chrome.browser.app.bookmarks.BookmarkActivity";
    private static final String BOOKMARK_EDIT_ACTIVITY =
            "org.chromium.chrome.browser.app.bookmarks.BookmarkEditActivity";
    private static final String BOOKMARK_FOLDER_PICKER_ACTIVITY =
            "org.chromium.chrome.browser.app.bookmarks.BookmarkFolderPickerActivity";

    private static final Object LOCK = new Object();

    private static volatile WeakReference<Object> sLastIncognitoProfileRef = new WeakReference<>(null);
    private static volatile boolean sAwaitingSafPicker;
    private static boolean sCallbacksRegistered;

    /**
     * Tri-state launch hint set in Lp32.a/b/c right before startActivity():
     *   Boolean.TRUE  -> next bookmark activity launch is Incognito Vault (force dark)
     *   Boolean.FALSE -> next bookmark activity launch is Normal mode (do not force dark)
     *   null          -> no explicit launch hint (fall back to active vault activity check)
     */
    private static Boolean sPendingDarkTheme;

    private static final Set<Activity> sOpenVaultActivities =
            Collections.newSetFromMap(new WeakHashMap<Activity, Boolean>());
    private static final Set<Activity> sStartedVaultActivities =
            Collections.newSetFromMap(new WeakHashMap<Activity, Boolean>());
    private static final WeakHashMap<Activity, Boolean> sDarkThemedActivities =
            new WeakHashMap<>();

    private IncognitoVaultState() {
    }

    public static void setLastIncognitoProfile(Object profile) {
        if (profile != null) {
            sLastIncognitoProfileRef = new WeakReference<>(profile);
        }
    }

    public static Object getLastIncognitoProfile() {
        return sLastIncognitoProfileRef.get();
    }

    public static void setAwaitingSafPicker(boolean awaiting) {
        sAwaitingSafPicker = awaiting;
    }

    public static boolean isAwaitingSafPicker() {
        return sAwaitingSafPicker;
    }

    /**
     * Called from Lp32.a (phone/BookmarkActivity branch), Lp32.b, and Lp32.c
     * right before launching any of the three bookmark activities.
     */
    public static void prepareBookmarkActivityLaunch(boolean isIncognito) {
        synchronized (LOCK) {
            sPendingDarkTheme = isIncognito ? Boolean.TRUE : Boolean.FALSE;
        }
    }

    /**
     * Called from Ll03.P0(Context, Configuration) during attachBaseContext()
     * (before getIntent() is populated) to apply UI_MODE_NIGHT_YES with zero flash.
     */
    public static boolean applyDarkThemeConfigIfVault(Activity activity, Configuration config) {
        if (activity == null || config == null || !isBookmarkActivity(activity)) {
            return false;
        }
        boolean forceDark;
        synchronized (LOCK) {
            if (sPendingDarkTheme != null) {
                forceDark = sPendingDarkTheme;
                sPendingDarkTheme = null;
            } else {
                forceDark = !sOpenVaultActivities.isEmpty();
            }
            if (forceDark) {
                sDarkThemedActivities.put(activity, Boolean.TRUE);
            } else {
                sDarkThemedActivities.remove(activity);
                return false;
            }
        }
        config.uiMode = (config.uiMode & ~Configuration.UI_MODE_NIGHT_MASK)
                | Configuration.UI_MODE_NIGHT_YES;
        return true;
    }

    /**
     * Called from Ll03.R0() during onCreate() to keep Chromium's night-mode theme
     * overlay aligned with the override configuration applied in P0().
     */
    public static boolean isDarkThemedVaultActivity(Activity activity) {
        if (activity == null) {
            return false;
        }
        synchronized (LOCK) {
            return Boolean.TRUE.equals(sDarkThemedActivities.get(activity));
        }
    }

    /**
     * Registers an Incognito Vault bookmark activity with the single Application
     * lifecycle tracker and applies FLAG_SECURE according to Bare's screenshot policy.
     */
    public static void registerVaultActivity(Activity activity) {
        if (activity == null) {
            return;
        }
        ensureLifecycleRegistered(activity);
        synchronized (LOCK) {
            sOpenVaultActivities.add(activity);
            if (!activity.isFinishing() && !activity.isDestroyed()) {
                sStartedVaultActivities.add(activity);
            }
            sDarkThemedActivities.put(activity, Boolean.TRUE);
        }
    }

    public static void applyFlagSecure(Activity activity, boolean blockScreenshots) {
        if (activity == null) {
            return;
        }
        Window window = activity.getWindow();
        if (window == null) {
            return;
        }
        if (blockScreenshots) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE);
        }
    }

    /**
     * Finishes all currently open Incognito Vault bookmark activities
     * (used on background auto-close and Incognito profile teardown in Lm32.f).
     */
    public static void finishAllVaultActivities() {
        List<Activity> toFinish;
        synchronized (LOCK) {
            if (sOpenVaultActivities.isEmpty()) {
                return;
            }
            toFinish = new ArrayList<>(sOpenVaultActivities);
            sOpenVaultActivities.clear();
            sStartedVaultActivities.clear();
            sAwaitingSafPicker = false;
        }
        for (Activity activity : toFinish) {
            if (activity != null && !activity.isFinishing() && !activity.isDestroyed()) {
                activity.finish();
            }
        }
    }

    private static boolean isBookmarkActivity(Activity activity) {
        String name = activity.getClass().getName();
        return BOOKMARK_ACTIVITY.equals(name)
                || BOOKMARK_EDIT_ACTIVITY.equals(name)
                || BOOKMARK_FOLDER_PICKER_ACTIVITY.equals(name);
    }

    private static void ensureLifecycleRegistered(Activity activity) {
        Application app = activity.getApplication();
        if (app == null) {
            return;
        }
        synchronized (LOCK) {
            if (sCallbacksRegistered) {
                return;
            }
            sCallbacksRegistered = true;
        }
        app.registerActivityLifecycleCallbacks(new VaultLifecycleCallbacks());
    }

    private static final class VaultLifecycleCallbacks
            implements Application.ActivityLifecycleCallbacks {

        @Override
        public void onActivityCreated(Activity activity, Bundle savedInstanceState) {
        }

        @Override
        public void onActivityStarted(Activity activity) {
            synchronized (LOCK) {
                if (sOpenVaultActivities.contains(activity)
                        || Boolean.TRUE.equals(sDarkThemedActivities.get(activity))) {
                    sOpenVaultActivities.add(activity);
                    sStartedVaultActivities.add(activity);
                }
            }
        }

        @Override
        public void onActivityResumed(Activity activity) {
            synchronized (LOCK) {
                if (sOpenVaultActivities.contains(activity)) {
                    // Safety net: clear SAF guard when returning from cancelled/completed picker.
                    sAwaitingSafPicker = false;
                }
            }
        }

        @Override
        public void onActivityPaused(Activity activity) {
        }

        @Override
        public void onActivityStopped(Activity activity) {
            boolean shouldClose = false;
            synchronized (LOCK) {
                boolean wasVault = sOpenVaultActivities.contains(activity)
                        || sStartedVaultActivities.contains(activity);
                sStartedVaultActivities.remove(activity);
                if (wasVault
                        && !activity.isChangingConfigurations()
                        && !sAwaitingSafPicker
                        && sStartedVaultActivities.isEmpty()) {
                    shouldClose = true;
                }
            }
            if (shouldClose) {
                finishAllVaultActivities();
            }
        }

        @Override
        public void onActivitySaveInstanceState(Activity activity, Bundle outState) {
        }

        @Override
        public void onActivityDestroyed(Activity activity) {
            synchronized (LOCK) {
                boolean wasVault = sOpenVaultActivities.remove(activity);
                sStartedVaultActivities.remove(activity);
                sDarkThemedActivities.remove(activity);
                // Preserve dark theme across single-activity rotation/config-change recreate.
                if (wasVault && activity.isChangingConfigurations()) {
                    sPendingDarkTheme = Boolean.TRUE;
                }
            }
        }
    }
}
