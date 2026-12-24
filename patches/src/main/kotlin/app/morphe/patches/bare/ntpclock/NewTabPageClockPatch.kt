package app.morphe.patches.bare.ntp

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.extensions.InstructionExtensions.addInstructionsWithLabels
import app.morphe.patcher.extensions.InstructionExtensions.instructions
import app.morphe.patcher.patch.Compatibility
import app.morphe.patcher.patch.bytecodePatch
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.TypeReference

private val ntpUpdateMarginsFingerprint = Fingerprint(
    returnType = "V",
    custom = { method, classDef ->
        if (AccessFlags.STATIC.isSet(method.accessFlags)) return@Fingerprint false
        if (method.parameterTypes.isNotEmpty()) return@Fingerprint false

        val fieldTypes = classDef.instanceFields.map { it.type }.toSet()
        if ("Lorg/chromium/components/search_engines/TemplateUrlService;" !in fieldTypes ||
            "Lorg/chromium/chrome/browser/tab/TabImpl;" !in fieldTypes ||
            "Landroid/graphics/Point;" !in fieldTypes
        ) {
            return@Fingerprint false
        }

        val insns = method.implementation?.instructions ?: return@Fingerprint false
        var hasGetLayoutParams = false
        var hasMarginLayoutCast = false
        var hasTopMarginPut = false
        var hasBottomMarginPut = false
        var hasSetLayoutParams = false

        for (insn in insns) {
            when (insn.opcode) {
                Opcode.INVOKE_VIRTUAL -> {
                    val ref = (insn as ReferenceInstruction).reference as MethodReference
                    if (ref.definingClass == "Landroid/view/View;") {
                        if (ref.name == "getLayoutParams") hasGetLayoutParams = true
                        if (ref.name == "setLayoutParams") hasSetLayoutParams = true
                    }
                }

                Opcode.CHECK_CAST -> {
                    val ref = (insn as ReferenceInstruction).reference as TypeReference
                    if (ref.type == "Landroid/view/ViewGroup\$MarginLayoutParams;") {
                        hasMarginLayoutCast = true
                    }
                }

                Opcode.IPUT -> {
                    val ref = (insn as ReferenceInstruction).reference as FieldReference
                    if (ref.definingClass == "Landroid/view/ViewGroup\$MarginLayoutParams;") {
                        if (ref.name == "topMargin") hasTopMarginPut = true
                        if (ref.name == "bottomMargin") hasBottomMarginPut = true
                    }
                }

                else -> {}
            }
        }
        hasGetLayoutParams && hasMarginLayoutCast && hasTopMarginPut && hasBottomMarginPut && hasSetLayoutParams
    },
)

