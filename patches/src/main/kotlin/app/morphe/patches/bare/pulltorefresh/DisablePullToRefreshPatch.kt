package app.morphe.patches.bare.pulltorefresh

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.extensions.InstructionExtensions.addInstructionsWithLabels
import app.morphe.patcher.extensions.InstructionExtensions.instructions
import app.morphe.patcher.patch.Compatibility
import app.morphe.patcher.patch.bytecodePatch
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference

private val swipeRefreshStartFingerprint = Fingerprint(
    returnType = "Z",
    custom = { method, classDef ->
        if (method.name != "start") return@Fingerprint false
        if (AccessFlags.STATIC.isSet(method.accessFlags) ||
            AccessFlags.ABSTRACT.isSet(method.accessFlags)
        ) {
            return@Fingerprint false
        }
        if (method.parameterTypes.size != 2 ||
            method.parameterTypes[0] != "I" ||
            method.parameterTypes[1] != "I"
        ) {
            return@Fingerprint false
        }
        if ("Lorg/chromium/ui/OverscrollRefreshHandler;" !in classDef.interfaces) {
            return@Fingerprint false
        }
        classDef.instanceFields.any { it.type == "Lorg/chromium/chrome/browser/tab/Tab;" }
    },
)

@Suppress("unused")
val disablePullToRefreshPatch = bytecodePatch(
    name = "Disable pull-to-refresh",
    description = "Disables the pull-to-refresh overscroll gesture while keeping edge navigation gestures intact.",
) {
    compatibleWith(
        Compatibility(
            name = "Bare Browser",
            packageName = "org.barebrowser",
        ),
    )

    execute {
        val startMethod = swipeRefreshStartFingerprint.method
        val impl = startMethod.implementation
            ?: error("${startMethod.definingClass}->start(II)Z has no implementation")
        val p0Reg = impl.registerCount - 3
        check(p0Reg >= 1) {
            "Expected at least 1 local register in ${startMethod.definingClass}->start(II)Z"
        }

        // Resolve SwipeRefreshHandler's overscroll action field (s) so it is cleared to NONE (0).
        val actionField = startMethod.instructions
            .take(5)
            .firstOrNull { insn ->
                insn.opcode == Opcode.IPUT &&
                    ((insn as ReferenceInstruction).reference as FieldReference).let {
                        it.definingClass == startMethod.definingClass && it.type == "I"
                    }
            }
            ?.let { ((it as ReferenceInstruction).reference as FieldReference).name }

        val injectedSmali = listOfNotNull(
            "add-int/lit8 v0, p1, -0x1",
            "if-nez v0, :disable_ptr_allow",
            "const/4 v0, 0x0",
            actionField?.takeIf { p0Reg < 16 }?.let {
                "iput v0, p0, ${startMethod.definingClass}->$it:I"
            },
            "return v0",
            ":disable_ptr_allow",
        ).joinToString("\n")

        startMethod.addInstructionsWithLabels(0, injectedSmali)
    }
}
