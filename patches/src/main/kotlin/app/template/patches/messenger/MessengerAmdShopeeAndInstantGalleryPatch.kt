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
import app.morphe.patcher.patch.resourceFile
import app.morphe.patcher.patch.retainOriginalV1Signature
import app.morphe.patcher.util.smali.ExternalLabel
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.OffsetInstruction
import com.android.tools.smali.dexlib2.iface.instruction.SwitchPayload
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
private const val MESSENGER_LIBNC_PATH = "lib/arm64-v8a/libnc.so"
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
    description = "Chặn Messenger AMD v1.1.7 tự mở link Shopee mỗi ngày ở tầng native libnc, giữ nguyên hook khởi động của app.",
    default = true,
) {
    compatibleWith(COMPATIBILITY_MESSENGER_AMD)

    execute {
        retainOriginalV1Signature()

        val classDef = classDefByOrNull(HOOK_INSTALLER_CLASS)
            ?: throw PatchException("Không tìm thấy $HOOK_INSTALLER_CLASS. Patch chỉ hỗ trợ MessengerAMD v1.1.7.")
        val target = classDef.methods.singleOrNull {
            it.name == "installDailyShopeeAffiliate" &&
                it.parameterTypes.isEmpty() &&
                it.returnType == "V"
        } ?: throw PatchException("Không tìm thấy installDailyShopeeAffiliate trong MessengerAMD v1.1.7.")
        if ((target.accessFlags and AccessFlags.NATIVE.value) == 0) {
            throw PatchException("installDailyShopeeAffiliate không còn là native trong MessengerAMD v1.1.7.")
        }

        // HookInstaller gọi vào libnc qua JNI; thay method native bằng stub dex sẽ làm hỏng
        // quá trình cài hook khi khởi động. Chỉ vá đúng hàm native mở Shopee thành `ret`.
        val nativeLib = resourceFile(MESSENGER_LIBNC_PATH)
        val nativeBytes = nativeLib.readBytes()
        val elf = parseMessengerElfSymbols(nativeBytes)
            ?: throw PatchException("Không đọc được ELF $MESSENGER_LIBNC_PATH. Patch không tương thích bản MessengerAMD này.")
        val symbolName = messengerJniMethodSymbol(classDef, target)
        val symbol = elf.symbols[symbolName]
            ?: throw PatchException("Không tìm thấy $symbolName trong $MESSENGER_LIBNC_PATH.")
        if (symbol.size < 4) {
            throw PatchException("Hàm $symbolName quá nhỏ trong $MESSENGER_LIBNC_PATH.")
        }
        val fileOffset = messengerVaddrToFileOffset(elf.segments, symbol.vaddr)?.toInt()
            ?: throw PatchException("Không quy đổi được địa chỉ $symbolName trong $MESSENGER_LIBNC_PATH.")
        if (fileOffset < 0 || fileOffset + 4 > nativeBytes.size) {
            throw PatchException("Địa chỉ $symbolName nằm ngoài $MESSENGER_LIBNC_PATH.")
        }
        val ret = byteArrayOf(0xC0.toByte(), 0x03, 0x5F, 0xD6.toByte())
        ret.copyInto(nativeBytes, fileOffset)
        nativeLib.writeBytes(nativeBytes)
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

private data class MessengerElfSegment(val offset: Long, val vaddr: Long, val fileSize: Long)
private data class MessengerElfSymbol(val vaddr: Long, val size: Long)
private data class MessengerElfSymbols(
    val segments: List<MessengerElfSegment>,
    val symbols: Map<String, MessengerElfSymbol>,
)

private fun parseMessengerElfSymbols(bytes: ByteArray): MessengerElfSymbols? {
    if (bytes.size < 0x40) return null
    if (bytes[0] != 0x7F.toByte() ||
        bytes[1] != 'E'.code.toByte() ||
        bytes[2] != 'L'.code.toByte() ||
        bytes[3] != 'F'.code.toByte() ||
        bytes[4].toInt() != 2
    ) {
        return null
    }

    val sectionHeaderOffset = messengerReadU64(bytes, 0x28)
    val sectionHeaderEntrySize = messengerReadU16(bytes, 0x3A)
    val sectionHeaderCount = messengerReadU16(bytes, 0x3C)
    if (sectionHeaderOffset < 0 || sectionHeaderEntrySize < 64 || sectionHeaderCount == 0) return null

    data class Section(
        val type: Long,
        val offset: Long,
        val size: Long,
        val link: Int,
        val entrySize: Long,
    )

    val sections = ArrayList<Section>(sectionHeaderCount)
    for (index in 0 until sectionHeaderCount) {
        val base = sectionHeaderOffset + index.toLong() * sectionHeaderEntrySize
        if (base < 0 || base + 64 > bytes.size) return null
        val offset = base.toInt()
        sections.add(
            Section(
                type = messengerReadU32(bytes, offset + 4),
                offset = messengerReadU64(bytes, offset + 24),
                size = messengerReadU64(bytes, offset + 32),
                link = messengerReadU32(bytes, offset + 40).toInt(),
                entrySize = messengerReadU64(bytes, offset + 56),
            ),
        )
    }

    val dynsym = sections.firstOrNull { it.type == 11L } ?: return null
    if (dynsym.link !in sections.indices) return null
    val dynstr = sections[dynsym.link]
    val symbolEntrySize = if (dynsym.entrySize >= 24) dynsym.entrySize else 24L
    if (dynsym.offset < 0 || dynsym.size < 0) return null

    val symbolCount = (dynsym.size / symbolEntrySize).toInt()
    val symbols = HashMap<String, MessengerElfSymbol>()
    for (index in 0 until symbolCount) {
        val entryOffset = dynsym.offset + index.toLong() * symbolEntrySize
        if (entryOffset < 0 || entryOffset + 24 > bytes.size) break
        val offset = entryOffset.toInt()
        val nameIndex = messengerReadU32(bytes, offset).toInt()
        val value = messengerReadU64(bytes, offset + 8)
        val size = messengerReadU64(bytes, offset + 16)
        if (nameIndex <= 0 || value == 0L || size == 0L) continue
        val nameOffset = dynstr.offset + nameIndex.toLong()
        if (nameOffset < 0 || nameOffset >= bytes.size) continue
        val name = messengerReadCString(bytes, nameOffset.toInt())
        if (name.startsWith("Java_")) {
            symbols[name] = MessengerElfSymbol(value, size)
        }
    }

    val programHeaderOffset = messengerReadU64(bytes, 0x20)
    val programHeaderEntrySize = messengerReadU16(bytes, 0x36)
    val programHeaderCount = messengerReadU16(bytes, 0x38)
    if (programHeaderOffset < 0 || programHeaderEntrySize < 56 || programHeaderCount == 0) return null

    val segments = ArrayList<MessengerElfSegment>()
    for (index in 0 until programHeaderCount) {
        val base = programHeaderOffset + index.toLong() * programHeaderEntrySize
        if (base < 0 || base + 56 > bytes.size) break
        val offset = base.toInt()
        if (messengerReadU32(bytes, offset) != 1L) continue
        segments.add(
            MessengerElfSegment(
                offset = messengerReadU64(bytes, offset + 8),
                vaddr = messengerReadU64(bytes, offset + 16),
                fileSize = messengerReadU64(bytes, offset + 32),
            ),
        )
    }
    return MessengerElfSymbols(segments, symbols)
}

private fun messengerVaddrToFileOffset(segments: List<MessengerElfSegment>, vaddr: Long): Long? =
    segments.firstOrNull { segment ->
        vaddr >= segment.vaddr && vaddr < segment.vaddr + segment.fileSize
    }?.let { segment -> segment.offset + (vaddr - segment.vaddr) }

private fun messengerJniMethodSymbol(classDef: ClassDef, method: Method): String {
    val internalName = classDef.type.removePrefix("L").removeSuffix(";")
    val parameters = method.parameterTypes.joinToString("") { type -> messengerJniTypeMangle(type.toString()) }
    return "Java_${messengerJniMangle(internalName)}_${messengerJniMangle(method.name)}__$parameters"
}

private fun messengerJniTypeMangle(descriptor: String): String = when {
    descriptor.startsWith("L") && descriptor.endsWith(";") ->
        "L${messengerJniMangle(descriptor.substring(1, descriptor.length - 1))}_2"
    descriptor.startsWith("[") -> "_3${messengerJniTypeMangle(descriptor.substring(1))}"
    else -> descriptor
}

private fun messengerJniMangle(internalName: String): String = buildString {
    for (character in internalName) {
        when {
            character.isLetterOrDigit() -> append(character)
            character == '/' -> append('_')
            character == '_' -> append("_1")
            character == '$' -> append("_00024")
            character.code < 128 -> append("_${character.code.toString(16)}_")
            else -> append("_0${character.code.toString(16)}")
        }
    }
}

private fun messengerReadU16(bytes: ByteArray, offset: Int): Int {
    if (offset < 0 || offset + 2 > bytes.size) return 0
    return (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)
}

private fun messengerReadU32(bytes: ByteArray, offset: Int): Long {
    if (offset < 0 || offset + 4 > bytes.size) return 0
    var value = 0L
    for (index in 0 until 4) {
        value = value or ((bytes[offset + index].toLong() and 0xFF) shl (8 * index))
    }
    return value
}

private fun messengerReadU64(bytes: ByteArray, offset: Int): Long {
    if (offset < 0 || offset + 8 > bytes.size) return 0
    var value = 0L
    for (index in 0 until 8) {
        value = value or ((bytes[offset + index].toLong() and 0xFF) shl (8 * index))
    }
    return value
}

private fun messengerReadCString(bytes: ByteArray, offset: Int): String {
    var end = offset
    while (end < bytes.size && bytes[end].toInt() != 0) end++
    return String(bytes, offset, end - offset, Charsets.UTF_8)
}
