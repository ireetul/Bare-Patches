package app.morphe.patches.bare.incognito

import app.morphe.patcher.fingerprint
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference

// =============================================================================
// Core Chromium / Android Types
// =============================================================================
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

// Stage 2 unobfuscated Chromium / AndroidX anchor types
internal const val BOOKMARK_ACTIVITY_TYPE = "Lorg/chromium/chrome/browser/app/bookmarks/BookmarkActivity;"
internal const val BOOKMARK_EDIT_ACTIVITY_TYPE = "Lorg/chromium/chrome/browser/app/bookmarks/BookmarkEditActivity;"
internal const val BOOKMARK_FOLDER_PICKER_ACTIVITY_TYPE = "Lorg/chromium/chrome/browser/app/bookmarks/BookmarkFolderPickerActivity;"
internal const val BOOKMARK_TOOLBAR_TYPE = "Lorg/chromium/chrome/browser/bookmarks/BookmarkToolbar;"
internal const val NIGHT_MODE_UTILS_TYPE = "Lorg/chromium/chrome/browser/night_mode/NightModeUtils;"
internal const val WINDOW_ANDROID_TYPE = "Lorg/chromium/ui/base/WindowAndroid;"
internal const val SHOPPING_SERVICE_TYPE = "Lorg/chromium/components/commerce/core/ShoppingService;"
internal const val SHARED_PREFS_MANAGER_TYPE = "Lorg/chromium/base/shared_preferences/SharedPreferencesManager;"
internal const val TOOLBAR_TYPE = "Landroidx/appcompat/widget/Toolbar;"

// =============================================================================
// Extension Classes
// =============================================================================
internal const val STORE_CLASS = "Lapp/morphe/extension/bare/bookmarks/IncognitoBookmarkStore;"
internal const val NODE_SNAPSHOT_CLASS = "Lapp/morphe/extension/bare/bookmarks/IncognitoBookmarkStore\$NodeSnapshot;"
internal const val ADD_RESULT_CLASS = "Lapp/morphe/extension/bare/bookmarks/IncognitoBookmarkStore\$AddResult;"
internal const val DELETE_RESULT_CLASS = "Lapp/morphe/extension/bare/bookmarks/IncognitoBookmarkStore\$DeleteResult;"
internal const val MOVE_RESULT_CLASS = "Lapp/morphe/extension/bare/bookmarks/IncognitoBookmarkStore\$MoveResult;"
internal const val VAULT_STATE_CLASS = "Lapp/morphe/extension/bare/bookmarks/IncognitoVaultState;"
internal const val VAULT_MENU_HELPER_CLASS = "Lapp/morphe/extension/bare/bookmarks/IncognitoVaultMenuHelper;"
internal const val VAULT_SAF_HANDLER_CLASS = "Lapp/morphe/extension/bare/bookmarks/IncognitoVaultSafHandler;"
internal const val VAULT_NORMAL_IMPORT_RUNNABLE_CLASS = "Lapp/morphe/extension/bare/bookmarks/IncognitoVaultNormalImportRunnable;"
internal const val VAULT_BRIDGE_CLASS = "Lapp/morphe/extension/bare/bookmarks/IncognitoVaultBridge;"

private fun Instruction.constStringOrNull(): String? =
    if (opcode == Opcode.CONST_STRING || opcode == Opcode.CONST_STRING_JUMBO) {
        ((this as ReferenceInstruction).reference as? StringReference)?.string
    } else {
        null
    }

// =============================================================================
// Stage 1 Fingerprints (Shared with Stage 2)
// =============================================================================

// Anchors Luw1.l(PropertyModel, I)V — resolves BookmarkBridge.t() (1st call) and r() (2nd call),
// and serves as the Stage 2 hook site for inlined addFolder (LJ/N.OIJOO).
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
                    if (insn.constStringOrNull() == "AndroidDesktopBookmarkPopup") {
                        hasDesktopPopupFlag = true
                    }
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

// =============================================================================
// Stage 2 Fingerprints
// =============================================================================

// Anchors Lsqd.g(Profile, Z)Z — Bare's native Incognito FLAG_SECURE policy evaluator.
internal val incognitoScreenshotPolicyFingerprint = fingerprint {
    returns("Z")
    parameters(PROFILE_TYPE_BM, "Z")
    custom { method, _ ->
        if ((method.accessFlags and AccessFlags.STATIC.value) == 0) return@custom false
        val insns = method.implementation?.instructions ?: return@custom false
        insns.any { it.constStringOrNull() == "Bare.Incognito.BlockScreenshots" }
    }
}

