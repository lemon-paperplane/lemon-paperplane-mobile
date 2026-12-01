package cn.lemonit.paperplane.kit

import cn.lemonit.paperplane.kit.update.ServerUpdateStatus

// 服务器（内核）自己的自动升级：主仓库 docs/update.md 第 5 节。手机用它做「远程服务器一键升级」。
// appupdate.* 是桌面 App 自己的升级（经本机网关处理），手机直连服务器用不到。

/** 服务器的版本与升级状态；老版本服务器没有这个操作时抛 ApiException(not_found) */
suspend fun OpCaller.updateStatus(): ServerUpdateStatus = callAs("update.status", ServerUpdateStatus.serializer())

/** 让服务器马上检查新版本（后台进行，结果看 update.changed 事件） */
suspend fun OpCaller.updateCheck(): ServerUpdateStatus = callAs("update.check", ServerUpdateStatus.serializer())

/**
 * 让服务器更新并重启（服务器上正在运行的服务会停掉，连接会断开）。还没下载好时服务器先下载、下好自动应用。
 * relaunch = "background"：桌面服务器升级后只在菜单栏 / 托盘，不弹窗口。
 */
suspend fun OpCaller.updateApply(relaunch: String = "background"): ServerUpdateStatus =
    callAs("update.apply", ServerUpdateStatus.serializer(), jsonObjectOf("relaunch" to relaunch), OpTimeout.SECONDS_30)
