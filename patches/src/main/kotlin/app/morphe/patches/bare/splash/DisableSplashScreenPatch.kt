package app.morphe.patches.bare.splash

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.Compatibility
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.classDefBy
import app.morphe.patcher.patch.document
import app.morphe.patcher.patch.mutableClassDefBy
import app.morphe.patcher.patch.patch
import app.morphe.patcher.patch.resourceFile
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodImplementation
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction10x
import org.w3c.dom.Document
import org.w3c.dom.Element
import java.nio.charset.StandardCharsets

private const val ANDROID_NAMESPACE = "http://schemas.android.com/apk/res/android"
private const val CHROME_TABBED_ACTIVITY_TYPE = "Lorg/chromium/chrome/browser/ChromeTabbedActivity;"
private const val CHROME_TABBED_ACTIVITY_NAME = "org.chromium.chrome.browser.ChromeTabbedActivity"
private const val STARTUP_PROGRESS_PREF = "Bare.StartupProgress"

private fun FieldReference.toSmali() = "$definingClass->$name:$type"

private fun Element.getAndroidAttribute(name: String): String =
    getAttribute("android:$name").ifEmpty {
        getAttributeNS(ANDROID_NAMESPACE, name)
    }

private fun upsertStyleItem(
    doc: Document,
    styleEl: Element,
    attrName: String,
    value: String,
) {
    val children = styleEl.childNodes
    for (i in 0 until children.length) {
        val node = children.item(i) as? Element ?: continue
        if (node.tagName == "item" && node.getAttribute("name") == attrName) {
            node.textContent = value
            return
        }
    }
    val item = doc.createElement("item").apply {
        setAttribute("name", attrName)
        textContent = value
    }
    styleEl.appendChild(item)
}

private fun patchThemeStyleFile(relativePath: String, themeName: String): Boolean {
    var patched = false
    document(relativePath).use { stylesDoc ->
        val styles = stylesDoc.getElementsByTagName("style")
        val matches = (0 until styles.length)
            .asSequence()
            .map { styles.item(it) as Element }
            .filter { it.getAttribute("name") == themeName }
            .toList()

        if (matches.isEmpty()) return@use
        if (matches.size > 1) {
            throw PatchException(
                "Ambiguous style name '$themeName' (${matches.size} matches in $relativePath).",
            )
        }

        val targetStyle = matches.single()
        upsertStyleItem(
            stylesDoc,
            targetStyle,
            "android:windowSplashScreenAnimatedIcon",
            "@android:color/transparent",
        )
        upsertStyleItem(
            stylesDoc,
            targetStyle,
            "android:windowSplashScreenAnimationDuration",
            "0",
        )
        patched = true
    }
    return patched
}

