package ink.chyk.edelweiss.agent.subagent

private val generatedId = Regex("sa-[0-9]+")

internal fun localIdError(id: String): String? = when {
    id == "parent" || generatedId.matches(id) -> "Subagent id '$id' is reserved"
    id.isEmpty() || !id.all { it.isLetterOrDigit() || it == '-' || it == '_' } ->
        "Subagent id must contain only letters, digits, hyphens or underscores"
    else -> null
}

/** 任务信和 Session 使用完整 ID，工具与来信使用持有者视角的局部 ID。 */
internal inline fun allocateChildId(
    owner: String,
    localId: String?,
    taskId: Long,
    exists: (String) -> Boolean,
): String {
    if (localId == null) return "sa-$taskId"
    localIdError(localId)?.let { throw IllegalArgumentException(it) }
    val child = "$owner/$localId"
    require(!exists(child)) { "Subagent '$localId' already exists" }
    return child
}

internal fun localChildId(owner: String, child: String): String = child.removePrefix("$owner/")
