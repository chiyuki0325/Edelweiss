package ink.chyk.edelweiss.agent

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
enum class TaskBasis(val wireName: String) {
    @SerialName("assigned") ASSIGNED("assigned"),
    @SerialName("self") SELF("self"),
    ;

    companion object {
        fun parse(value: String?): TaskBasis? = entries.firstOrNull { it.wireName == value }
    }
}

internal const val ASSIGNED_WORK = "assigned_work"
