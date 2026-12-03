package app.viktormax3.patches.carmin

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.instructionsOrNull
import app.morphe.patcher.extensions.InstructionExtensions.replaceInstruction
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.booleanOption
import app.morphe.patcher.patch.classDefForEach
import app.morphe.patcher.patch.mutableClassDefBy
import app.morphe.patcher.patch.patch
import app.morphe.patcher.patch.stringOption
import app.morphe.patcher.util.registersUsed
import app.viktormax3.patches.shared.Constants.COMPATIBILITY_CARMIN
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference

private const val DOCUMENT_ACTIVITY_TYPE = "Lcom/min/car/activity/DocumentViewActivity;"
private const val EXTENSION_CLASS = "Lapp/viktormax3/extension/carmin/RedirectCacheExtension;"
private const val GET_CACHE_DIR_REF = "Landroid/content/Context;->getCacheDir()Ljava/io/File;"
private const val FILE_OUTPUT_STREAM_INIT = "Ljava/io/FileOutputStream;-><init>(Ljava/io/File;)V"
private const val CREATE_DOCUMENT_ACTION = "android.intent.action.CREATE_DOCUMENT"
private const val WINDOW_SET_FLAGS_REF = "Landroid/view/Window;->setFlags(II)V"
private const val GET_PACKAGE_INFO_REF =
    "Landroid/content/pm/PackageManager;->getPackageInfo(Ljava/lang/String;I)Landroid/content/pm/PackageInfo;"
private const val MORPHE_SPOOF_GET_PACKAGE_INFO_REF =
    "Lapp/morphe/extension/signature/SignatureSpoof;->getPackageInfo(Landroid/content/pm/PackageManager;Ljava/lang/String;I)Landroid/content/pm/PackageInfo;"
private const val AES_CIPHER_TRANSFORM = "AES/CBC/PKCS5Padding"
private const val SHA256_ALGORITHM = "SHA-256"
private const val PACKAGE_INFO_SIGNATURES_FIELD = "Landroid/content/pm/PackageInfo;->signatures:[Landroid/content/pm/Signature;"
private const val INTERSTITIAL_AD_TYPE = "Lcom/google/android/gms/ads/interstitial/InterstitialAd;"

private val INSTALLER_METHOD_REFS = setOf(
    "Landroid/content/pm/PackageManager;->getInstallerPackageName(Ljava/lang/String;)Ljava/lang/String;",
    "Landroid/content/pm/InstallSourceInfo;->getInstallingPackageName()Ljava/lang/String;",
    "Landroid/content/pm/InstallSourceInfo;->getInitiatingPackageName()Ljava/lang/String;",
    "Landroid/content/pm/InstallSourceInfo;->getOriginatingPackageName()Ljava/lang/String;",
)

private val INTERSTITIAL_LOAD_PARAMS = listOf(
    "Landroid/content/Context;",
    "Ljava/lang/String;",
    "Lcom/google/android/gms/ads/AdRequest;",
    "Lcom/google/android/gms/ads/interstitial/InterstitialAdLoadCallback;",
)

private val INTERSTITIAL_SHOW_PARAMS = listOf("Landroid/app/Activity;")

