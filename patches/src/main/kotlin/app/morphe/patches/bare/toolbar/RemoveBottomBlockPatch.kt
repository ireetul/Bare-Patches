package app.morphe.patches.bare.toolbar

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.replaceInstruction
import app.morphe.patcher.patch.Compatibility
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.mutableClassDefBy
import app.morphe.patcher.patch.patch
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
import com.android.tools.smali.dexlib2.immutable.ImmutableField
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodImplementation
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodParameter
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction10x
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction11x

private const val TOOLBAR_CONTROL_CONTAINER =
    "Lorg/chromium/chrome/browser/toolbar/top/ToolbarControlContainer;"
private const val TOOLBAR_PHONE =
    "Lorg/chromium/chrome/browser/toolbar/top/ToolbarPhone;"
private const val COMPOSITOR_VIEW_HOLDER =
    "Lorg/chromium/chrome/browser/compositor/CompositorViewHolder;"
private const val GESTURE_LISTENER_MANAGER =
    "Lorg/chromium/content/browser/GestureListenerManagerImpl;"
private const val TAB_WEB_CONTENTS_DELEGATE =
    "Lorg/chromium/chrome/browser/tab/TabWebContentsDelegateAndroidImpl;"
private const val BROWSER_CONTROLS_MANAGER = "Lce2;"
private const val TOP_TOOLBAR_VIEW_BINDER = "Lzfh;"
private const val TOP_TOOLBAR_MEDIATOR = "Lhgh;"
private const val BOTTOM_CHIN_SCENE_LAYER = "Lpf5;"

// Synthesized scroll-to-hide symbols on CompositorViewHolder.
private const val TOOLBAR_REF_FIELD = "morpheToolbarRef"
private const val SCROLL_STATE_FIELD = "morpheScrollState"
private const val LAST_SOURCE_ID_FIELD = "morpheLastSourceId"
private const val LAST_TAB_ID_FIELD = "morpheLastTabId"
private const val REGISTER_TOOLBAR_METHOD = "morpheRegisterToolbar"
private const val GET_MAX_SLIDE_METHOD = "morpheGetMaxSlide"
private const val ENSURE_SHOWN_METHOD = "morpheEnsureShown"
private const val ON_SCROLL_INFO_METHOD = "morpheOnScrollInfo"
private const val ON_SCROLL_BEGIN_METHOD = "morpheOnScrollBegin"
private const val ON_SCROLL_END_METHOD = "morpheOnScrollEnd"
private const val ON_TAB_CHECK_METHOD = "morpheOnTabCheck"

// Synthesized in-class bridge helpers on GestureListenerManagerImpl (avoids cross-class field access).
private const val DISPATCH_SCROLL_INFO_METHOD = "morpheDispatchScrollInfo"
private const val DISPATCH_SCROLL_BEGIN_METHOD = "morpheDispatchScrollBegin"
private const val DISPATCH_SCROLL_END_METHOD = "morpheDispatchScrollEnd"
private const val DISPATCH_FLING_END_METHOD = "morpheDispatchFlingEnd"

private fun forceReturnZero(method: MutableMethod) {
    method.addInstructions(
        0,
        """
            const/4 v0, 0x0
            return v0
        """.trimIndent(),
    )
}

private fun Instruction.invokeArgRegister(argIndex: Int): Int = when (this) {
    is FiveRegisterInstruction -> when (argIndex) {
        0 -> registerC
        1 -> registerD
        2 -> registerE
        3 -> registerF
        4 -> registerG
        else -> throw IllegalArgumentException("Unsupported argIndex=$argIndex")
    }
    is RegisterRangeInstruction -> startRegister + argIndex
    else -> throw PatchException("Unexpected invoke instruction format: $opcode")
}

private fun MutableMethod.thisParamRegister(): Int {
    val impl = implementation ?: throw PatchException("$definingClass->$name has no implementation.")
    val paramWords = parameterTypes.sumOf { if (it == "J" || it == "D") 2 else 1 }
    return impl.registerCount - paramWords - 1
}

private fun invokeStatic1(reg: Int, methodSmali: String): String =
    if (reg <= 15) {
        "invoke-static { v$reg }, $methodSmali"
    } else {
        "invoke-static/range { v$reg .. v$reg }, $methodSmali"
    }

