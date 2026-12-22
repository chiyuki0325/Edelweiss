package ink.chyk.edelweiss.cli

import ink.chyk.edelweiss.adapter.qqbot.QQBotApi
import ink.chyk.edelweiss.adapter.qqbot.QQBotEventMapper
import ink.chyk.edelweiss.adapter.qqbot.QQBotGateway
import ink.chyk.edelweiss.config.AppConfig
import io.ktor.client.HttpClient
import io.ktor.client.engine.java.Java
import io.ktor.client.plugins.websocket.WebSockets
import kotlinx.coroutines.runBlocking

fun main() = runBlocking {
    val config = requireNotNull(AppConfig.load().qqbot) { "请先在配置文件中填写 qqbot.appId 和 qqbot.appSecret" }
    val seen = mutableSetOf<String>()
    HttpClient(Java) { install(WebSockets) }.use { http ->
        val api = QQBotApi(config, http)
        api.getToken()
        QQBotGateway(
            api = api,
            http = http,
            onReady = { System.err.println("已连接 QQ，请私聊机器人或在群里 @它。每个会话只显示一次，按 Ctrl+C 退出。") },
            onDispatch = { type, data ->
                val id = QQBotEventMapper.chatId(type, data)
                if (id != null && seen.add(id)) println(id)
            },
        ).run()
    }
}
