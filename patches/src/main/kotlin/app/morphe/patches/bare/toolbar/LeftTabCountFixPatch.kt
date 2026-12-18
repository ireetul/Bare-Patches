package app.morphe.patches.bare.toolbar

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.extensions.InstructionExtensions.addInstructionsWithLabels
import app.morphe.patcher.extensions.InstructionExtensions.replaceInstruction
import app.morphe.patcher.patch.Compatibility
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.util.proxy.mutableTypes.MutableField.Companion.toMutable
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.immutable.ImmutableField

private const val TOGGLE_TAB_STACK_BUTTON =
    "Lorg/chromium/chrome/browser/toolbar/top/ToggleTabStackButton;"
private const val HOME_BUTTON =
    "Lorg/chromium/chrome/browser/toolbar/home_button/HomeButton;"
private const val COLOR_STATE_LIST = "Landroid/content/res/ColorStateList;"
private const val ON_CLICK_LISTENER = "Landroid/view/View\$OnClickListener;"
private const val ON_LONG_CLICK_LISTENER = "Landroid/view/View\$OnLongClickListener;"
private const val PREF_LISTENER =
    "Landroid/content/SharedPreferences\$OnSharedPreferenceChangeListener;"

private val homeCoordinatorTintFingerprint = Fingerprint(
    returnType = "V",
    parameters = listOf(COLOR_STATE_LIST, COLOR_STATE_LIST, "I"),
    custom = { method, classDef ->
        if (!classDef.fields.any { it.type == HOME_BUTTON }) return@Fingerprint false
        val hasBindMethod = classDef.methods.any {
            it.parameterTypes == listOf(ON_CLICK_LISTENER, ON_LONG_CLICK_LISTENER, "I", "I") &&
                it.returnType == "V"
        }
        if (!hasBindMethod) return@Fingerprint false

        val insns = method.implementation?.instructions ?: return@Fingerprint false
        insns.any { insn ->
            insn.opcode == Opcode.INVOKE_VIRTUAL &&
                ((insn as ReferenceInstruction).reference as MethodReference).let { ref ->
                    ref.definingClass == "Landroid/widget/ImageView;" &&
                        (ref.name == "getDrawable" || ref.name == "setImageTintList")
                }
        }
    },
)

private val leftSlotBindFingerprint = Fingerprint(
    returnType = "V",
    parameters = listOf(),
    custom = { method, classDef ->
        if (!classDef.interfaces.contains(PREF_LISTENER)) return@Fingerprint false
        if (method.name == "destroy" || method.name == "<init>" || method.name == "<clinit>") {
            return@Fingerprint false
        }
        val insns = method.implementation?.instructions ?: return@Fingerprint false
        insns.any { insn ->
            insn.opcode == Opcode.INVOKE_VIRTUAL &&
                ((insn as ReferenceInstruction).reference as MethodReference).let { ref ->
                    ref.parameterTypes == listOf(ON_CLICK_LISTENER, ON_LONG_CLICK_LISTENER, "I", "I") &&
                        ref.returnType == "V"
                }
        }
    },
)