@Suppress("unused")
val removeBottomBlockPatch = patch(
    name = "Remove bottom address bar block",
    description = "Removes ToolbarPhone's solid backdrop, disables Java/C++ viewport clipping for edge-to-edge rendering, and drives scroll-to-hide from Chromium's scroll and fling lifecycle callbacks.",
) {
    compatibleWith(
        Compatibility(
            name = "Bare Browser",
            packageName = "org.barebrowser",
        ),
    )

    execute {
        // ---------------------------------------------------------------------
        // 1. ToolbarPhone: remove opaque Java ColorDrawable (t0).
        // ---------------------------------------------------------------------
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
            throw PatchException("Outer toolbar ColorDrawable field (t0) not found in onFinishInflate.")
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

        // ---------------------------------------------------------------------
        // 2. CompositorViewHolder: stop Java from shrinking WebContents height
        //    and ContentView bottom margins for bottom controls.
        // ---------------------------------------------------------------------
        val holderClass = mutableClassDefBy(COMPOSITOR_VIEW_HOLDER)

        // 2a. L()V: ignore bottom controls when setting V:Z (mControlsResizeView).
        val updateControlsResizeMethod = holderClass.methods.firstOrNull {
            it.name == "L" && it.parameterTypes.isEmpty() && it.returnType == "V"
        } ?: throw PatchException("L()V not found in $COMPOSITOR_VIEW_HOLDER.")

        val lInsns = updateControlsResizeMethod.implementation?.instructions
            ?: throw PatchException("$COMPOSITOR_VIEW_HOLDER.L()V has no implementation.")

        val vIputIdx = lInsns.indexOfFirst { insn ->
            insn.opcode == Opcode.IPUT_BOOLEAN &&
                ((insn as ReferenceInstruction).reference as FieldReference).let { ref ->
                    ref.definingClass == COMPOSITOR_VIEW_HOLDER && ref.name == "V" && ref.type == "Z"
                }
        }
        if (vIputIdx < 0) {
            throw PatchException("iput-boolean V:Z not found in $COMPOSITOR_VIEW_HOLDER.L()V.")
        }

        val bottomMinHeightGetIdx = (vIputIdx - 1 downTo 0).firstOrNull { idx ->
            val insn = lInsns[idx]
            insn.opcode == Opcode.IGET &&
                ((insn as ReferenceInstruction).reference as FieldReference).let { ref ->
                    ref.definingClass == BROWSER_CONTROLS_MANAGER && ref.name == "A" && ref.type == "I"
                }
        } ?: throw PatchException("iget Lce2;->A:I before V:Z write not found in L()V.")

        val branchIdx = bottomMinHeightGetIdx + 1
        if (branchIdx > lInsns.lastIndex || lInsns[branchIdx].opcode != Opcode.IF_GT) {
            throw PatchException("Expected if-gt after Lce2;->A:I in L()V, found ${lInsns.getOrNull(branchIdx)?.opcode}.")
        }
        updateControlsResizeMethod.replaceInstruction(branchIdx, "nop")

        // 2b. W(Tab)V: zero bottomControlsMinHeight (A) and bottomControlsHeight (z).
        val updateWebContentsSizeMethod = holderClass.methods.firstOrNull {
            it.name == "W" &&
                it.parameterTypes == listOf("Lorg/chromium/chrome/browser/tab/Tab;") &&
                it.returnType == "V"
        } ?: throw PatchException("W(Tab)V not found in $COMPOSITOR_VIEW_HOLDER.")

        val wInsns = updateWebContentsSizeMethod.implementation?.instructions
            ?: throw PatchException("$COMPOSITOR_VIEW_HOLDER.W(Tab)V has no implementation.")

        val bottomFieldGetIndices = wInsns.indices.filter { idx ->
            val insn = wInsns[idx]
            insn.opcode == Opcode.IGET &&
                ((insn as ReferenceInstruction).reference as FieldReference).let { ref ->
                    ref.definingClass == BROWSER_CONTROLS_MANAGER &&
                        (ref.name == "A" || ref.name == "z") &&
                        ref.type == "I"
                }
        }
        if (bottomFieldGetIndices.size < 2) {
            throw PatchException("Expected Lce2;->A:I and Lce2;->z:I reads in $COMPOSITOR_VIEW_HOLDER.W(Tab)V.")
        }
        for (idx in bottomFieldGetIndices.asReversed()) {
            val destReg = (wInsns[idx] as TwoRegisterInstruction).registerA
            updateWebContentsSizeMethod.replaceInstruction(idx, "const/16 v$destReg, 0x0")
        }

        // 2c. O()V: zero bottomMargin applied to fullscreen ContentView children.
        val updateChildrenMethod = holderClass.methods.firstOrNull {
            it.name == "O" && it.parameterTypes.isEmpty() && it.returnType == "V"
        } ?: throw PatchException("O()V not found in $COMPOSITOR_VIEW_HOLDER.")

        val oInsns = updateChildrenMethod.implementation?.instructions
            ?: throw PatchException("$COMPOSITOR_VIEW_HOLDER.O()V has no implementation.")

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
            throw PatchException("Lce2;->f()I call not found in $COMPOSITOR_VIEW_HOLDER.O()V.")
        }

        val intToFloatIdx = ((fCallIdx + 1)..minOf(oInsns.lastIndex, fCallIdx + 8)).firstOrNull { idx ->
            oInsns[idx].opcode == Opcode.INT_TO_FLOAT
        } ?: throw PatchException("int-to-float after Lce2;->f()I not found in O()V.")

        val bottomMarginFloatReg = (oInsns[intToFloatIdx] as TwoRegisterInstruction).registerA
        updateChildrenMethod.replaceInstruction(intToFloatIdx, "const/16 v$bottomMarginFloatReg, 0x0")

        // ---------------------------------------------------------------------
        // 3. TabWebContentsDelegateAndroidImpl: stop C++ LayerTreeHostImpl from
        //    clipping the bottom strip of the webpage to black.
        // ---------------------------------------------------------------------
        val delegateClass = mutableClassDefBy(TAB_WEB_CONTENTS_DELEGATE)

        val getBottomHeight = delegateClass.methods.firstOrNull {
            it.name == "getBottomControlsHeight" && it.parameterTypes.isEmpty() && it.returnType == "I"
        } ?: throw PatchException("getBottomControlsHeight()I not found in $TAB_WEB_CONTENTS_DELEGATE.")
        forceReturnZero(getBottomHeight)

        delegateClass.methods.firstOrNull {
            it.name == "getBottomControlsMinHeight" && it.parameterTypes.isEmpty() && it.returnType == "I"
        }?.let(::forceReturnZero)

        // ---------------------------------------------------------------------
        // 4. TopToolbarOverlayMediator (Lhgh;): hide C++ snapshot while the
        //    live Android ToolbarControlContainer is visible (r() == 0).
        // ---------------------------------------------------------------------
        val mediatorClass = mutableClassDefBy(TOP_TOOLBAR_MEDIATOR)
        val updateVisibilityMethod = mediatorClass.methods.firstOrNull {
            it.name == "h" && it.parameterTypes.isEmpty() && it.returnType == "V"
        } ?: throw PatchException("h()V not found in $TOP_TOOLBAR_MEDIATOR.")

        updateVisibilityMethod.addInstructions(
            0,
            """
                iget-object v0, p0, Lhgh;->y:Lce2;
                if-eqz v0, :morphe_normal_h
                invoke-virtual { v0 }, Lce2;->r()I
                move-result v0
                if-nez v0, :morphe_normal_h
                iget-object v0, p0, Lhgh;->B:Lorg/chromium/ui/modelutil/PropertyModel;
                sget-object v1, Ligh;->h:Lpjc;
                const/4 v2, 0x0
                invoke-virtual { v0, v1, v2 }, Lorg/chromium/ui/modelutil/PropertyModel;->o(Lpjc;Z)V
                return-void
                :morphe_normal_h
                nop
            """.trimIndent(),
        )

        // ---------------------------------------------------------------------
        // 5. Disable C++ EdgeToEdgeBottomChinSceneLayer (Lpf5;).
        // ---------------------------------------------------------------------
        val bottomChinShowing = mutableClassDefBy(BOTTOM_CHIN_SCENE_LAYER).methods.firstOrNull {
            it.name == "o1" && it.parameterTypes.isEmpty() && it.returnType == "Z"
        } ?: throw PatchException("o1()Z not found in $BOTTOM_CHIN_SCENE_LAYER.")
        forceReturnZero(bottomChinShowing)

        // ---------------------------------------------------------------------
        // 6. Zero C++ TopToolbarSceneLayer backdrop, URL color, and shadow.
        // ---------------------------------------------------------------------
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
        val targetBinderMethod = binderMethod
            ?: throw PatchException("LJ/N;->VFFFIIIIJOOZZZ caller not found in $TOP_TOOLBAR_VIEW_BINDER.")
        val binderInsns = targetBinderMethod.implementation?.instructions
            ?: throw PatchException("$TOP_TOOLBAR_VIEW_BINDER.${targetBinderMethod.name} has no implementation.")
        val startReg = (binderInsns[binderJniIdx] as RegisterRangeInstruction).startRegister

        val toolbarBgReg = startReg + 4    // Ligh.e (TOOLBAR_BACKGROUND_COLOR)
        val urlBarColorReg = startReg + 6  // Ligh.f (URL_BAR_COLOR)
        val showShadowReg = startReg + 11  // Ligh.d (SHOW_SHADOW)

        targetBinderMethod.addInstructions(
            binderJniIdx,
            """
                const/16 v$toolbarBgReg, 0x0
                const/16 v$urlBarColorReg, 0x0
                const/16 v$showShadowReg, 0x0
            """.trimIndent(),
        )

        // ---------------------------------------------------------------------
        // 7. Native-grade scroll-to-hide driven by GestureListenerManagerImpl
        //    (updateScrollInfo + onScrollBegin + k() scroll end + onFlingEnd)
        //    with tab/NTP reset via CompositorViewHolder.W(Tab).
        // ---------------------------------------------------------------------
        holderClass.staticFields.add(
            MutableField(
                ImmutableField(
                    COMPOSITOR_VIEW_HOLDER,
                    TOOLBAR_REF_FIELD,
                    "Ljava/lang/ref/WeakReference;",
                    AccessFlags.PRIVATE.value or AccessFlags.STATIC.value,
                    null,
                    null,
                    null,
                ),
            ),
        )
        holderClass.staticFields.add(
            MutableField(
                ImmutableField(
                    COMPOSITOR_VIEW_HOLDER,
                    SCROLL_STATE_FIELD,
                    "[F",
                    AccessFlags.PRIVATE.value or AccessFlags.STATIC.value,
                    null,
                    null,
                    null,
                ),
            ),
        )
        holderClass.staticFields.add(
            MutableField(
                ImmutableField(
                    COMPOSITOR_VIEW_HOLDER,
                    LAST_SOURCE_ID_FIELD,
                    "I",
                    AccessFlags.PRIVATE.value or AccessFlags.STATIC.value,
                    null,
                    null,
                    null,
                ),
            ),
        )
        holderClass.staticFields.add(
            MutableField(
                ImmutableField(
                    COMPOSITOR_VIEW_HOLDER,
                    LAST_TAB_ID_FIELD,
                    "I",
                    AccessFlags.PRIVATE.value or AccessFlags.STATIC.value,
                    null,
                    null,
                    null,
                ),
            ),
        )

        // 7a. Register ToolbarControlContainer in onFinishInflate().
        val registerToolbarHelper = MutableMethod(
            ImmutableMethod(
                COMPOSITOR_VIEW_HOLDER,
                REGISTER_TOOLBAR_METHOD,
                listOf(ImmutableMethodParameter("Landroid/view/View;", null, null)),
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
        registerToolbarHelper.addInstructions(
            0,
            """
                new-instance v0, Ljava/lang/ref/WeakReference;
                invoke-direct { v0, p0 }, Ljava/lang/ref/WeakReference;-><init>(Ljava/lang/Object;)V
                sput-object v0, $COMPOSITOR_VIEW_HOLDER->$TOOLBAR_REF_FIELD:Ljava/lang/ref/WeakReference;
                const/4 v0, 0x0
                sput-object v0, $COMPOSITOR_VIEW_HOLDER->$SCROLL_STATE_FIELD:[F
                sput v0, $COMPOSITOR_VIEW_HOLDER->$LAST_SOURCE_ID_FIELD:I
                sput v0, $COMPOSITOR_VIEW_HOLDER->$LAST_TAB_ID_FIELD:I
            """.trimIndent(),
        )
        holderClass.methods.add(registerToolbarHelper)

        // 7b. Dynamic slide distance: (parent.height - view.top) + 8dp shadow clearance;
        //     returns 0f if toolbar is docked in the top half of its parent.
        val getMaxSlideHelper = MutableMethod(
            ImmutableMethod(
                COMPOSITOR_VIEW_HOLDER,
                GET_MAX_SLIDE_METHOD,
                listOf(ImmutableMethodParameter("Landroid/view/View;", null, null)),
                "F",
                AccessFlags.PRIVATE.value or AccessFlags.STATIC.value,
                null,
                null,
                ImmutableMethodImplementation(
                    5,
                    listOf(ImmutableInstruction11x(Opcode.RETURN, 0)),
                    null,
                    null,
                ),
            ),
        )
        getMaxSlideHelper.addInstructions(
            0,
            """
                const/4 v0, 0x0
                if-eqz p0, :done
                invoke-virtual { p0 }, Landroid/view/View;->getHeight()I
                move-result v1
                if-lez v1, :done
                invoke-virtual { p0 }, Landroid/view/View;->getParent()Landroid/view/ViewParent;
                move-result-object v2
                instance-of v3, v2, Landroid/view/View;
                if-eqz v3, :compute_float
                check-cast v2, Landroid/view/View;
                invoke-virtual { v2 }, Landroid/view/View;->getHeight()I
                move-result v2
                if-lez v2, :compute_float
                invoke-virtual { p0 }, Landroid/view/View;->getTop()I
                move-result v3
                div-int/lit8 v0, v2, 0x2
                if-ge v3, v0, :is_bottom
                const/4 v0, 0x0
                return v0
                :is_bottom
                sub-int/2addr v2, v3
                if-le v2, v1, :compute_float
                move v1, v2
                :compute_float
                int-to-float v0, v1
                invoke-virtual { p0 }, Landroid/view/View;->getResources()Landroid/content/res/Resources;
                move-result-object v1
                invoke-virtual { v1 }, Landroid/content/res/Resources;->getDisplayMetrics()Landroid/util/DisplayMetrics;
                move-result-object v1
                iget v1, v1, Landroid/util/DisplayMetrics;->density:F
                const v2, 0x41000000
                mul-float/2addr v1, v2
                add-float/2addr v0, v1
                :done
                nop
            """.trimIndent(),
        )
        holderClass.methods.add(getMaxSlideHelper)

        // 7c. Smoothly restore toolbar to resting baseY if currently hidden/offset.
        val ensureShownHelper = MutableMethod(
            ImmutableMethod(
                COMPOSITOR_VIEW_HOLDER,
                ENSURE_SHOWN_METHOD,
                emptyList(),
                "V",
                AccessFlags.PRIVATE.value or AccessFlags.STATIC.value,
                null,
                null,
                ImmutableMethodImplementation(
                    6,
                    listOf(ImmutableInstruction10x(Opcode.RETURN_VOID)),
                    null,
                    null,
                ),
            ),
        )
        ensureShownHelper.addInstructions(
            0,
            """
                sget-object v0, $COMPOSITOR_VIEW_HOLDER->$TOOLBAR_REF_FIELD:Ljava/lang/ref/WeakReference;
                if-eqz v0, :done
                invoke-virtual { v0 }, Ljava/lang/ref/WeakReference;->get()Ljava/lang/Object;
                move-result-object v0
                check-cast v0, Landroid/view/View;
                if-eqz v0, :done
                sget-object v1, $COMPOSITOR_VIEW_HOLDER->$SCROLL_STATE_FIELD:[F
                if-eqz v1, :done
                const/4 v2, 0x4
                const/4 v3, 0x0
                aput v3, v1, v2
                const/4 v2, 0x3
                aget v2, v1, v2
                invoke-virtual { v0 }, Landroid/view/View;->getTranslationY()F
                move-result v3
                sub-float/2addr v3, v2
                invoke-static { v3 }, Ljava/lang/Math;->abs(F)F
                move-result v3
                const v4, 0x3f000000
                cmpl-float v3, v3, v4
                if-lez v3, :done
                invoke-virtual { v0 }, Landroid/view/View;->animate()Landroid/view/ViewPropertyAnimator;
                move-result-object v3
                invoke-virtual { v3 }, Landroid/view/ViewPropertyAnimator;->cancel()V
                invoke-virtual { v0 }, Landroid/view/View;->animate()Landroid/view/ViewPropertyAnimator;
                move-result-object v3
                invoke-virtual { v3, v2 }, Landroid/view/ViewPropertyAnimator;->translationY(F)Landroid/view/ViewPropertyAnimator;
                move-result-object v3
                const-wide/16 v4, 0xb4
                invoke-virtual { v3, v4, v5 }, Landroid/view/ViewPropertyAnimator;->setDuration(J)Landroid/view/ViewPropertyAnimator;
                move-result-object v3
                invoke-virtual { v3 }, Landroid/view/ViewPropertyAnimator;->start()V
                :done
                nop
            """.trimIndent(),
        )
        holderClass.methods.add(ensureShownHelper)

        // 7d. Scroll begin: cancel any snap animation and sync currentOffset.
        val onScrollBeginHelper = MutableMethod(
            ImmutableMethod(
                COMPOSITOR_VIEW_HOLDER,
                ON_SCROLL_BEGIN_METHOD,
                emptyList(),
                "V",
                AccessFlags.PUBLIC.value or AccessFlags.STATIC.value,
                null,
                null,
                ImmutableMethodImplementation(
                    4,
                    listOf(ImmutableInstruction10x(Opcode.RETURN_VOID)),
                    null,
                    null,
                ),
            ),
        )
        onScrollBeginHelper.addInstructions(
            0,
            """
                sget-object v0, $COMPOSITOR_VIEW_HOLDER->$TOOLBAR_REF_FIELD:Ljava/lang/ref/WeakReference;
                if-eqz v0, :done
                invoke-virtual { v0 }, Ljava/lang/ref/WeakReference;->get()Ljava/lang/Object;
                move-result-object v0
                check-cast v0, Landroid/view/View;
                if-eqz v0, :done
                invoke-virtual { v0 }, Landroid/view/View;->animate()Landroid/view/ViewPropertyAnimator;
                move-result-object v1
                invoke-virtual { v1 }, Landroid/view/ViewPropertyAnimator;->cancel()V
                sget-object v1, $COMPOSITOR_VIEW_HOLDER->$SCROLL_STATE_FIELD:[F
                if-eqz v1, :done
                const/4 v2, 0x3
                aget v2, v1, v2
                invoke-virtual { v0 }, Landroid/view/View;->getTranslationY()F
                move-result v3
                sub-float/2addr v3, v2
                const/4 v2, 0x4
                aput v3, v1, v2
                :done
                nop
            """.trimIndent(),
        )
        holderClass.methods.add(onScrollBeginHelper)

        // 7e. Scroll/fling end: snap cleanly to shown or hidden at midpoint.
        val onScrollEndHelper = MutableMethod(
            ImmutableMethod(
                COMPOSITOR_VIEW_HOLDER,
                ON_SCROLL_END_METHOD,
                emptyList(),
                "V",
                AccessFlags.PUBLIC.value or AccessFlags.STATIC.value,
                null,
                null,
                ImmutableMethodImplementation(
                    8,
                    listOf(ImmutableInstruction10x(Opcode.RETURN_VOID)),
                    null,
                    null,
                ),
            ),
        )
        onScrollEndHelper.addInstructions(
            0,
            """
                sget-object v0, $COMPOSITOR_VIEW_HOLDER->$TOOLBAR_REF_FIELD:Ljava/lang/ref/WeakReference;
                if-eqz v0, :done
                invoke-virtual { v0 }, Ljava/lang/ref/WeakReference;->get()Ljava/lang/Object;
                move-result-object v0
                check-cast v0, Landroid/view/View;
                if-eqz v0, :done
                sget-object v1, $COMPOSITOR_VIEW_HOLDER->$SCROLL_STATE_FIELD:[F
                if-eqz v1, :done
                invoke-static { v0 }, $COMPOSITOR_VIEW_HOLDER->$GET_MAX_SLIDE_METHOD(Landroid/view/View;)F
                move-result v2
                const/4 v3, 0x0
                cmpl-float v4, v2, v3
                if-lez v4, :done
                const/4 v4, 0x3
                aget v4, v1, v4
                invoke-virtual { v0 }, Landroid/view/View;->getTranslationY()F
                move-result v5
                sub-float/2addr v5, v4
                const v6, 0x3f000000
                cmpl-float v7, v5, v6
                if-lez v7, :done
                sub-float v6, v2, v6
                cmpg-float v7, v5, v6
                if-gez v7, :done
                const v6, 0x3f000000
                mul-float/2addr v6, v2
                cmpl-float v5, v5, v6
                if-lez v5, :snap_show
                move v3, v2
                :snap_show
                const/4 v5, 0x4
                aput v3, v1, v5
                add-float/2addr v4, v3
                invoke-virtual { v0 }, Landroid/view/View;->animate()Landroid/view/ViewPropertyAnimator;
                move-result-object v5
                invoke-virtual { v5 }, Landroid/view/ViewPropertyAnimator;->cancel()V
                invoke-virtual { v0 }, Landroid/view/View;->animate()Landroid/view/ViewPropertyAnimator;
                move-result-object v5
                invoke-virtual { v5, v4 }, Landroid/view/ViewPropertyAnimator;->translationY(F)Landroid/view/ViewPropertyAnimator;
                move-result-object v5
                const-wide/16 v6, 0xb4
                invoke-virtual { v5, v6, v7 }, Landroid/view/ViewPropertyAnimator;->setDuration(J)Landroid/view/ViewPropertyAnimator;
                move-result-object v5
                invoke-virtual { v5 }, Landroid/view/ViewPropertyAnimator;->start()V
                :done
                nop
            """.trimIndent(),
        )
        holderClass.methods.add(onScrollEndHelper)

        // 7f. Tab/NTP check: restore bar on tab switch or native page (NTP/Bookmarks).
        val onTabCheckHelper = MutableMethod(
            ImmutableMethod(
                COMPOSITOR_VIEW_HOLDER,
                ON_TAB_CHECK_METHOD,
                listOf(ImmutableMethodParameter("Lorg/chromium/chrome/browser/tab/Tab;", null, null)),
                "V",
                AccessFlags.PRIVATE.value or AccessFlags.STATIC.value,
                null,
                null,
                ImmutableMethodImplementation(
                    4,
                    listOf(ImmutableInstruction10x(Opcode.RETURN_VOID)),
                    null,
                    null,
                ),
            ),
        )
        onTabCheckHelper.addInstructions(
            0,
            """
                if-eqz p0, :done
                invoke-static { p0 }, Ljava/lang/System;->identityHashCode(Ljava/lang/Object;)I
                move-result v0
                sget v1, $COMPOSITOR_VIEW_HOLDER->$LAST_TAB_ID_FIELD:I
                invoke-interface { p0 }, Lorg/chromium/chrome/browser/tab/Tab;->isNativePage()Z
                move-result v2
                if-ne v0, v1, :reset
                if-eqz v2, :done
                :reset
                sput v0, $COMPOSITOR_VIEW_HOLDER->$LAST_TAB_ID_FIELD:I
                const/4 v0, 0x0
                sput v0, $COMPOSITOR_VIEW_HOLDER->$LAST_SOURCE_ID_FIELD:I
                invoke-static {}, $COMPOSITOR_VIEW_HOLDER->$ENSURE_SHOWN_METHOD()V
                :done
                nop
            """.trimIndent(),
        )
        holderClass.methods.add(onTabCheckHelper)

        val wTabReg = updateWebContentsSizeMethod.thisParamRegister() + 1
        updateWebContentsSizeMethod.addInstructions(
            0,
            invokeStatic1(
                wTabReg,
                "$COMPOSITOR_VIEW_HOLDER->$ON_TAB_CHECK_METHOD(Lorg/chromium/chrome/browser/tab/Tab;)V",
            ),
        )

        // 7g. Frame-by-frame 1:1 scroll tracker (no delayed timers).
        //     state = [lastScrollYPix, lastPageScale, lastViewportHeight, baseY, currentOffset].
        val onScrollInfoHelper = MutableMethod(
            ImmutableMethod(
                COMPOSITOR_VIEW_HOLDER,
                ON_SCROLL_INFO_METHOD,
                listOf(
                    ImmutableMethodParameter("Ljava/lang/Object;", null, null),
                    ImmutableMethodParameter("F", null, null),
                    ImmutableMethodParameter("F", null, null),
                    ImmutableMethodParameter("F", null, null),
                    ImmutableMethodParameter("F", null, null),
                ),
                "V",
                AccessFlags.PUBLIC.value or AccessFlags.STATIC.value,
                null,
                null,
                ImmutableMethodImplementation(
                    15,
                    listOf(ImmutableInstruction10x(Opcode.RETURN_VOID)),
                    null,
                    null,
                ),
            ),
        )
        onScrollInfoHelper.addInstructions(
            0,
            """
                sget-object v0, $COMPOSITOR_VIEW_HOLDER->$TOOLBAR_REF_FIELD:Ljava/lang/ref/WeakReference;
                if-eqz v0, :done
                invoke-virtual { v0 }, Ljava/lang/ref/WeakReference;->get()Ljava/lang/Object;
                move-result-object v0
                check-cast v0, Landroid/view/View;
                if-eqz v0, :done

                invoke-static { v0 }, $COMPOSITOR_VIEW_HOLDER->$GET_MAX_SLIDE_METHOD(Landroid/view/View;)F
                move-result v3
                const/4 v2, 0x0
                cmpl-float v2, v3, v2
                if-lez v2, :done

                invoke-virtual { v0 }, Landroid/view/View;->getResources()Landroid/content/res/Resources;
                move-result-object v2
                invoke-virtual { v2 }, Landroid/content/res/Resources;->getDisplayMetrics()Landroid/util/DisplayMetrics;
                move-result-object v2
                iget v2, v2, Landroid/util/DisplayMetrics;->density:F

                mul-float v4, p1, p2
                mul-float/2addr v4, v2

                invoke-static { p0 }, Ljava/lang/System;->identityHashCode(Ljava/lang/Object;)I
                move-result v5

                sget-object v1, $COMPOSITOR_VIEW_HOLDER->$SCROLL_STATE_FIELD:[F
                if-nez v1, :has_state
                const/4 v6, 0x5
                new-array v1, v6, [F
                const/4 v6, 0x0
                aput v4, v1, v6
                const/4 v6, 0x1
                aput p2, v1, v6
                const/4 v6, 0x2
                aput p4, v1, v6
                invoke-virtual { v0 }, Landroid/view/View;->getTranslationY()F
                move-result v6
                const/4 v7, 0x3
                aput v6, v1, v7
                sput-object v1, $COMPOSITOR_VIEW_HOLDER->$SCROLL_STATE_FIELD:[F
                sput v5, $COMPOSITOR_VIEW_HOLDER->$LAST_SOURCE_ID_FIELD:I
                return-void

                :has_state
                sget v6, $COMPOSITOR_VIEW_HOLDER->$LAST_SOURCE_ID_FIELD:I
                if-eq v5, v6, :same_source
                sput v5, $COMPOSITOR_VIEW_HOLDER->$LAST_SOURCE_ID_FIELD:I
                const/4 v6, 0x0
                aput v4, v1, v6
                const/4 v6, 0x1
                aput p2, v1, v6
                const/4 v6, 0x2
                aput p4, v1, v6
                invoke-static {}, $COMPOSITOR_VIEW_HOLDER->$ENSURE_SHOWN_METHOD()V
                return-void

                :same_source
                const/4 v9, 0x0
                aget v6, v1, v9
                aput v4, v1, v9
                const/4 v9, 0x1
                aget v7, v1, v9
                aput p2, v1, v9
                const/4 v9, 0x2
                aget v8, v1, v9
                aput p4, v1, v9

                const v9, 0x40000000
                add-float v9, p4, v9
                cmpg-float v9, p3, v9
                if-gtz v9, :check_top
                invoke-static {}, $COMPOSITOR_VIEW_HOLDER->$ENSURE_SHOWN_METHOD()V
                return-void

                :check_top
                const v9, 0x3f800000
                cmpg-float v9, v4, v9
                if-gtz v9, :check_zoom
                invoke-static {}, $COMPOSITOR_VIEW_HOLDER->$ENSURE_SHOWN_METHOD()V
                return-void

                :check_zoom
                sub-float v7, p2, v7
                invoke-static { v7 }, Ljava/lang/Math;->abs(F)F
                move-result v7
                const v9, 0x3a83126f
                cmpl-float v7, v7, v9
                if-lez v7, :check_resize
                return-void

                :check_resize
                sub-float v8, p4, v8
                invoke-static { v8 }, Ljava/lang/Math;->abs(F)F
                move-result v8
                const v9, 0x3f800000
                cmpl-float v8, v8, v9
                if-lez v8, :compute_delta
                return-void

                :compute_delta
                sub-float v6, v4, v6
                const/4 v7, 0x0
                cmpl-float v7, v6, v7
                if-eqz v7, :done

                invoke-virtual { v0 }, Landroid/view/View;->animate()Landroid/view/ViewPropertyAnimator;
                move-result-object v7
                invoke-virtual { v7 }, Landroid/view/ViewPropertyAnimator;->cancel()V

                const/4 v7, 0x3
                aget v7, v1, v7
                invoke-virtual { v0 }, Landroid/view/View;->getTranslationY()F
                move-result v8
                sub-float/2addr v8, v7

                add-float/2addr v8, v6
                const/4 v9, 0x0
                invoke-static { v9, v8 }, Ljava/lang/Math;->max(FF)F
                move-result v8
                invoke-static { v3, v8 }, Ljava/lang/Math;->min(FF)F
                move-result v8

                const/4 v9, 0x4
                aput v8, v1, v9

                add-float v9, v7, v8
                invoke-virtual { v0, v9 }, Landroid/view/View;->setTranslationY(F)V

                :done
                nop
            """.trimIndent(),
        )
        holderClass.methods.add(onScrollInfoHelper)

        // 7h. Hook GestureListenerManagerImpl with in-class visibility/fling guards.
        val gestureManagerClass = mutableClassDefBy(GESTURE_LISTENER_MANAGER)

        val dispatchScrollInfo = MutableMethod(
            ImmutableMethod(
                GESTURE_LISTENER_MANAGER,
                DISPATCH_SCROLL_INFO_METHOD,
                listOf(
                    ImmutableMethodParameter(GESTURE_LISTENER_MANAGER, null, null),
                    ImmutableMethodParameter("F", null, null),
                    ImmutableMethodParameter("F", null, null),
                    ImmutableMethodParameter("F", null, null),
                    ImmutableMethodParameter("F", null, null),
                ),
                "V",
                AccessFlags.PRIVATE.value or AccessFlags.STATIC.value,
                null,
                null,
                ImmutableMethodImplementation(
                    7,
                    listOf(ImmutableInstruction10x(Opcode.RETURN_VOID)),
                    null,
                    null,
                ),
            ),
        )
        dispatchScrollInfo.addInstructions(
            0,
            """
                iget-object v0, p0, Lorg/chromium/content/browser/GestureListenerManagerImpl;->v:Lorg/chromium/ui/base/ViewAndroidDelegate;
                if-eqz v0, :done
                iget-object v0, v0, Lorg/chromium/ui/base/ViewAndroidDelegate;->b:Landroid/widget/FrameLayout;
                if-eqz v0, :done
                invoke-virtual { v0 }, Landroid/view/View;->isShown()Z
                move-result v0
                if-eqz v0, :done
                invoke-static { p0, p1, p2, p3, p4 }, $COMPOSITOR_VIEW_HOLDER->$ON_SCROLL_INFO_METHOD(Ljava/lang/Object;FFFF)V
                :done
                nop
            """.trimIndent(),
        )
        gestureManagerClass.methods.add(dispatchScrollInfo)

        val dispatchScrollBegin = MutableMethod(
            ImmutableMethod(
                GESTURE_LISTENER_MANAGER,
                DISPATCH_SCROLL_BEGIN_METHOD,
                listOf(ImmutableMethodParameter(GESTURE_LISTENER_MANAGER, null, null)),
                "V",
                AccessFlags.PRIVATE.value or AccessFlags.STATIC.value,
                null,
                null,
                ImmutableMethodImplementation(
                    2,
                    listOf(ImmutableInstruction10x(Opcode.RETURN_VOID)),
                    null,
                    null,
                ),
            ),
        )
        dispatchScrollBegin.addInstructions(
            0,
            """
                iget-object v0, p0, Lorg/chromium/content/browser/GestureListenerManagerImpl;->v:Lorg/chromium/ui/base/ViewAndroidDelegate;
                if-eqz v0, :done
                iget-object v0, v0, Lorg/chromium/ui/base/ViewAndroidDelegate;->b:Landroid/widget/FrameLayout;
                if-eqz v0, :done
                invoke-virtual { v0 }, Landroid/view/View;->isShown()Z
                move-result v0
                if-eqz v0, :done
                invoke-static {}, $COMPOSITOR_VIEW_HOLDER->$ON_SCROLL_BEGIN_METHOD()V
                :done
                nop
            """.trimIndent(),
        )
        gestureManagerClass.methods.add(dispatchScrollBegin)

        val dispatchScrollEnd = MutableMethod(
            ImmutableMethod(
                GESTURE_LISTENER_MANAGER,
                DISPATCH_SCROLL_END_METHOD,
                listOf(ImmutableMethodParameter(GESTURE_LISTENER_MANAGER, null, null)),
                "V",
                AccessFlags.PRIVATE.value or AccessFlags.STATIC.value,
                null,
                null,
                ImmutableMethodImplementation(
                    2,
                    listOf(ImmutableInstruction10x(Opcode.RETURN_VOID)),
                    null,
                    null,
                ),
            ),
        )
        dispatchScrollEnd.addInstructions(
            0,
            """
                iget-boolean v0, p0, Lorg/chromium/content/browser/GestureListenerManagerImpl;->B:Z
                if-nez v0, :done
                iget-object v0, p0, Lorg/chromium/content/browser/GestureListenerManagerImpl;->v:Lorg/chromium/ui/base/ViewAndroidDelegate;
                if-eqz v0, :done
                iget-object v0, v0, Lorg/chromium/ui/base/ViewAndroidDelegate;->b:Landroid/widget/FrameLayout;
                if-eqz v0, :done
                invoke-virtual { v0 }, Landroid/view/View;->isShown()Z
                move-result v0
                if-eqz v0, :done
                invoke-static {}, $COMPOSITOR_VIEW_HOLDER->$ON_SCROLL_END_METHOD()V
                :done
                nop
            """.trimIndent(),
        )
        gestureManagerClass.methods.add(dispatchScrollEnd)

        val dispatchFlingEnd = MutableMethod(
            ImmutableMethod(
                GESTURE_LISTENER_MANAGER,
                DISPATCH_FLING_END_METHOD,
                listOf(ImmutableMethodParameter(GESTURE_LISTENER_MANAGER, null, null)),
                "V",
                AccessFlags.PRIVATE.value or AccessFlags.STATIC.value,
                null,
                null,
                ImmutableMethodImplementation(
                    2,
                    listOf(ImmutableInstruction10x(Opcode.RETURN_VOID)),
                    null,
                    null,
                ),
            ),
        )
        dispatchFlingEnd.addInstructions(
            0,
            """
                iget-object v0, p0, Lorg/chromium/content/browser/GestureListenerManagerImpl;->v:Lorg/chromium/ui/base/ViewAndroidDelegate;
                if-eqz v0, :done
                iget-object v0, v0, Lorg/chromium/ui/base/ViewAndroidDelegate;->b:Landroid/widget/FrameLayout;
                if-eqz v0, :done
                invoke-virtual { v0 }, Landroid/view/View;->isShown()Z
                move-result v0
                if-eqz v0, :done
                invoke-static {}, $COMPOSITOR_VIEW_HOLDER->$ON_SCROLL_END_METHOD()V
                :done
                nop
            """.trimIndent(),
        )
        gestureManagerClass.methods.add(dispatchFlingEnd)

        val updateScrollInfoMethod = gestureManagerClass.methods.firstOrNull {
            it.name == "updateScrollInfo" &&
                it.parameterTypes == listOf("F", "F", "F", "F", "F", "F", "F", "F", "F", "F", "Z") &&
                it.returnType == "V"
        } ?: throw PatchException("updateScrollInfo(FFFFFFFFFFZ)V not found in $GESTURE_LISTENER_MANAGER.")

        val localRegs = (updateScrollInfoMethod.implementation?.registerCount ?: 0) - 12
        if (localRegs < 5) {
            throw PatchException("Not enough local registers ($localRegs) in updateScrollInfo.")
        }

        updateScrollInfoMethod.addInstructions(
            0,
            """
                move-object/from16 v0, p0
                move/from16 v1, p2
                move/from16 v2, p3
                move/from16 v3, p7
                move/from16 v4, p9
                invoke-static { v0, v1, v2, v3, v4 }, $GESTURE_LISTENER_MANAGER->$DISPATCH_SCROLL_INFO_METHOD($GESTURE_LISTENER_MANAGER${"FFFF"})V
            """.trimIndent(),
        )

        val onScrollBeginMethod = gestureManagerClass.methods.firstOrNull {
            it.name == "onScrollBegin" && it.parameterTypes == listOf("Z") && it.returnType == "V"
        } ?: throw PatchException("onScrollBegin(Z)V not found in $GESTURE_LISTENER_MANAGER.")
        onScrollBeginMethod.addInstructions(
            0,
            invokeStatic1(
                onScrollBeginMethod.thisParamRegister(),
                "$GESTURE_LISTENER_MANAGER->$DISPATCH_SCROLL_BEGIN_METHOD($GESTURE_LISTENER_MANAGER)V",
            ),
        )

        val scrollEndMethod = gestureManagerClass.methods.firstOrNull {
            it.name == "k" && it.parameterTypes.isEmpty() && it.returnType == "V"
        } ?: throw PatchException("k()V not found in $GESTURE_LISTENER_MANAGER.")
        scrollEndMethod.addInstructions(
            0,
            invokeStatic1(
                scrollEndMethod.thisParamRegister(),
                "$GESTURE_LISTENER_MANAGER->$DISPATCH_SCROLL_END_METHOD($GESTURE_LISTENER_MANAGER)V",
            ),
        )

        val onFlingEndMethod = gestureManagerClass.methods.firstOrNull {
            it.name == "onFlingEnd" && it.parameterTypes.isEmpty() && it.returnType == "V"
        } ?: throw PatchException("onFlingEnd()V not found in $GESTURE_LISTENER_MANAGER.")
        onFlingEndMethod.addInstructions(
            0,
            invokeStatic1(
                onFlingEndMethod.thisParamRegister(),
                "$GESTURE_LISTENER_MANAGER->$DISPATCH_FLING_END_METHOD($GESTURE_LISTENER_MANAGER)V",
            ),
        )

        // 7i. Register ToolbarControlContainer in onFinishInflate().
        val containerClass = mutableClassDefBy(TOOLBAR_CONTROL_CONTAINER)
        val registerSmali =
            "$COMPOSITOR_VIEW_HOLDER->$REGISTER_TOOLBAR_METHOD(Landroid/view/View;)V"
        val containerOnFinishInflate = containerClass.methods.firstOrNull {
            it.name == "onFinishInflate" && it.parameterTypes.isEmpty() && it.returnType == "V"
        }
        if (containerOnFinishInflate != null) {
            val insns = containerOnFinishInflate.implementation?.instructions
                ?: throw PatchException("$TOOLBAR_CONTROL_CONTAINER.onFinishInflate has no implementation.")
            val superInflateIdx = insns.indexOfFirst { insn ->
                (insn.opcode == Opcode.INVOKE_SUPER || insn.opcode == Opcode.INVOKE_SUPER_RANGE) &&
                    ((insn as ReferenceInstruction).reference as MethodReference).let {
                        it.name == "onFinishInflate" && it.parameterTypes.isEmpty()
                    }
            }
            if (superInflateIdx >= 0) {
                val thisReg = insns[superInflateIdx].invokeArgRegister(0)
                containerOnFinishInflate.addInstructions(
                    superInflateIdx + 1,
                    invokeStatic1(thisReg, registerSmali),
                )
            } else {
                val thisReg = containerOnFinishInflate.thisParamRegister()
                containerOnFinishInflate.addInstructions(0, invokeStatic1(thisReg, registerSmali))
            }
        } else {
            val containerSuper = containerClass.superclass
                ?: throw PatchException("$TOOLBAR_CONTROL_CONTAINER has no superclass.")
            val synthesizedInflate = MutableMethod(
                ImmutableMethod(
                    TOOLBAR_CONTROL_CONTAINER,
                    "onFinishInflate",
                    emptyList(),
                    "V",
                    AccessFlags.PUBLIC.value,
                    null,
                    null,
                    ImmutableMethodImplementation(
                        1,
                        listOf(ImmutableInstruction10x(Opcode.RETURN_VOID)),
                        null,
                        null,
                    ),
                ),
            )
            synthesizedInflate.addInstructions(
                0,
                """
                    invoke-super { p0 }, $containerSuper->onFinishInflate()V
                    invoke-static { p0 }, $registerSmali
                """.trimIndent(),
            )
            containerClass.methods.add(synthesizedInflate)
        }
    }
}
