package ink.chyk.edelweiss.agent.compaction

import kotlin.time.Instant

/** 同一个 agent 的所有时间线都从 cutoffSeq 之后读取原文。 */
data class CompactionCheckpoint(
    val agentId: String,
    val cutoffSeq: Long,
    val summary: String,
    val updatedAt: Instant,
)
