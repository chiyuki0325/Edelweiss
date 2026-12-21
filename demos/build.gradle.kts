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
    implementation(platform("io.ktor:ktor-bom:3.6.1"))
    implementation("io.ktor:ktor-client-core")
    implementation("org.jetbrains.exposed:exposed-jdbc:1.6.1")
}

fun registerDemo(
    name: String,
    descriptionText: String,
    mainClassName: String,
    demoWorkingDir: File = rootProject.projectDir,
) {
    tasks.register<JavaExec>(name) {
        group = "demo"
        description = descriptionText

        dependsOn(tasks.named("classes"))
        classpath = sourceSets["main"].runtimeClasspath
        mainClass = mainClassName
        standardInput = System.`in`
        // config.yaml 在仓库根目录，demo 按工作目录读取配置。
        workingDir = demoWorkingDir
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

registerDemo(
    name = "imageToText",
    descriptionText = "传入本地图片，通过 Skiko + Pebble + 临时 Agent 输出图片文字描述",
    mainClassName = "ink.chyk.edelweiss.demo.ImageToTextDemoKt",
)

registerDemo(
    name = "ftsSearch",
    descriptionText = "在数据库副本上建立 chat_timeline FTS5 索引并进入控制台搜索",
    mainClassName = "ink.chyk.edelweiss.demo.FtsSearchDemoKt",
)

registerDemo(
    name = "animationToText",
    descriptionText = "传入本地动图/视频/TGS，通过抽帧 + Pebble + 临时 Agent 输出动图文字描述",
    mainClassName = "ink.chyk.edelweiss.demo.AnimationToTextDemoKt",
)
