package app.morphe.patches.bare.contextmenu

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.addInstructionsWithLabels
import app.morphe.patcher.fingerprint
import app.morphe.patcher.patch.Compatibility
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.patch.mutableClassDefBy
import app.morphe.patcher.util.proxy.mutableTypes.MutableField
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference
import com.android.tools.smali.dexlib2.immutable.ImmutableField
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodImplementation
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodParameter
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction10x
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction11x

// -----------------------------------------------------------------------------
// Tunable behavior, sizing & frosted pill theme constants
// -----------------------------------------------------------------------------
private const val PILL_LABEL = "Open Menu"
private const val PILL_TIMEOUT_MS = 5000L
private const val PILL_TIMEOUT_GUARD_MS = 4900L // Looper delivery jitter tolerance.
private const val PILL_ANIM_IN_MS = 160L
private const val PILL_ANIM_OUT_MS = 180L
private const val PILL_DETACH_DELAY_MS = 190L

private const val PILL_GAP_ABOVE_BAR_DP = 8f    // Clearance above control_container top edge.
private const val PILL_BOTTOM_INSET_GAP_DP = 16f // Clearance above bottom gesture/nav inset when bar hidden.
private const val PILL_PAD_HORIZONTAL_DP = 18f
private const val PILL_PAD_VERTICAL_DP = 10f
private const val PILL_TEXT_SIZE_SP = 14f
private const val PILL_ELEVATION_DP = 6f
private const val PILL_STROKE_WIDTH_DP = 1f
private const val PILL_CORNER_RADIUS_PX = 1000f
private const val PILL_SLIDE_IN_DP = 12f
private const val PILL_SLIDE_OUT_DP = 8f

private const val PILL_ALPHA_MASK = 0xCC000000.toInt() // 80% opaque (matches AddressBarRedesignPatch).
private const val DARK_FALLBACK_FILL = 0xCC202124.toInt()
private const val LIGHT_FALLBACK_FILL = 0xCCF2F4F7.toInt()
private const val DARK_STROKE_COLOR = 0x2EFFFFFF
private const val LIGHT_STROKE_COLOR = 0x1F000000
private const val DARK_TEXT_COLOR = 0xFFF1F3F4.toInt()
private const val LIGHT_TEXT_COLOR = 0xFF1F1F1F.toInt()

// -----------------------------------------------------------------------------
// Unobfuscated Chromium / Android descriptors
// -----------------------------------------------------------------------------
private const val CONTEXT_MENU_HELPER =
    "Lorg/chromium/chrome/browser/contextmenu/ContextMenuHelper;"
private const val CONTEXT_MENU_PARAMS =
    "Lorg/chromium/components/embedder_support/contextmenu/ContextMenuParams;"
private const val RENDER_FRAME_HOST =
    "Lorg/chromium/content_public/browser/RenderFrameHost;"
private const val WEB_CONTENTS =
    "Lorg/chromium/content_public/browser/WebContents;"
private const val ANDROID_VIEW =
    "Landroid/view/View;"
private const val VIEW_ON_CLICK_LISTENER =
    "Landroid/view/View\$OnClickListener;"
private const val FRAME_LAYOUT_PARAMS =
    "Landroid/widget/FrameLayout\$LayoutParams;"
private const val MARGIN_LAYOUT_PARAMS =
    "Landroid/view/ViewGroup\$MarginLayoutParams;"
private const val VIEWGROUP_LAYOUT_PARAMS =
    "Landroid/view/ViewGroup\$LayoutParams;"

// -----------------------------------------------------------------------------
// Synthesized field & method names on ContextMenuHelper
// -----------------------------------------------------------------------------
private const val FIELD_PILL_VIEW = "morphePillView"
private const val FIELD_PENDING_HELPER = "morphePendingHelper"
private const val FIELD_PENDING_PARAMS = "morphePendingParams"
private const val FIELD_PENDING_RFH = "morphePendingRfh"
private const val FIELD_PENDING_VIEW = "morphePendingView"
private const val FIELD_PENDING_TOP_MARGIN = "morphePendingTopMargin"
private const val FIELD_PILL_STAGE = "morphePillStage"
private const val FIELD_PILL_TIMEOUT_AT = "morphePillTimeoutAt"

private const val ORIG_DISPLAY_MENU_METHOD = "morpheOrigDisplayContextMenu"
private const val CLEAR_PILL_METHOD = "morpheClearMenuPill"
private const val DISMISS_IF_OWNER_METHOD = "morpheDismissMenuPillIfOwner"
private const val COMPUTE_MARGIN_METHOD = "morpheComputeMenuPillMargin"
private const val CREATE_PILL_METHOD = "morpheCreateMenuPillView"
private const val SHOW_PILL_METHOD = "morpheShowMenuPill"

// Optional live-theme surface color probe (same anchor as BottomBlockUiFixPatch).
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

// -----------------------------------------------------------------------------
// Small bytecode helpers
// -----------------------------------------------------------------------------
private fun Int.toSmaliHex(): String =
    if (this < 0) "-0x" + (-this.toLong()).toString(16) else "0x" + this.toString(16)

private fun Float.toSmaliHex(): String =
    java.lang.Float.floatToRawIntBits(this).toSmaliHex()

private fun Long.toSmaliHex(): String =
    if (this < 0L) "-0x" + (-this).toString(16) else "0x" + this.toString(16)

private fun FieldReference.toSmali() = "$definingClass->$name:$type"

