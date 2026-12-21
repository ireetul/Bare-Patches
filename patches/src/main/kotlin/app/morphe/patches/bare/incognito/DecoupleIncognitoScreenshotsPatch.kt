package app.morphe.patches.bare.incognito

import app.morphe.patcher.extensions.InstructionExtensions.replaceInstruction
import app.morphe.patcher.fingerprint
import app.morphe.patcher.patch.Compatibility
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.patch.mutableClassDefBy
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference

private const val BARE_INCOGNITO_SETTINGS =
    "Lorg/chromium/chrome/browser/privacy/settings/BareIncognitoSettings;"
private const val CHROME_SWITCH_PREFERENCE =
    "Lorg/chromium/components/browser_ui/settings/ChromeSwitchPreference;"
private const val PROFILE_TYPE =
    "Lorg/chromium/chrome/browser/profiles/Profile;"
private const val BLOCK_SCREENSHOTS_KEY = "Bare.Incognito.BlockScreenshots"

// Anchors ScreenshotProtectionController's Incognito policy method (Lsqd.g(Profile, Z)Z).
private val incognitoScreenshotPolicyFingerprint = fingerprint {
    returns("Z")
    parameters(PROFILE_TYPE, "Z")
    custom { method, _ ->
        if ((method.accessFlags and AccessFlags.STATIC.value) == 0) return@custom false
        val insns = method.implementation?.instructions ?: return@custom false
        var hasBlockScreenshotsKey = false
        var checksReauthProfile = false
        for (insn in insns) {
            when (insn.opcode) {
                Opcode.CONST_STRING, Opcode.CONST_STRING_JUMBO -> {
                    val str = ((insn as ReferenceInstruction).reference as? StringReference)?.string
                    if (str == BLOCK_SCREENSHOTS_KEY) hasBlockScreenshotsKey = true
                }
                Opcode.INVOKE_STATIC, Opcode.INVOKE_STATIC_RANGE -> {
                    val ref = (insn as ReferenceInstruction).reference as MethodReference
                    if (ref.parameterTypes == listOf(PROFILE_TYPE) && ref.returnType == "Z") {
                        checksReauthProfile = true
                    }
                }
                else -> Unit
            }
        }
        hasBlockScreenshotsKey && checksReauthProfile
    }
}

private fun neutralizeProfileReauthCheck(
    method: MutableMethod,
    expectedRef: MethodReference? = null,
): MethodReference {
    val insns = method.implementation?.instructions
        ?: throw PatchException("${method.definingClass}.${method.name} has no implementation.")

    val invokeIdx = insns.indices.firstOrNull { idx ->
        val insn = insns[idx]
        if (insn.opcode != Opcode.INVOKE_STATIC && insn.opcode != Opcode.INVOKE_STATIC_RANGE) {
            return@firstOrNull false
        }
        val ref = (insn as ReferenceInstruction).reference as MethodReference
        val matchesSignature = ref.parameterTypes == listOf(PROFILE_TYPE) && ref.returnType == "Z"
        matchesSignature && (expectedRef == null || ref == expectedRef)
    } ?: throw PatchException(
        "isIncognitoReauthEnabled(Profile)Z call not found in ${method.definingClass}.${method.name}.",
    )

    val moveIdx = invokeIdx + 1
    if (moveIdx >= insns.size || insns[moveIdx].opcode != Opcode.MOVE_RESULT) {
        throw PatchException(
            "Expected move-result after isIncognitoReauthEnabled call in ${method.definingClass}.${method.name}.",
        )
    }

    val matchedRef = (insns[invokeIdx] as ReferenceInstruction).reference as MethodReference
    val destReg = (insns[moveIdx] as OneRegisterInstruction).registerA
    val constZero = if (destReg <= 15) {
        "const/4 v$destReg, 0x0"
    } else {
        "const/16 v$destReg, 0x0"
    }

    method.replaceInstruction(moveIdx, constZero)
    method.replaceInstruction(invokeIdx, "nop")
    return matchedRef
}

@Suppress("unused")
val decoupleIncognitoScreenshotsPatch = bytecodePatch(
    name = "Decouple Incognito screenshot blocking",
    description = "Separates 'Block screenshots in Incognito' from 'Lock Incognito tabs' so screenshot blocking stays independently toggleable and only activates when explicitly enabled.",
) {
    compatibleWith(
        Compatibility(
            name = "Bare Browser",
            packageName = "org.barebrowser",
        ),
    )

    execute {
        // 1. Settings UI (BareIncognitoSettings.X1): stop Lock Incognito from forcing & disabling the toggle.
        val settingsClass = mutableClassDefBy(BARE_INCOGNITO_SETTINGS)
        val refreshPrefMethod = settingsClass.methods.firstOrNull { method ->
            method.parameterTypes == listOf(CHROME_SWITCH_PREFERENCE) &&
                method.returnType == "V" &&
                method.implementation?.instructions?.any { insn ->
                    (insn.opcode == Opcode.CONST_STRING || insn.opcode == Opcode.CONST_STRING_JUMBO) &&
                        ((insn as ReferenceInstruction).reference as? StringReference)?.string ==
                        BLOCK_SCREENSHOTS_KEY
                } == true
        } ?: throw PatchException("Block-screenshots preference refresh method not found in $BARE_INCOGNITO_SETTINGS.")

        val reauthEnabledRef = neutralizeProfileReauthCheck(refreshPrefMethod)

        // 2. Runtime policy (ScreenshotProtectionController / Lsqd.g): enforce FLAG_SECURE only when pref is ON.
        val policyMethod = incognitoScreenshotPolicyFingerprint.method
        neutralizeProfileReauthCheck(policyMethod, expectedRef = reauthEnabledRef)
    }
}
