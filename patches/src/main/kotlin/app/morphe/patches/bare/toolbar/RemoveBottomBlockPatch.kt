package app.morphe.patches.bare.toolbar

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.addInstructionsWithLabels
import app.morphe.patcher.extensions.InstructionExtensions.replaceInstruction
import app.morphe.patcher.fingerprint
import app.morphe.patcher.patch.Compatibility
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.patch.mutableClassDefBy
import app.morphe.patcher.util.proxy.mutableTypes.MutableField
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.RegisterRangeInstruction
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference
import com.android.tools.smali.dexlib2.immutable.ImmutableField
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodImplementation
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodParameter
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction10x

private const val TOOLBAR_PHONE =
    "Lorg/chromium/chrome/browser/toolbar/top/ToolbarPhone;"
private const val TOOLBAR_CONTROL_CONTAINER =
    "Lorg/chromium/chrome/browser/toolbar/top/ToolbarControlContainer;"
private const val COMPOSITOR_VIEW_HOLDER =
    "Lorg/chromium/chrome/browser/compositor/CompositorViewHolder;"
private const val TAB_WEB_CONTENTS_DELEGATE =
    "Lorg/chromium/chrome/browser/tab/TabWebContentsDelegateAndroidImpl;"
private const val TAB_INTERFACE =
    "Lorg/chromium/chrome/browser/tab/Tab;"
private const val PROPERTY_MODEL =
    "Lorg/chromium/ui/modelutil/PropertyModel;"
private const val FULLSCREEN_MANAGER =
    "Lorg/chromium/chrome/browser/fullscreen/FullscreenManager;"
private const val FULLSCREEN_OPTIONS =
    "Lorg/chromium/chrome/browser/fullscreen/FullscreenOptions;"

private const val CONTROLS_MANAGER_FIELD = "morpheControlsManager"
private const val SYNC_FULLSCREEN_METHOD = "morpheSyncFullscreen"

private data class SupplierSetSite(val setIdx: Int, val ownerReg: Int)

private fun Instruction.firstInvokeArgRegister(): Int = when (this) {
    is FiveRegisterInstruction -> registerC
    is RegisterRangeInstruction -> startRegister
    else -> throw PatchException("Unexpected invoke instruction format: $opcode")
}

private fun invokeStatic1(reg: Int, methodSmali: String): String =
    if (reg <= 15) {
        "invoke-static { v$reg }, $methodSmali"
    } else {
        "invoke-static/range { v$reg .. v$reg }, $methodSmali"
    }

private val browserControlsVisibilityFingerprint = fingerprint {
    returns("I")
    parameters()
    custom { method, _ ->
        val insns = method.implementation?.instructions ?: return@custom false
        val readsContainer = insns.any { insn ->
            insn.opcode == Opcode.IGET_OBJECT &&
                ((insn as ReferenceInstruction).reference as FieldReference).type == TOOLBAR_CONTROL_CONTAINER
        }
        val callsGetVisibility = insns.any { insn ->
            insn.opcode == Opcode.INVOKE_VIRTUAL &&
                ((insn as ReferenceInstruction).reference as MethodReference).let { ref ->
                    ref.definingClass == "Landroid/view/View;" &&
                        ref.name == "getVisibility" &&
                        ref.parameterTypes.isEmpty()
                }
        }
        readsContainer && callsGetVisibility
    }
}

private val fullscreenExitMethodFingerprint = fingerprint {
    returns("V")
    parameters()
    custom { method, classDef ->
        FULLSCREEN_MANAGER in classDef.interfaces &&
            method.implementation?.instructions?.any { insn ->
                insn.opcode == Opcode.CONST_STRING &&
                    ((insn as ReferenceInstruction).reference as StringReference).string ==
                    "FullscreenHtmlApiHandler.exitFullScreen"
            } == true
    }
}

private val topToolbarMediatorUpdateVisibilityFingerprint = fingerprint {
    returns("V")
    parameters()
    custom { method, _ ->
        val insns = method.implementation?.instructions ?: return@custom false
        var callsIsNativePage = false
        var callsIsTwa = false
        for (insn in insns) {
            if (insn.opcode == Opcode.INVOKE_INTERFACE) {
                val ref = (insn as ReferenceInstruction).reference as MethodReference
                if (ref.definingClass == TAB_INTERFACE) {
                    if (ref.name == "isNativePage") callsIsNativePage = true
                    if (ref.name == "isTrustedWebActivity") callsIsTwa = true
                }
            }
        }
        callsIsNativePage && callsIsTwa
    }
}

private val bottomChinSceneLayerFingerprint = fingerprint {
    parameters(
        "Landroid/graphics/RectF;",
        "Lorg/chromium/ui/resources/ResourceManager;",
    )
    custom { method, _ ->
        method.implementation?.instructions?.any { insn ->
            insn.opcode == Opcode.INVOKE_STATIC_RANGE &&
                ((insn as ReferenceInstruction).reference as MethodReference).let { ref ->
                    ref.definingClass == "LJ/N;" && ref.name == "VFIIIIJOZ"
                }
        } == true
    }
}

