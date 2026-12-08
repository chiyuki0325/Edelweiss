package ink.chyk.edelweiss.adapter

import ink.chyk.edelweiss.adapter.models.StoredChatEvent
import kotlinx.coroutines.flow.SharedFlow
import org.springframework.context.SmartLifecycle

/** 账号／连接级资源，由Spring统一启停，同一平台的chat共享一个实例。 */
interface PlatformClient : SmartLifecycle {
    val events: SharedFlow<StoredChatEvent>

    override fun getPhase(): Int = 100
}
