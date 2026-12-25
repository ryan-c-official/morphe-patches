/*
 * Google Photos (com.google.android.apps.photos) - fix the set-wallpaper crash.
 *
 * SYMPTOM
 *   java.lang.RuntimeException caused by
 *   android.content.ActivityNotFoundException: Unable to find explicit activity class
 *   {com.google.android.apps.photos/com.google.android.apps.photos.setwallpaper.SetWallpaperActivity}
 *   thrown while HomeActivity is in front (a "Crash Recovery" notification, app restarts).
 *
 * WHY IT HAPPENS
 *   The media-viewer presenter builds an ACTION_ATTACH_DATA + image/<mime> intent, and on one
 *   branch pins it to Photos' own cropper with
 *       Intent.setClassName(getPackageName(), "com.google.android.apps.photos.setwallpaper.SetWallpaperActivity")
 *   and then calls Context.startActivity() with no resolution check. The component is declared in
 *   the shipped manifest, so the launch only fails on installs where the activity is not resolvable
 *   at runtime (component disabled, stripped/lite repack, cloned package). startActivity then throws
 *   ActivityNotFoundException on the UI thread and the process dies.
 *
 * FIX (one launch site, three behaviours)
 *   1. component resolves            -> startActivity exactly as before;
 *   2. component missing/disabled    -> clear the component and re-resolve the same intent, so the
 *                                       platform's own ATTACH_DATA (set-as) handler takes it;
 *   3. nothing can handle it         -> skip the launch instead of throwing.
 *
 * ANCHORING (obfuscation-proof: R8 renames classes every build, these literals do not)
 *   The method is the only one in the APK that both references the fully-qualified
 *   "com.google.android.apps.photos.setwallpaper.SetWallpaperActivity" const-string and invokes
 *   Context->startActivity(Intent). The launch site inside it is asserted to be a 2-argument
 *   invoke of that exact framework method, followed by a goto and a return-void tail, so a build
 *   whose register allocation moved is rejected instead of silently corrupted.
 */
package app.morphe.patches.photos

import app.morphe.patcher.extensions.InstructionExtensions.addInstructionsWithLabels
import app.morphe.patcher.extensions.InstructionExtensions.instructions
import app.morphe.patcher.patch.ApkFileType
import app.morphe.patcher.patch.BytecodePatchContext
import app.morphe.patcher.patch.Compatibility
import app.morphe.patcher.patch.Patch
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import app.morphe.patcher.util.smali.ExternalLabel
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.VariableRegisterInstruction
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference

private const val COMPATIBLE_PACKAGE = "com.google.android.apps.photos"

private const val SET_WALLPAPER_ACTIVITY =
    "com.google.android.apps.photos.setwallpaper.SetWallpaperActivity"

private const val CONTEXT_START_ACTIVITY = "Landroid/content/Context;->startActivity(Landroid/content/Intent;)V"

private fun Instruction.referencesSetWallpaperActivity(): Boolean =
    opcode == Opcode.CONST_STRING &&
        ((this as? ReferenceInstruction)?.reference as? StringReference)?.string == SET_WALLPAPER_ACTIVITY

private fun Instruction.isContextStartActivity(): Boolean {
    if (opcode != Opcode.INVOKE_VIRTUAL) return false
    val reference = (this as? ReferenceInstruction)?.reference as? MethodReference ?: return false
    return "${reference.definingClass}->${reference.name}${reference.parameterTypes.joinToString("", "(", ")")}${reference.returnType}" ==
        CONTEXT_START_ACTIVITY
}

/**
 * The media-viewer method that pins the wallpaper intent to Photos' own cropper.
 *
 * Located by the two facts that survive R8 renaming: it mentions the cropper's fully-qualified
 * class name, and it starts an activity. Exactly one method may match.
 */
private fun BytecodePatchContext.setWallpaperLauncher(): MutableMethod {
    var foundType: String? = null
    var foundName: String? = null
    var foundParameters: List<CharSequence>? = null
    var count = 0

    classDefForEach { classDef: ClassDef ->
        if (count > 1) return@classDefForEach

        classDef.methods.forEach inner@{ method ->
            if (count > 1) return@inner
            val impl = method.implementation ?: return@inner
            val body = impl.instructions.toList()
            if (!body.any { it.referencesSetWallpaperActivity() }) return@inner
            if (!body.any { it.isContextStartActivity() }) return@inner

            foundType = classDef.type
            foundName = method.name
            foundParameters = method.parameterTypes.toList()
            count++
        }
    }

    check(count == 1) {
        "expected exactly one set-wallpaper launch site, found $count — unsupported build"
    }

    val type = foundType ?: error("unreachable")
    val name = foundName ?: error("unreachable")
    val parameters = foundParameters ?: error("unreachable")
    return mutableClassDefBy(type).methods.first {
        it.name == name && it.parameterTypes.toList() == parameters
    }
}