private val secondaryBottomChinSceneLayerFingerprint = fingerprint {
    returns("V")
    parameters(PROPERTY_MODEL)
    custom { method, _ ->
        method.implementation?.instructions?.any { insn ->
            insn.opcode == Opcode.INVOKE_STATIC_RANGE &&
                ((insn as ReferenceInstruction).reference as MethodReference).let { ref ->
                    ref.definingClass == "LJ/N;" && ref.name == "VIIIIIIIIIJOO"
                }
        } == true
    }
}

private val topToolbarViewBinderFingerprint = fingerprint {
    returns("V")
    parameters("Ljava/lang/Object;", "Ljava/lang/Object;", "Ljava/lang/Object;")
    custom { method, _ ->
        method.implementation?.instructions?.any { insn ->
            insn.opcode == Opcode.INVOKE_STATIC_RANGE &&
                ((insn as ReferenceInstruction).reference as MethodReference).let { ref ->
                    ref.definingClass == "LJ/N;" && ref.name == "VFFFIIIIJOOZZZ"
                }
        } == true
    }
}

private fun forceReturnZero(method: MutableMethod) {
    method.addInstructions(
        0,
        """
            const/4 v0, 0x0
            return v0
        """.trimIndent(),
    )
}

private fun isRegisterPreserved(
    insns: List<Instruction>,
    fromIdx: Int,
    untilIdx: Int,
    reg: Int,
): Boolean {
    for (idx in fromIdx until untilIdx) {
        val insn = insns[idx]
        val op = insn.opcode
        if (op.setsRegister() || op.setsWideRegister()) {
            val destReg = (insn as OneRegisterInstruction).registerA
            if (destReg == reg || (op.setsWideRegister() && destReg + 1 == reg)) {
                return false
            }
        }
    }
    return true
}

private fun findSupplierSetSites(
    method: MutableMethod,
    supplierField: FieldReference,
    supplierSetMethod: MethodReference,
): List<SupplierSetSite> {
    val insns = method.implementation?.instructions ?: return emptyList()
    val sites = mutableListOf<SupplierSetSite>()

    for (setIdx in insns.indices) {
        val insn = insns[setIdx]
        if (insn.opcode != Opcode.INVOKE_VIRTUAL && insn.opcode != Opcode.INVOKE_VIRTUAL_RANGE) continue
        if ((insn as ReferenceInstruction).reference != supplierSetMethod) continue

        var trackedReg = insn.firstInvokeArgRegister()
        for (idx in setIdx - 1 downTo maxOf(0, setIdx - 24)) {
            val prev = insns[idx]
            when (prev.opcode) {
                Opcode.IGET_OBJECT -> {
                    val twoReg = prev as TwoRegisterInstruction
                    if (twoReg.registerA == trackedReg) {
                        if ((prev as ReferenceInstruction).reference == supplierField) {
                            val ownerReg = twoReg.registerB
                            if (twoReg.registerA == ownerReg ||
                                !isRegisterPreserved(insns, idx + 1, setIdx, ownerReg)
                            ) {
                                throw PatchException(
                                    "FullscreenManager owner register v$ownerReg clobbered before " +
                                        "mPersistentModeSupplier.set(...) in ${method.definingClass}.${method.name}.",
                                )
                            }
                            sites.add(SupplierSetSite(setIdx, ownerReg))
                        }
                        break
                    }
                }
                Opcode.MOVE_OBJECT,
                Opcode.MOVE_OBJECT_FROM16,
                Opcode.MOVE_OBJECT_16,
                -> {
                    val twoReg = prev as TwoRegisterInstruction
                    if (twoReg.registerA == trackedReg) {
                        trackedReg = twoReg.registerB
                    }
                }
                else -> Unit
            }
        }
    }

    return sites
}

