package app.morphe.patches.bare.toolbar

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.Compatibility
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.mutableClassDefBy
import app.morphe.patcher.patch.patch

private const val SCROLLING_BOTTOM_VIEW_SCENE_LAYER = "Lasd;"

@Suppress("unused")
val fixBottomBlockTransitionPatch = patch(
    name = "Fix bottom address bar transition flash",
    description = "Helper for Remove bottom address bar block. Disables ScrollingBottomViewSceneLayer (Lasd) so it does not draw a solid block during Tab Switcher transitions.",
) {
    compatibleWith(
        Compatibility(
            name = "Bare Browser",
            packageName = "org.barebrowser",
        ),
    )

    execute {
        val bottomViewLayerClass = mutableClassDefBy(SCROLLING_BOTTOM_VIEW_SCENE_LAYER)

        // Force o1()Z (isSceneOverlayTreeShowing) to always return false.
        val isShowingMethod = bottomViewLayerClass.methods.firstOrNull {
            it.name == "o1" && it.parameterTypes.isEmpty() && it.returnType == "Z"
        } ?: throw PatchException("o1()Z not found in $SCROLLING_BOTTOM_VIEW_SCENE_LAYER.")

        isShowingMethod.addInstructions(
            0,
            """
                const/4 v0, 0x0
                return v0
            """.trimIndent(),
        )
    }
}
