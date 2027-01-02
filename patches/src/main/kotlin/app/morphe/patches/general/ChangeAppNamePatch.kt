/*
 * Licensed under the GNU General Public License v3.0.
 */

package app.morphe.patches

import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.booleanOption
import app.morphe.patcher.patch.document
import app.morphe.patcher.patch.patch
import app.morphe.patcher.patch.stringOption
import org.w3c.dom.Element
import org.w3c.dom.Node

private const val ACTION_MAIN = "android.intent.action.MAIN"
private const val ANDROID_NAMESPACE = "http://schemas.android.com/apk/res/android"
private val LAUNCHER_CATEGORIES = setOf(
    "android.intent.category.LAUNCHER",
    "android.intent.category.LEANBACK_LAUNCHER",
    "android.intent.category.CAR_LAUNCHER",
)
private val EXTERNAL_ENTRY_ACTIONS = setOf(
    "android.intent.action.VIEW",
    "android.intent.action.EDIT",
    "android.intent.action.SEND",
    "android.intent.action.SEND_MULTIPLE",
    "android.intent.action.SENDTO",
)

@Suppress("unused")
val changeAppNamePatch = patch(
    name = "Change app name",
    description = "Changes the app name shown on your home screen, Recents menu, and system menus. " +
        "Set your new name in the patch options.",
    default = false,
) {
    val appName by stringOption(
        key = "appName",
        default = "Patched",
        title = "App name",
        description = "The new name shown under the app icon. Cannot be blank or start with '@' or '?'.",
        required = true,
        validator = { value ->
            val trimmed = value?.trim().orEmpty()
            trimmed.isNotEmpty() && !trimmed.startsWith("@") && !trimmed.startsWith("?")
        },
    )

    val renameExternalEntries by booleanOption(
        key = "renameExternalEntries",
        default = false,
        title = "Force-rename Share & Open With menus",
        description = "Turn on only if the old name still shows up in the Share menu or when opening files " +
            "(like PDFs). May create duplicate names in apps with multiple Share options.",
    )

    execute {
        val newName = appName?.trim().orEmpty()
        if (newName.isEmpty()) {
            throw PatchException("App name must not be blank")
        }
        if (newName.startsWith("@") || newName.startsWith("?")) {
            throw PatchException("App name cannot start with '@' or '?'")
        }

        val includeExternal = renameExternalEntries == true

        document("AndroidManifest.xml").use { manifest ->
            val packageName = manifest.documentElement
                ?.getAttribute("package")
                ?.trim()
                .orEmpty()

            val application = manifest.getElementsByTagName("application").item(0) as? Element
                ?: throw PatchException("AndroidManifest.xml does not contain an <application> element")

            val originalAppLabel = application.getAndroidAttribute("label").takeIf { it.isNotEmpty() }
            application.setAndroidAttribute("label", newName)

            val activities = application.directChildren("activity")
            val aliases = application.directChildren("activity-alias")

            val launcherTargetActivities = aliases
                .filter { alias ->
                    alias.directChildren("intent-filter").any { it.isLauncherIntentFilter() }
                }
                .mapNotNull { alias ->
                    resolveComponentName(
                        packageName = packageName,
                        rawName = alias.getAndroidAttribute("targetActivity"),
                    ).takeIf { it.isNotEmpty() }
                }
                .toSet()

            for (component in activities + aliases) {
                val intentFilters = component.directChildren("intent-filter")
                val isLauncher = intentFilters.any { it.isLauncherIntentFilter() }
                val isLauncherTarget = component.tagName == "activity" &&
                    resolveComponentName(
                        packageName = packageName,
                        rawName = component.getAndroidAttribute("name"),
                    ) in launcherTargetActivities
                val isExternalEntry = includeExternal &&
                    intentFilters.any { it.isExternalEntryIntentFilter() }

                val currentLabel = component.getAndroidAttribute("label")
                val matchesOriginalAppLabel =
                    originalAppLabel != null && currentLabel == originalAppLabel

                if (
                    isLauncher ||
                    matchesOriginalAppLabel ||
                    ((isLauncherTarget || isExternalEntry) && currentLabel.isNotEmpty())
                ) {
                    component.setAndroidAttribute("label", newName)
                }

                for (filter in intentFilters) {
                    val filterLabel = filter.getAndroidAttribute("label")
                    if (filterLabel.isEmpty()) continue

                    val shouldRenameFilter = filter.isLauncherIntentFilter() ||
                        (originalAppLabel != null && filterLabel == originalAppLabel) ||
                        (includeExternal && filter.isExternalEntryIntentFilter())

                    if (shouldRenameFilter) {
                        filter.setAndroidAttribute("label", newName)
                    }
                }
            }
        }
    }
}

private fun resolveComponentName(packageName: String, rawName: String): String {
    val trimmed = rawName.trim()
    if (trimmed.isEmpty()) return ""
    return when {
        trimmed.startsWith(".") -> if (packageName.isNotEmpty()) "$packageName$trimmed" else trimmed
        '.' in trimmed -> trimmed
        else -> if (packageName.isNotEmpty()) "$packageName.$trimmed" else trimmed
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

private fun Element.isLauncherIntentFilter(): Boolean {
    val hasMainAction = directChildren("action").any {
        it.getAndroidAttribute("name") == ACTION_MAIN
    }
    val hasLauncherCategory = directChildren("category").any {
        it.getAndroidAttribute("name") in LAUNCHER_CATEGORIES
    }
    return hasMainAction && hasLauncherCategory
}

private fun Element.isExternalEntryIntentFilter(): Boolean =
    directChildren("action").any {
        it.getAndroidAttribute("name") in EXTERNAL_ENTRY_ACTIONS
    }

private fun Element.getAndroidAttribute(name: String): String =
    getAttribute("android:$name").ifEmpty {
        getAttributeNS(ANDROID_NAMESPACE, name)
    }

private fun Element.setAndroidAttribute(name: String, value: String) {
    setAttribute("android:$name", value)
}
