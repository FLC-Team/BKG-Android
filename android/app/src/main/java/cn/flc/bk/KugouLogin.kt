package cn.flc.bk

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import uniffi.bk_core.QrCode

private const val LOGIN_PAGE = "https://h5.kugou.com/apps/loginQRCode/html/index.html?qrcode="
private val keyPattern = Regex("[A-Za-z0-9_-]{1,512}")

internal enum class KugouLaunch(val hint: String) {
    SENT("请在酷狗音乐中确认，然后返回这里。若只打开了首页，可用另一台设备扫码。"),
    UNAVAILABLE("未找到支持授权的酷狗音乐标准版，请安装或更新，或用另一台设备扫码。"),
    BLOCKED("系统阻止了跳转，请允许打开酷狗音乐，或用另一台设备扫码。"),
    INVALID("登录链接无效，请关闭后重新登录。")
}

/** Only the exact page built by the Rust client may be passed to the official app.
 * The public QR landing page supplies this JSON route. Never forward its store redirect.
 */
internal fun kugouLoginLink(code: QrCode): String? {
    val key = code.key
    if (!keyPattern.matches(key) || key == "0" || key.equals("null", true) ||
        key.equals("undefined", true) || code.url != LOGIN_PAGE + key) return null
    // All variable characters are restricted to the key alphabet above.
    return """kugou://start.weixin?{"cmd":"303","jsonStr":{"url":"${code.url}","title":"扫码结果"},"type":9,"action":0}"""
}

/** A successful dispatch says nothing about authorization. Do not log the Intent or
 * exception messages, which can contain the short-lived challenge.
 */
internal fun Context.openKugouLogin(code: QrCode): KugouLaunch {
    val link = kugouLoginLink(code) ?: return KugouLaunch.INVALID
    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(link))
        .setPackage("com.kugou.android")
        .addCategory(Intent.CATEGORY_BROWSABLE)
    return try {
        startActivity(intent)
        KugouLaunch.SENT
    } catch (_: ActivityNotFoundException) {
        KugouLaunch.UNAVAILABLE
    } catch (_: SecurityException) {
        KugouLaunch.BLOCKED
    }
}
