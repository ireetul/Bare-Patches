package app.morphe.patches.bare.incognito

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.addInstructionsWithLabels
import app.morphe.patcher.extensions.InstructionExtensions.replaceInstruction
import app.morphe.patcher.fingerprint
import app.morphe.patcher.patch.Compatibility
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.patch.classDefBy
import app.morphe.patcher.patch.mutableClassDefBy
import app.morphe.patcher.util.proxy.mutableTypes.MutableField
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference
import com.android.tools.smali.dexlib2.immutable.ImmutableField
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodImplementation
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodParameter
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction10x

private const val REAUTH_PENDING_KEY = "incognitoReauthPending"
private const val FAILED_ATTEMPTS_KEY = "Bare.Incognito.FailedAttempts"
private const val TAB_MODEL_TYPE = "Lorg/chromium/chrome/browser/tabmodel/TabModel;"
private const val PROFILE_TYPE = "Lorg/chromium/chrome/browser/profiles/Profile;"
private const val CALLBACK_INTERFACE = "Lorg/chromium/base/Callback;"

private const val FIELD_UNLOCKED = "morpheIncognitoUnlocked"
private const val SYNC_LOCK_STATE_METHOD = "morpheSyncIncognitoLockState"
private const val MARK_UNLOCKED_METHOD = "morpheMarkIncognitoUnlocked"
private const val LOCK_ON_BG_METHOD = "morpheLockIncognitoOnBackground"

// Anchors IncognitoReauthControllerImpl (Ltx7;) via onSaveInstanceState(Bundle).
private val incognitoReauthSaveStateFingerprint = fingerprint {
    returns("V")
    parameters("Landroid/os/Bundle;")
    custom { method, classDef ->
        val insns = method.implementation?.instructions ?: return@custom false
        var hasPendingKey = false
        var readsOwnBoolField = false
        var callsPutBoolean = false
        for (insn in insns) {
            when (insn.opcode) {
                Opcode.CONST_STRING, Opcode.CONST_STRING_JUMBO -> {
                    val str = ((insn as ReferenceInstruction).reference as? StringReference)?.string
                    if (str == REAUTH_PENDING_KEY) hasPendingKey = true
                }
                Opcode.IGET_BOOLEAN -> {
                    val ref = (insn as ReferenceInstruction).reference as FieldReference
                    if (ref.definingClass == classDef.type) readsOwnBoolField = true
                }
                Opcode.INVOKE_VIRTUAL -> {
                    val ref = (insn as ReferenceInstruction).reference as MethodReference
                    if ((ref.definingClass == "Landroid/os/BaseBundle;" ||
                            ref.definingClass == "Landroid/os/Bundle;") &&
                        ref.name == "putBoolean" &&
                        ref.parameterTypes == listOf("Ljava/lang/String;", "Z")
                    ) {
                        callsPutBoolean = true
                    }
                }
                else -> Unit
            }
        }
        hasPendingKey && readsOwnBoolField && callsPutBoolean
    }
}

// Anchors IncognitoReauthControllerImpl's onTabStateInitialized Callback (Lmx7;).
private val tabStateInitReauthFingerprint = fingerprint {
    returns("V")
    parameters("Ljava/lang/Object;")
    custom { method, classDef ->
        if (method.name != "onResult") return@custom false
        if (!classDef.interfaces.contains(CALLBACK_INTERFACE)) return@custom false
        val fieldTypes = classDef.instanceFields.map { it.type }.toSet()
        val insns = method.implementation?.instructions ?: return@custom false

        var callsGetModel = false
        var callsGetCount = false
        var callsBooleanValue = false
        val iputOwners = mutableSetOf<String>()
        val virtualVoidOwners = mutableSetOf<String>()

        for (insn in insns) {
            when (insn.opcode) {
                Opcode.INVOKE_VIRTUAL -> {
                    val ref = (insn as ReferenceInstruction).reference as MethodReference
                    if (ref.parameterTypes == listOf("Z") && ref.returnType == TAB_MODEL_TYPE) {
                        callsGetModel = true
                    } else if (ref.definingClass == "Ljava/lang/Boolean;" &&
                        ref.name == "booleanValue" &&
                        ref.parameterTypes.isEmpty() &&
                        ref.returnType == "Z"
                    ) {
                        callsBooleanValue = true
                    } else if (ref.parameterTypes.isEmpty() &&
                        ref.returnType == "V" &&
                        ref.definingClass in fieldTypes
                    ) {
                        virtualVoidOwners.add(ref.definingClass)
                    }
                }
                Opcode.INVOKE_INTERFACE -> {
                    val ref = (insn as ReferenceInstruction).reference as MethodReference
                    if (ref.name == "getCount" &&
                        ref.parameterTypes.isEmpty() &&
                        ref.returnType == "I"
                    ) {
                        callsGetCount = true
                    }
                }
                Opcode.IPUT_BOOLEAN -> {
                    val ref = (insn as ReferenceInstruction).reference as FieldReference
                    if (ref.definingClass in fieldTypes) {
                        iputOwners.add(ref.definingClass)
                    }
                }
                else -> Unit
            }
        }
        callsGetModel &&
            callsGetCount &&
            callsBooleanValue &&
            iputOwners.any { it in virtualVoidOwners }
    }
}

