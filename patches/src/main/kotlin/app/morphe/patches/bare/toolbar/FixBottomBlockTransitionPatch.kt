package app.morphe.patches.bare.toolbar

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.Compatibility
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.mutableClassDefBy
import app.morphe.patcher.patch.patch
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.MethodReference

private const val TOOLBAR_CONTROL_CONTAINER =
    "Lorg/chromium/chrome/browser/toolbar/top/ToolbarControlContainer;"

private fun forceTransparentBackgroundColor(method: MutableMethod) {
    val insns = method.implementation?.instructions
        ?: throw PatchException("${method.definingClass}.${method.name} has no implementation.")

    val setBgColorIndices = insns.indices.filter { idx ->
        val insn = insns[idx]
        insn.opcode == Opcode.INVOKE_VIRTUAL &&
            ((insn as ReferenceInstruction).reference as MethodReference).let { ref ->
                ref.definingClass == "Landroid/view/View;" &&
                    ref.name == "setBackgroundColor" &&
                    ref.parameterTypes == listOf("I")
            }
    }

    if (setBgColorIndices.isEmpty()) {
        throw PatchException("setBackgroundColor(I)V not found in ${method.definingClass}.${method.name}.")
    }

    for (idx in setBgColorIndices.asReversed()) {
        val colorReg = (insns[idx] as FiveRegisterInstruction).registerD
        method.addInstructions(idx, "const/16 v$colorReg, 0x0")
    }
}

@Suppress("unused")
val fixBottomBlockTransitionPatch = patch(
    name = "Fix bottom address bar transition flash",
    description = "Helper for Remove bottom address bar block. Forces ToolbarControlContainer background color to transparent during Tab Switcher transitions.",
) {
    compatibleWith(
        Compatibility(
            name = "Bare Browser",
            packageName = "org.barebrowser",
        ),
    )

    execute {
        val containerClass = mutableClassDefBy(TOOLBAR_CONTROL_CONTAINER)

        // 1. w(Z)V: called on Tab Switcher transition start/end.
        val transitionMethod = containerClass.methods.firstOrNull {
            it.name == "w" && it.parameterTypes == listOf("Z") && it.returnType == "V"
        } ?: throw PatchException("w(Z)V not found in $TOOLBAR_CONTROL_CONTAINER.")
        forceTransparentBackgroundColor(transitionMethod)

        // 2. x()V: re-applies solid theme color whenever G == true or o() > 0.
        val updateBgMethod = containerClass.methods.firstOrNull {
            it.name == "x" && it.parameterTypes.isEmpty() && it.returnType == "V"
        } ?: throw PatchException("x()V not found in $TOOLBAR_CONTROL_CONTAINER.")
        forceTransparentBackgroundColor(updateBgMethod)
    }
}
