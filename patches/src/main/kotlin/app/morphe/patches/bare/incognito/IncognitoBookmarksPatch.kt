package app.morphe.patches.bare.incognito

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.addInstructionsWithLabels
import app.morphe.patcher.extensions.InstructionExtensions.removeInstruction
import app.morphe.patcher.extensions.InstructionExtensions.replaceInstruction
import app.morphe.patcher.patch.BytecodePatchContext
import app.morphe.patcher.patch.Compatibility
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.patch.classDefBy
import app.morphe.patcher.patch.mutableClassDefBy
import app.morphe.patcher.util.proxy.mutableTypes.MutableClass
import app.morphe.patcher.util.proxy.mutableTypes.MutableField
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import app.morphe.patcher.util.smali.ExternalLabel
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.iface.instruction.NarrowLiteralInstruction
import com.android.tools.smali.dexlib2.iface.instruction.OffsetInstruction
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.RegisterRangeInstruction
import com.android.tools.smali.dexlib2.iface.instruction.SwitchPayload
import com.android.tools.smali.dexlib2.iface.instruction.ThreeRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference
import com.android.tools.smali.dexlib2.iface.reference.TypeReference
import com.android.tools.smali.dexlib2.immutable.ImmutableField
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodImplementation
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodParameter
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction10x

private const val FIELD_IS_VAULT = "morpheIsIncognitoVault"
private const val FIELD_VAULT_SINGLETON = "morpheVaultInstance"

private const val M_IS_PRIMARY_INCOGNITO = "morpheIsPrimaryIncognito"
private const val M_GET_OR_CREATE_VAULT = "morpheGetOrCreateVault"
private const val M_BUILD_BOOKMARK_ITEM = "morpheBuildBookmarkItem"
private const val M_LONG_ARRAY_TO_ID_LIST = "morpheLongArrayToBookmarkIdList"
private const val M_MAKE_ID = "morpheVaultMakeId"
private const val M_VAULT_ADD_BOOKMARK = "morpheVaultAddBookmark"
private const val M_VAULT_ADD_FOLDER = "morpheVaultAddFolder"
private const val M_VAULT_ADD_FOLDER_IF_VAULT = "morpheVaultAddFolderIfVault"
private const val M_VAULT_DELETE_BOOKMARK = "morpheVaultDeleteBookmark"
private const val M_VAULT_DELETE_BOOKMARKS = "morpheVaultDeleteBookmarks"
private const val M_VAULT_EXISTS = "morpheVaultExists"
private const val M_VAULT_GET_BY_ID = "morpheVaultGetById"
private const val M_VAULT_GET_CHILD_COUNT = "morpheVaultGetChildCount"
private const val M_VAULT_GET_CHILD_IDS = "morpheVaultGetChildIds"
private const val M_VAULT_GET_TOP_LEVEL = "morpheVaultGetTopLevelFolders"
private const val M_VAULT_GET_ID_FOR_TAB = "morpheVaultGetBookmarkIdForTab"
private const val M_VAULT_SET_TITLE = "morpheVaultSetTitle"
private const val M_VAULT_SET_URL = "morpheVaultSetUrl"
private const val M_VAULT_MOVE = "morpheVaultMoveBookmark"
private const val M_VAULT_REORDER = "morpheVaultReorderChildren"
private const val M_VAULT_SEARCH = "morpheVaultSearch"
private const val M_VAULT_SEARCH_IF_VAULT = "morpheVaultSearchIfVault"
private const val M_VAULT_TOTAL_COUNT = "morpheVaultGetTotalBookmarkCount"
private const val M_IMPORT_NORMAL_RECURSIVE = "morpheImportNormalFolderRecursive"
private const val M_IMPORT_FROM_NORMAL = "morpheImportFromNormalModel"
private const val M_PREPARE_LAUNCH = "morphePrepareLaunch"
private const val M_ON_VAULT_ACTIVITY_CREATED = "morpheOnVaultActivityCreated"
private const val M_READ_LAST_USED_URL = "morpheReadLastUsedUrl"
private const val M_OVERRIDE_ROOT_TITLE = "morpheVaultOverrideRootTitle"
private const val M_MARK_SAF_FROM_CALLBACK = "morpheMarkAwaitingSafFromCallback"
private const val M_CLEAR_SAF_IF_FAILED = "morpheClearSafIfFailed"
private const val M_TRY_HANDLE_NORMAL_IMPORT = "morpheTryHandleNormalImportMenu"
private const val M_GET_ROW_MENU_PROFILE = "morpheGetRowMenuProfile"

private val JNI_SEARCH_SUFFIX = listOf("J", "Ljava/lang/Object;", "Ljava/lang/Object;", "Ljava/lang/Object;")
private val JNI_MOVE_REORDER_SUFFIX = listOf("J", "Ljava/lang/Object;", "Ljava/lang/Object;")

private fun FieldReference.toSmali() = "$definingClass->$name:$type"

private fun MethodReference.toSmali() =
    "$definingClass->$name(${parameterTypes.joinToString("")})$returnType"

private fun MethodReference.isJniVoidWithSuffix(
    suffix: List<String>,
    minLeadingInts: Int,
    maxLeadingInts: Int,
): Boolean {
    if (definingClass != "LJ/N;" || returnType != "V") return false
    val params = parameterTypes.map { it.toString() }
    val leadingCount = params.size - suffix.size
    if (leadingCount !in minLeadingInts..maxLeadingInts) return false
    return params.take(leadingCount).all { it == "I" } && params.drop(leadingCount) == suffix
}

private fun BytecodePatchContext.findClassDefOrNull(type: String): ClassDef? {
    if (!type.startsWith("L") ||
        type.startsWith("Ljava/") ||
        type.startsWith("Ljavax/") ||
        type.startsWith("Landroid/") ||
        type.startsWith("Ldalvik/")
    ) {
        return null
    }
    return runCatching { classDefBy(type) }.getOrNull()
}

private fun BytecodePatchContext.implementsOrIsType(type: String, targetType: String): Boolean {
    if (type == targetType) return true
    val visited = mutableSetOf<String>()
    val queue = ArrayDeque<String>()
    queue.add(type)
    while (queue.isNotEmpty()) {
        val cur = queue.removeFirst()
        if (!visited.add(cur)) continue
        if (cur == targetType) return true
        val cd = findClassDefOrNull(cur) ?: continue
        cd.superclass?.let { if (it != "Ljava/lang/Object;") queue.add(it) }
        for (iface in cd.interfaces) {
            if (iface == targetType) return true
            queue.add(iface)
        }
    }
    return false
}

private fun findToolbarGetMenuFromInflate(classDef: ClassDef): MethodReference? {
    for (m in classDef.methods) {
        val insns = m.implementation?.instructions?.toList() ?: continue
        for (i in insns.indices) {
            val insn = insns[i]
            if (!insn.isInvokeOpcode()) continue
            val ref = (insn as ReferenceInstruction).reference as MethodReference
            if (ref.name == "inflate" &&
                ref.parameterTypes == listOf("I", "Landroid/view/Menu;") &&
                ref.returnType == "V"
            ) {
                val menuReg = insn.invokeArgWords().last()
                for (j in i - 1 downTo maxOf(0, i - 10)) {
                    val prev = insns[j]
                    if (prev.opcode == Opcode.MOVE_RESULT_OBJECT &&
                        (prev as OneRegisterInstruction).registerA == menuReg &&
                        j > 0 &&
                        insns[j - 1].isInvokeOpcode()
                    ) {
                        val getterRef = (insns[j - 1] as ReferenceInstruction).reference as MethodReference
                        if (getterRef.parameterTypes.isEmpty() && getterRef.returnType.startsWith("L")) {
                            return getterRef
                        }
                    }
                    if (prev.isControlFlowBarrier()) break
                }
            }
        }
    }
    return null
}

private fun findAllocatedCtor(insns: List<Instruction>, targetType: String): MethodReference? {
    for (i in insns.indices) {
        if (insns[i].opcode != Opcode.NEW_INSTANCE) continue
        val createdType = ((insns[i] as ReferenceInstruction).reference as TypeReference).type
        if (createdType != targetType) continue
        val destReg = (insns[i] as OneRegisterInstruction).registerA
        val limit = minOf(i + 6, insns.size)
        for (j in i + 1 until limit) {
            val op = insns[j].opcode
            if (op != Opcode.INVOKE_DIRECT && op != Opcode.INVOKE_DIRECT_RANGE) continue
            val receiverReg = if (op == Opcode.INVOKE_DIRECT) {
                (insns[j] as FiveRegisterInstruction).registerC
            } else {
                (insns[j] as RegisterRangeInstruction).startRegister
            }
            if (receiverReg != destReg) continue
            val ref = (insns[j] as ReferenceInstruction).reference as MethodReference
            if (ref.name == "<init>" && ref.parameterTypes.isEmpty()) return ref
        }
    }
    return null
}

private fun MutableClass.addSyntheticStaticMethod(
    name: String,
    paramTypes: List<String>,
    returnType: String,
    registerCount: Int,
    bodySmali: String,
    accessFlags: Int = AccessFlags.PUBLIC.value or AccessFlags.STATIC.value,
): String {
    val method = MutableMethod(
        ImmutableMethod(
            type,
            name,
            paramTypes.map { ImmutableMethodParameter(it, null, null) },
            returnType,
            accessFlags,
            null,
            null,
            ImmutableMethodImplementation(
                registerCount,
                listOf(ImmutableInstruction10x(Opcode.NOP)),
                null,
                null,
            ),
        ),
    )
    method.addInstructionsWithLabels(0, bodySmali.trimIndent())
    val lastIdx = method.implementation!!.instructions.size - 1
    method.removeInstruction(lastIdx)
    methods.add(method)
    return "$type->$name(${paramTypes.joinToString("")})$returnType"
}

private fun Method.isStatic(): Boolean = (accessFlags and AccessFlags.STATIC.value) != 0

private fun Method.paramWordCount(): Int =
    (if (isStatic()) 0 else 1) + parameterTypes.sumOf { if (it == "J" || it == "D") 2 else 1 }

private fun Method.thisReg(): Int {
    if (isStatic()) throw PatchException("Static method $name has no 'this' register.")
    val impl = implementation ?: throw PatchException("Method $name has no implementation.")
    return impl.registerCount - paramWordCount()
}

private fun Method.paramRegAt(paramIndex: Int): Int {
    val impl = implementation ?: throw PatchException("Method $name has no implementation.")
    val base = impl.registerCount - paramWordCount()
    val offset = (if (isStatic()) 0 else 1) +
        parameterTypes.take(paramIndex).sumOf { if (it == "J" || it == "D") 2 else 1 }
    return base + offset
}

private fun Instruction.constStringOrNull(): String? =
    if (opcode == Opcode.CONST_STRING || opcode == Opcode.CONST_STRING_JUMBO) {
        ((this as ReferenceInstruction).reference as? StringReference)?.string
    } else {
        null
    }

private fun Instruction.invokeArgWords(): List<Int> = when (this) {
    is FiveRegisterInstruction ->
        listOf(registerC, registerD, registerE, registerF, registerG).take(registerCount)
    is RegisterRangeInstruction ->
        (startRegister until startRegister + registerCount).toList()
    else -> throw PatchException("Unexpected invoke instruction format: $opcode")
}

private fun Instruction.isInvokeOpcode(): Boolean = when (opcode) {
    Opcode.INVOKE_VIRTUAL,
    Opcode.INVOKE_SUPER,
    Opcode.INVOKE_DIRECT,
    Opcode.INVOKE_STATIC,
    Opcode.INVOKE_INTERFACE,
    Opcode.INVOKE_VIRTUAL_RANGE,
    Opcode.INVOKE_SUPER_RANGE,
    Opcode.INVOKE_DIRECT_RANGE,
    Opcode.INVOKE_STATIC_RANGE,
    Opcode.INVOKE_INTERFACE_RANGE,
    -> true
    else -> false
}

private fun Instruction.isControlFlowBarrier(): Boolean = when (opcode) {
    Opcode.IF_EQ, Opcode.IF_NE, Opcode.IF_LT, Opcode.IF_GE, Opcode.IF_GT, Opcode.IF_LE,
    Opcode.IF_EQZ, Opcode.IF_NEZ, Opcode.IF_LTZ, Opcode.IF_GEZ, Opcode.IF_GTZ, Opcode.IF_LEZ,
    Opcode.GOTO, Opcode.GOTO_16, Opcode.GOTO_32,
    Opcode.PACKED_SWITCH, Opcode.SPARSE_SWITCH,
    Opcode.RETURN_VOID, Opcode.RETURN, Opcode.RETURN_WIDE, Opcode.RETURN_OBJECT,
    Opcode.THROW,
    -> true
    else -> false
}

private fun Instruction.isPureWriteDestOpcode(): Boolean = when (opcode) {
    Opcode.CONST_4, Opcode.CONST_16, Opcode.CONST, Opcode.CONST_HIGH16,
    Opcode.CONST_WIDE_16, Opcode.CONST_WIDE_32, Opcode.CONST_WIDE, Opcode.CONST_WIDE_HIGH16,
    Opcode.CONST_STRING, Opcode.CONST_STRING_JUMBO, Opcode.CONST_CLASS,
    Opcode.NEW_INSTANCE, Opcode.MOVE_RESULT, Opcode.MOVE_RESULT_WIDE, Opcode.MOVE_RESULT_OBJECT,
    Opcode.IGET, Opcode.IGET_WIDE, Opcode.IGET_OBJECT, Opcode.IGET_BOOLEAN, Opcode.IGET_BYTE, Opcode.IGET_CHAR, Opcode.IGET_SHORT,
    Opcode.SGET, Opcode.SGET_WIDE, Opcode.SGET_OBJECT, Opcode.SGET_BOOLEAN, Opcode.SGET_BYTE, Opcode.SGET_CHAR, Opcode.SGET_SHORT,
    Opcode.AGET, Opcode.AGET_WIDE, Opcode.AGET_OBJECT, Opcode.AGET_BOOLEAN, Opcode.AGET_BYTE, Opcode.AGET_CHAR, Opcode.AGET_SHORT,
    Opcode.MOVE, Opcode.MOVE_FROM16, Opcode.MOVE_WIDE, Opcode.MOVE_WIDE_FROM16, Opcode.MOVE_WIDE_16,
    Opcode.MOVE_OBJECT, Opcode.MOVE_OBJECT_FROM16, Opcode.CMP_LONG,
    -> true
    else -> false
}

private fun Instruction.isWideWriteOpcode(): Boolean = when (opcode) {
    Opcode.CONST_WIDE_16, Opcode.CONST_WIDE_32, Opcode.CONST_WIDE, Opcode.CONST_WIDE_HIGH16,
    Opcode.MOVE_RESULT_WIDE, Opcode.IGET_WIDE, Opcode.SGET_WIDE, Opcode.AGET_WIDE,
    Opcode.MOVE_WIDE, Opcode.MOVE_WIDE_FROM16, Opcode.MOVE_WIDE_16,
    -> true
    else -> false
}

private fun Instruction.registersWrittenApprox(): Set<Int> {
    if (!isPureWriteDestOpcode()) return emptySet()
    val dst = (this as OneRegisterInstruction).registerA
    return if (isWideWriteOpcode()) setOf(dst, dst + 1) else setOf(dst)
}

private fun Instruction.registersReadApprox(): Set<Int> {
    if (isInvokeOpcode()) return invokeArgWords().toSet()
    return when (opcode) {
        Opcode.CMP_LONG -> {
            val t = this as ThreeRegisterInstruction
            setOf(t.registerB, t.registerB + 1, t.registerC, t.registerC + 1)
        }
        Opcode.MOVE_WIDE, Opcode.MOVE_WIDE_FROM16, Opcode.MOVE_WIDE_16 -> {
            val t = this as TwoRegisterInstruction
            setOf(t.registerB, t.registerB + 1)
        }
        Opcode.IPUT_WIDE -> {
            val t = this as TwoRegisterInstruction
            setOf(t.registerA, t.registerA + 1, t.registerB)
        }
        Opcode.SPUT_WIDE -> {
            val o = this as OneRegisterInstruction
            setOf(o.registerA, o.registerA + 1)
        }
        Opcode.APUT_WIDE -> {
            val t = this as ThreeRegisterInstruction
            setOf(t.registerA, t.registerA + 1, t.registerB, t.registerC)
        }
        Opcode.RETURN_WIDE -> {
            val o = this as OneRegisterInstruction
            setOf(o.registerA, o.registerA + 1)
        }
        else -> when (this) {
            is FiveRegisterInstruction ->
                listOf(registerC, registerD, registerE, registerF, registerG).take(registerCount).toSet()
            is RegisterRangeInstruction ->
                (startRegister until startRegister + registerCount).toSet()
            is ThreeRegisterInstruction ->
                if (isPureWriteDestOpcode()) setOf(registerB, registerC) else setOf(registerA, registerB, registerC)
            is TwoRegisterInstruction ->
                if (isPureWriteDestOpcode()) setOf(registerB) else setOf(registerA, registerB)
            is OneRegisterInstruction ->
                if (isPureWriteDestOpcode()) emptySet() else setOf(registerA)
            else -> emptySet()
        }
    }
}

private fun findDeadLowRegs(
    method: Method,
    insns: List<Instruction>,
    fromIndex: Int,
    needed: Int,
    exclude: Set<Int> = emptySet(),
): List<Int> {
    val impl = method.implementation ?: throw PatchException("Method ${method.name} has no implementation.")
    val maxLowReg = minOf(15, impl.registerCount - 1)
    val hasTryBlocks = impl.tryBlocks.isNotEmpty()
    val readBeforeWrite = mutableSetOf<Int>()
    val overwritten = mutableSetOf<Int>()
    var exitedByReturn = false

    for (i in fromIndex until insns.size) {
        val insn = insns[i]
        for (r in insn.registersReadApprox()) {
            if (r !in overwritten) readBeforeWrite.add(r)
        }
        if (insn.isPureWriteDestOpcode()) {
            val dst = (insn as OneRegisterInstruction).registerA
            if (dst in 0..maxLowReg && dst !in readBeforeWrite) {
                overwritten.add(dst)
            }
            if (insn.isWideWriteOpcode() && (dst + 1) in 0..maxLowReg && (dst + 1) !in readBeforeWrite) {
                overwritten.add(dst + 1)
            }
        }
        if (insn.opcode == Opcode.RETURN_VOID ||
            insn.opcode == Opcode.RETURN ||
            insn.opcode == Opcode.RETURN_OBJECT ||
            insn.opcode == Opcode.RETURN_WIDE
        ) {
            exitedByReturn = true
            break
        }
        if (insn.isControlFlowBarrier()) break
    }
    val candidates = if (exitedByReturn && !hasTryBlocks) (0..maxLowReg).toSet() else overwritten
    val found = candidates.filter { it in 0..maxLowReg && it !in exclude && it !in readBeforeWrite }.sorted()
    if (found.size < needed) {
        throw PatchException("Need $needed dead low scratch reg(s) in ${method.definingClass}->${method.name} at insn $fromIndex, found $found.")
    }
    return found.take(needed)
}

private fun findLastNarrowLiteral(insns: List<Instruction>, beforeIndex: Int, targetReg: Int): Int? {
    for (i in beforeIndex - 1 downTo 0) {
        val insn = insns[i]
        if (insn is NarrowLiteralInstruction && insn is OneRegisterInstruction && insn.registerA == targetReg) {
            return insn.narrowLiteral
        }
        if (insn.isControlFlowBarrier()) break
    }
    return null
}

/**
 * Resolves an int literal even when R8 hoists `const vX, 0x7f...` above an `if`/`goto`
 * (ignoring non-int writes like MOVE_RESULT_OBJECT in sibling branches).
 */
private fun findLastIntLiteralRelaxed(insns: List<Instruction>, beforeIndex: Int, targetReg: Int): Int? {
    findLastNarrowLiteral(insns, beforeIndex, targetReg)?.let { return it }
    var reg = targetReg
    for (i in beforeIndex - 1 downTo 0) {
        val insn = insns[i]
        if (insn is NarrowLiteralInstruction && insn is OneRegisterInstruction && insn.registerA == reg) {
            return insn.narrowLiteral
        }
        if ((insn.opcode == Opcode.MOVE || insn.opcode == Opcode.MOVE_FROM16) &&
            (insn as TwoRegisterInstruction).registerA == reg
        ) {
            reg = insn.registerB
        }
    }
    return null
}

private fun isRegProducedAsType(insns: List<Instruction>, beforeIndex: Int, targetReg: Int, expectedType: String): Boolean {
    var reg = targetReg
    for (i in beforeIndex - 1 downTo 0) {
        val insn = insns[i]
        when (insn.opcode) {
            Opcode.MOVE_OBJECT, Opcode.MOVE_OBJECT_FROM16 -> {
                val two = insn as TwoRegisterInstruction
                if (two.registerA == reg) reg = two.registerB
            }
            Opcode.NEW_INSTANCE, Opcode.CHECK_CAST -> {
                if ((insn as OneRegisterInstruction).registerA == reg) {
                    return ((insn as ReferenceInstruction).reference as TypeReference).type == expectedType
                }
            }
            Opcode.IGET_OBJECT, Opcode.SGET_OBJECT -> {
                if ((insn as OneRegisterInstruction).registerA == reg) {
                    return ((insn as ReferenceInstruction).reference as FieldReference).type == expectedType
                }
            }
            Opcode.MOVE_RESULT_OBJECT -> {
                if ((insn as OneRegisterInstruction).registerA == reg && i > 0 && insns[i - 1].isInvokeOpcode()) {
                    val ref = (insns[i - 1] as ReferenceInstruction).reference as MethodReference
                    return ref.returnType == expectedType
                }
            }
            else -> Unit
        }
    }
    return false
}

