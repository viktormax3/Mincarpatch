package app.viktormax3.patches.carmin

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.instructionsOrNull
import app.morphe.patcher.extensions.InstructionExtensions.replaceInstruction
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.classDefForEach
import app.morphe.patcher.patch.mutableClassDefBy
import app.morphe.patcher.patch.patch
import app.morphe.patcher.patch.resourceXml
import app.morphe.patcher.util.registersUsed
import app.viktormax3.patches.shared.Constants.COMPATIBILITY_CARMIN
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction

private const val DOCUMENT_ACTIVITY_TYPE = "Lcom/min/car/activity/DocumentViewActivity;"
private const val EXTENSION_CLASS = "Lapp/viktormax3/extension/carmin/RedirectCacheExtension;"
private const val GET_CACHE_DIR_REF = "Landroid/content/Context;->getCacheDir()Ljava/io/File;"

@Suppress("unused")
val redirectCachePatch = patch(
    name = "Redirect document cache to Download/Carmin",
    description = "Saves and reads downloaded PDF, SVG and image documents in /sdcard/Download/Carmin instead of internal app cache.",
    default = true,
) {
    compatibleWith(COMPATIBILITY_CARMIN)

    extendWith("extensions/extension.mpe")

    execute {
        // 1. Add storage permissions to AndroidManifest.xml so Download/Carmin is writable on Android 6-15+.
        resourceXml("AndroidManifest.xml").use { manifest ->
            val existingPermissions = manifest.root
                .children("uses-permission")
                .mapNotNull { it.attribute("android:name") }
                .toSet()

            if ("android.permission.MANAGE_EXTERNAL_STORAGE" !in existingPermissions) {
                manifest.root.insertChild(0, "uses-permission") {
                    setAttribute("android:name", "android.permission.MANAGE_EXTERNAL_STORAGE")
                }
            }
            if ("android.permission.WRITE_EXTERNAL_STORAGE" !in existingPermissions) {
                manifest.root.insertChild(0, "uses-permission") {
                    setAttribute("android:name", "android.permission.WRITE_EXTERNAL_STORAGE")
                    setAttribute("android:maxSdkVersion", "32")
                }
            }
            if ("android.permission.READ_EXTERNAL_STORAGE" !in existingPermissions) {
                manifest.root.insertChild(0, "uses-permission") {
                    setAttribute("android:name", "android.permission.READ_EXTERNAL_STORAGE")
                    setAttribute("android:maxSdkVersion", "32")
                }
            }

            manifest.root.children("application").firstOrNull()?.let { application ->
                if (!application.hasAttribute("android:requestLegacyExternalStorage")) {
                    application.setAttribute("android:requestLegacyExternalStorage", "true")
                }
            }
        }

        // 2. Find DocumentViewActivity and its AsyncTask helpers (images, PDF, SVG, printing)
        // without turning unrelated classes mutable.
        val candidateClasses = mutableListOf<ClassDef>()
        classDefForEach { classDef ->
            val isDocumentClass = classDef.type == DOCUMENT_ACTIVITY_TYPE || (
                classDef.superclass == "Landroid/os/AsyncTask;" &&
                    classDef.fields.any { it.type == DOCUMENT_ACTIVITY_TYPE }
                )
            if (!isDocumentClass) return@classDefForEach

            val hasCacheDirCall = classDef.methods.any { method ->
                method.implementation?.instructions?.any { instruction ->
                    instruction is ReferenceInstruction &&
                        instruction.reference.toString() == GET_CACHE_DIR_REF
                } == true
            }
            if (hasCacheDirCall || classDef.type == DOCUMENT_ACTIVITY_TYPE) {
                candidateClasses += classDef
            }
        }

        if (candidateClasses.none { it.type == DOCUMENT_ACTIVITY_TYPE }) {
            throw PatchException("Could not find $DOCUMENT_ACTIVITY_TYPE")
        }

        // 3. Hook DocumentViewActivity.onCreate to prompt for storage permission if needed,
        // and replace getCacheDir() calls in the document classes.
        var replacedCount = 0
        candidateClasses.forEach { classDef ->
            val mutableClass = mutableClassDefBy(classDef)

            if (mutableClass.type == DOCUMENT_ACTIVITY_TYPE) {
                val onCreate = mutableClass.methods.firstOrNull { method ->
                    method.name == "onCreate" &&
                        method.parameterTypes == listOf("Landroid/os/Bundle;")
                } ?: throw PatchException("Could not find DocumentViewActivity.onCreate(Bundle)")

                onCreate.addInstructions(
                    0,
                    "invoke-static/range { p0 .. p0 }, $EXTENSION_CLASS->ensureStoragePermission(Landroid/app/Activity;)V"
                )
            }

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
                    replacedCount++
                }
            }
        }

        if (replacedCount == 0) {
            throw PatchException("No getCacheDir() calls were replaced in DocumentViewActivity or its AsyncTasks")
        }
    }
}
