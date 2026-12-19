package app.morphe.patches.bare.toolbar

import app.morphe.patcher.extensions.InstructionExtensions.addInstructionsWithLabels
import app.morphe.patcher.extensions.InstructionExtensions.replaceInstruction
import app.morphe.patcher.fingerprint
import app.morphe.patcher.patch.Compatibility
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.bytecodePatch
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.NarrowLiteralInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference

private val toolbarSetTabSwitcherModeFingerprint = fingerprint {
    returns("V")
    parameters("Z")
    custom { method, classDef ->
        classDef.type == "Lorg/chromium/chrome/browser/toolbar/top/ToolbarPhone;" &&
            method.implementation?.instructions?.any { insn ->
                insn.opcode == Opcode.CONST_STRING &&
                    ((insn as ReferenceInstruction).reference as StringReference).string ==
                    "ToolbarPhone.setTabSwitcherMode"
            } == true
    }
}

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
        // 1. Tab Switcher: hide ToolbarPhone immediately when entering Tab Switcher
        //    by removing the `if (mTabSwitcherState == IN_TAB_SWITCHER)` guard before setVisibility(4).
        val setTabSwitcherMethod = toolbarSetTabSwitcherModeFingerprint.method
        val tsInsns = setTabSwitcherMethod.implementation?.instructions?.toList()
            ?: throw PatchException("ToolbarPhone.setTabSwitcherMode has no implementation.")

        val setVisIdx = tsInsns.indexOfFirst { insn ->
            insn.opcode == Opcode.INVOKE_VIRTUAL &&
                ((insn as ReferenceInstruction).reference as MethodReference).let { ref ->
                    ref.name == "setVisibility" && ref.parameterTypes == listOf("I")
                }
        }
        if (setVisIdx < 2) {
            throw PatchException("setVisibility(I)V not found in ToolbarPhone.setTabSwitcherMode.")
        }

        val constInvisibleIdx = (setVisIdx - 1 downTo maxOf(0, setVisIdx - 3)).firstOrNull { idx ->
            val insn = tsInsns[idx]
            insn.opcode == Opcode.CONST_4 && (insn as NarrowLiteralInstruction).narrowLiteral == 4
        } ?: throw PatchException("const/4 0x4 (View.INVISIBLE) not found before setVisibility.")

        val guardIdx = constInvisibleIdx - 1
        if (guardIdx < 0 || tsInsns[guardIdx].opcode != Opcode.IF_NE) {
            throw PatchException("Expected if-ne guard before View.INVISIBLE in ToolbarPhone.setTabSwitcherMode.")
        }

        setTabSwitcherMethod.replaceInstruction(guardIdx, "nop")

        // 2. Bare Menu: paint solid surface backdrop on `toolbar` while open,
        //    and clear it with setBackground(null) on dismiss.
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

        val menuShowMethod = bareMenuShowFingerprint.method
        menuShowMethod.addInstructionsWithLabels(
            0,
            """
                move-object/from16 v0, p2
                if-eqz v0, :morphe_menu_open_done
                invoke-virtual { v0 }, Landroid/view/View;->getRootView()Landroid/view/View;
                move-result-object v0
                if-eqz v0, :morphe_menu_open_done
                const-string v1, "toolbar"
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
                const-string v1, "toolbar"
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
