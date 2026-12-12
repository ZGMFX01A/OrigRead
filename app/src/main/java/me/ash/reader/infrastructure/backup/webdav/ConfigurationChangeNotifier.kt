package me.ash.reader.infrastructure.backup.webdav

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** 写入方只发布变更，不依赖备份服务或调度器。 */
object ConfigurationChangeNotifier {
    private val suppressionDepth = AtomicInteger(0)
    private val listener = AtomicReference<((String) -> Unit)?>(null)

    fun setListener(callback: ((String) -> Unit)?) = listener.set(callback)

    fun isSuppressed(): Boolean = suppressionDepth.get() > 0

    suspend inline fun <T> suppressWhile(block: () -> T): T = suppressBlockingWhile(block)

    inline fun <T> suppressBlockingWhile(block: () -> T): T {
        beginSuppression()
        try {
            return block()
        } finally {
            endSuppression()
        }
    }

    @PublishedApi
    internal fun beginSuppression() {
        suppressionDepth.incrementAndGet()
    }

    @PublishedApi
    internal fun endSuppression() {
        suppressionDepth.decrementAndGet()
    }

    fun notifyChanged(reason: String) {
        if (!isSuppressed()) listener.get()?.invoke(reason)
    }
}
