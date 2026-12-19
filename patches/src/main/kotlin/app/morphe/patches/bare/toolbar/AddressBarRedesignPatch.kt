package app.morphe.patches.bare.toolbar

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.addInstructionsWithLabels
import app.morphe.patcher.extensions.InstructionExtensions.replaceInstruction
import app.morphe.patcher.patch.Compatibility
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.patch.classDefBy
import app.morphe.patcher.patch.mutableClassDefBy
import app.morphe.patcher.util.proxy.mutableTypes.MutableClass
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.RegisterRangeInstruction
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodImplementation
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodParameter
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction10x
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction11x

// -----------------------------------------------------------------------------
// Tunable visual constants
// -----------------------------------------------------------------------------
private const val RESTING_INSET_DP = 26f       // Side inset shortening the resting pill (dp).
private const val PILL_ELEVATION_DP = 6f       // Floating shadow elevation (dp).
private const val PILL_CORNER_RADIUS_DP = 1000f // Clamped to height/2 for true circular ends.
private const val STROKE_WIDTH_DP = 1f         // Pill border thickness (dp).
private const val BASE_TEXT_PADDING_DP = 10f   // Minimum inner left/right text padding (dp).

// 80% opaque / 20% transparent frosted fill (ARGB 0xCC000000 as signed 32-bit hex).
private const val DARK_PILL_ALPHA_MASK = "-0x34000000"
private const val LIGHT_PILL_ALPHA_MASK = "-0x34000000"
private const val DARK_STROKE_COLOR = "0x2effffff"  // ~18% white 1dp border.
private const val LIGHT_STROKE_COLOR = "0x1f000000" // ~12% black 1dp border.

// -----------------------------------------------------------------------------
// Unobfuscated Chromium / Android class descriptors
// -----------------------------------------------------------------------------
private const val TOOLBAR_HAIRLINE_VIEW =
    "Lorg/chromium/chrome/browser/toolbar/ToolbarHairlineView;"
private const val TOOLBAR_CONTROL_CONTAINER =
    "Lorg/chromium/chrome/browser/toolbar/top/ToolbarControlContainer;"
private const val TOOLBAR_COORDINATOR_LAYOUT =
    "Lorg/chromium/chrome/browser/toolbar/top/ToolbarControlContainer\$ToolbarViewResourceCoordinatorLayout;"
private const val TOOLBAR_PHONE =
    "Lorg/chromium/chrome/browser/toolbar/top/ToolbarPhone;"
private const val STATUS_ICON_VIEW =
    "Lorg/chromium/chrome/browser/omnibox/status/StatusIconView;"
private const val URL_BAR =
    "Lorg/chromium/chrome/browser/omnibox/UrlBarApi26;"
private const val LOCATION_BAR_MODEL =
    "Lorg/chromium/chrome/browser/toolbar/LocationBarModel;"
private const val TAB_INTERFACE =
    "Lorg/chromium/chrome/browser/tab/Tab;"
private const val GURL_TYPE =
    "Lorg/chromium/url/GURL;"

private const val DRAW_LOCATION_BAR_ANCHOR = "ToolbarPhone.drawLocationBar"
private const val GET_URL_BAR_DATA_ANCHOR = "LocationBarModel.getUrlBarData"

// -----------------------------------------------------------------------------
// Synthesized helper names
// -----------------------------------------------------------------------------
private const val HIDE_HAIRLINE_METHOD = "morpheHideHairline"
private const val DISABLE_VIEWGROUP_CLIP_METHOD = "morpheDisableViewGroupClipping"
private const val DISABLE_CONTAINER_CLIP_METHOD = "morpheDisableContainerClipping"
private const val GET_RESTING_INSET_METHOD = "morpheGetRestingInset"
private const val CONFIGURE_FLOATING_METHOD = "morpheConfigureFloatingToolbar"
private const val APPLY_FROSTED_PILL_METHOD = "morpheApplyFrostedPill"
private const val APPLY_CORNER_RADIUS_METHOD = "morpheApplyCornerRadius"
private const val APPLY_CORNER_RADII_METHOD = "morpheApplyCornerRadii"
private const val FORCE_HIDE_STATUS_ICON_METHOD = "morpheForceHideStatusIcon"
private const val SYNC_URL_BAR_STYLE_METHOD = "morpheSyncUrlBarStyle"
private const val APPLY_URL_BAR_STYLE_METHOD = "morpheApplyUrlBarStyle"
private const val ORIG_GET_URL_BAR_DATA_METHOD = "morpheOrigGetUrlBarData"
private const val APPLY_PAGE_TITLE_METHOD = "morpheApplyPageTitle"
private const val NOTIFY_URL_ON_TITLE_METHOD = "morpheNotifyUrlOnTitleChanged"

// -----------------------------------------------------------------------------
// Small bytecode helpers
// -----------------------------------------------------------------------------
private fun Float.toSmaliHex(): String {
    val bits = java.lang.Float.floatToRawIntBits(this)
    return if (bits < 0) {
        "-0x" + (-bits.toLong()).toString(16)
    } else {
        "0x" + bits.toString(16)
    }
}

private fun FieldReference.toSmali() = "$definingClass->$name:$type"

private fun MethodReference.toSmali() =
    "$definingClass->$name(${parameterTypes.joinToString("")})$returnType"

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

private fun invokeStatic2(reg1: Int, reg2: Int, methodSmali: String): String? = when {
    reg1 <= 15 && reg2 <= 15 -> "invoke-static { v$reg1, v$reg2 }, $methodSmali"
    reg2 == reg1 + 1 -> "invoke-static/range { v$reg1 .. v$reg2 }, $methodSmali"
    else -> null
}

private fun invokeDirect1(reg: Int, methodSmali: String): String =
    if (reg <= 15) {
        "invoke-direct { v$reg }, $methodSmali"
    } else {
        "invoke-direct/range { v$reg .. v$reg }, $methodSmali"
    }

private fun hookPostSuperConstructors(
    targetClass: MutableClass,
    helperSmali: String,
    required: Boolean,
) {
    val superType = targetClass.superclass
        ?: throw PatchException("${targetClass.type} has no superclass.")
    var hookedCount = 0

    for (ctor in targetClass.methods) {
        if (ctor.name != "<init>") continue
        val insns = ctor.implementation?.instructions ?: continue
        val thisReg = ctor.thisParamRegister()

        val superInitIdx = insns.indexOfFirst { insn ->
            if (insn.opcode != Opcode.INVOKE_DIRECT && insn.opcode != Opcode.INVOKE_DIRECT_RANGE) {
                return@indexOfFirst false
            }
            val ref = (insn as ReferenceInstruction).reference as MethodReference
            ref.name == "<init>" &&
                ref.definingClass == superType &&
                insn.invokeArgRegister(0) == thisReg
        }
        if (superInitIdx < 0) continue

        ctor.addInstructions(superInitIdx + 1, invokeStatic1(thisReg, helperSmali))
        hookedCount++
    }

    if (required && hookedCount == 0) {
        throw PatchException("No super.<init> constructor hook point found in ${targetClass.type}.")
    }
}

