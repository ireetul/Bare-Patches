package app.morphe.patches.bare.toolbar

import app.morphe.patcher.extensions.InstructionExtensions.addInstructionsWithLabels
import app.morphe.patcher.fingerprint
import app.morphe.patcher.patch.Compatibility
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.bytecodePatch
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference

private val surfaceColorProbeFingerprint = fingerprint {
    returns("I")
    parameters("Landroid/view/View;")
    custom { method, _ ->
        val insns = method.implementation?.instructions ?: return@custom false
        var hasControlContainer = false
        var hasBottomAppBar = false
        for (insn in insns) {
            if (insn.opcode == Opcode.CONST_STRING) {
                when (((insn as ReferenceInstruction).reference as StringReference).string) {
                    "control_container" -> hasControlContainer = true
                    "bottom_app_bar_container" -> hasBottomAppBar = true
                }
            }
        }
        hasControlContainer && hasBottomAppBar
    }
}

private val hubLayoutShowFingerprint = fingerprint {
    returns("V")
    parameters("Z")
    custom { method, _ ->
        method.implementation?.instructions?.any { insn ->
            insn.opcode == Opcode.CONST_STRING &&
                ((insn as ReferenceInstruction).reference as StringReference).string == "HubLayout.show"
        } == true
    }
}

private val hubLayoutDoneHidingFingerprint = fingerprint {
    returns("V")
    parameters()
    custom { method, _ ->
        method.implementation?.instructions?.any { insn ->
            insn.opcode == Opcode.CONST_STRING &&
                ((insn as ReferenceInstruction).reference as StringReference).string == "HubLayout.doneHiding"
        } == true
    }
}

private val bareMenuShowFingerprint = fingerprint {
    returns("V")
    custom { method, _ ->
        method.parameterTypes.size >= 2 &&
            method.parameterTypes[0] == "Landroid/view/ContextThemeWrapper;" &&
            method.parameterTypes[1] == "Landroid/view/View;" &&
            method.implementation?.instructions?.any { insn ->
                insn.opcode == Opcode.CONST_STRING &&
                    ((insn as ReferenceInstruction).reference as StringReference).string ==
                    "Bare.Appearance.MenuCard"
            } == true
    }
}

private val bareMenuDismissFingerprint = fingerprint {
    returns("V")
    parameters()
    custom { method, _ ->
        method.name == "onDismiss" &&
            method.implementation?.instructions?.any { insn ->
                insn.opcode == Opcode.CONST_STRING &&
                    ((insn as ReferenceInstruction).reference as StringReference).string ==
                    "Mobile.AppMenu.TimeToTakeAction."
            } == true
    }
}

