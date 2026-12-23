package app.morphe.patches.zarchiverpro

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.instructions
import app.morphe.patcher.extensions.InstructionExtensions.replaceInstruction
import app.morphe.patcher.fingerprint
import app.morphe.patcher.patch.AppTarget
import app.morphe.patcher.patch.Compatibility
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.patch.resourcePatch
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference
import org.w3c.dom.Document
import org.w3c.dom.Element

private val ZARCHIVER_PRO = Compatibility(
    name = "ZArchiver Pro",
    packageName = "ru.zdevs.zarchiver.pro",
    targets = listOf(
        AppTarget(version = "1.0.10"),
    ),
)

private const val PURE_BLACK = "#ff000000"
private const val BORDER_COLOR = "#ff383838"
private const val DIVIDER_COLOR = "#ff262626"

private const val DARK_MANIFEST_THEME = "@style/AppTheme.Dark"
private const val AMOLED_MANIFEST_THEME = "@style/AppTheme.Dark.Amoled"

private val GRAY_AMOLED_COLORS = setOf(
    "background_windows_amoled",
    "ab_background_material_dark_amoled",
)

private val DARK_AND_AMOLED_BASE_STYLES = setOf(
    "AppTheme.Dark",
    "AppTheme.Dark.Material.Color",
    "AppTheme.Dark.Amoled",
    "AppTheme.Dark.Amoled.Material.Color",
    "AppTheme.Dark.Amoled.Material.Dynamic",
)

private val AMOLED_BASE_STYLES = setOf(
    "AppTheme.Dark.Amoled",
    "AppTheme.Dark.Amoled.Material.Color",
    "AppTheme.Dark.Amoled.Material.Dynamic",
)

private val BLACK_TOOLBAR_STYLES = setOf(
    "AppTheme.Dark.Amoled",
    "AppTheme.Dark.Amoled.Material.DarkGrey",
    "AppTheme.Dark.Material.DarkGrey",
)

private val STYLE_FILES = listOf(
    "res/values/styles.xml",
    "res/values-v21/styles.xml",
    "res/values-v23/styles.xml",
    "res/values-v28/styles.xml",
    "res/values-v29/styles.xml",
    "res/values-v31/styles.xml",
)

internal val colorAdapterClinitFingerprint = fingerprint {
    strings("Default", "Dynamic color", "Dark Grey", "Red")
}

/**
 * 1. Hides the status bar across ZArchiver Pro themes and extends into display cutouts.
 */
@Suppress("unused")
val zarchiverProImmersivePatch = resourcePatch(
    name = "Immersive mode (hide status bar)",
    description = "Hides the status bar across ZArchiver Pro screens while extending into the display cutout.",
) {
    compatibleWith(ZARCHIVER_PRO)

    execute {
        var patched = 0

        for (path in STYLE_FILES) {
            if (!get(path, copy = false).exists()) continue
            document(path).use { doc ->
                val styles = doc.getElementsByTagName("style")
                for (i in 0 until styles.length) {
                    val style = styles.item(i) as? Element ?: continue
                    if (style.getAttribute("name") in DARK_AND_AMOLED_BASE_STYLES) {
                        doc.upsertStyleItem(style, "android:windowFullscreen", "true")
                        doc.upsertStyleItem(style, "android:windowLayoutInDisplayCutoutMode", "shortEdges")
                        patched++
                    }
                }
            }
        }

        if (patched == 0) {
            throw PatchException("ZArchiver Pro: no target AppTheme styles found in styles.xml")
        }
    }
}

/**
 * 2. Pure black Solid color background, Settings, options menu, dialogs, and Black toolbar with 1dp borders.
 */
