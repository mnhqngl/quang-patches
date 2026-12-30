package app.template.patches.facebook

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.ApkFileType
import app.morphe.patcher.patch.AppTarget
import app.morphe.patcher.patch.BytecodePatchContext
import app.morphe.patcher.patch.Compatibility
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.patch.resourceFile
import app.morphe.patcher.patch.retainOriginalV1Signature
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod.Companion.toMutable
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.builder.MutableMethodImplementation
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.iface.Field
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.StringReference
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod

internal val COMPATIBILITY_FACEBOOK_AMD = Compatibility(
    name = "Facebook AMD",
    packageName = "com.facebook.katana",
    apkFileType = ApkFileType.APK,
    appIconColor = 0x0866FF,
    targets = listOf(
        // Không khóa version: patch tự nhận diện theo cấu trúc dex + native,
        // dùng được cho các bản FacebookAMD mới nếu logic kiểm tra không đổi quá nhiều.
        AppTarget(version = null),
    ),
)

private const val LIBNC_PATH = "lib/arm64-v8a/libnc.so"
private const val KNOWN_SHOPEE_LAUNCHER_CLASS = "LX/NCjILGG88RXdve7KvgJ8;"
private const val CONTEXT_DESCRIPTOR = "Landroid/content/Context;"

private const val ACC_STATIC = 0x8
private const val ACC_VOLATILE = 0x40
private const val ACC_NATIVE = 0x100

private data class VerifyArchiveTarget(val classDef: ClassDef, val method: Method)
private data class SignatureCheckTarget(val classDef: ClassDef, val method: Method)
private data class RunCandidate(val classDef: ClassDef, val fieldCount: Int, val functionSize: Long)

/**
 * FacebookAMD (dex của bản mod, thường nằm trong classes27.dex) kiểm tra chữ ký/APK ở tầng native.
 * Patch không vá offset cố định trong libnc.so mà nhận diện các thành phần theo cấu trúc dex:
 * - `verifyApkArchive(Context)Z`: thay native method bằng bytecode luôn trả `true`.
 * - Class kiểm tra chữ ký: class có field static `[C` bảng hex `0123456789ABCDEF`, có field boolean
 *   static cùng tên với native method `(Context)V`; field volatile là cờ kiểm tra chữ ký
 *   (`UuCRUjLnvPR7SP3GNGo` ở v1.6.8). Thay method bằng stub set cờ `false` rồi return-void.
 * - Class mở Shopee: tìm class trong dex có `<clinit>` chứa URL shopee.vn, rồi dò trong libnc.so
 *   native `run()` nào tham chiếu tới class cấu hình đó và thay `run()` bằng return-void.
 *
 * Vẫn giữ chữ ký v1 gốc vì bản mod còn đọc `META-INF/TELEGRAM.RSA`; Android xác thực bằng chữ ký v2 mới.
 */
