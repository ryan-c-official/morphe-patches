/*
 * Perplexity (ai.perplexity.app.android) - keep uploaded images at full quality.
 *
 * The upload pipeline decodes every picked image into a Bitmap, scales it down, then re-encodes it
 * as JPEG. Several places in the app impose a cap; this patch lifts all of them in place:
 *
 *  - `spe.a(Uri, int)`                 JPEG quality 0x50 (80) -> 0x64 (100)
 *  - every `rpe` construction           max edge 0x438 / 0x200 -> 0x2000 (1080/512 -> 8192 px)
 *  - voice `ImageProcessor`             0x400 / 1024.0f / 0x55 -> 0x2000 / 8192.0f / 0x64
 *
 * Downloads are deliberately untouched: the share/save path already copies the remote asset byte
 * for byte and the save-to-gallery path re-encodes to PNG at quality 100, so neither loses anything
 * inside the app. The softer renditions shown in-thread come from the server.
 */
package app.morphe.patches.perplexity

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.Match
import app.morphe.patcher.extensions.InstructionExtensions.instructions
import app.morphe.patcher.extensions.InstructionExtensions.replaceInstruction
import app.morphe.patcher.patch.ApkFileType
import app.morphe.patcher.patch.BytecodePatchContext
import app.morphe.patcher.patch.Compatibility
import app.morphe.patcher.patch.Patch
import app.morphe.patcher.patch.PatchContext
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.util.proxy.mutableTypes.MutableClass
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.builder.BuilderInstruction
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.iface.instruction.NarrowHatLiteralInstruction
import com.android.tools.smali.dexlib2.iface.instruction.NarrowLiteralInstruction
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.MethodReference

private const val COMPATIBLE_PACKAGE = "ai.perplexity.app.android"

/** Full-resolution ceiling that replaces every downscale target. */
private const val MAX_EDGE = 0x2000 // 8192 px

/** The same ceiling as the top 16 bits of its IEEE-754 float form (8192.0f). */
private const val MAX_EDGE_HAT: Short = 0x4600

/** Full smali literal for 8192.0f, used when rewriting a `const/high16`. */
private const val MAX_EDGE_FLOAT = "0x46000000"

/** Bitmap.compress() quality; 100 is effectively lossless for JPEG. */
private const val QUALITY = 0x64

/**
 * Signature of the resizable-image wrapper Perplexity constructs for every image upload:
 * `(spe imageHelper, Uri uri, int maxEdge, u79 continuation)`. The third parameter is the
 * downscale target, so the constant feeding it is the thing to raise.
 */
private val IMAGE_REQUEST_CONSTRUCTOR_PARAMS =
    listOf("Lspe;", "Landroid/net/Uri;", "I", "Lu79;")

/** `[B spe.a(Landroid/net/Uri;I)` - decodes the picked Uri and re-encodes it as JPEG. */
private val imageCompressHelper = Fingerprint(
    returnType = "[B",
    parameters = listOf("Landroid/net/Uri;", "I"),
)

/**
 * The voice/context image processor. It is not obfuscated, so it is addressed by its real type;
 * the method-name fallback keeps working if a future build renames the class but keeps the
 * (also unobfuscated) `resizeIfNeeded` / `compressToJPEG` method names.
 */
private const val VOICE_IMAGE_PROCESSOR = "Lai/perplexity/multimodal/voice/impl/ImageProcessor;"

/** Finds the voice image processor, preferring the real type name. */
private fun BytecodePatchContext.voiceImageProcessor(): MutableClass {
    mutableClassDefByOrNull(VOICE_IMAGE_PROCESSOR)?.let { return it }

    var found: MutableClass? = null
    classDefForEach { classDef ->
        if (found != null) return@classDefForEach
        if (classDef.methods.any { it.name == "resizeIfNeeded" }) {
            found = mutableClassDefBy(classDef)
        }
    }
    return found ?: error("voice ImageProcessor not found")
}

/** Index of the instruction that writes [register], searching backwards from [from]. */
private fun List<BuilderInstruction>.writerOf(register: Int, from: Int): Int? {
    for (i in from - 1 downTo 0) {
        val instruction = this[i]
        if (instruction is OneRegisterInstruction && instruction.registerA == register) return i
    }
    return null
}

/** True when [this] invokes a constructor with the resizable-image parameter list. */
private fun Instruction.isImageRequestConstructor(): Boolean {
    if (opcode != Opcode.INVOKE_DIRECT) return false
    val reference = (this as? ReferenceInstruction)?.reference as? MethodReference ?: return false
    if (reference.name != "<init>") return false
    return reference.parameterTypes.toList() == IMAGE_REQUEST_CONSTRUCTOR_PARAMS
}

/**
 * Rewrites the int constant feeding the max-edge argument of every image-request construction in
 * this method. Anchoring on the constructor call rather than a class name means R8 renaming of the
 * enclosing class cannot break the patch, and the register is read from the call itself so the
 * right constant is always the one changed.
 *
 * @return how many sites were rewritten.
 */
