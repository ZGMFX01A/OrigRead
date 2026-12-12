package me.ash.reader.infrastructure.sync.core

import android.content.Context

/** 用户关闭 LAN 必须同时停止主动连接和被动监听；系统临时挂起不改变用户意图。 */
internal class SyncLanPreference(context: Context) {
    private val settings = context.getSharedPreferences("origread_sync_runtime", Context.MODE_PRIVATE)

    var requested: Boolean
        get() = settings.getBoolean(REQUESTED, false)
        set(value) { settings.edit().putBoolean(REQUESTED, value).apply() }

    private companion object {
        /** 沿用已有设置键，升级不改变用户选择。 */
        const val REQUESTED = "lan_requested"
    }
}
