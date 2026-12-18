package app.morphe.patches

import app.morphe.patcher.patch.patch
import app.morphe.patches.shared.resource.androidManifest
import app.morphe.patches.shared.resource.removeUsesPermission

@Suppress("unused")
val removeInternetPermissionPatch = patch(
    name = "Remove internet permission",
    description = "Removes unnecessary internet permission from apps that " +
        "can still work without internet access.",
    default = false
) {
    execute {
        androidManifest {
            removeUsesPermission("""android\.permission\.INTERNET""")
        }
    }
}
