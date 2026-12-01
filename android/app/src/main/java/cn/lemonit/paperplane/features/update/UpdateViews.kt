package cn.lemonit.paperplane.features.update

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import cn.lemonit.paperplane.core.AppModel
import cn.lemonit.paperplane.core.AppUpdater
import cn.lemonit.paperplane.core.Route
import cn.lemonit.paperplane.core.ServerPhase
import cn.lemonit.paperplane.core.ServerUpdate
import cn.lemonit.paperplane.ui.components.ButtonKind
import cn.lemonit.paperplane.ui.components.ButtonSize
import cn.lemonit.paperplane.ui.components.PaperAlert
import cn.lemonit.paperplane.ui.components.PaperButton
import cn.lemonit.paperplane.ui.components.PaperGroup
import cn.lemonit.paperplane.ui.components.PaperListRow
import cn.lemonit.paperplane.ui.components.PaperProgressBar
import cn.lemonit.paperplane.ui.components.PaperSpinner
import cn.lemonit.paperplane.ui.i18n.tr
import cn.lemonit.paperplane.ui.shell.PageScaffold
import cn.lemonit.paperplane.ui.theme.PaperTheme
import cn.lemonit.paperplane.ui.theme.Tone
import java.text.DateFormat
import java.util.Date

// 自动升级的界面（主仓库 docs/update.md 第 7 节）：「更多」页顶部的提示、「App 更新」页、服务器切换面板里的「升级服务器」。

/** 「更多」页顶部：手机版有新版本 / 当前服务器可以一键升级时的提示（都没有时什么也不画） */
@Composable
fun UpdateBanners(modifier: Modifier = Modifier) {
    val app = AppUpdater.hasUpdate && AppUpdater.supported
    val server = ServerUpdate.offersUpgrade || ServerUpdate.upgrading != null
    if (!app && !server) return
    Column(modifier, verticalArrangement = Arrangement.spacedBy(PaperTheme.spacing.md)) {
        if (app) AppUpdateBanner()
        if (server) ServerUpdateBanner()
    }
}

@Composable
private fun AppUpdateBanner() {
    val m = AppUpdater.latest ?: return
    val downloading = AppUpdater.state == AppUpdater.State.DOWNLOADING
    PaperAlert(
        Tone.Info,
        tr("mobile.update.available", m.version),
        message = if (downloading) tr("update.state.downloading", m.version, percent(AppUpdater.progress)) else m.notes.takeIf { it.isNotBlank() },
        actions = {
            if (downloading) {
                PaperSpinner(size = PaperTheme.sizes.iconSmall)
            } else {
                PaperButton(
                    tr(if (AppUpdater.state == AppUpdater.State.READY) "mobile.update.installNow" else "mobile.update.install"),
                    onClick = { AppUpdater.downloadAndInstall() },
                    kind = ButtonKind.Primary,
                    size = ButtonSize.Small,
                )
            }
        },
    )
}

@Composable
private fun ServerUpdateBanner() {
    val up = ServerUpdate.upgrading
    if (up != null) {
        PaperAlert(Tone.Warning, tr("server.update.inProgress", up.name), actions = { PaperSpinner(size = PaperTheme.sizes.iconSmall) })
        return
    }
    val st = ServerUpdate.status ?: return
    val v = st.latest?.version.orEmpty()
    PaperAlert(
        Tone.Info,
        tr("server.update.available", v),
        message = AppModel.currentServer?.name,
        actions = {
            PaperButton(tr("server.update.upgrade"), onClick = { ServerUpdate.upgrade() }, kind = ButtonKind.Secondary, size = ButtonSize.Small)
        },
    )
}

/** 服务器切换面板里当前服务器下方：可以一键升级 / 正在升级时的一行（都不是时什么也不画） */
@Composable
fun ServerUpdateRow() {
    val up = ServerUpdate.upgrading
    if (up == null && !ServerUpdate.offersUpgrade) return
    PaperGroup {
        if (up != null) {
            PaperListRow(tr("server.update.inProgress", up.name), icon = "refresh-cw", trailing = { PaperSpinner(size = PaperTheme.sizes.iconSmall) })
        } else {
            PaperListRow(
                tr("server.update.available", ServerUpdate.status?.latest?.version.orEmpty()),
                icon = "download",
                trailing = {
                    PaperButton(tr("server.update.upgrade"), onClick = { ServerUpdate.upgrade() }, kind = ButtonKind.Secondary, size = ButtonSize.Small)
                },
            )
        }
    }
}

/** 「更多」→「App 更新」：本机版本与升级状态、检查更新；当前服务器的版本与一键升级 */
data object AppUpdateRoute : Route {
    override val key get() = "app-update"

