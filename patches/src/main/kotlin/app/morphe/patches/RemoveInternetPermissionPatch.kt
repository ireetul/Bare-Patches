package app.morphe.patches

import app.morphe.patcher.patch.document
import app.morphe.patcher.patch.patch
import org.w3c.dom.Element

@Suppress("unused")
val removeInternetPermissionPatch = patch(
    name = "Remove internet permission",
    description = "Removes internet access from apps that can still work offline.",
    default = false,
) {
    execute {
        document("AndroidManifest.xml").use { document ->
            listOf("uses-permission", "uses-permission-sdk-23").forEach { tag ->
                val nodes = document.getElementsByTagName(tag)
                for (i in nodes.length - 1 downTo 0) {
                    val element = nodes.item(i) as? Element ?: continue
                    if (element.getAttribute("android:name") == "android.permission.INTERNET") {
                        element.parentNode?.removeChild(element)
                    }
                }
            }
        }
    }
}
