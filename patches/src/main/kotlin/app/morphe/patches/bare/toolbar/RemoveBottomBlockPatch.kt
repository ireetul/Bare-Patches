package app.morphe.patches.bare.toolbar

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.Compatibility
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.mutableClassDefBy
import app.morphe.patcher.patch.patch
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.RegisterRangeInstruction
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference

private const val COMPOSITOR_VIEW_HOLDER =
    "Lorg/chromium/chrome/browser/compositor/CompositorViewHolder;"
private const val BROWSER_CONTROLS_MANAGER = "Lce2;"
private const val TOP_TOOLBAR_VIEW_BINDER = "Lzfh;"
private const val BOTTOM_CHIN_SCENE_LAYER = "Lpf5;"

private fun forceReturnZero(method: MutableMethod) {
    method.addInstructions(
        0,
        """
            const/4 v0, 0x0
            return v0
        """.trimIndent(),
    )
}

@Suppress("unused")
val removeBottomBlockPatch = patch(
    name = "Remove bottom address bar block",
    description = "Prevents CompositorViewHolder from shrinking WebContents above the bottom bar while preserving scroll-to-hide.",
) {
    compatibleWith(
        Compatibility(
            name = "Bare Browser",
            packageName = "org.barebrowser",
        ),
    )

    execute {
        val cvhClass = mutableClassDefBy(COMPOSITOR_VIEW_HOLDER)

        // -------------------------------------------------------------------------
        // 1. CompositorViewHolder.W(Tab): stop subtracting bottom controls heights
        //    (Lce2;->z and Lce2;->A) from WebContents.l2(width, height).
        // -------------------------------------------------------------------------
        val updateWebContentsSize = cvhClass.methods.firstOrNull {
            it.name == "W" &&
                it.parameterTypes == listOf("Lorg/chromium/chrome/browser/tab/Tab;") &&
                it.returnType == "V"
        } ?: throw PatchException("W(Tab)V not found in $COMPOSITOR_VIEW_HOLDER.")

        val wInsns = updateWebContentsSize.implementation?.instructions
            ?: throw PatchException("$COMPOSITOR_VIEW_HOLDER.W has no implementation.")

        val bottomHeightReads = wInsns.indices.mapNotNull { idx ->
            val insn = wInsns[idx]
            if (insn.opcode != Opcode.IGET) return@mapNotNull null
            val ref = (insn as ReferenceInstruction).reference as FieldReference
            if (ref.definingClass == BROWSER_CONTROLS_MANAGER &&
                ref.type == "I" &&
                (ref.name == "z" || ref.name == "A")
            ) {
                idx to (insn as TwoRegisterInstruction).registerA
            } else {
                null
            }
        }
        if (bottomHeightReads.size < 2) {
            throw PatchException(
                "Expected Lce2;->z and Lce2;->A reads in $COMPOSITOR_VIEW_HOLDER.W, found ${bottomHeightReads.size}.",
            )
        }
        for ((idx, dstReg) in bottomHeightReads.sortedByDescending { it.first }) {
            updateWebContentsSize.addInstructions(idx + 1, "const/16 v$dstReg, 0x0")
        }

        // -------------------------------------------------------------------------
        // 2. CompositorViewHolder.L(): never let bottom controls flip V:Z
        //    (mControlsResizeView) to true.
        // -------------------------------------------------------------------------
        val updateControlsResizeView = cvhClass.methods.firstOrNull {
            it.name == "L" && it.parameterTypes.isEmpty() && it.returnType == "V"
        } ?: throw PatchException("L()V not found in $COMPOSITOR_VIEW_HOLDER.")

        val lInsns = updateControlsResizeView.implementation?.instructions
            ?: throw PatchException("$COMPOSITOR_VIEW_HOLDER.L has no implementation.")

        val bottomCheckIfGtIdx = (1..lInsns.lastIndex).firstOrNull { idx ->
            val insn = lInsns[idx]
            if (insn.opcode != Opcode.IF_GT) return@firstOrNull false
            val prev = lInsns[idx - 1]
            if (prev.opcode != Opcode.IGET) return@firstOrNull false
            val ref = (prev as ReferenceInstruction).reference as FieldReference
            ref.definingClass == BROWSER_CONTROLS_MANAGER && ref.name == "A" && ref.type == "I"
        } ?: throw PatchException("Bottom controls resize check not found in $COMPOSITOR_VIEW_HOLDER.L.")

        val visibleBottomReg = (lInsns[bottomCheckIfGtIdx] as TwoRegisterInstruction).registerA
        updateControlsResizeView.addInstructions(bottomCheckIfGtIdx, "const/16 v$visibleBottomReg, 0x0")

        // -------------------------------------------------------------------------
        // 3. CompositorViewHolder.O(): keep ContentView child bottomMargin at 0.
        // -------------------------------------------------------------------------
        val updateContentChildren = cvhClass.methods.firstOrNull {
            it.name == "O" && it.parameterTypes.isEmpty() && it.returnType == "V"
        } ?: throw PatchException("O()V not found in $COMPOSITOR_VIEW_HOLDER.")

        val oInsns = updateContentChildren.implementation?.instructions
            ?: throw PatchException("$COMPOSITOR_VIEW_HOLDER.O has no implementation.")

        val fCallIdx = oInsns.indexOfFirst { insn ->
            insn.opcode == Opcode.INVOKE_VIRTUAL &&
                ((insn as ReferenceInstruction).reference as MethodReference).let { ref ->
                    ref.definingClass == BROWSER_CONTROLS_MANAGER &&
                        ref.name == "f" &&
                        ref.parameterTypes.isEmpty() &&
                        ref.returnType == "I"
                }
        }
        if (fCallIdx < 0) {
            throw PatchException("Lce2;->f()I call not found in $COMPOSITOR_VIEW_HOLDER.O.")
        }

        val intToFloatIdx = ((fCallIdx + 1)..minOf(oInsns.lastIndex, fCallIdx + 8)).firstOrNull { idx ->
            oInsns[idx].opcode == Opcode.INT_TO_FLOAT
        } ?: throw PatchException("int-to-float after Lce2;->f()I not found in $COMPOSITOR_VIEW_HOLDER.O.")

        val bottomMarginFloatReg = (oInsns[intToFloatIdx] as TwoRegisterInstruction).registerA
        updateContentChildren.addInstructions(intToFloatIdx + 1, "const/16 v$bottomMarginFloatReg, 0x0")

        // -------------------------------------------------------------------------
        // 4. Disable C++ EdgeToEdgeBottomChinSceneLayer (Lpf5;).
        // -------------------------------------------------------------------------
        val bottomChinShowing = mutableClassDefBy(BOTTOM_CHIN_SCENE_LAYER).methods.firstOrNull {
            it.name == "o1" && it.parameterTypes.isEmpty() && it.returnType == "Z"
        } ?: throw PatchException("o1()Z not found in $BOTTOM_CHIN_SCENE_LAYER.")
        forceReturnZero(bottomChinShowing)

        // -------------------------------------------------------------------------
        // 5. Zero C++ TopToolbarSceneLayer backdrop, URL color, and shadow.
        // -------------------------------------------------------------------------
        val binderClass = mutableClassDefBy(TOP_TOOLBAR_VIEW_BINDER)
        var binderMethod: MutableMethod? = null
        var binderJniIdx = -1
        for (method in binderClass.methods) {
            if (method.parameterTypes != listOf("Ljava/lang/Object;", "Ljava/lang/Object;", "Ljava/lang/Object;") ||
                method.returnType != "V"
            ) {
                continue
            }
            val insns = method.implementation?.instructions ?: continue
            val idx = insns.indexOfFirst { insn ->
                insn.opcode == Opcode.INVOKE_STATIC_RANGE &&
                    ((insn as ReferenceInstruction).reference as MethodReference).let { ref ->
                        ref.definingClass == "LJ/N;" && ref.name == "VFFFIIIIJOOZZZ"
                    }
            }
            if (idx >= 0) {
                binderMethod = method
                binderJniIdx = idx
                break
            }
        }
        val targetMethod = binderMethod
            ?: throw PatchException("LJ/N;->VFFFIIIIJOOZZZ caller not found in $TOP_TOOLBAR_VIEW_BINDER.")
        val insns = targetMethod.implementation?.instructions
            ?: throw PatchException("$TOP_TOOLBAR_VIEW_BINDER.${targetMethod.name} has no implementation.")
        val startReg = (insns[binderJniIdx] as RegisterRangeInstruction).startRegister

        val toolbarBgReg = startReg + 4    // Ligh.e (TOOLBAR_BACKGROUND_COLOR)
        val urlBarColorReg = startReg + 6  // Ligh.f (URL_BAR_COLOR)
        val showShadowReg = startReg + 11  // Ligh.d (SHOW_SHADOW)

        targetMethod.addInstructions(
            binderJniIdx,
            """
                const/16 v$toolbarBgReg, 0x0
                const/16 v$urlBarColorReg, 0x0
                const/16 v$showShadowReg, 0x0
            """.trimIndent(),
        )
    }
}
