package app.morphe.extension.bare.bookmarks;

import android.app.Activity;

@SuppressWarnings("unused")
public final class IncognitoVaultNormalImportRunnable implements Runnable {
    private final Activity mActivity;
    private final Object mIncognitoProfile;
    private final Object mSnackbarManager;

    public IncognitoVaultNormalImportRunnable(
            Activity activity,
            Object incognitoProfile,
            Object snackbarManager
    ) {
        this.mActivity = activity;
        this.mIncognitoProfile = incognitoProfile;
        this.mSnackbarManager = snackbarManager;
    }

    @Override
    public void run() {
        if (mIncognitoProfile == null) {
            return;
        }
        if (mActivity != null && (mActivity.isFinishing() || mActivity.isDestroyed())) {
            return;
        }
        IncognitoVaultBridge.runNormalImport(mActivity, mIncognitoProfile, mSnackbarManager);
    }
}
