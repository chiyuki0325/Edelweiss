package ink.chyk.edelweiss.agent.timeline

import java.util.concurrent.atomic.AtomicLong

/**
 * 时间线条目的序号来源。
 *
 * 同一个 agent 的所有时间线必须共用同一个来源。持久化 agent 共用的来源由数据库中的时钟表实现；
 * 纯内存 agent 用 [InMemorySequencer]，不触碰数据库。
 *
 * 目前各仓库会各自持有访问数据库时钟表的序号源，纯内存 agent 也各自持有自己的实例；
 * 以后真的有必要时，再做序号源唯一实例。
 */
fun interface Sequencer {
    suspend fun next(): Long
}

/** 纯内存 agent 使用的序号源，只在当前 agent 存活期间递增。 */
class InMemorySequencer : Sequencer {
    private val nextSeq = AtomicLong(0L)

    override suspend fun next(): Long = nextSeq.incrementAndGet()
}
