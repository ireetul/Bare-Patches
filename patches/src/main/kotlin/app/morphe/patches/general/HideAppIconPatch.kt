/*
 * Licensed under the GNU General Public License v3.0.
 */

package app.morphe.patches

import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.document
import app.morphe.patcher.patch.patch
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.util.logging.Logger

private const val ACTION_MAIN = "android.intent.action.MAIN"
private const val ANDROID_NAMESPACE = "http://schemas.android.com/apk/res/android"
private const val CATEGORY_DEFAULT = "android.intent.category.DEFAULT"
private const val CATEGORY_INFO = "android.intent.category.INFO"
private val LAUNCHER_CATEGORIES = setOf(
    "android.intent.category.LAUNCHER",
    "android.intent.category.LEANBACK_LAUNCHER",
    "android.intent.category.CAR_LAUNCHER",
)

@Suppress("unused")
val hideAppIconPatch = patch(
    name = "Hide app icon",
    description = "Hides the app from the Android launcher while keeping it launchable from system settings.",
    default = false,
) {
    execute {
        var changed = false

        document("AndroidManifest.xml").use { manifest ->
            val application = manifest.getElementsByTagName("application").item(0) as? Element
                ?: throw PatchException("AndroidManifest.xml does not contain an <application> element")

            val components = application.directChildren("activity") +
                application.directChildren("activity-alias")

            for (component in components) {
                for (filter in component.directChildren("intent-filter")) {
                    val hasMainAction = filter.directChildren("action").any {
                        it.getAndroidAttribute("name") == ACTION_MAIN
                    }
                    if (!hasMainAction) continue

                    val categories = filter.directChildren("category")
                    val launcherCategories = categories.filter {
                        it.getAndroidAttribute("name") in LAUNCHER_CATEGORIES
                    }
                    if (launcherCategories.isEmpty()) continue

                    var hasDefault = categories.any {
                        it.getAndroidAttribute("name") == CATEGORY_DEFAULT
                    }
                    var hasInfo = categories.any {
                        it.getAndroidAttribute("name") == CATEGORY_INFO
                    }

                    for (category in launcherCategories) {
                        when {
                            !hasDefault -> {
                                category.setAndroidAttribute("name", CATEGORY_DEFAULT)
                                hasDefault = true
                            }
                            !hasInfo -> {
                                category.setAndroidAttribute("name", CATEGORY_INFO)
                                hasInfo = true
                            }
                            else -> {
                                category.parentNode?.removeChild(category)
                            }
                        }
                    }

                    if (!hasInfo) {
                        val infoCategory = manifest.createElement("category")
                        infoCategory.setAndroidAttribute("name", CATEGORY_INFO)
                        filter.appendChild(infoCategory)
                    }

                    changed = true
                }
            }
        }

        if (!changed) {
            Logger.getLogger("HideAppIconPatch")
                .warning("No launcher intent filters found in AndroidManifest.xml. No changes applied.")
        }
    }
}

private fun Element.directChildren(tagName: String): List<Element> {
    val result = mutableListOf<Element>()
    var node: Node? = firstChild
    while (node != null) {
        if (node is Element && node.tagName == tagName) {
            result.add(node)
        }
        node = node.nextSibling
    }
    return result
}

private fun Element.getAndroidAttribute(name: String): String =
    getAttribute("android:$name").ifEmpty {
        getAttributeNS(ANDROID_NAMESPACE, name)
    }

private fun Element.setAndroidAttribute(name: String, value: String) {
    setAttribute("android:$name", value)
}
