package app.morphe.patches.quickdic

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod.Companion.toMutable
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.builder.MutableMethodImplementation
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodParameter

private const val QUICKDIC_PACKAGE = "de.reimardoeffinger.quickdic"
private const val DICTIONARY_ACTIVITY = "Lcom/hughes/android/dictionary/DictionaryActivity;"
private const val HELPER_METHOD_NAME = "patch_applyImmersiveMode"

@Suppress("unused")
val immersiveModePatch = bytecodePatch(
    name = "Enable immersive mode",
    description = "Hides the status and navigation bars across all QuickDic screens using sticky immersive mode.",
) {
    compatibleWith(QUICKDIC_PACKAGE)

    execute {
        val dictionaryActivity = classDefBy(DICTIONARY_ACTIVITY)
        val baseClassType = dictionaryActivity.superclass
            ?: throw PatchException("Could not resolve superclass of $DICTIONARY_ACTIVITY")

        val baseClass = mutableClassDefBy(baseClassType)
        val baseSuperType = baseClass.superclass ?: "Landroid/app/Activity;"

        val helperMethod = ImmutableMethod(
            baseClassType,
            HELPER_METHOD_NAME,
            listOf(
                ImmutableMethodParameter("Landroid/app/Activity;", null, null),
                ImmutableMethodParameter("Z", null, null),
            ),
            "V",
            AccessFlags.PRIVATE.value or AccessFlags.STATIC.value,
            null,
            null,
            MutableMethodImplementation(5),
        ).toMutable().apply {
            addInstructions(
                0,
                """
                    if-eqz p1, :done

                    invoke-virtual {p0}, Landroid/app/Activity;->getWindow()Landroid/view/Window;
                    move-result-object v0
                    if-eqz v0, :done

                    sget v1, Landroid/os/Build${'$'}VERSION;->SDK_INT:I
                    const/16 v2, 0x1e
                    if-lt v1, v2, :legacy

                    invoke-virtual {v0}, Landroid/view/Window;->getInsetsController()Landroid/view/WindowInsetsController;
                    move-result-object v1
                    if-eqz v1, :done

                    const/4 v2, 0x2
                    invoke-interface {v1, v2}, Landroid/view/WindowInsetsController;->setSystemBarsBehavior(I)V
                    invoke-static {}, Landroid/view/WindowInsets${'$'}Type;->systemBars()I
                    move-result v2
                    invoke-interface {v1, v2}, Landroid/view/WindowInsetsController;->hide(I)V
                    return-void

                    :legacy
                    invoke-virtual {v0}, Landroid/view/Window;->getDecorView()Landroid/view/View;
                    move-result-object v0
                    if-eqz v0, :done

                    const/16 v1, 0x1706
                    invoke-virtual {v0, v1}, Landroid/view/View;->setSystemUiVisibility(I)V

                    :done
                    return-void
                """.trimIndent(),
            )
        }
        baseClass.methods.add(helperMethod)

        val existingOnFocus = baseClass.methods.firstOrNull {
            it.name == "onWindowFocusChanged" &&
                it.parameterTypes.size == 1 &&
                it.parameterTypes.first().toString() == "Z" &&
                it.returnType == "V"
        }

        if (existingOnFocus != null) {
            val instructions = existingOnFocus.implementation?.instructions
                ?: throw PatchException("onWindowFocusChanged in $baseClassType has no implementation")

            val returnIndices = instructions.indices
                .filter { instructions[it].opcode == Opcode.RETURN_VOID }

            if (returnIndices.isEmpty()) {
                throw PatchException("No return-void instruction found in $baseClassType->onWindowFocusChanged")
            }

            returnIndices.asReversed().forEach { returnIndex ->
                existingOnFocus.addInstructions(
                    returnIndex,
                    "invoke-static/range {p0 .. p1}, $baseClassType->$HELPER_METHOD_NAME(Landroid/app/Activity;Z)V",
                )
            }
        } else {
            val onFocusMethod = ImmutableMethod(
                baseClassType,
                "onWindowFocusChanged",
                listOf(ImmutableMethodParameter("Z", null, null)),
                "V",
                AccessFlags.PUBLIC.value,
                null,
                null,
                MutableMethodImplementation(2),
            ).toMutable().apply {
                addInstructions(
                    0,
                    """
                        invoke-super {p0, p1}, $baseSuperType->onWindowFocusChanged(Z)V
                        invoke-static {p0, p1}, $baseClassType->$HELPER_METHOD_NAME(Landroid/app/Activity;Z)V
                        return-void
                    """.trimIndent(),
                )
            }
            baseClass.methods.add(onFocusMethod)
        }
    }
}
