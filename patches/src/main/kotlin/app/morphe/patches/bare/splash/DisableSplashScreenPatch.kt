package app.morphe.patches.bare.splash

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.Compatibility
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.classDefBy
import app.morphe.patcher.patch.classDefForEach
import app.morphe.patcher.patch.decode
import app.morphe.patcher.patch.document
import app.morphe.patcher.patch.mutableClassDefBy
import app.morphe.patcher.patch.patch
import app.morphe.patcher.patch.resourceFile
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.iface.instruction.NarrowLiteralInstruction
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.RegisterRangeInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodImplementation
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction10x
import org.w3c.dom.Document
import org.w3c.dom.Element
import java.io.File
import java.nio.charset.StandardCharsets
import javax.xml.parsers.DocumentBuilderFactory

private const val ANDROID_NAMESPACE = "http://schemas.android.com/apk/res/android"
private const val CHROME_TABBED_ACTIVITY_TYPE = "Lorg/chromium/chrome/browser/ChromeTabbedActivity;"
private const val CHROME_TABBED_ACTIVITY_NAME = "org.chromium.chrome.browser.ChromeTabbedActivity"
private const val STARTUP_PROGRESS_PREF = "Bare.StartupProgress"
private const val CLEAR_ON_EXIT_VEIL_PREF = "Bare.ClearOnExit.VeilPending"
private const val ANDROID_ID_CONTENT = 0x1020002

private const val BASE_STYLES_PATH = "res/values/styles.xml"
private const val NIGHT_STYLES_PATH = "res/values-night/styles.xml"
private const val FALLBACK_LIGHT_BACKDROP_COLOR = "#fff7f8fc"
private const val NIGHT_BACKDROP_COLOR = "@android:color/black"

private fun FieldReference.toSmali() = "$definingClass->$name:$type"

private fun Element.getAndroidAttribute(name: String): String =
    getAttribute("android:$name").ifEmpty {
        getAttributeNS(ANDROID_NAMESPACE, name)
    }

private fun parseXmlReadOnly(file: File): Document =
    DocumentBuilderFactory.newInstance().apply {
        isNamespaceAware = true
    }.newDocumentBuilder().parse(file)

private fun Instruction.isLayoutInflateCall(): Boolean {
    if (opcode != Opcode.INVOKE_VIRTUAL && opcode != Opcode.INVOKE_VIRTUAL_RANGE) return false
    val ref = (this as ReferenceInstruction).reference as? MethodReference ?: return false
    return ref.definingClass == "Landroid/view/LayoutInflater;" &&
        ref.name == "inflate" &&
        ref.parameterTypes.map(CharSequence::toString) == listOf("I", "Landroid/view/ViewGroup;", "Z") &&
        ref.returnType == "Landroid/view/View;"
}

private fun Method.isVeilShowMethod(): Boolean {
    if (!AccessFlags.STATIC.isSet(accessFlags) || returnType != "V") return false
    val insns = implementation?.instructions?.toList() ?: return false
    val hasContentId = insns.any {
        it is NarrowLiteralInstruction && it.narrowLiteral == ANDROID_ID_CONTENT
    }
    return hasContentId && insns.any { it.isLayoutInflateCall() }
}

private fun extractVeilLayoutId(method: Method): Int? {
    val insns = method.implementation?.instructions?.toList() ?: return null
    val inflateIdx = insns.indexOfFirst { it.isLayoutInflateCall() }
    if (inflateIdx < 0) return null

    val layoutIdReg = when (val inflateInsn = insns[inflateIdx]) {
        is FiveRegisterInstruction -> inflateInsn.registerD
        is RegisterRangeInstruction -> inflateInsn.startRegister + 1
        else -> return null
    }

    for (i in (inflateIdx - 1) downTo maxOf(0, inflateIdx - 12)) {
        val insn = insns[i]
        if (insn is OneRegisterInstruction &&
            insn is NarrowLiteralInstruction &&
            insn.registerA == layoutIdReg &&
            (insn.narrowLiteral ushr 24) == 0x7f
        ) {
            return insn.narrowLiteral
        }
    }
    return null
}

