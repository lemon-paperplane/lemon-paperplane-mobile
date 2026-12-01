package cn.lemonit.paperplane.kit.update

import cn.lemonit.paperplane.kit.PaperplaneJson
import kotlinx.serialization.Serializable
import java.io.File
import java.net.URI
import java.security.MessageDigest
import java.util.Base64

// 自动升级（主仓库 docs/update.md 第 2、3、7 节）：手机版仓库「最新构建」里有 update.json 与 update.json.sig，
// 清单用编在 App 里的 Ed25519 公钥验签，APK 要对上清单里的大小与 SHA-256。下载顺序：GitHub 直连重试 3 次 → 公共加速镜像。
// 这里只放与安卓无关的部分（可在 JVM 单元测试里跑），下载与安装在 core/AppUpdater。

/** update.json */
@Serializable
data class UpdateManifest(
    val product: String = "",
    val version: String = "",
    /** 安卓：APK 的 versionCode（比本机大就提示升级） */
    val versionCode: Long = 0,
    val commit: String = "",
    val publishedAt: String = "",
    /** 提交说明第一行 */
    val notes: String = "",
    val assets: Map<String, UpdateAsset> = emptyMap(),
) {
    /** 安卓版的安装包 */
    val apk: UpdateAsset? get() = assets["android"]
}

@Serializable
data class UpdateAsset(val name: String = "", val size: Long = 0, val sha256: String = "")

/** 服务器（内核）自己的升级状态：update.status 的结果、update.changed 事件的数据（docs/update.md 第 5 节） */
@Serializable
data class ServerUpdateStatus(
    val current: String = "",
    val kind: String = "",
    val supported: Boolean = false,
    val reason: String = "",
    /** idle | checking | uptodate | available | downloading | ready | applying | error */
    val state: String = "",
    val latest: ServerRelease? = null,
    val percent: Double = 0.0,
    val error: String = "",
    val source: String = "",
    val auto: Boolean = false,
) {
    /** 可以让服务器一键升级：能自动升级，且有比它新的版本（下载中 / 已下载好 / 还没开始下载） */
    val offersUpgrade: Boolean
        get() = supported && latest != null && state in setOf("available", "downloading", "ready")
}

@Serializable
data class ServerRelease(val version: String = "", val commit: String = "", val publishedAt: String = "", val notes: String = "", val size: Long = 0)

object AppUpdate {
    /** 验证清单签名的公钥（Ed25519 原始 32 字节；私钥在仓库 Secrets UPDATE_SIGNING_KEY，和桌面版同一把） */
    const val PUBLIC_KEY = "eebK+vXVsPyTHYMy1U1S17wT4wz0J88TIddzMa2JV2A="

    /** 官网同步的「最新构建」（官网启动器从 GitHub 同步、验签，安装包到齐后才指向新构建），优先从这里取 */
    const val PORTAL_BASE = "https://product.lemonit.cn/lemon-paperplane/releases/latest-build/android/"
    const val PORTAL_LABEL = "product.lemonit.cn"

    /** 手机版仓库「最新构建」（官网取不到时用） */
    const val RELEASE_BASE = "https://github.com/lemon-paperplane/lemon-paperplane-mobile/releases/download/latest-build/"

    /** GitHub 直连不通时依次尝试的公共加速镜像（前缀 + 完整 GitHub 地址），和桌面版一致 */
    val MIRRORS = listOf("https://gh-proxy.com/", "https://ghfast.top/", "https://ghproxy.net/")

    const val GITHUB_ATTEMPTS = 3

    /** 一个下载来源：地址 + 显示用的名字（github 或镜像主机名） */
    data class Candidate(val url: String, val label: String)

    /**
     * 下载顺序：官网 → GitHub 直连 3 次 → 镜像各一次。prefer 是清单实际下载成功的来源：清单是从某个镜像下到的
     * （官网和 GitHub 都不通），安装包就先从那个镜像下，再试官网，最后再试一次 GitHub。
     */
    fun candidates(
        name: String,
        prefer: String? = null,
        base: String = RELEASE_BASE,
        mirrors: List<String> = MIRRORS,
        portal: String? = PORTAL_BASE,
    ): List<Candidate> {
        val direct = base + name
        val site = if (portal.isNullOrEmpty()) emptyList() else listOf(Candidate(portal + name, PORTAL_LABEL))
        val gh = List(GITHUB_ATTEMPTS) { Candidate(direct, "github") }
        val ms = mirrors.map { it.trim() }.filter { it.isNotEmpty() }.map { p ->
            val prefix = if (p.endsWith("/")) p else "$p/"
            Candidate(prefix + direct, runCatching { URI(prefix).host }.getOrNull() ?: prefix)
        }
        if (prefer == null || prefer == "github" || prefer == PORTAL_LABEL) return site + gh + ms
        val (first, rest) = ms.partition { it.label == prefer }
        return first + site + rest + gh.first()
    }

    /** 验签并解析清单；签名不对、格式不对返回 null */
    fun parseVerified(body: ByteArray, signatureBase64: String, publicKey: String = PUBLIC_KEY): UpdateManifest? {
        val sig = runCatching { Base64.getDecoder().decode(signatureBase64.trim()) }.getOrNull() ?: return null
        val pub = runCatching { Base64.getDecoder().decode(publicKey) }.getOrNull() ?: return null
        if (!Ed25519.verify(pub, body, sig)) return null
        val m = runCatching { PaperplaneJson.decodeFromString(UpdateManifest.serializer(), body.decodeToString()) }.getOrNull() ?: return null
        return m.takeIf { it.version.isNotEmpty() }
    }

    /** 清单里的版本比本机新：优先比 versionCode，没有时按版本号逐段比较 */
    fun isNewer(m: UpdateManifest, currentCode: Long, currentVersion: String): Boolean =
        if (m.versionCode > 0) m.versionCode > currentCode else versionNewer(m.version, currentVersion)

    /** a 比 b 新（数字逐段比较；不是纯数字的版本号不比较，返回 false） */
    fun versionNewer(a: String, b: String): Boolean {
        val x = parse(a) ?: return false
        val y = parse(b) ?: return false
        for (i in 0 until maxOf(x.size, y.size)) {
            val p = x.getOrElse(i) { 0 }
            val q = y.getOrElse(i) { 0 }
            if (p != q) return p > q
        }
        return false
    }

    private fun parse(v: String): List<Int>? {
        val s = v.trim().removePrefix("v")
        if (s.isEmpty()) return null
        return s.split('.').map { it.toIntOrNull()?.takeIf { n -> n >= 0 } ?: return null }
    }

    /** 文件的大小与 SHA-256 都对得上 */
    fun fileMatches(f: File, a: UpdateAsset): Boolean {
        if (!f.isFile || (a.size > 0 && f.length() != a.size)) return false
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }.equals(a.sha256, ignoreCase = true)
    }

    /** 文件名里不能有路径 */
    fun safeName(name: String): String = name.replace(Regex("[/\\\\:\\u0000-\\u001f]"), "_").ifEmpty { "update.apk" }
}