@Suppress("unused")
val disableSplashScreenPatch = patch(
    name = "Disable launch splash animation",
    description = "Removes the launch leaf logo, startup progress overlay, and artificial startup hold delay while keeping the theme-matched background.",
) {
    compatibleWith(
        Compatibility(
            name = "Bare Browser",
            packageName = "org.barebrowser",
        ),
    )

    execute {
        // 1. Bytecode: Mark Bare's startup progress overlay as already completed
        //    (Ljf1;->k = true) at class load. This skips M1()'s 288dp leaf
        //    LayerDrawable, the Ljf1 progress overlay, and its 250ms–3000ms hold.
        val tabbedClass = classDefBy(CHROME_TABBED_ACTIVITY_TYPE)
        var startupDoneField: FieldReference? = null

        for (method in tabbedClass.methods) {
            val insns = method.implementation?.instructions?.toList() ?: continue

            val prefIdx = insns.indexOfFirst { insn ->
                (insn.opcode == Opcode.CONST_STRING || insn.opcode == Opcode.CONST_STRING_JUMBO) &&
                    ((insn as ReferenceInstruction).reference as StringReference).string == STARTUP_PROGRESS_PREF
            }
            if (prefIdx < 0) continue

            val lookaheadEnd = minOf(insns.lastIndex, prefIdx + 45)
            val setsWindowBg = ((prefIdx + 1)..lookaheadEnd).any { idx ->
                val insn = insns[idx]
                insn.opcode == Opcode.INVOKE_VIRTUAL &&
                    ((insn as ReferenceInstruction).reference as MethodReference).let {
                        it.definingClass == "Landroid/view/Window;" &&
                            it.name == "setBackgroundDrawable"
                    }
            }
            if (!setsWindowBg) continue

            for (i in (prefIdx - 1) downTo maxOf(0, prefIdx - 12)) {
                val insn = insns[i]
                if (insn.opcode == Opcode.SGET_BOOLEAN) {
                    val ref = (insn as ReferenceInstruction).reference as FieldReference
                    if (ref.type == "Z") {
                        startupDoneField = ref
                        break
                    }
                }
            }
            if (startupDoneField != null) break
        }

        val doneField = startupDoneField
            ?: throw PatchException("Could not resolve Bare startup progress done flag in ChromeTabbedActivity.")

        val splashClass = mutableClassDefBy(doneField.definingClass)
        val initSmali = """
            const/4 v0, 0x1
            sput-boolean v0, ${doneField.toSmali()}
        """.trimIndent()

        val existingClinit = splashClass.methods.firstOrNull { it.name == "<clinit>" }
        if (existingClinit != null) {
            val regCount = existingClinit.implementation?.registerCount ?: 0
            if (regCount < 1) {
                throw PatchException("${splashClass.type}-><clinit>()V has no registers to initialize ${doneField.name}.")
            }
            existingClinit.addInstructions(0, initSmali)
        } else {
            val clinitMethod = MutableMethod(
                ImmutableMethod(
                    splashClass.type,
                    "<clinit>",
                    emptyList(),
                    "V",
                    AccessFlags.STATIC.value or AccessFlags.CONSTRUCTOR.value,
                    null,
                    null,
                    ImmutableMethodImplementation(
                        1,
                        listOf(ImmutableInstruction10x(Opcode.RETURN_VOID)),
                        null,
                        null,
                    ),
                ),
            )
            clinitMethod.addInstructions(0, initSmali)
            splashClass.methods.add(clinitMethod)
        }

        // 2. Resources: Resolve ChromeTabbedActivity's existing theme name and
        //    patch it in place in res/values/styles.xml (plus any values-*
        //    overrides) so no new public.xml entries are needed.
        val themeRef = document("AndroidManifest.xml").use { manifest ->
            val activities = manifest.getElementsByTagName("activity")
            (0 until activities.length)
                .asSequence()
                .map { activities.item(it) as Element }
                .firstOrNull { it.getAndroidAttribute("name") == CHROME_TABBED_ACTIVITY_NAME }
                ?.getAndroidAttribute("theme")
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
        } ?: throw PatchException("Could not resolve android:theme for $CHROME_TABBED_ACTIVITY_NAME.")

        if (themeRef.startsWith("@android:")) {
            throw PatchException("Cannot patch framework theme '$themeRef' directly.")
        }
        val themeName = themeRef.substringAfter("style/", missingDelimiterValue = "").trim()
        if (themeName.isEmpty()) {
            throw PatchException("Unsupported android:theme format: '$themeRef'.")
        }

        var patchedCount = 0
        if (patchThemeStyleFile("res/values/styles.xml", themeName)) {
            patchedCount++
        }

        val resDir = resourceFile("res/values/styles.xml", copy = false).parentFile?.parentFile
        val variantDirs = resDir?.listFiles()
            .orEmpty()
            .filter { it.isDirectory && it.name.startsWith("values-") }

        val needle = "name=\"$themeName\""
        for (dir in variantDirs) {
            val stylesFile = dir.resolve("styles.xml")
            if (!stylesFile.isFile) continue
            if (!stylesFile.readText(StandardCharsets.UTF_8).contains(needle)) continue
            if (patchThemeStyleFile("res/${dir.name}/styles.xml", themeName)) {
                patchedCount++
            }
        }

        if (patchedCount == 0) {
            throw PatchException("Theme style '$themeName' not found in res/values*/styles.xml.")
        }
    }
}