@Suppress("unused")
val disableDailyShopeeAdPatch = bytecodePatch(
    name = "Disable daily Shopee ad (Facebook AMD)",
    description = "Chặn Facebook AMD mở link Shopee lần đầu mỗi ngày và bỏ qua kiểm tra chữ ký native.",
    default = true,
) {
    compatibleWith(COMPATIBILITY_FACEBOOK_AMD)

    execute {
        retainOriginalV1Signature()

        val verifyTarget = findVerifyApkArchiveTarget()
            ?: throw PatchException("Không tìm thấy verifyApkArchive trong dex. Patch không tương thích bản FacebookAMD này.")

        val signatureTarget = findSignatureCheckTarget()
            ?: throw PatchException("Không tìm thấy hàm kiểm tra chữ ký trong dex. Patch không tương thích bản FacebookAMD này.")

        val nativeLib = resourceFile(LIBNC_PATH)
        val nativeLibBytes = nativeLib.readBytes()
        val elf = parseElfRunSymbols(nativeLibBytes)
            ?: throw PatchException("Không đọc được ELF $LIBNC_PATH. Patch không tương thích bản FacebookAMD này.")

        // verifyApkArchive(Context)Z -> mov w0, #1; ret
        val verifySymbolName = jniMethodSymbol(verifyTarget.classDef, verifyTarget.method)
        val verifySymbol = elf.symbols[verifySymbolName]
            ?: throw PatchException("Không tìm thấy $verifySymbolName trong $LIBNC_PATH.")
        val verifyOffset = vaddrToFileOffset(elf.segments, verifySymbol.vaddr)?.toInt()
            ?: throw PatchException("Không quy đổi được địa chỉ $verifySymbolName trong $LIBNC_PATH.")
        val verifyStub = byteArrayOf(
            0x20, 0x00, 0x80.toByte(), 0x52,
            0xC0.toByte(), 0x03, 0x5F, 0xD6.toByte(),
        )
        if (verifyOffset < 0 || verifyOffset + verifyStub.size > nativeLibBytes.size) {
            throw PatchException("Địa chỉ $verifySymbolName nằm ngoài $LIBNC_PATH.")
        }
        verifyStub.copyInto(nativeLibBytes, verifyOffset)

        // Chữ ký hợp lệ: đổi nhánh b.ne trong hàm kiểm tra chữ ký thành b vô điều kiện
        // tới nhánh hợp lệ, giữ nguyên mọi side effect khác của hàm native.
        val signatureSymbolName = jniMethodSymbol(signatureTarget.classDef, signatureTarget.method)
        val signatureSymbol = elf.symbols[signatureSymbolName]
            ?: throw PatchException("Không tìm thấy $signatureSymbolName trong $LIBNC_PATH.")
        val signatureOffset = vaddrToFileOffset(elf.segments, signatureSymbol.vaddr)?.toInt()
            ?: throw PatchException("Không quy đổi được địa chỉ $signatureSymbolName trong $LIBNC_PATH.")
        val signatureEnd = minOf(signatureOffset + signatureSymbol.size, nativeLibBytes.size.toLong()).toInt()
        if (signatureOffset < 0 || signatureOffset + 4 > signatureEnd) {
            throw PatchException("Địa chỉ $signatureSymbolName nằm ngoài $LIBNC_PATH.")
        }
        val cbzTargets = mutableSetOf<Long>()
        val conditionalBranches = mutableListOf<Pair<Int, Long>>()
        var instructionAddress = signatureSymbol.vaddr
        var byteOffset = signatureOffset
        while (byteOffset + 4 <= signatureEnd) {
            val instruction = readU32(nativeLibBytes, byteOffset).toInt()
            if ((instruction and 0x7E000000) == 0x34000000) {
                // CBZ / CBNZ
                val immediate = ((instruction ushr 5) and 0x7FFFF).let {
                    if ((it and 0x40000) != 0) it or -0x80000 else it
                }
                cbzTargets.add(instructionAddress + immediate * 4L)
            } else if ((instruction and 0xFF000010.toInt()) == 0x54000000) {
                // B.cond
                val immediate = ((instruction ushr 5) and 0x7FFFF).let {
                    if ((it and 0x40000) != 0) it or -0x80000 else it
                }
                if ((instruction and 0x1F) == 1) {
                    // B.NE
                    conditionalBranches.add(byteOffset to (instructionAddress + immediate * 4L))
                }
            }
            instructionAddress += 4
            byteOffset += 4
        }
        val bypassBranch = conditionalBranches
            .filter { (offset, target) ->
                val source = signatureSymbol.vaddr + (offset - signatureOffset)
                target in cbzTargets && target > source
            }
            .maxByOrNull { it.second }
            ?: throw PatchException("Không tìm thấy nhánh kiểm tra chữ ký trong $signatureSymbolName.")
        val branchOffset = bypassBranch.first
        val branchAddress = signatureSymbol.vaddr + (branchOffset - signatureOffset)
        val deltaUnits = ((bypassBranch.second - branchAddress) ushr 2).toInt() and 0x03FFFFFF
        val unconditionalBranch = 0x14000000 or deltaUnits
        nativeLibBytes[branchOffset] = (unconditionalBranch and 0xFF).toByte()
        nativeLibBytes[branchOffset + 1] = ((unconditionalBranch ushr 8) and 0xFF).toByte()
        nativeLibBytes[branchOffset + 2] = ((unconditionalBranch ushr 16) and 0xFF).toByte()
        nativeLibBytes[branchOffset + 3] = ((unconditionalBranch ushr 24) and 0xFF).toByte()
        nativeLib.writeBytes(nativeLibBytes)

        val launcher = findShopeeLauncherClass(nativeLibBytes)
            ?: classDefByOrNull(KNOWN_SHOPEE_LAUNCHER_CLASS)?.takeIf { classDef ->
                classDef.methods.any { method ->
                    method.name == "run" &&
                        method.returnType == "V" &&
                        method.parameterTypes.isEmpty() &&
                        (method.accessFlags and ACC_NATIVE) != 0
                }
            }
            ?: throw PatchException("Không tìm thấy class mở Shopee. Patch không tương thích bản FacebookAMD này.")

        val runMethod = launcher.methods.single { method ->
            method.name == "run" && method.returnType == "V" && method.parameterTypes.isEmpty()
        }
        replaceNativeMethodWithStub(launcher, runMethod, registers = 1, smali = "return-void")
    }
}

