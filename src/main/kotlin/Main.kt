package ink.chyk.edelweiss

import org.springframework.context.annotation.AnnotationConfigApplicationContext
import ink.chyk.edelweiss.config.AppConfig
import java.util.concurrent.CountDownLatch

fun main() {
    val context = AnnotationConfigApplicationContext()
    context.scan("ink.chyk.edelweiss")
    context.refresh()
    context.registerShutdownHook()
    val config = context.getBean(AppConfig::class.java)
    if (config.chats.isNotEmpty()) CountDownLatch(1).await()
}
