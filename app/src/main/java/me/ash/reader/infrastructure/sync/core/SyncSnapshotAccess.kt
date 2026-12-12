package me.ash.reader.infrastructure.sync.core

import android.content.Context

/** 当前真实执行器的上下文与持久 fence 一起控制安装可见性，不靠页面完成位判断。 */
internal class SyncSnapshotAccess(context: Context) {
    private val control = SyncSnapshotJobsDatabase(context).writableDatabase

    /** 仅保存模板决定的占位符位置；账户、政策键和围栏必须在执行时取值。 */
    data class Scope(val accountIndex: Int?, val policyKeyIndex: Int?) {
        val needsBindings: Boolean get() = accountIndex != null || policyKeyIndex != null
    }

    /** 业务表和占位符由完整 SQL 决定，值不同的两次执行共享解析结果，不共享许可。 */
    fun scope(sql: String): Scope? {
        if (!BUSINESS_TABLE.containsMatchIn(sql)) return null
        val account = ACCOUNT_FILTER.find(sql)?.let { bindingIndex(sql, it) }
        val key = if (sql.contains("local_config_state", ignoreCase = true)) policyIndex(sql) else null
        return Scope(accountIndex = account, policyKeyIndex = key)
    }

    /** 保留原有 Room 语句中参数顺序，政策表插入时仅首列是 key 才检查首个值。 */
    private fun policyIndex(sql: String): Int? = KEY_FILTER.find(sql)?.let { bindingIndex(sql, it) }
        ?: if (KEY_FIRST_INSERT.containsMatchIn(sql)) 0 else null

    private fun bindingIndex(sql: String, match: MatchResult): Int =
        sql.substring(0, match.range.first).count { it == '?' }

    /** 有账户过滤的查询只检查该账户；不带账户条件的全局查询必须排除全部未完成空间。 */
    fun requireAllowed(scope: Scope, arguments: List<Any?>) {
        // 仅按本次绑定的 key 放行暂停/撤销；业务 value 含相同前缀不构成许可。
        val policyKey = scope.policyKeyIndex?.let(arguments::getOrNull)
        if (policyKey?.toString()?.startsWith("sync.lane-policy:") == true) return
        val account = scope.accountIndex?.let(arguments::getOrNull)
        val condition = if (account == null) "" else "WHERE account=?"
        val bindings = if (account == null) emptyArray() else arrayOf(account.toString())
        val owner = ownedSpace.get()
        val pending = {
            control.rawQuery("SELECT space FROM snapshot_install_fence $condition", bindings).use { cursor ->
                var blocked = false
                while (cursor.moveToNext()) if (cursor.getString(0) != owner) blocked = true
                blocked
            }
        }
        if (pending()) throw SyncSnapshotInstallingException(pending)
    }

    companion object {
        /** Coroutine context 将真实 owner 传播到 Room 的执行线程，不使用全局允许写入开关。 */
        val ownedSpace = ThreadLocal<String?>()
        /** Reader 与 Chat 的正式业务表，辅助回执及授权表不属于可见业务图。 */
        private val BUSINESS_TABLE = Regex("(?i)\\b(?:FROM|JOIN|INTO|UPDATE|TABLE)\\s+[`\"\\[]?(?:article|feed|group|llm_[A-Za-z0-9_]+|local_config_state)\\b")
        /** 本机 SQL 的直接账户条件用于限定围栏范围，动态值仍由原语句绑定。 */
        private val ACCOUNT_FILTER = Regex("(?i)\\b(?:[A-Za-z_][A-Za-z0-9_]*\\.)?account_?id\\s*=\\s*\\?")
        /** Room 的 key 查询和更新均通过占位符绑定实际政策键。 */
        private val KEY_FILTER = Regex("(?i)[`\"]?key[`\"]?\\s*=\\s*\\?")
        /** Room upsert 的列清单明确 key 为首列才读取首个绑定。 */
        private val KEY_FIRST_INSERT = Regex("(?i)\\bINTO\\s+[`\"]?local_config_state[`\"]?\\s*\\(\\s*[`\"]?key[`\"]?\\s*,")
    }
}