@Suppress("unused")
val zarchiverProPureBlackBordersPatch = resourcePatch(
    name = "AMOLED pure black with borders",
    description = "Turns Solid color background, AMOLED Settings, dialogs, options menus, and the Black toolbar pure #000000 with 1dp borders.",
) {
    compatibleWith(ZARCHIVER_PRO)

    execute {
        get("res/drawable", copy = false).mkdirs()

        // 1. Bordered pure-black background for floating dialogs (standard 16dp outer inset).
        get("res/drawable/zarchiver_black_dialog_bg.xml", copy = false).writeText(
            """
            <?xml version="1.0" encoding="utf-8"?>
            <inset xmlns:android="http://schemas.android.com/apk/res/android"
                android:insetLeft="16dp"
                android:insetTop="16dp"
                android:insetRight="16dp"
                android:insetBottom="16dp">
                <shape android:shape="rectangle">
                    <solid android:color="$PURE_BLACK" />
                    <stroke android:width="1dp" android:color="$BORDER_COLOR" />
                    <corners android:radius="10dp" />
                </shape>
            </inset>
            """.trimIndent(),
        )

        // 2. Bordered pure-black background for overflow and dropdown popups.
        get("res/drawable/zarchiver_black_popup_bg.xml", copy = false).writeText(
            """
            <?xml version="1.0" encoding="utf-8"?>
            <shape xmlns:android="http://schemas.android.com/apk/res/android"
                android:shape="rectangle">
                <solid android:color="$PURE_BLACK" />
                <stroke android:width="1dp" android:color="$BORDER_COLOR" />
                <corners android:radius="8dp" />
            </shape>
            """.trimIndent(),
        )

        // 3. Pure-black toolbar background with a 1dp bottom border.
        get("res/drawable/zarchiver_black_toolbar_border.xml", copy = false).writeText(
            """
            <?xml version="1.0" encoding="utf-8"?>
            <layer-list xmlns:android="http://schemas.android.com/apk/res/android">
                <item>
                    <shape android:shape="rectangle">
                        <solid android:color="$DIVIDER_COLOR" />
                    </shape>
                </item>
                <item android:bottom="1dp">
                    <shape android:shape="rectangle">
                        <solid android:color="$PURE_BLACK" />
                    </shape>
                </item>
            </layer-list>
            """.trimIndent(),
        )

        // 4. 1dp divider for Settings and list rows.
        get("res/drawable/zarchiver_border_divider.xml", copy = false).writeText(
            """
            <?xml version="1.0" encoding="utf-8"?>
            <shape xmlns:android="http://schemas.android.com/apk/res/android"
                android:shape="rectangle">
                <size android:height="1dp" />
                <solid android:color="$DIVIDER_COLOR" />
            </shape>
            """.trimIndent(),
        )

        // 5. Turn the two #202020 AMOLED grays into pure black (Settings, bottom sheet options menu, default ActionBar).
        document("res/values/colors.xml").use { doc ->
            val colors = doc.getElementsByTagName("color")
            val updated = (0 until colors.length)
                .map { colors.item(it) as Element }
                .filter { it.getAttribute("name") in GRAY_AMOLED_COLORS }
                .onEach { it.textContent = PURE_BLACK }

            if (updated.size != GRAY_AMOLED_COLORS.size) {
                throw PatchException(
                    "ZArchiver Pro: expected ${GRAY_AMOLED_COLORS.size} AMOLED colors in colors.xml, found ${updated.size}",
                )
            }
        }

        // 6. Wire pure black Solid color background, bordered ActionBar, dialogs, and popups in base styles.xml.
        document("res/values/styles.xml").use { doc ->
            val blackActionBar = doc.upsertStyle(
                name = "ZArchiver.BlackActionBar",
                parent = "@style/AppTheme.Amoled.Color.ActionBar",
            )
            doc.upsertStyleItem(blackActionBar, "android:background", "@drawable/zarchiver_black_toolbar_border")

            val blackAlertDialog = doc.upsertStyle(
                name = "ZArchiver.BlackBorderAlertDialog",
                parent = "@android:style/ThemeOverlay.Material.Dialog.Alert",
            )
            doc.upsertStyleItem(blackAlertDialog, "android:windowIsFloating", "true")
            doc.upsertStyleItem(blackAlertDialog, "android:backgroundDimEnabled", "true")
            doc.upsertStyleItem(blackAlertDialog, "android:windowBackground", "@drawable/zarchiver_black_dialog_bg")
            doc.upsertStyleItem(blackAlertDialog, "android:colorBackground", PURE_BLACK)
            doc.upsertStyleItem(blackAlertDialog, "android:colorBackgroundFloating", PURE_BLACK)
            doc.upsertStyleItem(blackAlertDialog, "android:listDivider", "@drawable/zarchiver_border_divider")

            val blackDialog = doc.upsertStyle(
                name = "ZArchiver.BlackBorderDialog",
                parent = "@android:style/ThemeOverlay.Material.Dialog",
            )
            doc.upsertStyleItem(blackDialog, "android:windowIsFloating", "true")
            doc.upsertStyleItem(blackDialog, "android:backgroundDimEnabled", "true")
            doc.upsertStyleItem(blackDialog, "android:windowBackground", "@drawable/zarchiver_black_dialog_bg")
            doc.upsertStyleItem(blackDialog, "android:colorBackground", PURE_BLACK)
            doc.upsertStyleItem(blackDialog, "android:colorBackgroundFloating", PURE_BLACK)
            doc.upsertStyleItem(blackDialog, "android:listDivider", "@drawable/zarchiver_border_divider")

            val blackPopup = doc.upsertStyle(
                name = "ZArchiver.BlackBorderPopup",
                parent = "@android:style/Widget.Material.PopupMenu",
            )
            doc.upsertStyleItem(blackPopup, "android:popupBackground", "@drawable/zarchiver_black_popup_bg")

            val styles = doc.getElementsByTagName("style")
            for (i in 0 until styles.length) {
                val style = styles.item(i) as? Element ?: continue
                val name = style.getAttribute("name")

                // Solid color background (attr/backgroundColorFileList requires a @color reference).
                if (name in DARK_AND_AMOLED_BASE_STYLES) {
                    doc.upsertStyleItem(style, "backgroundColorFileList", "@color/background_amoled")
                }

                // Pure black surfaces and bordered dialogs/popups across all AMOLED variants.
                if (name in AMOLED_BASE_STYLES) {
                    doc.upsertStyleItem(style, "android:windowBackground", PURE_BLACK)
                    doc.upsertStyleItem(style, "android:colorBackground", PURE_BLACK)
                    doc.upsertStyleItem(style, "android:colorBackgroundFloating", PURE_BLACK)
                    doc.upsertStyleItem(style, "android:alertDialogTheme", "@style/ZArchiver.BlackBorderAlertDialog")
                    doc.upsertStyleItem(style, "android:dialogTheme", "@style/ZArchiver.BlackBorderDialog")
                    doc.upsertStyleItem(style, "android:popupMenuStyle", "@style/ZArchiver.BlackBorderPopup")
                    doc.upsertStyleItem(style, "android:actionOverflowMenuStyle", "@style/ZArchiver.BlackBorderPopup")
                    doc.upsertStyleItem(style, "android:listDivider", "@drawable/zarchiver_border_divider")
                }

                // Pure-black bordered ActionBar on default AMOLED and on the Black (DarkGrey) toolbar option.
                if (name in BLACK_TOOLBAR_STYLES) {
                    doc.upsertStyleItem(style, "android:actionBarStyle", "@style/ZArchiver.BlackActionBar")
                    doc.upsertStyleItem(style, "colorPrimary", PURE_BLACK)
                    doc.upsertStyleItem(style, "colorPrimaryDark", PURE_BLACK)
                    doc.upsertStyleItem(style, "android:colorPrimary", PURE_BLACK)
                    doc.upsertStyleItem(style, "android:colorPrimaryDark", PURE_BLACK)
                }
            }
        }

        // 7. Force pure-black backgroundColorFileList across all API qualifier folders (blocks Dynamic Color overrides).
        for (path in STYLE_FILES) {
            if (!get(path, copy = false).exists()) continue
            document(path).use { doc ->
                val styles = doc.getElementsByTagName("style")
                for (i in 0 until styles.length) {
                    val style = styles.item(i) as? Element ?: continue
                    val name = style.getAttribute("name")
                    if (!name.contains("Dark") && !name.contains("Amoled")) continue

                    val items = style.getElementsByTagName("item")
                    for (j in 0 until items.length) {
                        val item = items.item(j) as? Element ?: continue
                        if (item.getAttribute("name") == "backgroundColorFileList") {
                            item.textContent = "@color/background_amoled"
                        }
                    }

                    if (path == "res/values-v31/styles.xml" && name in AMOLED_BASE_STYLES) {
                        doc.upsertStyleItem(style, "backgroundColorFileList", "@color/background_amoled")
                        doc.upsertStyleItem(style, "android:windowBackground", PURE_BLACK)
                        doc.upsertStyleItem(style, "android:colorBackground", PURE_BLACK)
                        doc.upsertStyleItem(style, "android:colorBackgroundFloating", PURE_BLACK)
                    }
                }
            }
        }

        // 8. Switch manifest fallback theme from Dark to AMOLED so launch flash and InstallApkDlg stay black.
        document("AndroidManifest.xml").use { doc ->
            for (tag in listOf("application", "activity")) {
                val nodes = doc.getElementsByTagName(tag)
                for (i in 0 until nodes.length) {
                    val element = nodes.item(i) as Element
                    if (element.getAttribute("android:theme") == DARK_MANIFEST_THEME) {
                        element.setAttribute("android:theme", AMOLED_MANIFEST_THEME)
                    }
                }
            }
        }
    }
}

