package app.morphe.patches.bare.toolbar

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.Compatibility
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.mutableClassDefBy
import app.morphe.patcher.patch.patch

private const val BOTTOM_CHIN_SCENE_LAYER = "Lgz1;"

@Suppress("unused")
val fixBottomBlockTransitionPatch = patch(
    name = "Fix bottom address bar transition flash",
    description = "Helper for Remove bottom address bar block. Disables the C++ EdgeToEdgeBottomChinSceneLayer (Lgz1) so it does not draw a solid block during Tab Switcher transitions.",
) {
    compatibleWith(
        Compatibility(
            name = "Bare Browser",
            packageName = "org.barebrowser",
        ),
    )

    execute {
        val chinLayerClass = mutableClassDefBy(BOTTOM_CHIN_SCENE_LAYER)

        // 1. Force d(Z)V (setIsVisible) to always receive false.
        val setVisibleMethod = chinLayerClass.methods.firstOrNull {
            it.name == "d" && it.parameterTypes == listOf("Z") && it.returnType == "V"
        } ?: throw PatchException("d(Z)V not found in $BOTTOM_CHIN_SCENE_LAYER.")

        setVisibleMethod.addInstructions(
            0,
            "const/4 p1, 0x0",
        )

        // 2. Force o1()Z (isSceneOverlayTreeShowing) to always return false.
        val isShowingMethod = chinLayerClass.methods.firstOrNull {
            it.name == "o1" && it.parameterTypes.isEmpty() && it.returnType == "Z"
        } ?: throw PatchException("o1()Z not found in $BOTTOM_CHIN_SCENE_LAYER.")

        isShowingMethod.addInstructions(
            0,
            """
                const/4 v0, 0x0
                return v0
            """.trimIndent(),
        )
    }
}