@Suppress("unused")
val removeBottomBlockPatch = bytecodePatch(
    name = "Remove bottom address bar block",
    description = "Removes the solid bottom address bar backdrop and disables Java/C++ bottom viewport clipping so webpages render edge-to-edge.",
) {
    compatibleWith(
        Compatibility(
            name = "Bare Browser",
            packageName = "org.barebrowser",
        ),
    )

    execute {
        // Resolve BrowserControlsManager class and its getAndroidControlsVisibility()I method.
        val browserControlsVisibilityMethod = browserControlsVisibilityFingerprint.method
        val browserControlsClass = browserControlsVisibilityMethod.definingClass
        val browserControlsClassDef = mutableClassDefBy(browserControlsClass)

        // Resolve FullscreenHtmlApiHandlerBase (Lrq6), getPersistentFullscreenMode()Z, and mPersistentModeSupplier.
        val fullscreenExitMethod = fullscreenExitMethodFingerprint.method
        val fullscreenManagerClassDef = fullscreenExitMethodFingerprint.classDef
        val fullscreenManagerClass = fullscreenManagerClassDef.type

        val fullscreenManagerField = browserControlsClassDef.instanceFields.firstOrNull {
            it.type == fullscreenManagerClass
        } ?: throw PatchException("FullscreenManager field ($fullscreenManagerClass) not found in $browserControlsClass.")

        val exitInsns = fullscreenExitMethod.implementation?.instructions
            ?: throw PatchException("$fullscreenManagerClass.${fullscreenExitMethod.name} has no implementation.")

        val isPersistentFullscreenRef = exitInsns.firstNotNullOfOrNull { insn ->
            if (insn.opcode == Opcode.INVOKE_VIRTUAL) {
                val ref = (insn as ReferenceInstruction).reference as MethodReference
                if (ref.definingClass == fullscreenManagerClass &&
                    ref.parameterTypes.isEmpty() &&
                    ref.returnType == "Z"
                ) {
                    ref
                } else {
                    null
                }
            } else {
                null
            }
        } ?: throw PatchException("getPersistentFullscreenMode()Z call not found in $fullscreenManagerClass.${fullscreenExitMethod.name}.")

        val isPersistentFullscreenMethod = fullscreenManagerClassDef.methods.firstOrNull {
            it.name == isPersistentFullscreenRef.name &&
                it.parameterTypes.isEmpty() &&
                it.returnType == "Z"
        } ?: throw PatchException("${isPersistentFullscreenRef.name}()Z not found in $fullscreenManagerClass.")

        val fullscreenSupplierField = isPersistentFullscreenMethod.implementation?.instructions
            ?.firstNotNullOfOrNull { insn ->
                if (insn.opcode == Opcode.IGET_OBJECT) {
                    val ref = (insn as ReferenceInstruction).reference as FieldReference
                    if (ref.definingClass == fullscreenManagerClass) ref else null
                } else {
                    null
                }
            } ?: throw PatchException("mPersistentModeSupplier field not found in $fullscreenManagerClass.${isPersistentFullscreenMethod.name}.")

        val supplierSetMethod = exitInsns.firstNotNullOfOrNull { insn ->
            if (insn.opcode == Opcode.INVOKE_VIRTUAL) {
                val ref = (insn as ReferenceInstruction).reference as MethodReference
                if (ref.definingClass == fullscreenSupplierField.type &&
                    ref.parameterTypes == listOf("Ljava/lang/Object;") &&
                    ref.returnType == "V"
                ) {
                    ref
                } else {
                    null
                }
            } else {
                null
            }
        } ?: throw PatchException("ObservableSupplierImpl.set(Object)V not found in $fullscreenManagerClass.${fullscreenExitMethod.name}.")

        // 1. ToolbarPhone: remove opaque Java ColorDrawable (t0).
        val toolbarPhoneClass = mutableClassDefBy(TOOLBAR_PHONE)

        val onFinishInflate = toolbarPhoneClass.methods.firstOrNull {
            it.name == "onFinishInflate" && it.parameterTypes.isEmpty() && it.returnType == "V"
        } ?: throw PatchException("onFinishInflate()V not found in $TOOLBAR_PHONE.")

        val inflateInsns = onFinishInflate.implementation?.instructions
            ?: throw PatchException("$TOOLBAR_PHONE.onFinishInflate has no implementation.")

        val t0IputIdx = inflateInsns.indexOfFirst { insn ->
            if (insn.opcode != Opcode.IPUT_OBJECT) return@indexOfFirst false
            val ref = (insn as ReferenceInstruction).reference as FieldReference
            ref.definingClass == TOOLBAR_PHONE && ref.type == "Landroid/graphics/drawable/ColorDrawable;"
        }
        if (t0IputIdx < 0) {
            throw PatchException("Outer toolbar ColorDrawable field not found in onFinishInflate.")
        }
        val t0Field = (inflateInsns[t0IputIdx] as ReferenceInstruction).reference as FieldReference

        val setBgIdx = ((t0IputIdx + 1)..inflateInsns.lastIndex).firstOrNull { idx ->
            val insn = inflateInsns[idx]
            if (insn.opcode != Opcode.INVOKE_VIRTUAL) return@firstOrNull false
            val ref = (insn as ReferenceInstruction).reference as MethodReference
            if (ref.name != "setBackground" ||
                ref.parameterTypes != listOf("Landroid/graphics/drawable/Drawable;")
            ) {
                return@firstOrNull false
            }
            val start = maxOf(t0IputIdx, idx - 3)
            (start until idx).any { prevIdx ->
                val prev = inflateInsns[prevIdx]
                (prev.opcode == Opcode.IGET_OBJECT || prev.opcode == Opcode.IPUT_OBJECT) &&
                    (prev as ReferenceInstruction).reference == t0Field
            }
        } ?: throw PatchException("setBackground(t0) call not found in $TOOLBAR_PHONE.onFinishInflate.")

        onFinishInflate.replaceInstruction(setBgIdx, "nop")

        val dispatchDraw = toolbarPhoneClass.methods.firstOrNull {
            it.name == "dispatchDraw" &&
                it.parameterTypes == listOf("Landroid/graphics/Canvas;") &&
                it.returnType == "V"
        } ?: throw PatchException("dispatchDraw(Canvas)V not found in $TOOLBAR_PHONE.")

        val dispatchInsns = dispatchDraw.implementation?.instructions
            ?: throw PatchException("$TOOLBAR_PHONE.dispatchDraw has no implementation.")

        val firstT0GetIdx = dispatchInsns.indexOfFirst { insn ->
            insn.opcode == Opcode.IGET_OBJECT &&
                (insn as ReferenceInstruction).reference == t0Field
        }
        if (firstT0GetIdx < 0) {
            throw PatchException("iget-object on ${t0Field.definingClass}->${t0Field.name} not found in dispatchDraw.")
        }

        val guardIdx = (firstT0GetIdx - 1 downTo maxOf(0, firstT0GetIdx - 6)).firstOrNull { idx ->
            val op = dispatchInsns[idx].opcode
            op == Opcode.IF_NEZ || op == Opcode.IF_EQZ
        } ?: throw PatchException("Guard branch before t0 draw not found in dispatchDraw.")

        val guardInsn = dispatchInsns[guardIdx]
        val guardReg = (guardInsn as OneRegisterInstruction).registerA
        val forcedConst = if (guardInsn.opcode == Opcode.IF_NEZ) "0x1" else "0x0"

        dispatchDraw.addInstructions(guardIdx, "const/16 v$guardReg, $forcedConst")

        // 2. CompositorViewHolder: stop Java from shrinking WebContents height and bottom margins.
        val holderClass = mutableClassDefBy(COMPOSITOR_VIEW_HOLDER)

        // 2a. updateContentViewChildrenDimension (formerly O()V): zero bottomMargin float.
        val updateChildrenMethod = holderClass.methods.firstOrNull { method ->
            method.parameterTypes.isEmpty() && method.returnType == "V" &&
                method.implementation?.instructions?.any { insn ->
                    insn.opcode == Opcode.CONST_STRING &&
                        ((insn as ReferenceInstruction).reference as StringReference).string ==
                        "CompositorViewHolder:updateContentViewChildrenDimension"
                } == true
        } ?: throw PatchException("updateContentViewChildrenDimension()V not found in $COMPOSITOR_VIEW_HOLDER.")

        val oInsns = updateChildrenMethod.implementation?.instructions
            ?: throw PatchException("${updateChildrenMethod.name} has no implementation.")

        val intToFloatIdx = oInsns.indexOfFirst { it.opcode == Opcode.INT_TO_FLOAT }
        if (intToFloatIdx < 0) {
            throw PatchException("int-to-float for bottomMargin not found in ${updateChildrenMethod.name}.")
        }
        val bottomMarginFloatReg = (oInsns[intToFloatIdx] as TwoRegisterInstruction).registerA
        updateChildrenMethod.replaceInstruction(intToFloatIdx, "const/16 v$bottomMarginFloatReg, 0x0")

        // 2b. updateControlsResizeView (formerly L()V): called by updateContentViewChildrenDimension.
        val resizeCallRef = oInsns.lastOrNull { insn ->
            insn.opcode == Opcode.INVOKE_VIRTUAL &&
                ((insn as ReferenceInstruction).reference as MethodReference).let { ref ->
                    ref.definingClass == COMPOSITOR_VIEW_HOLDER &&
                        ref.parameterTypes.isEmpty() &&
                        ref.returnType == "V"
                }
        }?.let { (it as ReferenceInstruction).reference as MethodReference }
            ?: throw PatchException("updateControlsResizeView()V call not found in ${updateChildrenMethod.name}.")

        val updateControlsResizeMethod = holderClass.methods.firstOrNull {
            it.name == resizeCallRef.name && it.parameterTypes.isEmpty() && it.returnType == "V"
        } ?: throw PatchException("${resizeCallRef.name}()V not found in $COMPOSITOR_VIEW_HOLDER.")

        val lInsns = updateControlsResizeMethod.implementation?.instructions
            ?: throw PatchException("${updateControlsResizeMethod.name} has no implementation.")

        val vIputIdx = lInsns.indexOfFirst { insn ->
            insn.opcode == Opcode.IPUT_BOOLEAN &&
                ((insn as ReferenceInstruction).reference as FieldReference).definingClass == COMPOSITOR_VIEW_HOLDER
        }
        if (vIputIdx < 0) {
            throw PatchException("iput-boolean mControlsResizeView not found in ${updateControlsResizeMethod.name}.")
        }

        val branchIdx = (vIputIdx - 1 downTo 0).firstOrNull { idx ->
            lInsns[idx].opcode == Opcode.IF_GT
        } ?: throw PatchException("if-gt before mControlsResizeView write not found in ${updateControlsResizeMethod.name}.")

        val bottomMinHeightField = (branchIdx - 1 downTo maxOf(0, branchIdx - 4)).firstNotNullOfOrNull { idx ->
            val insn = lInsns[idx]
            if (insn.opcode == Opcode.IGET) {
                val ref = (insn as ReferenceInstruction).reference as FieldReference
                if (ref.definingClass == browserControlsClass && ref.type == "I") ref else null
            } else {
                null
            }
        } ?: throw PatchException("bottomControlsMinHeight field read not found before if-gt.")

        val subIntIdx = (branchIdx - 1 downTo maxOf(0, branchIdx - 8)).firstOrNull { idx ->
            lInsns[idx].opcode == Opcode.SUB_INT_2ADDR || lInsns[idx].opcode == Opcode.SUB_INT
        } ?: throw PatchException("sub-int before bottomControlsMinHeight check not found.")

        val bottomHeightField = (subIntIdx - 1 downTo maxOf(0, subIntIdx - 8)).firstNotNullOfOrNull { idx ->
            val insn = lInsns[idx]
            if (insn.opcode == Opcode.IGET) {
                val ref = (insn as ReferenceInstruction).reference as FieldReference
                if (ref.definingClass == browserControlsClass && ref.type == "I") ref else null
            } else {
                null
            }
        } ?: throw PatchException("bottomControlsHeight field read not found before sub-int.")

        updateControlsResizeMethod.replaceInstruction(branchIdx, "nop")

        // 2c. updateWebContentsSize (formerly W(Tab)V): called by updateControlsResizeView.
        val updateSizeCallRef = lInsns.firstOrNull { insn ->
            insn.opcode == Opcode.INVOKE_VIRTUAL &&
                ((insn as ReferenceInstruction).reference as MethodReference).let { ref ->
                    ref.definingClass == COMPOSITOR_VIEW_HOLDER &&
                        ref.parameterTypes == listOf(TAB_INTERFACE) &&
                        ref.returnType == "V"
                }
        }?.let { (it as ReferenceInstruction).reference as MethodReference }
            ?: throw PatchException("updateWebContentsSize(Tab)V call not found in ${updateControlsResizeMethod.name}.")

        val updateWebContentsSizeMethod = holderClass.methods.firstOrNull {
            it.name == updateSizeCallRef.name &&
                it.parameterTypes == listOf(TAB_INTERFACE) &&
                it.returnType == "V"
        } ?: throw PatchException("${updateSizeCallRef.name}(Tab)V not found in $COMPOSITOR_VIEW_HOLDER.")

        val wInsns = updateWebContentsSizeMethod.implementation?.instructions
            ?: throw PatchException("${updateWebContentsSizeMethod.name} has no implementation.")

        val bottomFieldGetIndices = wInsns.indices.filter { idx ->
            val insn = wInsns[idx]
            insn.opcode == Opcode.IGET &&
                ((insn as ReferenceInstruction).reference as FieldReference).let { ref ->
                    ref == bottomMinHeightField || ref == bottomHeightField
                }
        }
        if (bottomFieldGetIndices.size < 2) {
            throw PatchException("Expected bottom controls height reads in ${updateWebContentsSizeMethod.name}.")
        }
        for (idx in bottomFieldGetIndices.asReversed()) {
            val destReg = (wInsns[idx] as TwoRegisterInstruction).registerA
            updateWebContentsSizeMethod.replaceInstruction(idx, "const/16 v$destReg, 0x0")
        }

        // 3. TabWebContentsDelegateAndroidImpl: stop C++ LayerTreeHostImpl bottom clipping.
        val delegateClass = mutableClassDefBy(TAB_WEB_CONTENTS_DELEGATE)

        val getBottomHeight = delegateClass.methods.firstOrNull {
            it.name == "getBottomControlsHeight" && it.parameterTypes.isEmpty() && it.returnType == "I"
        } ?: throw PatchException("getBottomControlsHeight()I not found in $TAB_WEB_CONTENTS_DELEGATE.")
        forceReturnZero(getBottomHeight)

        delegateClass.methods.firstOrNull {
            it.name == "getBottomControlsMinHeight" && it.parameterTypes.isEmpty() && it.returnType == "I"
        }?.let(::forceReturnZero)

        // 4. TopToolbarOverlayMediator: hide C++ snapshot while live Android bar is visible
        //    or persistent fullscreen is active (prevents ghost toolbar texture in fullscreen).
        val updateVisibilityMethod = topToolbarMediatorUpdateVisibilityFingerprint.method
        val mediatorClass = updateVisibilityMethod.definingClass
        val mediatorInsns = updateVisibilityMethod.implementation?.instructions
            ?: throw PatchException("$mediatorClass.${updateVisibilityMethod.name} has no implementation.")

        val mediatorControlsField = mediatorInsns.firstNotNullOfOrNull { insn ->
            if (insn.opcode == Opcode.IGET_OBJECT) {
                val ref = (insn as ReferenceInstruction).reference as FieldReference
                if (ref.definingClass == mediatorClass && ref.type == browserControlsClass) ref else null
            } else {
                null
            }
        } ?: throw PatchException("BrowserControlsManager field not found in $mediatorClass.")

        val mediatorModelField = mediatorInsns.firstNotNullOfOrNull { insn ->
            if (insn.opcode == Opcode.IGET_OBJECT) {
                val ref = (insn as ReferenceInstruction).reference as FieldReference
                if (ref.definingClass == mediatorClass && ref.type == PROPERTY_MODEL) ref else null
            } else {
                null
            }
        } ?: throw PatchException("PropertyModel field not found in $mediatorClass.")

        val setBoolMethod = mediatorInsns.firstNotNullOfOrNull { insn ->
            if (insn.opcode == Opcode.INVOKE_VIRTUAL) {
                val ref = (insn as ReferenceInstruction).reference as MethodReference
                if (ref.definingClass == PROPERTY_MODEL &&
                    ref.parameterTypes.size == 2 &&
                    ref.parameterTypes[1] == "Z" &&
                    ref.returnType == "V"
                ) {
                    ref
                } else {
                    null
                }
            } else {
                null
            }
        } ?: throw PatchException("PropertyModel.set(WritableBooleanPropertyKey, Z)V not found in $mediatorClass.")

        val boolKeyType = setBoolMethod.parameterTypes[0].toString()
        val visibleKeyField = mediatorInsns.firstNotNullOfOrNull { insn ->
            if (insn.opcode == Opcode.SGET_OBJECT) {
                val ref = (insn as ReferenceInstruction).reference as FieldReference
                if (ref.type == boolKeyType) ref else null
            } else {
                null
            }
        } ?: throw PatchException("VISIBLE PropertyKey static field not found in $mediatorClass.")

        updateVisibilityMethod.addInstructionsWithLabels(
            0,
            """
                iget-object v0, p0, ${mediatorControlsField.definingClass}->${mediatorControlsField.name}:${mediatorControlsField.type}
                if-eqz v0, :morphe_normal_h
                invoke-virtual { v0 }, $browserControlsClass->${browserControlsVisibilityMethod.name}()I
                move-result v1
                if-eqz v1, :morphe_hide_overlay
                iget-object v0, v0, $browserControlsClass->${fullscreenManagerField.name}:${fullscreenManagerField.type}
                if-eqz v0, :morphe_normal_h
                invoke-virtual { v0 }, $fullscreenManagerClass->${isPersistentFullscreenMethod.name}()Z
                move-result v0
                if-eqz v0, :morphe_normal_h
                :morphe_hide_overlay
                iget-object v0, p0, ${mediatorModelField.definingClass}->${mediatorModelField.name}:${mediatorModelField.type}
                if-eqz v0, :morphe_normal_h
                sget-object v1, ${visibleKeyField.definingClass}->${visibleKeyField.name}:${visibleKeyField.type}
                const/4 v2, 0x0
                invoke-virtual { v0, v1, v2 }, $PROPERTY_MODEL->${setBoolMethod.name}(${boolKeyType}Z)V
                return-void
                :morphe_normal_h
                nop
            """.trimIndent(),
        )

        // 5. Disable C++ bottom chin SceneLayers dynamically.
        val bottomChinShowing = bottomChinSceneLayerFingerprint.classDef.methods.firstOrNull {
            it.parameterTypes.isEmpty() && it.returnType == "Z"
        } ?: throw PatchException("isSceneOverlayTreeShowing()Z not found in bottom chin SceneLayer.")
        forceReturnZero(bottomChinShowing)

        val secondaryChinClass = secondaryBottomChinSceneLayerFingerprint.classDef

        val secondarySetVisible = secondaryChinClass.methods.firstOrNull {
            it.parameterTypes == listOf("Z") && it.returnType == "V"
        } ?: throw PatchException("setIsVisible(Z)V not found in secondary bottom chin SceneLayer.")
        secondarySetVisible.addInstructions(0, "const/4 p1, 0x0")

        val secondaryIsShowing = secondaryChinClass.methods.firstOrNull {
            it.parameterTypes.isEmpty() && it.returnType == "Z"
        } ?: throw PatchException("isSceneOverlayTreeShowing()Z not found in secondary bottom chin SceneLayer.")
        forceReturnZero(secondaryIsShowing)

        // 6. Zero C++ TopToolbarSceneLayer backdrop, URL color, and shadow.
        val targetMethod = topToolbarViewBinderFingerprint.method
        val insns = targetMethod.implementation?.instructions
            ?: throw PatchException("${targetMethod.definingClass}.${targetMethod.name} has no implementation.")

        val binderJniIdx = insns.indexOfFirst { insn ->
            insn.opcode == Opcode.INVOKE_STATIC_RANGE &&
                ((insn as ReferenceInstruction).reference as MethodReference).let { ref ->
                    ref.definingClass == "LJ/N;" && ref.name == "VFFFIIIIJOOZZZ"
                }
        }
        if (binderJniIdx < 0) {
            throw PatchException("LJ/N;->VFFFIIIIJOOZZZ not found in ${targetMethod.definingClass}.${targetMethod.name}.")
        }
        val startReg = (insns[binderJniIdx] as RegisterRangeInstruction).startRegister

        val toolbarBgReg = startReg + 4    // TOOLBAR_BACKGROUND_COLOR
        val urlBarColorReg = startReg + 6  // URL_BAR_COLOR
        val showShadowReg = startReg + 11  // SHOW_SHADOW

        targetMethod.addInstructions(
            binderJniIdx,
            """
                const/16 v$toolbarBgReg, 0x0
                const/16 v$urlBarColorReg, 0x0
                const/16 v$showShadowReg, 0x0
            """.trimIndent(),
        )

        // 7. BrowserControlsManager + FullscreenManager: hide ToolbarControlContainer during
        //    persistent fullscreen (Bare Player & HTML5 fullscreen) even though Section 3
        //    zeroes C++ bottomControlsHeight.
        val notifyOffsetChangedMethod = browserControlsClassDef.methods.firstOrNull { method ->
            method.parameterTypes.isEmpty() && method.returnType == "V" &&
                method.implementation?.instructions?.any { insn ->
                    insn.opcode == Opcode.CONST_STRING &&
                        ((insn as ReferenceInstruction).reference as StringReference).string ==
                        "BrowserControlsManager.notifyControlOffsetChanged"
                } == true
        } ?: throw PatchException("notifyControlOffsetChanged()V not found in $browserControlsClass.")

        val notifyInsns = notifyOffsetChangedMethod.implementation?.instructions
            ?: throw PatchException("$browserControlsClass.${notifyOffsetChangedMethod.name} has no implementation.")

        val updateControlsVisibilityRef = notifyInsns.firstNotNullOfOrNull { insn ->
            if (insn.opcode == Opcode.INVOKE_VIRTUAL) {
                val ref = (insn as ReferenceInstruction).reference as MethodReference
                if (ref.definingClass == browserControlsClass &&
                    ref.parameterTypes == listOf("Z") &&
                    ref.returnType == "V"
                ) {
                    ref
                } else {
                    null
                }
            } else {
                null
            }
        } ?: throw PatchException("updateAndroidControlsVisibility(Z)V call not found in $browserControlsClass.${notifyOffsetChangedMethod.name}.")

        val shouldShowControlsRef = notifyInsns.firstNotNullOfOrNull { insn ->
            if (insn.opcode == Opcode.INVOKE_VIRTUAL) {
                val ref = (insn as ReferenceInstruction).reference as MethodReference
                if (ref.definingClass == browserControlsClass &&
                    ref.parameterTypes.isEmpty() &&
                    ref.returnType == "Z"
                ) {
                    ref
                } else {
                    null
                }
            } else {
                null
            }
        } ?: throw PatchException("shouldShowAndroidControls()Z call not found in $browserControlsClass.${notifyOffsetChangedMethod.name}.")

        val shouldShowControlsMethod = browserControlsClassDef.methods.firstOrNull {
            it.name == shouldShowControlsRef.name &&
                it.parameterTypes.isEmpty() &&
                it.returnType == "Z"
        } ?: throw PatchException("${shouldShowControlsRef.name}()Z not found in $browserControlsClass.")

        // Resolve BrowserControlsManager.initialize(...) before editing shouldShowControlsMethod
        // so the field-read search never matches our newly injected fullscreen check.
        val browserControlsInitMethod = browserControlsClassDef.methods.firstOrNull { method ->
            method != shouldShowControlsMethod &&
                method.returnType == "V" &&
                method.implementation?.instructions?.any { insn ->
                    insn.opcode == Opcode.IGET_OBJECT &&
                        (insn as ReferenceInstruction).reference == fullscreenManagerField
                } == true
        } ?: throw PatchException("Initializer reading ${fullscreenManagerField.name} not found in $browserControlsClass.")

        // 7a. Return false from shouldShowAndroidControls() while persistent fullscreen is active.
        shouldShowControlsMethod.addInstructionsWithLabels(
            0,
            """
                iget-object v0, p0, $browserControlsClass->${fullscreenManagerField.name}:${fullscreenManagerField.type}
                if-eqz v0, :morphe_not_fullscreen
                invoke-virtual { v0 }, $fullscreenManagerClass->${isPersistentFullscreenMethod.name}()Z
                move-result v0
                if-eqz v0, :morphe_not_fullscreen
                const/4 v0, 0x0
                return v0
                :morphe_not_fullscreen
                nop
            """.trimIndent(),
        )

        // 7b. Add back-reference + direct visibility sync helper onto FullscreenHtmlApiHandlerBase.
        fullscreenManagerClassDef.instanceFields.add(
            MutableField(
                ImmutableField(
                    fullscreenManagerClass,
                    CONTROLS_MANAGER_FIELD,
                    browserControlsClass,
                    AccessFlags.PUBLIC.value,
                    null,
                    null,
                    null,
                ),
            ),
        )

        val syncFullscreenMethod = MutableMethod(
            ImmutableMethod(
                fullscreenManagerClass,
                SYNC_FULLSCREEN_METHOD,
                listOf(ImmutableMethodParameter(fullscreenManagerClass, null, null)),
                "V",
                AccessFlags.PUBLIC.value or AccessFlags.STATIC.value,
                null,
                null,
                ImmutableMethodImplementation(
                    3,
                    listOf(ImmutableInstruction10x(Opcode.RETURN_VOID)),
                    null,
                    null,
                ),
            ),
        )
        syncFullscreenMethod.addInstructionsWithLabels(
            0,
            """
                if-eqz p0, :morphe_sync_done
                iget-object v0, p0, $fullscreenManagerClass->$CONTROLS_MANAGER_FIELD:$browserControlsClass
                if-eqz v0, :morphe_sync_done
                const/4 v1, 0x1
                invoke-virtual { v0, v1 }, $browserControlsClass->${updateControlsVisibilityRef.name}(Z)V
                :morphe_sync_done
                nop
            """.trimIndent(),
        )
        fullscreenManagerClassDef.methods.add(syncFullscreenMethod)

        // 7c. Bind BrowserControlsManager onto FullscreenManager during BrowserControlsManager.initialize(...).
        val initInsns = browserControlsInitMethod.implementation?.instructions
            ?: throw PatchException("$browserControlsClass.${browserControlsInitMethod.name} has no implementation.")

        val mGetIdx = initInsns.indexOfFirst { insn ->
            insn.opcode == Opcode.IGET_OBJECT &&
                (insn as ReferenceInstruction).reference == fullscreenManagerField
        }
        val mGetInsn = initInsns[mGetIdx] as TwoRegisterInstruction
        val fmReg = mGetInsn.registerA
        val controlsReg = mGetInsn.registerB
        if (fmReg == controlsReg || fmReg > 15 || controlsReg > 15) {
            throw PatchException(
                "Unexpected register allocation (v$fmReg, v$controlsReg) at ${fullscreenManagerField.name} read in " +
                    "$browserControlsClass.${browserControlsInitMethod.name}.",
            )
        }

        browserControlsInitMethod.addInstructionsWithLabels(
            mGetIdx + 1,
            """
                if-eqz v$fmReg, :morphe_skip_bind
                iput-object v$controlsReg, v$fmReg, $fullscreenManagerClass->$CONTROLS_MANAGER_FIELD:$browserControlsClass
                :morphe_skip_bind
                nop
            """.trimIndent(),
        )

        // 7d. Trigger morpheSyncFullscreen(fm) right after every mPersistentModeSupplier.set(...)
        //     in FullscreenHtmlApiHandlerBase (exit) and its enter-fullscreen Runnable (enter).
        val enterFullscreenMethod = fullscreenManagerClassDef.methods.firstOrNull { method ->
            method.parameterTypes == listOf(TAB_INTERFACE, FULLSCREEN_OPTIONS) &&
                method.returnType == "V" &&
                method.implementation?.instructions?.any { insn ->
                    insn.opcode == Opcode.INVOKE_VIRTUAL &&
                        ((insn as ReferenceInstruction).reference as MethodReference).let { ref ->
                            ref.name == "run" &&
                                ref.parameterTypes.isEmpty() &&
                                ref.returnType == "V" &&
                                ref.definingClass != "Ljava/lang/Runnable;"
                        }
                } == true
        } ?: throw PatchException("enterPersistentFullscreenMode(Tab, FullscreenOptions)V not found in $fullscreenManagerClass.")

        val enterRunnableClassName = enterFullscreenMethod.implementation?.instructions
            ?.firstNotNullOfOrNull { insn ->
                if (insn.opcode == Opcode.INVOKE_VIRTUAL) {
                    val ref = (insn as ReferenceInstruction).reference as MethodReference
                    if (ref.name == "run" &&
                        ref.parameterTypes.isEmpty() &&
                        ref.returnType == "V" &&
                        ref.definingClass != "Ljava/lang/Runnable;"
                    ) {
                        ref.definingClass
                    } else {
                        null
                    }
                } else {
                    null
                }
            } ?: throw PatchException("Enter-fullscreen Runnable class not found in $fullscreenManagerClass.${enterFullscreenMethod.name}.")

        val enterRunnableClassDef = mutableClassDefBy(enterRunnableClassName)
        val syncCallSig =
            "$fullscreenManagerClass->$SYNC_FULLSCREEN_METHOD($fullscreenManagerClass)V"
        val candidateMethods = buildList {
            addAll(fullscreenManagerClassDef.methods)
            addAll(enterRunnableClassDef.methods)
        }

        var hookedSetSites = 0
        for (method in candidateMethods) {
            val sites = findSupplierSetSites(method, fullscreenSupplierField, supplierSetMethod)
            if (sites.isEmpty()) continue

            for (site in sites.sortedByDescending { it.setIdx }) {
                method.addInstructions(
                    site.setIdx + 1,
                    invokeStatic1(site.ownerReg, syncCallSig),
                )
            }
            hookedSetSites += sites.size
        }

        if (hookedSetSites < 2) {
            throw PatchException(
                "Expected at least 2 mPersistentModeSupplier.set(...) sites (enter & exit), found $hookedSetSites.",
            )
        }
    }
}