/**
 * 3. Renames "Dark Grey" -> "Black" in Toolbar color and sets its picker swatch to #FF000000.
 */
@Suppress("unused")
val zarchiverProBlackToolbarOptionPatch = bytecodePatch(
    name = "Black toolbar color option",
    description = "Turns the 'Dark Grey' entry in Toolbar color into 'Black' (#000000) with a pure-black swatch.",
) {
    compatibleWith(ZARCHIVER_PRO)
    dependsOn(zarchiverProPureBlackBordersPatch)

    execute {
        val clinit = colorAdapterClinitFingerprint.method
        val instructions = clinit.instructions.toList()

        val darkGreyIndex = instructions.indexOfFirst {
            it.opcode == Opcode.CONST_STRING &&
                ((it as ReferenceInstruction).reference as? StringReference)?.string == "Dark Grey"
        }
        if (darkGreyIndex < 0) {
            throw PatchException("ZArchiver Pro: 'Dark Grey' string not found in color adapter <clinit>")
        }

        val sputIndex = instructions.indexOfFirst {
            it.opcode == Opcode.SPUT_OBJECT &&
                ((it as ReferenceInstruction).reference as? FieldReference)?.type == "[I"
        }
        if (sputIndex < 0) {
            throw PatchException("ZArchiver Pro: color int[] sput-object not found in color adapter <clinit>")
        }

        val arrReg = (instructions[sputIndex] as OneRegisterInstruction).registerA
        val freeRegs = (0..15).filter { it != arrReg }
        val idxReg = freeRegs[0]
        val valReg = freeRegs[1]

        // Insert after fill-array-data (before sput-object) first so darkGreyIndex never shifts.
        clinit.addInstructions(
            sputIndex,
            """
            const/16 v$idxReg, 0x14
            const v$valReg, -0x1000000
            aput v$valReg, v$arrReg, v$idxReg
            """.trimIndent(),
        )

        val darkGreyReg = (instructions[darkGreyIndex] as OneRegisterInstruction).registerA
        clinit.replaceInstruction(darkGreyIndex, "const-string v$darkGreyReg, \"Black\"")
    }
}

private fun Document.upsertStyle(name: String, parent: String): Element {
    val styles = getElementsByTagName("style")
    for (i in 0 until styles.length) {
        val style = styles.item(i) as? Element ?: continue
        if (style.getAttribute("name") == name) return style
    }
    val style = createElement("style")
    style.setAttribute("name", name)
    style.setAttribute("parent", parent)
    documentElement.appendChild(style)
    return style
}

private fun Document.upsertStyleItem(style: Element, itemName: String, itemValue: String) {
    val items = style.getElementsByTagName("item")
    for (i in 0 until items.length) {
        val item = items.item(i) as? Element ?: continue
        if (item.getAttribute("name") == itemName) {
            item.textContent = itemValue
            return
        }
    }
    val newItem = createElement("item")
    newItem.setAttribute("name", itemName)
    newItem.textContent = itemValue
    style.appendChild(newItem)
}