// Anchors Bare's secondary failed-attempt wipe Runnable (Lsx7;) that clears tx7.J.
private val failedWipeRunnableFingerprint = fingerprint {
    returns("V")
    parameters()
    custom { method, classDef ->
        if (method.name != "run") return@custom false
        if (!classDef.interfaces.contains("Ljava/lang/Runnable;")) return@custom false
        val ownerType = classDef.instanceFields.singleOrNull()?.type ?: return@custom false
        val insns = method.implementation?.instructions ?: return@custom false
        if (insns.count() > 25) return@custom false

        var hasStaticBool = false
        var hasStaticVoid = false
        var hasOwnerVirtualInt = false
        var hasVirtualBool = false
        var hasOwnerIputBool = false

        for (insn in insns) {
            when (insn.opcode) {
                Opcode.INVOKE_STATIC -> {
                    val ref = (insn as ReferenceInstruction).reference as MethodReference
                    if (ref.parameterTypes.isEmpty() && ref.returnType == "Z") hasStaticBool = true
                    if (ref.parameterTypes.isEmpty() && ref.returnType == "V") hasStaticVoid = true
                }
                Opcode.INVOKE_VIRTUAL -> {
                    val ref = (insn as ReferenceInstruction).reference as MethodReference
                    if (ref.definingClass == ownerType &&
                        ref.parameterTypes == listOf("I") &&
                        ref.returnType == "V"
                    ) {
                        hasOwnerVirtualInt = true
                    }
                    if (ref.parameterTypes == listOf("Z") && ref.returnType == "V") {
                        hasVirtualBool = true
                    }
                }
                Opcode.IPUT_BOOLEAN -> {
                    val ref = (insn as ReferenceInstruction).reference as FieldReference
                    if (ref.definingClass == ownerType) hasOwnerIputBool = true
                }
                else -> Unit
            }
        }
        hasStaticBool && hasStaticVoid && hasOwnerVirtualInt && hasVirtualBool && hasOwnerIputBool
    }
}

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

private fun replacePendingIputWithCall(
    method: MutableMethod,
    reauthPendingField: FieldReference,
    helperSmali: String,
) {
    val insns = method.implementation?.instructions
        ?: throw PatchException("${method.definingClass}.${method.name} has no implementation.")

    val iputIndices = insns.indices.filter { idx ->
        insns[idx].opcode == Opcode.IPUT_BOOLEAN &&
            (insns[idx] as ReferenceInstruction).reference == reauthPendingField
    }.reversed()

    if (iputIndices.isEmpty()) {
        throw PatchException(
            "iput-boolean ${reauthPendingField.toSmali()} not found in ${method.definingClass}.${method.name}.",
        )
    }

    for (idx in iputIndices) {
        val controllerReg = (insns[idx] as TwoRegisterInstruction).registerB
        method.replaceInstruction(idx, invokeStatic1(controllerReg, helperSmali))
    }
}