private fun BytecodePatchContext.findVerifyApkArchiveTarget(): VerifyArchiveTarget? {
    var result: VerifyArchiveTarget? = null
    classDefForEach { classDef ->
        if (result == null) {
            val method = classDef.methods.firstOrNull { candidate ->
                candidate.name == "verifyApkArchive" &&
                    candidate.returnType == "Z" &&
                    candidate.parameterTypes.size == 1 &&
                    candidate.parameterTypes.first().toString() == CONTEXT_DESCRIPTOR &&
                    (candidate.accessFlags and ACC_NATIVE) != 0
            }
            if (method != null) result = VerifyArchiveTarget(classDef, method)
        }
    }
    return result
}

private fun BytecodePatchContext.findSignatureCheckTarget(): SignatureCheckTarget? {
    var result: SignatureCheckTarget? = null
    classDefForEach { classDef ->
        if (result == null) {
            val fields = classDef.fields.toList()
            val hasHexTableField = fields.any { field ->
                field.type == "[C" && (field.accessFlags and ACC_STATIC) != 0
            }
            if (hasHexTableField) {
                val booleanFields = fields.filter { field ->
                    field.type == "Z" && (field.accessFlags and ACC_STATIC) != 0
                }
                val pairs = booleanFields.mapNotNull { field ->
                    val method = classDef.methods.firstOrNull { candidate ->
                        candidate.name == field.name &&
                            candidate.returnType == "V" &&
                            candidate.parameterTypes.size == 1 &&
                            candidate.parameterTypes.first().toString() == CONTEXT_DESCRIPTOR &&
                            (candidate.accessFlags and ACC_NATIVE) != 0 &&
                            (candidate.accessFlags and ACC_STATIC) != 0
                    }
                    if (method != null) field to method else null
                }
                val chosen = pairs.firstOrNull { (field, _) -> (field.accessFlags and ACC_VOLATILE) != 0 }
                    ?: pairs.singleOrNull()
                if (chosen != null) {
                    result = SignatureCheckTarget(classDef, chosen.second)
                }
            }
        }
    }
    return result
}

