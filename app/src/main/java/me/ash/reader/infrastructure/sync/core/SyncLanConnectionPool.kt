package me.ash.reader.infrastructure.sync.core

import android.util.Log
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.BlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** 未配对 LAN 连接的资源准入；队列、连接和同源并发都有明确上限。 */
internal class SyncLanConnectionPool(private val handle: (Socket, Boolean) -> Unit) : AutoCloseable {
    private val drained = CountDownLatch(EXECUTOR_COUNT)
    private val inCallback = ThreadLocal<Boolean>()
    private val acceptors = executor(ACCEPTOR_THREADS, LinkedBlockingQueue())
    private val workers = executor(WORKER_THREADS, ArrayBlockingQueue(QUEUED_CONNECTIONS))
    private val sockets = mutableSetOf<Socket>()
    private val hosts = mutableMapOf<String, Int>()
    private var closing = false

    /** 线程池终止才表示最后一个请求已退出；shutdownNow 发出的中断不能穿透已进入的受理锁。 */
    private fun executor(size: Int, queue: BlockingQueue<Runnable>) =
        object : ThreadPoolExecutor(size, size, 0L, TimeUnit.MILLISECONDS, queue, ThreadPoolExecutor.AbortPolicy()) {
            /** 标识本监听实例的回调，避免回调内部关停时等待自己。 */
            override fun beforeExecute(thread: Thread, task: Runnable) = inCallback.set(true)

            /** 回调退出后不保留线程标记。 */
            override fun afterExecute(task: Runnable, failure: Throwable?) = inCallback.remove()

            /** 只有接收和处理两组线程都退出，才可收集已提交的快照任务。 */
            override fun terminated() = drained.countDown()
        }

    /** accept 与阻塞读使用不同线程池，慢请求不能耗尽接受循环的线程。 */
    fun listen(server: ServerSocket, tls: Boolean) {
        acceptors.execute {
            while (!server.isClosed) {
                try {
                    submit(server.accept(), tls)
                } catch (error: java.io.IOException) {
                    // stop 关闭监听 socket 是正常终止；其他接收失败需要暴露给日志。
                    if (!server.isClosed) Log.e("SyncLan", "LAN accept failed", error)
                }
            }
        }
    }

    /** 达到上限时关闭新连接，不把任务放入无界队列，也不分配请求正文。 */
    private fun submit(socket: Socket, tls: Boolean) {
        val host = socket.inetAddress.hostAddress.orEmpty()
        val admitted = synchronized(sockets) {
            if (closing || (hosts[host] ?: 0) >= CONNECTIONS_PER_HOST) false else {
                hosts[host] = (hosts[host] ?: 0) + 1
                sockets.add(socket)
                true
            }
        }
        if (!admitted) { closeSocket(socket); return }
        try {
            workers.execute {
                try { handle(socket, tls) } finally { release(socket, host) }
            }
        } catch (error: RejectedExecutionException) {
            // 线程池过载或正在停止，必须释放尚未交给 handler 的 socket。
            release(socket, host)
        }
    }

    /** 在同一个锁下释放同源计数，避免并发删除计数导致准入上限失效。 */
    private fun release(socket: Socket, host: String) {
        closeSocket(socket)
        synchronized(sockets) {
            sockets.remove(socket)
            val count = checkNotNull(hosts[host]) - 1
            if (count == 0) hosts.remove(host) else hosts[host] = count
        }
    }

    /** 个别连接回收异常不能遗失主机计数或阻止线程池停机。 */
    private fun closeSocket(socket: Socket) {
        try {
            socket.close()
        } catch (failure: java.io.IOException) {
            // 已停止处理该连接，继续归还名额并保留底层关闭失败记录。
            Log.e("SyncLan", "关闭连接失败", failure)
        }
    }

    /** 监听端口已由调用方关闭。封住 accept 返回至登记之间的空窗，释放锁后再等工作线程归还连接。 */
    override fun close() {
        val pending = synchronized(sockets) {
            closing = true
            sockets.toList()
        }
        pending.forEach(::closeSocket)
        acceptors.shutdownNow()
        workers.shutdownNow()
        if (inCallback.get() != true) drained.await()
    }

    private companion object {
        /** 同一轮监听持有接收和处理两个线程池。 */
        const val EXECUTOR_COUNT = 2
        // 两个接受循环分别服务 bootstrap 与 TLS。
        const val ACCEPTOR_THREADS = 2
        // 限制未认证阻塞读取占用的线程和排队 socket。
        const val WORKER_THREADS = 8
        const val QUEUED_CONNECTIONS = 16
        // 同一来源不能占满所有业务处理线程。
        const val CONNECTIONS_PER_HOST = 4
    }
}
