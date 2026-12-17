package ink.chyk.edelweiss.agent

/**
 * 时间线条目的序号来源。
 *
 * 同一个 agent 的所有时间线必须共用同一个来源；持久化来源由数据库中的全局时钟实现。
 */
fun interface Sequencer {
    suspend fun next(): Long
}