@Suppress("unused")
val fixSetWallpaperCrash: Patch = bytecodePatch(
    name = "Fix set wallpaper crash",
    description = "Stops Photos dying with ActivityNotFoundException when the media viewer " +
        "launches its set-wallpaper cropper. If the cropper activity is not resolvable on the " +
        "installed build, the intent is re-resolved without the explicit component so the " +
        "platform's own set-as handler takes it; if nothing can handle it the launch is skipped " +
        "instead of crashing the app.",
) {
    compatibleWith(
        Compatibility(
            packageName = COMPATIBLE_PACKAGE,
            name = "Google Photos",
            apkFileType = ApkFileType.APK,
        ),
    )

    execute {
        val method = setWallpaperLauncher()

        val sites = method.instructions.withIndex().filter { it.value.isContextStartActivity() }
        check(sites.size == 1) {
            "expected exactly one startActivity call in the set-wallpaper launcher, found ${sites.size}"
        }
        val invokeIndex = sites.single().index
        val invoke = method.instructions.elementAt(invokeIndex)

        // invoke-virtual {receiver, intent}: in a dexlib2 35c both operands are packed into the
        // register list in argument order, so registerC is the Context (the receiver) and
        // registerD the Intent. Verified against this build with a diagnostic probe
        // (startActivity -> C=9 = the reused p0 Context field, D=0 = the intent).
        val registers = invoke as? FiveRegisterInstruction
            ?: error("startActivity call is not a register-list invoke")
        val registerCount = (registers as VariableRegisterInstruction).registerCount
        check(registerCount == 2) {
            "expected startActivity(Context, Intent) with 2 registers, got $registerCount"
        }
        val contextRegister = registers.registerC
        val intentRegister = registers.registerD

        // The tail after the launch must be `goto ...; return-void`, so skipping it is safe.
        val tail = method.instructions.drop(invokeIndex + 1).toList()
        check(tail.isNotEmpty() && tail.last().opcode == Opcode.RETURN_VOID) {
            "set-wallpaper launcher does not end in return-void — unsupported build"
        }
        check(tail.size >= 2 && tail.first().opcode in setOf(Opcode.GOTO, Opcode.GOTO_16, Opcode.GOTO_32)) {
            "instruction after the set-wallpaper launch is not a goto — unsupported build"
        }

        // Two local registers holding neither the context nor the intent. Every other local is
        // dead on this path (the launch is the last real statement — a goto and a return-void
        // follow it), and both are written before they are read.
        val locals = method.implementation!!.registerCount - method.parameterTypes.size - 1
        val free = (locals - 1 downTo 0).filter {
            it != intentRegister && it != contextRegister
        }
        check(free.size >= 2) { "need two free registers for the launch guard, got ${free.size}" }
        val scratch = free[0]
        val zero = free[1]

        // Context has no resolveActivity: the lookup lives on PackageManager and answers ResolveInfo.
        val guard = """
            const/4 v$zero, 0x0
            invoke-virtual {v$contextRegister}, Landroid/content/Context;->getPackageManager()Landroid/content/pm/PackageManager;
            move-result-object v$scratch
            invoke-virtual {v$scratch, v$intentRegister, v$zero}, Landroid/content/pm/PackageManager;->resolveActivity(Landroid/content/Intent;I)Landroid/content/pm/ResolveInfo;
            move-result-object v$scratch
            if-nez v$scratch, :launch_ready
            const/4 v$scratch, 0x0
            invoke-virtual {v$intentRegister, v$scratch}, Landroid/content/Intent;->setComponent(Landroid/content/ComponentName;)Landroid/content/Intent;
            invoke-virtual {v$contextRegister}, Landroid/content/Context;->getPackageManager()Landroid/content/pm/PackageManager;
            move-result-object v$scratch
            invoke-virtual {v$scratch, v$intentRegister, v$zero}, Landroid/content/pm/PackageManager;->resolveActivity(Landroid/content/Intent;I)Landroid/content/pm/ResolveInfo;
            move-result-object v$scratch
            if-nez v$scratch, :launch_ready
            goto :skip_launch
        """.trimIndent()

        // Labels are bound to the instruction objects read before insertion, so no index
        // arithmetic is repeated after the body grows.
        val launchTarget = method.instructions.elementAt(invokeIndex)
        val skipTarget = method.instructions.elementAt(invokeIndex + 1)

        method.addInstructionsWithLabels(
            invokeIndex,
            guard,
            ExternalLabel("launch_ready", launchTarget),
            ExternalLabel("skip_launch", skipTarget),
        )
    }
}