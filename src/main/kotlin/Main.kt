package ink.chyk.edelweiss

import ink.chyk.edelweiss.config.AppConfig
import java.util.concurrent.CountDownLatch

fun main() {
    val config = AppConfig.load()
    val app = EdelweissApp(config)
    val shutdownLatch = CountDownLatch(1)
    val shutdownHook = Thread(
        {
            app.close()
            shutdownLatch.countDown()
        },
        "edelweiss-shutdown",
    )
    Runtime.getRuntime().addShutdownHook(shutdownHook)

    try {
        app.start()
    } catch (error: Throwable) {
        runCatching { Runtime.getRuntime().removeShutdownHook(shutdownHook) }
        app.close()
        throw error
    }

    if (config.chats.isNotEmpty() || config.inspector != null) {
        shutdownLatch.await()
    } else {
        runCatching { Runtime.getRuntime().removeShutdownHook(shutdownHook) }
        app.close()
    }
}
