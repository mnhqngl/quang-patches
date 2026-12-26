package app.template.patches.facebook

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.ApkFileType
import app.morphe.patcher.patch.AppTarget
import app.morphe.patcher.patch.Compatibility
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.patch.resourceFile
import app.morphe.patcher.patch.retainOriginalV1Signature
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod.Companion.toMutable
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.builder.MutableMethodImplementation
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod

internal val COMPATIBILITY_FACEBOOK_AMD = Compatibility(
    name = "Facebook AMD",
    packageName = "com.facebook.katana",
    apkFileType = ApkFileType.APK,
    appIconColor = 0x0866FF,
    targets = listOf(
        // FacebookAMD v1.6.8, dựa trên Facebook 590.1.0.55.111.
        AppTarget(version = "590.1.0.55.111"),
    ),
)

/**
 * FacebookAMD v1.6.8 — classes27.dex (code của bản mod, không phải của Facebook).
 *
 * Runnable được hẹn giờ sau khi mở app. Tối đa 1 lần/ngày (khóa "openShope"), nó mở link
 * affiliate Shopee bằng app Shopee hoặc trình duyệt.
 *
 * Tên class bị obfuscate và thân hàm nằm trong libnc.so nên không có gì để fingerprint:
 * bản AMD khác sẽ cần tìm lại tên class.
 */
private const val SHOPEE_LAUNCHER_CLASS = "LX/NCjILGG88RXdve7KvgJ8;"

/**
 * FacebookAMD v1.6.8 kiểm tra chữ ký trong native `libnc.so`:
 * - `D92k.verifyApkArchive(Context)Z` (vaddr/file offset `0x2b50ec`) trả `false` khi APK bị ký lại
 *   → chặn khởi tạo. Vá thành `mov w0, #1; ret` để luôn coi archive là hợp lệ.
 * - `tgxOlbKG9awbTtkZO8AP.UuCRUjLnvPR7SP3GNGo(Context)V` (0xc0adbc) so hex chữ ký hiện tại với chữ ký
 *   cấu hình, khớp thì nhảy `c0aefc`; không khớp thì đặt cờ `UuCRUjLnvPR7SP3GNGo = true` và chạy nhánh
 *   báo sửa APK. Đổi `b.ne c0aefc` thành `b c0aefc` để luôn đi nhánh chữ ký hợp lệ.
 * - Vẫn giữ chữ ký v1 gốc vì bản mod còn đọc `META-INF/TELEGRAM.RSA`; Android xác thực bằng chữ ký v2 mới.
 */
private const val LIBNC_PATH = "lib/arm64-v8a/libnc.so"
private const val VERIFY_APK_ARCHIVE_OFFSET = 0x2b50ec
private const val CHECK_SIGNATURE_BRANCH_OFFSET = 0xc0adbc

@Suppress("unused")
val disableDailyShopeeAdPatch = bytecodePatch(
    name = "Disable daily Shopee ad (Facebook AMD)",
    description = "Chặn Facebook AMD v1.6.8 mở link Shopee lần đầu mỗi ngày.",
    default = true,
) {
    compatibleWith(COMPATIBILITY_FACEBOOK_AMD)

    execute {
        retainOriginalV1Signature()

        val nativeLib = resourceFile(LIBNC_PATH)
        val nativeBytes = nativeLib.readBytes()
        fun patchBytes(offset: Int, expected: ByteArray, replacement: ByteArray, label: String) {
            val actual = nativeBytes.copyOfRange(offset, offset + expected.size)
            if (!actual.contentEquals(expected)) {
                throw PatchException(
                    "Không tìm thấy đoạn mã $label trong $LIBNC_PATH. " +
                        "Patch chỉ hỗ trợ FacebookAMD v1.6.8.",
                )
            }
            replacement.copyInto(nativeBytes, offset)
        }

        patchBytes(
            VERIFY_APK_ARCHIVE_OFFSET,
            byteArrayOf(
                0xFF.toByte(), 0x03, 0x06, 0xD1.toByte(),
                0xFD.toByte(), 0x7B, 0x12, 0xA9.toByte(),
            ),
            byteArrayOf(
                0x20, 0x00, 0x80.toByte(), 0x52,
                0xC0.toByte(), 0x03, 0x5F, 0xD6.toByte(),
            ),
            "verifyApkArchive",
        )
        patchBytes(
            CHECK_SIGNATURE_BRANCH_OFFSET,
            byteArrayOf(0x01, 0x0A, 0x00, 0x54),
            byteArrayOf(0x50, 0x00, 0x00, 0x14),
            "UuCRUjLnvPR7SP3GNGo",
        )
        nativeLib.writeBytes(nativeBytes)

        val launcher = classDefByOrNull(SHOPEE_LAUNCHER_CLASS)
            ?: throw PatchException("Không tìm thấy class mở Shopee. Patch chỉ hỗ trợ FacebookAMD v1.6.8.")

        mutableClassDefBy(launcher).methods.apply {
            val run = single { it.name == "run" && it.parameterTypes.isEmpty() && it.returnType == "V" }

            // run() là hàm native, không có bytecode để sửa → thay bằng hàm rỗng cùng chữ ký.
            remove(run)
            add(
                ImmutableMethod(
                    run.definingClass,
                    run.name,
                    run.parameters,
                    run.returnType,
                    run.accessFlags and AccessFlags.NATIVE.value.inv(),
                    run.annotations,
                    run.hiddenApiRestrictions,
                    MutableMethodImplementation(1),
                ).toMutable().apply { addInstructions(0, "return-void") },
            )
        }
    }
}