@Suppress("unused")
val leftTabCountFixPatch = bytecodePatch(
    name = "Fix left tab count in minimal address bar",
    description = "Renders the live TabSwitcherDrawable count on the left minimal address bar slot when assigned to Tab Switcher.",
) {
    compatibleWith(
        Compatibility(
            name = "Bare Browser",
            packageName = "org.barebrowser",
        ),
    )

    execute {
        // 1. Resolve TabSwitcherDrawable (Lxig) and TintedDrawable (Le5h) from ToggleTabStackButton.
        val toggleBtnClass = mutableClassDefBy(TOGGLE_TAB_STACK_BUTTON)

        val inflateMethod = toggleBtnClass.methods.firstOrNull { it.name == "onFinishInflate" }
            ?: error("Could not find ToggleTabStackButton.onFinishInflate()")

        val inflateImpl = inflateMethod.implementation!!
        val inflateInsns = inflateImpl.instructions.toList()
        if (inflateImpl.registerCount < 3) {
            error("Insufficient registers in ToggleTabStackButton.onFinishInflate()")
        }

        val createRef = inflateInsns
            .asSequence()
            .filter { it.opcode == Opcode.INVOKE_STATIC }
            .map { (it as ReferenceInstruction).reference as MethodReference }
            .firstOrNull {
                it.parameterTypes == listOf("Landroid/content/Context;", "I", "I") &&
                    it.returnType == it.definingClass
            }
            ?: error("Could not resolve TabSwitcherDrawable factory method")

        val tabDrawableType = createRef.definingClass
        val createTabDrawableMethod = createRef.name
        val toggleDrawableFieldName = toggleBtnClass.fields.firstOrNull { it.type == tabDrawableType }?.name
            ?: error("Could not resolve ToggleTabStackButton drawable field")

        val tabDrawableClass = mutableClassDefBy(tabDrawableType)
        val drawableTintOwners = setOfNotNull(tabDrawableType, tabDrawableClass.superclass)

        val setTintRef = toggleBtnClass.methods
            .asSequence()
            .flatMap { it.implementation?.instructions?.asSequence() ?: emptySequence() }
            .filter { it.opcode == Opcode.INVOKE_VIRTUAL }
            .map { (it as ReferenceInstruction).reference as MethodReference }
            .firstOrNull {
                it.definingClass in drawableTintOwners &&
                    it.parameterTypes == listOf(COLOR_STATE_LIST) &&
                    it.returnType == "V"
            }
            ?: error("Could not resolve TintedDrawable.setTint method")

        val tintedDrawableType = setTintRef.definingClass
        val setTintMethod = setTintRef.name

        val updateSchemeMethod = toggleBtnClass.methods
            .asSequence()
            .filter {
                it.returnType == "V" && (
                    it.parameterTypes == listOf("I") ||
                        it.parameterTypes == listOf(COLOR_STATE_LIST, COLOR_STATE_LIST, "I")
                    )
            }
            .flatMap { it.implementation?.instructions?.asSequence() ?: emptySequence() }
            .filter { it.opcode == Opcode.INVOKE_VIRTUAL }
            .map { (it as ReferenceInstruction).reference as MethodReference }
            .firstOrNull {
                it.definingClass == tabDrawableType &&
                    it.parameterTypes == listOf("I") &&
                    it.returnType == "V"
            }
            ?.name

        // 2. Add state fields to TabSwitcherDrawable (Lxig) and mark ToggleTabStackButton's instance as the sole source.
        val staticPub = AccessFlags.PUBLIC.value or AccessFlags.STATIC.value

        tabDrawableClass.instanceFields.add(
            ImmutableField(
                tabDrawableType,
                "bareIsSource",
                "Z",
                AccessFlags.PUBLIC.value,
                null,
                emptyList(),
                emptySet(),
            ).toMutable(),
        )

        listOf(
            "bareLeftDrawable" to "Ljava/lang/ref/WeakReference;",
            "bareLastTabCount" to "I",
            "bareLastIncognito" to "Z",
            "bareLastTint" to COLOR_STATE_LIST,
            "bareLastScheme" to "I",
        ).forEach { (fieldName, fieldType) ->
            tabDrawableClass.staticFields.add(
                ImmutableField(
                    tabDrawableType,
                    fieldName,
                    fieldType,
                    staticPub,
                    null,
                    emptyList(),
                    emptySet(),
                ).toMutable(),
            )
        }

        val inflateReturnIndex = inflateInsns.indexOfLast { it.opcode == Opcode.RETURN_VOID }
        if (inflateReturnIndex != inflateInsns.lastIndex) {
            error("Expected terminal return-void in ToggleTabStackButton.onFinishInflate()")
        }
        inflateMethod.replaceInstruction(inflateReturnIndex, "nop")
        inflateMethod.addInstructionsWithLabels(
            inflateInsns.size,
            """
                iget-object v0, p0, $TOGGLE_TAB_STACK_BUTTON->$toggleDrawableFieldName:$tabDrawableType
                if-eqz v0, :bare_skip_src
                const/4 v1, 0x1
                iput-boolean v1, v0, $tabDrawableType->bareIsSource:Z
                :bare_skip_src
                return-void
            """.trimIndent(),
        )

        val updateCountMethod = tabDrawableClass.methods.firstOrNull {
            it.parameterTypes == listOf("I", "Z") && it.returnType == "V"
        } ?: error("Could not resolve TabSwitcherDrawable.updateForTabCount(IZ)V")

        if (updateCountMethod.implementation!!.registerCount < 4) {
            error("Insufficient registers in $tabDrawableType.${updateCountMethod.name}(IZ)V")
        }

        val updateCountMethodName = updateCountMethod.name
        updateCountMethod.addInstructionsWithLabels(
            0,
            """
                iget-boolean v0, p0, $tabDrawableType->bareIsSource:Z
                if-eqz v0, :bare_done

                sput p1, $tabDrawableType->bareLastTabCount:I
                sput-boolean p2, $tabDrawableType->bareLastIncognito:Z

                sget-object v0, $tabDrawableType->bareLeftDrawable:Ljava/lang/ref/WeakReference;
                if-eqz v0, :bare_done
                invoke-virtual {v0}, Ljava/lang/ref/Reference;->get()Ljava/lang/Object;
                move-result-object v0
                check-cast v0, $tabDrawableType
                if-eqz v0, :bare_done
                invoke-virtual {v0, p1, p2}, $tabDrawableType->$updateCountMethodName(IZ)V

                :bare_done
            """.trimIndent(),
        )

        // 3. Resolve HomeButton coordinator (Lie7) and hook its tint callback.
        val onTintChangedMethod = homeCoordinatorTintFingerprint.method
        val homeCoordinatorType = onTintChangedMethod.definingClass
        val homeCoordinatorClass = mutableClassDefBy(homeCoordinatorType)
        val homeButtonFieldName = homeCoordinatorClass.fields.firstOrNull { it.type == HOME_BUTTON }?.name
            ?: error("Could not resolve HomeButton field in $homeCoordinatorType")

        val tintScratchReg = if (onTintChangedMethod.implementation!!.registerCount > 4) "v0" else "p2"
        val schemeInTintHook = if (updateSchemeMethod != null) {
            "invoke-virtual {$tintScratchReg, p3}, $tabDrawableType->$updateSchemeMethod(I)V"
        } else {
            ""
        }

        onTintChangedMethod.addInstructionsWithLabels(
            0,
            """
                sput-object p1, $tabDrawableType->bareLastTint:$COLOR_STATE_LIST
                sput p3, $tabDrawableType->bareLastScheme:I
                iget-object $tintScratchReg, p0, $homeCoordinatorType->$homeButtonFieldName:$HOME_BUTTON
                invoke-virtual {$tintScratchReg}, Landroid/widget/ImageView;->getDrawable()Landroid/graphics/drawable/Drawable;
                move-result-object $tintScratchReg
                instance-of $tintScratchReg, $tintScratchReg, $tabDrawableType
                if-eqz $tintScratchReg, :bare_normal_tint

                iget-object $tintScratchReg, p0, $homeCoordinatorType->$homeButtonFieldName:$HOME_BUTTON
                invoke-virtual {$tintScratchReg}, Landroid/widget/ImageView;->getDrawable()Landroid/graphics/drawable/Drawable;
                move-result-object $tintScratchReg
                check-cast $tintScratchReg, $tabDrawableType
                if-eqz p1, :bare_skip_b
                invoke-virtual {$tintScratchReg, p1}, $tintedDrawableType->$setTintMethod($COLOR_STATE_LIST)V
                :bare_skip_b
                $schemeInTintHook
                iget-object p0, p0, $homeCoordinatorType->$homeButtonFieldName:$HOME_BUTTON
                const/4 p1, 0x0
                invoke-virtual {p0, p1}, Landroid/widget/ImageView;->setImageTintList($COLOR_STATE_LIST)V
                return-void

                :bare_normal_tint
            """.trimIndent(),
        )

        // 4. Resolve left slot controller (Ld81) and swap the static icon for live TabSwitcherDrawable when action == 1.
        val bindSlotMethod = leftSlotBindFingerprint.method
        val leftSlotType = bindSlotMethod.definingClass

        val bindImpl = bindSlotMethod.implementation!!
        val insns = bindImpl.instructions.toList()

        val coordFieldRef = insns
            .asSequence()
            .filter { it.opcode == Opcode.IGET_OBJECT }
            .map { it as TwoRegisterInstruction to (it as ReferenceInstruction).reference as FieldReference }
            .firstOrNull { (_, ref) ->
                ref.type == homeCoordinatorType ||
                    (ref.definingClass == leftSlotType && ref.type.startsWith("L") && ref.name.length <= 4)
            }

        val resolvedCoordField: FieldReference = coordFieldRef?.second
            ?: run {
                var currentType: String? = leftSlotType
                var found: FieldReference? = null
                val visited = mutableSetOf<String>()
                while (currentType != null && currentType != "Ljava/lang/Object;" && visited.add(currentType)) {
                    val cls = mutableClassDefBy(currentType)
                    val field = cls.fields.firstOrNull { it.type == homeCoordinatorType }
                    if (field != null) {
                        found = field
                        break
                    }
                    currentType = cls.superclass
                }
                found
            }
            ?: error(
                "Could not resolve HomeButton coordinator ($homeCoordinatorType) field in $leftSlotType " +
                    "(fields=${mutableClassDefBy(leftSlotType).fields.map { "${it.name}:${it.type}" }})",
            )

        val homeCoordOwnerType = resolvedCoordField.definingClass
        val homeCoordFieldName = resolvedCoordField.name
        val homeCoordActualType = resolvedCoordField.type

        val homeCoordReg = insns
            .asSequence()
            .filter { it.opcode == Opcode.IGET_OBJECT }
            .firstOrNull {
                val ref = (it as ReferenceInstruction).reference as FieldReference
                ref.definingClass == homeCoordOwnerType && ref.name == homeCoordFieldName
            }
            ?.let { (it as TwoRegisterInstruction).registerA }
            ?: error("Could not locate HomeButton coordinator register in $leftSlotType.${bindSlotMethod.name}")

        val actionInvokeIndex = insns.indexOfFirst {
            it.opcode == Opcode.INVOKE_STATIC &&
                ((it as ReferenceInstruction).reference as MethodReference).let { ref ->
                    ref.parameterTypes == listOf("I") && ref.returnType == "I"
                }
        }
        if (actionInvokeIndex < 0 || insns[actionInvokeIndex + 1].opcode != Opcode.MOVE_RESULT) {
            error("Could not locate slot action ID register in $leftSlotType.${bindSlotMethod.name}")
        }
        val actionIdReg = (insns[actionInvokeIndex + 1] as OneRegisterInstruction).registerA

        val localCount = bindImpl.registerCount - 1
        check(homeCoordReg < 16 && actionIdReg < 16 && localCount < 16) {
            "Registers out of 4-bit range in $leftSlotType.${bindSlotMethod.name} " +
                "(home=v$homeCoordReg, act=v$actionIdReg, locals=$localCount)"
        }
        val scratch = (0 until localCount.coerceAtMost(16))
            .filter { it != homeCoordReg && it != actionIdReg }
        if (scratch.size < 3) {
            error("Insufficient scratch registers in $leftSlotType.${bindSlotMethod.name}")
        }

        val rHome = "v$homeCoordReg"
        val rAct = "v$actionIdReg"
        val r1 = "v${scratch[0]}"
        val r2 = "v${scratch[1]}"
        val r3 = "v${scratch[2]}"

        val returnIndex = insns.indexOfLast { it.opcode == Opcode.RETURN_VOID }
        if (returnIndex != insns.lastIndex) {
            error("Expected terminal return-void in $leftSlotType.${bindSlotMethod.name}")
        }

        val schemeInBindHook = if (updateSchemeMethod != null) {
            """
                sget $r3, $tabDrawableType->bareLastScheme:I
                invoke-virtual {$r2, $r3}, $tabDrawableType->$updateSchemeMethod(I)V
            """.trimIndent()
        } else {
            ""
        }

        bindSlotMethod.replaceInstruction(returnIndex, "nop")
        bindSlotMethod.addInstructionsWithLabels(
            insns.size,
            """
                const/4 $r1, 0x1
                if-ne $rAct, $r1, :bare_not_tabs

                iget-object $r1, $rHome, $homeCoordinatorType->$homeButtonFieldName:$HOME_BUTTON
                invoke-virtual {$r1}, Landroid/view/View;->getContext()Landroid/content/Context;
                move-result-object $r2
                const/4 $r3, 0x3
                const/4 $rAct, 0x0
                invoke-static {$r2, $r3, $rAct}, $tabDrawableType->$createTabDrawableMethod(Landroid/content/Context;II)$tabDrawableType
                move-result-object $r2

                sget $r3, $tabDrawableType->bareLastTabCount:I
                sget-boolean $rAct, $tabDrawableType->bareLastIncognito:Z
                invoke-virtual {$r2, $r3, $rAct}, $tabDrawableType->$updateCountMethodName(IZ)V

                sget-object $r3, $tabDrawableType->bareLastTint:$COLOR_STATE_LIST
                if-eqz $r3, :bare_fallback_tint
                invoke-virtual {$r2, $r3}, $tintedDrawableType->$setTintMethod($COLOR_STATE_LIST)V
                $schemeInBindHook
                goto :bare_apply_drawable

                :bare_fallback_tint
                invoke-virtual {$r1}, Landroid/widget/ImageView;->getImageTintList()$COLOR_STATE_LIST
                move-result-object $r3
                if-eqz $r3, :bare_apply_drawable
                sput-object $r3, $tabDrawableType->bareLastTint:$COLOR_STATE_LIST
                const/4 $rAct, 0x3
                sput $rAct, $tabDrawableType->bareLastScheme:I
                invoke-virtual {$r2, $r3}, $tintedDrawableType->$setTintMethod($COLOR_STATE_LIST)V

                :bare_apply_drawable
                const/4 $r3, 0x0
                invoke-virtual {$r1, $r3}, Landroid/widget/ImageView;->setImageTintList($COLOR_STATE_LIST)V
                invoke-virtual {$r1, $r2}, Landroid/widget/ImageView;->setImageDrawable(Landroid/graphics/drawable/Drawable;)V

                new-instance $r3, Ljava/lang/ref/WeakReference;
                invoke-direct {$r3, $r2}, Ljava/lang/ref/WeakReference;-><init>(Ljava/lang/Object;)V
                sput-object $r3, $tabDrawableType->bareLeftDrawable:Ljava/lang/ref/WeakReference;
                goto :bare_end

                :bare_not_tabs
                const/4 $r1, 0x0
                sput-object $r1, $tabDrawableType->bareLeftDrawable:Ljava/lang/ref/WeakReference;
                sget-object $r1, $tabDrawableType->bareLastTint:$COLOR_STATE_LIST
                if-eqz $r1, :bare_end
                iget-object $r2, p0, $homeCoordOwnerType->$homeCoordFieldName:$homeCoordActualType
                if-eqz $r2, :bare_end
                iget-object $r2, $r2, $homeCoordinatorType->$homeButtonFieldName:$HOME_BUTTON
                if-eqz $r2, :bare_end
                invoke-virtual {$r2, $r1}, Landroid/widget/ImageView;->setImageTintList($COLOR_STATE_LIST)V

                :bare_end
                return-void
            """.trimIndent(),
        )
    }
}
 
