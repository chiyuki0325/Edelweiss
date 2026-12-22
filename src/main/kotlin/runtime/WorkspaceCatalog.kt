package ink.chyk.edelweiss.runtime

import ink.chyk.edelweiss.config.RuntimeConfig

class WorkspaceCatalog(configs: Map<String, RuntimeConfig>) {
    private val runtimes = configs.values.distinct().associateWith(::WorkspaceRuntime)
    private val chats = configs.mapValues { runtimes.getValue(it.value) }
    fun forChat(chatId: String): WorkspaceRuntime = chats.getValue(chatId)

    val sandboxes = chats.entries.groupBy { it.value.config.shell }.values.mapIndexed { index, entries ->
        Sandbox((index + 1).toString(), entries.first().value, entries.map { it.key })
    }
}

class Sandbox(val id: String, val runtime: WorkspaceRuntime, val chats: List<String>) {
    val type: String = runtime.config.shell.asSequence().map { it.substringAfterLast('/') }.mapNotNull {
        when (it) {
            "ssh" -> "ssh"
            "docker", "nerdctl" -> "docker"
            "podman" -> "podman"
            "lxc", "lxc-attach", "pct", "incus" -> "lxc"
            "kubectl" -> "kubernetes"
            else -> null
        }
    }.firstOrNull() ?: if (runtime.config.shell.first().substringAfterLast('/') in setOf("bash", "sh", "zsh", "dash")) {
        "local"
    } else "custom"
}