// Anchors Lp32.c(Context, Profile, BookmarkId[])V — also anchors Lp32 class for Lp32.a and Lp32.b.
internal val bookmarkOpenerFolderPickerFingerprint = fingerprint {
    returns("V")
    parameters("Landroid/content/Context;", PROFILE_TYPE_BM, "[$BOOKMARK_ID_TYPE")
    custom { method, _ ->
        if ((method.accessFlags and AccessFlags.STATIC.value) == 0) return@custom false
        val insns = method.implementation?.instructions ?: return@custom false
        insns.any { it.constStringOrNull() == "BookmarkFolderPickerActivity.BookmarkIds" }
    }
}

// Anchors Ld52.apply(Object)Object — BookmarkToolbar overflow/menu handler, SAF launcher,
// and anchor for resolving Ln12.a (SAF callback), Lcve.a (Snackbar factory), Love.k, and menu IDs.
internal val bookmarkToolbarMenuHandlerFingerprint = fingerprint {
    returns("Ljava/lang/Object;")
    parameters("Ljava/lang/Object;")
    custom { method, classDef ->
        if (method.name != "apply") return@custom false
        if (!classDef.interfaces.contains("Ljava/util/function/Function;")) return@custom false
        val insns = method.implementation?.instructions ?: return@custom false
        var hasOpenDocument = false
        var hasCreateDocument = false
        for (insn in insns) {
            when (insn.constStringOrNull()) {
                "android.intent.action.OPEN_DOCUMENT" -> hasOpenDocument = true
                "android.intent.action.CREATE_DOCUMENT" -> hasCreateDocument = true
            }
        }
        hasOpenDocument && hasCreateDocument
    }
}

// Anchors Le32.a(...)V — Bookmark row 3-dot popup menu handler (Edit / Move / Show in folder).
internal val bookmarkRowMoreMenuHandlerFingerprint = fingerprint {
    returns("V")
    custom { method, _ ->
        if ((method.accessFlags and AccessFlags.STATIC.value) != 0) return@custom false
        if (!method.parameterTypes.contains(PROPERTY_MODEL_TYPE)) return@custom false
        val insns = method.implementation?.instructions ?: return@custom false
        var hasSelectFromMenu = false
        var hasMoveToFolder = false
        var hasShowInFolder = false
        for (insn in insns) {
            when (insn.constStringOrNull()) {
                "Android.BookmarkPage.SelectFromMenu" -> hasSelectFromMenu = true
                "MobileBookmarkManagerMoveToFolder" -> hasMoveToFolder = true
                "MobileBookmarkManagerShowInFolder" -> hasShowInFolder = true
            }
        }
        hasSelectFromMenu && hasMoveToFolder && hasShowInFolder
    }
}