private fun nopPendingIput(
    method: MutableMethod,
    reauthPendingField: FieldReference,
): Boolean {
    val insns = method.implementation?.instructions ?: return false
    val iputIndices = insns.indices.filter { idx ->
        insns[idx].opcode == Opcode.IPUT_BOOLEAN &&
            (insns[idx] as ReferenceInstruction).reference == reauthPendingField
    }.reversed()
    for (idx in iputIndices) {
        method.replaceInstruction(idx, "nop")
    }
    return iputIndices.isNotEmpty()
}

@Suppress("unused")
val alwaysLockIncognitoPatch = bytecodePatch(
    name = "Always lock Incognito",
    description = "Requires screen-lock or biometric authentication even when opening a brand-new Incognito tab. Stays unlocked while Bare remains in the foreground and re-locks on app background or screen lock (requires Bare's 'Lock Incognito tabs' setting to be enabled).",
) {
    compatibleWith(
        Compatibility(
            name = "Bare Browser",
            packageName = "org.barebrowser",
        ),
    )

    execute {
        // =====================================================================
        // MODULE 1: Resolve IncognitoReauthControllerImpl, J:Z, d()V & setting
        // =====================================================================
        val saveStateMethod = incognitoReauthSaveStateFingerprint.method
        val controllerType = saveStateMethod.definingClass
        val controllerClass = mutableClassDefBy(controllerType)

        val saveStateInsns = saveStateMethod.implementation?.instructions
            ?: throw PatchException("$controllerType.${saveStateMethod.name} has no implementation.")

        val reauthPendingField = saveStateInsns.firstNotNullOfOrNull { insn ->
            if (insn.opcode == Opcode.IGET_BOOLEAN) {
                val ref = (insn as ReferenceInstruction).reference as FieldReference
                if (ref.definingClass == controllerType) ref else null
            } else {
                null
            }
        } ?: throw PatchException("mIncognitoReauthPending field not found in $controllerType.")

        val showDialogMethod = controllerClass.methods.firstOrNull { method ->
            if (method.parameterTypes.isNotEmpty() || method.returnType != "V") return@firstOrNull false
            val insns = method.implementation?.instructions ?: return@firstOrNull false
            val readsPending = insns.any { insn ->
                insn.opcode == Opcode.IGET_BOOLEAN &&
                    (insn as ReferenceInstruction).reference == reauthPendingField
            }
            val checksProfileSetting = insns.any { insn ->
                insn.opcode == Opcode.INVOKE_STATIC &&
                    ((insn as ReferenceInstruction).reference as MethodReference).let { ref ->
                        ref.parameterTypes == listOf(PROFILE_TYPE) && ref.returnType == "Z"
                    }
            }
            readsPending && checksProfileSetting
        } ?: throw PatchException("showDialogIfRequired()V not found in $controllerType.")

        val profileField = controllerClass.instanceFields.singleOrNull { it.type == PROFILE_TYPE }
        val isReauthEnabledRef = showDialogMethod.implementation?.instructions?.firstNotNullOfOrNull { insn ->
            if (insn.opcode == Opcode.INVOKE_STATIC) {
                val ref = (insn as ReferenceInstruction).reference as MethodReference
                if (ref.parameterTypes == listOf(PROFILE_TYPE) && ref.returnType == "Z") ref else null
            } else {
                null
            }
        }

        val taskVisibilityMethod = controllerClass.methods.firstOrNull { method ->
            method.parameterTypes == listOf("I", "Z") &&
                method.returnType == "V" &&
                method.implementation?.instructions?.any { insn ->
                    insn.opcode == Opcode.IPUT_BOOLEAN &&
                        (insn as ReferenceInstruction).reference == reauthPendingField
                } == true
        } ?: throw PatchException("onTaskVisibilityChanged(IZ)V not found in $controllerType.")

        // =====================================================================
        // MODULE 2: Add per-session unlock flag & synthesized state helpers
        // =====================================================================
        controllerClass.instanceFields.add(
            MutableField(
                ImmutableField(
                    controllerType,
                    FIELD_UNLOCKED,
                    "Z",
                    AccessFlags.PRIVATE.value,
                    null,
                    null,
                    null,
                ),
            ),
        )

        val unlockedFieldSmali = "$controllerType->$FIELD_UNLOCKED:Z"
        val pendingFieldSmali = reauthPendingField.toSmali()

        // Respects Bare's "Lock Incognito tabs" toggle when Profile is available.
        val profileToggleGuardBlock = if (profileField != null && isReauthEnabledRef != null) {
            """
                iget-object v0, p0, ${profileField.toSmali()}
                if-eqz v0, :sync_locked
                invoke-static { v0 }, ${isReauthEnabledRef.toSmali()}
                move-result v0
                if-nez v0, :sync_locked
                const/4 v0, 0x0
                iput-boolean v0, p0, $pendingFieldSmali
                return-void
                :sync_locked
            """.trimIndent()
        } else {
            ""
        }

        val syncLockStateHelper = MutableMethod(
            ImmutableMethod(
                controllerType,
                SYNC_LOCK_STATE_METHOD,
                listOf(ImmutableMethodParameter(controllerType, null, null)),
                "V",
                AccessFlags.PUBLIC.value or AccessFlags.STATIC.value,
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
        syncLockStateHelper.addInstructionsWithLabels(
            0,
            """
                $profileToggleGuardBlock
                iget-boolean v0, p0, $unlockedFieldSmali
                if-nez v0, :unlocked
                const/4 v0, 0x1
                iput-boolean v0, p0, $pendingFieldSmali
                return-void
                :unlocked
                const/4 v0, 0x0
                iput-boolean v0, p0, $pendingFieldSmali
            """.trimIndent(),
        )
        controllerClass.methods.add(syncLockStateHelper)

        val syncLockStateSmali = "$controllerType->$SYNC_LOCK_STATE_METHOD($controllerType)V"

        val markUnlockedHelper = MutableMethod(
            ImmutableMethod(
                controllerType,
                MARK_UNLOCKED_METHOD,
                listOf(ImmutableMethodParameter(controllerType, null, null)),
                "V",
                AccessFlags.PUBLIC.value or AccessFlags.STATIC.value,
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
        markUnlockedHelper.addInstructions(
            0,
            """
                const/4 v0, 0x1
                iput-boolean v0, p0, $unlockedFieldSmali
                const/4 v0, 0x0
                iput-boolean v0, p0, $pendingFieldSmali
            """.trimIndent(),
        )
        controllerClass.methods.add(markUnlockedHelper)

        val lockOnBgHelper = MutableMethod(
            ImmutableMethod(
                controllerType,
                LOCK_ON_BG_METHOD,
                listOf(ImmutableMethodParameter(controllerType, null, null)),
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
        lockOnBgHelper.addInstructions(
            0,
            """
                const/4 v0, 0x0
                iput-boolean v0, p0, $unlockedFieldSmali
                invoke-static { p0 }, $syncLockStateSmali
            """.trimIndent(),
        )
        controllerClass.methods.add(lockOnBgHelper)

        val markUnlockedSmali = "$controllerType->$MARK_UNLOCKED_METHOD($controllerType)V"
        val lockOnBgSmali = "$controllerType->$LOCK_ON_BG_METHOD($controllerType)V"

        // =====================================================================
        // MODULE 3: Hook showDialogIfRequired (d), tabStateInit (Lmx7),
        //           and onTaskVisibilityChanged (a)
        // =====================================================================
        showDialogMethod.addInstructions(
            0,
            invokeStatic1(showDialogMethod.thisParamRegister(), syncLockStateSmali),
        )

        val tabStateInitMethod = tabStateInitReauthFingerprint.method
        replacePendingIputWithCall(tabStateInitMethod, reauthPendingField, syncLockStateSmali)

        replacePendingIputWithCall(taskVisibilityMethod, reauthPendingField, lockOnBgSmali)

        // =====================================================================
        // MODULE 4: Hook auth success (Lnx7.a) & close all lock bypasses
        //           (didBecomeEmpty Lox7.c, failed wipe Lnx7.c & Lsx7.run)
        // =====================================================================
        var hookedAuthSuccess = false
        var patchedDidBecomeEmpty = false
        val candidateFieldTypes = controllerClass.instanceFields
            .map { it.type }
            .filter { it.startsWith("L") && !it.startsWith("Landroid/") && !it.startsWith("Ljava/") }
            .distinct()

        for (fieldType in candidateFieldTypes) {
            val candidateDef = runCatching { classDefBy(fieldType) }.getOrNull() ?: continue

            // 4a. IncognitoTabModelObserver.didBecomeEmpty() (Lox7.c): prevent clearing J.
            val didBecomeEmptyRef = candidateDef.methods.firstOrNull { m ->
                if (m.parameterTypes.isNotEmpty() || m.returnType != "V") return@firstOrNull false
                val insns = m.implementation?.instructions ?: return@firstOrNull false
                val writesPending = insns.any { insn ->
                    insn.opcode == Opcode.IPUT_BOOLEAN &&
                        (insn as ReferenceInstruction).reference == reauthPendingField
                }
                val hasAnyInvoke = insns.any { insn ->
                    insn.opcode == Opcode.INVOKE_VIRTUAL ||
                        insn.opcode == Opcode.INVOKE_VIRTUAL_RANGE ||
                        insn.opcode == Opcode.INVOKE_DIRECT ||
                        insn.opcode == Opcode.INVOKE_DIRECT_RANGE ||
                        insn.opcode == Opcode.INVOKE_STATIC ||
                        insn.opcode == Opcode.INVOKE_STATIC_RANGE ||
                        insn.opcode == Opcode.INVOKE_INTERFACE ||
                        insn.opcode == Opcode.INVOKE_INTERFACE_RANGE
                }
                writesPending && !hasAnyInvoke
            }
            if (didBecomeEmptyRef != null) {
                val observerClass = mutableClassDefBy(fieldType)
                val target = observerClass.methods.first {
                    it.name == didBecomeEmptyRef.name &&
                        it.parameterTypes == didBecomeEmptyRef.parameterTypes &&
                        it.returnType == didBecomeEmptyRef.returnType
                }
                target.addInstructions(0, "return-void")
                patchedDidBecomeEmpty = true
            }

            // 4b. IncognitoReauthCallback (Lnx7): hook auth success (a) & block wipe clear (c).
            val authSuccessRef = candidateDef.methods.firstOrNull { m ->
                if (m.parameterTypes.isNotEmpty() || m.returnType != "V") return@firstOrNull false
                val insns = m.implementation?.instructions ?: return@firstOrNull false
                val hasFailedAttemptsKey = insns.any { insn ->
                    (insn.opcode == Opcode.CONST_STRING || insn.opcode == Opcode.CONST_STRING_JUMBO) &&
                        ((insn as ReferenceInstruction).reference as? StringReference)?.string ==
                        FAILED_ATTEMPTS_KEY
                }
                val writesPending = insns.any { insn ->
                    insn.opcode == Opcode.IPUT_BOOLEAN &&
                        (insn as ReferenceInstruction).reference == reauthPendingField
                }
                hasFailedAttemptsKey && writesPending
            }
            if (authSuccessRef != null) {
                val callbackClass = mutableClassDefBy(fieldType)
                val successMethod = callbackClass.methods.first {
                    it.name == authSuccessRef.name &&
                        it.parameterTypes == authSuccessRef.parameterTypes &&
                        it.returnType == authSuccessRef.returnType
                }
                replacePendingIputWithCall(successMethod, reauthPendingField, markUnlockedSmali)
                hookedAuthSuccess = true

                for (sibling in callbackClass.methods) {
                    if (sibling == successMethod) continue
                    if (sibling.parameterTypes.isNotEmpty() || sibling.returnType != "V") continue
                    nopPendingIput(sibling, reauthPendingField)
                }
            }
        }

        if (!hookedAuthSuccess) {
            throw PatchException("IncognitoReauthCallback auth-success method not found via $controllerType.")
        }
        if (!patchedDidBecomeEmpty) {
            throw PatchException("IncognitoTabModelObserver.didBecomeEmpty() not found via $controllerType.")
        }

        // 4c. Bare's secondary failed-attempt wipe Runnable (Lsx7.run): keep J locked after wipe.
        runCatching { failedWipeRunnableFingerprint.method }.getOrNull()?.let { wipeRunnable ->
            nopPendingIput(wipeRunnable, reauthPendingField)
        }
    }
}
