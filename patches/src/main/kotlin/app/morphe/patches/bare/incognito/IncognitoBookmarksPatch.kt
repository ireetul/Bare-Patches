package app.morphe.patches.bare.incognito

import app.morphe.patcher.extensions.InstructionExtensions.addInstructionsWithLabels
import app.morphe.patcher.extensions.InstructionExtensions.removeInstruction
import app.morphe.patcher.patch.Compatibility
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.patch.classDefBy
import app.morphe.patcher.patch.mutableClassDefBy
import app.morphe.patcher.util.proxy.mutableTypes.MutableClass
import app.morphe.patcher.util.proxy.mutableTypes.MutableField
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.RegisterRangeInstruction
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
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
private const val M_VAULT_TOTAL_COUNT = "morpheVaultGetTotalBookmarkCount"
private const val M_IMPORT_NORMAL_RECURSIVE = "morpheImportNormalFolderRecursive"
private const val M_IMPORT_FROM_NORMAL = "morpheImportFromNormalModel"

private fun FieldReference.toSmali() = "$definingClass->$name:$type"

private fun MethodReference.toSmali() =
    "$definingClass->$name(${parameterTypes.joinToString("")})$returnType"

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
            if ((m.accessFlags and AccessFlags.STATIC.value) != 0) return@singleOrNull false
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
            if ((m.accessFlags and AccessFlags.STATIC.value) != 0) return@singleOrNull false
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
            it.parameterTypes.isEmpty() && it.returnType == PROFILE_TYPE_BM &&
                (it.accessFlags and AccessFlags.STATIC.value) == 0
        } ?: throw PatchException("Profile.getOriginalProfile()Profile not uniquely resolved.")

        // 1c. Resolve GURL.getSpec() (k()Ljava/lang/String;).
        val gurlDef = classDefBy(GURL_TYPE)
        val gurlGetSpec = gurlDef.methods.singleOrNull { m ->
            if ((m.accessFlags and AccessFlags.STATIC.value) != 0) return@singleOrNull false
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
        val createModelInsns = createBookmarkModelMethod.implementation?.instructions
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

        // 1e. Resolve BookmarkItem title, url, and isFolder fields dynamically from createBookmarkItem.
        val bookmarkItemDef = classDefBy(BOOKMARK_ITEM_TYPE)
        val itemTitleField = bookmarkItemDef.instanceFields.singleOrNull { it.type == "Ljava/lang/String;" }
            ?: throw PatchException("BookmarkItem title:String field not found.")
        val itemUrlField = bookmarkItemDef.instanceFields.singleOrNull { it.type == GURL_TYPE }
            ?: throw PatchException("BookmarkItem url:GURL field not found.")

        // Match exact p5 (isFolder:Z) register in createBookmarkItem(J I String GURL Z ...).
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

        // 1f. Resolve BookmarkModel methods: z (getForProfile), A (getUserBookmarkIdForTab), x (delete), y (defaultView).
        val modelGetForProfile = modelClass.methods.singleOrNull {
            (it.accessFlags and AccessFlags.STATIC.value) != 0 &&
                it.parameterTypes == listOf(PROFILE_TYPE_BM) &&
                it.returnType == BOOKMARK_MODEL_TYPE
        } ?: throw PatchException("BookmarkModel.getForProfile(Profile)BookmarkModel not found.")

        val modelGetIdForTab = modelClass.methods.singleOrNull {
            (it.accessFlags and AccessFlags.STATIC.value) == 0 &&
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
            (it.accessFlags and AccessFlags.STATIC.value) == 0 &&
                it.parameterTypes.size == 2 &&
                it.parameterTypes[1] == "[$BOOKMARK_ID_TYPE" &&
                it.returnType == "V"
        } ?: throw PatchException("BookmarkModel.deleteBookmarks(UndoController, BookmarkId[]) not found.")

        val modelDefaultViewMethod = modelClass.methods.singleOrNull {
            (it.accessFlags and AccessFlags.STATIC.value) == 0 &&
                it.parameterTypes.isEmpty() &&
                it.returnType == BOOKMARK_ID_TYPE
        } ?: throw PatchException("BookmarkModel.getDefaultFolderViewLocation()BookmarkId not found.")

        // 1g. Resolve BookmarkBridge virtual methods dynamically (zero JNI ID assumptions).
        val bridgeAddBookmark = bridgeClass.methods.singleOrNull {
            (it.accessFlags and AccessFlags.STATIC.value) == 0 &&
                it.parameterTypes == listOf(BOOKMARK_ID_TYPE, "I", "Ljava/lang/String;", GURL_TYPE) &&
                it.returnType == BOOKMARK_ID_TYPE
        } ?: throw PatchException("BookmarkBridge.addBookmark not found.")

        val bridgeIsAccountModel = bridgeClass.methods.singleOrNull {
            (it.accessFlags and AccessFlags.STATIC.value) == 0 &&
                it.parameterTypes.isEmpty() &&
                it.returnType == "Z"
        } ?: throw PatchException("BookmarkBridge.isAccountBookmarkModel()Z not found.")

        val bridgeDeleteBookmark = bridgeClass.methods.singleOrNull {
            (it.accessFlags and AccessFlags.STATIC.value) == 0 &&
                it.parameterTypes == listOf(BOOKMARK_ID_TYPE) &&
                it.returnType == "V"
        } ?: throw PatchException("BookmarkBridge.deleteBookmark(BookmarkId)V not found.")

        val bridgeDoesExist = bridgeClass.methods.singleOrNull {
            (it.accessFlags and AccessFlags.STATIC.value) == 0 &&
                it.parameterTypes == listOf(BOOKMARK_ID_TYPE) &&
                it.returnType == "Z"
        } ?: throw PatchException("BookmarkBridge.doesBookmarkExist(BookmarkId)Z not found.")

        val bridgeGetById = bridgeClass.methods.singleOrNull {
            (it.accessFlags and AccessFlags.STATIC.value) == 0 &&
                it.parameterTypes == listOf(BOOKMARK_ID_TYPE) &&
                it.returnType == BOOKMARK_ITEM_TYPE
        } ?: throw PatchException("BookmarkBridge.getBookmarkById(BookmarkId)BookmarkItem not found.")

        val bridgeGetChildCount = bridgeClass.methods.singleOrNull {
            (it.accessFlags and AccessFlags.STATIC.value) == 0 &&
                it.parameterTypes == listOf(BOOKMARK_ID_TYPE) &&
                it.returnType == "I"
        } ?: throw PatchException("BookmarkBridge.getChildCount(BookmarkId)I not found.")

        val bridgeGetChildIds = bridgeClass.methods.singleOrNull {
            (it.accessFlags and AccessFlags.STATIC.value) == 0 &&
                it.parameterTypes == listOf(BOOKMARK_ID_TYPE) &&
                it.returnType == "Ljava/util/ArrayList;"
        } ?: throw PatchException("BookmarkBridge.getChildIds(BookmarkId)ArrayList not found.")

        val bridgeGetTopLevel = bridgeClass.methods.singleOrNull {
            (it.accessFlags and AccessFlags.STATIC.value) == 0 &&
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
        bridgeClass.addSyntheticStaticMethod(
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

        // Helper 16: morpheVaultSetTitle(BookmarkBridge, BookmarkId, String)V
        bridgeClass.addSyntheticStaticMethod(
            name = M_VAULT_SET_TITLE,
            paramTypes = listOf(BOOKMARK_BRIDGE_TYPE, BOOKMARK_ID_TYPE, "Ljava/lang/String;"),
            returnType = "V",
            registerCount = 6, // v0..v2 locals, p0=v3, p1=v4, p2=v5
            bodySmali = """
                if-eqz p1, :done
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

        // Helper 17: morpheVaultSetUrl(BookmarkBridge, BookmarkId, GURL)V
        bridgeClass.addSyntheticStaticMethod(
            name = M_VAULT_SET_URL,
            paramTypes = listOf(BOOKMARK_BRIDGE_TYPE, BOOKMARK_ID_TYPE, GURL_TYPE),
            returnType = "V",
            registerCount = 7, // v0..v3 locals, p0=v4, p1=v5, p2=v6
            bodySmali = """
                if-eqz p1, :done
                if-eqz p2, :done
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

        // Helper 18: morpheVaultMoveBookmark(BookmarkBridge, BookmarkId, BookmarkId, I)V
        bridgeClass.addSyntheticStaticMethod(
            name = M_VAULT_MOVE,
            paramTypes = listOf(BOOKMARK_BRIDGE_TYPE, BOOKMARK_ID_TYPE, BOOKMARK_ID_TYPE, "I"),
            returnType = "V",
            registerCount = 10, // v0..v5 locals, p0..p3 = v6..v9
            bodySmali = """
                if-eqz p1, :done
                if-eqz p2, :done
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

        // Helper 19: morpheVaultReorderChildren(BookmarkBridge, BookmarkId, [J)V
        bridgeClass.addSyntheticStaticMethod(
            name = M_VAULT_REORDER,
            paramTypes = listOf(BOOKMARK_BRIDGE_TYPE, BOOKMARK_ID_TYPE, "[J"),
            returnType = "V",
            registerCount = 5, // v0..v1 locals, p0=v2, p1=v3, p2=v4
            bodySmali = """
                if-eqz p1, :done
                if-eqz p2, :done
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
        bridgeClass.addSyntheticStaticMethod(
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
        bridgeClass.addSyntheticStaticMethod(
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
        // Note: Stage 2 callers must invoke inside normalModel.f(Runnable) so normalModel is loaded.
        bridgeClass.addSyntheticStaticMethod(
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
    }
}
