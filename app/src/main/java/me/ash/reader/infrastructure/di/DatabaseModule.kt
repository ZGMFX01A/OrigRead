package me.ash.reader.infrastructure.di

import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import me.ash.reader.domain.repository.AccountDao
import me.ash.reader.domain.repository.ArticleDao
import me.ash.reader.domain.repository.FeedDao
import me.ash.reader.domain.repository.GroupDao
import me.ash.reader.domain.repository.LocalSubscriptionDao
import me.ash.reader.infrastructure.db.AndroidDatabase
import me.ash.reader.infrastructure.rss.RssHttpCacheDao
import me.ash.reader.infrastructure.sync.core.AndroidSyncRollbackWitnessStore
import me.ash.reader.infrastructure.sync.core.SyncOutboxDao
import me.ash.reader.infrastructure.sync.core.SyncRollbackWitnessStore
import me.ash.reader.infrastructure.sync.core.SyncRuntimeDao
import javax.inject.Singleton

/**
 * Provides Data Access Objects for database.
 *
 * - [ArticleDao]
 * - [FeedDao]
 * - [GroupDao]
 * - [AccountDao]
 */
@Module
@InstallIn(SingletonComponent::class)
object DatabaseModule {
    /** 所有版本都由 Reader 管理安装身份与空间 actor。 */
    @Provides
    fun provideSyncRuntimeDao(database: AndroidDatabase): SyncRuntimeDao = database.syncRuntimeDao()

    /** Reader 与独立 Chat 分别注册自己的写者，两个版本共用相同的见证校验。 */
    @Provides
    @IntoSet
    fun provideReaderWriters(database: AndroidDatabase): SyncOutboxDao = database.syncOutboxDao()

    @Provides
    @Singleton
    fun provideArticleDao(androidDatabase: AndroidDatabase): ArticleDao =
        androidDatabase.articleDao()

    @Provides
    @Singleton
    fun provideFeedDao(androidDatabase: AndroidDatabase): FeedDao =
        androidDatabase.feedDao()

    @Provides
    @Singleton
    fun provideGroupDao(androidDatabase: AndroidDatabase): GroupDao =
        androidDatabase.groupDao()

    @Provides
    @Singleton
    fun provideAccountDao(androidDatabase: AndroidDatabase): AccountDao =
        androidDatabase.accountDao()

    @Provides
    @Singleton
    fun provideLocalSubscriptionDao(androidDatabase: AndroidDatabase): LocalSubscriptionDao =
        androidDatabase.localSubscriptionDao()

    @Provides
    @Singleton
    fun provideRssHttpCacheDao(androidDatabase: AndroidDatabase): RssHttpCacheDao =
        androidDatabase.rssHttpCacheDao()

    @Provides
    @Singleton
    fun provideSyncRollbackWitnessStore(
        store: AndroidSyncRollbackWitnessStore,
    ): SyncRollbackWitnessStore = store

    @Provides
    @Singleton
    fun provideReaderDatabase(@ApplicationContext context: Context): AndroidDatabase =
        AndroidDatabase.getInstance(context)
}