private fun BytecodePatchContext.replaceNativeMethodWithStub(
    classDef: ClassDef,
    method: Method,
    registers: Int,
    smali: String,
) {
    val parameterTypes = method.parameterTypes.map { it.toString() }
    mutableClassDefBy(classDef).methods.apply {
        val target = single { candidate ->
            candidate.name == method.name &&
                candidate.returnType == method.returnType &&
                candidate.parameterTypes.map { it.toString() } == parameterTypes
        }
        remove(target)
        add(
            ImmutableMethod(
                target.definingClass,
                target.name,
                target.parameters,
                target.returnType,
                target.accessFlags and ACC_NATIVE.inv(),
                target.annotations,
                target.hiddenApiRestrictions,
                MutableMethodImplementation(registers),
            ).toMutable().apply { addInstructions(0, smali) },
        )
    }
}

private fun BytecodePatchContext.findShopeeLauncherClass(nativeLibBytes: ByteArray): ClassDef? {
    val shopeeConfigTypes = mutableSetOf<String>()
    classDefForEach { classDef ->
        for (method in classDef.methods) {
            if (method.name != "<clinit>") continue
            val implementation = method.implementation ?: continue
            var hasShopeeUrl = false
            for (instruction in implementation.instructions) {
                if (hasShopeeUrl) break
                if (instruction !is ReferenceInstruction) continue
                if (instruction.opcode != Opcode.CONST_STRING && instruction.opcode != Opcode.CONST_STRING_JUMBO) continue
                val reference = instruction.reference
                if (reference is StringReference) {
                    val value = reference.string.lowercase()
                    if (value.startsWith("http") && value.contains("shopee.vn")) {
                        hasShopeeUrl = true
                    }
                }
            }
            if (hasShopeeUrl) shopeeConfigTypes.add(classDef.type)
        }
    }
    if (shopeeConfigTypes.isEmpty()) return null

    val elf = parseElfRunSymbols(nativeLibBytes) ?: return null
    val configStringAddresses = mutableSetOf<Long>()
    for (configType in shopeeConfigTypes) {
        val internalName = configType.removePrefix("L").removeSuffix(";")
        for (offset in findStandaloneStringOffsets(nativeLibBytes, internalName)) {
            val vaddr = fileOffsetToVaddr(elf.segments, offset.toLong()) ?: continue
            configStringAddresses.add(vaddr)
        }
    }
    if (configStringAddresses.isEmpty()) return null

    val candidates = mutableListOf<RunCandidate>()
    classDefForEach { classDef ->
        val hasNativeRun = classDef.methods.any { method ->
            method.name == "run" &&
                method.returnType == "V" &&
                method.parameterTypes.isEmpty() &&
                (method.accessFlags and ACC_NATIVE) != 0
        }
        if (hasNativeRun) {
            val internalName = classDef.type.removePrefix("L").removeSuffix(";")
            val symbolName = "Java_${jniMangle(internalName)}_run__"
            val symbol = elf.symbols[symbolName]
            if (symbol != null && configStringAddresses.any { target ->
                    functionReferencesAddress(elf, symbol.vaddr, symbol.size, target)
                }
            ) {
                candidates.add(RunCandidate(classDef, classDef.fields.count(), symbol.size))
            }
        }
    }
    if (candidates.isEmpty()) return null

    val minFieldCount = candidates.minOf { it.fieldCount }
    return candidates
        .filter { it.fieldCount == minFieldCount }
        .maxByOrNull { it.functionSize }
        ?.classDef
}

private data class ElfSegment(val offset: Long, val vaddr: Long, val fileSize: Long)
private data class ElfSymbol(val vaddr: Long, val size: Long)
private data class ElfRunSymbols(
    val bytes: ByteArray,
    val segments: List<ElfSegment>,
    val symbols: Map<String, ElfSymbol>,
)

