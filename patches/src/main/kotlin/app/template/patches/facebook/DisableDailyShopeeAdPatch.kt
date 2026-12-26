package app.template.patches.facebook

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.ApkFileType
import app.morphe.patcher.patch.AppTarget
import app.morphe.patcher.patch.Compatibility
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.bytecodePatch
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
 * FacebookAMD kiểm tra chữ ký gốc khi khởi động bằng cách đọc `META-INF/TELEGRAM.RSA` trong chính APK.
 * Mặc định Morphe bỏ các file chữ ký v1 khi ký lại APK nên bản mod gỡ hook và treo. Giữ lại chữ ký v1
 * gốc bằng `retainOriginalV1Signature()` để bản mod đọc được file đó; Android vẫn xác thực bằng chữ ký
 * v2 mới của Morphe.
 */
@Suppress("unused")
val disableDailyShopeeAdPatch = bytecodePatch(
    name = "Disable daily Shopee ad (Facebook AMD)",
    description = "Chặn Facebook AMD v1.6.8 mở link Shopee lần đầu mỗi ngày.",
    default = true,
) {
    compatibleWith(COMPATIBILITY_FACEBOOK_AMD)

    execute {
        retainOriginalV1Signature()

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