    @Composable
    override fun Content() = AppUpdatePage()
}

@Composable
private fun AppUpdatePage() {
    val s = PaperTheme.spacing
    PageScaffold(title = tr("mobile.update.title")) {
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(s.lg),
            verticalArrangement = Arrangement.spacedBy(s.xl),
        ) {
            PaperGroup(tr("mobile.update.app"), info = tr("mobile.update.info")) {
                PaperListRow(tr("mobile.update.current"), value = AppUpdater.currentVersion)
                PaperListRow(tr("mobile.update.status"), value = appStateText(), subtitle = lastChecked())
                when (AppUpdater.state) {
                    AppUpdater.State.DOWNLOADING -> Column(Modifier.fillMaxWidth().padding(horizontal = s.lg, vertical = s.md)) {
                        PaperProgressBar(AppUpdater.progress)
                    }
                    AppUpdater.State.AVAILABLE, AppUpdater.State.READY -> if (AppUpdater.supported) {
                        PaperListRow(
                            tr("mobile.update.available", AppUpdater.latest?.version.orEmpty()),
                            subtitle = AppUpdater.latest?.notes?.takeIf { it.isNotBlank() },
                            subtitleMaxLines = 3,
                            trailing = {
                                PaperButton(
                                    tr(if (AppUpdater.state == AppUpdater.State.READY) "mobile.update.installNow" else "mobile.update.install"),
                                    onClick = { AppUpdater.downloadAndInstall() },
                                    kind = ButtonKind.Primary,
                                    size = ButtonSize.Small,
                                )
                            },
                        )
                    }
                    else -> {}
                }
                PaperListRow(
                    tr("update.check"),
                    icon = "refresh-cw",
                    enabled = AppUpdater.state != AppUpdater.State.CHECKING && AppUpdater.state != AppUpdater.State.DOWNLOADING,
                    trailing = { if (AppUpdater.state == AppUpdater.State.CHECKING) PaperSpinner(size = PaperTheme.sizes.iconSmall) },
                    onClick = { AppUpdater.check(manual = true) },
                )
            }
            if (AppModel.phase == ServerPhase.Ready) ServerSection()
        }
    }
}

@Composable
private fun ServerSection() {
    val st = ServerUpdate.status
    val up = ServerUpdate.upgrading
    val name = AppModel.currentServer?.name.orEmpty()
    PaperGroup(name.ifEmpty { tr("mobile.update.server") }) {
        PaperListRow(tr("mobile.update.serverVersion"), value = st?.current?.ifEmpty { null } ?: AppModel.systemInfo?.version.orEmpty())
        when {
            up != null -> PaperListRow(tr("server.update.inProgress", up.name), trailing = { PaperSpinner(size = PaperTheme.sizes.iconSmall) })
            st == null -> {}
            st.offersUpgrade -> PaperListRow(
                tr("server.update.available", st.latest?.version.orEmpty()),
                subtitle = st.latest?.notes?.takeIf { it.isNotBlank() },
                trailing = {
                    PaperButton(tr("server.update.upgrade"), onClick = { ServerUpdate.upgrade() }, kind = ButtonKind.Secondary, size = ButtonSize.Small)
                },
            )
            !st.supported && st.reason.isNotEmpty() -> PaperListRow(tr("mobile.update.serverNotUpdatable"), subtitle = st.reason, subtitleMaxLines = 3)
            st.state == "uptodate" -> PaperListRow(tr("update.state.uptodate"))
            st.state == "error" && st.error.isNotEmpty() -> PaperListRow(tr("mobile.update.serverError"), subtitle = st.error, subtitleMaxLines = 3)
            else -> {}
        }
    }
}

private fun appStateText(): String {
    val v = AppUpdater.latest?.version.orEmpty()
    return when (AppUpdater.state) {
        AppUpdater.State.IDLE -> "—"
        AppUpdater.State.CHECKING -> tr("update.state.checking")
        AppUpdater.State.UPTODATE -> tr("update.state.uptodate")
        AppUpdater.State.AVAILABLE -> if (AppUpdater.supported) tr("update.state.available", v) else tr("mobile.update.devBuild")
        AppUpdater.State.DOWNLOADING -> tr("update.state.downloading", v, percent(AppUpdater.progress))
        AppUpdater.State.READY -> tr("update.state.ready", v)
        AppUpdater.State.ERROR -> tr("mobile.update.failed", AppUpdater.error.orEmpty())
    }
}

private fun lastChecked(): String? = AppUpdater.checkedAt?.let {
    tr("update.lastChecked", DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(it)))
}

private fun percent(p: Float): String = (p * 100).toInt().coerceIn(0, 100).toString()