private fun parseElfRunSymbols(bytes: ByteArray): ElfRunSymbols? {
    if (bytes.size < 0x40) return null
    if (bytes[0] != 0x7F.toByte() ||
        bytes[1] != 'E'.code.toByte() ||
        bytes[2] != 'L'.code.toByte() ||
        bytes[3] != 'F'.code.toByte() ||
        bytes[4].toInt() != 2
    ) {
        return null
    }

    val sectionHeaderOffset = readU64(bytes, 0x28)
    val sectionHeaderEntrySize = readU16(bytes, 0x3A)
    val sectionHeaderCount = readU16(bytes, 0x3C)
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
                type = readU32(bytes, offset + 4),
                offset = readU64(bytes, offset + 24),
                size = readU64(bytes, offset + 32),
                link = readU32(bytes, offset + 40).toInt(),
                entrySize = readU64(bytes, offset + 56),
            ),
        )
    }

    val dynsym = sections.firstOrNull { it.type == 11L } ?: return null
    if (dynsym.link !in sections.indices) return null
    val dynstr = sections[dynsym.link]
    val symbolEntrySize = if (dynsym.entrySize >= 24) dynsym.entrySize else 24L
    if (dynsym.offset < 0 || dynsym.size < 0) return null

    val symbolCount = (dynsym.size / symbolEntrySize).toInt()
    val symbols = HashMap<String, ElfSymbol>()
    for (index in 0 until symbolCount) {
        val entryOffset = dynsym.offset + index.toLong() * symbolEntrySize
        if (entryOffset < 0 || entryOffset + 24 > bytes.size) break
        val offset = entryOffset.toInt()
        val nameIndex = readU32(bytes, offset).toInt()
        val value = readU64(bytes, offset + 8)
        val size = readU64(bytes, offset + 16)
        if (nameIndex <= 0 || value == 0L || size == 0L) continue
        val nameOffset = dynstr.offset + nameIndex.toLong()
        if (nameOffset < 0 || nameOffset >= bytes.size) continue
        val name = readCString(bytes, nameOffset.toInt())
        if (name.startsWith("Java_")) {
            symbols[name] = ElfSymbol(value, size)
        }
    }

    val programHeaderOffset = readU64(bytes, 0x20)
    val programHeaderEntrySize = readU16(bytes, 0x36)
    val programHeaderCount = readU16(bytes, 0x38)
    if (programHeaderOffset < 0 || programHeaderEntrySize < 56 || programHeaderCount == 0) return null

    val segments = ArrayList<ElfSegment>()
    for (index in 0 until programHeaderCount) {
        val base = programHeaderOffset + index.toLong() * programHeaderEntrySize
        if (base < 0 || base + 56 > bytes.size) break
        val offset = base.toInt()
        if (readU32(bytes, offset) != 1L) continue
        segments.add(
            ElfSegment(
                offset = readU64(bytes, offset + 8),
                vaddr = readU64(bytes, offset + 16),
                fileSize = readU64(bytes, offset + 32),
            ),
        )
    }
    return ElfRunSymbols(bytes, segments, symbols)
}

private fun fileOffsetToVaddr(segments: List<ElfSegment>, offset: Long): Long? =
    segments.firstOrNull { segment ->
        offset >= segment.offset && offset < segment.offset + segment.fileSize
    }?.let { segment -> segment.vaddr + (offset - segment.offset) }

private fun vaddrToFileOffset(segments: List<ElfSegment>, vaddr: Long): Long? =
    segments.firstOrNull { segment ->
        vaddr >= segment.vaddr && vaddr < segment.vaddr + segment.fileSize
    }?.let { segment -> segment.offset + (vaddr - segment.vaddr) }

