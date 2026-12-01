package cn.lemonit.paperplane.core

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.FileProvider
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import cn.lemonit.paperplane.BuildConfig
import cn.lemonit.paperplane.kit.update.AppUpdate
import cn.lemonit.paperplane.kit.update.UpdateAsset
import cn.lemonit.paperplane.kit.update.UpdateManifest
import cn.lemonit.paperplane.ui.components.Dialogs
import cn.lemonit.paperplane.ui.components.ToastKind
import cn.lemonit.paperplane.ui.components.Toasts
import cn.lemonit.paperplane.ui.i18n.tr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * 手机版自己的升级（主仓库 docs/update.md 第 7 节）：启动后与每 6 小时查手机版仓库「最新构建」的 update.json（验签），
 * versionCode 比自己大就提示；「下载并安装」下载 APK 到缓存目录、核对大小与 SHA-256，交给系统安装界面（安装那一下必须用户确认）。
 * 调试版（调试签名）和正式版签名不同，系统不允许覆盖安装，只提示有新版本、不给安装。
 */
object AppUpdater {
    enum class State { IDLE, CHECKING, UPTODATE, AVAILABLE, DOWNLOADING, READY, ERROR }

    private const val FIRST_CHECK_DELAY_MS = 10_000L
    private const val CHECK_INTERVAL_MS = 6 * 60 * 60 * 1000L
    private const val STALL_TIMEOUT_S = 60L

    var state by mutableStateOf(State.IDLE)
        private set
    var latest by mutableStateOf<UpdateManifest?>(null)
        private set
    /** 下载进度 0～1 */
    var progress by mutableStateOf(0f)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    /** 上次检查完成的时间（毫秒） */
    var checkedAt by mutableStateOf<Long?>(null)
        private set

    val currentVersion: String get() = BuildConfig.VERSION_NAME
    val currentCode: Long get() = BuildConfig.VERSION_CODE.toLong()
    /** 能不能自动安装：调试版签名不同，装不上 */
    val supported: Boolean get() = !BuildConfig.DEBUG

    /** 有比本机新的版本（可以下载 / 正在下载 / 已下载好） */
    val hasUpdate: Boolean get() = state == State.AVAILABLE || state == State.DOWNLOADING || state == State.READY