// Anchors Ld12.run()V — BookmarkFolderPickerActivity "Move here" action (inlined LJ/N.VIJOO + pref write).
internal val folderPickerActionRunnableFingerprint = fingerprint {
    returns("V")
    parameters()
    custom { method, classDef ->
        if (method.name != "run") return@custom false
        if (!classDef.interfaces.contains("Ljava/lang/Runnable;")) return@custom false
        val insns = method.implementation?.instructions ?: return@custom false
        var hasLastUsedParentPref = false
        var hasCreateFolderMetric = false
        var readsBridgeLong = false
        for (insn in insns) {
            when (insn.opcode) {
                Opcode.CONST_STRING, Opcode.CONST_STRING_JUMBO -> {
                    when (insn.constStringOrNull()) {
                        "enhanced_bookmark_last_used_parent_folder" -> hasLastUsedParentPref = true
                        "BookmarkFolderPicker.CreateNewFolderOpened" -> hasCreateFolderMetric = true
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
        hasLastUsedParentPref && hasCreateFolderMetric && readsBridgeLong
    }
}

// Anchors Lw52.a(BookmarkModel, BookmarkId)I — inlined recursive folder bookmark count (LJ/N.IJO / IIJJ).
internal val folderTotalBookmarkCountFingerprint = fingerprint {
    returns("I")
    parameters(BOOKMARK_MODEL_TYPE, BOOKMARK_ID_TYPE)
    custom { method, _ ->
        if ((method.accessFlags and AccessFlags.STATIC.value) == 0) return@custom false
        val insns = method.implementation?.instructions ?: return@custom false
        var readsBridgeLong = false
        var jniIntCalls = 0
        for (insn in insns) {
            when (insn.opcode) {
                Opcode.IGET_WIDE -> {
                    val ref = (insn as ReferenceInstruction).reference as FieldReference
                    if (ref.definingClass == BOOKMARK_BRIDGE_TYPE && ref.type == "J") {
                        readsBridgeLong = true
                    }
                }
                Opcode.INVOKE_STATIC, Opcode.INVOKE_STATIC_RANGE -> {
                    val ref = (insn as ReferenceInstruction).reference as MethodReference
                    if (ref.definingClass == "LJ/N;" && ref.returnType == "I") {
                        jniIntCalls++
                    }
                }
                else -> Unit
            }
        }
        readsBridgeLong && jniIntCalls >= 2
    }
}

// Anchors Lb42.run()V — desktop bookmark save-popup action runnable (inlined title edit LJ/N.VIJJO).
internal val desktopBookmarkPopupActionFingerprint = fingerprint {
    returns("V")
    parameters()
    custom { method, classDef ->
        if (method.name != "run") return@custom false
        if (!classDef.interfaces.contains("Ljava/lang/Runnable;")) return@custom false
        val insns = method.implementation?.instructions ?: return@custom false
        var callsBridgeDelete = false
        var callsEditOpener = false
        var readsBridgeLong = false
        var callsJniVoid = false
        for (insn in insns) {
            when (insn.opcode) {
                Opcode.INVOKE_VIRTUAL -> {
                    val ref = (insn as ReferenceInstruction).reference as MethodReference
                    if (ref.definingClass == BOOKMARK_BRIDGE_TYPE &&
                        ref.parameterTypes == listOf(BOOKMARK_ID_TYPE) &&
                        ref.returnType == "V"
                    ) {
                        callsBridgeDelete = true
                    }
                }
                Opcode.IGET_WIDE -> {
                    val ref = (insn as ReferenceInstruction).reference as FieldReference
                    if (ref.definingClass == BOOKMARK_BRIDGE_TYPE && ref.type == "J") {
                        readsBridgeLong = true
                    }
                }
                Opcode.INVOKE_STATIC, Opcode.INVOKE_STATIC_RANGE -> {
                    val ref = (insn as ReferenceInstruction).reference as MethodReference
                    if (ref.definingClass == "LJ/N;" && ref.returnType == "V") {
                        callsJniVoid = true
                    } else if (ref.returnType == "V" &&
                        ref.parameterTypes == listOf("Landroid/content/Context;", PROFILE_TYPE_BM, BOOKMARK_ID_TYPE)
                    ) {
                        callsEditOpener = true
                    }
                }
                else -> Unit
            }
        }
        callsBridgeDelete && callsEditOpener && readsBridgeLong && callsJniVoid
    }
}

// Anchors Lv52.e(BookmarkModel, BookmarkId)Z — resolves BookmarkItem.g (isManaged:Z) dynamically.
internal val canAddBookmarkToParentFingerprint = fingerprint {
    returns("Z")
    parameters(BOOKMARK_MODEL_TYPE, BOOKMARK_ID_TYPE)
    custom { method, _ ->
        if ((method.accessFlags and AccessFlags.STATIC.value) == 0) return@custom false
        val insns = method.implementation?.instructions ?: return@custom false
        var callsBridgeGetById = false
        var callsBridgeNoArgId = false
        var readsItemBool = false
        var readsBridgeLong = false
        var callsJniObj = false
        for (insn in insns) {
            when (insn.opcode) {
                Opcode.INVOKE_VIRTUAL -> {
                    val ref = (insn as ReferenceInstruction).reference as MethodReference
                    if (ref.definingClass == BOOKMARK_BRIDGE_TYPE) {
                        if (ref.parameterTypes == listOf(BOOKMARK_ID_TYPE) && ref.returnType == BOOKMARK_ITEM_TYPE) {
                            callsBridgeGetById = true
                        } else if (ref.parameterTypes.isEmpty() && ref.returnType == BOOKMARK_ID_TYPE) {
                            callsBridgeNoArgId = true
                        }
                    }
                }
                Opcode.IGET_BOOLEAN -> {
                    val ref = (insn as ReferenceInstruction).reference as FieldReference
                    if (ref.definingClass == BOOKMARK_ITEM_TYPE && ref.type == "Z") {
                        readsItemBool = true
                    }
                }
                Opcode.IGET_WIDE -> {
                    val ref = (insn as ReferenceInstruction).reference as FieldReference
                    if (ref.definingClass == BOOKMARK_BRIDGE_TYPE && ref.type == "J") {
                        readsBridgeLong = true
                    }
                }
                Opcode.INVOKE_STATIC, Opcode.INVOKE_STATIC_RANGE -> {
                    val ref = (insn as ReferenceInstruction).reference as MethodReference
                    if (ref.definingClass == "LJ/N;" && ref.returnType == "Ljava/lang/Object;") {
                        callsJniObj = true
                    }
                }
                else -> Unit
            }
        }
        callsBridgeGetById && callsBridgeNoArgId && readsItemBool && readsBridgeLong && callsJniObj
    }
}
