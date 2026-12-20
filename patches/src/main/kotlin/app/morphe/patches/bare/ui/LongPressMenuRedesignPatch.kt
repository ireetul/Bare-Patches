package app.morphe.patches.bare.contextmenu

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.Compatibility
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.patch.mutableClassDefBy
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodImplementation
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodParameter
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction10x

private const val CONTEXT_MENU_HELPER =
    "Lorg/chromium/chrome/browser/contextmenu/ContextMenuHelper;"
private const val CONTEXT_MENU_PARAMS =
    "Lorg/chromium/components/embedder_support/contextmenu/ContextMenuParams;"
private const val RENDER_FRAME_HOST =
    "Lorg/chromium/content_public/browser/RenderFrameHost;"
private const val ANDROID_VIEW =
    "Landroid/view/View;"

private const val ORIG_DISPLAY_MENU_METHOD = "morpheOrigDisplayContextMenu"

private fun MethodReference.toSmali() =
    "$definingClass->$name(${parameterTypes.joinToString("")})$returnType"

@Suppress("unused")
val nonBlockingContextMenuPatch = bytecodePatch(
    name = "Non-blocking context menu (Sanity Test)",
    description = "Dry-run test: suppresses Chromium's context menu dialog to verify website long-press gestures (e.g. YouTube Shorts 2x speed) stay uninterrupted.",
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

        // 1. Anchor on @CalledByNative showContextMenu(...) to dynamically resolve displayMenu (b).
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

        // 2. Dynamically resolve Bare's static ContextMenuParams cleanup helper (a).
        val cleanupMethod = helperClass.methods.firstOrNull { method ->
            (method.accessFlags and AccessFlags.STATIC.value) != 0 &&
                method.parameterTypes == listOf(CONTEXT_MENU_PARAMS) &&
                method.returnType == "V"
        }

        // 3. Move original displayMenu (b) to morpheOrigDisplayContextMenu and wrap it.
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
                    6, // 1 local (v0) + 5 params (p0=this, p1=params, p2=rfh, p3=view, p4=topMargin)
                    listOf(ImmutableInstruction10x(Opcode.RETURN_VOID)),
                    null,
                    null,
                ),
            ),
        )

        if (cleanupMethod != null) {
            wrapperMethod.addInstructions(
                0,
                "invoke-static { p1 }, ${cleanupMethod.toSmali()}",
            )
        }

        helperClass.methods.remove(displayMenuMethod)
        helperClass.methods.add(origCopyMethod)
        helperClass.methods.add(wrapperMethod)
    }
}
