package app.morphe.extension.bare.bookmarks;

import java.lang.ref.WeakReference;

@SuppressWarnings("unused")
public final class IncognitoVaultState {
    private static volatile WeakReference<Object> sLastIncognitoProfileRef = new WeakReference<>(null);
    private static volatile boolean sInternalTransitionInFlight;
    private static volatile boolean sAwaitingSafPicker;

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

    public static void markInternalTransition() {
        sInternalTransitionInFlight = true;
    }

    public static void clearInternalTransition() {
        sInternalTransitionInFlight = false;
    }

    public static void setAwaitingSafPicker(boolean awaiting) {
        sAwaitingSafPicker = awaiting;
    }

    public static boolean isAwaitingSafPicker() {
        return sAwaitingSafPicker;
    }

    /**
     * Called from onStop() on Incognito bookmark activities.
     * Consumes one-shot internal transition guards so Manager <-> Edit <-> Folder Picker
     * and SAF document picker stays open while Home / App Switch / Screen Lock closes the vault.
     */
    public static boolean shouldAutoCloseOnStop() {
        if (sAwaitingSafPicker) {
            return false;
        }
        if (sInternalTransitionInFlight) {
            sInternalTransitionInFlight = false;
            return false;
        }
        return true;
    }
}
