package ink.chyk.edelweiss.agent

import ink.chyk.edelweiss.agent.session.Session

fun interface ObservationSource {
    suspend fun observe(session: Session)
}

/** 一次观察使用开始时的挂载顺序。调用外部来源时不持锁。 */
internal class ObservationSources {
    private class Mount(val source: ObservationSource)
    private val sources = linkedMapOf<String, Mount>()

    fun mount(name: String, source: ObservationSource): AutoCloseable {
        require(name.isNotBlank())
        val mount = Mount(source)
        synchronized(sources) {
            require(name !in sources) { "Observation source already mounted: $name" }
            sources[name] = mount
        }
        return AutoCloseable { synchronized(sources) { sources.remove(name, mount) } }
    }

    fun mounted(name: String, source: ObservationSource) = synchronized(sources) { sources[name]?.source === source }

    fun unmount(name: String) = synchronized(sources) { sources.remove(name) != null }

    suspend fun observe(session: Session) {
        val snapshot = synchronized(sources) { sources.values.toList() }
        for (mount in snapshot) mount.source.observe(session)
    }
}
