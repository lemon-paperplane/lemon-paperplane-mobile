package cn.lemonit.paperplane.core

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import cn.lemonit.paperplane.kit.ApiException
import cn.lemonit.paperplane.kit.PaperplaneJson
import cn.lemonit.paperplane.kit.model.SystemInfo
import cn.lemonit.paperplane.kit.update.ServerUpdateStatus
import cn.lemonit.paperplane.kit.updateApply
import cn.lemonit.paperplane.kit.updateStatus
import cn.lemonit.paperplane.ui.components.Dialogs
import cn.lemonit.paperplane.ui.components.ToastKind
import cn.lemonit.paperplane.ui.components.Toasts
import cn.lemonit.paperplane.ui.i18n.tr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement

/**
 * 远程服务器一键升级（主仓库 docs/update.md 第 6、7 节）：读当前服务器的 update.status / update.changed，
 * 有新版本且能自动升级时给「升级服务器」；确认后 update.apply {relaunch: background}，服务器下载（如果还没下好）、
 * 安装并重启，期间连接断开。这里每 3 秒探一次 system.info，版本变了提示「已升级」，10 分钟没回来提示超时。
 */
object ServerUpdate {
    private const val POLL_MS = 3_000L
    private const val TIMEOUT_MS = 10 * 60 * 1000L

    data class Upgrading(val serverId: String, val name: String, val from: String)

    /** 当前服务器的升级状态（老版本服务器没有 update.status 时为 null） */
    var status by mutableStateOf<ServerUpdateStatus?>(null)
        private set
    var upgrading by mutableStateOf<Upgrading?>(null)
        private set

    private var watchJob: Job? = null

    /** 当前服务器能一键升级 */
    val offersUpgrade: Boolean get() = upgrading == null && status?.offersUpgrade == true

    /** 切换服务器：状态清掉（正在等的升级也不再等） */
    fun reset() {
        status = null
        watchJob?.cancel()
        watchJob = null
        upgrading = null
    }

    /** 连上 / 重连后读一次 */
    fun refresh() {
        val c = AppModel.client ?: return
        val id = AppModel.currentServerId
        AppModel.scope.launch {
            val st = runCatching { c.updateStatus() }.getOrNull()
            if (AppModel.currentServerId == id) status = st
        }
    }

    /** update.changed 事件 */
    fun onEvent(data: JsonElement?) {
        if (data == null) return
        runCatching { PaperplaneJson.decodeFromJsonElement(ServerUpdateStatus.serializer(), data) }.getOrNull()?.let { status = it }
    }

    /** 「升级服务器」：确认 → update.apply → 等它回来 */
    fun upgrade() {
        val st = status ?: return
        val server = AppModel.currentServer ?: return
        val version = st.latest?.version.orEmpty()
        val runs = AppModel.runs.activeRuns.size
        val message = buildString {
            append(tr("server.update.confirm.message"))
            if (runs > 0) append("\n").append(tr("server.update.confirm.runs", runs))
        }
        Dialogs.confirm(
            title = tr("server.update.confirm.title", server.name),
            message = message,
            confirmText = tr("server.update.upgrade"),
        ) {
            val c = AppModel.client ?: return@confirm
            try {
                c.updateApply("background")
            } catch (e: CancellationException) {
                throw e
            } catch (e: ApiException) {
                // 服务器可能已经开始重启、连接先断了：照常等它回来；其他错误直接提示
                if (e.code != ApiException.NETWORK) {
                    Toasts.error(tr("server.update.failed", server.name, e.message))
                    return@confirm
                }
            }
            upgrading = Upgrading(server.id, server.name, st.current)
            Toasts.show(tr("server.update.inProgress", server.name), ToastKind.Info, version.takeIf { it.isNotEmpty() })
            watch(server.id, server.name, st.current)
        }
    }

    private fun watch(serverId: String, name: String, from: String) {
        watchJob?.cancel()
        watchJob = AppModel.scope.launch {
            val deadline = System.currentTimeMillis() + TIMEOUT_MS
            delay(POLL_MS)
            while (System.currentTimeMillis() < deadline) {
                if (AppModel.currentServerId != serverId) {
                    upgrading = null
                    return@launch
                }
                // 服务器下载新版本失败（还连着时通过事件得知）：不再等
                val st = status
                if (st != null && st.state == "error" && st.error.isNotEmpty() && st.current == from) {
                    Toasts.error(tr("server.update.failed", name, st.error))
                    upgrading = null
                    return@launch
                }
                val c = AppModel.client
                val info = c?.let { client ->
                    try {
                        PaperplaneJson.decodeFromJsonElement(SystemInfo.serializer(), client.connect())
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                }
                if (info != null && info.version.isNotEmpty() && info.version != from) {
                    upgrading = null
                    Toasts.success(tr("server.update.done", name, info.version))
                    if (AppModel.phase != ServerPhase.Ready) AppModel.reconnectServer() else refresh()
                    return@launch
                }
                delay(POLL_MS)
            }
            upgrading = null
            Toasts.error(tr("server.update.timeout", name))
            AppModel.reconnectServer()
        }
    }
}