private fun computeCodeUnitOffsets(insns: List<Instruction>): IntArray {
    val offsets = IntArray(insns.size)
    var pos = 0
    for (i in insns.indices) {
        offsets[i] = pos
        pos += insns[i].codeUnits
    }
    return offsets
}

/**
 * Resolves the 0x7f... menu item ID dominating a target instruction index (e.g. OPEN_DOCUMENT).
 * Handles packed/sparse switches as well as both if-eq and if-ne dispatch chains by picking
 * the closest dominating branch target/guard before targetIdx.
 */
private fun resolveDominatingMenuItemId(
    insns: List<Instruction>,
    targetIdx: Int,
    itemIdReg: Int,
): Int {
    val offsets = computeCodeUnitOffsets(insns)
    val offsetToIdx = offsets.withIndex().associate { (idx, off) -> off to idx }
    val targetOff = offsets[targetIdx]

    var bestId: Int? = null
    var bestDist = Int.MAX_VALUE

    // 1. Packed/sparse switch targets closest to targetOff.
    for (i in 0 until targetIdx) {
        val op = insns[i].opcode
        if (op != Opcode.PACKED_SWITCH && op != Opcode.SPARSE_SWITCH) continue
        if ((insns[i] as OneRegisterInstruction).registerA != itemIdReg) continue
        val payloadOff = offsets[i] + (insns[i] as OffsetInstruction).codeOffset
        val payloadIdx = offsetToIdx[payloadOff] ?: continue
        val payload = insns[payloadIdx] as? SwitchPayload ?: continue
        for (el in payload.switchElements) {
            val caseOff = offsets[i] + el.offset
            val dist = targetOff - caseOff
            if (dist in 0 until bestDist && (el.key ushr 24) == 0x7f) {
                bestDist = dist
                bestId = el.key
            }
        }
    }

    // 2. if-eq (closest jump target <= targetOff) and if-ne (closest fall-through guard skipping past targetOff).
    for (i in 0 until targetIdx) {
        val insn = insns[i]
        if (insn.opcode != Opcode.IF_EQ && insn.opcode != Opcode.IF_NE) continue
        val two = insn as TwoRegisterInstruction
        val otherReg = when {
            two.registerA == itemIdReg -> two.registerB
            two.registerB == itemIdReg -> two.registerA
            else -> continue
        }
        val literal = findLastNarrowLiteral(insns, i, otherReg) ?: continue
        if ((literal ushr 24) != 0x7f) continue
        val branchTarget = offsets[i] + (insn as OffsetInstruction).codeOffset
        if (insn.opcode == Opcode.IF_EQ && branchTarget in offsets[i]..targetOff) {
            val dist = targetOff - branchTarget
            if (dist < bestDist) {
                bestDist = dist
                bestId = literal
            }
        } else if (insn.opcode == Opcode.IF_NE && branchTarget > targetOff) {
            val dist = targetOff - offsets[i]
            if (dist < bestDist) {
                bestDist = dist
                bestId = literal
            }
        }
    }
    return bestId ?: throw PatchException("Could not resolve dominating 0x7f menu item ID before insn $targetIdx.")
}

private fun MutableClass.replaceStaticMethodBody(
    name: String,
    paramTypes: List<String>,
    returnType: String,
    registerCount: Int,
    bodySmali: String,
) {
    val existing = methods.singleOrNull {
        it.isStatic() && it.name == name && it.parameterTypes == paramTypes && it.returnType == returnType
    } ?: throw PatchException("Stub method $type->$name not found.")
    methods.remove(existing)
    addSyntheticStaticMethod(
        name = name,
        paramTypes = paramTypes,
        returnType = returnType,
        registerCount = registerCount,
        bodySmali = bodySmali,
    )
}

private fun invokeStaticSingleArg(reg: Int, methodSmali: String): String =
    if (reg <= 15) {
        "invoke-static { v$reg }, $methodSmali"
    } else {
        "invoke-static/range { v$reg .. v$reg }, $methodSmali"
    }

private fun patchOpenerPrepareLaunch(
    method: MutableMethod,
    targetActivityType: String,
    profileParamIndex: Int,
    prepareLaunchSmali: String,
) {
    val insns = method.implementation?.instructions?.toList()
        ?: throw PatchException("Opener ${method.name} has no implementation.")
    val classIdx = insns.indexOfFirst {
        it.opcode == Opcode.CONST_CLASS &&
            ((it as ReferenceInstruction).reference as TypeReference).type == targetActivityType
    }
    if (classIdx < 0) {
        throw PatchException("const-class $targetActivityType not found in ${method.definingClass}->${method.name}.")
    }
    val launchIdx = (classIdx + 1 until insns.size).firstOrNull { idx ->
        val insn = insns[idx]
        if (!insn.isInvokeOpcode()) return@firstOrNull false
        val ref = (insn as ReferenceInstruction).reference as MethodReference
        (insn.opcode == Opcode.INVOKE_STATIC &&
            ref.returnType == "V" &&
            ref.parameterTypes == listOf("Landroid/content/Intent;", PROFILE_TYPE_BM)) ||
            (ref.name == "startActivity" && ref.returnType == "V")
    } ?: throw PatchException("Activity launch call not found after $targetActivityType in ${method.name}.")

    val profileReg = method.paramRegAt(profileParamIndex)
    method.addInstructions(launchIdx, invokeStaticSingleArg(profileReg, prepareLaunchSmali))
}