@Suppress("unused")
val bottomBlockUiFixPatch = bytecodePatch(
    name = "Fix bottom bar UI transitions",
    description = "Hides the bottom address bar immediately when entering the Tab Switcher and restores a solid backdrop while the Bare menu is open.",
) {
    compatibleWith(
        Compatibility(
            name = "Bare Browser",
            packageName = "org.barebrowser",
        ),
    )

    execute {
        // Resolve Bare's surface color probe (View)I and findViewByName(View, String)View helpers.
        val probeMethod = surfaceColorProbeFingerprint.method
        val probeInsns = probeMethod.implementation?.instructions
            ?: throw PatchException("${probeMethod.definingClass}.${probeMethod.name} has no implementation.")

        val findViewByNameMethod = probeInsns.firstNotNullOfOrNull { insn ->
            if (insn.opcode == Opcode.INVOKE_STATIC) {
                val ref = (insn as ReferenceInstruction).reference as MethodReference
                if (ref.parameterTypes == listOf("Landroid/view/View;", "Ljava/lang/String;") &&
                    ref.returnType == "Landroid/view/View;"
                ) {
                    ref
                } else {
                    null
                }
            } else {
                null
            }
        } ?: throw PatchException("findViewByName(View, String)View helper not found in ${probeMethod.definingClass}.")

        // 1. Tab Switcher: hide control_container right after HubLayout.show guards pass,
        //    and restore alpha on HubLayout.doneHiding.
        val hubShowMethod = hubLayoutShowFingerprint.method
        val hubClass = hubShowMethod.definingClass
        val hubShowInsns = hubShowMethod.implementation?.instructions?.toList()
            ?: throw PatchException("$hubClass.${hubShowMethod.name} has no implementation.")

        val hubContainerField = hubShowInsns.firstNotNullOfOrNull { insn ->
            if (insn.opcode == Opcode.IGET_OBJECT) {
                val ref = (insn as ReferenceInstruction).reference as FieldReference
                if (ref.definingClass == hubClass && ref.type == "Landroid/view/ViewGroup;") ref else null
            } else {
                null
            }
        } ?: throw PatchException("mHubContainerView field not found in $hubClass.")

        val traceStrIdx = hubShowInsns.indexOfFirst { insn ->
            insn.opcode == Opcode.CONST_STRING &&
                ((insn as ReferenceInstruction).reference as StringReference).string == "HubLayout.show"
        }
        if (traceStrIdx < 0 ||
            traceStrIdx + 1 >= hubShowInsns.size ||
            hubShowInsns[traceStrIdx + 1].opcode != Opcode.CONST_4
        ) {
            throw PatchException("Unexpected TraceEvent pattern around \"HubLayout.show\" in $hubClass.${hubShowMethod.name}.")
        }

        val regA = (hubShowInsns[traceStrIdx] as OneRegisterInstruction).registerA
        val regB = (hubShowInsns[traceStrIdx + 1] as OneRegisterInstruction).registerA
        if (regA >= 16 || regB >= 16 || regA == regB) {
            throw PatchException("Unsupported TraceEvent registers (v$regA, v$regB) in $hubClass.${hubShowMethod.name}.")
        }

        hubShowMethod.addInstructionsWithLabels(
            traceStrIdx + 1,
            """
                move-object/from16 v$regA, p0
                iget-object v$regA, v$regA, ${hubContainerField.definingClass}->${hubContainerField.name}:${hubContainerField.type}
                if-eqz v$regA, :morphe_hub_show_done
                invoke-virtual { v$regA }, Landroid/view/View;->getRootView()Landroid/view/View;
                move-result-object v$regA
                if-eqz v$regA, :morphe_hub_show_done
                const-string v$regB, "control_container"
                invoke-static { v$regA, v$regB }, ${findViewByNameMethod.definingClass}->${findViewByNameMethod.name}(Landroid/view/View;Ljava/lang/String;)Landroid/view/View;
                move-result-object v$regA
                if-eqz v$regA, :morphe_hub_show_done
                const/4 v$regB, 0x0
                invoke-virtual { v$regA, v$regB }, Landroid/view/View;->setAlpha(F)V
                :morphe_hub_show_done
                const-string v$regA, "HubLayout.show"
            """.trimIndent(),
        )

        val hubDoneHidingMethod = hubLayoutDoneHidingFingerprint.method
        hubDoneHidingMethod.addInstructionsWithLabels(
            0,
            """
                move-object/from16 v0, p0
                iget-object v0, v0, ${hubContainerField.definingClass}->${hubContainerField.name}:${hubContainerField.type}
                if-eqz v0, :morphe_hub_hide_done
                invoke-virtual { v0 }, Landroid/view/View;->getRootView()Landroid/view/View;
                move-result-object v0
                if-eqz v0, :morphe_hub_hide_done
                const-string v1, "control_container"
                invoke-static { v0, v1 }, ${findViewByNameMethod.definingClass}->${findViewByNameMethod.name}(Landroid/view/View;Ljava/lang/String;)Landroid/view/View;
                move-result-object v0
                if-eqz v0, :morphe_hub_hide_done
                const/high16 v1, 0x3f800000
                invoke-virtual { v0, v1 }, Landroid/view/View;->setAlpha(F)V
                :morphe_hub_hide_done
                nop
            """.trimIndent(),
        )

        // 2. Bare Menu: paint solid surface backdrop on control_container while open,
        //    and clear it with setBackground(null) on dismiss.
        val menuShowMethod = bareMenuShowFingerprint.method
        menuShowMethod.addInstructionsWithLabels(
            0,
            """
                move-object/from16 v0, p2
                if-eqz v0, :morphe_menu_open_done
                invoke-virtual { v0 }, Landroid/view/View;->getRootView()Landroid/view/View;
                move-result-object v0
                if-eqz v0, :morphe_menu_open_done
                const-string v1, "control_container"
                invoke-static { v0, v1 }, ${findViewByNameMethod.definingClass}->${findViewByNameMethod.name}(Landroid/view/View;Ljava/lang/String;)Landroid/view/View;
                move-result-object v1
                if-eqz v1, :morphe_menu_open_done
                invoke-static { v0 }, ${probeMethod.definingClass}->${probeMethod.name}(Landroid/view/View;)I
                move-result v0
                invoke-virtual { v1, v0 }, Landroid/view/View;->setBackgroundColor(I)V
                :morphe_menu_open_done
                nop
            """.trimIndent(),
        )

        val menuDismissMethod = bareMenuDismissFingerprint.method
        val dismissClass = menuDismissMethod.definingClass
        val dismissInsns = menuDismissMethod.implementation?.instructions
            ?: throw PatchException("$dismissClass.${menuDismissMethod.name} has no implementation.")

        val anchorViewField = dismissInsns.firstNotNullOfOrNull { insn ->
            if (insn.opcode == Opcode.IGET_OBJECT) {
                val ref = (insn as ReferenceInstruction).reference as FieldReference
                if (ref.definingClass == dismissClass && ref.type == "Landroid/view/View;") ref else null
            } else {
                null
            }
        } ?: throw PatchException("Anchor View field not found in $dismissClass.")

        menuDismissMethod.addInstructionsWithLabels(
            0,
            """
                move-object/from16 v0, p0
                iget-object v0, v0, ${anchorViewField.definingClass}->${anchorViewField.name}:${anchorViewField.type}
                if-eqz v0, :morphe_menu_close_done
                invoke-virtual { v0 }, Landroid/view/View;->getRootView()Landroid/view/View;
                move-result-object v0
                if-eqz v0, :morphe_menu_close_done
                const-string v1, "control_container"
                invoke-static { v0, v1 }, ${findViewByNameMethod.definingClass}->${findViewByNameMethod.name}(Landroid/view/View;Ljava/lang/String;)Landroid/view/View;
                move-result-object v0
                if-eqz v0, :morphe_menu_close_done
                const/4 v1, 0x0
                invoke-virtual { v0, v1 }, Landroid/view/View;->setBackground(Landroid/graphics/drawable/Drawable;)V
                :morphe_menu_close_done
                nop
            """.trimIndent(),
        )
    }
}
