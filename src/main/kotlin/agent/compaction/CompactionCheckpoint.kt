package ink.chyk.edelweiss.agent.compaction

import kotlin.time.Instant
import kotlinx.serialization.Serializable

/** 同一个 agent 的所有时间线都从 cutoffSeq 之后读取原文。 */
@Serializable
data class CompactionCheckpoint(
    val agentId: String,
    val cutoffSeq: Long,
    val summary: String,
    val updatedAt: Instant,
)