private fun MutableMethod.raiseImageRequestMaxEdges(): Int {
    // Abstract and native methods have no body; those must be skipped rather than read.
    if (implementation == null) return 0
    val list = instructions
    var patched = 0
    for (callIndex in list.indices.reversed()) {
        val call = list[callIndex]
        if (!call.isImageRequestConstructor()) continue

        // invoke-direct {receiver, spe, Uri, int, u79}: the int sits in the fourth register slot
        // (registerF), not the last one.
        val registers = (call as FiveRegisterInstruction)
        val maxEdgeRegister = registers.registerF
        val writer = list.writerOf(maxEdgeRegister, callIndex) ?: continue
        val constant = list[writer]
        if (constant.opcode != Opcode.CONST_16) continue

        replaceInstruction(writer, "const/16 v$maxEdgeRegister, 0x${MAX_EDGE.toString(16)}")
        patched++
    }
    return patched
}

/** Replaces the CONST_16 [literal] with [replacement], preserving its destination register. */
private fun MutableMethod.replaceConst16(literal: Int, replacement: String): Boolean {
    val list = instructions
    val index = list.indexOfFirst { instruction ->
        instruction.opcode == Opcode.CONST_16 &&
            instruction is NarrowLiteralInstruction &&
            instruction.narrowLiteral == literal
    }
    if (index < 0) return false

    val register = (list[index] as OneRegisterInstruction).registerA
    replaceInstruction(index, replacement.replace("<reg>", "v$register"))
    return true
}

/** Replaces the `const/high16` hat-literal [hatLiteral], preserving its destination register. */
private fun MutableMethod.replaceHat16(hatLiteral: Short, replacement: String): Boolean {
    val list = instructions
    val index = list.indexOfFirst { instruction ->
        instruction.opcode == Opcode.CONST_HIGH16 &&
            instruction is NarrowHatLiteralInstruction &&
            instruction.hatLiteral == hatLiteral
    }
    if (index < 0) return false

    val register = (list[index] as OneRegisterInstruction).registerA
    replaceInstruction(index, replacement.replace("<reg>", "v$register"))
    return true
}

/** The method this class declares under [name]. Fails loudly when R8 renamed it away. */
private fun MutableClass.methodNamed(name: String): MutableMethod =
    methods.firstOrNull { it.name == name }
        ?: error("$name not found in $type")

/**
 * Walks every class in the app and raises the max-edge constant of each image-request
 * construction. Returns the classes that were touched, for the summary line.
 *
 * Filtering on the raw (immutable) instruction list before converting a class to mutable keeps this
 * cheap: only the handful of classes that actually construct an image request get wrapped.
 */
private fun BytecodePatchContext.raiseAllImageRequestMaxEdges(): List<String> {
    val touched = mutableListOf<String>()
    classDefForEach { classDef ->
        val hasSite = classDef.methods.any { method ->
            method.implementation?.instructions?.any { it.isImageRequestConstructor() } == true
        }
        if (!hasSite) return@classDefForEach

        val mutable = mutableClassDefBy(classDef)
        var patched = 0
        for (method in mutable.methods) {
            patched += method.raiseImageRequestMaxEdges()
        }
        if (patched > 0) touched += "${mutable.type} ($patched)"
    }
    return touched
}

@Suppress("unused")
val raiseUploadedImageQuality: Patch = bytecodePatch(
    name = "Raise uploaded image quality",
    description = "Keeps picked images at full resolution and JPEG quality 100 on upload, " +
        "instead of downscaling them to 1080 px (512 px for project files, 1024 px for voice) " +
        "and compressing at quality 80-85.",
) {
    compatibleWith(
        Compatibility(
            packageName = COMPATIBLE_PACKAGE,
            name = "Perplexity",
            apkFileType = ApkFileType.APK,
        ),
    )

    execute {
        // spe.a(Uri, int): JPEG quality 0x50 (80) -> 0x64 (100).
        val helperMatch: Match = imageCompressHelper.match()
        check(
            helperMatch.method.replaceConst16(
                literal = 0x50,
                replacement = "const/16 <reg>, 0x${QUALITY.toString(16)}",
            ),
        ) { "spe quality constant 0x50 not found" }

        // Every image-request construction: max edge -> 8192 px.
        val touched = raiseAllImageRequestMaxEdges()
        check(touched.isNotEmpty()) { "no image-request construction found" }

        // Voice image processor: size gate 0x400 (1024 px) -> 0x2000 (8192 px).
        val processor = voiceImageProcessor()
        check(
            processor.methodNamed("resizeIfNeeded").replaceConst16(
                literal = 0x400,
                replacement = "const/16 <reg>, 0x${MAX_EDGE.toString(16)}",
            ),
        ) { "voice size gate 0x400 not found" }

        // ... its scale ratio 1024.0f -> 8192.0f.
        check(
            processor.methodNamed("resizeIfNeeded").replaceHat16(
                hatLiteral = 0x4480,
                replacement = "const/high16 <reg>, $MAX_EDGE_FLOAT",
            ),
        ) { "voice scale ratio 0x4480 not found" }

        // ... and its JPEG quality 0x55 (85) -> 0x64 (100).
        check(
            processor.methodNamed("compressToJPEG").replaceConst16(
                literal = 0x55,
                replacement = "const/16 <reg>, 0x${QUALITY.toString(16)}",
            ),
        ) { "voice quality constant 0x55 not found" }
    }
}