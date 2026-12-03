package app.viktormax3.patches.carmin

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.instructionsOrNull
import app.morphe.patcher.extensions.InstructionExtensions.replaceInstruction
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.classDefForEach
import app.morphe.patcher.patch.mutableClassDefBy
import app.morphe.patcher.patch.patch
import app.morphe.patcher.util.registersUsed
import app.viktormax3.patches.shared.Constants.COMPATIBILITY_CARMIN
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction

private const val DOCUMENT_ACTIVITY_TYPE = "Lcom/min/car/activity/DocumentViewActivity;"
private const val EXTENSION_CLASS = "Lapp/viktormax3/extension/carmin/RedirectCacheExtension;"
private const val GET_CACHE_DIR_REF = "Landroid/content/Context;->getCacheDir()Ljava/io/File;"
private const val FILE_OUTPUT_STREAM_INIT = "Ljava/io/FileOutputStream;-><init>(Ljava/io/File;)V"

@Suppress("unused")
val redirectCachePatch = patch(
    name = "Redirect document cache to Download/Carmin",
    description = "Stores documents in external app files and automatically saves copies of PDF, SVG and images to /sdcard/Download/Carmin without extra permissions.",
    default = true,
) {
    compatibleWith(COMPATIBILITY_CARMIN)

    extendWith("extensions/extension.mpe")

    execute {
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
            if (hasCacheDirCall) {
                candidateClasses += classDef
            }
        }

        if (candidateClasses.isEmpty()) {
            throw PatchException("Could not find $DOCUMENT_ACTIVITY_TYPE or its cache tasks")
        }

        var replacedCount = 0
        var exportHookCount = 0

        candidateClasses.forEach { classDef ->
            val mutableClass = mutableClassDefBy(classDef)

            // 1. Redirect getCacheDir() calls to app-specific external files dir (zero permissions).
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

            // 2. For document download AsyncTasks (images, PDF, SVG), export a copy to Download/Carmin via MediaStore.
            val isDownloaderTask = mutableClass.superclass == "Landroid/os/AsyncTask;" &&
                mutableClass.methods.any { method ->
                    method.name == "doInBackground" &&
                        method.instructionsOrNull?.any { instruction ->
                            instruction is ReferenceInstruction &&
                                instruction.reference.toString() == FILE_OUTPUT_STREAM_INIT
                        } == true
                }

            if (isDownloaderTask) {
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

        if (replacedCount == 0) {
            throw PatchException("No getCacheDir() calls were replaced in DocumentViewActivity or its AsyncTasks")
        }
        if (exportHookCount == 0) {
            throw PatchException("No downloader AsyncTask onPostExecute hooks were installed")
        }
    }
}