@Suppress("unused")
val ntpClockPatch = bytecodePatch(
    name = "New Tab Page clock",
    description = "Adds a centered 24-hour clock to the regular New Tab Page with automatic light/dark contrast.",
) {
    compatibleWith(
        Compatibility(
            name = "Bare Browser",
            packageName = "org.barebrowser",
        ),
    )

    execute {
        val updateMarginsMethod = ntpUpdateMarginsFingerprint.method
        val ntpClass = updateMarginsMethod.definingClass
        val impl = updateMarginsMethod.implementation
            ?: error("$ntpClass->${updateMarginsMethod.name}()V has no implementation")

        val p0Reg = impl.registerCount - 1
        check(p0Reg in 6..15) {
            "Unexpected register count (${impl.registerCount}) in $ntpClass->${updateMarginsMethod.name}()V"
        }

        val insns = updateMarginsMethod.instructions.toList()
        val getLpIdx = insns.indexOfFirst { insn ->
            insn.opcode == Opcode.INVOKE_VIRTUAL &&
                ((insn as ReferenceInstruction).reference as MethodReference).let {
                    it.definingClass == "Landroid/view/View;" && it.name == "getLayoutParams"
                }
        }
        check(getLpIdx >= 2) { "View.getLayoutParams() not found in $ntpClass->${updateMarginsMethod.name}()V" }

        val viewReg = (insns[getLpIdx] as FiveRegisterInstruction).registerC
        val rootViewIdx = (0 until getLpIdx).lastOrNull { idx ->
            insns[idx].opcode == Opcode.IGET_OBJECT &&
                (insns[idx] as TwoRegisterInstruction).registerA == viewReg
        } ?: error("NTP root view field read not found before getLayoutParams()")

        val rootViewInsn = insns[rootViewIdx] as TwoRegisterInstruction
        val rootViewRef = (insns[rootViewIdx] as ReferenceInstruction).reference as FieldReference
        val providerReg = rootViewInsn.registerB

        val providerIdx = (0 until rootViewIdx).lastOrNull { idx ->
            if (insns[idx].opcode != Opcode.IGET_OBJECT) return@lastOrNull false
            val regs = insns[idx] as TwoRegisterInstruction
            val ref = (insns[idx] as ReferenceInstruction).reference as FieldReference
            regs.registerA == providerReg &&
                regs.registerB == p0Reg &&
                ref.definingClass == ntpClass &&
                ref.type == rootViewRef.definingClass
        } ?: error("Feed surface provider field read not found before root view read")
        val providerRef = (insns[providerIdx] as ReferenceInstruction).reference as FieldReference

        updateMarginsMethod.addInstructionsWithLabels(
            0,
            """
                iget-object v0, p0, $ntpClass->${providerRef.name}:${providerRef.type}
                if-eqz v0, :ntp_clock_done
                iget-object v0, v0, ${rootViewRef.definingClass}->${rootViewRef.name}:${rootViewRef.type}
                if-eqz v0, :ntp_clock_done
                invoke-virtual {v0}, Landroid/view/View;->getContext()Landroid/content/Context;
                move-result-object v1
                const v2, 0x0badc10c
                invoke-virtual {v0, v2}, Landroid/view/View;->findViewById(I)Landroid/view/View;
                move-result-object v2
                if-nez v2, :ntp_clock_existing

                # Container: full-width horizontal LinearLayout centered in the NTP root
                new-instance v2, Landroid/widget/LinearLayout;
                invoke-direct {v2, v1}, Landroid/widget/LinearLayout;-><init>(Landroid/content/Context;)V
                const v3, 0x0badc10c
                invoke-virtual {v2, v3}, Landroid/view/View;->setId(I)V
                const/4 v3, 0x0
                invoke-virtual {v2, v3}, Landroid/widget/LinearLayout;->setOrientation(I)V
                invoke-virtual {v2, v3}, Landroid/view/View;->setLayoutDirection(I)V
                invoke-virtual {v2, v3}, Landroid/widget/LinearLayout;->setBaselineAligned(Z)V
                invoke-virtual {v2, v3}, Landroid/view/ViewGroup;->setClipChildren(Z)V
                invoke-virtual {v2, v3}, Landroid/view/ViewGroup;->setClipToPadding(Z)V
                const/16 v3, 0x11
                invoke-virtual {v2, v3}, Landroid/widget/LinearLayout;->setGravity(I)V
                const/high16 v3, 0x3f800000
                invoke-virtual {v2, v3}, Landroid/view/View;->setTranslationZ(F)V
                new-instance v3, Landroid/widget/FrameLayout${'$'}LayoutParams;
                const/4 v4, -0x1
                const/4 v5, -0x2
                invoke-direct {v3, v4, v5}, Landroid/widget/FrameLayout${'$'}LayoutParams;-><init>(II)V
                const/16 v4, 0x11
                iput v4, v3, Landroid/widget/FrameLayout${'$'}LayoutParams;->gravity:I
                invoke-virtual {v0, v2, v3}, Landroid/view/ViewGroup;->addView(Landroid/view/View;Landroid/view/ViewGroup${'$'}LayoutParams;)V

                # Child 0: Hours ("HH"), right-aligned with weight 1
                new-instance v0, Landroid/widget/TextClock;
                invoke-direct {v0, v1}, Landroid/widget/TextClock;-><init>(Landroid/content/Context;)V
                const-string v3, "HH"
                invoke-virtual {v0, v3}, Landroid/widget/TextClock;->setFormat24Hour(Ljava/lang/CharSequence;)V
                invoke-virtual {v0, v3}, Landroid/widget/TextClock;->setFormat12Hour(Ljava/lang/CharSequence;)V
                const-string v3, "sans-serif-black"
                const/4 v4, 0x0
                invoke-static {v3, v4}, Landroid/graphics/Typeface;->create(Ljava/lang/String;I)Landroid/graphics/Typeface;
                move-result-object v3
                invoke-virtual {v0, v3}, Landroid/widget/TextView;->setTypeface(Landroid/graphics/Typeface;)V
                invoke-virtual {v0, v4}, Landroid/widget/TextView;->setIncludeFontPadding(Z)V
                const/4 v3, 0x1
                invoke-virtual {v0, v3}, Landroid/widget/TextView;->setSingleLine(Z)V
                const/16 v4, 0x15
                invoke-virtual {v0, v4}, Landroid/widget/TextView;->setGravity(I)V
                const/high16 v4, 0x42b00000
                invoke-virtual {v0, v3, v4}, Landroid/widget/TextView;->setTextSize(IF)V
                const/high16 v4, 0x3d000000
                invoke-virtual {v0, v4}, Landroid/widget/TextView;->setLetterSpacing(F)V
                invoke-virtual {v0}, Landroid/widget/TextView;->getPaint()Landroid/text/TextPaint;
                move-result-object v3
                sget-object v4, Landroid/graphics/Paint${'$'}Style;->FILL_AND_STROKE:Landroid/graphics/Paint${'$'}Style;
                invoke-virtual {v3, v4}, Landroid/graphics/Paint;->setStyle(Landroid/graphics/Paint${'$'}Style;)V
                sget-object v4, Landroid/graphics/Paint${'$'}Join;->ROUND:Landroid/graphics/Paint${'$'}Join;
                invoke-virtual {v3, v4}, Landroid/graphics/Paint;->setStrokeJoin(Landroid/graphics/Paint${'$'}Join;)V
                sget-object v4, Landroid/graphics/Paint${'$'}Cap;->ROUND:Landroid/graphics/Paint${'$'}Cap;
                invoke-virtual {v3, v4}, Landroid/graphics/Paint;->setStrokeCap(Landroid/graphics/Paint${'$'}Cap;)V
                invoke-virtual {v0}, Landroid/widget/TextView;->getTextSize()F
                move-result v4
                const/high16 v5, 0x3d800000
                mul-float/2addr v4, v5
                invoke-virtual {v3, v4}, Landroid/graphics/Paint;->setStrokeWidth(F)V
                float-to-int v3, v4
                add-int/lit8 v3, v3, 0x2
                const/high16 v5, 0x3f000000
                mul-float/2addr v4, v5
                float-to-int v4, v4
                add-int/lit8 v4, v4, 0x1
                invoke-virtual {v0, v3, v3, v4, v3}, Landroid/view/View;->setPadding(IIII)V
                new-instance v3, Landroid/widget/LinearLayout${'$'}LayoutParams;
                const/4 v4, 0x0
                const/4 v5, -0x2
                invoke-direct {v3, v4, v5}, Landroid/widget/LinearLayout${'$'}LayoutParams;-><init>(II)V
                const/high16 v4, 0x3f800000
                iput v4, v3, Landroid/widget/LinearLayout${'$'}LayoutParams;->weight:F
                invoke-virtual {v2, v0, v3}, Landroid/view/ViewGroup;->addView(Landroid/view/View;Landroid/view/ViewGroup${'$'}LayoutParams;)V

                # Child 1: Colon (":"), dead-center with ~5% lighter visual weight (0.05078f stroke)
                new-instance v0, Landroid/widget/TextView;
                invoke-direct {v0, v1}, Landroid/widget/TextView;-><init>(Landroid/content/Context;)V
                const-string v3, ":"
                invoke-virtual {v0, v3}, Landroid/widget/TextView;->setText(Ljava/lang/CharSequence;)V
                const-string v3, "sans-serif-black"
                const/4 v4, 0x0
                invoke-static {v3, v4}, Landroid/graphics/Typeface;->create(Ljava/lang/String;I)Landroid/graphics/Typeface;
                move-result-object v3
                invoke-virtual {v0, v3}, Landroid/widget/TextView;->setTypeface(Landroid/graphics/Typeface;)V
                invoke-virtual {v0, v4}, Landroid/widget/TextView;->setIncludeFontPadding(Z)V
                const/4 v3, 0x1
                invoke-virtual {v0, v3}, Landroid/widget/TextView;->setSingleLine(Z)V
                const/16 v4, 0x11
                invoke-virtual {v0, v4}, Landroid/widget/TextView;->setGravity(I)V
                const/high16 v4, 0x42b00000
                invoke-virtual {v0, v3, v4}, Landroid/widget/TextView;->setTextSize(IF)V
                const/high16 v4, 0x3d000000
                invoke-virtual {v0, v4}, Landroid/widget/TextView;->setLetterSpacing(F)V
                invoke-virtual {v0}, Landroid/widget/TextView;->getPaint()Landroid/text/TextPaint;
                move-result-object v3
                sget-object v4, Landroid/graphics/Paint${'$'}Style;->FILL_AND_STROKE:Landroid/graphics/Paint${'$'}Style;
                invoke-virtual {v3, v4}, Landroid/graphics/Paint;->setStyle(Landroid/graphics/Paint${'$'}Style;)V
                sget-object v4, Landroid/graphics/Paint${'$'}Join;->ROUND:Landroid/graphics/Paint${'$'}Join;
                invoke-virtual {v3, v4}, Landroid/graphics/Paint;->setStrokeJoin(Landroid/graphics/Paint${'$'}Join;)V
                sget-object v4, Landroid/graphics/Paint${'$'}Cap;->ROUND:Landroid/graphics/Paint${'$'}Cap;
                invoke-virtual {v3, v4}, Landroid/graphics/Paint;->setStrokeCap(Landroid/graphics/Paint${'$'}Cap;)V
                invoke-virtual {v0}, Landroid/widget/TextView;->getTextSize()F
                move-result v4
                const/high16 v5, 0x3d500000
                mul-float v5, v4, v5
                invoke-virtual {v3, v5}, Landroid/graphics/Paint;->setStrokeWidth(F)V
                const/high16 v3, 0x3d800000
                mul-float/2addr v4, v3
                float-to-int v3, v4
                add-int/lit8 v3, v3, 0x2
                const/high16 v4, 0x3f000000
                mul-float/2addr v5, v4
                float-to-int v5, v5
                add-int/lit8 v5, v5, 0x1
                invoke-virtual {v0, v5, v3, v5, v3}, Landroid/view/View;->setPadding(IIII)V
                add-int/lit8 v4, v3, -0x2
                shr-int/lit8 v4, v4, 0x1
                add-int/lit8 v4, v4, 0x1
                add-int/2addr v4, v5
                neg-int v4, v4
                new-instance v3, Landroid/widget/LinearLayout${'$'}LayoutParams;
                const/4 v5, -0x2
                invoke-direct {v3, v5, v5}, Landroid/widget/LinearLayout${'$'}LayoutParams;-><init>(II)V
                iput v4, v3, Landroid/view/ViewGroup${'$'}MarginLayoutParams;->leftMargin:I
                iput v4, v3, Landroid/view/ViewGroup${'$'}MarginLayoutParams;->rightMargin:I
                invoke-virtual {v2, v0, v3}, Landroid/view/ViewGroup;->addView(Landroid/view/View;Landroid/view/ViewGroup${'$'}LayoutParams;)V

                # Child 2: Minutes ("mm"), left-aligned with weight 1
                new-instance v0, Landroid/widget/TextClock;
                invoke-direct {v0, v1}, Landroid/widget/TextClock;-><init>(Landroid/content/Context;)V
                const-string v3, "mm"
                invoke-virtual {v0, v3}, Landroid/widget/TextClock;->setFormat24Hour(Ljava/lang/CharSequence;)V
                invoke-virtual {v0, v3}, Landroid/widget/TextClock;->setFormat12Hour(Ljava/lang/CharSequence;)V
                const-string v3, "sans-serif-black"
                const/4 v4, 0x0
                invoke-static {v3, v4}, Landroid/graphics/Typeface;->create(Ljava/lang/String;I)Landroid/graphics/Typeface;
                move-result-object v3
                invoke-virtual {v0, v3}, Landroid/widget/TextView;->setTypeface(Landroid/graphics/Typeface;)V
                invoke-virtual {v0, v4}, Landroid/widget/TextView;->setIncludeFontPadding(Z)V
                const/4 v3, 0x1
                invoke-virtual {v0, v3}, Landroid/widget/TextView;->setSingleLine(Z)V
                const/16 v4, 0x13
                invoke-virtual {v0, v4}, Landroid/widget/TextView;->setGravity(I)V
                const/high16 v4, 0x42b00000
                invoke-virtual {v0, v3, v4}, Landroid/widget/TextView;->setTextSize(IF)V
                const/high16 v4, 0x3d000000
                invoke-virtual {v0, v4}, Landroid/widget/TextView;->setLetterSpacing(F)V
                invoke-virtual {v0}, Landroid/widget/TextView;->getPaint()Landroid/text/TextPaint;
                move-result-object v3
                sget-object v4, Landroid/graphics/Paint${'$'}Style;->FILL_AND_STROKE:Landroid/graphics/Paint${'$'}Style;
                invoke-virtual {v3, v4}, Landroid/graphics/Paint;->setStyle(Landroid/graphics/Paint${'$'}Style;)V
                sget-object v4, Landroid/graphics/Paint${'$'}Join;->ROUND:Landroid/graphics/Paint${'$'}Join;
                invoke-virtual {v3, v4}, Landroid/graphics/Paint;->setStrokeJoin(Landroid/graphics/Paint${'$'}Join;)V
                sget-object v4, Landroid/graphics/Paint${'$'}Cap;->ROUND:Landroid/graphics/Paint${'$'}Cap;
                invoke-virtual {v3, v4}, Landroid/graphics/Paint;->setStrokeCap(Landroid/graphics/Paint${'$'}Cap;)V
                invoke-virtual {v0}, Landroid/widget/TextView;->getTextSize()F
                move-result v4
                const/high16 v5, 0x3d800000
                mul-float/2addr v4, v5
                invoke-virtual {v3, v4}, Landroid/graphics/Paint;->setStrokeWidth(F)V
                float-to-int v3, v4
                add-int/lit8 v3, v3, 0x2
                const/high16 v5, 0x3f000000
                mul-float/2addr v4, v5
                float-to-int v4, v4
                add-int/lit8 v4, v4, 0x1
                invoke-virtual {v0, v4, v3, v3, v3}, Landroid/view/View;->setPadding(IIII)V
                new-instance v3, Landroid/widget/LinearLayout${'$'}LayoutParams;
                const/4 v4, 0x0
                const/4 v5, -0x2
                invoke-direct {v3, v4, v5}, Landroid/widget/LinearLayout${'$'}LayoutParams;-><init>(II)V
                const/high16 v4, 0x3f800000
                iput v4, v3, Landroid/widget/LinearLayout${'$'}LayoutParams;->weight:F
                invoke-virtual {v2, v0, v3}, Landroid/view/ViewGroup;->addView(Landroid/view/View;Landroid/view/ViewGroup${'$'}LayoutParams;)V

                # Optically center ":" vertically against numeral ("0") glyph bounds
                const/4 v3, 0x0
                invoke-virtual {v2, v3}, Landroid/view/ViewGroup;->getChildAt(I)Landroid/view/View;
                move-result-object v0
                check-cast v0, Landroid/widget/TextView;
                invoke-virtual {v0}, Landroid/widget/TextView;->getPaint()Landroid/text/TextPaint;
                move-result-object v0
                const-string v1, "0"
                const/4 v4, 0x1
                new-instance v5, Landroid/graphics/Rect;
                invoke-direct {v5}, Landroid/graphics/Rect;-><init>()V
                invoke-virtual {v0, v1, v3, v4, v5}, Landroid/graphics/Paint;->getTextBounds(Ljava/lang/String;IILandroid/graphics/Rect;)V
                iget v0, v5, Landroid/graphics/Rect;->top:I
                iget v1, v5, Landroid/graphics/Rect;->bottom:I
                add-int/2addr v0, v1
                int-to-float v0, v0
                const/high16 v1, 0x3f000000
                mul-float/2addr v0, v1
                invoke-virtual {v2, v4}, Landroid/view/ViewGroup;->getChildAt(I)Landroid/view/View;
                move-result-object v1
                invoke-virtual {v1, v0}, Landroid/view/View;->setTranslationY(F)V

                check-cast v1, Landroid/widget/TextView;
                invoke-virtual {v1}, Landroid/widget/TextView;->getPaint()Landroid/text/TextPaint;
                move-result-object v0
                const-string v1, ":"
                invoke-virtual {v0, v1, v3, v4, v5}, Landroid/graphics/Paint;->getTextBounds(Ljava/lang/String;IILandroid/graphics/Rect;)V
                iget v0, v5, Landroid/graphics/Rect;->top:I
                iget v1, v5, Landroid/graphics/Rect;->bottom:I
                add-int/2addr v0, v1
                int-to-float v0, v0
                const/high16 v1, 0x3f000000
                mul-float/2addr v0, v1
                invoke-virtual {v2, v4}, Landroid/view/ViewGroup;->getChildAt(I)Landroid/view/View;
                move-result-object v1
                invoke-virtual {v1}, Landroid/view/View;->getTranslationY()F
                move-result v3
                sub-float/2addr v3, v0
                invoke-virtual {v1, v3}, Landroid/view/View;->setTranslationY(F)V
                goto :ntp_clock_sync_color

                :ntp_clock_existing
                check-cast v2, Landroid/view/ViewGroup;

                :ntp_clock_sync_color
                invoke-virtual {v2}, Landroid/view/View;->getContext()Landroid/content/Context;
                move-result-object v1
                invoke-virtual {v1}, Landroid/content/Context;->getResources()Landroid/content/res/Resources;
                move-result-object v3
                invoke-virtual {v3}, Landroid/content/res/Resources;->getConfiguration()Landroid/content/res/Configuration;
                move-result-object v3
                iget v3, v3, Landroid/content/res/Configuration;->uiMode:I
                and-int/lit8 v3, v3, 0x30
                add-int/lit8 v3, v3, -0x20
                if-nez v3, :ntp_clock_light_bg
                const/4 v3, -0x1
                goto :ntp_clock_apply_color

                :ntp_clock_light_bg
                const v3, -0x1000000

                :ntp_clock_apply_color
                invoke-virtual {v2}, Landroid/view/ViewGroup;->getChildCount()I
                move-result v4
                const/4 v5, 0x0

                :ntp_clock_color_loop
                if-ge v5, v4, :ntp_clock_done
                invoke-virtual {v2, v5}, Landroid/view/ViewGroup;->getChildAt(I)Landroid/view/View;
                move-result-object v0
                instance-of v1, v0, Landroid/widget/TextView;
                if-eqz v1, :ntp_clock_color_next
                check-cast v0, Landroid/widget/TextView;
                invoke-virtual {v0}, Landroid/widget/TextView;->getCurrentTextColor()I
                move-result v1
                if-eq v1, v3, :ntp_clock_color_next
                invoke-virtual {v0, v3}, Landroid/widget/TextView;->setTextColor(I)V

                :ntp_clock_color_next
                add-int/lit8 v5, v5, 0x1
                goto :ntp_clock_color_loop

                :ntp_clock_done
            """.trimIndent(),
        )
    }
}
