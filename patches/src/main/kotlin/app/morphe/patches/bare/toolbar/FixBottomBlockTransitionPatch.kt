package app.morphe.patches.bare.toolbar

import app.morphe.patcher.extensions.InstructionExtensions.addInstructionsWithLabels
import app.morphe.patcher.patch.Compatibility
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.mutableClassDefBy
import app.morphe.patcher.patch.patch

private const val TOP_TOOLBAR_MEDIATOR = "Lhgh;"
private const val LAYOUT_MANAGER = "Ldm8;"

@Suppress("unused")
val fixBottomBlockTransitionPatch = patch(
    name = "Fix bottom address bar transition flash",
    description = "Helper for Remove bottom address bar block. Suppresses the C++ toolbar overlay during Tab Switcher open/close transitions so the bottom block does not flash.",
) {
    compatibleWith(
        Compatibility(
            name = "Bare Browser",
            packageName = "org.barebrowser",
        ),
    )

    execute {
        val mediatorClass = mutableClassDefBy(TOP_TOOLBAR_MEDIATOR)
        val updateVisibilityMethod = mediatorClass.methods.firstOrNull {
            it.name == "h" && it.parameterTypes.isEmpty() && it.returnType == "V"
        } ?: throw PatchException("h()V not found in $TOP_TOOLBAR_MEDIATOR.")

        // Suppress the C++ TopToolbarSceneLayer (Ligh;->h) whenever Browsing (LayoutType = 1)
        // is not visible, is starting to show (closing Tab Switcher), or is starting to hide
        // (opening Tab Switcher). Normal browsing & swipe-to-hide remain unaffected.
        updateVisibilityMethod.addInstructionsWithLabels(
            0,
            """
                iget-object v0, p0, $TOP_TOOLBAR_MEDIATOR->u:$LAYOUT_MANAGER
                if-eqz v0, :morphe_transition_normal
                const/4 v1, 0x1
                invoke-virtual { v0, v1 }, $LAYOUT_MANAGER->w(I)Z
                move-result v2
                if-eqz v2, :morphe_transition_hide
                invoke-virtual { v0, v1 }, $LAYOUT_MANAGER->u(I)Z
                move-result v2
                if-nez v2, :morphe_transition_hide
                invoke-virtual { v0, v1 }, $LAYOUT_MANAGER->t(I)Z
                move-result v2
                if-nez v2, :morphe_transition_hide
                goto :morphe_transition_normal
                :morphe_transition_hide
                iget-object v0, p0, $TOP_TOOLBAR_MEDIATOR->B:Lorg/chromium/ui/modelutil/PropertyModel;
                if-eqz v0, :morphe_transition_normal
                sget-object v1, Ligh;->h:Lpjc;
                const/4 v2, 0x0
                invoke-virtual { v0, v1, v2 }, Lorg/chromium/ui/modelutil/PropertyModel;->o(Lpjc;Z)V
                return-void
                :morphe_transition_normal
                nop
            """.trimIndent(),
        )
    }
}