private fun resolvePublicEntryName(publicFile: File, type: String, resId: Int): String? {
    if (!publicFile.isFile) return null
    val doc = parseXmlReadOnly(publicFile)
    val entries = doc.getElementsByTagName("public")
    for (i in 0 until entries.length) {
        val el = entries.item(i) as? Element ?: continue
        if (el.getAttribute("type") != type) continue
        val parsedId = el.getAttribute("id")
            .trim()
            .removePrefix("0x")
            .removePrefix("0X")
            .toLongOrNull(16)
            ?.toInt()
        if (parsedId == resId) {
            return el.getAttribute("name").trim().takeIf { it.isNotEmpty() }
        }
    }
    return null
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

private fun applySplashStyleItems(
    doc: Document,
    styleEl: Element,
    backdropColor: String,
) {
    upsertStyleItem(doc, styleEl, "android:windowSplashScreenBackground", backdropColor)
    upsertStyleItem(doc, styleEl, "android:windowBackground", backdropColor)
    upsertStyleItem(doc, styleEl, "android:windowSplashScreenAnimatedIcon", "@android:color/transparent")
    upsertStyleItem(doc, styleEl, "android:windowSplashScreenAnimationDuration", "0")
}

private fun findUniqueStyleOrNull(
    stylesDoc: Document,
    themeName: String,
    relativePath: String,
): Element? {
    val styles = stylesDoc.getElementsByTagName("style")
    val matches = (0 until styles.length)
        .asSequence()
        .map { styles.item(it) as Element }
        .filter { it.getAttribute("name") == themeName }
        .toList()

    if (matches.size > 1) {
        throw PatchException(
            "Ambiguous style name '$themeName' (${matches.size} matches in $relativePath).",
        )
    }
    return matches.singleOrNull()
}

private fun patchExistingStyleFile(
    relativePath: String,
    themeName: String,
    backdropColor: String,
): Boolean {
    var patched = false
    document(relativePath).use { stylesDoc ->
        val targetStyle = findUniqueStyleOrNull(stylesDoc, themeName, relativePath) ?: return@use
        applySplashStyleItems(stylesDoc, targetStyle, backdropColor)
        patched = true
    }
    return patched
}

@Suppress("unused")
val disableSplashScreenPatch = patch(
    name = "Disable launch splash animation",
    description = "Removes the cold-start pulsing leaf veil, startup progress overlay, and splash icon while using Bare's light surface color in Light mode and pure black in Dark/AMOLED mode.",
) {
    compatibleWith(
        Compatibility(
            name = "Bare Browser",
            packageName = "org.barebrowser",
        ),
    )

    execute {
        // 1. Bytecode: Suppress Bare's clear-on-exit startup veil (bare_clear_veil / Lj21;->b)
        //    so the pulsing BareAnimatedLogoView never attaches on cold start, while allowing
        //    background cleanup and VeilPending reset (Lj21;->a) to run normally.
        val veilMatches = mutableListOf<Pair<String, Method>>()
        classDefForEach { classDef ->
            val hasVeilPref = classDef.methods.any { method ->
                method.implementation?.instructions?.any { insn ->
                    (insn.opcode == Opcode.CONST_STRING || insn.opcode == Opcode.CONST_STRING_JUMBO) &&
                        ((insn as ReferenceInstruction).reference as StringReference).string == CLEAR_ON_EXIT_VEIL_PREF
                } == true
            }
            if (!hasVeilPref) return@classDefForEach

            classDef.methods.forEach { method ->
                if (method.isVeilShowMethod()) {
                    veilMatches += classDef.type to method
                }
            }
        }

        if (veilMatches.isEmpty()) {
            throw PatchException("Could not resolve Bare clear-on-exit veil show method.")
        }
        if (veilMatches.size > 1) {
            throw PatchException(
                "Ambiguous Bare clear-on-exit veil show method (${veilMatches.size} matches).",
            )
        }

        val (veilClassType, veilShowOriginal) = veilMatches.single()
        val veilLayoutId = extractVeilLayoutId(veilShowOriginal)
        val veilClass = mutableClassDefBy(veilClassType)
        val veilParams = veilShowOriginal.parameterTypes.map(CharSequence::toString)
        val veilShowMethod = veilClass.methods.single {
            it.name == veilShowOriginal.name &&
                it.returnType == veilShowOriginal.returnType &&
                it.parameterTypes.map(CharSequence::toString) == veilParams
        }
        veilShowMethod.addInstructions(0, "return-void")

        // 2. Bytecode: Mark Bare's startup progress overlay as already completed
        //    (Ljf1;->k = true) at class load. This skips M1()'s black 0x7f0706d6
        //    background, 288dp leaf LayerDrawable, progress overlay, and hold delay.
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

        // 3. Resources (Option B): Patch ChromeTabbedActivity's existing theme in place
        //    with Bare's light surface color (0x7f070041) for Light mode and pure black
        //    in res/values-night/styles.xml for Dark & Dark AMOLED, adding zero new public.xml IDs.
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

        val decodedStylePaths = decode("res/values*/styles.xml")
            .map { it.replace('\\', '/') }
            .toSet()

        // Dynamically resolve Bare's light surface color (0x7f070041) from the veil layout;
        // fall back cleanly to #fff7f8fc if path-shrunk layout decoding uses a non-standard path.
        var lightBackdropColor = FALLBACK_LIGHT_BACKDROP_COLOR
        if (veilLayoutId != null) {
            val publicFile = resourceFile("res/values/public.xml", copy = false)
            val layoutName = resolvePublicEntryName(publicFile, "layout", veilLayoutId)
            if (layoutName != null) {
                val layoutPath = decode("res/layout/$layoutName.xml").firstOrNull()
                if (layoutPath != null) {
                    val layoutFile = resourceFile(layoutPath, copy = false)
                    if (layoutFile.isFile) {
                        val bg = parseXmlReadOnly(layoutFile)
                            .documentElement
                            ?.getAndroidAttribute("background")
                            ?.trim()
                            .orEmpty()
                        if (bg.startsWith("@color/") || bg.startsWith("#")) {
                            lightBackdropColor = bg
                        }
                    }
                }
            }
        }

        var baseParent = ""
        val baseItems = mutableListOf<Pair<String, String>>()
        document(BASE_STYLES_PATH).use { stylesDoc ->
            val baseStyle = findUniqueStyleOrNull(stylesDoc, themeName, BASE_STYLES_PATH)
                ?: throw PatchException("Theme style '$themeName' not found in $BASE_STYLES_PATH.")

            baseParent = baseStyle.getAttribute("parent").trim()
            val children = baseStyle.childNodes
            for (i in 0 until children.length) {
                val child = children.item(i) as? Element ?: continue
                if (child.tagName == "item") {
                    val itemName = child.getAttribute("name").trim()
                    if (itemName.isNotEmpty()) {
                        baseItems += itemName to child.textContent
                    }
                }
            }

            applySplashStyleItems(stylesDoc, baseStyle, lightBackdropColor)
        }

        val needle = "name=\"$themeName\""
        for (path in decodedStylePaths) {
            if (path == BASE_STYLES_PATH || path == NIGHT_STYLES_PATH) continue
            val styleFile = resourceFile(path, copy = false)
            if (!styleFile.isFile) continue
            if (!styleFile.readText(StandardCharsets.UTF_8).contains(needle)) continue

            val qualifiers = path.substringAfter("res/").substringBefore('/').split('-')
            val backdropColor = if ("night" in qualifiers) NIGHT_BACKDROP_COLOR else lightBackdropColor
            patchExistingStyleFile(path, themeName, backdropColor)
        }

        val nightStylesFile = resourceFile(NIGHT_STYLES_PATH)
        if (!nightStylesFile.isFile) {
            nightStylesFile.parentFile?.mkdirs()
            nightStylesFile.writeText(
                "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<resources />\n",
                StandardCharsets.UTF_8,
            )
        }

        document(NIGHT_STYLES_PATH).use { nightDoc ->
            val existingNightStyle = findUniqueStyleOrNull(nightDoc, themeName, NIGHT_STYLES_PATH)
            val nightStyle = existingNightStyle ?: nightDoc.createElement("style").apply {
                setAttribute("name", themeName)
                if (baseParent.isNotEmpty()) {
                    setAttribute("parent", baseParent)
                }
                baseItems.forEach { (itemName, itemValue) ->
                    upsertStyleItem(nightDoc, this, itemName, itemValue)
                }
                nightDoc.documentElement.appendChild(this)
            }
            applySplashStyleItems(nightDoc, nightStyle, NIGHT_BACKDROP_COLOR)
        }
    }
}
