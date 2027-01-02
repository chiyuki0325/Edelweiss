plugins {
    kotlin("jvm") version "2.4.10"
    kotlin("plugin.serialization") version "2.4.10"
    application
}

group = "ink.chyk.edelweiss"
version = "1.0-SNAPSHOT"

repositories {
    mavenCentral()
}

kotlin {
    jvmToolchain(21)
}

application {
    mainClass = "ink.chyk.edelweiss.MainKt"
}

fun hostPlatform(): String {
    val osName = System.getProperty("os.name")
    val os = when {
        osName == "Mac OS X" -> "macos"
        osName.startsWith("Win") -> "windows"
        osName.startsWith("Linux") -> "linux"
        else -> error("Unsupported OS for Skiko: $osName")
    }
    val arch = when (val osArch = System.getProperty("os.arch")) {
        "x86_64", "amd64" -> "x64"
        "aarch64", "arm64" -> "arm64"
        else -> error("Unsupported arch for Skiko: $osArch")
    }
    return "$os-$arch"
}

val targets = setOf("linux-x64", "linux-arm64")
val targetPlatform = providers.gradleProperty("target").orNull?.also {
    require(it in targets) {
        "Unsupported -Ptarget=$it. Expected one of: ${targets.joinToString()}"
    }
} ?: hostPlatform()

distributions.main {
    distributionClassifier.set(targetPlatform)
}

val installInspector by tasks.registering(Exec::class) {
    workingDir("inspector")
    inputs.files("inspector/package.json", "inspector/pnpm-lock.yaml")
    outputs.file("inspector/node_modules/.modules.yaml")
    commandLine("pnpm", "install", "--frozen-lockfile")
}

val buildInspector by tasks.registering(Exec::class) {
    dependsOn(installInspector)
    workingDir("inspector")
    inputs.files("inspector/package.json", "inspector/pnpm-lock.yaml", "inspector/tsconfig.json",
        "inspector/vite.config.ts", "inspector/index.html")
    inputs.dir("inspector/src")
    inputs.dir("inspector/public")
    outputs.dir("inspector/dist")
    commandLine("pnpm", "run", "build")
}

val bundleSkills by tasks.registering(Zip::class) {
    from("skills")
    archiveFileName.set("system-skills.zip")
    destinationDirectory.set(layout.buildDirectory.dir("bundled-skills"))
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}

tasks.processResources {
    from(buildInspector) { into("inspector") }
    from(bundleSkills.flatMap { it.archiveFile })
}

dependencies {
    // 核心库
    implementation(kotlin("stdlib"))
    // Hoplite / Exposed / Ktor 依赖反射，显式声明以与 Kotlin 编译器版本对齐
    implementation(kotlin("reflect"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")

    // JSON 序列化/反序列化
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.12.0")

    // Ktor HTTP 服务器和客户端
    implementation(platform("io.ktor:ktor-bom:3.6.1"))
    implementation("io.ktor:ktor-server-cio")
    implementation("io.ktor:ktor-server-websockets")
    implementation("io.ktor:ktor-client-java")
    implementation("io.ktor:ktor-client-okhttp")
    implementation("io.ktor:ktor-client-websockets")
    implementation("io.ktor:ktor-client-content-negotiation")
    implementation("io.ktor:ktor-serialization-kotlinx-json")

    // MCP 客户端：只用它的协议层与 stdio / streamable-http / SSE 传输
    implementation("io.modelcontextprotocol:kotlin-sdk-client:0.16.0")

    // 日志
    implementation("org.slf4j:slf4j-api:2.0.20")
    runtimeOnly("ch.qos.logback:logback-classic:1.6.8")

    // YAML 配置
    implementation("com.sksamuel.hoplite:hoplite-core:3.0.5")
    implementation("com.sksamuel.hoplite:hoplite-yaml:3.0.5")
    // skill 的 SKILL.md front matter 也用 SnakeYAML 解析；hoplite-yaml 已经传递引入，这里显式声明
    implementation("org.yaml:snakeyaml:2.2")

    // Exposed ORM + SQLite
    implementation("org.jetbrains.exposed:exposed-core:1.6.1")
    implementation("org.jetbrains.exposed:exposed-jdbc:1.6.1")
    implementation("org.xerial:sqlite-jdbc:3.54.1.0")

    // 提示词模板渲染
    implementation("io.pebbletemplates:pebble:4.2.0")

    // 出站消息 Markdown 解析与按平台渲染
    val commonmarkVersion = "0.33.0"
    implementation("org.commonmark:commonmark:$commonmarkVersion")
    implementation("org.commonmark:commonmark-ext-gfm-tables:$commonmarkVersion")
    implementation("org.commonmark:commonmark-ext-gfm-strikethrough:$commonmarkVersion")
    implementation("org.commonmark:commonmark-ext-autolink:$commonmarkVersion")

    // 图像处理与 Lottie 渲染（Skia / Skottie）
    val skikoVersion = "0.9.37.4"
    implementation("org.jetbrains.skiko:skiko-awt:$skikoVersion")
    runtimeOnly("org.jetbrains.skiko:skiko-awt-runtime-$targetPlatform:$skikoVersion")

    testImplementation("org.junit.jupiter:junit-jupiter:5.10.1")
    testImplementation(kotlin("test"))
    testRuntimeOnly("org.junit.platform:junit-platform-launcher:1.10.1")
}

tasks.test {
    useJUnitPlatform()
}

tasks.register<JavaExec>("qqBotOpenId") {
    group = "application"
    description = "连接 QQ 官方机器人网关，显示收到消息的群聊和私聊 OpenID"
    classpath = sourceSets["main"].runtimeClasspath
    mainClass = "ink.chyk.edelweiss.cli.QQBotOpenIdCliKt"
}

tasks.register<JavaExec>("migrateV13") {
    group = "application"
    description = "将已停机且无待处理事件的 v13 快照迁移为独立的 v17 数据库"
    classpath = sourceSets["main"].runtimeClasspath
    mainClass = "ink.chyk.edelweiss.cli.migration.MigrateV13Kt"
}
