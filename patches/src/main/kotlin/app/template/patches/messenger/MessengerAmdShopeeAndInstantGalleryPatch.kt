package app.template.patches.messenger

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.addInstructionsWithLabels
import app.morphe.patcher.extensions.InstructionExtensions.getInstruction
import app.morphe.patcher.patch.ApkFileType
import app.morphe.patcher.patch.AppTarget
import app.morphe.patcher.patch.Compatibility
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.patch.document
import app.morphe.patcher.patch.retainOriginalV1Signature
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod.Companion.toMutable
import app.morphe.patcher.util.smali.ExternalLabel
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.builder.MutableMethodImplementation
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.OffsetInstruction
import com.android.tools.smali.dexlib2.iface.instruction.SwitchPayload
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import org.w3c.dom.Document
import org.w3c.dom.Element

internal val COMPATIBILITY_MESSENGER_AMD = Compatibility(
    name = "Messenger AMD",
    packageName = "com.facebook.orca",
    apkFileType = ApkFileType.APK,
    appIconColor = 0x0866FF,
    targets = listOf(
        // MessengerAMD v1.1.7, base Messenger 588.1.0.66.98.
        AppTarget(version = "588.1.0.66.98"),
    ),
)

private const val HOOK_INSTALLER_CLASS = "Lcom/facebook/Mei/core/HookInstaller;"
private const val INSTANT_LAUNCH_CLASS = "LX/Yyp;"
private const val INSTANT_LAUNCH_METHOD = "A1q"
private const val INSTANT_COMPOSER_CLASS =
    "Lcom/facebook/messaging/quicksnap/creation/composer/MsgrQuicksnapComposerFragment;"
private const val INSTANT_COMPOSER_VIEW_CREATED = "onViewCreated"
private const val INSTANT_PICK_ACTIVITY = "app.template.extension.extension.InstantPickActivity"
private const val INSTANT_SHUTTER_CALL =
    "Lapp/template/extension/extension/InstantGallery;->shutter(Ljava/lang/Object;Ljava/lang/Object;)I"
private const val INSTANT_ATTACH_CALL =
    "Lapp/template/extension/extension/InstantGallery;->attachGalleryButton(Ljava/lang/Object;Landroid/view/View;)V"

@Suppress("unused")
val disableDailyShopeeAdMessengerAmdPatch = bytecodePatch(
    name = "Disable daily Shopee ad (Messenger AMD)",
    description = "Chặn Messenger AMD v1.1.7 tự mở link Shopee mỗi ngày.",
    default = true,
) {
    compatibleWith(COMPATIBILITY_MESSENGER_AMD)

    execute {
        retainOriginalV1Signature()

        val classDef = classDefByOrNull(HOOK_INSTALLER_CLASS)
            ?: throw PatchException("Không tìm thấy $HOOK_INSTALLER_CLASS. Patch chỉ hỗ trợ MessengerAMD v1.1.7.")

        mutableClassDefBy(classDef).methods.apply {
            val target = single {
                it.name == "installDailyShopeeAffiliate" &&
                    it.parameterTypes.isEmpty() &&
                    it.returnType == "V"
            }
            remove(target)
            add(
                ImmutableMethod(
                    target.definingClass,
                    target.name,
                    target.parameters,
                    target.returnType,
                    target.accessFlags and AccessFlags.NATIVE.value.inv(),
                    target.annotations,
                    target.hiddenApiRestrictions,
                    MutableMethodImplementation(1),
                ).toMutable().apply { addInstructions(0, "return-void") },
            )
        }
    }
}

