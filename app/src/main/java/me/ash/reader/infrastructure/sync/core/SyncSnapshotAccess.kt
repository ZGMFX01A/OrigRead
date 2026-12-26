package me.ash.reader.infrastructure.sync.core

import android.content.Context

/** 当前真实执行器的上下文与持久 fence 一起控制安装可见性，不靠页面完成位判断。 */
internal class SyncSnapshotAccess(context: Context) {
    private val control = SyncSnapshotJobsDatabase(context).writableDatabase

    /** 仅保存模板决定的占位符位置；账户、政策键和围栏必须在执行时取值。 */
    data class Scope(val accountIndex: Int?, val configKeyIndex: Int?) {
        val needsBindings: Boolean get() = accountIndex != null || configKeyIndex != null
    }

    /** 业务表和占位符由完整 SQL 决定，值不同的两次执行共享解析结果，不共享许可。 */
    fun scope(sql: String): Scope? {
        if (!BUSINESS_TABLE.containsMatchIn(sql)) return null
        val account = ACCOUNT_FILTER.find(sql)?.let { bindingIndex(sql, it) }
        val key = if (sql.contains("local_config_state", ignoreCase = true)) configIndex(sql) else null
        return Scope(accountIndex = account, configKeyIndex = key)
    }

    /** 仅精确读写单个配置键时按键判定；连接查询、范围查询和批量写入仍检查全部围栏。 */
    private fun configIndex(sql: String): Int? {
        return if (normalize(sql) in SINGLE_CONFIG_STATEMENTS) 0 else null
    }

    private fun bindingIndex(sql: String, match: MatchResult): Int =
        sql.substring(0, match.range.first).count { it == '?' }

    /** 只按本次执行的绑定值判断范围；加载模板时不能预先决定访问权限。 */
    fun requireAllowed(scope: Scope, arguments: List<Any?>) {
        // 仅按本次绑定的 key 放行暂停/撤销；业务 value 含相同前缀不构成许可。
        val key = scope.configKeyIndex?.let(arguments::getOrNull) as? String
        if (key?.startsWith("sync.lane-policy:") == true) return
        val account = scope.accountIndex?.let(arguments::getOrNull)
        val owner = ownedSpace.get()
        val pending = { blocked(account, key, owner) }
        if (pending()) throw SyncSnapshotInstallingException(pending)
    }

    /** 账户谓词、维护键均能限定范围。其他全局配置仍受每一个未完成空间的围栏保护。 */
    private fun blocked(account: Any?, key: String?, owner: String?): Boolean {
        val condition = if (account == null) "" else "WHERE account=?"
        val bindings = if (account == null) emptyArray() else arrayOf(account.toString())
        control.rawQuery("SELECT space FROM snapshot_install_fence $condition", bindings).use { cursor ->
            while (cursor.moveToNext()) {
                val space = cursor.getString(0)
                if (space != owner && SyncMaintenanceSchedule.protectedBy(key, space)) return true
            }
        }
        return false
    }

    companion object {
        /** Coroutine context 将真实 owner 传播到 Room 的执行线程，不使用全局允许写入开关。 */
        val ownedSpace = ThreadLocal<String?>()
        /** Reader 与 Chat 的正式业务表，辅助回执及授权表不属于可见业务图。 */
        private val BUSINESS_TABLE = Regex("(?i)\\b(?:FROM|JOIN|INTO|UPDATE|TABLE)\\s+[`\"\\[]?(?:article|feed|group|llm_[A-Za-z0-9_]+|local_config_state)\\b")
        /** 本机 SQL 的直接账户条件用于限定围栏范围，动态值仍由原语句绑定。 */
        private val ACCOUNT_FILTER = Regex("(?i)\\b(?:[A-Za-z_][A-Za-z0-9_]*\\.)?account_?id\\s*=\\s*\\?")
        /** Room 生成的配置 SQL 在不同版本可带反引号和额外空白。 */
        private val CONFIG_FORMATTING = Regex("[`\\s]")
        /** LocalConfigStateDao 的单键读写，首个绑定值固定为键。 */
        private val SINGLE_CONFIG_STATEMENTS = setOf(
            "SELECT value FROM local_config_state WHERE key=?",
            "INSERT INTO local_config_state(key,value) VALUES(?,?)",
            "INSERT OR REPLACE INTO local_config_state(key,value) VALUES(?,?)",
        ).mapTo(mutableSetOf(), ::normalize)

        /** 只比较固定 SQL 模板，不处理实际绑定的配置键值。 */
        private fun normalize(sql: String) = sql.replace(CONFIG_FORMATTING, "").lowercase()
    }
}