    private lateinit var context: Context
    private var manifestSource: String? = null
    private var apk: File? = null
    private var announced: String? = null
    private var pendingInstall = false
    private var checkJob: Job? = null
    private var downloadJob: Job? = null
    private val scope get() = AppModel.scope

    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(STALL_TIMEOUT_S, TimeUnit.SECONDS)
            .callTimeout(0, TimeUnit.SECONDS)
            .build()
    }

    private val dir: File get() = File(context.cacheDir, "updates").also { it.mkdirs() }

    fun start(ctx: Context) {
        if (::context.isInitialized) return
        context = ctx.applicationContext
        scope.launch {
            delay(FIRST_CHECK_DELAY_MS)
            while (true) {
                check()
                delay(CHECK_INTERVAL_MS)
            }
        }
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                // 从「安装未知应用」设置回来：已经允许了就接着装
                if (pendingInstall && context.packageManager.canRequestPackageInstalls()) install()
                val last = checkedAt
                if (last != null && System.currentTimeMillis() - last > CHECK_INTERVAL_MS) check()
            }
        })
    }

    /** 检查一次（manual：用户点的，结果给提示） */
    fun check(manual: Boolean = false) {
        if (checkJob?.isActive == true || state == State.DOWNLOADING) return
        checkJob = scope.launch {
            val before = state
            state = State.CHECKING
            error = null
            try {
                val (m, src) = withContext(Dispatchers.IO) { fetchManifest() }
                checkedAt = System.currentTimeMillis()
                manifestSource = src
                if (!AppUpdate.isNewer(m, currentCode, currentVersion)) {
                    latest = m
                    state = State.UPTODATE
                    if (manual) Toasts.success(tr("update.state.uptodate"), tr("mobile.update.version", currentVersion))
                    return@launch
                }
                val sameVersion = latest?.versionCode == m.versionCode && latest?.version == m.version
                latest = m
                val asset = m.apk
                val cachedFile = asset?.let { File(dir, AppUpdate.safeName(it.name)) }
                val cached = if (asset != null && cachedFile != null && withContext(Dispatchers.IO) { AppUpdate.fileMatches(cachedFile, asset) }) cachedFile else null
                if (cached != null) {
                    apk = cached
                    state = State.READY
                } else {
                    state = if (sameVersion && before == State.READY) State.READY else State.AVAILABLE
                }
                announce(m)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                checkedAt = System.currentTimeMillis()
                state = State.ERROR
                error = e.message ?: e.javaClass.simpleName
                if (manual) Toasts.error(tr("mobile.update.failed", error.orEmpty()))
            }
        }
    }

    /** 发现新版本时提示一次（每个版本一次） */
    private fun announce(m: UpdateManifest) {
        if (announced == m.version) return
        announced = m.version
        if (!supported) return
        Toasts.show(
            tr("mobile.update.available", m.version), ToastKind.Info, m.notes.takeIf { it.isNotBlank() },
            actionText = tr(if (state == State.READY) "mobile.update.installNow" else "mobile.update.install"),
        ) { downloadAndInstall() }
    }

    /** 「下载并安装」：已下载好就直接装 */
    fun downloadAndInstall() {
        val m = latest ?: return
        if (!supported) return
        if (state == State.READY && apk?.isFile == true) {
            install()
            return
        }
        if (downloadJob?.isActive == true) return
        val asset = m.apk
        if (asset == null || asset.sha256.isEmpty()) {
            state = State.ERROR
            error = tr("mobile.update.noApk", m.version)
            Toasts.error(tr("mobile.update.failed", error.orEmpty()))
            return
        }
        downloadJob = scope.launch {
            state = State.DOWNLOADING
            progress = 0f
            error = null
            try {
                val f = withContext(Dispatchers.IO) { download(asset) }
                apk = f
                state = State.READY
                install()
            } catch (e: CancellationException) {
                state = State.AVAILABLE
                throw e
            } catch (e: Exception) {
                state = State.ERROR
                error = e.message ?: e.javaClass.simpleName
                Toasts.error(tr("mobile.update.failed", error.orEmpty()))
            }
        }
    }

    /** 交给系统安装界面；还没允许「安装未知应用」时先引导去设置 */
    fun install() {
        val f = apk ?: return
        val pm = context.packageManager
        if (!pm.canRequestPackageInstalls()) {
            pendingInstall = true
            Dialogs.confirm(
                title = tr("mobile.update.permission.title"),
                message = tr("mobile.update.permission.message"),
                confirmText = tr("mobile.update.permission.open"),
            ) {
                val i = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + context.packageName))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                runCatching { context.startActivity(i) }.onFailure { Toasts.error(it) }
            }
            return
        }
        pendingInstall = false
        val uri = FileProvider.getUriForFile(context, context.packageName + ".updates", f)
        val i = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(i) }.onFailure { Toasts.error(it, tr("mobile.update.failed", "")) }
    }

    // ---------------------------------------------------------------- 网络（IO 线程）

    private fun fetchManifest(): Pair<UpdateManifest, String> {
        var last: Exception? = null
        var prev = ""
        for ((i, c) in AppUpdate.candidates("update.json").withIndex()) {
            if (c.label == "github" && prev == "github") Thread.sleep(i * 2000L)
            prev = c.label
            try {
                val body = getBytes(c.url, 1 shl 20)
                val sig = getBytes(c.url.removeSuffix("update.json") + "update.json.sig", 4096).decodeToString()
                val m = AppUpdate.parseVerified(body, sig) ?: throw IOException(tr("mobile.update.badSignature", c.label))
                return m to c.label
            } catch (e: Exception) {
                last = e
            }
        }
        throw last ?: IOException("update.json")
    }

    private fun getBytes(url: String, limit: Int): ByteArray {
        val req = Request.Builder().url(url).header("Cache-Control", "no-cache").header("User-Agent", "LemonPaperplane-Android/$currentVersion").build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("${req.url.host}: HTTP ${resp.code}")
            val body = resp.body ?: throw IOException("${req.url.host}: empty")
            val bytes = body.byteStream().use { it.readNBytesCompat(limit + 1) }
            if (bytes.size > limit) throw IOException("${req.url.host}: too large")
            return bytes
        }
    }

    /** 下载 APK：.part 续传，核对大小与 SHA-256；按清单的来源优先 */
    private suspend fun download(a: UpdateAsset): File {
        val name = AppUpdate.safeName(a.name)
        val final = File(dir, name)
        if (AppUpdate.fileMatches(final, a)) return final
        // 只留这一个版本的文件
        dir.listFiles()?.forEach { if (it.name != name && it.name != "$name.part") it.delete() }
        val part = File(dir, "$name.part")
        var last: Exception? = null
        var prev = ""
        for ((i, c) in AppUpdate.candidates(name, manifestSource).withIndex()) {
            if (c.label == "github" && prev == "github") delay(i * 3000L)
            prev = c.label
            try {
                fetchTo(c.url, part, a.size)
                if (!AppUpdate.fileMatches(part, a)) {
                    part.delete()
                    throw IOException(tr("mobile.update.checksum"))
                }
                if (!part.renameTo(final)) throw IOException("rename")
                return final
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                last = e
            }
        }
        throw last ?: IOException(name)
    }

    private suspend fun fetchTo(url: String, part: File, total: Long) {
        var have = if (part.isFile) part.length() else 0L
        if (total in 1..have) {
            part.delete()
            have = 0
        }
        val b = Request.Builder().url(url).header("User-Agent", "LemonPaperplane-Android/$currentVersion")
        if (have > 0) b.header("Range", "bytes=$have-")
        val call = http.newCall(b.build())
        val ctx = kotlin.coroutines.coroutineContext
        call.execute().use { resp ->
            val append = when (resp.code) {
                206 -> true
                200 -> false.also { have = 0 }
                else -> throw IOException("${resp.request.url.host}: HTTP ${resp.code}")
            }
            val body = resp.body ?: throw IOException("empty")
            FileOutputStream(part, append).use { out ->
                body.byteStream().use { input ->
                    val buf = ByteArray(64 * 1024)
                    var done = have
                    var lastPost = 0L
                    while (true) {
                        ctx.ensureActive()
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        val now = System.currentTimeMillis()
                        if (total > 0 && now - lastPost > 250) {
                            lastPost = now
                            val p = (done.toFloat() / total).coerceIn(0f, 1f)
                            withContext(Dispatchers.Main) { progress = p }
                        }
                    }
                }
            }
        }
        withContext(Dispatchers.Main) { progress = 1f }
    }

    private fun java.io.InputStream.readNBytesCompat(n: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var left = n
        while (left > 0) {
            val r = read(buf, 0, minOf(buf.size, left))
            if (r < 0) break
            out.write(buf, 0, r)
            left -= r
        }
        return out.toByteArray()
    }
}