private fun MethodReference.toSmali() =
    "$definingClass->$name(${parameterTypes.joinToString("")})$returnType"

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
val nonBlockingContextMenuPatch = bytecodePatch(
    name = "Non-blocking long-press menu pill",
    description = "Replaces the blocking long-press context menu dialog with a 5-second frosted 'Open Menu' pill above the address bar so website hold gestures (e.g. YouTube Shorts 2x speed) stay uninterrupted.",
) {
    compatibleWith(
        Compatibility(
            name = "Bare Browser",
            packageName = "org.barebrowser",
        ),
    )

    execute {
        val helperClass = mutableClassDefBy(CONTEXT_MENU_HELPER)
        val expectedParams = listOf(
            CONTEXT_MENU_PARAMS,
            RENDER_FRAME_HOST,
            ANDROID_VIEW,
            "F",
        )

        // =====================================================================
        // 1. Dynamically resolve ContextMenuHelper targets & optional helpers
        // =====================================================================
        val showContextMenuMethod = helperClass.methods.firstOrNull { method ->
            method.name == "showContextMenu" &&
                method.parameterTypes == expectedParams &&
                method.returnType == "V"
        } ?: throw PatchException("showContextMenu(...) not found in $CONTEXT_MENU_HELPER.")

        val showInsns = showContextMenuMethod.implementation?.instructions
            ?: throw PatchException("$CONTEXT_MENU_HELPER.showContextMenu has no implementation.")

        val displayMenuRef = showInsns.asSequence()
            .filter {
                it.opcode == Opcode.INVOKE_VIRTUAL ||
                    it.opcode == Opcode.INVOKE_VIRTUAL_RANGE ||
                    it.opcode == Opcode.INVOKE_DIRECT ||
                    it.opcode == Opcode.INVOKE_DIRECT_RANGE
            }
            .map { (it as ReferenceInstruction).reference as MethodReference }
            .firstOrNull { ref ->
                ref.definingClass == CONTEXT_MENU_HELPER &&
                    ref.name != "showContextMenu" &&
                    ref.parameterTypes == expectedParams &&
                    ref.returnType == "V"
            } ?: throw PatchException("Inner displayContextMenu method not found in showContextMenu.")

        val displayMenuMethod = helperClass.methods.firstOrNull { method ->
            method.name == displayMenuRef.name &&
                method.parameterTypes == displayMenuRef.parameterTypes &&
                method.returnType == displayMenuRef.returnType
        } ?: throw PatchException("Resolved method ${displayMenuRef.toSmali()} missing from $CONTEXT_MENU_HELPER.")

        val cleanupMethod = helperClass.methods.firstOrNull { method ->
            (method.accessFlags and AccessFlags.STATIC.value) != 0 &&
                method.parameterTypes == listOf(CONTEXT_MENU_PARAMS) &&
                method.returnType == "V"
        }

        val webContentsField = helperClass.instanceFields.firstOrNull { it.type == WEB_CONTENTS }

        val destroyMethod = helperClass.methods.firstOrNull {
            it.name == "destroy" && it.parameterTypes.isEmpty() && it.returnType == "V"
        }
        val nativePtrField = destroyMethod?.implementation?.instructions?.firstNotNullOfOrNull { insn ->
            if (insn.opcode == Opcode.IPUT_WIDE) {
                val ref = (insn as ReferenceInstruction).reference as FieldReference
                if (ref.definingClass == CONTEXT_MENU_HELPER && ref.type == "J") ref else null
            } else {
                null
            }
        } ?: helperClass.instanceFields.singleOrNull { it.type == "J" }

        // Only call cross-package surface probe if it is public static; otherwise fall back to uiMode.
        val surfaceProbeMethod = runCatching { surfaceColorProbeFingerprint.method }.getOrNull()
            ?.takeIf {
                (it.accessFlags and AccessFlags.PUBLIC.value) != 0 &&
                    (it.accessFlags and AccessFlags.STATIC.value) != 0
            }

        // Guard against interface/method collisions on ContextMenuHelper.
        if (helperClass.methods.any { it.name == "onClick" && it.parameterTypes == listOf(ANDROID_VIEW) }) {
            throw PatchException("$CONTEXT_MENU_HELPER already defines onClick(View).")
        }
        if (helperClass.methods.any { it.name == "run" && it.parameterTypes.isEmpty() }) {
            throw PatchException("$CONTEXT_MENU_HELPER already defines run().")
        }
        if (!helperClass.interfaces.contains(VIEW_ON_CLICK_LISTENER)) {
            helperClass.interfaces.add(VIEW_ON_CLICK_LISTENER)
        }
        if (!helperClass.interfaces.contains("Ljava/lang/Runnable;")) {
            helperClass.interfaces.add("Ljava/lang/Runnable;")
        }

        // =====================================================================
        // 2. Add static pill state fields to ContextMenuHelper
        // =====================================================================
        val staticFieldSpecs = listOf(
            FIELD_PILL_VIEW to ANDROID_VIEW,
            FIELD_PENDING_HELPER to CONTEXT_MENU_HELPER,
            FIELD_PENDING_PARAMS to CONTEXT_MENU_PARAMS,
            FIELD_PENDING_RFH to RENDER_FRAME_HOST,
            FIELD_PENDING_VIEW to ANDROID_VIEW,
            FIELD_PENDING_TOP_MARGIN to "F",
            FIELD_PILL_STAGE to "I", // 0 = idle, 1 = visible/clickable, 2 = fading out
            FIELD_PILL_TIMEOUT_AT to "J",
        )
        for ((fieldName, fieldType) in staticFieldSpecs) {
            helperClass.staticFields.add(
                MutableField(
                    ImmutableField(
                        CONTEXT_MENU_HELPER,
                        fieldName,
                        fieldType,
                        AccessFlags.PRIVATE.value or AccessFlags.STATIC.value,
                        null,
                        null,
                        null,
                    ),
                ),
            )
        }

        val pillViewField = "$CONTEXT_MENU_HELPER->$FIELD_PILL_VIEW:$ANDROID_VIEW"
        val pendingHelperField = "$CONTEXT_MENU_HELPER->$FIELD_PENDING_HELPER:$CONTEXT_MENU_HELPER"
        val pendingParamsField = "$CONTEXT_MENU_HELPER->$FIELD_PENDING_PARAMS:$CONTEXT_MENU_PARAMS"
        val pendingRfhField = "$CONTEXT_MENU_HELPER->$FIELD_PENDING_RFH:$RENDER_FRAME_HOST"
        val pendingViewField = "$CONTEXT_MENU_HELPER->$FIELD_PENDING_VIEW:$ANDROID_VIEW"
        val pendingTopMarginField = "$CONTEXT_MENU_HELPER->$FIELD_PENDING_TOP_MARGIN:F"
        val pillStageField = "$CONTEXT_MENU_HELPER->$FIELD_PILL_STAGE:I"
        val pillTimeoutAtField = "$CONTEXT_MENU_HELPER->$FIELD_PILL_TIMEOUT_AT:J"

        val origDisplaySmali =
            "$CONTEXT_MENU_HELPER->$ORIG_DISPLAY_MENU_METHOD($CONTEXT_MENU_PARAMS$RENDER_FRAME_HOST${ANDROID_VIEW}F)V"
        val clearPillSmali = "$CONTEXT_MENU_HELPER->$CLEAR_PILL_METHOD(Z)V"
        val dismissIfOwnerSmali = "$CONTEXT_MENU_HELPER->$DISMISS_IF_OWNER_METHOD($CONTEXT_MENU_HELPER)V"
        val computeMarginSmali =
            "$CONTEXT_MENU_HELPER->$COMPUTE_MARGIN_METHOD(${ANDROID_VIEW}Landroid/widget/FrameLayout;F)I"
        val createPillSmali =
            "$CONTEXT_MENU_HELPER->$CREATE_PILL_METHOD(Landroid/content/Context;${ANDROID_VIEW}F)Landroid/widget/TextView;"
        val showPillSmali =
            "$CONTEXT_MENU_HELPER->$SHOW_PILL_METHOD($CONTEXT_MENU_HELPER$CONTEXT_MENU_PARAMS$RENDER_FRAME_HOST${ANDROID_VIEW}F)V"

        // =====================================================================
        // 3. Lifecycle teardown helpers & dismissContextMenu() hook
        // =====================================================================
        val cleanupPendingBlock = if (cleanupMethod != null) {
            """
                if-eqz p0, :after_cleanup
                sget-object v0, $pendingParamsField
                if-eqz v0, :after_cleanup
                invoke-static { v0 }, ${cleanupMethod.toSmali()}
                :after_cleanup
            """.trimIndent()
        } else {
            ""
        }

        val clearPillHelper = MutableMethod(
            ImmutableMethod(
                CONTEXT_MENU_HELPER,
                CLEAR_PILL_METHOD,
                listOf(ImmutableMethodParameter("Z", null, null)),
                "V",
                AccessFlags.PRIVATE.value or AccessFlags.STATIC.value,
                null,
                null,
                ImmutableMethodImplementation(
                    4, // v0..v2 locals, p0=v3
                    listOf(ImmutableInstruction10x(Opcode.RETURN_VOID)),
                    null,
                    null,
                ),
            ),
        )
        clearPillHelper.addInstructionsWithLabels(
            0,
            """
                sget-object v0, $pillViewField
                if-eqz v0, :after_view
                sget-object v1, $pendingHelperField
                if-eqz v1, :skip_remove_cb
                invoke-virtual { v0, v1 }, Landroid/view/View;->removeCallbacks(Ljava/lang/Runnable;)Z
                :skip_remove_cb
                const/4 v1, 0x0
                invoke-virtual { v0, v1 }, Landroid/view/View;->setOnClickListener($VIEW_ON_CLICK_LISTENER)V
                invoke-virtual { v0 }, Landroid/view/View;->animate()Landroid/view/ViewPropertyAnimator;
                move-result-object v1
                invoke-virtual { v1 }, Landroid/view/ViewPropertyAnimator;->cancel()V
                invoke-virtual { v0 }, Landroid/view/View;->getParent()Landroid/view/ViewParent;
                move-result-object v1
                instance-of v2, v1, Landroid/view/ViewGroup;
                if-eqz v2, :skip_detach
                check-cast v1, Landroid/view/ViewGroup;
                invoke-virtual { v1, v0 }, Landroid/view/ViewGroup;->removeView(Landroid/view/View;)V
                :skip_detach
                const/4 v0, 0x0
                sput-object v0, $pillViewField
                :after_view
                $cleanupPendingBlock
                const/4 v0, 0x0
                sput-object v0, $pendingHelperField
                sput-object v0, $pendingParamsField
                sput-object v0, $pendingRfhField
                sput-object v0, $pendingViewField
                sput v0, $pendingTopMarginField
                sput v0, $pillStageField
                const-wide/16 v1, 0x0
                sput-wide v1, $pillTimeoutAtField
            """.trimIndent(),
        )
        helperClass.methods.add(clearPillHelper)

        val dismissIfOwnerHelper = MutableMethod(
            ImmutableMethod(
                CONTEXT_MENU_HELPER,
                DISMISS_IF_OWNER_METHOD,
                listOf(ImmutableMethodParameter(CONTEXT_MENU_HELPER, null, null)),
                "V",
                AccessFlags.PRIVATE.value or AccessFlags.STATIC.value,
                null,
                null,
                ImmutableMethodImplementation(
                    2, // v0 local, p0=v1
                    listOf(ImmutableInstruction10x(Opcode.RETURN_VOID)),
                    null,
                    null,
                ),
            ),
        )
        dismissIfOwnerHelper.addInstructionsWithLabels(
            0,
            """
                sget-object v0, $pendingHelperField
                if-ne v0, p0, :done
                const/4 v0, 0x1
                invoke-static { v0 }, $clearPillSmali
                :done
                nop
            """.trimIndent(),
        )
        helperClass.methods.add(dismissIfOwnerHelper)

        // destroy() and setPopulatorFactory() both route through dismissContextMenu().
        helperClass.methods.firstOrNull {
            it.name == "dismissContextMenu" && it.parameterTypes.isEmpty() && it.returnType == "V"
        }?.let { dismissMethod ->
            val thisReg = dismissMethod.thisParamRegister()
            dismissMethod.addInstructions(0, invokeStatic1(thisReg, dismissIfOwnerSmali))
        }

        // =====================================================================
        // 4. Dynamic bottom margin calculation (above bar or above bottom inset)
        // =====================================================================
        val bottomInsetGapHex = PILL_BOTTOM_INSET_GAP_DP.toSmaliHex()
        val gapAboveBarHex = PILL_GAP_ABOVE_BAR_DP.toSmaliHex()

        val computeMarginHelper = MutableMethod(
            ImmutableMethod(
                CONTEXT_MENU_HELPER,
                COMPUTE_MARGIN_METHOD,
                listOf(
                    ImmutableMethodParameter(ANDROID_VIEW, null, null),
                    ImmutableMethodParameter("Landroid/widget/FrameLayout;", null, null),
                    ImmutableMethodParameter("F", null, null),
                ),
                "I",
                AccessFlags.PRIVATE.value or AccessFlags.STATIC.value,
                null,
                null,
                ImmutableMethodImplementation(
                    14, // v0..v10 locals, p0=v11, p1=v12, p2=v13
                    listOf(ImmutableInstruction11x(Opcode.RETURN, 0)),
                    null,
                    null,
                ),
            ),
        )
        computeMarginHelper.addInstructionsWithLabels(
            0,
            """
                const/4 v3, 0x2
                new-array v3, v3, [I
                invoke-virtual { p1, v3 }, Landroid/view/View;->getLocationInWindow([I)V
                const/4 v4, 0x1
                aget v4, v3, v4
                invoke-virtual { p1 }, Landroid/view/View;->getHeight()I
                move-result v5
                invoke-virtual { p1 }, Landroid/view/View;->getPaddingBottom()I
                move-result v6
                add-int v7, v4, v5
                sub-int/2addr v7, v6

                const/4 v0, 0x0
                invoke-virtual { p1 }, Landroid/view/View;->getRootWindowInsets()Landroid/view/WindowInsets;
                move-result-object v1
                if-eqz v1, :have_nav
                invoke-virtual { v1 }, Landroid/view/WindowInsets;->getSystemWindowInsetBottom()I
                move-result v0
                invoke-virtual { p0 }, Landroid/view/View;->getHeight()I
                move-result v2
                if-lez v2, :use_pad_sub
                sub-int/2addr v2, v7
                if-gez v2, :sub_inset
                const/4 v2, 0x0
                goto :sub_inset
                :use_pad_sub
                move v2, v6
                :sub_inset
                sub-int/2addr v0, v2
                if-gez v0, :have_nav
                const/4 v0, 0x0

                :have_nav
                const v2, $bottomInsetGapHex
                mul-float/2addr v2, p2
                invoke-static { v2 }, Ljava/lang/Math;->round(F)I
                move-result v2
                add-int v1, v0, v2

                if-lez v5, :return_base

                invoke-virtual { p1 }, Landroid/view/View;->getContext()Landroid/content/Context;
                move-result-object v2
                invoke-virtual { v2 }, Landroid/content/Context;->getPackageName()Ljava/lang/String;
                move-result-object v6
                invoke-virtual { p1 }, Landroid/view/View;->getResources()Landroid/content/res/Resources;
                move-result-object v8
                const-string v9, "control_container"
                const-string v10, "id"
                invoke-virtual { v8, v9, v10, v6 }, Landroid/content/res/Resources;->getIdentifier(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)I
                move-result v2
                if-eqz v2, :return_base

                invoke-virtual { p0, v2 }, Landroid/view/View;->findViewById(I)Landroid/view/View;
                move-result-object v2
                if-eqz v2, :return_base
                invoke-virtual { v2 }, Landroid/view/View;->getVisibility()I
                move-result v6
                if-nez v6, :return_base
                invoke-virtual { v2 }, Landroid/view/View;->getHeight()I
                move-result v6
                if-lez v6, :return_base
                invoke-virtual { v2 }, Landroid/view/View;->getAlpha()F
                move-result v6
                const v8, 0x3d4ccccd
                cmpl-float v6, v6, v8
                if-lez v6, :return_base

                invoke-virtual { v2, v3 }, Landroid/view/View;->getLocationInWindow([I)V
                const/4 v8, 0x1
                aget v8, v3, v8

                ushr-int/lit8 v9, v5, 0x1
                add-int/2addr v9, v4
                if-lt v8, v9, :return_base

                const v9, 0x41000000
                mul-float/2addr v9, p2
                invoke-static { v9 }, Ljava/lang/Math;->round(F)I
                move-result v9
                sub-int v10, v7, v9
                if-ge v8, v10, :return_base

                sub-int v9, v7, v8
                const v10, $gapAboveBarHex
                mul-float/2addr v10, p2
                invoke-static { v10 }, Ljava/lang/Math;->round(F)I
                move-result v10
                add-int/2addr v9, v10
                invoke-static { v1, v9 }, Ljava/lang/Math;->max(II)I
                move-result v1

                :return_base
                move v0, v1
            """.trimIndent(),
        )
        helperClass.methods.add(computeMarginHelper)

        // =====================================================================
        // 5. Frosted pill view builder (matches AddressBarRedesignPatch style)
        // =====================================================================
        val pillAlphaMaskHex = PILL_ALPHA_MASK.toSmaliHex()
        val darkFillFallbackHex = DARK_FALLBACK_FILL.toSmaliHex()
        val lightFillFallbackHex = LIGHT_FALLBACK_FILL.toSmaliHex()
        val darkStrokeHex = DARK_STROKE_COLOR.toSmaliHex()
        val lightStrokeHex = LIGHT_STROKE_COLOR.toSmaliHex()
        val darkTextHex = DARK_TEXT_COLOR.toSmaliHex()
        val lightTextHex = LIGHT_TEXT_COLOR.toSmaliHex()
        val strokeWidthHex = PILL_STROKE_WIDTH_DP.toSmaliHex()
        val cornerRadiusHex = PILL_CORNER_RADIUS_PX.toSmaliHex()
        val textSizeSpHex = PILL_TEXT_SIZE_SP.toSmaliHex()
        val padHorizontalHex = PILL_PAD_HORIZONTAL_DP.toSmaliHex()
        val padVerticalHex = PILL_PAD_VERTICAL_DP.toSmaliHex()
        val elevationHex = PILL_ELEVATION_DP.toSmaliHex()

        val liveSurfaceProbeBlock = if (surfaceProbeMethod != null) {
            """
                if-eqz p1, :fallback_theme
                invoke-static { p1 }, ${surfaceProbeMethod.toSmali()}
                move-result v0
                ushr-int/lit8 v1, v0, 0x18
                if-eqz v1, :fallback_theme

                ushr-int/lit8 v2, v0, 0x10
                and-int/lit16 v2, v2, 0xff
                ushr-int/lit8 v3, v0, 0x8
                and-int/lit16 v3, v3, 0xff
                and-int/lit16 v4, v0, 0xff
                add-int/2addr v2, v3
                add-int/2addr v2, v3
                add-int/2addr v2, v4
                ushr-int/lit8 v2, v2, 0x2

                const/16 v3, 0x80
                const/4 v1, 0x0
                if-ge v2, v3, :apply_alpha
                const/4 v1, 0x1
                :apply_alpha
                const v2, 0x00ffffff
                and-int/2addr v0, v2
                const v2, $pillAlphaMaskHex
                or-int/2addr v0, v2
                goto :have_theme
                :fallback_theme
            """.trimIndent()
        } else {
            ""
        }

        val createPillHelper = MutableMethod(
            ImmutableMethod(
                CONTEXT_MENU_HELPER,
                CREATE_PILL_METHOD,
                listOf(
                    ImmutableMethodParameter("Landroid/content/Context;", null, null),
                    ImmutableMethodParameter(ANDROID_VIEW, null, null),
                    ImmutableMethodParameter("F", null, null),
                ),
                "Landroid/widget/TextView;",
                AccessFlags.PRIVATE.value or AccessFlags.STATIC.value,
                null,
                null,
                ImmutableMethodImplementation(
                    13, // v0..v9 locals, p0=v10, p1=v11, p2=v12
                    listOf(ImmutableInstruction11x(Opcode.RETURN_OBJECT, 0)),
                    null,
                    null,
                ),
            ),
        )
        createPillHelper.addInstructionsWithLabels(
            0,
            """
                $liveSurfaceProbeBlock
                invoke-virtual { p0 }, Landroid/content/Context;->getResources()Landroid/content/res/Resources;
                move-result-object v0
                invoke-virtual { v0 }, Landroid/content/res/Resources;->getConfiguration()Landroid/content/res/Configuration;
                move-result-object v0
                iget v0, v0, Landroid/content/res/Configuration;->uiMode:I
                and-int/lit8 v0, v0, 0x30
                const/16 v1, 0x20
                if-ne v0, v1, :fallback_light
                const v0, $darkFillFallbackHex
                const/4 v1, 0x1
                goto :have_theme
                :fallback_light
                const v0, $lightFillFallbackHex
                const/4 v1, 0x0

                :have_theme
                if-eqz v1, :light_colors
                const v2, $darkStrokeHex
                const v3, $darkTextHex
                goto :build_views
                :light_colors
                const v2, $lightStrokeHex
                const v3, $lightTextHex

                :build_views
                new-instance v4, Landroid/graphics/drawable/GradientDrawable;
                invoke-direct { v4 }, Landroid/graphics/drawable/GradientDrawable;-><init>()V
                const/4 v5, 0x0
                invoke-virtual { v4, v5 }, Landroid/graphics/drawable/GradientDrawable;->setShape(I)V
                invoke-virtual { v4, v0 }, Landroid/graphics/drawable/GradientDrawable;->setColor(I)V

                const v5, $strokeWidthHex
                mul-float/2addr v5, p2
                invoke-static { v5 }, Ljava/lang/Math;->round(F)I
                move-result v5
                const/4 v6, 0x1
                invoke-static { v6, v5 }, Ljava/lang/Math;->max(II)I
                move-result v5
                invoke-virtual { v4, v5, v2 }, Landroid/graphics/drawable/GradientDrawable;->setStroke(II)V
                const v5, $cornerRadiusHex
                invoke-virtual { v4, v5 }, Landroid/graphics/drawable/GradientDrawable;->setCornerRadius(F)V

                new-instance v0, Landroid/widget/TextView;
                invoke-direct { v0, p0 }, Landroid/widget/TextView;-><init>(Landroid/content/Context;)V
                const-string v5, "$PILL_LABEL"
                invoke-virtual { v0, v5 }, Landroid/widget/TextView;->setText(Ljava/lang/CharSequence;)V
                invoke-virtual { v0, v3 }, Landroid/widget/TextView;->setTextColor(I)V
                const/4 v5, 0x2
                const v6, $textSizeSpHex
                invoke-virtual { v0, v5, v6 }, Landroid/widget/TextView;->setTextSize(IF)V
                const-string v5, "sans-serif-medium"
                const/4 v6, 0x0
                invoke-static { v5, v6 }, Landroid/graphics/Typeface;->create(Ljava/lang/String;I)Landroid/graphics/Typeface;
                move-result-object v5
                invoke-virtual { v0, v5 }, Landroid/widget/TextView;->setTypeface(Landroid/graphics/Typeface;)V
                const/4 v5, 0x1
                invoke-virtual { v0, v5 }, Landroid/widget/TextView;->setSingleLine(Z)V
                const/16 v5, 0x11
                invoke-virtual { v0, v5 }, Landroid/widget/TextView;->setGravity(I)V

                const v5, $padHorizontalHex
                mul-float/2addr v5, p2
                invoke-static { v5 }, Ljava/lang/Math;->round(F)I
                move-result v5
                const v6, $padVerticalHex
                mul-float/2addr v6, p2
                invoke-static { v6 }, Ljava/lang/Math;->round(F)I
                move-result v6
                invoke-virtual { v0, v5, v6, v5, v6 }, Landroid/view/View;->setPadding(IIII)V
                invoke-virtual { v0, v4 }, Landroid/view/View;->setBackground(Landroid/graphics/drawable/Drawable;)V

                const v5, $elevationHex
                mul-float/2addr v5, p2
                invoke-virtual { v0, v5 }, Landroid/view/View;->setElevation(F)V
                const/4 v5, 0x1
                invoke-virtual { v0, v5 }, Landroid/view/View;->setClickable(Z)V
                const/4 v5, 0x0
                invoke-virtual { v0, v5 }, Landroid/view/View;->setFocusable(Z)V
                invoke-virtual { v0, v5 }, Landroid/view/View;->setFocusableInTouchMode(Z)V
            """.trimIndent(),
        )
        helperClass.methods.add(createPillHelper)

        // =====================================================================
        // 6. Pill presentation, click replay, and 5-second auto-dismiss
        // =====================================================================
        val slideInHex = PILL_SLIDE_IN_DP.toSmaliHex()
        val animInHex = PILL_ANIM_IN_MS.toSmaliHex()
        val timeoutHex = PILL_TIMEOUT_MS.toSmaliHex()
        val timeoutGuardHex = PILL_TIMEOUT_GUARD_MS.toSmaliHex()

        val failNullCleanupBlock = if (cleanupMethod != null) {
            """
                if-eqz p1, :done
                invoke-static { p1 }, ${cleanupMethod.toSmali()}
            """.trimIndent()
        } else {
            ""
        }

        val showPillHelper = MutableMethod(
            ImmutableMethod(
                CONTEXT_MENU_HELPER,
                SHOW_PILL_METHOD,
                listOf(
                    ImmutableMethodParameter(CONTEXT_MENU_HELPER, null, null),
                    ImmutableMethodParameter(CONTEXT_MENU_PARAMS, null, null),
                    ImmutableMethodParameter(RENDER_FRAME_HOST, null, null),
                    ImmutableMethodParameter(ANDROID_VIEW, null, null),
                    ImmutableMethodParameter("F", null, null),
                ),
                "V",
                AccessFlags.PRIVATE.value or AccessFlags.STATIC.value,
                null,
                null,
                ImmutableMethodImplementation(
                    15, // v0..v9 locals, p0=v10..p4=v14
                    listOf(ImmutableInstruction10x(Opcode.RETURN_VOID)),
                    null,
                    null,
                ),
            ),
        )
        showPillHelper.addInstructionsWithLabels(
            0,
            """
                const/4 v0, 0x1
                invoke-static { v0 }, $clearPillSmali

                if-eqz p0, :fail_null
                if-eqz p1, :fail_null
                if-eqz p3, :fail_null

                invoke-virtual { p3 }, Landroid/view/View;->getRootView()Landroid/view/View;
                move-result-object v0
                if-eqz v0, :fallback_open

                const v1, 0x01020002
                invoke-virtual { v0, v1 }, Landroid/view/View;->findViewById(I)Landroid/view/View;
                move-result-object v1
                instance-of v2, v1, Landroid/widget/FrameLayout;
                if-eqz v2, :fallback_open
                check-cast v1, Landroid/widget/FrameLayout;

                invoke-virtual { v1 }, Landroid/view/View;->getResources()Landroid/content/res/Resources;
                move-result-object v2
                invoke-virtual { v2 }, Landroid/content/res/Resources;->getDisplayMetrics()Landroid/util/DisplayMetrics;
                move-result-object v2
                iget v2, v2, Landroid/util/DisplayMetrics;->density:F

                invoke-static { v0, v1, v2 }, $computeMarginSmali
                move-result v3

                invoke-virtual { v1 }, Landroid/view/View;->getContext()Landroid/content/Context;
                move-result-object v4
                invoke-static { v4, v0, v2 }, $createPillSmali
                move-result-object v4

                new-instance v5, $FRAME_LAYOUT_PARAMS
                const/4 v6, -0x2
                const/16 v7, 0x51
                invoke-direct { v5, v6, v6, v7 }, $FRAME_LAYOUT_PARAMS-><init>(III)V
                iput v3, v5, $MARGIN_LAYOUT_PARAMS->bottomMargin:I

                invoke-virtual { v4, p0 }, Landroid/view/View;->setOnClickListener($VIEW_ON_CLICK_LISTENER)V
                const/4 v6, 0x0
                invoke-virtual { v4, v6 }, Landroid/view/View;->setAlpha(F)V
                const v6, $slideInHex
                mul-float/2addr v6, v2
                invoke-virtual { v4, v6 }, Landroid/view/View;->setTranslationY(F)V
                invoke-virtual { v1, v4, v5 }, Landroid/view/ViewGroup;->addView(Landroid/view/View;$VIEWGROUP_LAYOUT_PARAMS)V

                sput-object v4, $pillViewField
                sput-object p0, $pendingHelperField
                sput-object p1, $pendingParamsField
                sput-object p2, $pendingRfhField
                sput-object p3, $pendingViewField
                sput p4, $pendingTopMarginField
                const/4 v6, 0x1
                sput v6, $pillStageField

                invoke-static {}, Landroid/os/SystemClock;->uptimeMillis()J
                move-result-wide v6
                const-wide/16 v8, $timeoutGuardHex
                add-long/2addr v6, v8
                sput-wide v6, $pillTimeoutAtField

                invoke-virtual { v4 }, Landroid/view/View;->animate()Landroid/view/ViewPropertyAnimator;
                move-result-object v5
                const v6, 0x3f800000
                invoke-virtual { v5, v6 }, Landroid/view/ViewPropertyAnimator;->alpha(F)Landroid/view/ViewPropertyAnimator;
                move-result-object v5
                const/4 v6, 0x0
                invoke-virtual { v5, v6 }, Landroid/view/ViewPropertyAnimator;->translationY(F)Landroid/view/ViewPropertyAnimator;
                move-result-object v5
                const-wide/16 v8, $animInHex
                invoke-virtual { v5, v8, v9 }, Landroid/view/ViewPropertyAnimator;->setDuration(J)Landroid/view/ViewPropertyAnimator;
                move-result-object v5
                invoke-virtual { v5 }, Landroid/view/ViewPropertyAnimator;->start()V

                const-wide/16 v8, $timeoutHex
                invoke-virtual { v4, p0, v8, v9 }, Landroid/view/View;->postDelayed(Ljava/lang/Runnable;J)Z
                return-void

                :fallback_open
                invoke-virtual { p0, p1, p2, p3, p4 }, $origDisplaySmali
                return-void

                :fail_null
                $failNullCleanupBlock
                :done
                nop
            """.trimIndent(),
        )
        helperClass.methods.add(showPillHelper)

        val nativePtrGuardBlock = if (nativePtrField != null) {
            """
                iget-wide v5, p0, ${nativePtrField.toSmali()}
                const-wide/16 v7, 0x0
                cmp-long v0, v5, v7
                if-eqz v0, :cleanup_fail
            """.trimIndent()
        } else {
            ""
        }

        val webContentsGuardBlock = if (webContentsField != null) {
            """
                iget-object v0, p0, ${webContentsField.toSmali()}
                if-eqz v0, :cleanup_fail
                invoke-interface { v0 }, $WEB_CONTENTS->isDestroyed()Z
                move-result v0
                if-nez v0, :cleanup_fail
            """.trimIndent()
        } else {
            ""
        }

        val onClickCleanupFailBlock = if (cleanupMethod != null) {
            """
                if-eqz v1, :done
                invoke-static { v1 }, ${cleanupMethod.toSmali()}
            """.trimIndent()
        } else {
            ""
        }

        val onClickMethod = MutableMethod(
            ImmutableMethod(
                CONTEXT_MENU_HELPER,
                "onClick",
                listOf(ImmutableMethodParameter(ANDROID_VIEW, null, null)),
                "V",
                AccessFlags.PUBLIC.value,
                null,
                null,
                ImmutableMethodImplementation(
                    11, // v0..v8 locals, p0=v9, p1=v10
                    listOf(ImmutableInstruction10x(Opcode.RETURN_VOID)),
                    null,
                    null,
                ),
            ),
        )
        onClickMethod.addInstructionsWithLabels(
            0,
            """
                sget v0, $pillStageField
                const/4 v1, 0x1
                if-ne v0, v1, :done
                sget-object v0, $pendingHelperField
                if-ne v0, p0, :done

                sget-object v1, $pendingParamsField
                sget-object v2, $pendingRfhField
                sget-object v3, $pendingViewField
                sget v4, $pendingTopMarginField

                const/4 v0, 0x0
                invoke-static { v0 }, $clearPillSmali

                if-eqz v1, :cleanup_fail
                if-eqz v3, :cleanup_fail
                $nativePtrGuardBlock
                $webContentsGuardBlock
                invoke-virtual { v3 }, Landroid/view/View;->isAttachedToWindow()Z
                move-result v0
                if-eqz v0, :cleanup_fail

                invoke-virtual { p0, v1, v2, v3, v4 }, $origDisplaySmali
                return-void

                :cleanup_fail
                $onClickCleanupFailBlock
                :done
                nop
            """.trimIndent(),
        )
        helperClass.methods.add(onClickMethod)

        val slideOutHex = PILL_SLIDE_OUT_DP.toSmaliHex()
        val animOutHex = PILL_ANIM_OUT_MS.toSmaliHex()
        val detachDelayHex = PILL_DETACH_DELAY_MS.toSmaliHex()

        val runCleanupParamsBlock = if (cleanupMethod != null) {
            """
                sget-object v2, $pendingParamsField
                if-eqz v2, :skip_run_cleanup
                invoke-static { v2 }, ${cleanupMethod.toSmali()}
                :skip_run_cleanup
            """.trimIndent()
        } else {
            ""
        }

        val runMethod = MutableMethod(
            ImmutableMethod(
                CONTEXT_MENU_HELPER,
                "run",
                emptyList(),
                "V",
                AccessFlags.PUBLIC.value,
                null,
                null,
                ImmutableMethodImplementation(
                    9, // v0..v7 locals, p0=v8
                    listOf(ImmutableInstruction10x(Opcode.RETURN_VOID)),
                    null,
                    null,
                ),
            ),
        )
        runMethod.addInstructionsWithLabels(
            0,
            """
                sget-object v0, $pendingHelperField
                if-ne v0, p0, :done
                sget-object v1, $pillViewField
                if-eqz v1, :clear_stale

                sget v0, $pillStageField
                const/4 v2, 0x1
                if-ne v0, v2, :check_stage_2

                invoke-static {}, Landroid/os/SystemClock;->uptimeMillis()J
                move-result-wide v2
                sget-wide v4, $pillTimeoutAtField
                cmp-long v6, v2, v4
                if-ltz v6, :done

                const/4 v2, 0x2
                sput v2, $pillStageField
                const/4 v2, 0x0
                invoke-virtual { v1, v2 }, Landroid/view/View;->setClickable(Z)V
                invoke-virtual { v1, v2 }, Landroid/view/View;->setOnClickListener($VIEW_ON_CLICK_LISTENER)V
                $runCleanupParamsBlock
                sput-object v2, $pendingParamsField
                sput-object v2, $pendingRfhField
                sput-object v2, $pendingViewField

                invoke-virtual { v1 }, Landroid/view/View;->getResources()Landroid/content/res/Resources;
                move-result-object v2
                invoke-virtual { v2 }, Landroid/content/res/Resources;->getDisplayMetrics()Landroid/util/DisplayMetrics;
                move-result-object v2
                iget v2, v2, Landroid/util/DisplayMetrics;->density:F
                const v3, $slideOutHex
                mul-float/2addr v2, v3

                invoke-virtual { v1 }, Landroid/view/View;->animate()Landroid/view/ViewPropertyAnimator;
                move-result-object v4
                invoke-virtual { v4 }, Landroid/view/ViewPropertyAnimator;->cancel()V
                invoke-virtual { v1 }, Landroid/view/View;->animate()Landroid/view/ViewPropertyAnimator;
                move-result-object v4
                const/4 v3, 0x0
                invoke-virtual { v4, v3 }, Landroid/view/ViewPropertyAnimator;->alpha(F)Landroid/view/ViewPropertyAnimator;
                move-result-object v4
                invoke-virtual { v4, v2 }, Landroid/view/ViewPropertyAnimator;->translationY(F)Landroid/view/ViewPropertyAnimator;
                move-result-object v4
                const-wide/16 v6, $animOutHex
                invoke-virtual { v4, v6, v7 }, Landroid/view/ViewPropertyAnimator;->setDuration(J)Landroid/view/ViewPropertyAnimator;
                move-result-object v4
                invoke-virtual { v4 }, Landroid/view/ViewPropertyAnimator;->start()V

                const-wide/16 v6, $detachDelayHex
                invoke-virtual { v1, p0, v6, v7 }, Landroid/view/View;->postDelayed(Ljava/lang/Runnable;J)Z
                return-void

                :check_stage_2
                const/4 v2, 0x2
                if-ne v0, v2, :done
                const/4 v2, 0x0
                invoke-static { v2 }, $clearPillSmali
                return-void

                :clear_stale
                const/4 v2, 0x1
                invoke-static { v2 }, $clearPillSmali
                :done
                nop
            """.trimIndent(),
        )
        helperClass.methods.add(runMethod)

        // =====================================================================
        // 7. Wrap displayMenu (b) cleanly while preserving original bytecode
        // =====================================================================
        val origImpl = displayMenuMethod.implementation
            ?: throw PatchException("${displayMenuMethod.toSmali()} has no implementation.")

        val immutableParams = displayMenuMethod.parameters.map {
            ImmutableMethodParameter(it.type, it.annotations, it.name)
        }

        val origCopyMethod = MutableMethod(
            ImmutableMethod(
                CONTEXT_MENU_HELPER,
                ORIG_DISPLAY_MENU_METHOD,
                immutableParams,
                "V",
                AccessFlags.PUBLIC.value or AccessFlags.FINAL.value,
                null,
                null,
                origImpl,
            ),
        )

        val wrapperMethod = MutableMethod(
            ImmutableMethod(
                CONTEXT_MENU_HELPER,
                displayMenuMethod.name,
                immutableParams,
                "V",
                displayMenuMethod.accessFlags,
                displayMenuMethod.annotations,
                displayMenuMethod.hiddenApiRestrictions,
                ImmutableMethodImplementation(
                    5, // p0..p4 (v0..v4)
                    listOf(ImmutableInstruction10x(Opcode.RETURN_VOID)),
                    null,
                    null,
                ),
            ),
        )
        wrapperMethod.addInstructions(
            0,
            "invoke-static { p0, p1, p2, p3, p4 }, $showPillSmali",
        )

        helperClass.methods.remove(displayMenuMethod)
        helperClass.methods.add(origCopyMethod)
        helperClass.methods.add(wrapperMethod)
    }
}