@Suppress("unused")
val redirectCachePatch = patch(
    name = "Carmin: All-in-One Patch",
    description = "Saves readable documents to /sdcard/Download/Carmin without extra permissions, spoofs installer source & Play Store signature, fixes notch/navbar fullscreen overlap, and optionally disables fullscreen ads.",
    default = true,
) {
    compatibleWith(COMPATIBILITY_CARMIN)

    extendWith("extensions/extension.mpe")

    val installerPackageOption = stringOption(
        key = "installerPackage",
        default = "com.android.vending",
        values = mapOf(
            "Google Play Store" to "com.android.vending",
            "Huawei AppGallery" to "com.huawei.appmarket",
            "Samsung Galaxy Store" to "com.sec.android.app.samsungapps",
            "Xiaomi GetApps" to "com.xiaomi.mipicks",
        ),
        title = "Installer package name",
        description = "Package name returned to the app when querying who installed it.",
        required = true,
    )

    val fixDisplayInsetsOption = booleanOption(
        key = "fixDisplayInsets",
        default = true,
        title = "Fix fullscreen & notch/navbar overlap",
        description = "Applies safe WindowInsets and immersive bars on Android 11-15 so notch and navigation bar never cover the UI.",
        required = true,
    )

    val spoofSignatureOption = booleanOption(
        key = "spoofSignature",
        default = true,
        title = "Spoof Play Store signature",
        description = "Preserves the Play Store signing certificate for Carmin's backend AES-128 key derivation (LU/m->f / LL/a) and Firebase after re-signing.",
        required = true,
    )

    val disableFullscreenAdsOption = booleanOption(
        key = "disableFullscreenAds",
        default = false,
        title = "Disable fullscreen ads (optional)",
        description = "Skips full-screen interstitial ads while leaving banner ads untouched. Disabled by default as some flows check ad completion.",
        required = true,
    )

    execute {
        val spoofedInstaller = installerPackageOption.value
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.replace("\\", "\\\\")
            ?.replace("\"", "\\\"")
            ?: "com.android.vending"

        val fixDisplayInsets = fixDisplayInsetsOption.value ?: true
        val spoofSignature = spoofSignatureOption.value ?: true
        val disableFullscreenAds = disableFullscreenAdsOption.value ?: false

        val cacheClasses = mutableListOf<ClassDef>()
        val installerClasses = mutableListOf<ClassDef>()
        val windowSetupClasses = mutableListOf<ClassDef>()
        val signatureClasses = mutableListOf<ClassDef>()
        val interstitialClasses = mutableListOf<ClassDef>()
        var foundCryptoSignatureClass = false
        var cryptoUsesExistingSpoof = false

        // Single read-only scan across all classes so only modified classes become mutable.
        classDefForEach { classDef ->
            val isDocumentClass = classDef.type == DOCUMENT_ACTIVITY_TYPE || (
                classDef.superclass == "Landroid/os/AsyncTask;" &&
                    classDef.fields.any { it.type == DOCUMENT_ACTIVITY_TYPE }
                )
            val isGmsInternal = classDef.type.startsWith("Lcom/google/android/gms/")
            val isExtensionHelper = classDef.type == EXTENSION_CLASS ||
                classDef.type.startsWith("Lapp/morphe/extension/signature/")

            var hasCacheDirCall = false
            var hasInstallerCall = false
            var hasWindowSetup = false
            var hasGetPackageInfoCall = false
            var hasInterstitialCall = false

            for (method in classDef.methods) {
                val instructions = method.implementation?.instructions ?: continue
                var methodHasFullscreenPref = false
                var methodHasSetFlags = false
                var methodHasAes = false
                var methodHasSha256 = false
                var methodHasSignaturesField = false
                var methodHasExistingSpoof = false

                for (instruction in instructions) {
                    if (instruction !is ReferenceInstruction) continue
                    val ref = instruction.reference
                    val refStr = ref.toString()

                    if (isDocumentClass && refStr == GET_CACHE_DIR_REF) {
                        hasCacheDirCall = true
                    }
                    if (refStr in INSTALLER_METHOD_REFS) {
                        hasInstallerCall = true
                    }
                    if (spoofSignature && !isExtensionHelper) {
                        if (refStr == GET_PACKAGE_INFO_REF) {
                            hasGetPackageInfoCall = true
                        } else if (refStr == MORPHE_SPOOF_GET_PACKAGE_INFO_REF) {
                            methodHasExistingSpoof = true
                        }
                        if ((ref as? StringReference)?.string == AES_CIPHER_TRANSFORM) {
                            methodHasAes = true
                        } else if ((ref as? StringReference)?.string == SHA256_ALGORITHM) {
                            methodHasSha256 = true
                        } else if (refStr == PACKAGE_INFO_SIGNATURES_FIELD) {
                            methodHasSignaturesField = true
                        }
                    }
                    if (fixDisplayInsets && !isGmsInternal &&
                        method.parameterTypes == listOf("Landroidx/appcompat/app/AppCompatActivity;") &&
                        method.returnType == "V"
                    ) {
                        if ((ref as? StringReference)?.string == "fullscreen-mode") {
                            methodHasFullscreenPref = true
                        } else if (refStr == WINDOW_SET_FLAGS_REF) {
                            methodHasSetFlags = true
                        }
                    }
                    if (disableFullscreenAds && !isGmsInternal && ref is MethodReference &&
                        isInterstitialAdLoadOrShow(ref)
                    ) {
                        hasInterstitialCall = true
                    }
                }

                if (methodHasFullscreenPref && methodHasSetFlags) {
                    hasWindowSetup = true
                }
                if (methodHasAes && methodHasSha256 && methodHasSignaturesField) {
                    foundCryptoSignatureClass = true
                    if (methodHasExistingSpoof) {
                        cryptoUsesExistingSpoof = true
                    }
                }
            }

            if (hasCacheDirCall) cacheClasses += classDef
            if (hasInstallerCall) installerClasses += classDef
            if (hasWindowSetup) windowSetupClasses += classDef
            if (hasGetPackageInfoCall) signatureClasses += classDef
            if (hasInterstitialCall) interstitialClasses += classDef
        }

        val activityClassDef = cacheClasses.firstOrNull { it.type == DOCUMENT_ACTIVITY_TYPE }
            ?: throw PatchException("Could not find $DOCUMENT_ACTIVITY_TYPE")

        val (dtoType, idFieldRef, nameFieldRef) = resolveDocumentDtoFields(activityClassDef)

        var replacedCacheCount = 0
        var exportHookCount = 0
        var spoofedInstallerCount = 0
        var windowHookCount = 0
        var spoofedSignatureCount = 0
        var removedInterstitialCount = 0

        // 1. Redirect document cache and hook readable MediaStore export.
        cacheClasses.forEach { classDef ->
            val mutableClass = mutableClassDefBy(classDef)

            mutableClass.methods.forEach { method ->
                val instructions = method.instructionsOrNull ?: return@forEach
                val indices = instructions.mapIndexedNotNull { index, instruction ->
                    if (instruction is ReferenceInstruction &&
                        instruction.reference.toString() == GET_CACHE_DIR_REF
                    ) {
                        index
                    } else {
                        null
                    }
                }

                indices.asReversed().forEach { index ->
                    val contextReg = instructions[index].registersUsed.first()
                    method.replaceInstruction(
                        index,
                        "invoke-static/range { v$contextReg .. v$contextReg }, " +
                            "$EXTENSION_CLASS->getCustomCacheDir(Landroid/content/Context;)Ljava/io/File;"
                    )
                    replacedCacheCount++
                }
            }

            val doInBackground = mutableClass.methods.firstOrNull { method ->
                mutableClass.superclass == "Landroid/os/AsyncTask;" &&
                    method.name == "doInBackground" &&
                    method.parameterTypes == listOf("[Ljava/lang/Object;") &&
                    method.instructionsOrNull?.any { instruction ->
                        instruction is ReferenceInstruction &&
                            instruction.reference.toString() == FILE_OUTPUT_STREAM_INIT
                    } == true
            }

            if (doInBackground != null) {
                doInBackground.addInstructions(
                    0,
                    """
                        move-object/from16 t0, p1
                        if-eqz t0, :skip_reg
                        array-length t1, t0
                        if-lez t1, :skip_reg
                        const/4 t1, 0x0
                        aget-object t0, t0, t1
                        instance-of t1, t0, $dtoType
                        if-eqz t1, :skip_reg
                        check-cast t0, $dtoType
                        iget-object t1, t0, $idFieldRef
                        iget-object t0, t0, $nameFieldRef
                        invoke-static { t1, t0 }, $EXTENSION_CLASS->registerDocumentName(Ljava/lang/String;Ljava/lang/String;)V
                        :skip_reg
                        nop
                    """.trimIndent()
                )

                val activityField = mutableClass.fields.first { it.type == DOCUMENT_ACTIVITY_TYPE }
                val activityFieldRef = "${activityField.definingClass}->${activityField.name}:${activityField.type}"

                val onPostExecute = mutableClass.methods.firstOrNull { method ->
                    method.name == "onPostExecute" &&
                        method.parameterTypes == listOf("Ljava/lang/Object;")
                } ?: throw PatchException("Could not find onPostExecute(Object) on ${mutableClass.type}")

                onPostExecute.addInstructions(
                    0,
                    """
                        move-object/from16 t0, p0
                        iget-object t0, t0, $activityFieldRef
                        move-object/from16 t1, p1
                        invoke-static { t0, t1 }, $EXTENSION_CLASS->exportToDownloadsAsync(Landroid/content/Context;Ljava/lang/Object;)V
                    """.trimIndent()
                )
                exportHookCount++
            }
        }

        // 2. Spoof installer package name results across the app and SDK wrappers.
        installerClasses.forEach { classDef ->
            val mutableClass = mutableClassDefBy(classDef)

            mutableClass.methods.forEach { method ->
                val instructions = method.instructionsOrNull ?: return@forEach
                val resultIndices = instructions.mapIndexedNotNull { index, instruction ->
                    if (instruction is ReferenceInstruction &&
                        instruction.reference.toString() in INSTALLER_METHOD_REFS
                    ) {
                        val next = instructions.getOrNull(index + 1)
                        if (next != null && (
                            next.opcode == Opcode.MOVE_RESULT_OBJECT ||
                                next.opcode == Opcode.CONST_STRING ||
                                next.opcode == Opcode.CONST_STRING_JUMBO
                            )
                        ) {
                            index + 1
                        } else {
                            null
                        }
                    } else {
                        null
                    }
                }

                resultIndices.asReversed().forEach { resultIndex ->
                    val reg = (instructions[resultIndex] as OneRegisterInstruction).registerA
                    method.replaceInstruction(
                        resultIndex,
                        "const-string v$reg, \"$spoofedInstaller\""
                    )
                    spoofedInstallerCount++
                }
            }
        }

        // 3. Fix edge-to-edge / fullscreen notch & navbar overlap in all activities.
        if (fixDisplayInsets) {
            windowSetupClasses.forEach { classDef ->
                val mutableClass = mutableClassDefBy(classDef)
                mutableClass.methods.forEach { method ->
                    val instructions = method.instructionsOrNull ?: return@forEach
                    val hasFullscreenPref = instructions.any {
                        it is ReferenceInstruction && (it.reference as? StringReference)?.string == "fullscreen-mode"
                    }
                    val hasSetFlags = instructions.any {
                        it is ReferenceInstruction && it.reference.toString() == WINDOW_SET_FLAGS_REF
                    }
                    if (!hasFullscreenPref || !hasSetFlags) return@forEach

                    // Hook at index 0 before the original method overwrites p0 with Window from getWindow().
                    method.addInstructions(
                        0,
                        """
                            move-object/from16 t0, p0
                            invoke-static { t0 }, $EXTENSION_CLASS->fixDisplayAndInsets(Landroid/app/Activity;)V
                        """.trimIndent()
                    )
                    windowHookCount++
                }
            }

            if (windowHookCount == 0) {
                throw PatchException("Could not find Carmin fullscreen/window setup helper to fix insets")
            }
        }

        // 4. Spoof Play Store signing certificate for Carmin's backend AES-128 key & Firebase.
        if (spoofSignature) {
            if (!foundCryptoSignatureClass) {
                throw PatchException("Could not find Carmin AES signature key derivation class")
            }

            signatureClasses.forEach { classDef ->
                val mutableClass = mutableClassDefBy(classDef)

                mutableClass.methods.forEach { method ->
                    val instructions = method.instructionsOrNull ?: return@forEach
                    val indices = instructions.mapIndexedNotNull { index, instruction ->
                        if (instruction is ReferenceInstruction &&
                            instruction.reference.toString() == GET_PACKAGE_INFO_REF
                        ) {
                            index
                        } else {
                            null
                        }
                    }

                    indices.asReversed().forEach { index ->
                        val instruction = instructions[index]
                        val regs = instruction.registersUsed
                        val replacement = if (instruction.opcode == Opcode.INVOKE_VIRTUAL_RANGE) {
                            "invoke-static/range { v${regs.first()} .. v${regs.last()} }, " +
                                "$EXTENSION_CLASS->getPackageInfo(Landroid/content/pm/PackageManager;Ljava/lang/String;I)Landroid/content/pm/PackageInfo;"
                        } else {
                            "invoke-static { ${regs.joinToString(", ") { "v$it" }} }, " +
                                "$EXTENSION_CLASS->getPackageInfo(Landroid/content/pm/PackageManager;Ljava/lang/String;I)Landroid/content/pm/PackageInfo;"
                        }
                        method.replaceInstruction(index, replacement)
                        spoofedSignatureCount++
                    }
                }
            }

            if (spoofedSignatureCount == 0 && !cryptoUsesExistingSpoof) {
                throw PatchException("No getPackageInfo() calls were replaced for signature spoofing")
            }
        }

        // 5. Optionally disable fullscreen interstitial ads (load & show).
        if (disableFullscreenAds) {
            interstitialClasses.forEach { classDef ->
                val mutableClass = mutableClassDefBy(classDef)
                mutableClass.methods.forEach { method ->
                    val instructions = method.instructionsOrNull ?: return@forEach
                    val indices = instructions.mapIndexedNotNull { index, instruction ->
                        val ref = (instruction as? ReferenceInstruction)?.reference as? MethodReference
                        if (ref != null && isInterstitialAdLoadOrShow(ref)) index else null
                    }
                    indices.asReversed().forEach { index ->
                        method.replaceInstruction(index, "nop")
                        removedInterstitialCount++
                    }
                }
            }

            if (removedInterstitialCount == 0) {
                throw PatchException("Could not find any InterstitialAd load/show calls to disable")
            }
        }

        if (replacedCacheCount == 0) {
            throw PatchException("No getCacheDir() calls were replaced in DocumentViewActivity or its AsyncTasks")
        }
        if (exportHookCount == 0) {
            throw PatchException("No downloader AsyncTask hooks were installed")
        }
        if (spoofedInstallerCount == 0) {
            throw PatchException("No installer source calls were found to spoof")
        }
    }
}