@Suppress("unused")
val incognitoBookmarksPatch = bytecodePatch(
    name = "Incognito Bookmarks (Incognito Vault)",
    description = "Adds a private, isolated Incognito Bookmarks vault backed by private JSON storage outside Chromium's profile and backup paths.",
) {
    extendWith("extensions/extension.mpe")

    compatibleWith(
        Compatibility(
            name = "Bare Browser",
            packageName = "org.barebrowser",
        ),
    )

    execute {
        // =====================================================================
        // STAGE 1: Resolve Core Classes, Fields & Methods Dynamically
        // =====================================================================

        // 1a. Resolve ContextUtils static Application Context field from PathUtils.
        val pathUtilsDef = classDefBy(PATH_UTILS_TYPE)
        val getDownloadsDirs = pathUtilsDef.methods.firstOrNull {
            it.name == "getAllPrivateDownloadsDirectories"
        } ?: throw PatchException("PathUtils.getAllPrivateDownloadsDirectories() not found.")

        val appContextField = getDownloadsDirs.implementation?.instructions?.firstNotNullOfOrNull { insn ->
            if (insn.opcode == Opcode.SGET_OBJECT) {
                val ref = (insn as ReferenceInstruction).reference as FieldReference
                if (ref.type == "Landroid/content/Context;") ref else null
            } else {
                null
            }
        } ?: throw PatchException("Static Application Context field not found via PathUtils.")

        // 1b. Resolve Profile methods: isOffTheRecord (i), isPrimaryOtrProfile (j), getOriginalProfile (d).
        val profileDef = classDefBy(PROFILE_TYPE_BM)
        val profileIsOtr = profileDef.methods.singleOrNull { m ->
            if (m.isStatic()) return@singleOrNull false
            if (m.parameterTypes.isNotEmpty() || m.returnType != "Z") return@singleOrNull false
            val insns = m.implementation?.instructions ?: return@singleOrNull false
            var readsOtrId = false
            var hasInvoke = false
            for (insn in insns) {
                when (insn.opcode) {
                    Opcode.IGET_OBJECT -> {
                        val ref = (insn as ReferenceInstruction).reference as FieldReference
                        if (ref.type == OTR_PROFILE_ID_TYPE) readsOtrId = true
                    }
                    Opcode.INVOKE_VIRTUAL, Opcode.INVOKE_STATIC, Opcode.INVOKE_INTERFACE, Opcode.INVOKE_DIRECT -> {
                        hasInvoke = true
                    }
                    else -> Unit
                }
            }
            readsOtrId && !hasInvoke
        } ?: throw PatchException("Profile.isOffTheRecord()Z not uniquely resolved.")

        val profileIsPrimaryOtr = profileDef.methods.singleOrNull { m ->
            if (m.isStatic()) return@singleOrNull false
            if (m.parameterTypes.isNotEmpty() || m.returnType != "Z") return@singleOrNull false
            val insns = m.implementation?.instructions ?: return@singleOrNull false
            var readsOtrId = false
            var readsStaticOtrId = false
            var callsEquals = false
            for (insn in insns) {
                when (insn.opcode) {
                    Opcode.IGET_OBJECT -> {
                        val ref = (insn as ReferenceInstruction).reference as FieldReference
                        if (ref.type == OTR_PROFILE_ID_TYPE) readsOtrId = true
                    }
                    Opcode.SGET_OBJECT -> {
                        val ref = (insn as ReferenceInstruction).reference as FieldReference
                        if (ref.type == OTR_PROFILE_ID_TYPE) readsStaticOtrId = true
                    }
                    Opcode.INVOKE_VIRTUAL -> {
                        val ref = (insn as ReferenceInstruction).reference as MethodReference
                        if (ref.definingClass == OTR_PROFILE_ID_TYPE && ref.name == "equals") {
                            callsEquals = true
                        }
                    }
                    else -> Unit
                }
            }
            readsOtrId && readsStaticOtrId && callsEquals
        } ?: throw PatchException("Profile.isPrimaryOtrProfile()Z not uniquely resolved.")

        val profileGetOriginal = profileDef.methods.singleOrNull {
            !it.isStatic() && it.parameterTypes.isEmpty() && it.returnType == PROFILE_TYPE_BM
        } ?: throw PatchException("Profile.getOriginalProfile()Profile not uniquely resolved.")

        // 1c. Resolve GURL.getSpec() (k()Ljava/lang/String;).
        val gurlDef = classDefBy(GURL_TYPE)
        val gurlGetSpec = gurlDef.methods.singleOrNull { m ->
            if (m.isStatic()) return@singleOrNull false
            if (m.parameterTypes.isNotEmpty() || m.returnType != "Ljava/lang/String;") return@singleOrNull false
            val insns = m.implementation?.instructions ?: return@singleOrNull false
            var readsValidBool = false
            var callsIsEmpty = false
            for (insn in insns) {
                when (insn.opcode) {
                    Opcode.IGET_BOOLEAN -> {
                        val ref = (insn as ReferenceInstruction).reference as FieldReference
                        if (ref.definingClass == GURL_TYPE) readsValidBool = true
                    }
                    Opcode.INVOKE_VIRTUAL -> {
                        val ref = (insn as ReferenceInstruction).reference as MethodReference
                        if (ref.definingClass == "Ljava/lang/String;" && ref.name == "isEmpty") {
                            callsIsEmpty = true
                        }
                    }
                    else -> Unit
                }
            }
            readsValidBool && callsIsEmpty
        } ?: throw PatchException("GURL.getSpec()String not uniquely resolved.")

        // 1d. Resolve BookmarkBridge & BookmarkModel classes, fields, and kept helpers.
        val bridgeClass = mutableClassDefBy(BOOKMARK_BRIDGE_TYPE)
        val modelClass = mutableClassDefBy(BOOKMARK_MODEL_TYPE)

        val createBookmarkItemMethod = bridgeClass.methods.firstOrNull {
            it.name == "createBookmarkItem"
        } ?: throw PatchException("BookmarkBridge.createBookmarkItem not found.")

        val createBookmarkModelMethod = bridgeClass.methods.firstOrNull {
            it.name == "createBookmarkModel"
        } ?: throw PatchException("BookmarkBridge.createBookmarkModel not found.")

        val bookmarkModelChangedMethod = bridgeClass.methods.firstOrNull {
            it.name == "bookmarkModelChanged" && it.parameterTypes.isEmpty()
        } ?: throw PatchException("BookmarkBridge.bookmarkModelChanged()V not found.")

        val bookmarkModelLoadedMethod = bridgeClass.methods.firstOrNull {
            it.name == "bookmarkModelLoaded" && it.parameterTypes.isEmpty()
        } ?: throw PatchException("BookmarkBridge.bookmarkModelLoaded()V not found.")

        val observerListField = bookmarkModelChangedMethod.implementation?.instructions
            ?.firstNotNullOfOrNull { insn ->
                if (insn.opcode == Opcode.IGET_OBJECT) {
                    val ref = (insn as ReferenceInstruction).reference as FieldReference
                    if (ref.definingClass == BOOKMARK_BRIDGE_TYPE) ref else null
                } else {
                    null
                }
            } ?: throw PatchException("BookmarkBridge observerList field not found.")

        val observerListType = observerListField.type
        val createModelInsns = createBookmarkModelMethod.implementation?.instructions?.toList()
            ?: throw PatchException("BookmarkBridge.createBookmarkModel has no implementation.")

        val modelCtorSmali = (findAllocatedCtor(createModelInsns, BOOKMARK_MODEL_TYPE)
            ?: throw PatchException("BookmarkModel alloc ctor not found.")).toSmali()
        val observerListCtorSmali = (findAllocatedCtor(createModelInsns, observerListType)
            ?: throw PatchException("ObserverList alloc ctor not found.")).toSmali()

        val bridgeProfileField = bridgeClass.instanceFields.singleOrNull { it.type == PROFILE_TYPE_BM }
            ?: throw PatchException("BookmarkBridge Profile field not found.")
        val bridgeNativePtrField = bridgeClass.instanceFields.singleOrNull { it.type == "J" }
            ?: throw PatchException("BookmarkBridge nativePtr:J field not found.")
        val bridgeIsLoadedField = bookmarkModelLoadedMethod.implementation?.instructions
            ?.firstNotNullOfOrNull { insn ->
                if (insn.opcode == Opcode.IPUT_BOOLEAN) {
                    val ref = (insn as ReferenceInstruction).reference as FieldReference
                    if (ref.definingClass == BOOKMARK_BRIDGE_TYPE) ref else null
                } else {
                    null
                }
            } ?: throw PatchException("BookmarkBridge mIsBookmarkModelLoaded field not found.")

        val modelUndoObserversField = modelClass.instanceFields.singleOrNull { it.type == observerListType }
            ?: throw PatchException("BookmarkModel undoObservers field not found.")

        // 1e. Resolve BookmarkItem title, url, isFolder, and isManaged fields dynamically.
        val bookmarkItemDef = classDefBy(BOOKMARK_ITEM_TYPE)
        val itemTitleField = bookmarkItemDef.instanceFields.singleOrNull { it.type == "Ljava/lang/String;" }
            ?: throw PatchException("BookmarkItem title:String field not found.")
        val itemUrlField = bookmarkItemDef.instanceFields.singleOrNull { it.type == GURL_TYPE }
            ?: throw PatchException("BookmarkItem url:GURL field not found.")

        val createItemImpl = createBookmarkItemMethod.implementation
            ?: throw PatchException("BookmarkBridge.createBookmarkItem has no implementation.")
        val createItemParamWords = createBookmarkItemMethod.parameterTypes.sumOf {
            if (it == "J" || it == "D") 2 else 1
        }
        val isFolderParamReg = createItemImpl.registerCount - createItemParamWords + 5
        val itemIsFolderField = createItemImpl.instructions.firstNotNullOfOrNull { insn ->
            if (insn.opcode == Opcode.IPUT_BOOLEAN &&
                (insn as TwoRegisterInstruction).registerA == isFolderParamReg
            ) {
                val ref = (insn as ReferenceInstruction).reference as FieldReference
                if (ref.definingClass == BOOKMARK_ITEM_TYPE) ref else null
            } else {
                null
            }
        } ?: throw PatchException("BookmarkItem isFolder:Z field not found via p5 in createBookmarkItem.")

        val itemIsManagedField = canAddBookmarkToParentFingerprint.method.implementation?.instructions
            ?.firstNotNullOfOrNull { insn ->
                if (insn.opcode == Opcode.IGET_BOOLEAN) {
                    val ref = (insn as ReferenceInstruction).reference as FieldReference
                    if (ref.definingClass == BOOKMARK_ITEM_TYPE && ref.type == "Z") ref else null
                } else {
                    null
                }
            } ?: throw PatchException("BookmarkItem isManaged:Z field not found via Lv52.e.")

        // 1f. Resolve BookmarkModel methods: z (getForProfile), A (getUserBookmarkIdForTab), x (delete), y (defaultView).
        val modelGetForProfile = modelClass.methods.singleOrNull {
            it.isStatic() &&
                it.parameterTypes == listOf(PROFILE_TYPE_BM) &&
                it.returnType == BOOKMARK_MODEL_TYPE
        } ?: throw PatchException("BookmarkModel.getForProfile(Profile)BookmarkModel not found.")

        val modelGetIdForTab = modelClass.methods.singleOrNull {
            !it.isStatic() &&
                it.parameterTypes == listOf(TAB_TYPE) &&
                it.returnType == BOOKMARK_ID_TYPE
        } ?: throw PatchException("BookmarkModel.getUserBookmarkIdForTab(Tab)BookmarkId not found.")

        val tabGetUrlRef = modelGetIdForTab.implementation?.instructions?.firstNotNullOfOrNull { insn ->
            if (insn.opcode == Opcode.INVOKE_INTERFACE) {
                val ref = (insn as ReferenceInstruction).reference as MethodReference
                if (ref.definingClass == TAB_TYPE && ref.parameterTypes.isEmpty() && ref.returnType == GURL_TYPE) {
                    ref
                } else {
                    null
                }
            } else {
                null
            }
        } ?: throw PatchException("Tab.getUrl()GURL not found via BookmarkModel.getUserBookmarkIdForTab.")

        val modelDeleteBookmarks = modelClass.methods.singleOrNull {
            !it.isStatic() &&
                it.parameterTypes.size == 2 &&
                it.parameterTypes[1] == "[$BOOKMARK_ID_TYPE" &&
                it.returnType == "V"
        } ?: throw PatchException("BookmarkModel.deleteBookmarks(UndoController, BookmarkId[]) not found.")

        val modelDefaultViewMethod = modelClass.methods.singleOrNull {
            !it.isStatic() &&
                it.parameterTypes.isEmpty() &&
                it.returnType == BOOKMARK_ID_TYPE
        } ?: throw PatchException("BookmarkModel.getDefaultFolderViewLocation()BookmarkId not found.")

        // 1g. Resolve BookmarkBridge virtual methods dynamically (zero JNI ID assumptions).
        val bridgeAddBookmark = bridgeClass.methods.singleOrNull {
            !it.isStatic() &&
                it.parameterTypes == listOf(BOOKMARK_ID_TYPE, "I", "Ljava/lang/String;", GURL_TYPE) &&
                it.returnType == BOOKMARK_ID_TYPE
        } ?: throw PatchException("BookmarkBridge.addBookmark not found.")

        val bridgeIsAccountModel = bridgeClass.methods.singleOrNull {
            !it.isStatic() &&
                it.parameterTypes.isEmpty() &&
                it.returnType == "Z"
        } ?: throw PatchException("BookmarkBridge.isAccountBookmarkModel()Z not found.")

        val bridgeDeleteBookmark = bridgeClass.methods.singleOrNull {
            !it.isStatic() &&
                it.parameterTypes == listOf(BOOKMARK_ID_TYPE) &&
                it.returnType == "V"
        } ?: throw PatchException("BookmarkBridge.deleteBookmark(BookmarkId)V not found.")

        val bridgeDoesExist = bridgeClass.methods.singleOrNull {
            !it.isStatic() &&
                it.parameterTypes == listOf(BOOKMARK_ID_TYPE) &&
                it.returnType == "Z"
        } ?: throw PatchException("BookmarkBridge.doesBookmarkExist(BookmarkId)Z not found.")

        val bridgeGetById = bridgeClass.methods.singleOrNull {
            !it.isStatic() &&
                it.parameterTypes == listOf(BOOKMARK_ID_TYPE) &&
                it.returnType == BOOKMARK_ITEM_TYPE
        } ?: throw PatchException("BookmarkBridge.getBookmarkById(BookmarkId)BookmarkItem not found.")

        val bridgeGetChildCount = bridgeClass.methods.singleOrNull {
            !it.isStatic() &&
                it.parameterTypes == listOf(BOOKMARK_ID_TYPE) &&
                it.returnType == "I"
        } ?: throw PatchException("BookmarkBridge.getChildCount(BookmarkId)I not found.")

        val bridgeGetChildIds = bridgeClass.methods.singleOrNull {
            !it.isStatic() &&
                it.parameterTypes == listOf(BOOKMARK_ID_TYPE) &&
                it.returnType == "Ljava/util/ArrayList;"
        } ?: throw PatchException("BookmarkBridge.getChildIds(BookmarkId)ArrayList not found.")

        val bridgeGetTopLevel = bridgeClass.methods.singleOrNull {
            !it.isStatic() &&
                it.parameterTypes == listOf("I") &&
                it.returnType == "Ljava/util/ArrayList;"
        } ?: throw PatchException("BookmarkBridge.getTopLevelFolderIds(I)ArrayList not found.")

        // Resolve root (t) and mobile (r) via Luw1.l, cross-verified with BookmarkModel.y().
        val addFolderInsns = addFolderDialogControllerFingerprint.method.implementation?.instructions
            ?: throw PatchException("AddFolderDialogController method has no implementation.")
        val addFolderBridgeCalls = addFolderInsns.mapNotNull { insn ->
            if (insn.opcode == Opcode.INVOKE_VIRTUAL) {
                val ref = (insn as ReferenceInstruction).reference as MethodReference
                if (ref.definingClass == BOOKMARK_BRIDGE_TYPE &&
                    ref.parameterTypes.isEmpty() &&
                    ref.returnType == BOOKMARK_ID_TYPE
                ) {
                    ref
                } else {
                    null
                }
            } else {
                null
            }
        }
        if (addFolderBridgeCalls.size < 2) {
            throw PatchException("Expected root + mobile folder calls in AddFolderDialogController.")
        }
        val rootFolderRef = addFolderBridgeCalls[0]
        val mobileFolderRef = addFolderBridgeCalls[1]

        val defaultViewLastBridgeCall = modelDefaultViewMethod.implementation?.instructions
            ?.mapNotNull { insn ->
                if (insn.opcode == Opcode.INVOKE_VIRTUAL) {
                    val ref = (insn as ReferenceInstruction).reference as MethodReference
                    if (ref.definingClass == BOOKMARK_BRIDGE_TYPE &&
                        ref.parameterTypes.isEmpty() &&
                        ref.returnType == BOOKMARK_ID_TYPE
                    ) {
                        ref
                    } else {
                        null
                    }
                } else {
                    null
                }
            }?.lastOrNull()
        if (defaultViewLastBridgeCall != rootFolderRef) {
            throw PatchException(
                "Root folder cross-check failed: Luw1=${rootFolderRef.name}, BookmarkModel.y=${defaultViewLastBridgeCall?.name}.",
            )
        }

        val bridgeGetRootFolder = bridgeClass.methods.single {
            it.name == rootFolderRef.name && it.parameterTypes.isEmpty() && it.returnType == BOOKMARK_ID_TYPE
        }
        val bridgeGetMobileFolder = bridgeClass.methods.single {
            it.name == mobileFolderRef.name && it.parameterTypes.isEmpty() && it.returnType == BOOKMARK_ID_TYPE
        }

        // Resolve default bookmark folder (m) via Lllf.run().
        val defaultFolderRef = tabBookmarkRunnableFingerprint.method.implementation?.instructions
            ?.firstNotNullOfOrNull { insn ->
                if (insn.opcode == Opcode.INVOKE_VIRTUAL) {
                    val ref = (insn as ReferenceInstruction).reference as MethodReference
                    if (ref.definingClass == BOOKMARK_BRIDGE_TYPE &&
                        ref.parameterTypes.isEmpty() &&
                        ref.returnType == BOOKMARK_ID_TYPE
                    ) {
                        ref
                    } else {
                        null
                    }
                } else {
                    null
                }
            } ?: throw PatchException("BookmarkBridge.getDefaultBookmarkFolder() not found via TabBookmarker runnable.")

        val bridgeGetDefaultFolder = bridgeClass.methods.single {
            it.name == defaultFolderRef.name && it.parameterTypes.isEmpty() && it.returnType == BOOKMARK_ID_TYPE
        }

        // =====================================================================
        // STAGE 1: Inject Vault Tag Field, Singleton Field & Static Helpers
        // =====================================================================
        bridgeClass.instanceFields.add(
            MutableField(
                ImmutableField(
                    BOOKMARK_BRIDGE_TYPE,
                    FIELD_IS_VAULT,
                    "Z",
                    AccessFlags.PUBLIC.value,
                    null,
                    null,
                    null,
                ),
            ),
        )
        bridgeClass.staticFields.add(
            MutableField(
                ImmutableField(
                    BOOKMARK_BRIDGE_TYPE,
                    FIELD_VAULT_SINGLETON,
                    BOOKMARK_MODEL_TYPE,
                    AccessFlags.PRIVATE.value or AccessFlags.STATIC.value,
                    null,
                    null,
                    null,
                ),
            ),
        )

        val isVaultFieldSmali = "$BOOKMARK_BRIDGE_TYPE->$FIELD_IS_VAULT:Z"
        val vaultSingletonSmali = "$BOOKMARK_BRIDGE_TYPE->$FIELD_VAULT_SINGLETON:$BOOKMARK_MODEL_TYPE"
        val createBookmarkItemSmali = createBookmarkItemMethod.toSmali()

        // Helper 1: morpheIsPrimaryIncognito(Profile)Z
        val isPrimaryIncognitoSmali = bridgeClass.addSyntheticStaticMethod(
            name = M_IS_PRIMARY_INCOGNITO,
            paramTypes = listOf(PROFILE_TYPE_BM),
            returnType = "Z",
            registerCount = 2, // v0, p0=v1
            bodySmali = """
                if-eqz p0, :ret_false
                invoke-virtual { p0 }, ${profileIsOtr.toSmali()}
                move-result v0
                if-eqz v0, :ret_false
                invoke-virtual { p0 }, ${profileIsPrimaryOtr.toSmali()}
                move-result v0
                return v0
                :ret_false
                const/4 v0, 0x0
                return v0
            """,
        )

        // Helper 2: morpheGetOrCreateVault(Profile)BookmarkModel
        val getOrCreateVaultSmali = bridgeClass.addSyntheticStaticMethod(
            name = M_GET_OR_CREATE_VAULT,
            paramTypes = listOf(PROFILE_TYPE_BM),
            returnType = BOOKMARK_MODEL_TYPE,
            registerCount = 5, // v0, v1, v2..v3 (wide 0L), p0=v4
            bodySmali = """
                sget-object v1, ${appContextField.toSmali()}
                invoke-static { v1 }, $STORE_CLASS->ensureInitialized(Landroid/content/Context;)V
                invoke-static { p0 }, $VAULT_STATE_CLASS->setLastIncognitoProfile(Ljava/lang/Object;)V
                sget-object v0, $vaultSingletonSmali
                if-nez v0, :have_vault
                new-instance v0, $BOOKMARK_MODEL_TYPE
                invoke-direct { v0 }, $modelCtorSmali
                new-instance v1, $observerListType
                invoke-direct { v1 }, $observerListCtorSmali
                iput-object v1, v0, ${observerListField.toSmali()}
                new-instance v1, $observerListType
                invoke-direct { v1 }, $observerListCtorSmali
                iput-object v1, v0, ${modelUndoObserversField.toSmali()}
                const-wide/16 v2, 0x0
                iput-wide v2, v0, ${bridgeNativePtrField.toSmali()}
                const/4 v1, 0x1
                iput-boolean v1, v0, ${bridgeIsLoadedField.toSmali()}
                iput-boolean v1, v0, $isVaultFieldSmali
                sput-object v0, $vaultSingletonSmali
                :have_vault
                iput-object p0, v0, ${bridgeProfileField.toSmali()}
                return-object v0
            """,
        )

        // Helper 3: morpheBuildBookmarkItem(NodeSnapshot)BookmarkItem
        val buildBookmarkItemSmali = bridgeClass.addSyntheticStaticMethod(
            name = M_BUILD_BOOKMARK_ITEM,
            paramTypes = listOf(NODE_SNAPSHOT_CLASS),
            returnType = BOOKMARK_ITEM_TYPE,
            registerCount = 18, // v0..v16 locals, p0=v17
            bodySmali = """
                move-object/from16 v15, p0
                if-eqz v15, :ret_null
                iget-wide v0, v15, $NODE_SNAPSHOT_CLASS->id:J
                const/4 v2, 0x0
                iget-object v3, v15, $NODE_SNAPSHOT_CLASS->title:Ljava/lang/String;
                iget-boolean v5, v15, $NODE_SNAPSHOT_CLASS->isFolder:Z
                if-eqz v5, :is_bookmark
                invoke-static {}, $GURL_TYPE->emptyGURL()$GURL_TYPE
                move-result-object v4
                goto :url_ready
                :is_bookmark
                iget-object v4, v15, $NODE_SNAPSHOT_CLASS->url:Ljava/lang/String;
                new-instance v6, $GURL_TYPE
                invoke-direct { v6, v4 }, $GURL_TYPE-><init>(Ljava/lang/String;)V
                move-object v4, v6
                :url_ready
                iget-wide v6, v15, $NODE_SNAPSHOT_CLASS->parentId:J
                const/4 v8, 0x0
                iget-boolean v9, v15, $NODE_SNAPSHOT_CLASS->isEditable:Z
                const/4 v10, 0x0
                iget-wide v11, v15, $NODE_SNAPSHOT_CLASS->dateAdded:J
                const/4 v13, 0x0
                iget-wide v14, v15, $NODE_SNAPSHOT_CLASS->dateLastOpened:J
                const/16 v16, 0x0
                invoke-static/range { v0 .. v16 }, $createBookmarkItemSmali
                move-result-object v0
                return-object v0
                :ret_null
                const/4 v0, 0x0
                return-object v0
            """,
        )

        // Helper 4: morpheVaultMakeId(J)BookmarkId
        val makeIdSmali = bridgeClass.addSyntheticStaticMethod(
            name = M_MAKE_ID,
            paramTypes = listOf("J"),
            returnType = BOOKMARK_ID_TYPE,
            registerCount = 4, // v0, v1, p0..p1 = v2..v3
            bodySmali = """
                const/4 v0, 0x0
                new-instance v1, $BOOKMARK_ID_TYPE
                invoke-direct { v1, v0, p0, p1 }, $BOOKMARK_ID_TYPE-><init>(IJ)V
                return-object v1
            """,
        )

        // Helper 5: morpheLongArrayToBookmarkIdList([J)ArrayList
        val longArrayToIdListSmali = bridgeClass.addSyntheticStaticMethod(
            name = M_LONG_ARRAY_TO_ID_LIST,
            paramTypes = listOf("[J"),
            returnType = "Ljava/util/ArrayList;",
            registerCount = 8, // v0..v6, p0=v7
            bodySmali = """
                new-instance v0, Ljava/util/ArrayList;
                invoke-direct { v0 }, Ljava/util/ArrayList;-><init>()V
                if-nez p0, :cond_has
                return-object v0
                :cond_has
                array-length v1, p0
                const/4 v2, 0x0
                const/4 v5, 0x0
                :loop
                if-ge v2, v1, :done
                aget-wide v3, p0, v2
                new-instance v6, $BOOKMARK_ID_TYPE
                invoke-direct { v6, v5, v3, v4 }, $BOOKMARK_ID_TYPE-><init>(IJ)V
                invoke-virtual { v0, v6 }, Ljava/util/ArrayList;->add(Ljava/lang/Object;)Z
                add-int/lit8 v2, v2, 0x1
                goto :loop
                :done
                return-object v0
            """,
        )

        // Helper 6: morpheVaultAddBookmark(BookmarkBridge, BookmarkId, I, String, GURL)BookmarkId
        val vaultAddBookmarkSmali = bridgeClass.addSyntheticStaticMethod(
            name = M_VAULT_ADD_BOOKMARK,
            paramTypes = listOf(BOOKMARK_BRIDGE_TYPE, BOOKMARK_ID_TYPE, "I", "Ljava/lang/String;", GURL_TYPE),
            returnType = BOOKMARK_ID_TYPE,
            registerCount = 13, // v0..v7 locals, p0..p4 = v8..v12
            bodySmali = """
                if-eqz p4, :url_empty
                invoke-virtual { p4 }, ${gurlGetSpec.toSmali()}
                move-result-object v0
                goto :got_url
                :url_empty
                const-string v0, ""
                :got_url
                invoke-static { p3 }, Landroid/text/TextUtils;->isEmpty(Ljava/lang/CharSequence;)Z
                move-result v1
                if-eqz v1, :use_title
                move-object v1, v0
                goto :got_title
                :use_title
                move-object v1, p3
                :got_title
                if-eqz p1, :default_parent
                invoke-virtual { p1 }, $BOOKMARK_ID_TYPE->getType()I
                move-result v2
                if-eqz v2, :parent_type_ok
                const/4 v2, 0x0
                return-object v2
                :parent_type_ok
                invoke-virtual { p1 }, $BOOKMARK_ID_TYPE->getId()J
                move-result-wide v2
                goto :do_add
                :default_parent
                const-wide/16 v2, 0x2
                :do_add
                invoke-static { v2, v3, p2, v1, v0 }, $STORE_CLASS->addBookmark(JILjava/lang/String;Ljava/lang/String;)$ADD_RESULT_CLASS
                move-result-object v4
                if-eqz v4, :add_failed
                iget-object v5, v4, $ADD_RESULT_CLASS->parentSnapshot:$NODE_SNAPSHOT_CLASS
                invoke-static { v5 }, $buildBookmarkItemSmali
                move-result-object v5
                if-eqz v5, :notify_changed
                iget v6, v4, $ADD_RESULT_CLASS->index:I
                const/4 v7, 0x0
                invoke-virtual { p0, v5, v6, v7 }, $BOOKMARK_BRIDGE_TYPE->bookmarkNodeAdded(${BOOKMARK_ITEM_TYPE}IZ)V
                goto :make_id
                :notify_changed
                invoke-virtual { p0 }, $BOOKMARK_BRIDGE_TYPE->bookmarkModelChanged()V
                :make_id
                iget-wide v2, v4, $ADD_RESULT_CLASS->newId:J
                invoke-static { v2, v3 }, $makeIdSmali
                move-result-object v6
                return-object v6
                :add_failed
                const/4 v2, 0x0
                return-object v2
            """,
        )

        // Helper 7: morpheVaultAddFolder(BookmarkBridge, BookmarkId, I, String)BookmarkId
        val vaultAddFolderSmali = bridgeClass.addSyntheticStaticMethod(
            name = M_VAULT_ADD_FOLDER,
            paramTypes = listOf(BOOKMARK_BRIDGE_TYPE, BOOKMARK_ID_TYPE, "I", "Ljava/lang/String;"),
            returnType = BOOKMARK_ID_TYPE,
            registerCount = 10, // v0..v5 locals, p0..p3 = v6..v9
            bodySmali = """
                if-eqz p1, :default_parent
                invoke-virtual { p1 }, $BOOKMARK_ID_TYPE->getType()I
                move-result v0
                if-nez v0, :default_parent
                invoke-virtual { p1 }, $BOOKMARK_ID_TYPE->getId()J
                move-result-wide v0
                goto :do_add
                :default_parent
                const-wide/16 v0, 0x2
                :do_add
                invoke-static { v0, v1, p2, p3 }, $STORE_CLASS->addFolder(JILjava/lang/String;)$ADD_RESULT_CLASS
                move-result-object v2
                if-eqz v2, :add_failed
                iget-object v3, v2, $ADD_RESULT_CLASS->parentSnapshot:$NODE_SNAPSHOT_CLASS
                invoke-static { v3 }, $buildBookmarkItemSmali
                move-result-object v3
                if-eqz v3, :notify_changed
                iget v4, v2, $ADD_RESULT_CLASS->index:I
                const/4 v5, 0x0
                invoke-virtual { p0, v3, v4, v5 }, $BOOKMARK_BRIDGE_TYPE->bookmarkNodeAdded(${BOOKMARK_ITEM_TYPE}IZ)V
                goto :make_id
                :notify_changed
                invoke-virtual { p0 }, $BOOKMARK_BRIDGE_TYPE->bookmarkModelChanged()V
                :make_id
                iget-wide v0, v2, $ADD_RESULT_CLASS->newId:J
                invoke-static { v0, v1 }, $makeIdSmali
                move-result-object v4
                return-object v4
                :add_failed
                const/4 v2, 0x0
                return-object v2
            """,
        )

        // Helper 7b (0-scratch-reg wrapper for inlined Luw1.l): morpheVaultAddFolderIfVault(BookmarkBridge, BookmarkId, String)V
        val vaultAddFolderIfVaultSmali = bridgeClass.addSyntheticStaticMethod(
            name = M_VAULT_ADD_FOLDER_IF_VAULT,
            paramTypes = listOf(BOOKMARK_BRIDGE_TYPE, BOOKMARK_ID_TYPE, "Ljava/lang/String;"),
            returnType = "V",
            registerCount = 5, // v0..v1 locals, p0=v2, p1=v3, p2=v4
            bodySmali = """
                if-eqz p0, :done
                if-eqz p1, :done
                iget-boolean v0, p0, $isVaultFieldSmali
                if-eqz v0, :done
                const/4 v1, 0x0
                invoke-static { p0, p1, v1, p2 }, $vaultAddFolderSmali
                :done
                return-void
            """,
        )

        // Helper 8: morpheVaultDeleteBookmark(BookmarkBridge, BookmarkId)V
        val vaultDeleteBookmarkSmali = bridgeClass.addSyntheticStaticMethod(
            name = M_VAULT_DELETE_BOOKMARK,
            paramTypes = listOf(BOOKMARK_BRIDGE_TYPE, BOOKMARK_ID_TYPE),
            returnType = "V",
            registerCount = 8, // v0..v5 locals, p0=v6, p1=v7
            bodySmali = """
                if-eqz p1, :done
                invoke-virtual { p1 }, $BOOKMARK_ID_TYPE->getId()J
                move-result-wide v0
                invoke-virtual { p1 }, $BOOKMARK_ID_TYPE->getType()I
                move-result v2
                invoke-static { v0, v1, v2 }, $STORE_CLASS->deleteBookmark(JI)$DELETE_RESULT_CLASS
                move-result-object v3
                if-eqz v3, :done
                iget-object v4, v3, $DELETE_RESULT_CLASS->parentSnapshot:$NODE_SNAPSHOT_CLASS
                invoke-static { v4 }, $buildBookmarkItemSmali
                move-result-object v4
                iget-object v5, v3, $DELETE_RESULT_CLASS->removedSnapshot:$NODE_SNAPSHOT_CLASS
                invoke-static { v5 }, $buildBookmarkItemSmali
                move-result-object v5
                if-eqz v4, :fallback_changed
                if-eqz v5, :fallback_changed
                iget v2, v3, $DELETE_RESULT_CLASS->oldIndex:I
                invoke-virtual { p0, v4, v2, v5 }, $BOOKMARK_BRIDGE_TYPE->bookmarkNodeRemoved(${BOOKMARK_ITEM_TYPE}I${BOOKMARK_ITEM_TYPE})V
                return-void
                :fallback_changed
                invoke-virtual { p0 }, $BOOKMARK_BRIDGE_TYPE->bookmarkModelChanged()V
                :done
                return-void
            """,
        )

        // Helper 9: morpheVaultDeleteBookmarks(BookmarkBridge, [BookmarkId)V (batched single JSON flush)
        val vaultDeleteBookmarksSmali = bridgeClass.addSyntheticStaticMethod(
            name = M_VAULT_DELETE_BOOKMARKS,
            paramTypes = listOf(BOOKMARK_BRIDGE_TYPE, "[$BOOKMARK_ID_TYPE"),
            returnType = "V",
            registerCount = 5, // v0..v2 locals, p0=v3, p1=v4
            bodySmali = """
                if-eqz p1, :done
                array-length v0, p1
                if-lez v0, :done
                invoke-static {}, $STORE_CLASS->beginBatch()V
                const/4 v1, 0x0
                :loop
                if-ge v1, v0, :finish
                aget-object v2, p1, v1
                invoke-static { p0, v2 }, $vaultDeleteBookmarkSmali
                add-int/lit8 v1, v1, 0x1
                goto :loop
                :finish
                invoke-static {}, $STORE_CLASS->endBatch()V
                :done
                return-void
            """,
        )

        // Helper 10: morpheVaultExists(BookmarkId)Z
        val vaultExistsSmali = bridgeClass.addSyntheticStaticMethod(
            name = M_VAULT_EXISTS,
            paramTypes = listOf(BOOKMARK_ID_TYPE),
            returnType = "Z",
            registerCount = 4, // v0..v2 locals, p0=v3
            bodySmali = """
                if-eqz p0, :ret_false
                invoke-virtual { p0 }, $BOOKMARK_ID_TYPE->getId()J
                move-result-wide v0
                invoke-virtual { p0 }, $BOOKMARK_ID_TYPE->getType()I
                move-result v2
                invoke-static { v0, v1, v2 }, $STORE_CLASS->exists(JI)Z
                move-result v0
                return v0
                :ret_false
                const/4 v0, 0x0
                return v0
            """,
        )

        // Helper 11: morpheVaultGetById(BookmarkId)BookmarkItem
        val vaultGetByIdSmali = bridgeClass.addSyntheticStaticMethod(
            name = M_VAULT_GET_BY_ID,
            paramTypes = listOf(BOOKMARK_ID_TYPE),
            returnType = BOOKMARK_ITEM_TYPE,
            registerCount = 4, // v0..v2 locals, p0=v3
            bodySmali = """
                if-eqz p0, :ret_null
                invoke-virtual { p0 }, $BOOKMARK_ID_TYPE->getId()J
                move-result-wide v0
                invoke-virtual { p0 }, $BOOKMARK_ID_TYPE->getType()I
                move-result v2
                invoke-static { v0, v1, v2 }, $STORE_CLASS->getNodeSnapshot(JI)$NODE_SNAPSHOT_CLASS
                move-result-object v0
                invoke-static { v0 }, $buildBookmarkItemSmali
                move-result-object v0
                return-object v0
                :ret_null
                const/4 v0, 0x0
                return-object v0
            """,
        )

        // Helper 12: morpheVaultGetChildCount(BookmarkId)I
        val vaultGetChildCountSmali = bridgeClass.addSyntheticStaticMethod(
            name = M_VAULT_GET_CHILD_COUNT,
            paramTypes = listOf(BOOKMARK_ID_TYPE),
            returnType = "I",
            registerCount = 4, // v0..v2 locals, p0=v3
            bodySmali = """
                if-eqz p0, :ret_zero
                invoke-virtual { p0 }, $BOOKMARK_ID_TYPE->getId()J
                move-result-wide v0
                invoke-virtual { p0 }, $BOOKMARK_ID_TYPE->getType()I
                move-result v2
                invoke-static { v0, v1, v2 }, $STORE_CLASS->getChildCount(JI)I
                move-result v0
                return v0
                :ret_zero
                const/4 v0, 0x0
                return v0
            """,
        )

        // Helper 13: morpheVaultGetChildIds(BookmarkId)ArrayList
        val vaultGetChildIdsSmali = bridgeClass.addSyntheticStaticMethod(
            name = M_VAULT_GET_CHILD_IDS,
            paramTypes = listOf(BOOKMARK_ID_TYPE),
            returnType = "Ljava/util/ArrayList;",
            registerCount = 4, // v0..v2 locals, p0=v3
            bodySmali = """
                if-eqz p0, :ret_empty
                invoke-virtual { p0 }, $BOOKMARK_ID_TYPE->getId()J
                move-result-wide v0
                invoke-virtual { p0 }, $BOOKMARK_ID_TYPE->getType()I
                move-result v2
                invoke-static { v0, v1, v2 }, $STORE_CLASS->getChildIds(JI)[J
                move-result-object v0
                invoke-static { v0 }, $longArrayToIdListSmali
                move-result-object v0
                return-object v0
                :ret_empty
                new-instance v0, Ljava/util/ArrayList;
                invoke-direct { v0 }, Ljava/util/ArrayList;-><init>()V
                return-object v0
            """,
        )

        // Helper 14: morpheVaultGetTopLevelFolders()ArrayList
        val vaultGetTopLevelSmali = bridgeClass.addSyntheticStaticMethod(
            name = M_VAULT_GET_TOP_LEVEL,
            paramTypes = emptyList(),
            returnType = "Ljava/util/ArrayList;",
            registerCount = 1, // v0
            bodySmali = """
                invoke-static {}, $STORE_CLASS->getTopLevelFolderIds()[J
                move-result-object v0
                invoke-static { v0 }, $longArrayToIdListSmali
                move-result-object v0
                return-object v0
            """,
        )

        // Helper 15: morpheVaultGetBookmarkIdForTab(Tab)BookmarkId
        val vaultGetIdForTabSmali = bridgeClass.addSyntheticStaticMethod(
            name = M_VAULT_GET_ID_FOR_TAB,
            paramTypes = listOf(TAB_TYPE),
            returnType = BOOKMARK_ID_TYPE,
            registerCount = 5, // v0..v3 locals (v0..v1 id, v2..v3 0L), p0=v4
            bodySmali = """
                if-eqz p0, :not_found
                invoke-interface { p0 }, ${tabGetUrlRef.toSmali()}
                move-result-object v0
                if-eqz v0, :not_found
                invoke-virtual { v0 }, ${gurlGetSpec.toSmali()}
                move-result-object v0
                invoke-static { v0 }, $STORE_CLASS->findBookmarkByUrl(Ljava/lang/String;)J
                move-result-wide v0
                const-wide/16 v2, 0x0
                cmp-long v2, v0, v2
                if-lez v2, :not_found
                invoke-static { v0, v1 }, $makeIdSmali
                move-result-object v0
                return-object v0
                :not_found
                const/4 v0, 0x0
                return-object v0
            """,
        )

        // Helper 16: morpheVaultSetTitle(BookmarkBridge, BookmarkId, String)V (self-guards isVault)
        val vaultSetTitleSmali = bridgeClass.addSyntheticStaticMethod(
            name = M_VAULT_SET_TITLE,
            paramTypes = listOf(BOOKMARK_BRIDGE_TYPE, BOOKMARK_ID_TYPE, "Ljava/lang/String;"),
            returnType = "V",
            registerCount = 6, // v0..v2 locals, p0=v3, p1=v4, p2=v5
            bodySmali = """
                if-eqz p0, :done
                if-eqz p1, :done
                iget-boolean v0, p0, $isVaultFieldSmali
                if-eqz v0, :done
                invoke-virtual { p1 }, $BOOKMARK_ID_TYPE->getId()J
                move-result-wide v0
                invoke-virtual { p1 }, $BOOKMARK_ID_TYPE->getType()I
                move-result v2
                invoke-static { v0, v1, v2, p2 }, $STORE_CLASS->setTitle(JILjava/lang/String;)$NODE_SNAPSHOT_CLASS
                move-result-object v0
                if-eqz v0, :done
                invoke-static { v0 }, $buildBookmarkItemSmali
                move-result-object v0
                if-eqz v0, :fallback_changed
                invoke-virtual { p0, v0 }, $BOOKMARK_BRIDGE_TYPE->bookmarkNodeChanged($BOOKMARK_ITEM_TYPE)V
                return-void
                :fallback_changed
                invoke-virtual { p0 }, $BOOKMARK_BRIDGE_TYPE->bookmarkModelChanged()V
                :done
                return-void
            """,
        )

        // Helper 17: morpheVaultSetUrl(BookmarkBridge, BookmarkId, GURL)V (self-guards isVault)
        val vaultSetUrlSmali = bridgeClass.addSyntheticStaticMethod(
            name = M_VAULT_SET_URL,
            paramTypes = listOf(BOOKMARK_BRIDGE_TYPE, BOOKMARK_ID_TYPE, GURL_TYPE),
            returnType = "V",
            registerCount = 7, // v0..v3 locals, p0=v4, p1=v5, p2=v6
            bodySmali = """
                if-eqz p0, :done
                if-eqz p1, :done
                if-eqz p2, :done
                iget-boolean v0, p0, $isVaultFieldSmali
                if-eqz v0, :done
                invoke-virtual { p2 }, ${gurlGetSpec.toSmali()}
                move-result-object v3
                invoke-virtual { p1 }, $BOOKMARK_ID_TYPE->getId()J
                move-result-wide v0
                invoke-virtual { p1 }, $BOOKMARK_ID_TYPE->getType()I
                move-result v2
                invoke-static { v0, v1, v2, v3 }, $STORE_CLASS->setUrl(JILjava/lang/String;)$NODE_SNAPSHOT_CLASS
                move-result-object v0
                if-eqz v0, :done
                invoke-static { v0 }, $buildBookmarkItemSmali
                move-result-object v0
                if-eqz v0, :fallback_changed
                invoke-virtual { p0, v0 }, $BOOKMARK_BRIDGE_TYPE->bookmarkNodeChanged($BOOKMARK_ITEM_TYPE)V
                return-void
                :fallback_changed
                invoke-virtual { p0 }, $BOOKMARK_BRIDGE_TYPE->bookmarkModelChanged()V
                :done
                return-void
            """,
        )

        // Helper 18: morpheVaultMoveBookmark(BookmarkBridge, BookmarkId, BookmarkId, I)V (self-guards isVault)
        val vaultMoveSmali = bridgeClass.addSyntheticStaticMethod(
            name = M_VAULT_MOVE,
            paramTypes = listOf(BOOKMARK_BRIDGE_TYPE, BOOKMARK_ID_TYPE, BOOKMARK_ID_TYPE, "I"),
            returnType = "V",
            registerCount = 10, // v0..v5 locals, p0..p3 = v6..v9
            bodySmali = """
                if-eqz p0, :done
                if-eqz p1, :done
                if-eqz p2, :done
                iget-boolean v0, p0, $isVaultFieldSmali
                if-eqz v0, :done
                invoke-virtual { p1 }, $BOOKMARK_ID_TYPE->getType()I
                move-result v0
                if-nez v0, :done
                invoke-virtual { p2 }, $BOOKMARK_ID_TYPE->getType()I
                move-result v0
                if-nez v0, :done
                invoke-virtual { p1 }, $BOOKMARK_ID_TYPE->getId()J
                move-result-wide v0
                invoke-virtual { p2 }, $BOOKMARK_ID_TYPE->getId()J
                move-result-wide v2
                invoke-static { v0, v1, v2, v3, p3 }, $STORE_CLASS->moveBookmark(JJI)$MOVE_RESULT_CLASS
                move-result-object v4
                if-eqz v4, :done
                iget-object v0, v4, $MOVE_RESULT_CLASS->oldParentSnapshot:$NODE_SNAPSHOT_CLASS
                invoke-static { v0 }, $buildBookmarkItemSmali
                move-result-object v0
                iget-object v2, v4, $MOVE_RESULT_CLASS->newParentSnapshot:$NODE_SNAPSHOT_CLASS
                invoke-static { v2 }, $buildBookmarkItemSmali
                move-result-object v2
                if-eqz v0, :fallback_changed
                if-eqz v2, :fallback_changed
                iget v1, v4, $MOVE_RESULT_CLASS->oldIndex:I
                iget v3, v4, $MOVE_RESULT_CLASS->newIndex:I
                invoke-virtual { p0, v0, v1, v2, v3 }, $BOOKMARK_BRIDGE_TYPE->bookmarkNodeMoved(${BOOKMARK_ITEM_TYPE}I${BOOKMARK_ITEM_TYPE}I)V
                return-void
                :fallback_changed
                invoke-virtual { p0 }, $BOOKMARK_BRIDGE_TYPE->bookmarkModelChanged()V
                :done
                return-void
            """,
        )

        // Helper 19: morpheVaultReorderChildren(BookmarkBridge, BookmarkId, [J)V (self-guards isVault)
        val vaultReorderSmali = bridgeClass.addSyntheticStaticMethod(
            name = M_VAULT_REORDER,
            paramTypes = listOf(BOOKMARK_BRIDGE_TYPE, BOOKMARK_ID_TYPE, "[J"),
            returnType = "V",
            registerCount = 5, // v0..v1 locals, p0=v2, p1=v3, p2=v4
            bodySmali = """
                if-eqz p0, :done
                if-eqz p1, :done
                if-eqz p2, :done
                iget-boolean v0, p0, $isVaultFieldSmali
                if-eqz v0, :done
                invoke-virtual { p1 }, $BOOKMARK_ID_TYPE->getType()I
                move-result v0
                if-nez v0, :done
                invoke-virtual { p1 }, $BOOKMARK_ID_TYPE->getId()J
                move-result-wide v0
                invoke-static { v0, v1, p2 }, $STORE_CLASS->reorderChildren(J[J)$NODE_SNAPSHOT_CLASS
                move-result-object v0
                if-eqz v0, :done
                invoke-static { v0 }, $buildBookmarkItemSmali
                move-result-object v0
                if-eqz v0, :fallback_changed
                invoke-virtual { p0, v0 }, $BOOKMARK_BRIDGE_TYPE->bookmarkNodeChildrenReordered($BOOKMARK_ITEM_TYPE)V
                return-void
                :fallback_changed
                invoke-virtual { p0 }, $BOOKMARK_BRIDGE_TYPE->bookmarkModelChanged()V
                :done
                return-void
            """,
        )

        // Helper 20: morpheVaultSearch(String, I)ArrayList
        val vaultSearchSmali = bridgeClass.addSyntheticStaticMethod(
            name = M_VAULT_SEARCH,
            paramTypes = listOf("Ljava/lang/String;", "I"),
            returnType = "Ljava/util/ArrayList;",
            registerCount = 3, // v0 local, p0=v1, p1=v2
            bodySmali = """
                invoke-static { p0, p1 }, $STORE_CLASS->search(Ljava/lang/String;I)[J
                move-result-object v0
                invoke-static { v0 }, $longArrayToIdListSmali
                move-result-object v0
                return-object v0
            """,
        )

        // Helper 21: morpheVaultGetTotalBookmarkCount(BookmarkId)I
        val vaultTotalCountSmali = bridgeClass.addSyntheticStaticMethod(
            name = M_VAULT_TOTAL_COUNT,
            paramTypes = listOf(BOOKMARK_ID_TYPE),
            returnType = "I",
            registerCount = 4, // v0..v2 locals, p0=v3
            bodySmali = """
                if-eqz p0, :ret_zero
                invoke-virtual { p0 }, $BOOKMARK_ID_TYPE->getId()J
                move-result-wide v0
                invoke-virtual { p0 }, $BOOKMARK_ID_TYPE->getType()I
                move-result v2
                invoke-static { v0, v1, v2 }, $STORE_CLASS->getTotalBookmarkCount(JI)I
                move-result v0
                return v0
                :ret_zero
                const/4 v0, 0x0
                return v0
            """,
        )

        // Helper 22: morpheImportNormalFolderRecursive(BookmarkModel, BookmarkId, J)I
        val importRecursiveSmali = bridgeClass.addSyntheticStaticMethod(
            name = M_IMPORT_NORMAL_RECURSIVE,
            paramTypes = listOf(BOOKMARK_MODEL_TYPE, BOOKMARK_ID_TYPE, "J"),
            returnType = "I",
            registerCount = 12, // v0..v7 locals, p0=v8, p1=v9, p2..p3=v10..v11
            bodySmali = """
                const/4 v0, 0x0
                if-eqz p0, :done
                if-eqz p1, :done
                invoke-virtual { p0, p1 }, ${bridgeGetChildIds.toSmali()}
                move-result-object v1
                if-eqz v1, :done
                invoke-virtual { v1 }, Ljava/util/ArrayList;->size()I
                move-result v2
                const/4 v3, 0x0
                :loop
                if-ge v3, v2, :done
                invoke-virtual { v1, v3 }, Ljava/util/ArrayList;->get(I)Ljava/lang/Object;
                move-result-object v4
                check-cast v4, $BOOKMARK_ID_TYPE
                if-eqz v4, :next_item
                invoke-virtual { v4 }, $BOOKMARK_ID_TYPE->getType()I
                move-result v5
                if-nez v5, :next_item
                invoke-virtual { p0, v4 }, ${bridgeGetById.toSmali()}
                move-result-object v5
                if-eqz v5, :next_item
                iget-boolean v6, v5, ${itemIsManagedField.toSmali()}
                if-nez v6, :next_item
                iget-boolean v6, v5, ${itemIsFolderField.toSmali()}
                if-eqz v6, :is_bookmark
                iget-object v6, v5, ${itemTitleField.toSmali()}
                invoke-static { p2, p3, v6 }, $STORE_CLASS->findOrCreateChildFolder(JLjava/lang/String;)J
                move-result-wide v6
                invoke-static { p0, v4, v6, v7 }, $BOOKMARK_BRIDGE_TYPE->$M_IMPORT_NORMAL_RECURSIVE($BOOKMARK_MODEL_TYPE${BOOKMARK_ID_TYPE}J)I
                move-result v4
                add-int/2addr v0, v4
                goto :next_item
                :is_bookmark
                iget-object v6, v5, ${itemUrlField.toSmali()}
                if-eqz v6, :next_item
                invoke-virtual { v6 }, ${gurlGetSpec.toSmali()}
                move-result-object v6
                iget-object v7, v5, ${itemTitleField.toSmali()}
                invoke-static { p2, p3, v7, v6 }, $STORE_CLASS->addBookmarkIfMissing(JLjava/lang/String;Ljava/lang/String;)Z
                move-result v4
                if-eqz v4, :next_item
                add-int/lit8 v0, v0, 0x1
                :next_item
                add-int/lit8 v3, v3, 0x1
                goto :loop
                :done
                return v0
            """,
        )

        // Helper 23: morpheImportFromNormalModel(Profile incognitoProfile)I
        // Note: Callers invoke inside normalModel.f(Runnable) so normalModel is guaranteed loaded.
        val importFromNormalSmali = bridgeClass.addSyntheticStaticMethod(
            name = M_IMPORT_FROM_NORMAL,
            paramTypes = listOf(PROFILE_TYPE_BM),
            returnType = "I",
            registerCount = 14, // v0..v12 locals, p0=v13
            bodySmali = """
                const/4 v0, 0x0
                if-eqz p0, :ret_zero
                invoke-virtual { p0 }, ${profileGetOriginal.toSmali()}
                move-result-object v1
                if-eqz v1, :ret_zero
                invoke-static { v1 }, ${modelGetForProfile.toSmali()}
                move-result-object v2
                if-eqz v2, :ret_zero
                iget-boolean v3, v2, ${bridgeIsLoadedField.toSmali()}
                if-eqz v3, :ret_zero
                invoke-virtual { v2 }, ${bridgeGetRootFolder.toSmali()}
                move-result-object v3
                if-eqz v3, :ret_zero
                invoke-virtual { v2 }, ${bridgeGetMobileFolder.toSmali()}
                move-result-object v4
                invoke-virtual { v2, v3 }, ${bridgeGetChildIds.toSmali()}
                move-result-object v5
                if-eqz v5, :ret_zero
                invoke-static {}, $STORE_CLASS->beginBatch()V
                invoke-virtual { v5 }, Ljava/util/ArrayList;->size()I
                move-result v6
                const/4 v7, 0x0
                :loop
                if-ge v7, v6, :finish
                invoke-virtual { v5, v7 }, Ljava/util/ArrayList;->get(I)Ljava/lang/Object;
                move-result-object v8
                check-cast v8, $BOOKMARK_ID_TYPE
                if-eqz v8, :next_top
                invoke-virtual { v8 }, $BOOKMARK_ID_TYPE->getType()I
                move-result v9
                if-nez v9, :next_top
                if-eqz v4, :check_other
                invoke-virtual { v8, v4 }, $BOOKMARK_ID_TYPE->equals(Ljava/lang/Object;)Z
                move-result v9
                if-eqz v9, :check_other
                const-wide/16 v10, 0x2
                invoke-static { v2, v8, v10, v11 }, $importRecursiveSmali
                move-result v9
                add-int/2addr v0, v9
                goto :next_top
                :check_other
                invoke-virtual { v2, v8 }, ${bridgeGetById.toSmali()}
                move-result-object v9
                if-eqz v9, :next_top
                iget-boolean v10, v9, ${itemIsManagedField.toSmali()}
                if-nez v10, :next_top
                iget-boolean v10, v9, ${itemIsFolderField.toSmali()}
                if-eqz v10, :loose_bookmark
                invoke-virtual { v2, v8 }, ${bridgeGetChildCount.toSmali()}
                move-result v10
                if-lez v10, :next_top
                iget-object v10, v9, ${itemTitleField.toSmali()}
                const-wide/16 v11, 0x2
                invoke-static { v11, v12, v10 }, $STORE_CLASS->findOrCreateChildFolder(JLjava/lang/String;)J
                move-result-wide v10
                invoke-static { v2, v8, v10, v11 }, $importRecursiveSmali
                move-result v9
                add-int/2addr v0, v9
                goto :next_top
                :loose_bookmark
                iget-object v10, v9, ${itemUrlField.toSmali()}
                if-eqz v10, :next_top
                invoke-virtual { v10 }, ${gurlGetSpec.toSmali()}
                move-result-object v10
                iget-object v9, v9, ${itemTitleField.toSmali()}
                const-wide/16 v11, 0x2
                invoke-static { v11, v12, v9, v10 }, $STORE_CLASS->addBookmarkIfMissing(JLjava/lang/String;Ljava/lang/String;)Z
                move-result v9
                if-eqz v9, :next_top
                add-int/lit8 v0, v0, 0x1
                :next_top
                add-int/lit8 v7, v7, 0x1
                goto :loop
                :finish
                invoke-static {}, $STORE_CLASS->endBatch()V
                invoke-static { p0 }, $getOrCreateVaultSmali
                move-result-object v1
                invoke-virtual { v1 }, $BOOKMARK_BRIDGE_TYPE->bookmarkModelChanged()V
                :ret_zero
                return v0
            """,
        )

        // Helper 24 (0-scratch-reg launcher helper): morphePrepareLaunch(Profile)V
        val prepareLaunchSmali = bridgeClass.addSyntheticStaticMethod(
            name = M_PREPARE_LAUNCH,
            paramTypes = listOf(PROFILE_TYPE_BM),
            returnType = "V",
            registerCount = 2, // v0, p0=v1
            bodySmali = """
                invoke-static { p0 }, $isPrimaryIncognitoSmali
                move-result v0
                invoke-static { v0 }, $VAULT_STATE_CLASS->prepareBookmarkActivityLaunch(Z)V
                return-void
            """,
        )

        // =====================================================================
        // STAGE 1: Hook BookmarkModel & BookmarkBridge Methods (All Index 0)
        // =====================================================================

        // 1. BookmarkModel.z(Profile) -> return vault singleton for Primary Incognito.
        modelGetForProfile.addInstructionsWithLabels(
            0,
            """
                invoke-static { p0 }, $isPrimaryIncognitoSmali
                move-result v0
                if-eqz v0, :morphe_normal
                invoke-static { p0 }, $getOrCreateVaultSmali
                move-result-object v0
                return-object v0
                :morphe_normal
            """.trimIndent(),
        )

        // 2. BookmarkModel.A(Tab) -> look up tab URL in vault.
        modelGetIdForTab.addInstructionsWithLabels(
            0,
            """
                iget-boolean v0, p0, $isVaultFieldSmali
                if-eqz v0, :morphe_normal
                invoke-static { p1 }, $vaultGetIdForTabSmali
                move-result-object v0
                return-object v0
                :morphe_normal
            """.trimIndent(),
        )

        // 3. BookmarkModel.x(Lo52, BookmarkId[]) -> commit vault deletes immediately (no Undo snackbar).
        modelDeleteBookmarks.addInstructionsWithLabels(
            0,
            """
                iget-boolean v0, p0, $isVaultFieldSmali
                if-eqz v0, :morphe_normal
                invoke-static { p0, p2 }, $vaultDeleteBookmarksSmali
                return-void
                :morphe_normal
            """.trimIndent(),
        )

        // 4. BookmarkBridge.a(parent, index, title, url) -> addBookmark in vault.
        val addInvoke = if ((bridgeAddBookmark.implementation?.registerCount ?: 0) <= 16) {
            "invoke-static { p0, p1, p2, p3, p4 }, $vaultAddBookmarkSmali"
        } else {
            "invoke-static/range { p0 .. p4 }, $vaultAddBookmarkSmali"
        }
        bridgeAddBookmark.addInstructionsWithLabels(
            0,
            """
                iget-boolean v0, p0, $isVaultFieldSmali
                if-eqz v0, :morphe_normal
                $addInvoke
                move-result-object v0
                return-object v0
                :morphe_normal
            """.trimIndent(),
        )

        // 5. BookmarkBridge.c() -> isAccountBookmarkModel = false (prevents c == 0L native crash).
        bridgeIsAccountModel.addInstructionsWithLabels(
            0,
            """
                iget-boolean v0, p0, $isVaultFieldSmali
                if-eqz v0, :morphe_normal
                const/4 v0, 0x0
                return v0
                :morphe_normal
            """.trimIndent(),
        )

        // 6. BookmarkBridge.d(id) -> deleteBookmark in vault.
        bridgeDeleteBookmark.addInstructionsWithLabels(
            0,
            """
                iget-boolean v0, p0, $isVaultFieldSmali
                if-eqz v0, :morphe_normal
                invoke-static { p0, p1 }, $vaultDeleteBookmarkSmali
                return-void
                :morphe_normal
            """.trimIndent(),
        )

        // 7. BookmarkBridge.e(id) -> doesBookmarkExist in vault.
        bridgeDoesExist.addInstructionsWithLabels(
            0,
            """
                iget-boolean v0, p0, $isVaultFieldSmali
                if-eqz v0, :morphe_normal
                invoke-static { p1 }, $vaultExistsSmali
                move-result v0
                return v0
                :morphe_normal
            """.trimIndent(),
        )

        // 8. BookmarkBridge.j(id) -> getBookmarkById from vault.
        bridgeGetById.addInstructionsWithLabels(
            0,
            """
                iget-boolean v0, p0, $isVaultFieldSmali
                if-eqz v0, :morphe_normal
                invoke-static { p1 }, $vaultGetByIdSmali
                move-result-object v0
                return-object v0
                :morphe_normal
            """.trimIndent(),
        )

        // 9. BookmarkBridge.k(id) -> getChildCount from vault.
        bridgeGetChildCount.addInstructionsWithLabels(
            0,
            """
                iget-boolean v0, p0, $isVaultFieldSmali
                if-eqz v0, :morphe_normal
                invoke-static { p1 }, $vaultGetChildCountSmali
                move-result v0
                return v0
                :morphe_normal
            """.trimIndent(),
        )

        // 10. BookmarkBridge.l(id) -> getChildIds from vault.
        bridgeGetChildIds.addInstructionsWithLabels(
            0,
            """
                iget-boolean v0, p0, $isVaultFieldSmali
                if-eqz v0, :morphe_normal
                invoke-static { p1 }, $vaultGetChildIdsSmali
                move-result-object v0
                return-object v0
                :morphe_normal
            """.trimIndent(),
        )

        // 11. BookmarkBridge.m() -> getDefaultBookmarkFolder = MOBILE_ID (2L).
        bridgeGetDefaultFolder.addInstructionsWithLabels(
            0,
            """
                iget-boolean v0, p0, $isVaultFieldSmali
                if-eqz v0, :morphe_normal
                const-wide/16 v0, 0x2
                invoke-static { v0, v1 }, $makeIdSmali
                move-result-object v0
                return-object v0
                :morphe_normal
            """.trimIndent(),
        )

        // 12. BookmarkBridge.r() -> getMobileFolderId = MOBILE_ID (2L).
        bridgeGetMobileFolder.addInstructionsWithLabels(
            0,
            """
                iget-boolean v0, p0, $isVaultFieldSmali
                if-eqz v0, :morphe_normal
                const-wide/16 v0, 0x2
                invoke-static { v0, v1 }, $makeIdSmali
                move-result-object v0
                return-object v0
                :morphe_normal
            """.trimIndent(),
        )

        // 13. BookmarkBridge.t() -> getRootFolderId = ROOT_ID (1L).
        bridgeGetRootFolder.addInstructionsWithLabels(
            0,
            """
                iget-boolean v0, p0, $isVaultFieldSmali
                if-eqz v0, :morphe_normal
                const-wide/16 v0, 0x1
                invoke-static { v0, v1 }, $makeIdSmali
                move-result-object v0
                return-object v0
                :morphe_normal
            """.trimIndent(),
        )

        // 14. BookmarkBridge.u(I) -> getTopLevelFolderIds = [MOBILE_ID].
        bridgeGetTopLevel.addInstructionsWithLabels(
            0,
            """
                iget-boolean v0, p0, $isVaultFieldSmali
                if-eqz v0, :morphe_normal
                invoke-static {}, $vaultGetTopLevelSmali
                move-result-object v0
                return-object v0
                :morphe_normal
            """.trimIndent(),
        )

        // =====================================================================
        // STAGE 2: Dynamic Resolution of Activities, Coordinator, Menus & SAF
        // =====================================================================

        // 2a. Bare screenshot policy Lsqd.g(Profile, Z)Z
        val screenshotPolicySmali = vaultScreenshotPolicyFingerprint.method.toSmali()

        // 2b. Walk BookmarkActivity superclass chain to Ll03 (ChromeBaseAppCompatActivity)
        var cursorType: String? = BOOKMARK_ACTIVITY_TYPE
        var l03ClassDef: ClassDef? = null
        while (cursorType != null && cursorType != "Ljava/lang/Object;") {
            val cd = findClassDefOrNull(cursorType) ?: break
            val hasNightMode = cd.methods.any { m ->
                m.parameterTypes.isEmpty() && m.returnType == "V" &&
                    (m.implementation?.instructions?.any { insn ->
                        insn.isInvokeOpcode() &&
                            ((insn as ReferenceInstruction).reference as MethodReference).definingClass == NIGHT_MODE_UTILS_TYPE
                    } == true)
            }
            if (hasNightMode) {
                l03ClassDef = cd
                break
            }
            cursorType = cd.superclass
        }
        if (l03ClassDef == null) {
            throw PatchException("Ll03 (NightModeUtils caller superclass) not found from BookmarkActivity.")
        }
        val l03Class = mutableClassDefBy(l03ClassDef.type)

        val l03ApplyConfigMethod = l03Class.methods.singleOrNull { m ->
            !m.isStatic() &&
                m.parameterTypes == listOf("Landroid/content/Context;", "Landroid/content/res/Configuration;") &&
                m.returnType == "Z" &&
                (m.implementation?.instructions?.any {
                    it.constStringOrNull() == "Android.Automotive.UiScalingFactor"
                } == true)
        } ?: throw PatchException("Ll03.P0(Context, Configuration)Z not found.")

        val l03ApplyThemeMethod = l03Class.methods.singleOrNull { m ->
            !m.isStatic() && m.parameterTypes.isEmpty() && m.returnType == "V" &&
                (m.implementation?.instructions?.any { insn ->
                    insn.isInvokeOpcode() &&
                        ((insn as ReferenceInstruction).reference as MethodReference).definingClass == NIGHT_MODE_UTILS_TYPE
                } == true)
        } ?: throw PatchException("Ll03.R0()V not found.")

        // 2c. BookmarkActivity, BookmarkEditActivity, BookmarkFolderPickerActivity
        val bookmarkActivityClass = mutableClassDefBy(BOOKMARK_ACTIVITY_TYPE)
        val bookmarkActivityS1 = bookmarkActivityClass.methods.singleOrNull {
            !it.isStatic() && it.parameterTypes == listOf(PROFILE_TYPE_BM) && it.returnType == "V"
        } ?: throw PatchException("BookmarkActivity.s1(Profile)V not found.")

        val bookmarkEditClass = mutableClassDefBy(BOOKMARK_EDIT_ACTIVITY_TYPE)
        val bookmarkEditS1 = bookmarkEditClass.methods.singleOrNull {
            !it.isStatic() && it.parameterTypes == listOf(PROFILE_TYPE_BM) && it.returnType == "V"
        } ?: throw PatchException("BookmarkEditActivity.s1(Profile)V not found.")
        val bookmarkEditV1 = bookmarkEditClass.methods.singleOrNull { m ->
            !m.isStatic() && m.parameterTypes.isEmpty() && m.returnType == "V" &&
                (m.implementation?.instructions?.count { insn ->
                    insn.opcode == Opcode.INVOKE_STATIC_RANGE &&
                        ((insn as ReferenceInstruction).reference as MethodReference).let {
                            it.definingClass == "LJ/N;" && it.parameterTypes == listOf("I", "I", "J", "J", "Ljava/lang/Object;")
                        }
                } == 2)
        } ?: throw PatchException("BookmarkEditActivity.v1()V not found.")

        val folderPickerClass = mutableClassDefBy(BOOKMARK_FOLDER_PICKER_ACTIVITY_TYPE)
        val folderPickerS1 = folderPickerClass.methods.singleOrNull {
            !it.isStatic() && it.parameterTypes == listOf(PROFILE_TYPE_BM) && it.returnType == "V"
        } ?: throw PatchException("BookmarkFolderPickerActivity.s1(Profile)V not found.")

        // Resolve BookmarkBridge.f(Runnable)V from BookmarkFolderPickerActivity.s1
        val bridgeFinishLoadingRef = folderPickerS1.implementation?.instructions?.firstNotNullOfOrNull { insn ->
            if (insn.opcode == Opcode.INVOKE_VIRTUAL) {
                val ref = (insn as ReferenceInstruction).reference as MethodReference
                if (ref.definingClass == BOOKMARK_BRIDGE_TYPE &&
                    ref.parameterTypes == listOf("Ljava/lang/Runnable;") &&
                    ref.returnType == "V"
                ) {
                    ref
                } else {
                    null
                }
            } else {
                null
            }
        } ?: throw PatchException("BookmarkBridge.f(Runnable)V not found via BookmarkFolderPickerActivity.s1.")

        // 2d. Toolbar.getMenu() (r()) — handles R8-narrowed MenuBuilder return types.
        val toolbarDef = classDefBy(TOOLBAR_TYPE)
        val toolbarGetMenuRef = findToolbarGetMenuFromInflate(classDefBy(BOOKMARK_TOOLBAR_TYPE))
            ?: findToolbarGetMenuFromInflate(toolbarDef)
            ?: toolbarDef.methods.firstOrNull {
                !it.isStatic() &&
                    it.parameterTypes.isEmpty() &&
                    implementsOrIsType(it.returnType, "Landroid/view/Menu;")
            }
            ?: throw PatchException("Toolbar.getMenu() (r()) not found.")

        // 2e. Resolve Lp32 opener methods (a, b, c)
        val openerFolderPickerMethod = bookmarkOpenerFolderPickerFingerprint.method
        val openerClass = mutableClassDefBy(openerFolderPickerMethod.definingClass)
        val openerOpenManagerMethod = openerClass.methods.singleOrNull { m ->
            m.implementation?.instructions?.any {
                it.constStringOrNull() == "enhanced_bookmark_last_used_url"
            } == true
        } ?: throw PatchException("Lp32.a (enhanced_bookmark_last_used_url) not found.")
        val openerEditMethod = openerClass.methods.singleOrNull { m ->
            m.isStatic() &&
                m.parameterTypes == listOf("Landroid/content/Context;", PROFILE_TYPE_BM, BOOKMARK_ID_TYPE) &&
                m.returnType == "V"
        } ?: throw PatchException("Lp32.b(Context, Profile, BookmarkId)V not found.")

        // 2f. Resolve Lm22.<init> from BookmarkActivity.s1
        val m22Type = bookmarkActivityS1.implementation?.instructions?.firstNotNullOfOrNull { insn ->
            if (insn.opcode == Opcode.INVOKE_DIRECT_RANGE || insn.opcode == Opcode.INVOKE_DIRECT) {
                val ref = (insn as ReferenceInstruction).reference as MethodReference
                if (ref.name == "<init>" && ref.parameterTypes.size >= 12 &&
                    ref.parameterTypes.contains(WINDOW_ANDROID_TYPE) &&
                    ref.parameterTypes.contains(PROFILE_TYPE_BM)
                ) {
                    ref.definingClass
                } else {
                    null
                }
            } else {
                null
            }
        } ?: throw PatchException("Lm22 type not found from BookmarkActivity.s1.")
        val m22Class = mutableClassDefBy(m22Type)
        val m22Init = m22Class.methods.singleOrNull {
            it.name == "<init>" && it.parameterTypes.contains(PROFILE_TYPE_BM)
        } ?: throw PatchException("Lm22.<init> not found.")
        val m22ProfileParamIdx = m22Init.parameterTypes.indexOf(PROFILE_TYPE_BM)

        // 2g. Resolve Ld52.apply, importMenuItemId, Ln12.a, Lp12, Lh52, Snackbar (Lcve.a + Love.k)
        val toolbarMenuApply = bookmarkToolbarMenuHandlerFingerprint.method
        val toolbarMenuClass = mutableClassDefBy(toolbarMenuApply.definingClass)
        val d52Insns = toolbarMenuApply.implementation?.instructions?.toList()
            ?: throw PatchException("Ld52.apply has no implementation.")

        val h52FieldOnD52 = toolbarMenuClass.instanceFields.singleOrNull { f ->
            val cd = findClassDefOrNull(f.type) ?: return@singleOrNull false
            cd.instanceFields.any { it.type == BOOKMARK_MODEL_TYPE } &&
                cd.instanceFields.any { it.type == PROFILE_TYPE_BM } &&
                cd.instanceFields.any { it.type == "Landroid/app/Activity;" }
        } ?: throw PatchException("Lh52 field on Ld52 not found.")
        val h52Class = mutableClassDefBy(h52FieldOnD52.type)
        val h52ActivityField = h52Class.instanceFields.singleOrNull { it.type == "Landroid/app/Activity;" }
            ?: throw PatchException("Lh52.r (Activity) field not found.")
        val h52ProfileField = h52Class.instanceFields.singleOrNull { it.type == PROFILE_TYPE_BM }
            ?: throw PatchException("Lh52.s (Profile) field not found.")
        val h52ModelField = h52Class.instanceFields.singleOrNull { it.type == BOOKMARK_MODEL_TYPE }
            ?: throw PatchException("Lh52.w (BookmarkModel) field not found.")

        // Resolve WindowAndroid.M calls in Ld52.apply and their callback class Ln12.
        val windowStartIntentIndices = d52Insns.indices.filter { idx ->
            val insn = d52Insns[idx]
            if (insn.opcode != Opcode.INVOKE_VIRTUAL && insn.opcode != Opcode.INVOKE_VIRTUAL_RANGE) {
                return@filter false
            }
            val ref = (insn as ReferenceInstruction).reference as MethodReference
            ref.definingClass == WINDOW_ANDROID_TYPE &&
                ref.returnType == "Z" &&
                ref.parameterTypes.size == 3 &&
                ref.parameterTypes[0] == "Landroid/content/Intent;" &&
                ref.parameterTypes[2] == "Ljava/lang/Integer;"
        }
        if (windowStartIntentIndices.size < 2) {
            throw PatchException("Expected 2 WindowAndroid intent calls (import/export) in Ld52.apply, found ${windowStartIntentIndices.size}.")
        }
        val firstCallbackType =
            ((d52Insns[windowStartIntentIndices[0]] as ReferenceInstruction).reference as MethodReference)
                .parameterTypes[1].toString()
        val n12Type = (windowStartIntentIndices[0] - 1 downTo 0).firstNotNullOfOrNull { idx ->
            val insn = d52Insns[idx]
            if (insn.opcode == Opcode.NEW_INSTANCE) {
                val t = ((insn as ReferenceInstruction).reference as TypeReference).type
                val cd = findClassDefOrNull(t)
                if (cd != null && cd.interfaces.contains(firstCallbackType)) t else null
            } else {
                null
            }
        } ?: throw PatchException("Ln12 (SAF callback class) not found in Ld52.apply.")
        val n12Class = mutableClassDefBy(n12Type)
        val n12OnResult = n12Class.methods.singleOrNull {
            !it.isStatic() && it.parameterTypes == listOf("I", "Landroid/content/Intent;") && it.returnType == "V"
        } ?: throw PatchException("Ln12.a(I, Intent)V not found.")
        val n12IsImportField = n12Class.instanceFields.singleOrNull { it.type == "B" }
            ?: throw PatchException("Ln12.a:B (isImport) field not found.")
        val n12OpenerField = n12Class.instanceFields.singleOrNull { it.type != "B" }
            ?: throw PatchException("Ln12.b (Lp12) field not found.")

        val p12Class = mutableClassDefBy(n12OpenerField.type)
        val p12ActivityField = p12Class.instanceFields.singleOrNull { it.type == "Landroid/app/Activity;" }
            ?: throw PatchException("Lp12.a (Activity) field not found.")
        val p12ProfileField = p12Class.instanceFields.singleOrNull { it.type == PROFILE_TYPE_BM }
            ?: throw PatchException("Lp12.b (Profile) field not found.")
        val h52FileOpenerField = h52Class.instanceFields.singleOrNull { it.type == p12Class.type }
            ?: throw PatchException("Lh52.E (Lp12) field not found.")

        // Resolve Love (SnackbarManager) field on Lp12 & Lh52, plus exact Lcve.a + Love.k directly from Ld52.apply.
        val p12SnackbarField = p12Class.instanceFields.singleOrNull { f ->
            f.type != "Landroid/app/Activity;" &&
                f.type != PROFILE_TYPE_BM &&
                f.type != WINDOW_ANDROID_TYPE &&
                h52Class.instanceFields.any { it.type == f.type }
        } ?: throw PatchException("Lp12.d (SnackbarManager) field not found.")
        val snackbarManagerType = p12SnackbarField.type
        val h52SnackbarField = h52Class.instanceFields.singleOrNull { it.type == snackbarManagerType }
            ?: throw PatchException("Lh52.D (SnackbarManager) field not found.")

        val d52SnackbarShows = d52Insns.mapNotNull { insn ->
            if (insn.opcode == Opcode.INVOKE_VIRTUAL || insn.opcode == Opcode.INVOKE_VIRTUAL_RANGE) {
                val ref = (insn as ReferenceInstruction).reference as MethodReference
                if (ref.definingClass == snackbarManagerType &&
                    ref.returnType == "V" &&
                    ref.parameterTypes.size == 1
                ) {
                    ref
                } else {
                    null
                }
            } else {
                null
            }
        }.distinctBy { it.toSmali() }

        val snackbarShowRef = d52SnackbarShows.singleOrNull { showRef ->
            val sbType = showRef.parameterTypes[0].toString()
            val sbDef = findClassDefOrNull(sbType) ?: return@singleOrNull false
            sbDef.methods.any { m ->
                m.isStatic() && m.returnType == sbType && m.parameterTypes.size == 4 &&
                    m.parameterTypes[0] == "Ljava/lang/CharSequence;" &&
                    m.parameterTypes[2] == "I" &&
                    m.parameterTypes[3] == "I"
            }
        } ?: throw PatchException("SnackbarManager.showSnackbar (Love.k) not uniquely resolved from Ld52.apply.")

        val snackbarType = snackbarShowRef.parameterTypes[0].toString()
        val snackbarMakeRef: MethodReference = d52Insns.mapNotNull { insn ->
            if (insn.opcode == Opcode.INVOKE_STATIC || insn.opcode == Opcode.INVOKE_STATIC_RANGE) {
                val ref = (insn as ReferenceInstruction).reference as MethodReference
                if (ref.definingClass == snackbarType &&
                    ref.returnType == snackbarType &&
                    ref.parameterTypes.size == 4 &&
                    ref.parameterTypes[0] == "Ljava/lang/CharSequence;" &&
                    ref.parameterTypes[2] == "I" &&
                    ref.parameterTypes[3] == "I"
                ) {
                    ref
                } else {
                    null
                }
            } else {
                null
            }
        }.distinctBy { it.toSmali() }.singleOrNull()
            ?: classDefBy(snackbarType).methods.singleOrNull { m ->
                m.isStatic() && m.returnType == snackbarType && m.parameterTypes.size == 4 &&
                    m.parameterTypes[0] == "Ljava/lang/CharSequence;" &&
                    m.parameterTypes[2] == "I" &&
                    m.parameterTypes[3] == "I"
            }
            ?: throw PatchException("Snackbar.make (Lcve.a) not uniquely resolved for $snackbarType.")

        // Resolve importMenuItemId (0x7f01074f) dynamically from Ld52.apply.
        val getItemIdIdx = d52Insns.indexOfFirst { insn ->
            (insn.opcode == Opcode.INVOKE_VIRTUAL &&
                ((insn as ReferenceInstruction).reference as MethodReference).let {
                    it.definingClass == "Ljava/lang/Integer;" && it.name == "intValue" && it.returnType == "I"
                }) ||
                (insn.opcode == Opcode.INVOKE_INTERFACE &&
                    ((insn as ReferenceInstruction).reference as MethodReference).let {
                        it.definingClass == "Landroid/view/MenuItem;" && it.name == "getItemId" && it.returnType == "I"
                    })
        }
        if (getItemIdIdx < 0 || getItemIdIdx + 1 >= d52Insns.size ||
            d52Insns[getItemIdIdx + 1].opcode != Opcode.MOVE_RESULT
        ) {
            throw PatchException("Menu item ID extraction (Integer.intValue / MenuItem.getItemId) not found in Ld52.apply.")
        }
        val d52ItemIdReg = (d52Insns[getItemIdIdx + 1] as OneRegisterInstruction).registerA
        val openDocIdx = d52Insns.indexOfFirst { it.constStringOrNull() == "android.intent.action.OPEN_DOCUMENT" }
        if (openDocIdx < 0) throw PatchException("OPEN_DOCUMENT not found in Ld52.apply.")
        val importMenuItemId = resolveDominatingMenuItemId(d52Insns, openDocIdx, d52ItemIdReg)
        val importMenuItemIdHex = "0x${importMenuItemId.toString(16)}"

        // Resolve Lh52.l(BookmarkId)V (two identical getString(int) calls for root title).
        val h52SetTitleMethod = h52Class.methods.singleOrNull { m ->
            !m.isStatic() && m.parameterTypes == listOf(BOOKMARK_ID_TYPE) && m.returnType == "V" &&
                ((m.implementation?.instructions?.count { insn ->
                    (insn.opcode == Opcode.INVOKE_VIRTUAL || insn.opcode == Opcode.INVOKE_VIRTUAL_RANGE) &&
                        ((insn as ReferenceInstruction).reference as MethodReference).let {
                            it.definingClass == "Landroid/content/res/Resources;" &&
                                it.name == "getString" &&
                                it.parameterTypes == listOf("I")
                        }
                } ?: 0) >= 2)
        } ?: throw PatchException("Lh52.l(BookmarkId)V not found.")

        // 2h. Resolve Lo32, Lm32.f(Profile), Lo32.x(), Lo32.n(), Lxs7.b()
        val o32FieldOnM22 = m22Class.instanceFields.singleOrNull { f ->
            val cd = findClassDefOrNull(f.type) ?: return@singleOrNull false
            cd.methods.any { m ->
                m.implementation?.instructions?.any {
                    it.constStringOrNull() == "MobileBookmarkManagerDragReorder"
                } == true
            }
        } ?: throw PatchException("Lo32 field on Lm22 not found.")
        val o32Class = mutableClassDefBy(o32FieldOnM22.type)
        val o32ModelField = o32Class.instanceFields.singleOrNull { it.type == BOOKMARK_MODEL_TYPE }
            ?: throw PatchException("Lo32.l (BookmarkModel) field not found.")
        val o32ProfileFields = o32Class.instanceFields.filter { it.type == PROFILE_TYPE_BM }
        if (o32ProfileFields.size != 2) {
            throw PatchException("Expected 2 Profile fields (t, u) on Lo32, found ${o32ProfileFields.size}.")
        }

        // Resolve Lm32.f(Profile)V and distinguish o32.t (active) vs o32.u (fallback).
        var m32OnDestroyedFound: MutableMethod? = null
        var o32ActiveProfileField: FieldReference? = null
        var o32FallbackProfileField: FieldReference? = null
        for (f in o32Class.instanceFields) {
            if (f.type.startsWith("Lorg/chromium/")) continue
            val cd = findClassDefOrNull(f.type) ?: continue
            val destroyM = cd.methods.firstOrNull { m ->
                !m.isStatic() && m.parameterTypes == listOf(PROFILE_TYPE_BM) && m.returnType == "V" &&
                    (m.implementation?.instructions?.any { insn ->
                        insn.opcode == Opcode.IPUT_OBJECT &&
                            ((insn as ReferenceInstruction).reference as FieldReference).let {
                                it.definingClass == o32Class.type && it.type == PROFILE_TYPE_BM
                            }
                    } == true)
            } ?: continue
            val mInsns = destroyM.implementation!!.instructions.toList()
            val putInsn = mInsns.first {
                it.opcode == Opcode.IPUT_OBJECT &&
                    ((it as ReferenceInstruction).reference as FieldReference).let { r ->
                        r.definingClass == o32Class.type && r.type == PROFILE_TYPE_BM
                    }
            }
            val getInsn = mInsns.first {
                it.opcode == Opcode.IGET_OBJECT &&
                    ((it as ReferenceInstruction).reference as FieldReference).let { r ->
                        r.definingClass == o32Class.type && r.type == PROFILE_TYPE_BM
                    }
            }
            val putRef = (putInsn as ReferenceInstruction).reference as FieldReference
            val getRef = (getInsn as ReferenceInstruction).reference as FieldReference
            val otherProfileRef = o32ProfileFields.single { it.name != putRef.name }
            val m32Class = mutableClassDefBy(cd.type)
            m32OnDestroyedFound = m32Class.methods.single {
                it.name == destroyM.name && it.parameterTypes == destroyM.parameterTypes && it.returnType == "V"
            }
            o32ActiveProfileField = putRef
            o32FallbackProfileField = if (getRef.name == otherProfileRef.name) getRef else otherProfileRef
            break
        }
        val m32OnDestroyed = m32OnDestroyedFound ?: throw PatchException("Lm32.f(Profile)V not found.")
        val activeProfField = o32ActiveProfileField!!
        val fallbackProfField = o32FallbackProfileField!!

        val o32ReorderMethod = o32Class.methods.singleOrNull { m ->
            !m.isStatic() && m.parameterTypes.isEmpty() && m.returnType == "V" &&
                (m.implementation?.instructions?.any {
                    it.constStringOrNull() == "MobileBookmarkManagerDragReorder"
                } == true)
        } ?: throw PatchException("Lo32.x()V (DragReorder) not found.")

        val o32SetStateMethod = o32Class.methods.singleOrNull { m ->
            !m.isStatic() && m.parameterTypes.size == 1 && m.returnType == "V" &&
                (m.implementation?.instructions?.any {
                    it.constStringOrNull() == "enhanced_bookmark_last_used_url"
                } == true)
        } ?: throw PatchException("Lo32.n(state)V not found.")

        // Resolve Lxs7.b (inlined LJ/N.VIIJOOO search) across Lo32 fields + folderPickerS1 / m22Init instantiations.
        val searchCandidateTypes = LinkedHashSet<String>()
        for (f in o32Class.instanceFields) {
            if (!f.type.startsWith("Lorg/chromium/")) searchCandidateTypes.add(f.type)
        }
        for (mInsns in listOfNotNull(
            folderPickerS1.implementation?.instructions,
            m22Init.implementation?.instructions,
        )) {
            for (insn in mInsns) {
                if (insn.opcode == Opcode.NEW_INSTANCE) {
                    val t = ((insn as ReferenceInstruction).reference as TypeReference).type
                    if (!t.startsWith("Lorg/chromium/")) searchCandidateTypes.add(t)
                }
            }
        }
        var searchMethodFound: MutableMethod? = null
        for (candType in searchCandidateTypes) {
            val cd = findClassDefOrNull(candType) ?: continue
            val m = cd.methods.firstOrNull { cand ->
                cand.parameterTypes.any { it.toString() == "Ljava/lang/String;" } &&
                    (cand.implementation?.instructions?.any { insn ->
                        insn.isInvokeOpcode() &&
                            ((insn as ReferenceInstruction).reference as MethodReference)
                                .isJniVoidWithSuffix(JNI_SEARCH_SUFFIX, minLeadingInts = 1, maxLeadingInts = 3)
                    } == true)
            } ?: continue
            val searchClass = mutableClassDefBy(cd.type)
            searchMethodFound = searchClass.methods.single {
                it.name == m.name && it.parameterTypes == m.parameterTypes && it.returnType == m.returnType
            }
            break
        }
        val searchMethod = searchMethodFound ?: throw PatchException("Lxs7.b (LJ/N.VIIJOOO search) not found.")

        // =====================================================================
        // STAGE 2: Stage 2 Synthetic Helpers & IncognitoVaultBridge Stubs
        // =====================================================================

        // 0-scratch-reg helper for BookmarkActivity / BookmarkEditActivity / BookmarkFolderPickerActivity s1().
        val onVaultActivityCreatedSmali = bridgeClass.addSyntheticStaticMethod(
            name = M_ON_VAULT_ACTIVITY_CREATED,
            paramTypes = listOf("Landroid/app/Activity;", PROFILE_TYPE_BM),
            returnType = "V",
            registerCount = 4, // v0..v1 locals, p0=v2 (Activity), p1=v3 (Profile)
            bodySmali = """
                invoke-static { p1 }, $isPrimaryIncognitoSmali
                move-result v0
                if-eqz v0, :done
                invoke-static { p0 }, $VAULT_STATE_CLASS->registerVaultActivity(Landroid/app/Activity;)V
                const/4 v1, 0x1
                invoke-static { p1, v1 }, $screenshotPolicySmali
                move-result v0
                invoke-static { p0, v0 }, $VAULT_STATE_CLASS->applyFlagSecure(Landroid/app/Activity;Z)V
                :done
                return-void
            """,
        )

        // 0-scratch-reg root title helper for Lh52.l(BookmarkId)V.
        val overrideRootTitleSmali = bridgeClass.addSyntheticStaticMethod(
            name = M_OVERRIDE_ROOT_TITLE,
            paramTypes = listOf(h52Class.type, "Ljava/lang/String;"),
            returnType = "Ljava/lang/String;",
            registerCount = 3, // v0 local, p0=v1 (Lh52), p1=v2 (String)
            bodySmali = """
                if-eqz p0, :done
                iget-object v0, p0, ${h52ModelField.toSmali()}
                if-eqz v0, :done
                iget-boolean v0, v0, $isVaultFieldSmali
                if-eqz v0, :done
                const-string p1, "Incognito Bookmarks"
                :done
                return-object p1
            """,
        )

        // 0-scratch-reg SAF guard helpers for Ld52.apply Edit A.
        val markSafFromCallbackSmali = bridgeClass.addSyntheticStaticMethod(
            name = M_MARK_SAF_FROM_CALLBACK,
            paramTypes = listOf(n12Class.type),
            returnType = "V",
            registerCount = 2, // v0, p0=v1
            bodySmali = """
                if-eqz p0, :done
                iget-object v0, p0, ${n12OpenerField.toSmali()}
                if-eqz v0, :done
                iget-object v0, v0, ${p12ProfileField.toSmali()}
                invoke-static { v0 }, $isPrimaryIncognitoSmali
                move-result v0
                invoke-static { v0 }, $VAULT_STATE_CLASS->setAwaitingSafPicker(Z)V
                :done
                return-void
            """,
        )

        val clearSafIfFailedSmali = bridgeClass.addSyntheticStaticMethod(
            name = M_CLEAR_SAF_IF_FAILED,
            paramTypes = listOf("Z"),
            returnType = "V",
            registerCount = 2, // v0, p0=v1
            bodySmali = """
                if-nez p0, :done
                const/4 v0, 0x0
                invoke-static { v0 }, $VAULT_STATE_CLASS->setAwaitingSafPicker(Z)V
                :done
                return-void
            """,
        )

        // 0-scratch-reg index-0 menu handler helper for Ld52.apply Edit B (0x70010001).
        val tryNormalImportSmali = bridgeClass.addSyntheticStaticMethod(
            name = M_TRY_HANDLE_NORMAL_IMPORT,
            paramTypes = listOf(toolbarMenuClass.type, "Ljava/lang/Object;"),
            returnType = "Z",
            registerCount = 8, // v0..v5 locals, p0=v6 (Ld52), p1=v7 (Object)
            bodySmali = """
                if-eqz p1, :ret_false
                instance-of v0, p1, Ljava/lang/Integer;
                if-eqz v0, :check_menu_item
                check-cast p1, Ljava/lang/Integer;
                invoke-virtual { p1 }, Ljava/lang/Integer;->intValue()I
                move-result v0
                goto :got_item_id
                :check_menu_item
                instance-of v0, p1, Landroid/view/MenuItem;
                if-eqz v0, :ret_false
                check-cast p1, Landroid/view/MenuItem;
                invoke-interface { p1 }, Landroid/view/MenuItem;->getItemId()I
                move-result v0
                :got_item_id
                const v1, 0x70010001
                if-ne v0, v1, :ret_false
                if-eqz p0, :ret_false
                iget-object v0, p0, ${h52FieldOnD52.toSmali()}
                if-eqz v0, :ret_false
                iget-object v1, v0, ${h52ModelField.toSmali()}
                if-eqz v1, :ret_false
                iget-boolean v1, v1, $isVaultFieldSmali
                if-eqz v1, :ret_false
                iget-object v1, v0, ${h52ProfileField.toSmali()}
                if-eqz v1, :ret_true
                invoke-virtual { v1 }, ${profileGetOriginal.toSmali()}
                move-result-object v2
                if-eqz v2, :ret_true
                invoke-static { v2 }, ${modelGetForProfile.toSmali()}
                move-result-object v2
                if-eqz v2, :ret_true
                iget-object v3, v0, ${h52ActivityField.toSmali()}
                iget-object v4, v0, ${h52SnackbarField.toSmali()}
                new-instance v5, $VAULT_NORMAL_IMPORT_RUNNABLE_CLASS
                invoke-direct { v5, v3, v1, v4 }, $VAULT_NORMAL_IMPORT_RUNNABLE_CLASS-><init>(Landroid/app/Activity;Ljava/lang/Object;Ljava/lang/Object;)V
                invoke-virtual { v2, v5 }, ${bridgeFinishLoadingRef.toSmali()}
                :ret_true
                const/4 v0, 0x1
                return v0
                :ret_false
                const/4 v0, 0x0
                return v0
            """,
        )

        // 0-scratch-reg profile resolver for Le32.a (handles profReg == o32Reg and profReg != o32Reg identically).
        val getRowMenuProfileSmali = bridgeClass.addSyntheticStaticMethod(
            name = M_GET_ROW_MENU_PROFILE,
            paramTypes = listOf(o32Class.type),
            returnType = PROFILE_TYPE_BM,
            registerCount = 2, // v0 local, p0=v1 (Lo32)
            bodySmali = """
                if-eqz p0, :ret_null
                iget-object v0, p0, ${o32ModelField.toSmali()}
                if-eqz v0, :fallback
                iget-boolean v0, v0, $isVaultFieldSmali
                if-eqz v0, :fallback
                iget-object v0, p0, ${activeProfField.toSmali()}
                return-object v0
                :fallback
                iget-object v0, p0, ${fallbackProfField.toSmali()}
                return-object v0
                :ret_null
                const/4 v0, 0x0
                return-object v0
            """,
        )

        val vaultBridgeClass = mutableClassDefBy(VAULT_BRIDGE_CLASS)
        vaultBridgeClass.replaceStaticMethodBody(
            name = "showSnackbar",
            paramTypes = listOf("Ljava/lang/Object;", "Ljava/lang/String;"),
            returnType = "V",
            registerCount = 5, // v0..v2 locals, p0=v3, p1=v4
            bodySmali = """
                if-eqz p0, :done
                if-eqz p1, :done
                check-cast p0, $snackbarManagerType
                const/4 v0, 0x0
                const/4 v1, 0x1
                const/4 v2, -0x1
                invoke-static { p1, v0, v1, v2 }, ${snackbarMakeRef.toSmali()}
                move-result-object v0
                if-eqz v0, :done
                invoke-virtual { p0, v0 }, ${snackbarShowRef.toSmali()}
                :done
                return-void
            """,
        )
        vaultBridgeClass.replaceStaticMethodBody(
            name = "runNormalImport",
            paramTypes = listOf("Landroid/app/Activity;", "Ljava/lang/Object;", "Ljava/lang/Object;"),
            returnType = "V",
            registerCount = 5, // v0..v1 locals, p0=v2, p1=v3, p2=v4
            bodySmali = """
                if-eqz p1, :done
                check-cast p1, $PROFILE_TYPE_BM
                invoke-static { p1 }, $importFromNormalSmali
                move-result v0
                invoke-static { v0 }, $VAULT_SAF_HANDLER_CLASS->formatImportCountMessage(I)Ljava/lang/String;
                move-result-object v1
                invoke-static { p2, v1 }, $VAULT_BRIDGE_CLASS->showSnackbar(Ljava/lang/Object;Ljava/lang/String;)V
                :done
                return-void
            """,
        )

        // =====================================================================
        // STAGE 2 GROUP 1: Lifecycle, FLAG_SECURE, OTR Unwraps & Dark Theme
        // =====================================================================

        // 1. Lp32.a — skip reading last_used_url on Incognito (0 scratch regs); arm dark theme in phone branch only.
        run {
            val profParamIdx = openerOpenManagerMethod.parameterTypes.indexOf(PROFILE_TYPE_BM)
            val profReg = openerOpenManagerMethod.paramRegAt(profParamIdx)

            // Patch higher-index BookmarkActivity launch first (0 scratch regs).
            patchOpenerPrepareLaunch(
                openerOpenManagerMethod,
                BOOKMARK_ACTIVITY_TYPE,
                profParamIdx,
                prepareLaunchSmali,
            )

            // Replace SharedPreferencesManager.readString(key, defVal) with 0-scratch-reg helper.
            val curInsns = openerOpenManagerMethod.implementation!!.instructions.toList()
            val strIdx = curInsns.indexOfFirst { it.constStringOrNull() == "enhanced_bookmark_last_used_url" }
            if (strIdx < 0) throw PatchException("enhanced_bookmark_last_used_url missing in Lp32.a.")
            val readStrIdx = (strIdx + 1 until curInsns.size).firstOrNull { idx ->
                val insn = curInsns[idx]
                (insn.opcode == Opcode.INVOKE_VIRTUAL || insn.opcode == Opcode.INVOKE_VIRTUAL_RANGE) &&
                    ((insn as ReferenceInstruction).reference as MethodReference).let {
                        it.definingClass == SHARED_PREFS_MANAGER_TYPE &&
                            it.parameterTypes == listOf("Ljava/lang/String;", "Ljava/lang/String;") &&
                            it.returnType == "Ljava/lang/String;"
                    }
            } ?: throw PatchException("SharedPreferencesManager.readString(String, String) not found in Lp32.a.")

            val readStringRef = (curInsns[readStrIdx] as ReferenceInstruction).reference as MethodReference
            val readLastUsedUrlSmali = bridgeClass.addSyntheticStaticMethod(
                name = M_READ_LAST_USED_URL,
                paramTypes = listOf(SHARED_PREFS_MANAGER_TYPE, "Ljava/lang/String;", "Ljava/lang/String;", PROFILE_TYPE_BM),
                returnType = "Ljava/lang/String;",
                registerCount = 5, // v0 local, p0=v1 (prefs), p1=v2 (key), p2=v3 (defVal), p3=v4 (Profile)
                bodySmali = """
                    invoke-static { p3 }, $isPrimaryIncognitoSmali
                    move-result v0
                    if-eqz v0, :read_pref
                    return-object p2
                    :read_pref
                    invoke-virtual { p0, p1, p2 }, ${readStringRef.toSmali()}
                    move-result-object v0
                    return-object v0
                """,
            )
            val (prefsReg, keyReg, defValReg) = curInsns[readStrIdx].invokeArgWords()
            if (prefsReg > 15 || keyReg > 15 || defValReg > 15 || profReg > 15) {
                throw PatchException("High register in Lp32.a readString replacement: prefs=$prefsReg key=$keyReg def=$defValReg prof=$profReg.")
            }
            openerOpenManagerMethod.replaceInstruction(
                readStrIdx,
                "invoke-static { v$prefsReg, v$keyReg, v$defValReg, v$profReg }, $readLastUsedUrlSmali",
            )
        }

        // 2. Lp32.b & 3. Lp32.c — arm dark theme right before launch (0 scratch regs).
        patchOpenerPrepareLaunch(
            openerEditMethod,
            BOOKMARK_EDIT_ACTIVITY_TYPE,
            openerEditMethod.parameterTypes.indexOf(PROFILE_TYPE_BM),
            prepareLaunchSmali,
        )
        patchOpenerPrepareLaunch(
            openerFolderPickerMethod,
            BOOKMARK_FOLDER_PICKER_ACTIVITY_TYPE,
            openerFolderPickerMethod.parameterTypes.indexOf(PROFILE_TYPE_BM),
            prepareLaunchSmali,
        )

        // 4. Ll03.P0 — zero-flash dark theme config override during attachBaseContext().
        run {
            val insns = l03ApplyConfigMethod.implementation!!.instructions.toList()
            val selfReg = l03ApplyConfigMethod.thisReg()
            val deadContextReg = l03ApplyConfigMethod.paramRegAt(0) // p1 (dead right before W lookup)
            val configReg = l03ApplyConfigMethod.paramRegAt(1)
            val wLookupIdx = insns.indices.lastOrNull { idx ->
                val insn = insns[idx]
                insn.opcode == Opcode.IGET_OBJECT &&
                    (insn as TwoRegisterInstruction).registerB == selfReg &&
                    ((insn as ReferenceInstruction).reference as FieldReference).definingClass == l03Class.type
            } ?: throw PatchException("Ll03.W field lookup not found in Ll03.P0.")
            l03ApplyConfigMethod.addInstructionsWithLabels(
                wLookupIdx,
                """
                    invoke-static { v$selfReg, v$configReg }, $VAULT_STATE_CLASS->applyDarkThemeConfigIfVault(Landroid/app/Activity;Landroid/content/res/Configuration;)Z
                    move-result v$deadContextReg
                    if-eqz v$deadContextReg, :morphe_p0_normal
                    const/4 v0, 0x1
                    return v0
                """.trimIndent(),
                ExternalLabel("morphe_p0_normal", insns[wLookupIdx]),
            )
        }

        // 5. Ll03.R0 — align night-mode overlay with P0 override configuration.
        run {
            val insns = l03ApplyThemeMethod.implementation!!.instructions.toList()
            val selfReg = l03ApplyThemeMethod.thisReg()
            val nmIdx = insns.indexOfFirst { insn ->
                insn.isInvokeOpcode() &&
                    ((insn as ReferenceInstruction).reference as MethodReference).definingClass == NIGHT_MODE_UTILS_TYPE
            }
            if (nmIdx < 0) throw PatchException("NightModeUtils.b call not found in Ll03.R0.")
            val flagReg = insns[nmIdx].invokeArgWords()[0]
            l03ApplyThemeMethod.addInstructionsWithLabels(
                nmIdx,
                """
                    if-nez v$flagReg, :morphe_r0_dark
                    invoke-static { v$selfReg }, $VAULT_STATE_CLASS->isDarkThemedVaultActivity(Landroid/app/Activity;)Z
                    move-result v$flagReg
                """.trimIndent(),
                ExternalLabel("morphe_r0_dark", insns[nmIdx]),
            )
        }

        // 6. BookmarkActivity.s1 — register + FLAG_SECURE (index 0, 0 scratch regs) & raw p1 in Lrw1.r.
        run {
            val insns = bookmarkActivityS1.implementation!!.instructions.toList()
            val selfReg = bookmarkActivityS1.thisReg() // v16
            val p1Reg = bookmarkActivityS1.paramRegAt(0) // v17

            // Edit 2 (higher index): replace Lrw1.r assignment with raw p1 via dead v4.
            val origProfCallIdx = insns.indexOfFirst { insn ->
                (insn.opcode == Opcode.INVOKE_VIRTUAL || insn.opcode == Opcode.INVOKE_VIRTUAL_RANGE) &&
                    ((insn as ReferenceInstruction).reference as MethodReference).let {
                        it.definingClass == PROFILE_TYPE_BM && it.name == profileGetOriginal.name
                    }
            }
            if (origProfCallIdx < 0 || origProfCallIdx + 1 >= insns.size ||
                insns[origProfCallIdx + 1].opcode != Opcode.MOVE_RESULT_OBJECT
            ) {
                throw PatchException("Profile.d() move-result-object not found in BookmarkActivity.s1.")
            }
            val origProfReg = (insns[origProfCallIdx + 1] as OneRegisterInstruction).registerA // v6
            val rPutIdx = (origProfCallIdx + 2 until insns.size).firstOrNull { idx ->
                val insn = insns[idx]
                insn.opcode == Opcode.IPUT_OBJECT &&
                    (insn as TwoRegisterInstruction).registerA == origProfReg &&
                    ((insn as ReferenceInstruction).reference as FieldReference).type == "Ljava/lang/Object;"
            } ?: throw PatchException("Lrw1.r iput-object not found in BookmarkActivity.s1.")

            val rOwnerReg = (insns[rPutIdx] as TwoRegisterInstruction).registerB
            val rPutRef = ((insns[rPutIdx] as ReferenceInstruction).reference as FieldReference).toSmali()
            val deadTempReg = findDeadLowRegs(
                bookmarkActivityS1,
                insns,
                rPutIdx + 1,
                1,
                exclude = setOf(rOwnerReg, origProfReg),
            )[0] // v4
            bookmarkActivityS1.addInstructions(
                rPutIdx,
                """
                    move-object/from16 v$deadTempReg, v$p1Reg
                    iput-object v$deadTempReg, v$rOwnerReg, $rPutRef
                """.trimIndent(),
            )
            bookmarkActivityS1.removeInstruction(rPutIdx + 2)

            // Edit 1 (index 0, 0 scratch regs — p0 & p1 are contiguous).
            bookmarkActivityS1.addInstructions(
                0,
                "invoke-static/range { v$selfReg .. v$p1Reg }, $onVaultActivityCreatedSmali",
            )
        }

        // 7. BookmarkEditActivity.s1 — register + FLAG_SECURE (index 0) & single-shot OTR unwrap before Profile.f().
        run {
            val insns = bookmarkEditS1.implementation!!.instructions.toList()
            val selfReg = bookmarkEditS1.thisReg()
            val p1Reg = bookmarkEditS1.paramRegAt(0)

            // Edit 2 (higher index): single-shot p1 = p1.d() right before Profile.f().
            val profKeyCallIdx = insns.indexOfFirst { insn ->
                insn.isInvokeOpcode() &&
                    ((insn as ReferenceInstruction).reference as MethodReference).let {
                        it.definingClass == PROFILE_TYPE_BM && it.parameterTypes.isEmpty() &&
                            it.returnType == "Lorg/chromium/chrome/browser/profiles/ProfileKey;"
                    }
            }
            if (profKeyCallIdx < 0) throw PatchException("Profile.f() not found in BookmarkEditActivity.s1.")
            val unwrapInvoke = if (p1Reg <= 15) {
                "invoke-virtual { v$p1Reg }, ${profileGetOriginal.toSmali()}"
            } else {
                "invoke-virtual/range { v$p1Reg .. v$p1Reg }, ${profileGetOriginal.toSmali()}"
            }
            bookmarkEditS1.addInstructions(
                profKeyCallIdx,
                """
                    $unwrapInvoke
                    move-result-object v$p1Reg
                """.trimIndent(),
            )

            // Edit 1 (index 0, 0 scratch regs — p0 & p1 are contiguous).
            bookmarkEditS1.addInstructions(
                0,
                "invoke-static/range { v$selfReg .. v$p1Reg }, $onVaultActivityCreatedSmali",
            )
        }

        // 8. BookmarkFolderPickerActivity.s1 — register + FLAG_SECURE (index 0) & single-shot OTR unwrap before Profile.f().
        run {
            val insns = folderPickerS1.implementation!!.instructions.toList()
            val selfReg = folderPickerS1.thisReg() // v19
            val p1Reg = folderPickerS1.paramRegAt(0) // v20

            // Edit 2 (higher index): single-shot p1 = p1.d() right before Profile.f().
            val profKeyCallIdx = insns.indexOfFirst { insn ->
                insn.isInvokeOpcode() &&
                    ((insn as ReferenceInstruction).reference as MethodReference).let {
                        it.definingClass == PROFILE_TYPE_BM && it.parameterTypes.isEmpty() &&
                            it.returnType == "Lorg/chromium/chrome/browser/profiles/ProfileKey;"
                    }
            }
            if (profKeyCallIdx < 0) throw PatchException("Profile.f() not found in BookmarkFolderPickerActivity.s1.")
            folderPickerS1.addInstructions(
                profKeyCallIdx,
                """
                    invoke-virtual/range { v$p1Reg .. v$p1Reg }, ${profileGetOriginal.toSmali()}
                    move-result-object v$p1Reg
                """.trimIndent(),
            )

            // Edit 1 (index 0, 0 scratch regs — p0 & p1 are contiguous).
            folderPickerS1.addInstructions(
                0,
                "invoke-static/range { v$selfReg .. v$p1Reg }, $onVaultActivityCreatedSmali",
            )
        }

        // =====================================================================
        // STAGE 2 GROUP 2: Manager Coordinator, Toolbar, Menus, SAF & Row Actions
        // =====================================================================

        // 9. Lm22.<init> — raw p7 to BookmarkModel.z, Lp12.b, Lh52.s + inject "Import from normal mode" menu item.
        run {
            val insns = m22Init.implementation!!.instructions.toList()
            val p7Reg = m22Init.paramRegAt(m22ProfileParamIdx) // v46

            // Edit 4 (highest index): Lh52.s = p7 right after iput-object v11, v0, Lh52.E.
            val h52EPutIdx = insns.indexOfFirst { insn ->
                insn.opcode == Opcode.IPUT_OBJECT &&
                    ((insn as ReferenceInstruction).reference as FieldReference).let {
                        it.definingClass == h52Class.type && it.name == h52FileOpenerField.name
                    }
            }
            if (h52EPutIdx < 0) throw PatchException("Lh52.E put not found in Lm22.<init>.")
            val h52ObjReg = (insns[h52EPutIdx] as TwoRegisterInstruction).registerB // v0
            val deadV11 = (insns[h52EPutIdx] as TwoRegisterInstruction).registerA   // v11
            if (deadV11 == h52ObjReg) throw PatchException("Lh52.E put shares owner/value reg in Lm22.<init>.")

            // Edit 3: Lp12.b = p7.
            val p12BPutIdx = insns.indexOfFirst { insn ->
                insn.opcode == Opcode.IPUT_OBJECT &&
                    ((insn as ReferenceInstruction).reference as FieldReference).let {
                        it.definingClass == p12Class.type && it.name == p12ProfileField.name
                    }
            }
            if (p12BPutIdx < 0) throw PatchException("Lp12.b put not found in Lm22.<init>.")
            val p12ObjReg = (insns[p12BPutIdx] as TwoRegisterInstruction).registerB // v11
            val deadV12 = findDeadLowRegs(m22Init, insns, p12BPutIdx + 1, 1, exclude = setOf(p12ObjReg))[0]

            // Edit 2: anchor on check-cast BookmarkToolbar, then locate C0e.R(Lb0e;II)V.
            val toolbarCastIdx = insns.indexOfFirst { insn ->
                insn.opcode == Opcode.CHECK_CAST &&
                    ((insn as ReferenceInstruction).reference as TypeReference).type == BOOKMARK_TOOLBAR_TYPE
            }
            if (toolbarCastIdx < 0) throw PatchException("check-cast BookmarkToolbar not found in Lm22.<init>.")
            val toolbarReg = (insns[toolbarCastIdx] as OneRegisterInstruction).registerA // v14
            val toolbarRCallIdx = (toolbarCastIdx + 1 until p12BPutIdx).firstOrNull { idx ->
                val insn = insns[idx]
                insn.opcode == Opcode.INVOKE_VIRTUAL && idx >= 2 &&
                    insns[idx - 2].opcode == Opcode.CONST &&
                    insns[idx - 1].opcode == Opcode.CONST &&
                    insn.invokeArgWords().firstOrNull() == toolbarReg &&
                    ((insn as ReferenceInstruction).reference as MethodReference).let { r ->
                        r.parameterTypes.size == 3 &&
                            r.parameterTypes[1] == "I" &&
                            r.parameterTypes[2] == "I" &&
                            r.returnType == "V"
                    }
            } ?: throw PatchException("BookmarkToolbar C0e.R(Lb0e;II)V setup not found in Lm22.<init>.")
            val deadScratch1 = (insns[toolbarRCallIdx - 2] as OneRegisterInstruction).registerA // v3
            val deadScratch2 = (insns[toolbarRCallIdx - 1] as OneRegisterInstruction).registerA // v13

            // Edit 1 (lowest index): BookmarkModel.z(p7) via /range.
            val modelZIdx = insns.indexOfFirst { insn ->
                insn.opcode == Opcode.INVOKE_STATIC &&
                    ((insn as ReferenceInstruction).reference as MethodReference).let { r ->
                        r.definingClass == BOOKMARK_MODEL_TYPE && r.parameterTypes == listOf(PROFILE_TYPE_BM)
                    }
            }
            if (modelZIdx < 0) throw PatchException("BookmarkModel.z not found in Lm22.<init>.")

            // Apply in strictly descending index order: 4 -> 3 -> 2 -> 1.
            m22Init.addInstructions(
                h52EPutIdx + 1,
                """
                    move-object/from16 v$deadV11, v$p7Reg
                    iput-object v$deadV11, v$h52ObjReg, ${h52ProfileField.toSmali()}
                """.trimIndent(),
            )
            m22Init.addInstructions(
                p12BPutIdx,
                """
                    move-object/from16 v$deadV12, v$p7Reg
                    iput-object v$deadV12, v$p12ObjReg, ${p12ProfileField.toSmali()}
                """.trimIndent(),
            )
            m22Init.removeInstruction(p12BPutIdx + 2)
            m22Init.addInstructionsWithLabels(
                toolbarRCallIdx - 2,
                """
                    move-object/from16 v$deadScratch1, v$p7Reg
                    invoke-static { v$deadScratch1 }, $isPrimaryIncognitoSmali
                    move-result v$deadScratch1
                    if-eqz v$deadScratch1, :morphe_no_menu_inject
                    invoke-virtual { v$toolbarReg }, ${toolbarGetMenuRef.toSmali()}
                    move-result-object v$deadScratch1
                    const v$deadScratch2, $importMenuItemIdHex
                    invoke-static { v$deadScratch1, v$deadScratch2 }, $VAULT_MENU_HELPER_CLASS->injectImportFromNormal(Landroid/view/Menu;I)V
                """.trimIndent(),
                ExternalLabel("morphe_no_menu_inject", insns[toolbarRCallIdx - 2]),
            )
            m22Init.replaceInstruction(
                modelZIdx,
                "invoke-static/range { v$p7Reg .. v$p7Reg }, ${modelGetForProfile.toSmali()}",
            )
        }

        // 10. Lh52.l(BookmarkId)V — override root title getString(...) calls with 0-scratch-reg helper.
        run {
            val insns = h52SetTitleMethod.implementation!!.instructions.toList()
            val selfReg = h52SetTitleMethod.thisReg()
            val getStringMoveResIndices = insns.indices.filter { idx ->
                val insn = insns[idx]
                idx + 1 < insns.size &&
                    (insn.opcode == Opcode.INVOKE_VIRTUAL || insn.opcode == Opcode.INVOKE_VIRTUAL_RANGE) &&
                    insns[idx + 1].opcode == Opcode.MOVE_RESULT_OBJECT &&
                    ((insn as ReferenceInstruction).reference as MethodReference).let {
                        it.definingClass == "Landroid/content/res/Resources;" &&
                            it.name == "getString" &&
                            it.parameterTypes == listOf("I")
                    }
            }.map { it + 1 }
            if (getStringMoveResIndices.isEmpty()) {
                throw PatchException("Resources.getString(int) not found in Lh52.l.")
            }

            // Trace hoisted resource ID literals across branches; fall back to all getString sites in Lh52.l.
            val grouped = getStringMoveResIndices.groupBy { mrIdx ->
                val resArgReg = insns[mrIdx - 1].invokeArgWords()[1]
                findLastIntLiteralRelaxed(insns, mrIdx - 1, resArgReg)
            }
            val rootTitleIndices = grouped.entries
                .firstOrNull { it.key != null && it.value.size >= 2 }
                ?.value
                ?: getStringMoveResIndices

            for (mrIdx in rootTitleIndices.sortedDescending()) {
                val titleReg = (insns[mrIdx] as OneRegisterInstruction).registerA
                if (selfReg > 15 || titleReg > 15) {
                    throw PatchException("High register in Lh52.l root title hook: self=$selfReg title=$titleReg.")
                }
                h52SetTitleMethod.addInstructions(
                    mrIdx + 1,
                    """
                        invoke-static { v$selfReg, v$titleReg }, $overrideRootTitleSmali
                        move-result-object v$titleReg
                    """.trimIndent(),
                )
            }
        }

        // 11. Ld52.apply — handle 0x70010001 at index 0 (0 scratch regs) & guard awaitingSafPicker around WindowAndroid.M.
        run {
            val insns = toolbarMenuApply.implementation!!.instructions.toList()
            val selfReg = toolbarMenuApply.thisReg()
            val argReg = toolbarMenuApply.paramRegAt(0)

            // Edit A (higher indices first, 0 scratch regs): SAF guard around both WindowAndroid.M calls.
            for (wIdx in windowStartIntentIndices.sortedDescending()) {
                val moveResIdx = wIdx + 1
                if (moveResIdx >= insns.size || insns[moveResIdx].opcode != Opcode.MOVE_RESULT) {
                    throw PatchException("move-result missing after WindowAndroid.M in Ld52.apply.")
                }
                val resReg = (insns[moveResIdx] as OneRegisterInstruction).registerA
                val n12ArgReg = insns[wIdx].invokeArgWords()[2] // WindowAndroid.M(Intent, Ln12, Integer)

                toolbarMenuApply.addInstructions(
                    moveResIdx + 1,
                    invokeStaticSingleArg(resReg, clearSafIfFailedSmali),
                )
                toolbarMenuApply.addInstructions(
                    wIdx,
                    invokeStaticSingleArg(n12ArgReg, markSafFromCallbackSmali),
                )
            }

            // Edit B (index 0, v0 guaranteed dead, /range works for any registerCount).
            val curInsns = toolbarMenuApply.implementation!!.instructions.toList()
            toolbarMenuApply.addInstructionsWithLabels(
                0,
                """
                    invoke-static/range { v$selfReg .. v$argReg }, $tryNormalImportSmali
                    move-result v0
                    if-eqz v0, :morphe_not_normal_import
                    sget-object v0, Ljava/lang/Boolean;->TRUE:Ljava/lang/Boolean;
                    return-object v0
                """.trimIndent(),
                ExternalLabel("morphe_not_normal_import", curInsns[0]),
            )
        }

        // 12. Ln12.a(I, Intent)V — route Primary Incognito SAF HTML import/export via IncognitoVaultSafHandler.
        run {
            val insns = n12OnResult.implementation!!.instructions.toList()
            val impl = n12OnResult.implementation!!
            if (impl.registerCount - n12OnResult.paramWordCount() < 2) {
                throw PatchException("Ln12.a needs at least 2 local registers.")
            }
            val p0 = n12OnResult.thisReg()
            val p1 = n12OnResult.paramRegAt(0)
            val p2 = n12OnResult.paramRegAt(1)
            n12OnResult.addInstructionsWithLabels(
                0,
                """
                    iget-object v0, v$p0, ${n12OpenerField.toSmali()}
                    if-eqz v0, :morphe_n12_normal
                    iget-object v1, v0, ${p12ProfileField.toSmali()}
                    invoke-static { v1 }, $isPrimaryIncognitoSmali
                    move-result v1
                    if-eqz v1, :morphe_n12_normal
                    const/4 v1, 0x0
                    invoke-static { v1 }, $VAULT_STATE_CLASS->setAwaitingSafPicker(Z)V
                    const/4 v1, -0x1
                    if-ne v$p1, v1, :morphe_n12_done
                    if-eqz v$p2, :morphe_n12_done
                    invoke-virtual { v$p2 }, Landroid/content/Intent;->getData()Landroid/net/Uri;
                    move-result-object v$p2
                    if-eqz v$p2, :morphe_n12_done
                    iget-byte v$p1, v$p0, ${n12IsImportField.toSmali()}
                    iget-object v1, v0, ${p12ActivityField.toSmali()}
                    invoke-static { v1, v$p2, v$p1 }, $VAULT_SAF_HANDLER_CLASS->handleSafResult(Landroid/app/Activity;Landroid/net/Uri;B)Ljava/lang/String;
                    move-result-object v$p2
                    if-eqz v$p1, :morphe_n12_snackbar
                    iget-object v$p1, v0, ${p12ProfileField.toSmali()}
                    invoke-static { v$p1 }, ${modelGetForProfile.toSmali()}
                    move-result-object v$p1
                    if-eqz v$p1, :morphe_n12_snackbar
                    invoke-virtual { v$p1 }, ${bookmarkModelChangedMethod.toSmali()}
                    :morphe_n12_snackbar
                    if-eqz v$p2, :morphe_n12_done
                    iget-object v0, v0, ${p12SnackbarField.toSmali()}
                    invoke-static { v0, v$p2 }, $VAULT_BRIDGE_CLASS->showSnackbar(Ljava/lang/Object;Ljava/lang/String;)V
                    :morphe_n12_done
                    return-void
                """.trimIndent(),
                ExternalLabel("morphe_n12_normal", insns[0]),
            )
        }

        // 13. Le32.a — swap Lo32.u -> Lo32.t for row 3-dot Edit & Move on vault (0 scratch regs).
        run {
            val rowMenuMethod = bookmarkRowMoreMenuHandlerFingerprint.method
            val insns = rowMenuMethod.implementation!!.instructions.toList()
            val fallbackGetIndices = insns.indices.filter { idx ->
                val insn = insns[idx]
                insn.opcode == Opcode.IGET_OBJECT &&
                    ((insn as ReferenceInstruction).reference as FieldReference).let {
                        it.definingClass == o32Class.type && it.name == fallbackProfField.name
                    }
            }
            if (fallbackGetIndices.isEmpty()) {
                throw PatchException("Lo32.u load not found in Le32.a.")
            }
            for (idx in fallbackGetIndices.sortedDescending()) {
                val two = insns[idx] as TwoRegisterInstruction
                val profReg = two.registerA
                val o32Reg = two.registerB
                rowMenuMethod.addInstructions(
                    idx,
                    """
                        invoke-static { v$o32Reg }, $getRowMenuProfileSmali
                        move-result-object v$profReg
                    """.trimIndent(),
                )
                rowMenuMethod.removeInstruction(idx + 2)
            }
        }

        // 14. Lm32.f(Profile)V — finish all vault activities on Incognito profile teardown (never fall back to Lo32.u).
        run {
            val insns = m32OnDestroyed.implementation!!.instructions.toList()
            val fallbackGetIdx = insns.indexOfFirst { insn ->
                insn.opcode == Opcode.IGET_OBJECT &&
                    ((insn as ReferenceInstruction).reference as FieldReference).let {
                        it.definingClass == o32Class.type && it.name == fallbackProfField.name
                    }
            }
            if (fallbackGetIdx < 0) throw PatchException("Lo32.u load not found in Lm32.f.")
            val two = insns[fallbackGetIdx] as TwoRegisterInstruction
            val tmpReg = two.registerA
            val o32Reg = two.registerB
            val scratch = if (tmpReg != o32Reg) {
                tmpReg
            } else {
                findDeadLowRegs(m32OnDestroyed, insns, fallbackGetIdx, 1, exclude = setOf(o32Reg))[0]
            }
            m32OnDestroyed.addInstructionsWithLabels(
                fallbackGetIdx,
                """
                    iget-object v$scratch, v$o32Reg, ${o32ModelField.toSmali()}
                    if-eqz v$scratch, :morphe_m32_normal
                    iget-boolean v$scratch, v$scratch, $isVaultFieldSmali
                    if-eqz v$scratch, :morphe_m32_normal
                    invoke-static {}, $VAULT_STATE_CLASS->finishAllVaultActivities()V
                    return-void
                """.trimIndent(),
                ExternalLabel("morphe_m32_normal", insns[fallbackGetIdx]),
            )
        }

        // =====================================================================
        // STAGE 2 GROUP 3: Inlined CRUD, Search, Counts & Pref Isolation
        // =====================================================================

        // 15. Luw1.l — inlined LJ/N.OIJOO addFolder (0 scratch regs via self-guarding helper).
        run {
            val m = addFolderDialogControllerFingerprint.method
            val insns = m.implementation!!.instructions.toList()
            val jniIdx = insns.indexOfFirst { insn ->
                insn.isInvokeOpcode() &&
                    ((insn as ReferenceInstruction).reference as MethodReference).let {
                        it.definingClass == "LJ/N;" &&
                            it.returnType == "Ljava/lang/Object;" &&
                            it.parameterTypes.size in 4..5
                    }
            }
            if (jniIdx < 0) throw PatchException("LJ/N.OIJOO not found in Luw1.l.")
            val ptrGetIdx = (jniIdx - 1 downTo 0).firstOrNull { idx ->
                val insn = insns[idx]
                insn.opcode == Opcode.IGET_WIDE &&
                    ((insn as ReferenceInstruction).reference as FieldReference).definingClass == BOOKMARK_BRIDGE_TYPE
            } ?: throw PatchException("BookmarkBridge.c read not found in Luw1.l.")
            val modelReg = (insns[ptrGetIdx] as TwoRegisterInstruction).registerB
            val jniRef = (insns[jniIdx] as ReferenceInstruction).reference as MethodReference
            val longWordIdx = jniRef.parameterTypes.map { it.toString() }.indexOf("J")
            val args = insns[jniIdx].invokeArgWords() // ([switchId,] index, ptr(2), parentId, title)
            val parentReg = args[longWordIdx + 2]
            val titleReg = args[longWordIdx + 3]
            m.addInstructions(
                ptrGetIdx,
                "invoke-static { v$modelReg, v$parentReg, v$titleReg }, $vaultAddFolderIfVaultSmali",
            )
        }

        // 16. BookmarkEditActivity.v1 — both inlined LJ/N.VIJJO sites (title & URL; 0 scratch regs).
        run {
            val insns = bookmarkEditV1.implementation!!.instructions.toList()
            val jniSites = insns.indices.filter { idx ->
                val insn = insns[idx]
                insn.opcode == Opcode.INVOKE_STATIC_RANGE &&
                    ((insn as ReferenceInstruction).reference as MethodReference).let {
                        it.definingClass == "LJ/N;" && it.parameterTypes == listOf("I", "I", "J", "J", "Ljava/lang/Object;")
                    }
            }
            val urlSiteFlags = jniSites.map { jniIdx ->
                val objReg = insns[jniIdx].invokeArgWords()[6]
                isRegProducedAsType(insns, jniIdx, objReg, GURL_TYPE)
            }
            val useTypeDetection = urlSiteFlags.count { it } == 1

            for ((sitePos, jniIdx) in jniSites.withIndex().reversed()) {
                val args = insns[jniIdx].invokeArgWords() // [switchId, type, ptr(2), id(2), obj]
                val objReg = args[6]
                val isUrlSite = if (useTypeDetection) {
                    urlSiteFlags[sitePos]
                } else {
                    findLastNarrowLiteral(insns, jniIdx, args[0]) == 2 || sitePos == jniSites.lastIndex
                }
                val ptrGetIdx = (jniIdx - 1 downTo 0).first { idx ->
                    val insn = insns[idx]
                    insn.opcode == Opcode.IGET_WIDE &&
                        ((insn as ReferenceInstruction).reference as FieldReference).definingClass == BOOKMARK_BRIDGE_TYPE
                }
                val idLowGetIdx = (jniIdx - 1 downTo ptrGetIdx).first { idx ->
                    val insn = insns[idx]
                    insn.opcode == Opcode.IGET_WIDE &&
                        ((insn as ReferenceInstruction).reference as FieldReference).definingClass == BOOKMARK_ID_TYPE
                }
                val modelReg = (insns[ptrGetIdx] as TwoRegisterInstruction).registerB
                val idReg = (insns[idLowGetIdx] as TwoRegisterInstruction).registerB
                val targetSmali = if (isUrlSite) vaultSetUrlSmali else vaultSetTitleSmali
                bookmarkEditV1.addInstructions(
                    ptrGetIdx,
                    "invoke-static { v$modelReg, v$idReg, v$objReg }, $targetSmali",
                )
            }
        }

        // 17. Lb42.run — desktop save-popup inlined LJ/N.VIJJO title edit (0 scratch regs).
        run {
            val m = desktopBookmarkPopupActionFingerprint.method
            val insns = m.implementation!!.instructions.toList()
            val jniIdx = insns.indexOfFirst { insn ->
                insn.isInvokeOpcode() &&
                    ((insn as ReferenceInstruction).reference as MethodReference).let {
                        it.definingClass == "LJ/N;" && it.parameterTypes == listOf("I", "I", "J", "J", "Ljava/lang/Object;")
                    }
            }
            if (jniIdx < 0) throw PatchException("LJ/N.VIJJO not found in Lb42.run.")
            val args = insns[jniIdx].invokeArgWords()
            val titleReg = args[6]
            val ptrGetIdx = (jniIdx - 1 downTo 0).first { idx ->
                val insn = insns[idx]
                insn.opcode == Opcode.IGET_WIDE &&
                    ((insn as ReferenceInstruction).reference as FieldReference).definingClass == BOOKMARK_BRIDGE_TYPE
            }
            val idGetIdx = (jniIdx - 1 downTo ptrGetIdx).first { idx ->
                val insn = insns[idx]
                insn.opcode == Opcode.IGET_WIDE &&
                    ((insn as ReferenceInstruction).reference as FieldReference).definingClass == BOOKMARK_ID_TYPE
            }
            val modelReg = (insns[ptrGetIdx] as TwoRegisterInstruction).registerB
            val idReg = (insns[idGetIdx] as TwoRegisterInstruction).registerB
            m.addInstructions(
                ptrGetIdx,
                "invoke-static { v$modelReg, v$idReg, v$titleReg }, $vaultSetTitleSmali",
            )
        }

        // 18. Ld12.run — inlined LJ/N.VIJOO move loop (0 scratch regs) + skip writing enhanced_bookmark_last_used_parent_folder.
        run {
            val m = folderPickerActionRunnableFingerprint.method
            val insns = m.implementation!!.instructions.toList()
            val d12ClassDef = classDefBy(m.definingClass)
            val k12Type = d12ClassDef.instanceFields.singleOrNull { it.type.startsWith("L") }?.type
                ?: throw PatchException("Lk12 field not found on Ld12.")
            val k12ModelField = classDefBy(k12Type).instanceFields.singleOrNull { it.type == BOOKMARK_MODEL_TYPE }
                ?: throw PatchException("Lk12.h (BookmarkModel) field not found on $k12Type.")
            val k12ModelRef = k12ModelField.toSmali()

            val prefStrIdx = insns.indexOfFirst { it.constStringOrNull() == "enhanced_bookmark_last_used_parent_folder" }
            if (prefStrIdx < 0) throw PatchException("last_used_parent_folder not found in Ld12.run.")
            val getPrefsIdx = (prefStrIdx - 1 downTo 0).first { idx ->
                val insn = insns[idx]
                insn.opcode == Opcode.INVOKE_STATIC &&
                    ((insn as ReferenceInstruction).reference as MethodReference).returnType == SHARED_PREFS_MANAGER_TYPE
            }
            val prefsReg = (insns[getPrefsIdx + 1] as OneRegisterInstruction).registerA

            // Resolve live k12Reg backwards from getPrefsIdx within the same branch (not clobbered before getPrefsIdx).
            val clobberedBeforePrefs = mutableSetOf<Int>()
            var k12RegFound: Int? = null
            for (idx in getPrefsIdx - 1 downTo 0) {
                val insn = insns[idx]
                if (insn.opcode == Opcode.IGET_OBJECT || insn.opcode == Opcode.IGET_BOOLEAN || insn.opcode == Opcode.IGET) {
                    val ref = (insn as ReferenceInstruction).reference as FieldReference
                    if (ref.definingClass == k12Type) {
                        val two = insn as TwoRegisterInstruction
                        if (two.registerB !in clobberedBeforePrefs && two.registerB != two.registerA) {
                            k12RegFound = two.registerB
                            break
                        }
                    }
                }
                clobberedBeforePrefs.addAll(insn.registersWrittenApprox())
            }
            val k12Reg = k12RegFound
                ?: throw PatchException("Live $k12Type register not found before last_used_parent_folder in Ld12.run.")
            if (prefsReg == k12Reg) throw PatchException("Unexpected prefsReg == k12Reg in Ld12.run.")

            val jniIdx = insns.indexOfFirst { insn ->
                insn.isInvokeOpcode() &&
                    ((insn as ReferenceInstruction).reference as MethodReference)
                        .isJniVoidWithSuffix(JNI_MOVE_REORDER_SUFFIX, minLeadingInts = 1, maxLeadingInts = 2)
            }
            if (jniIdx < 0) throw PatchException("LJ/N.VIJOO not found in Ld12.run.")
            val ptrGetIdx = (jniIdx - 1 downTo 0).first { idx ->
                val insn = insns[idx]
                insn.opcode == Opcode.IGET_WIDE &&
                    ((insn as ReferenceInstruction).reference as FieldReference).definingClass == BOOKMARK_BRIDGE_TYPE
            }
            val modelReg = (insns[ptrGetIdx] as TwoRegisterInstruction).registerB
            val jniRef = (insns[jniIdx] as ReferenceInstruction).reference as MethodReference
            val longWordIdx = jniRef.parameterTypes.map { it.toString() }.indexOf("J")
            val args = insns[jniIdx].invokeArgWords() // ([switchId,] index, ptr(2), itemId, newParentId)
            val indexReg = args[longWordIdx - 1]
            val itemIdReg = args[longWordIdx + 2]
            val newParentReg = args[longWordIdx + 3]

            val patchMove = {
                val cur = m.implementation!!.instructions.toList()
                val curJni = cur.indexOfFirst { insn ->
                    insn.isInvokeOpcode() &&
                        ((insn as ReferenceInstruction).reference as MethodReference)
                            .isJniVoidWithSuffix(JNI_MOVE_REORDER_SUFFIX, minLeadingInts = 1, maxLeadingInts = 2)
                }
                val curPtr = (curJni - 1 downTo 0).first { idx ->
                    cur[idx].opcode == Opcode.IGET_WIDE &&
                        ((cur[idx] as ReferenceInstruction).reference as FieldReference).definingClass == BOOKMARK_BRIDGE_TYPE
                }
                m.addInstructions(
                    curPtr,
                    "invoke-static { v$modelReg, v$itemIdReg, v$newParentReg, v$indexReg }, $vaultMoveSmali",
                )
            }
            val patchPref = {
                val cur = m.implementation!!.instructions.toList()
                val pStr = cur.indexOfFirst { it.constStringOrNull() == "enhanced_bookmark_last_used_parent_folder" }
                val gPrefs = (pStr - 1 downTo 0).first { idx ->
                    cur[idx].opcode == Opcode.INVOKE_STATIC &&
                        ((cur[idx] as ReferenceInstruction).reference as MethodReference).returnType == SHARED_PREFS_MANAGER_TYPE
                }
                val wPrefs = (pStr + 1 until cur.size).first { idx ->
                    cur[idx].opcode == Opcode.INVOKE_VIRTUAL &&
                        ((cur[idx] as ReferenceInstruction).reference as MethodReference).definingClass == SHARED_PREFS_MANAGER_TYPE
                }
                m.addInstructionsWithLabels(
                    gPrefs,
                    """
                        iget-object v$prefsReg, v$k12Reg, $k12ModelRef
                        if-eqz v$prefsReg, :morphe_d12_do_pref
                        iget-boolean v$prefsReg, v$prefsReg, $isVaultFieldSmali
                        if-eqz v$prefsReg, :morphe_d12_do_pref
                        goto :morphe_d12_skip_pref
                    """.trimIndent(),
                    ExternalLabel("morphe_d12_do_pref", cur[gPrefs]),
                    ExternalLabel("morphe_d12_skip_pref", cur[wPrefs + 1]),
                )
            }

            if (getPrefsIdx > ptrGetIdx) {
                patchPref()
                patchMove()
            } else {
                patchMove()
                patchPref()
            }
        }

        // 19. Lo32.x()V — inlined LJ/N.VJOO reorder (0 scratch regs).
        run {
            val insns = o32ReorderMethod.implementation!!.instructions.toList()
            val jniIdx = insns.indexOfFirst { insn ->
                insn.isInvokeOpcode() &&
                    ((insn as ReferenceInstruction).reference as MethodReference)
                        .isJniVoidWithSuffix(JNI_MOVE_REORDER_SUFFIX, minLeadingInts = 0, maxLeadingInts = 1)
            }
            if (jniIdx < 0) throw PatchException("LJ/N.VJOO not found in Lo32.x.")
            val ptrGetIdx = (jniIdx - 1 downTo 0).first { idx ->
                val insn = insns[idx]
                insn.opcode == Opcode.IGET_WIDE &&
                    ((insn as ReferenceInstruction).reference as FieldReference).definingClass == BOOKMARK_BRIDGE_TYPE
            }
            val modelReg = (insns[ptrGetIdx] as TwoRegisterInstruction).registerB
            val jniRef = (insns[jniIdx] as ReferenceInstruction).reference as MethodReference
            val longWordIdx = jniRef.parameterTypes.map { it.toString() }.indexOf("J")
            val args = insns[jniIdx].invokeArgWords() // ([switchId,] ptr(2), parentId, orderedIds)
            val parentReg = args[longWordIdx + 2]
            val orderedIdsReg = args[longWordIdx + 3]
            o32ReorderMethod.addInstructions(
                ptrGetIdx,
                "invoke-static { v$modelReg, v$parentReg, v$orderedIdsReg }, $vaultReorderSmali",
            )
        }

        // 20. Lo32.n — skip writing enhanced_bookmark_last_used_url on vault.
        run {
            val insns = o32SetStateMethod.implementation!!.instructions.toList()
            val selfReg = o32SetStateMethod.thisReg()
            val prefStrIdx = insns.indexOfFirst { it.constStringOrNull() == "enhanced_bookmark_last_used_url" }
            if (prefStrIdx < 0) throw PatchException("last_used_url not found in Lo32.n.")
            val getPrefsIdx = (prefStrIdx - 1 downTo 0).first { idx ->
                val insn = insns[idx]
                insn.opcode == Opcode.INVOKE_STATIC &&
                    ((insn as ReferenceInstruction).reference as MethodReference).returnType == SHARED_PREFS_MANAGER_TYPE
            }
            val writePrefIdx = (prefStrIdx + 1 until insns.size).first { idx ->
                val insn = insns[idx]
                insn.opcode == Opcode.INVOKE_VIRTUAL &&
                    ((insn as ReferenceInstruction).reference as MethodReference).definingClass == SHARED_PREFS_MANAGER_TYPE
            }
            val prefsReg = (insns[getPrefsIdx + 1] as OneRegisterInstruction).registerA
            if (prefsReg == selfReg) throw PatchException("Unexpected prefsReg == selfReg in Lo32.n.")
            o32SetStateMethod.addInstructionsWithLabels(
                getPrefsIdx,
                """
                    iget-object v$prefsReg, v$selfReg, ${o32ModelField.toSmali()}
                    if-eqz v$prefsReg, :morphe_o32n_do_pref
                    iget-boolean v$prefsReg, v$prefsReg, $isVaultFieldSmali
                    if-eqz v$prefsReg, :morphe_o32n_do_pref
                    goto :morphe_o32n_skip_pref
                """.trimIndent(),
                ExternalLabel("morphe_o32n_do_pref", insns[getPrefsIdx]),
                ExternalLabel("morphe_o32n_skip_pref", insns[writePrefIdx + 1]),
            )
        }

        // 21. Lxs7.b — inlined LJ/N.VIIJOOO search -> morpheVaultSearchIfVault -> jump to handler (0 findDeadLowRegs).
        run {
            val insns = searchMethod.implementation!!.instructions.toList()
            val jniIdx = insns.indexOfFirst { insn ->
                insn.isInvokeOpcode() &&
                    ((insn as ReferenceInstruction).reference as MethodReference)
                        .isJniVoidWithSuffix(JNI_SEARCH_SUFFIX, minLeadingInts = 1, maxLeadingInts = 3)
            }
            if (jniIdx < 0) throw PatchException("LJ/N.VIIJOOO(...)V not found in Lxs7.b.")
            val jniRef = (insns[jniIdx] as ReferenceInstruction).reference as MethodReference
            val longWordIdx = jniRef.parameterTypes.map { it.toString() }.indexOf("J")
            val jniArgs = insns[jniIdx].invokeArgWords()
            val maxResultsLit = (1 until longWordIdx)
                .mapNotNull { findLastIntLiteralRelaxed(insns, jniIdx, jniArgs[it]) }
                .firstOrNull { it > 1 }
                ?: 0x1f4

            val modelGetIdx = insns.indexOfFirst { insn ->
                insn.opcode == Opcode.IGET_OBJECT &&
                    ((insn as ReferenceInstruction).reference as FieldReference).type == BOOKMARK_MODEL_TYPE
            }
            if (modelGetIdx < 0) throw PatchException("BookmarkModel load not found in Lxs7.b.")
            val modelGet = insns[modelGetIdx] as TwoRegisterInstruction
            val helperReg = modelGet.registerB
            val helperType = ((insns[modelGetIdx] as ReferenceInstruction).reference as FieldReference).definingClass
            val callbackIdx = (jniIdx + 1 until insns.size).firstOrNull { idx ->
                val insn = insns[idx]
                insn.isInvokeOpcode() &&
                    insn.invokeArgWords().firstOrNull() == helperReg &&
                    ((insn as ReferenceInstruction).reference as MethodReference).let { r ->
                        r.definingClass == helperType && r.parameterTypes.size == 1
                    }
            } ?: throw PatchException("Search result handler invoke on $helperType not found in Lxs7.b.")
            val resultListReg = insns[callbackIdx].invokeArgWords()[1]

            val ptrGetIdx = (jniIdx - 1 downTo 0).firstOrNull { idx ->
                val insn = insns[idx]
                insn.opcode == Opcode.IGET_WIDE &&
                    ((insn as ReferenceInstruction).reference as FieldReference).definingClass == BOOKMARK_BRIDGE_TYPE
            } ?: throw PatchException("BookmarkBridge.c read not found in Lxs7.b.")
            val ptrGet = insns[ptrGetIdx] as TwoRegisterInstruction
            val ptrReg = ptrGet.registerA
            val modelReg = ptrGet.registerB
            val queryParamIdx = searchMethod.parameterTypes.indexOfFirst { it.toString() == "Ljava/lang/String;" }
            val queryReg = searchMethod.paramRegAt(queryParamIdx)

            val maxLitHex = "0x${maxResultsLit.toString(16)}"
            val maxLitInsn = if (maxResultsLit in Short.MIN_VALUE..Short.MAX_VALUE) {
                "const/16 v0, $maxLitHex"
            } else {
                "const v0, $maxLitHex"
            }
            val vaultSearchIfVaultSmali = bridgeClass.addSyntheticStaticMethod(
                name = M_VAULT_SEARCH_IF_VAULT,
                paramTypes = listOf(BOOKMARK_BRIDGE_TYPE, "Ljava/lang/String;"),
                returnType = "Ljava/util/ArrayList;",
                registerCount = 3, // v0 local, p0=v1 (BookmarkBridge), p1=v2 (String)
                bodySmali = """
                    if-eqz p0, :ret_null
                    iget-boolean v0, p0, $isVaultFieldSmali
                    if-eqz v0, :ret_null
                    $maxLitInsn
                    invoke-static { p1, v0 }, $vaultSearchSmali
                    move-result-object v0
                    return-object v0
                    :ret_null
                    const/4 v0, 0x0
                    return-object v0
                """,
            )

            // Both ptrReg and ptrReg+1 are overwritten by `iget-wide` on the normal path; pick the one != modelReg.
            val safeScratch = when {
                ptrReg != modelReg && ptrReg <= 15 -> ptrReg
                (ptrReg + 1) != modelReg && (ptrReg + 1) <= 15 -> ptrReg + 1
                else -> findDeadLowRegs(
                    searchMethod,
                    insns,
                    ptrGetIdx,
                    1,
                    exclude = setOf(modelReg, queryReg, helperReg),
                )[0]
            }
            val invokeVaultSearch = if (queryReg <= 15) {
                "invoke-static { v$modelReg, v$queryReg }, $vaultSearchIfVaultSmali"
            } else {
                "move-object/from16 v$safeScratch, v$queryReg\ninvoke-static { v$modelReg, v$safeScratch }, $vaultSearchIfVaultSmali"
            }
            searchMethod.addInstructionsWithLabels(
                ptrGetIdx,
                """
                    $invokeVaultSearch
                    move-result-object v$safeScratch
                    if-eqz v$safeScratch, :morphe_xs7_normal
                    move-object/from16 v$resultListReg, v$safeScratch
                    goto :morphe_xs7_callback
                """.trimIndent(),
                ExternalLabel("morphe_xs7_normal", insns[ptrGetIdx]),
                ExternalLabel("morphe_xs7_callback", insns[callbackIdx]),
            )
        }

        // 22. Lw52.a(BookmarkModel, BookmarkId)I — inlined recursive folder bookmark count.
        run {
            val m = folderTotalBookmarkCountFingerprint.method
            val insns = m.implementation!!.instructions.toList()
            val modelReg = m.paramRegAt(0)
            val folderIdReg = m.paramRegAt(1)
            m.addInstructionsWithLabels(
                0,
                """
                    if-eqz v$modelReg, :morphe_w52_normal
                    iget-boolean v0, v$modelReg, $isVaultFieldSmali
                    if-eqz v0, :morphe_w52_normal
                    invoke-static { v$folderIdReg }, $vaultTotalCountSmali
                    move-result v0
                    return v0
                """.trimIndent(),
                ExternalLabel("morphe_w52_normal", insns[0]),
            )
        }
    }
}
