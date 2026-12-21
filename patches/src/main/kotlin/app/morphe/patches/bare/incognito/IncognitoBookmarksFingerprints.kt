package app.morphe.patches.bare.incognito

import app.morphe.patcher.fingerprint
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference

internal const val BOOKMARK_BRIDGE_TYPE = "Lorg/chromium/chrome/browser/bookmarks/BookmarkBridge;"
internal const val BOOKMARK_MODEL_TYPE = "Lorg/chromium/chrome/browser/bookmarks/BookmarkModel;"
internal const val BOOKMARK_ID_TYPE = "Lorg/chromium/components/bookmarks/BookmarkId;"
internal const val BOOKMARK_ITEM_TYPE = "Lorg/chromium/components/bookmarks/BookmarkItem;"
internal const val BOOKMARK_TEXT_INPUT_TYPE = "Lorg/chromium/chrome/browser/bookmarks/BookmarkTextInputLayout;"
internal const val PROFILE_TYPE_BM = "Lorg/chromium/chrome/browser/profiles/Profile;"
internal const val OTR_PROFILE_ID_TYPE = "Lorg/chromium/chrome/browser/profiles/OtrProfileId;"
internal const val GURL_TYPE = "Lorg/chromium/url/GURL;"
internal const val TAB_TYPE = "Lorg/chromium/chrome/browser/tab/Tab;"
internal const val PATH_UTILS_TYPE = "Lorg/chromium/base/PathUtils;"
internal const val PROPERTY_MODEL_TYPE = "Lorg/chromium/ui/modelutil/PropertyModel;"

internal const val STORE_CLASS = "Lapp/morphe/extension/bare/bookmarks/IncognitoBookmarkStore;"
internal const val NODE_SNAPSHOT_CLASS = "Lapp/morphe/extension/bare/bookmarks/IncognitoBookmarkStore\$NodeSnapshot;"
internal const val ADD_RESULT_CLASS = "Lapp/morphe/extension/bare/bookmarks/IncognitoBookmarkStore\$AddResult;"
internal const val DELETE_RESULT_CLASS = "Lapp/morphe/extension/bare/bookmarks/IncognitoBookmarkStore\$DeleteResult;"
internal const val MOVE_RESULT_CLASS = "Lapp/morphe/extension/bare/bookmarks/IncognitoBookmarkStore\$MoveResult;"
internal const val VAULT_STATE_CLASS = "Lapp/morphe/extension/bare/bookmarks/IncognitoVaultState;"

// Anchors Luw1.l(PropertyModel, I)V — resolves BookmarkBridge.t() (1st call) and r() (2nd call),
// and serves as the Stage 2 hook site for inlined addFolder.
internal val addFolderDialogControllerFingerprint = fingerprint {
    returns("V")
    parameters(PROPERTY_MODEL_TYPE, "I")
    custom { method, _ ->
        val insns = method.implementation?.instructions ?: return@custom false
        var callsBookmarkTextInputString = false
        var bridgeNoArgIdCalls = 0
        var readsBridgeLong = false
        for (insn in insns) {
            when (insn.opcode) {
                Opcode.INVOKE_VIRTUAL -> {
                    val ref = (insn as ReferenceInstruction).reference as MethodReference
                    if (ref.definingClass == BOOKMARK_TEXT_INPUT_TYPE &&
                        ref.parameterTypes.isEmpty() &&
                        ref.returnType == "Ljava/lang/String;"
                    ) {
                        callsBookmarkTextInputString = true
                    } else if (ref.definingClass == BOOKMARK_BRIDGE_TYPE &&
                        ref.parameterTypes.isEmpty() &&
                        ref.returnType == BOOKMARK_ID_TYPE
                    ) {
                        bridgeNoArgIdCalls++
                    }
                }
                Opcode.IGET_WIDE -> {
                    val ref = (insn as ReferenceInstruction).reference as FieldReference
                    if (ref.definingClass == BOOKMARK_BRIDGE_TYPE && ref.type == "J") {
                        readsBridgeLong = true
                    }
                }
                else -> Unit
            }
        }
        callsBookmarkTextInputString && bridgeNoArgIdCalls >= 2 && readsBridgeLong
    }
}

// Anchors Lllf.run()V — resolves BookmarkBridge.m() (getDefaultBookmarkFolder) cleanly without JNI IDs.
internal val tabBookmarkRunnableFingerprint = fingerprint {
    returns("V")
    parameters()
    custom { method, classDef ->
        if (method.name != "run") return@custom false
        if (!classDef.interfaces.contains("Ljava/lang/Runnable;")) return@custom false
        val insns = method.implementation?.instructions ?: return@custom false
        var hasDesktopPopupFlag = false
        var callsTabIsClosing = false
        var callsBridgeDefaultFolder = false
        for (insn in insns) {
            when (insn.opcode) {
                Opcode.CONST_STRING, Opcode.CONST_STRING_JUMBO -> {
                    val str = ((insn as ReferenceInstruction).reference as? StringReference)?.string
                    if (str == "AndroidDesktopBookmarkPopup") hasDesktopPopupFlag = true
                }
                Opcode.INVOKE_INTERFACE -> {
                    val ref = (insn as ReferenceInstruction).reference as MethodReference
                    if (ref.definingClass == TAB_TYPE && ref.name == "isClosing") {
                        callsTabIsClosing = true
                    }
                }
                Opcode.INVOKE_VIRTUAL -> {
                    val ref = (insn as ReferenceInstruction).reference as MethodReference
                    if (ref.definingClass == BOOKMARK_BRIDGE_TYPE &&
                        ref.parameterTypes.isEmpty() &&
                        ref.returnType == BOOKMARK_ID_TYPE
                    ) {
                        callsBridgeDefaultFolder = true
                    }
                }
                else -> Unit
            }
        }
        hasDesktopPopupFlag && callsTabIsClosing && callsBridgeDefaultFolder
    }
}
