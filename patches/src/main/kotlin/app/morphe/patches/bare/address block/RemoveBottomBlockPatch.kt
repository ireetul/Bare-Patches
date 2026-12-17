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
import com.android.tools.smali.dexlib2.iface.reference.MethodReference

private const val TOP_TOOLBAR_VIEW_BINDER = "Lzfh;"
private const val BOTTOM_CHIN_SCENE_LAYER = "Lpf5;"
private const val RG5_SOLID_SCENE_LAYER = "Lrg5;"
private const val TAB_WEB_CONTENTS_DELEGATE =
    "Lorg/chromium/chrome/browser/tab/TabWebContentsDelegateAndroidImpl;"

// Toggle individual block/viewport suspects here.
private const val ZERO_DELEGATE_BOTTOM_HEIGHT = true   // Untested on-device in v2/v3
private const val DISABLE_CONTROLS_RESIZE_VIEW = false // Already tested in v3 (didn't remove block)
private const val DISABLE_BOTTOM_CHIN_LAYER = true     // Lpf5;->o1()Z
private const val ZERO_COMPOSITOR_TOOLBAR_BG = true    // Lzfh;->d bg/url/shadow (keeps VISIBLE intact)
private const val DISABLE_RG5_SOLID_LAYER = false      // Lrg5;->o1()Z (quick test if block remains)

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
    description = "Isolated patch to remove the solid block behind Bare Browser's bottom address bar and test full-height rendering.",
) {
    compatibleWith(
        Compatibility(
            name = "Bare Browser",
            packageName = "org.barebrowser",
        ),
    )

    execute {
        val delegateClass by lazy { mutableClassDefBy(TAB_WEB_CONTENTS_DELEGATE) }

        // 1. Report 0 bottom controls height to WebContents/Blink.
        if (ZERO_DELEGATE_BOTTOM_HEIGHT) {
            val getBottomHeight = delegateClass.methods.firstOrNull {
                it.name == "getBottomControlsHeight" && it.parameterTypes.isEmpty() && it.returnType == "I"
            } ?: throw PatchException("getBottomControlsHeight()I not found in $TAB_WEB_CONTENTS_DELEGATE.")
            forceReturnZero(getBottomHeight)

            delegateClass.methods.firstOrNull {
                it.name == "getBottomControlsMinHeight" && it.parameterTypes.isEmpty() && it.returnType == "I"
            }?.let(::forceReturnZero)
        }

        // 2. Optional: controlsResizeView() -> false.
        if (DISABLE_CONTROLS_RESIZE_VIEW) {
            val controlsResizeView = delegateClass.methods.firstOrNull {
                it.name == "controlsResizeView" && it.parameterTypes.isEmpty() && it.returnType == "Z"
            } ?: throw PatchException("controlsResizeView()Z not found in $TAB_WEB_CONTENTS_DELEGATE.")
            forceReturnZero(controlsResizeView)
        }

        // 3. Disable C++ EdgeToEdgeBottomChinSceneLayer (Lpf5;).
        if (DISABLE_BOTTOM_CHIN_LAYER) {
            val bottomChinShowing = mutableClassDefBy(BOTTOM_CHIN_SCENE_LAYER).methods.firstOrNull {
                it.name == "o1" && it.parameterTypes.isEmpty() && it.returnType == "Z"
            } ?: throw PatchException("o1()Z not found in $BOTTOM_CHIN_SCENE_LAYER.")
            forceReturnZero(bottomChinShowing)
        }

        // 4. Zero C++ TopToolbarSceneLayer backdrop, URL color, and shadow (keep VISIBLE intact).
        if (ZERO_COMPOSITOR_TOOLBAR_BG) {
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

        // 5. Optional: disable sibling solid-color SceneLayer (Lrg5;) to test if it paints the strip.
        if (DISABLE_RG5_SOLID_LAYER) {
            val rg5Showing = mutableClassDefBy(RG5_SOLID_SCENE_LAYER).methods.firstOrNull {
                it.name == "o1" && it.parameterTypes.isEmpty() && it.returnType == "Z"
            } ?: throw PatchException("o1()Z not found in $RG5_SOLID_SCENE_LAYER.")
            forceReturnZero(rg5Showing)
        }
    }
}