@Suppress("unused")
val addressBarRedesignPatch = bytecodePatch(
    name = "Redesign address bar",
    description = "Styles the address bar as a shorter, circular frosted pill with border, hides the website icon, displays the page title instead of the URL, and centers the text.",
) {
    compatibleWith(
        Compatibility(
            name = "Bare Browser",
            packageName = "org.barebrowser",
        ),
    )

    execute {
        val restingInsetHex = RESTING_INSET_DP.toSmaliHex()
        val pillElevationHex = PILL_ELEVATION_DP.toSmaliHex()
        val pillCornerRadiusHex = PILL_CORNER_RADIUS_DP.toSmaliHex()
        val strokeWidthHex = STROKE_WIDTH_DP.toSmaliHex()
        val basePaddingHex = BASE_TEXT_PADDING_DP.toSmaliHex()

        // =====================================================================
        // MODULE 1: Floating pill geometry, shorter width, hairline & unclipping
        // =====================================================================

        // 1a. ToolbarHairlineView: hide divider via setAlpha(0f).
        val hairlineClass = mutableClassDefBy(TOOLBAR_HAIRLINE_VIEW)
        val hideHairlineHelper = MutableMethod(
            ImmutableMethod(
                TOOLBAR_HAIRLINE_VIEW,
                HIDE_HAIRLINE_METHOD,
                listOf(ImmutableMethodParameter("Landroid/view/View;", null, null)),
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
        hideHairlineHelper.addInstructions(
            0,
            """
                const/4 v0, 0x0
                invoke-virtual { p0, v0 }, Landroid/view/View;->setAlpha(F)V
            """.trimIndent(),
        )
        hairlineClass.methods.add(hideHairlineHelper)

        hookPostSuperConstructors(
            targetClass = hairlineClass,
            helperSmali = "$TOOLBAR_HAIRLINE_VIEW->$HIDE_HAIRLINE_METHOD(Landroid/view/View;)V",
            required = true,
        )

        // 1b. Unclip ToolbarControlContainer & ToolbarViewResourceCoordinatorLayout
        //     (append-only so swipeHideAddressBarPatch stacks cleanly in any order).
        for (viewGroupType in listOf(TOOLBAR_CONTROL_CONTAINER, TOOLBAR_COORDINATOR_LAYOUT)) {
            val vgClass = runCatching { mutableClassDefBy(viewGroupType) }.getOrNull() ?: continue
            val unclipHelper = MutableMethod(
                ImmutableMethod(
                    viewGroupType,
                    DISABLE_VIEWGROUP_CLIP_METHOD,
                    listOf(ImmutableMethodParameter("Landroid/view/ViewGroup;", null, null)),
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
            unclipHelper.addInstructions(
                0,
                """
                    const/4 v0, 0x0
                    invoke-virtual { p0, v0 }, Landroid/view/ViewGroup;->setClipChildren(Z)V
                    invoke-virtual { p0, v0 }, Landroid/view/ViewGroup;->setClipToPadding(Z)V
                """.trimIndent(),
            )
            vgClass.methods.add(unclipHelper)

            hookPostSuperConstructors(
                targetClass = vgClass,
                helperSmali = "$viewGroupType->$DISABLE_VIEWGROUP_CLIP_METHOD(Landroid/view/ViewGroup;)V",
                required = (viewGroupType == TOOLBAR_CONTROL_CONTAINER),
            )
        }

        val containerClass = mutableClassDefBy(TOOLBAR_CONTROL_CONTAINER)
        val containerSuper = containerClass.superclass
            ?: throw PatchException("$TOOLBAR_CONTROL_CONTAINER has no superclass.")
        val coordinatorField = containerClass.fields.firstOrNull {
            it.type == TOOLBAR_COORDINATOR_LAYOUT
        }

        val coordClipBlock = if (coordinatorField != null) {
            """
                iget-object v1, p0, ${coordinatorField.toSmali()}
                if-eqz v1, :skip_coord
                invoke-virtual { v1, v0 }, Landroid/view/ViewGroup;->setClipChildren(Z)V
                invoke-virtual { v1, v0 }, Landroid/view/ViewGroup;->setClipToPadding(Z)V
                :skip_coord
            """.trimIndent()
        } else {
            ""
        }

        val containerClipHelper = MutableMethod(
            ImmutableMethod(
                TOOLBAR_CONTROL_CONTAINER,
                DISABLE_CONTAINER_CLIP_METHOD,
                listOf(ImmutableMethodParameter(TOOLBAR_CONTROL_CONTAINER, null, null)),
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
        containerClipHelper.addInstructionsWithLabels(
            0,
            """
                const/4 v0, 0x0
                invoke-virtual { p0, v0 }, Landroid/view/ViewGroup;->setClipChildren(Z)V
                invoke-virtual { p0, v0 }, Landroid/view/ViewGroup;->setClipToPadding(Z)V
                $coordClipBlock
                invoke-virtual { p0 }, Landroid/view/View;->getParent()Landroid/view/ViewParent;
                move-result-object v1
                instance-of v2, v1, Landroid/view/ViewGroup;
                if-eqz v2, :skip_parent
                check-cast v1, Landroid/view/ViewGroup;
                invoke-virtual { v1, v0 }, Landroid/view/ViewGroup;->setClipChildren(Z)V
                invoke-virtual { v1, v0 }, Landroid/view/ViewGroup;->setClipToPadding(Z)V
                :skip_parent
                nop
            """.trimIndent(),
        )
        containerClass.methods.add(containerClipHelper)

        val containerHelperSmali =
            "$TOOLBAR_CONTROL_CONTAINER->$DISABLE_CONTAINER_CLIP_METHOD($TOOLBAR_CONTROL_CONTAINER)V"
        val containerOnFinishInflate = containerClass.methods.firstOrNull {
            it.name == "onFinishInflate" && it.parameterTypes.isEmpty() && it.returnType == "V"
        }
        if (containerOnFinishInflate != null) {
            val insns = containerOnFinishInflate.implementation?.instructions
                ?: throw PatchException("$TOOLBAR_CONTROL_CONTAINER.onFinishInflate has no implementation.")

            val coordIputIdx = if (coordinatorField != null) {
                insns.indexOfFirst { insn ->
                    insn.opcode == Opcode.IPUT_OBJECT &&
                        (insn as ReferenceInstruction).reference == coordinatorField
                }
            } else {
                -1
            }

            if (coordIputIdx >= 0) {
                val thisReg = (insns[coordIputIdx] as TwoRegisterInstruction).registerB
                containerOnFinishInflate.addInstructions(
                    coordIputIdx + 1,
                    invokeStatic1(thisReg, containerHelperSmali),
                )
            } else {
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
                        invokeStatic1(thisReg, containerHelperSmali),
                    )
                } else {
                    val thisReg = containerOnFinishInflate.thisParamRegister()
                    containerOnFinishInflate.addInstructions(
                        0,
                        invokeStatic1(thisReg, containerHelperSmali),
                    )
                }
            }
        } else {
            val synthesizedOnFinishInflate = MutableMethod(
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
            synthesizedOnFinishInflate.addInstructions(
                0,
                """
                    invoke-super { p0 }, $containerSuper->onFinishInflate()V
                    invoke-static { p0 }, $containerHelperSmali
                """.trimIndent(),
            )
            containerClass.methods.add(synthesizedOnFinishInflate)
        }

        // 1c. ToolbarPhone: dynamically resolve pill Drawable (u0) and resting inset (H0:I).
        val toolbarPhoneClass = mutableClassDefBy(TOOLBAR_PHONE)

        val drawLocationBarMethod = toolbarPhoneClass.methods.firstOrNull { method ->
            method.parameterTypes == listOf("Landroid/graphics/Canvas;", "J") &&
                method.returnType == "Z" &&
                method.implementation?.instructions?.any { insn ->
                    (insn.opcode == Opcode.CONST_STRING || insn.opcode == Opcode.CONST_STRING_JUMBO) &&
                        ((insn as ReferenceInstruction).reference as? StringReference)?.string == DRAW_LOCATION_BAR_ANCHOR
                } == true
        } ?: throw PatchException("Method anchored by \"$DRAW_LOCATION_BAR_ANCHOR\" not found in $TOOLBAR_PHONE.")

        val drawLocInsns = drawLocationBarMethod.implementation?.instructions
            ?: throw PatchException("drawLocationBar method has no implementation.")

        val pillDrawableField = drawLocInsns.asSequence()
            .filter { it.opcode == Opcode.IGET_OBJECT }
            .map { (it as ReferenceInstruction).reference as FieldReference }
            .filter { it.definingClass == TOOLBAR_PHONE && !it.type.startsWith("Landroid/") }
            .distinctBy { it.name }
            .firstOrNull { fieldRef ->
                val cls = runCatching { classDefBy(fieldRef.type) }.getOrNull() ?: return@firstOrNull false
                cls.superclass == "Landroid/graphics/drawable/Drawable;" &&
                    cls.fields.any { it.type == "Landroid/graphics/drawable/GradientDrawable;" }
            } ?: throw PatchException("Pill Drawable field not found in drawLocationBar.")

        val toolbarInit = toolbarPhoneClass.methods.firstOrNull {
            it.name == "<init>" &&
                it.parameterTypes == listOf("Landroid/content/Context;", "Landroid/util/AttributeSet;")
        } ?: throw PatchException("<init>(Context, AttributeSet) not found in $TOOLBAR_PHONE.")

        val toolbarInitInsns = toolbarInit.implementation?.instructions
            ?: throw PatchException("$TOOLBAR_PHONE.<init> has no implementation.")

        val initIntFields = toolbarInitInsns.asSequence()
            .filter { it.opcode == Opcode.IPUT }
            .map { (it as ReferenceInstruction).reference as FieldReference }
            .filter { it.definingClass == TOOLBAR_PHONE && it.type == "I" }
            .toSet()

        val marginMethodRefs = drawLocInsns.asSequence()
            .filter { it.opcode == Opcode.INVOKE_VIRTUAL }
            .map { (it as ReferenceInstruction).reference as MethodReference }
            .filter {
                it.definingClass == TOOLBAR_PHONE &&
                    it.parameterTypes == listOf("I") &&
                    it.returnType == "I"
            }
            .distinctBy { it.name }
            .toList()

        val restingInsetField = marginMethodRefs.firstNotNullOfOrNull { ref ->
            val method = toolbarPhoneClass.methods.firstOrNull {
                it.name == ref.name && it.parameterTypes == ref.parameterTypes && it.returnType == ref.returnType
            } ?: return@firstNotNullOfOrNull null
            val intGets = method.implementation?.instructions.orEmpty().asSequence()
                .filter { it.opcode == Opcode.IGET }
                .map { (it as ReferenceInstruction).reference as FieldReference }
                .filter { it.definingClass == TOOLBAR_PHONE && it.type == "I" && it in initIntFields }
                .distinctBy { it.name }
                .toList()
            intGets.singleOrNull()
        } ?: throw PatchException("Resting side-inset field could not be resolved in $TOOLBAR_PHONE.")

        // 1d. ToolbarPhone.<init>: shorten resting bar width via 26dp side inset.
        val getRestingInsetHelper = MutableMethod(
            ImmutableMethod(
                TOOLBAR_PHONE,
                GET_RESTING_INSET_METHOD,
                listOf(ImmutableMethodParameter("Landroid/view/View;", null, null)),
                "I",
                AccessFlags.PRIVATE.value or AccessFlags.STATIC.value,
                null,
                null,
                ImmutableMethodImplementation(
                    3,
                    listOf(ImmutableInstruction11x(Opcode.RETURN, 0)),
                    null,
                    null,
                ),
            ),
        )
        getRestingInsetHelper.addInstructions(
            0,
            """
                invoke-virtual { p0 }, Landroid/view/View;->getResources()Landroid/content/res/Resources;
                move-result-object v0
                invoke-virtual { v0 }, Landroid/content/res/Resources;->getDisplayMetrics()Landroid/util/DisplayMetrics;
                move-result-object v0
                iget v0, v0, Landroid/util/DisplayMetrics;->density:F
                const v1, $restingInsetHex
                mul-float/2addr v0, v1
                invoke-static { v0 }, Ljava/lang/Math;->round(F)I
                move-result v0
            """.trimIndent(),
        )
        toolbarPhoneClass.methods.add(getRestingInsetHelper)

        val insetIputIndices = toolbarInitInsns.indices.filter { idx ->
            val insn = toolbarInitInsns[idx]
            insn.opcode == Opcode.IPUT && (insn as ReferenceInstruction).reference == restingInsetField
        }
        if (insetIputIndices.isEmpty()) {
            throw PatchException("No iput to ${restingInsetField.toSmali()} found in $TOOLBAR_PHONE.<init>.")
        }
        for (idx in insetIputIndices.asReversed()) {
            val iput = toolbarInitInsns[idx] as TwoRegisterInstruction
            val valReg = iput.registerA
            val thisReg = iput.registerB
            toolbarInit.addInstructions(
                idx + 1,
                """
                    ${invokeStatic1(thisReg, "$TOOLBAR_PHONE->$GET_RESTING_INSET_METHOD(Landroid/view/View;)I")}
                    move-result v$valReg
                    iput v$valReg, v$thisReg, ${restingInsetField.toSmali()}
                """.trimIndent(),
            )
        }

        // 1e. ToolbarPhone.onFinishInflate: unclip ToolbarPhone & elevate pill view (v0).
        //     (Leaves t0 backdrop and dispatchDraw untouched for removeBottomBlockPatch.)
        val onFinishInflate = toolbarPhoneClass.methods.firstOrNull {
            it.name == "onFinishInflate" && it.parameterTypes.isEmpty() && it.returnType == "V"
        } ?: throw PatchException("onFinishInflate()V not found in $TOOLBAR_PHONE.")

        val inflateInsns = onFinishInflate.implementation?.instructions
            ?: throw PatchException("$TOOLBAR_PHONE.onFinishInflate has no implementation.")

        val v0IputIdx = inflateInsns.indices.lastOrNull { idx ->
            val insn = inflateInsns[idx]
            if (insn.opcode != Opcode.IPUT_OBJECT) return@lastOrNull false
            val fieldRef = (insn as ReferenceInstruction).reference as FieldReference
            if (fieldRef.definingClass != TOOLBAR_PHONE || fieldRef.type != "Landroid/view/View;") {
                return@lastOrNull false
            }
            val hasFindViewById = (maxOf(0, idx - 3) until idx).any { prevIdx ->
                val prev = inflateInsns[prevIdx]
                if (prev.opcode != Opcode.INVOKE_VIRTUAL) return@any false
                val ref = (prev as ReferenceInstruction).reference as MethodReference
                ref.name == "findViewById" && ref.parameterTypes == listOf("I")
            }
            if (!hasFindViewById) return@lastOrNull false

            var sawFlagCheck = false
            var sawGet = false
            for (nextIdx in (idx + 1)..minOf(inflateInsns.lastIndex, idx + 10)) {
                val next = inflateInsns[nextIdx]
                if (!sawFlagCheck && next.opcode == Opcode.INVOKE_VIRTUAL) {
                    val ref = (next as ReferenceInstruction).reference as MethodReference
                    if (ref.parameterTypes.isEmpty() && ref.returnType == "Z") {
                        sawFlagCheck = true
                    }
                } else if (sawFlagCheck && !sawGet && next.opcode == Opcode.IGET_OBJECT &&
                    (next as ReferenceInstruction).reference == fieldRef
                ) {
                    sawGet = true
                } else if (sawGet && next.opcode == Opcode.INVOKE_VIRTUAL) {
                    val ref = (next as ReferenceInstruction).reference as MethodReference
                    if (ref.name == "setVisibility" && ref.parameterTypes == listOf("I")) {
                        return@lastOrNull true
                    }
                }
            }
            false
        }

        val v0Field = v0IputIdx?.let {
            (inflateInsns[it] as ReferenceInstruction).reference as FieldReference
        }

        val elevationBlock = if (v0Field != null) {
            """
                iget-object v0, p0, ${v0Field.toSmali()}
                if-eqz v0, :skip_elevation
                invoke-virtual { p0 }, Landroid/view/View;->getResources()Landroid/content/res/Resources;
                move-result-object v1
                invoke-virtual { v1 }, Landroid/content/res/Resources;->getDisplayMetrics()Landroid/util/DisplayMetrics;
                move-result-object v1
                iget v1, v1, Landroid/util/DisplayMetrics;->density:F
                const v2, $pillElevationHex
                mul-float/2addr v1, v2
                invoke-virtual { v0, v1 }, Landroid/view/View;->setElevation(F)V
                :skip_elevation
            """.trimIndent()
        } else {
            ""
        }

        val configureFloatingHelper = MutableMethod(
            ImmutableMethod(
                TOOLBAR_PHONE,
                CONFIGURE_FLOATING_METHOD,
                listOf(ImmutableMethodParameter(TOOLBAR_PHONE, null, null)),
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
        configureFloatingHelper.addInstructionsWithLabels(
            0,
            """
                const/4 v0, 0x0
                invoke-virtual { p0, v0 }, Landroid/view/ViewGroup;->setClipChildren(Z)V
                invoke-virtual { p0, v0 }, Landroid/view/ViewGroup;->setClipToPadding(Z)V
                $elevationBlock
                nop
            """.trimIndent(),
        )
        toolbarPhoneClass.methods.add(configureFloatingHelper)

        val configureSmali = "$TOOLBAR_PHONE->$CONFIGURE_FLOATING_METHOD($TOOLBAR_PHONE)V"
        if (v0IputIdx != null) {
            val v0ThisReg = (inflateInsns[v0IputIdx] as TwoRegisterInstruction).registerB
            onFinishInflate.addInstructions(v0IputIdx + 1, invokeStatic1(v0ThisReg, configureSmali))
        } else {
            val superIdx = inflateInsns.indexOfFirst { insn ->
                (insn.opcode == Opcode.INVOKE_SUPER || insn.opcode == Opcode.INVOKE_SUPER_RANGE) &&
                    ((insn as ReferenceInstruction).reference as MethodReference).name == "onFinishInflate"
            }
            if (superIdx >= 0) {
                val thisReg = inflateInsns[superIdx].invokeArgRegister(0)
                onFinishInflate.addInstructions(superIdx + 1, invokeStatic1(thisReg, configureSmali))
            } else {
                val thisReg = onFinishInflate.thisParamRegister()
                onFinishInflate.addInstructions(0, invokeStatic1(thisReg, configureSmali))
            }
        }

        // =====================================================================
        // MODULE 2: Frosted transparency (80% opaque), 1dp border & circular pill
        // =====================================================================
        val pillClass = mutableClassDefBy(pillDrawableField.type)
        val gradField = pillClass.fields.singleOrNull {
            it.type == "Landroid/graphics/drawable/GradientDrawable;"
        } ?: throw PatchException("Expected unique GradientDrawable field in ${pillClass.type}.")

        var setColorMethod: MutableMethod? = null
        var setColorIdx = -1
        for (method in pillClass.methods) {
            if (method.parameterTypes != listOf("I") || method.returnType != "V") continue
            val insns = method.implementation?.instructions ?: continue
            val idx = insns.indexOfFirst { insn ->
                if (insn.opcode != Opcode.INVOKE_VIRTUAL && insn.opcode != Opcode.INVOKE_VIRTUAL_RANGE) {
                    return@indexOfFirst false
                }
                val ref = (insn as ReferenceInstruction).reference as MethodReference
                ref.definingClass == "Landroid/graphics/drawable/GradientDrawable;" &&
                    ref.name == "setColor" &&
                    ref.parameterTypes == listOf("I")
            }
            if (idx >= 0) {
                setColorMethod = method
                setColorIdx = idx
                break
            }
        }
        val colorMethod = setColorMethod
            ?: throw PatchException("GradientDrawable.setColor(I)V caller not found in ${pillClass.type}.")
        val colorInsns = colorMethod.implementation?.instructions
            ?: throw PatchException("${pillClass.type}.${colorMethod.name} has no implementation.")

        val darkFlagField = (setColorIdx - 1 downTo 0).firstNotNullOfOrNull { idx ->
            val insn = colorInsns[idx]
            if (insn.opcode != Opcode.IPUT_BOOLEAN) return@firstNotNullOfOrNull null
            val ref = (insn as ReferenceInstruction).reference as FieldReference
            if (ref.definingClass == pillClass.type) ref else null
        } ?: throw PatchException("Dark-pill boolean flag not found in ${pillClass.type}.${colorMethod.name}.")

        val gradGetIdx = (setColorIdx - 1 downTo maxOf(0, setColorIdx - 4)).firstOrNull { idx ->
            val insn = colorInsns[idx]
            insn.opcode == Opcode.IGET_OBJECT &&
                (insn as ReferenceInstruction).reference == gradField
        } ?: throw PatchException("iget-object on ${gradField.toSmali()} not found before setColor.")

        val pillThisReg = (colorInsns[gradGetIdx] as TwoRegisterInstruction).registerB
        val colorArgReg = colorInsns[setColorIdx].invokeArgRegister(1)
        val applyFrostedCall = invokeStatic2(
            pillThisReg,
            colorArgReg,
            "${pillClass.type}->$APPLY_FROSTED_PILL_METHOD(${pillClass.type}I)V",
        ) ?: throw PatchException(
            "Unexpected high registers (this=v$pillThisReg, color=v$colorArgReg) in ${pillClass.type}.${colorMethod.name}.",
        )

        val densityField = pillClass.methods.asSequence()
            .filter { it.name == "<init>" }
            .firstNotNullOfOrNull { initMethod ->
                val insns = initMethod.implementation?.instructions ?: return@firstNotNullOfOrNull null
                val dmDensityIdx = insns.indexOfFirst { insn ->
                    if (insn.opcode != Opcode.IGET) return@indexOfFirst false
                    val ref = (insn as ReferenceInstruction).reference as FieldReference
                    ref.definingClass == "Landroid/util/DisplayMetrics;" && ref.name == "density"
                }
                if (dmDensityIdx < 0) return@firstNotNullOfOrNull null
                ((dmDensityIdx + 1)..minOf(insns.lastIndex, dmDensityIdx + 6)).firstNotNullOfOrNull { idx ->
                    val insn = insns[idx]
                    if (insn.opcode != Opcode.IPUT) return@firstNotNullOfOrNull null
                    val ref = (insn as ReferenceInstruction).reference as FieldReference
                    if (ref.definingClass == pillClass.type && ref.type == "F") ref else null
                }
            }

        val loadDensitySmali = if (densityField != null) {
            "iget v1, p0, ${densityField.toSmali()}"
        } else {
            """
                invoke-static {}, Landroid/content/res/Resources;->getSystem()Landroid/content/res/Resources;
                move-result-object v1
                invoke-virtual { v1 }, Landroid/content/res/Resources;->getDisplayMetrics()Landroid/util/DisplayMetrics;
                move-result-object v1
                iget v1, v1, Landroid/util/DisplayMetrics;->density:F
            """.trimIndent()
        }

        // Snapshot existing pill methods before adding synthesized helpers so corner hooks
        // only rewrite original Chromium calls.
        val existingPillMethods = pillClass.methods.toList()

        val frostedPillHelper = MutableMethod(
            ImmutableMethod(
                pillClass.type,
                APPLY_FROSTED_PILL_METHOD,
                listOf(
                    ImmutableMethodParameter(pillClass.type, null, null),
                    ImmutableMethodParameter("I", null, null),
                ),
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
        frostedPillHelper.addInstructionsWithLabels(
            0,
            """
                iget-object v0, p0, ${gradField.toSmali()}
                if-eqz v0, :done
                ushr-int/lit8 v1, p1, 0x18
                if-nez v1, :apply_frosted
                invoke-virtual { v0, p1 }, Landroid/graphics/drawable/GradientDrawable;->setColor(I)V
                const/4 v1, 0x0
                invoke-virtual { v0, v1, v1 }, Landroid/graphics/drawable/GradientDrawable;->setStroke(II)V
                return-void
                :apply_frosted
                const v1, 0x00ffffff
                and-int/2addr v1, p1
                iget-boolean v2, p0, ${darkFlagField.toSmali()}
                if-eqz v2, :light_mode
                const v2, $DARK_PILL_ALPHA_MASK
                or-int/2addr v1, v2
                const v2, $DARK_STROKE_COLOR
                goto :apply_style
                :light_mode
                const v2, $LIGHT_PILL_ALPHA_MASK
                or-int/2addr v1, v2
                const v2, $LIGHT_STROKE_COLOR
                :apply_style
                invoke-virtual { v0, v1 }, Landroid/graphics/drawable/GradientDrawable;->setColor(I)V
                $loadDensitySmali
                const v3, $strokeWidthHex
                mul-float/2addr v1, v3
                invoke-static { v1 }, Ljava/lang/Math;->round(F)I
                move-result v1
                const/4 v3, 0x1
                invoke-static { v3, v1 }, Ljava/lang/Math;->max(II)I
                move-result v1
                invoke-virtual { v0, v1, v2 }, Landroid/graphics/drawable/GradientDrawable;->setStroke(II)V
                const v1, $pillCornerRadiusHex
                invoke-virtual { v0, v1 }, Landroid/graphics/drawable/GradientDrawable;->setCornerRadius(F)V
                :done
                nop
            """.trimIndent(),
        )
        pillClass.methods.add(frostedPillHelper)
        colorMethod.replaceInstruction(setColorIdx, applyFrostedCall)

        // Keep corners circular even if Chromium calls setCornerRadius(F) or setCornerRadii([F)
        // during bounds or focus transitions (preserves 0f if Chromium intentionally squares it).
        val cornerRadiusHelper = MutableMethod(
            ImmutableMethod(
                pillClass.type,
                APPLY_CORNER_RADIUS_METHOD,
                listOf(
                    ImmutableMethodParameter("Landroid/graphics/drawable/GradientDrawable;", null, null),
                    ImmutableMethodParameter("F", null, null),
                ),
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
        cornerRadiusHelper.addInstructionsWithLabels(
            0,
            """
                if-eqz p0, :done
                const/4 v0, 0x0
                cmpl-float v1, p1, v0
                if-lez v1, :do_set
                const p1, $pillCornerRadiusHex
                :do_set
                invoke-virtual { p0, p1 }, Landroid/graphics/drawable/GradientDrawable;->setCornerRadius(F)V
                :done
                nop
            """.trimIndent(),
        )

        val cornerRadiiHelper = MutableMethod(
            ImmutableMethod(
                pillClass.type,
                APPLY_CORNER_RADII_METHOD,
                listOf(
                    ImmutableMethodParameter("Landroid/graphics/drawable/GradientDrawable;", null, null),
                    ImmutableMethodParameter("[F", null, null),
                ),
                "V",
                AccessFlags.PRIVATE.value or AccessFlags.STATIC.value,
                null,
                null,
                ImmutableMethodImplementation(
                    9,
                    listOf(ImmutableInstruction10x(Opcode.RETURN_VOID)),
                    null,
                    null,
                ),
            ),
        )
        cornerRadiiHelper.addInstructionsWithLabels(
            0,
            """
                if-eqz p0, :done
                if-nez p1, :clone_radii
                invoke-virtual { p0, p1 }, Landroid/graphics/drawable/GradientDrawable;->setCornerRadii([F)V
                return-void
                :clone_radii
                array-length v0, p1
                new-array v1, v0, [F
                const/4 v2, 0x0
                const/4 v3, 0x0
                const v4, $pillCornerRadiusHex
                :loop
                if-ge v2, v0, :apply
                aget v5, p1, v2
                cmpl-float v6, v5, v3
                if-lez v6, :store
                move v5, v4
                :store
                aput v5, v1, v2
                add-int/lit8 v2, v2, 0x1
                goto :loop
                :apply
                invoke-virtual { p0, v1 }, Landroid/graphics/drawable/GradientDrawable;->setCornerRadii([F)V
                :done
                nop
            """.trimIndent(),
        )

        var hookedCornerRadius = false
        var hookedCornerRadii = false
        val cornerRadiusSmali =
            "${pillClass.type}->$APPLY_CORNER_RADIUS_METHOD(Landroid/graphics/drawable/GradientDrawable;F)V"
        val cornerRadiiSmali =
            "${pillClass.type}->$APPLY_CORNER_RADII_METHOD(Landroid/graphics/drawable/GradientDrawable;[F)V"

        for (method in existingPillMethods) {
            val insns = method.implementation?.instructions ?: continue
            for (idx in insns.indices.reversed()) {
                val insn = insns[idx]
                if (insn.opcode != Opcode.INVOKE_VIRTUAL && insn.opcode != Opcode.INVOKE_VIRTUAL_RANGE) {
                    continue
                }
                val ref = (insn as ReferenceInstruction).reference as MethodReference
                if (ref.definingClass != "Landroid/graphics/drawable/GradientDrawable;") continue

                val reg0 = insn.invokeArgRegister(0)
                val reg1 = insn.invokeArgRegister(1)
                when {
                    ref.name == "setCornerRadius" && ref.parameterTypes == listOf("F") -> {
                        val replacement = invokeStatic2(reg0, reg1, cornerRadiusSmali) ?: continue
                        method.replaceInstruction(idx, replacement)
                        hookedCornerRadius = true
                    }
                    ref.name == "setCornerRadii" && ref.parameterTypes == listOf("[F") -> {
                        val replacement = invokeStatic2(reg0, reg1, cornerRadiiSmali) ?: continue
                        method.replaceInstruction(idx, replacement)
                        hookedCornerRadii = true
                    }
                }
            }
        }
        if (hookedCornerRadius) pillClass.methods.add(cornerRadiusHelper)
        if (hookedCornerRadii) pillClass.methods.add(cornerRadiiHelper)

        // Delegate getOutline(Outline) to GradientDrawable so v0 casts a circular pill shadow.
        val hasGetOutline = pillClass.methods.any {
            it.name == "getOutline" &&
                it.parameterTypes == listOf("Landroid/graphics/Outline;") &&
                it.returnType == "V"
        }
        if (!hasGetOutline) {
            val getOutlineMethod = MutableMethod(
                ImmutableMethod(
                    pillClass.type,
                    "getOutline",
                    listOf(ImmutableMethodParameter("Landroid/graphics/Outline;", null, null)),
                    "V",
                    AccessFlags.PUBLIC.value,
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
            getOutlineMethod.addInstructionsWithLabels(
                0,
                """
                    iget-object v0, p0, ${gradField.toSmali()}
                    if-eqz v0, :fallback_super
                    invoke-virtual { v0, p1 }, Landroid/graphics/drawable/GradientDrawable;->getOutline(Landroid/graphics/Outline;)V
                    return-void
                    :fallback_super
                    invoke-super { p0, p1 }, Landroid/graphics/drawable/Drawable;->getOutline(Landroid/graphics/Outline;)V
                """.trimIndent(),
            )
            pillClass.methods.add(getOutlineMethod)
        }

        // =====================================================================
        // MODULE 3: Hide website icon/logo + kill Chromium's placeholder Space
        // =====================================================================
        val statusIconClass = mutableClassDefBy(STATUS_ICON_VIEW)
        val statusIconChildField = statusIconClass.fields.firstOrNull {
            it.type == "Landroid/view/View;"
        }
        val statusSpaceField = statusIconClass.fields.firstOrNull {
            it.type == "Landroid/widget/Space;"
        }

        val hideChildIconBlock = if (statusIconChildField != null) {
            """
                iget-object v1, p0, ${statusIconChildField.toSmali()}
                if-eqz v1, :skip_icon_child
                invoke-virtual { v1, v0 }, Landroid/view/View;->setVisibility(I)V
                :skip_icon_child
            """.trimIndent()
        } else {
            ""
        }

        val hideSpaceBlock = if (statusSpaceField != null) {
            """
                iget-object v1, p0, ${statusSpaceField.toSmali()}
                if-eqz v1, :skip_space_child
                invoke-virtual { v1, v0 }, Landroid/view/View;->setVisibility(I)V
                :skip_space_child
            """.trimIndent()
        } else {
            ""
        }

        val existingStatusMethods = statusIconClass.methods.toList()

        val forceHideStatusHelper = MutableMethod(
            ImmutableMethod(
                STATUS_ICON_VIEW,
                FORCE_HIDE_STATUS_ICON_METHOD,
                emptyList(),
                "V",
                AccessFlags.PRIVATE.value or AccessFlags.FINAL.value,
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
        forceHideStatusHelper.addInstructionsWithLabels(
            0,
            """
                const/16 v0, 0x8
                invoke-super { p0, v0 }, Landroid/view/View;->setVisibility(I)V
                $hideChildIconBlock
                $hideSpaceBlock
                nop
            """.trimIndent(),
        )
        statusIconClass.methods.add(forceHideStatusHelper)

        val forceHideSmali = "$STATUS_ICON_VIEW->$FORCE_HIDE_STATUS_ICON_METHOD()V"

        // Hook onFinishInflate() right before return-void so q and r are already bound.
        val statusInflate = existingStatusMethods.firstOrNull {
            it.name == "onFinishInflate" && it.parameterTypes.isEmpty() && it.returnType == "V"
        }
        if (statusInflate != null) {
            val insns = statusInflate.implementation?.instructions
                ?: throw PatchException("$STATUS_ICON_VIEW.onFinishInflate has no implementation.")
            val retIdx = insns.indexOfLast { it.opcode == Opcode.RETURN_VOID }
            if (retIdx >= 0) {
                val thisReg = statusInflate.thisParamRegister()
                statusInflate.addInstructions(retIdx, invokeDirect1(thisReg, forceHideSmali))
            }
        }

        // Hook setVisibility(I)V to keep StatusIconView, icon (q), and Space (r) all GONE.
        val statusSetVis = existingStatusMethods.firstOrNull {
            it.name == "setVisibility" && it.parameterTypes == listOf("I") && it.returnType == "V"
        }
        if (statusSetVis != null) {
            val thisReg = statusSetVis.thisParamRegister()
            statusSetVis.addInstructions(
                0,
                """
                    ${invokeDirect1(thisReg, forceHideSmali)}
                    return-void
                """.trimIndent(),
            )
        }

        // Hook any (Z)V visibility toggle (e.g. a(Z)) calling super.setVisibility(I)V.
        for (method in existingStatusMethods) {
            if (method.parameterTypes != listOf("Z") || method.returnType != "V") continue
            val callsSuperSetVis = method.implementation?.instructions?.any { insn ->
                (insn.opcode == Opcode.INVOKE_SUPER || insn.opcode == Opcode.INVOKE_SUPER_RANGE) &&
                    ((insn as ReferenceInstruction).reference as MethodReference).let {
                        it.name == "setVisibility" && it.parameterTypes == listOf("I")
                    }
            } == true
            if (callsSuperSetVis) {
                val thisReg = method.thisParamRegister()
                method.addInstructions(
                    0,
                    """
                        ${invokeDirect1(thisReg, forceHideSmali)}
                        return-void
                    """.trimIndent(),
                )
            }
        }

        // =====================================================================
        // MODULE 4: Exact centered text in UrlBarApi26 (left-aligned on focus)
        // =====================================================================
        val urlBarClass = mutableClassDefBy(URL_BAR)
        val urlBarSuper = urlBarClass.superclass
            ?: throw PatchException("$URL_BAR has no superclass.")

        val applyUrlBarStyleHelper = MutableMethod(
            ImmutableMethod(
                URL_BAR,
                APPLY_URL_BAR_STYLE_METHOD,
                listOf(
                    ImmutableMethodParameter("Landroid/widget/TextView;", null, null),
                    ImmutableMethodParameter("Z", null, null),
                ),
                "V",
                AccessFlags.PRIVATE.value or AccessFlags.STATIC.value,
                null,
                null,
                ImmutableMethodImplementation(
                    12,
                    listOf(ImmutableInstruction10x(Opcode.RETURN_VOID)),
                    null,
                    null,
                ),
            ),
        )
        applyUrlBarStyleHelper.addInstructionsWithLabels(
            0,
            """
                if-eqz p0, :done

                invoke-virtual { p0 }, Landroid/view/View;->getResources()Landroid/content/res/Resources;
                move-result-object v0
                invoke-virtual { v0 }, Landroid/content/res/Resources;->getDisplayMetrics()Landroid/util/DisplayMetrics;
                move-result-object v0
                iget v0, v0, Landroid/util/DisplayMetrics;->density:F
                const v1, $basePaddingHex
                mul-float/2addr v0, v1
                invoke-static { v0 }, Ljava/lang/Math;->round(F)I
                move-result v0

                if-eqz p1, :unfocused

                const v1, 0x800013
                invoke-virtual { p0 }, Landroid/widget/TextView;->getGravity()I
                move-result v2
                if-eq v2, v1, :focused_align
                invoke-virtual { p0, v1 }, Landroid/widget/TextView;->setGravity(I)V
                :focused_align
                const/4 v1, 0x5
                invoke-virtual { p0 }, Landroid/view/View;->getTextAlignment()I
                move-result v2
                if-eq v2, v1, :focused_pad
                invoke-virtual { p0, v1 }, Landroid/view/View;->setTextAlignment(I)V
                :focused_pad
                move v1, v0
                move v2, v0
                goto :apply_padding

                :unfocused
                const/16 v1, 0x11
                invoke-virtual { p0 }, Landroid/widget/TextView;->getGravity()I
                move-result v2
                if-eq v2, v1, :unfocused_align
                invoke-virtual { p0, v1 }, Landroid/widget/TextView;->setGravity(I)V
                :unfocused_align
                const/4 v1, 0x4
                invoke-virtual { p0 }, Landroid/view/View;->getTextAlignment()I
                move-result v2
                if-eq v2, v1, :unfocused_scroll
                invoke-virtual { p0, v1 }, Landroid/view/View;->setTextAlignment(I)V
                :unfocused_scroll
                invoke-virtual { p0 }, Landroid/view/View;->getScrollX()I
                move-result v1
                if-eqz v1, :unfocused_pad
                const/4 v1, 0x0
                invoke-virtual { p0, v1 }, Landroid/view/View;->setScrollX(I)V

                :unfocused_pad
                move v1, v0
                move v2, v0

                invoke-virtual { p0 }, Landroid/view/View;->getWidth()I
                move-result v3
                if-lez v3, :apply_padding

                invoke-virtual { p0 }, Landroid/view/View;->getParent()Landroid/view/ViewParent;
                move-result-object v4
                instance-of v5, v4, Landroid/view/View;
                if-eqz v5, :apply_padding
                check-cast v4, Landroid/view/View;
                invoke-virtual { v4 }, Landroid/view/View;->getWidth()I
                move-result v4
                if-lez v4, :apply_padding

                invoke-virtual { p0 }, Landroid/view/View;->getLeft()I
                move-result v5
                invoke-virtual { p0 }, Landroid/view/View;->getRight()I
                move-result v6
                sub-int v6, v4, v6
                if-gez v6, :right_gap_ok
                const/4 v6, 0x0
                :right_gap_ok

                div-int/lit8 v7, v3, 0x2
                add-int v8, v0, v0
                sub-int/2addr v7, v8
                if-gez v7, :max_extra_ok
                const/4 v7, 0x0
                :max_extra_ok

                sub-int v8, v6, v5
                if-lez v8, :check_left_heavier
                invoke-static { v8, v7 }, Ljava/lang/Math;->min(II)I
                move-result v8
                add-int/2addr v1, v8
                goto :apply_padding

                :check_left_heavier
                if-gez v8, :apply_padding
                neg-int v8, v8
                invoke-static { v8, v7 }, Ljava/lang/Math;->min(II)I
                move-result v8
                add-int/2addr v2, v8

                :apply_padding
                invoke-virtual { p0 }, Landroid/view/View;->getPaddingLeft()I
                move-result v3
                invoke-virtual { p0 }, Landroid/view/View;->getPaddingRight()I
                move-result v4
                if-ne v3, v1, :do_set_padding
                if-eq v4, v2, :done
                :do_set_padding
                invoke-virtual { p0 }, Landroid/view/View;->getPaddingTop()I
                move-result v5
                invoke-virtual { p0 }, Landroid/view/View;->getPaddingBottom()I
                move-result v6
                invoke-virtual { p0, v1, v5, v2, v6 }, Landroid/view/View;->setPadding(IIII)V

                :done
                nop
            """.trimIndent(),
        )
        urlBarClass.methods.add(applyUrlBarStyleHelper)

        val applyStyleSmali = "$URL_BAR->$APPLY_URL_BAR_STYLE_METHOD(Landroid/widget/TextView;Z)V"

        val syncUrlBarStyleHelper = MutableMethod(
            ImmutableMethod(
                URL_BAR,
                SYNC_URL_BAR_STYLE_METHOD,
                listOf(ImmutableMethodParameter("Landroid/widget/TextView;", null, null)),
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
        syncUrlBarStyleHelper.addInstructionsWithLabels(
            0,
            """
                if-eqz p0, :done
                invoke-virtual { p0 }, Landroid/view/View;->isFocused()Z
                move-result v0
                invoke-static { p0, v0 }, $applyStyleSmali
                :done
                nop
            """.trimIndent(),
        )
        urlBarClass.methods.add(syncUrlBarStyleHelper)

        val syncStyleSmali = "$URL_BAR->$SYNC_URL_BAR_STYLE_METHOD(Landroid/widget/TextView;)V"

        // 4a. UrlBarApi26.onFinishInflate: apply initial centered style after super.onFinishInflate().
        val urlBarInflate = urlBarClass.methods.firstOrNull {
            it.name == "onFinishInflate" && it.parameterTypes.isEmpty() && it.returnType == "V"
        }
        if (urlBarInflate != null) {
            val insns = urlBarInflate.implementation?.instructions
                ?: throw PatchException("$URL_BAR.onFinishInflate has no implementation.")
            val superIdx = insns.indexOfFirst { insn ->
                (insn.opcode == Opcode.INVOKE_SUPER || insn.opcode == Opcode.INVOKE_SUPER_RANGE) &&
                    ((insn as ReferenceInstruction).reference as MethodReference).name == "onFinishInflate"
            }
            if (superIdx >= 0) {
                val thisReg = insns[superIdx].invokeArgRegister(0)
                urlBarInflate.addInstructions(superIdx + 1, invokeStatic1(thisReg, syncStyleSmali))
            } else {
                val thisReg = urlBarInflate.thisParamRegister()
                urlBarInflate.addInstructions(0, invokeStatic1(thisReg, syncStyleSmali))
            }
        }

        // 4b. UrlBarApi26.onFocusChanged: hook at index 0 (before p0 is clobbered later in the method).
        val urlBarFocus = urlBarClass.methods.firstOrNull {
            it.name == "onFocusChanged" &&
                it.parameterTypes == listOf("Z", "I", "Landroid/graphics/Rect;") &&
                it.returnType == "V"
        }
        if (urlBarFocus != null) {
            val thisReg = urlBarFocus.thisParamRegister()
            val focusCall = invokeStatic2(thisReg, thisReg + 1, applyStyleSmali)
                ?: throw PatchException("Non-contiguous parameter registers in $URL_BAR.onFocusChanged.")
            urlBarFocus.addInstructions(0, focusCall)
        }

        // 4c. UrlBarApi26.onLayout: equalize left/right visual padding against parent pill width.
        val urlBarOnLayout = urlBarClass.methods.firstOrNull {
            it.name == "onLayout" &&
                it.parameterTypes == listOf("Z", "I", "I", "I", "I") &&
                it.returnType == "V"
        }
        if (urlBarOnLayout != null) {
            val thisReg = urlBarOnLayout.thisParamRegister()
            urlBarOnLayout.addInstructions(0, invokeStatic1(thisReg, syncStyleSmali))
        } else {
            val synthesizedOnLayout = MutableMethod(
                ImmutableMethod(
                    URL_BAR,
                    "onLayout",
                    listOf(
                        ImmutableMethodParameter("Z", null, null),
                        ImmutableMethodParameter("I", null, null),
                        ImmutableMethodParameter("I", null, null),
                        ImmutableMethodParameter("I", null, null),
                        ImmutableMethodParameter("I", null, null),
                    ),
                    "V",
                    AccessFlags.PROTECTED.value,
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
            synthesizedOnLayout.addInstructions(
                0,
                """
                    invoke-super/range { p0 .. p5 }, $urlBarSuper->onLayout(ZIIII)V
                    invoke-static { p0 }, $syncStyleSmali
                """.trimIndent(),
            )
            urlBarClass.methods.add(synthesizedOnLayout)
        }

        // 4d. UrlBarApi26.onDraw: fast guarded sync in case Chromium resets textAlignment/scrollX.
        val urlBarOnDraw = urlBarClass.methods.firstOrNull {
            it.name == "onDraw" &&
                it.parameterTypes == listOf("Landroid/graphics/Canvas;") &&
                it.returnType == "V"
        }
        if (urlBarOnDraw != null) {
            val thisReg = urlBarOnDraw.thisParamRegister()
            urlBarOnDraw.addInstructions(0, invokeStatic1(thisReg, syncStyleSmali))
        } else {
            val synthesizedOnDraw = MutableMethod(
                ImmutableMethod(
                    URL_BAR,
                    "onDraw",
                    listOf(ImmutableMethodParameter("Landroid/graphics/Canvas;", null, null)),
                    "V",
                    AccessFlags.PROTECTED.value,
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
            synthesizedOnDraw.addInstructions(
                0,
                """
                    invoke-static { p0 }, $syncStyleSmali
                    invoke-super { p0, p1 }, $urlBarSuper->onDraw(Landroid/graphics/Canvas;)V
                """.trimIndent(),
            )
            urlBarClass.methods.add(synthesizedOnDraw)
        }

        // =====================================================================
        // MODULE 5: Page title as label (real URL on tap) + live title refresh
        // =====================================================================
        val locationBarModelClass = mutableClassDefBy(LOCATION_BAR_MODEL)

        val getUrlBarDataMethod = locationBarModelClass.methods.firstOrNull { method ->
            method.parameterTypes.isEmpty() &&
                method.returnType.startsWith("L") &&
                method.implementation?.instructions?.any { insn ->
                    (insn.opcode == Opcode.CONST_STRING || insn.opcode == Opcode.CONST_STRING_JUMBO) &&
                        ((insn as ReferenceInstruction).reference as? StringReference)?.string == GET_URL_BAR_DATA_ANCHOR
                } == true
        } ?: throw PatchException("Method anchored by \"$GET_URL_BAR_DATA_ANCHOR\" not found in $LOCATION_BAR_MODEL.")

        val urlBarDataType = getUrlBarDataMethod.returnType
        val urlBarDataClass = classDefBy(urlBarDataType)

        val emptyDataField = urlBarDataClass.staticFields.firstOrNull {
            it.type == urlBarDataType
        } ?: throw PatchException("UrlBarData.EMPTY static field not found in $urlBarDataType.")

        val urlField = urlBarDataClass.instanceFields.singleOrNull {
            it.type == GURL_TYPE
        } ?: throw PatchException("GURL field not found in $urlBarDataType.")

        val displayTextField = urlBarDataClass.instanceFields.singleOrNull {
            it.type == "Ljava/lang/CharSequence;"
        } ?: throw PatchException("displayText CharSequence field not found in $urlBarDataType.")

        val editingTextField = urlBarDataClass.instanceFields.singleOrNull {
            it.type == "Ljava/lang/String;"
        } ?: throw PatchException("editingText String field not found in $urlBarDataType.")

        val createDataMethod = urlBarDataClass.methods.firstOrNull { method ->
            (method.accessFlags and AccessFlags.STATIC.value) != 0 &&
                method.parameterTypes == listOf(
                    GURL_TYPE,
                    "Ljava/lang/CharSequence;",
                    "I",
                    "I",
                    "Ljava/lang/String;",
                ) &&
                method.returnType == urlBarDataType
        } ?: throw PatchException("UrlBarData.create(...) factory method not found in $urlBarDataType.")

        val tabField = locationBarModelClass.instanceFields.singleOrNull {
            it.type == TAB_INTERFACE
        } ?: throw PatchException("Tab field not found in $LOCATION_BAR_MODEL.")

        // 5a. Add helper that swaps displayText to Tab.getTitle() while preserving editingText.
        val applyPageTitleHelper = MutableMethod(
            ImmutableMethod(
                LOCATION_BAR_MODEL,
                APPLY_PAGE_TITLE_METHOD,
                listOf(
                    ImmutableMethodParameter(LOCATION_BAR_MODEL, null, null),
                    ImmutableMethodParameter(urlBarDataType, null, null),
                ),
                urlBarDataType,
                AccessFlags.PRIVATE.value or AccessFlags.STATIC.value,
                null,
                null,
                ImmutableMethodImplementation(
                    8,
                    listOf(ImmutableInstruction11x(Opcode.RETURN_OBJECT, 0)),
                    null,
                    null,
                ),
            ),
        )
        applyPageTitleHelper.addInstructionsWithLabels(
            0,
            """
                if-eqz p0, :return_orig
                if-eqz p1, :return_orig

                sget-object v0, ${emptyDataField.toSmali()}
                if-eq p1, v0, :return_orig

                iget-object v0, p0, ${tabField.toSmali()}
                if-eqz v0, :return_orig

                invoke-interface { v0 }, $TAB_INTERFACE->isNativePage()Z
                move-result v1
                if-nez v1, :return_orig

                invoke-interface { v0 }, $TAB_INTERFACE->getTitle()Ljava/lang/String;
                move-result-object v1
                if-eqz v1, :return_orig
                invoke-virtual { v1 }, Ljava/lang/String;->trim()Ljava/lang/String;
                move-result-object v1
                invoke-virtual { v1 }, Ljava/lang/String;->length()I
                move-result v2
                if-lez v2, :return_orig

                const-string v3, "about:blank"
                invoke-virtual { v1, v3 }, Ljava/lang/String;->equalsIgnoreCase(Ljava/lang/String;)Z
                move-result v3
                if-nez v3, :return_orig

                const-string v3, "http://"
                invoke-virtual { v1, v3 }, Ljava/lang/String;->startsWith(Ljava/lang/String;)Z
                move-result v3
                if-nez v3, :return_orig

                const-string v3, "https://"
                invoke-virtual { v1, v3 }, Ljava/lang/String;->startsWith(Ljava/lang/String;)Z
                move-result v3
                if-nez v3, :return_orig

                const-string v3, "chrome://"
                invoke-virtual { v1, v3 }, Ljava/lang/String;->startsWith(Ljava/lang/String;)Z
                move-result v3
                if-nez v3, :return_orig

                const-string v3, "bare://"
                invoke-virtual { v1, v3 }, Ljava/lang/String;->startsWith(Ljava/lang/String;)Z
                move-result v3
                if-nez v3, :return_orig

                iget-object v3, p1, ${urlField.toSmali()}
                iget-object v4, p1, ${editingTextField.toSmali()}
                if-nez v4, :has_edit_text
                iget-object v5, p1, ${displayTextField.toSmali()}
                if-eqz v5, :has_edit_text
                invoke-interface { v5 }, Ljava/lang/CharSequence;->toString()Ljava/lang/String;
                move-result-object v4
                :has_edit_text

                const/4 v5, 0x0
                invoke-static { v3, v1, v5, v2, v4 }, ${createDataMethod.toSmali()}
                move-result-object v0
                return-object v0

                :return_orig
                move-object v0, p1
            """.trimIndent(),
        )

        // 5b. Move original getUrlBarData() to a private helper and wrap it cleanly
        //     (avoids touching try/catch blocks or p0 clobber inside getUrlBarData).
        val origGetUrlBarDataImpl = getUrlBarDataMethod.implementation
            ?: throw PatchException("$LOCATION_BAR_MODEL.${getUrlBarDataMethod.name} has no implementation.")

        val origCopyMethod = MutableMethod(
            ImmutableMethod(
                LOCATION_BAR_MODEL,
                ORIG_GET_URL_BAR_DATA_METHOD,
                emptyList(),
                urlBarDataType,
                AccessFlags.PRIVATE.value or AccessFlags.FINAL.value,
                null,
                null,
                origGetUrlBarDataImpl,
            ),
        )

        val wrapperGetUrlBarData = MutableMethod(
            ImmutableMethod(
                LOCATION_BAR_MODEL,
                getUrlBarDataMethod.name,
                emptyList(),
                urlBarDataType,
                getUrlBarDataMethod.accessFlags,
                getUrlBarDataMethod.annotations,
                getUrlBarDataMethod.hiddenApiRestrictions,
                ImmutableMethodImplementation(
                    2,
                    listOf(ImmutableInstruction11x(Opcode.RETURN_OBJECT, 0)),
                    null,
                    null,
                ),
            ),
        )
        wrapperGetUrlBarData.addInstructions(
            0,
            """
                invoke-direct { p0 }, $LOCATION_BAR_MODEL->$ORIG_GET_URL_BAR_DATA_METHOD()$urlBarDataType
                move-result-object v0
                invoke-static { p0, v0 }, $LOCATION_BAR_MODEL->$APPLY_PAGE_TITLE_METHOD($LOCATION_BAR_MODEL$urlBarDataType)$urlBarDataType
                move-result-object v0
            """.trimIndent(),
        )

        locationBarModelClass.methods.remove(getUrlBarDataMethod)
        locationBarModelClass.methods.add(origCopyMethod)
        locationBarModelClass.methods.add(applyPageTitleHelper)
        locationBarModelClass.methods.add(wrapperGetUrlBarData)

        // 5c. Live refresh: dynamically resolve notifyUrlChanged(Z)V and notifyTitleChanged()V,
        //     and trigger notifyUrlChanged(false) whenever a page title updates.
        var notifyUrlChangedMethod: MutableMethod? = null
        var observerListField: FieldReference? = null
        var observerInterfaceType: String? = null

        for (method in locationBarModelClass.methods) {
            if (method.parameterTypes != listOf("Z") || method.returnType != "V") continue
            val insns = method.implementation?.instructions ?: continue
            val obsCall = insns.firstNotNullOfOrNull { insn ->
                if (insn.opcode == Opcode.INVOKE_INTERFACE) {
                    val ref = (insn as ReferenceInstruction).reference as MethodReference
                    if (ref.parameterTypes == listOf("Z") && ref.returnType == "V") ref else null
                } else {
                    null
                }
            } ?: continue
            val listField = insns.firstNotNullOfOrNull { insn ->
                if (insn.opcode == Opcode.IGET_OBJECT) {
                    val ref = (insn as ReferenceInstruction).reference as FieldReference
                    if (ref.definingClass == LOCATION_BAR_MODEL) ref else null
                } else {
                    null
                }
            } ?: continue

            notifyUrlChangedMethod = method
            observerListField = listField
            observerInterfaceType = obsCall.definingClass
            break
        }

        if (notifyUrlChangedMethod != null && observerListField != null && observerInterfaceType != null) {
            val notifyTitleMethods = locationBarModelClass.methods.filter { method ->
                if (method.parameterTypes.isNotEmpty() || method.returnType != "V") return@filter false
                val insns = method.implementation?.instructions ?: return@filter false

                val modelFieldReads = insns.asSequence()
                    .filter {
                        it.opcode == Opcode.IGET ||
                            it.opcode == Opcode.IGET_OBJECT ||
                            it.opcode == Opcode.IGET_BOOLEAN
                    }
                    .map { (it as ReferenceInstruction).reference as FieldReference }
                    .filter { it.definingClass == LOCATION_BAR_MODEL }
                    .distinct()
                    .toList()

                val invokesObserverVoid = insns.any { insn ->
                    insn.opcode == Opcode.INVOKE_INTERFACE &&
                        ((insn as ReferenceInstruction).reference as MethodReference).let { ref ->
                            ref.definingClass == observerInterfaceType &&
                                ref.parameterTypes.isEmpty() &&
                                ref.returnType == "V"
                        }
                }

                modelFieldReads.size == 1 &&
                    modelFieldReads.first() == observerListField &&
                    invokesObserverVoid
            }

            if (notifyTitleMethods.isNotEmpty()) {
                val notifyHelper = MutableMethod(
                    ImmutableMethod(
                        LOCATION_BAR_MODEL,
                        NOTIFY_URL_ON_TITLE_METHOD,
                        listOf(ImmutableMethodParameter(LOCATION_BAR_MODEL, null, null)),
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
                notifyHelper.addInstructions(
                    0,
                    """
                        const/4 v0, 0x0
                        invoke-virtual { p0, v0 }, ${notifyUrlChangedMethod.toSmali()}
                    """.trimIndent(),
                )
                locationBarModelClass.methods.add(notifyHelper)

                val notifySmali =
                    "$LOCATION_BAR_MODEL->$NOTIFY_URL_ON_TITLE_METHOD($LOCATION_BAR_MODEL)V"
                for (titleMethod in notifyTitleMethods) {
                    val thisReg = titleMethod.thisParamRegister()
                    titleMethod.addInstructions(0, invokeStatic1(thisReg, notifySmali))
                }
            }
        }
    }
}
