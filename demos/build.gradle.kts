plugins {
    kotlin("jvm")
}

kotlin {
    jvmToolchain(21)
}

repositories {
    mavenCentral()
}

dependencies {
    implementation(project(":"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.12.0")
    implementation("org.springframework:spring-context:7.0.10")
}

fun registerDemo(
    name: String,
    descriptionText: String,
    mainClassName: String,
) {
    tasks.register<JavaExec>(name) {
        group = "demo"
        description = descriptionText

        dependsOn(tasks.named("classes"))
        classpath = sourceSets["main"].runtimeClasspath
        mainClass = mainClassName
        // config.yaml 在仓库根目录，demo 按工作目录读取配置。
        workingDir = rootProject.projectDir
    }
}

registerDemo(
    name = "deepSeekMessages",
    descriptionText = "通过 DeepSeek Anthropic Messages API 运行 mock 天气工具 Demo",
    mainClassName = "ink.chyk.edelweiss.demo.DeepSeekMessagesDemoKt",
)

registerDemo(
    name = "deepSeekChatComp",
    descriptionText = "通过 DeepSeek Chat Completions API 运行 mock 天气工具 Demo",
    mainClassName = "ink.chyk.edelweiss.demo.DeepSeekChatCompDemoKt",
)

registerDemo(
    name = "deepSeekResponses",
    descriptionText = "通过 DeepSeek Responses API 运行 mock 天气工具 Demo",
    mainClassName = "ink.chyk.edelweiss.demo.DeepSeekResponsesDemoKt",
)

registerDemo(
    name = "agentWeather",
    descriptionText = "用 config.yaml 的默认模型运行 AgentContext + AgentLoop 天气工具 Demo",
    mainClassName = "ink.chyk.edelweiss.demo.AgentWeatherDemoKt",
)
