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
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference

private const val DOCUMENT_ACTIVITY_TYPE = "Lcom/min/car/activity/DocumentViewActivity;"
private const val EXTENSION_CLASS = "Lapp/viktormax3/extension/carmin/RedirectCacheExtension;"
private const val GET_CACHE_DIR_REF = "Landroid/content/Context;->getCacheDir()Ljava/io/File;"
private const val FILE_OUTPUT_STREAM_INIT = "Ljava/io/FileOutputStream;-><init>(Ljava/io/File;)V"
private const val CREATE_DOCUMENT_ACTION = "android.intent.action.CREATE_DOCUMENT"

@Suppress("unused")
val redirectCachePatch = patch(
    name = "Redirect document cache to Download/Carmin",
    description = "Stores documents in external app files and automatically saves readable copies of PDF, SVG and images to /sdcard/Download/Carmin without extra permissions.",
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

        val activityClassDef = candidateClasses.firstOrNull { it.type == DOCUMENT_ACTIVITY_TYPE }
            ?: throw PatchException("Could not find $DOCUMENT_ACTIVITY_TYPE")

        val (dtoType, idFieldRef, nameFieldRef) = resolveDocumentDtoFields(activityClassDef)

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

            // 2. For document download AsyncTasks (images, PDF, SVG), capture the document title
            // in doInBackground and export a readable copy to Download/Carmin in onPostExecute.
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

        if (replacedCount == 0) {
            throw PatchException("No getCacheDir() calls were replaced in DocumentViewActivity or its AsyncTasks")
        }
        if (exportHookCount == 0) {
            throw PatchException("No downloader AsyncTask hooks were installed")
        }
    }
}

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