private fun functionReferencesAddress(
    elf: ElfRunSymbols,
    functionVaddr: Long,
    functionSize: Long,
    targetVaddr: Long,
): Boolean {
    val bytes = elf.bytes
    val functionOffset = vaddrToFileOffset(elf.segments, functionVaddr) ?: return false
    if (functionOffset < 0 || functionOffset >= bytes.size) return false
    val endOffset = minOf(functionOffset + functionSize, bytes.size.toLong())
    val pageRegisters = HashMap<Int, Long>()
    var offset = functionOffset
    while (offset + 4 <= endOffset) {
        val instruction = readU32(bytes, offset.toInt()).toInt()
        val currentVaddr = functionVaddr + (offset - functionOffset)
        if ((instruction and 0x9F000000.toInt()) == 0x90000000.toInt()) {
            // ADRP Xd, imm
            val destination = instruction and 0x1F
            val immediateLow = (instruction ushr 29) and 0x3
            val immediateHigh = (instruction ushr 5) and 0x7FFFF
            var immediate = ((immediateHigh shl 2) or immediateLow).toLong()
            if ((immediate and 0x100000L) != 0L) immediate = immediate or -0x200000L
            pageRegisters[destination] = (currentVaddr and -0x1000L) + (immediate shl 12)
        } else if ((instruction and 0xFF800000.toInt()) == 0x91000000.toInt()) {
            // ADD Xd, Xn, #imm12
            val destination = instruction and 0x1F
            val source = (instruction ushr 5) and 0x1F
            val immediate = (instruction ushr 10) and 0xFFF
            val shift = (instruction ushr 22) and 0x1
            val page = pageRegisters[source]
            if (shift == 0 && page != null && page + immediate.toLong() == targetVaddr) {
                return true
            }
            pageRegisters.remove(destination)
        } else {
            pageRegisters.clear()
        }
        offset += 4
    }
    return false
}

private fun findStandaloneStringOffsets(bytes: ByteArray, value: String): List<Int> {
    val needle = value.toByteArray(Charsets.UTF_8)
    if (needle.isEmpty()) return emptyList()
    val offsets = ArrayList<Int>()
    var index = 0
    while (index <= bytes.size - needle.size) {
        if (bytes[index] == needle[0]) {
            var matched = 1
            while (matched < needle.size && bytes[index + matched] == needle[matched]) matched++
            if (matched == needle.size) {
                val beforeOk = index == 0 || bytes[index - 1].toInt() == 0
                val afterOk = index + needle.size == bytes.size || bytes[index + needle.size].toInt() == 0
                if (beforeOk && afterOk) offsets.add(index)
                index += needle.size
                continue
            }
        }
        index++
    }
    return offsets
}

private fun jniMethodSymbol(classDef: ClassDef, method: Method): String {
    val internalName = classDef.type.removePrefix("L").removeSuffix(";")
    val parameters = method.parameterTypes.joinToString("") { type -> jniTypeMangle(type.toString()) }
    return "Java_${jniMangle(internalName)}_${jniMangle(method.name)}__$parameters"
}

private fun jniTypeMangle(descriptor: String): String = when {
    descriptor.startsWith("L") && descriptor.endsWith(";") ->
        "L${jniMangle(descriptor.substring(1, descriptor.length - 1))}_2"
    descriptor.startsWith("[") -> "_3${jniTypeMangle(descriptor.substring(1))}"
    else -> descriptor
}

private fun jniMangle(internalName: String): String = buildString {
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

private fun readU16(bytes: ByteArray, offset: Int): Int {
    if (offset < 0 || offset + 2 > bytes.size) return 0
    return (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)
}

private fun readU32(bytes: ByteArray, offset: Int): Long {
    if (offset < 0 || offset + 4 > bytes.size) return 0
    var value = 0L
    for (index in 0 until 4) {
        value = value or ((bytes[offset + index].toLong() and 0xFF) shl (8 * index))
    }
    return value
}

private fun readU64(bytes: ByteArray, offset: Int): Long {
    if (offset < 0 || offset + 8 > bytes.size) return 0
    var value = 0L
    for (index in 0 until 8) {
        value = value or ((bytes[offset + index].toLong() and 0xFF) shl (8 * index))
    }
    return value
}

private fun readCString(bytes: ByteArray, offset: Int): String {
    var end = offset
    while (end < bytes.size && bytes[end].toInt() != 0) end++
    return String(bytes, offset, end - offset, Charsets.UTF_8)
}