private fun isInterstitialAdLoadOrShow(ref: MethodReference): Boolean =
    ref.definingClass == INTERSTITIAL_AD_TYPE &&
        ref.returnType == "V" &&
        (ref.parameterTypes == INTERSTITIAL_LOAD_PARAMS || ref.parameterTypes == INTERSTITIAL_SHOW_PARAMS)

private data class DocumentDtoFields(
    val dtoType: String,
    val idFieldRef: String,
    val nameFieldRef: String,
)

/**
 * Discovers the obfuscated DocumentDto class and its `id` and `name` String fields
 * from DocumentViewActivity's export method (which uses ACTION_CREATE_DOCUMENT).
 */
private fun resolveDocumentDtoFields(activityClassDef: ClassDef): DocumentDtoFields {
    for (method in activityClassDef.methods) {
        val instructions = method.implementation?.instructions?.toList() ?: continue
        val createDocIndex = instructions.indexOfFirst { instruction ->
            instruction is ReferenceInstruction &&
                (instruction.reference as? StringReference)?.string == CREATE_DOCUMENT_ACTION
        }
        if (createDocIndex < 0) continue

        val activityDtoField = instructions
            .drop(createDocIndex)
            .filter { it.opcode == Opcode.IGET_OBJECT }
            .mapNotNull { (it as? ReferenceInstruction)?.reference as? FieldReference }
            .firstOrNull { it.definingClass == DOCUMENT_ACTIVITY_TYPE }
            ?: continue

        val dtoType = activityDtoField.type

        val idField = instructions
            .take(createDocIndex)
            .filter { it.opcode == Opcode.IGET_OBJECT }
            .mapNotNull { (it as? ReferenceInstruction)?.reference as? FieldReference }
            .firstOrNull { it.definingClass == dtoType && it.type == "Ljava/lang/String;" }
            ?: continue

        val nameField = instructions
            .drop(createDocIndex)
            .filter { it.opcode == Opcode.IGET_OBJECT }
            .mapNotNull { (it as? ReferenceInstruction)?.reference as? FieldReference }
            .firstOrNull { it.definingClass == dtoType && it.type == "Ljava/lang/String;" }
            ?: continue

        return DocumentDtoFields(
            dtoType = dtoType,
            idFieldRef = "${idField.definingClass}->${idField.name}:${idField.type}",
            nameFieldRef = "${nameField.definingClass}->${nameField.name}:${nameField.type}",
        )
    }

    throw PatchException("Could not resolve DocumentDto id/name fields from $DOCUMENT_ACTIVITY_TYPE")
}
