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
import org.w3c.dom.Element
import java.nio.charset.StandardCharsets

private const val ANDROID_NAMESPACE = "http://schemas.android.com/apk/res/android"
private const val CHROME_TABBED_ACTIVITY_TYPE = "Lorg/chromium/chrome/browser/ChromeTabbedActivity;"
private const val CHROME_TABBED_ACTIVITY_NAME = "org.chromium.chrome.browser.ChromeTabbedActivity"
private const val STARTUP_PROGRESS_PREF = "Bare.StartupProgress"

private const val EMPTY_SPLASH_ICON_NAME = "morphe_empty_splash_icon"
private const val NO_SPLASH_THEME_NAME = "MorpheNoSplashTheme"

private fun FieldReference.toSmali() = "$definingClass->$name:$type"

private fun Element.getAndroidAttribute(name: String): String =
    getAttribute("android:$name").ifEmpty {
        getAttributeNS(ANDROID_NAMESPACE, name)
    }

private fun String.escapeXmlAttribute(): String =
    replace("&", "&amp;")
        .replace("\"", "&quot;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")

private fun writeNewResourceFile(path: String, content: String) {
    resourceFile(path, copy = false).apply {
        parentFile?.mkdirs()
        writeText(content, StandardCharsets.UTF_8)
    }
}

private fun buildEmptySplashIconXml(): String = """
    <?xml version="1.0" encoding="utf-8"?>
    <vector xmlns:android="$ANDROID_NAMESPACE"
        android:width="1dp"
        android:height="1dp"
        android:viewportWidth="1"
        android:viewportHeight="1">
        <path
            android:fillColor="#00000000"
            android:pathData="M0,0h1v1h-1z" />
    </vector>
""".trimIndent() + "\n"

private fun buildBaseWrapperStyleXml(parentTheme: String): String = """
    <?xml version="1.0" encoding="utf-8"?>
    <resources>
        <style name="$NO_SPLASH_THEME_NAME" parent="${parentTheme.escapeXmlAttribute()}" />
    </resources>
""".trimIndent() + "\n"

private fun buildV31WrapperStyleXml(parentTheme: String): String = """
    <?xml version="1.0" encoding="utf-8"?>
    <resources>
        <style name="$NO_SPLASH_THEME_NAME" parent="${parentTheme.escapeXmlAttribute()}">
            <item name="android:windowSplashScreenAnimatedIcon">@drawable/$EMPTY_SPLASH_ICON_NAME</item>
            <item name="android:windowSplashScreenAnimationDuration">0</item>
        </style>
    </resources>
""".trimIndent() + "\n"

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
        // 1. Bytecode: Initialize Bare's startup-progress-done flag (Ljf1;->k = true)
        //    at class load. This skips M1()'s 288dp leaf LayerDrawable, the Ljf1
        //    startup overlay, and its 250ms–3000ms hold + fade-out delay.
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
            val impl = existingClinit.implementation
                ?: throw PatchException("${splashClass.type}-><clinit>()V has no implementation.")
            if (impl.registerCount < 1) {
                throw PatchException("${splashClass.type}-><clinit>()V has no registers to initialize ${doneField.name}.")
            }

            val returnIndices = impl.instructions.mapIndexedNotNull { idx, insn ->
                if (insn.opcode == Opcode.RETURN_VOID) idx else null
            }
            if (returnIndices.isEmpty()) {
                throw PatchException("No RETURN_VOID found in ${splashClass.type}-><clinit>()V.")
            }
            for (retIdx in returnIndices.asReversed()) {
                existingClinit.addInstructions(retIdx, initSmali)
            }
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

        // 2. Resources: Wrap ChromeTabbedActivity's theme with a 1x1 transparent
        //    vector icon and 0ms duration on API 31+, preserving the inherited
        //    DayNight background without touching obfuscated styles.xml.
        document("AndroidManifest.xml").use { manifest ->
            val activities = manifest.getElementsByTagName("activity")
            val tabbedActivity = (0 until activities.length)
                .asSequence()
                .map { activities.item(it) as Element }
                .firstOrNull { it.getAndroidAttribute("name") == CHROME_TABBED_ACTIVITY_NAME }
                ?: throw PatchException("$CHROME_TABBED_ACTIVITY_NAME not found in AndroidManifest.xml.")

            val originalTheme = tabbedActivity.getAndroidAttribute("theme").trim()
            if (originalTheme.isEmpty()) {
                throw PatchException("$CHROME_TABBED_ACTIVITY_NAME has no android:theme attribute.")
            }
            if (originalTheme == "@style/$NO_SPLASH_THEME_NAME") {
                return@use
            }

            writeNewResourceFile(
                "res/drawable/$EMPTY_SPLASH_ICON_NAME.xml",
                buildEmptySplashIconXml(),
            )
            writeNewResourceFile(
                "res/values/morphe_no_splash_styles.xml",
                buildBaseWrapperStyleXml(originalTheme),
            )
            writeNewResourceFile(
                "res/values-v31/morphe_no_splash_styles.xml",
                buildV31WrapperStyleXml(originalTheme),
            )

            tabbedActivity.setAttribute("android:theme", "@style/$NO_SPLASH_THEME_NAME")
        }
    }
}