@Suppress("unused")
val instantGalleryMessengerAmdPatch = bytecodePatch(
    name = "Choose gallery photo for Instants (Messenger AMD)",
    description = "Ảnh tức thì (QuickSnap) vẫn chụp bình thường; thêm nút Thư viện để chọn ảnh có sẵn.",
    default = true,
) {
    compatibleWith(COMPATIBILITY_MESSENGER_AMD)
    extendWith("extensions/extension.mpe")

    execute {
        retainOriginalV1Signature()

        val composerDef = classDefByOrNull(INSTANT_COMPOSER_CLASS)
            ?: throw PatchException("Không tìm thấy $INSTANT_COMPOSER_CLASS. Patch chỉ hỗ trợ MessengerAMD v1.1.7.")
        val composer = mutableClassDefBy(composerDef)
        val viewCreated = composer.methods.singleOrNull {
            it.name == INSTANT_COMPOSER_VIEW_CREATED &&
                it.parameterTypes.map { type -> type.toString() } == listOf("Landroid/view/View;", "Landroid/os/Bundle;") &&
                it.returnType == "V"
        } ?: throw PatchException("Không tìm thấy onViewCreated trong MessengerAMD v1.1.7.")
        if (viewCreated.implementation == null) {
            throw PatchException("onViewCreated không có bytecode trong MessengerAMD v1.1.7.")
        }
        if (viewCreated.implementation!!.registerCount - parameterWordCount(viewCreated) < 2) {
            throw PatchException("onViewCreated thiếu thanh ghi trong MessengerAMD v1.1.7.")
        }
        if (0 in viewCreated.jumpTargets()) {
            throw PatchException("onViewCreated có nhảy về đầu trong MessengerAMD v1.1.7.")
        }
        viewCreated.addInstructions(0, """
            move-object/from16 v0, p0
            move-object/from16 v1, p1
            invoke-static {v0, v1}, $INSTANT_ATTACH_CALL
        """.trimIndent())

        val launchDef = classDefByOrNull(INSTANT_LAUNCH_CLASS)
            ?: throw PatchException("Không tìm thấy $INSTANT_LAUNCH_CLASS. Patch chỉ hỗ trợ MessengerAMD v1.1.7.")
        val method = mutableClassDefBy(launchDef).methods.singleOrNull {
            it.name == INSTANT_LAUNCH_METHOD &&
                it.parameterTypes.map { type -> type.toString() } == listOf("LX/cPE;", "LX/RrF;", "Ljava/lang/String;") &&
                it.returnType == "V"
        } ?: throw PatchException("Không tìm thấy camera shutter trong MessengerAMD v1.1.7.")
        if (method.implementation == null) {
            throw PatchException("Camera shutter không có bytecode trong MessengerAMD v1.1.7.")
        }
        val locals = method.implementation!!.registerCount - parameterWordCount(method)
        if (locals < 2) {
            throw PatchException("Camera shutter thiếu thanh ghi trong MessengerAMD v1.1.7.")
        }
        if (0 in method.jumpTargets()) {
            throw PatchException("Camera shutter có nhảy về đầu trong MessengerAMD v1.1.7.")
        }
        method.addInstructionsWithLabels(0, """
            move-object/from16 v0, p0
            move-object/from16 v1, p1
            invoke-static {v0, v1}, $INSTANT_SHUTTER_CALL
            move-result v0
            if-eqz v0, :stock_capture
            return-void
        """.trimIndent(), ExternalLabel("stock_capture", method.getInstruction(0)))
        document("AndroidManifest.xml").use { it.addInstantGalleryManifest() }
    }
}

private fun parameterWordCount(method: Method): Int =
    method.parameterTypes.sumOf { if (it == "J" || it == "D") 2 else 1 } +
        if (AccessFlags.STATIC.isSet(method.accessFlags)) 0 else 1

private fun Method.jumpTargets(): Set<Int> {
    val code = implementation!!.instructions.toList()
    val addresses = IntArray(code.size + 1)
    for (i in code.indices) addresses[i + 1] = addresses[i] + code[i].codeUnits
    val indexAt = code.indices.associateBy { addresses[it] }
    val targets = mutableSetOf<Int>()
    code.forEachIndexed { i, instruction ->
        if (instruction !is OffsetInstruction) return@forEachIndexed
        val landing = addresses[i] + instruction.codeOffset
        if (instruction.opcode == Opcode.PACKED_SWITCH || instruction.opcode == Opcode.SPARSE_SWITCH) {
            (indexAt[landing]?.let(code::get) as? SwitchPayload)?.switchElements
                ?.forEach { case -> indexAt[addresses[i] + case.offset]?.let(targets::add) }
        } else {
            indexAt[landing]?.let(targets::add)
        }
    }
    implementation!!.tryBlocks.forEach { block ->
        block.exceptionHandlers.forEach { handler ->
            indexAt[handler.handlerCodeAddress]?.let(targets::add)
        }
    }
    return targets
}

private fun Document.addInstantGalleryManifest() {
    val root = documentElement ?: throw PatchException("AndroidManifest.xml không có root")
    val application = getElementsByTagName("application").item(0) as? Element
        ?: throw PatchException("Không tìm thấy application trong AndroidManifest.xml")
    val existingActivities = application.getElementsByTagName("activity")
    var hasActivity = false
    for (i in 0 until existingActivities.length) {
        val activity = existingActivities.item(i) as? Element ?: continue
        if (activity.getAttribute("android:name") == INSTANT_PICK_ACTIVITY) {
            hasActivity = true
            break
        }
    }
    if (!hasActivity) {
        application.appendChild(createElement("activity").also { screen ->
            listOf(
                "name" to INSTANT_PICK_ACTIVITY,
                "exported" to "false",
                "excludeFromRecents" to "true",
                "theme" to "@android:style/Theme.Translucent.NoTitleBar",
                "configChanges" to "orientation|screenSize|smallestScreenSize|screenLayout|keyboardHidden",
            ).forEach { (name, value) -> screen.setAttribute("android:$name", value) }
        })
    }
    val children = root.childNodes
    val queries = (0 until children.length).map { children.item(it) }.filterIsInstance<Element>()
        .firstOrNull { it.tagName == "queries" } ?: createElement("queries").also { root.appendChild(it) }
    val pick = createElement("intent")
    pick.appendChild(createElement("action").also {
        it.setAttribute("android:name", "android.intent.action.PICK")
    })
    pick.appendChild(createElement("data").also {
        it.setAttribute("android:mimeType", "image/*")
    })
    queries.appendChild(pick)
    val getContent = createElement("intent")
    getContent.appendChild(createElement("action").also {
        it.setAttribute("android:name", "android.intent.action.GET_CONTENT")
    })
    getContent.appendChild(createElement("category").also {
        it.setAttribute("android:name", "android.intent.category.OPENABLE")
    })
    getContent.appendChild(createElement("data").also {
        it.setAttribute("android:mimeType", "image/*")
    })
    queries.appendChild(getContent)
}
