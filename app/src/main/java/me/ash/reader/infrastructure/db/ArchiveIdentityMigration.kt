package me.ash.reader.infrastructure.db

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/** 为归档保留文章稳定身份，旧记录保留原链接且新增字段为 null，不删除任何历史数据。 */
@Suppress("ClassName")
object MIGRATION_12_13 : Migration(12, 13) {
    override fun migrate(database: SupportSQLiteDatabase) {
        database.execSQL("ALTER TABLE `archived_article` ADD COLUMN `articleId` TEXT")
    }
}

/** 同步分支 v13–34 没有经历主线归档迁移，按实际列区分两条历史。 */
@Suppress("ClassName")
object MIGRATION_34_35 : Migration(34, 35) {
    override fun migrate(database: SupportSQLiteDatabase) {
        val hasArticleId = database.query("PRAGMA table_info(archived_article)").use { columns ->
            val name = columns.getColumnIndexOrThrow("name")
            generateSequence { if (columns.moveToNext()) columns.getString(name) else null }
                .any { it == "articleId" }
        }
        if (!hasArticleId) MIGRATION_12_13.migrate(database)
    }
}
