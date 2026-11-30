package io.github.nursallahh.videofetcher.core.download

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Engelleyen ağ okumaları için ayrı iş parçacığı havuzu.
 * `Dispatchers.IO` en çok 64 iş parçacığı verir: 128 kanallı bir indirme (ya da aynı anda birkaç indirme) 64'te tıkanıyordu.
 * Boşta kalan iş parçacıkları 30 sn sonra kapanır; üst sınır 512.
 */
object NetDispatcher {
    private val n = AtomicInteger()
    val io: CoroutineDispatcher = ThreadPoolExecutor(0, 512, 30, TimeUnit.SECONDS, SynchronousQueue()) { r ->
        Thread(r, "vf-net-${n.incrementAndGet()}").apply { isDaemon = true }
    }.apply { rejectedExecutionHandler = ThreadPoolExecutor.CallerRunsPolicy() }.asCoroutineDispatcher()
}
