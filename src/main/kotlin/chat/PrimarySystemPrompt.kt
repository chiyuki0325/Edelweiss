package ink.chyk.edelweiss.chat

import ink.chyk.edelweiss.prompt.PromptRenderer
import ink.chyk.edelweiss.skills.SkillCatalog

/**
 * 渲染主聊天 agent 的系统提示词。
 *
 * 入口模板固定为 `primary-system.peb.md`，[prompts] 按该 chat 的覆盖文件夹（默认 `./prompts`）、
 * classpath `prompts/` 的顺序查找；入口模板用 `{% include "xxx.md" %}` 内联其它文件，被 include 的文件同样走这套顺序。
 * 模板可用的变量：`chatId`、`chatName`、`identityName`、`modelName`、`currentChannel`、
 * `toolChoice`（`force` / `local-force` / `none` / `local-none`，未配置时为空串）、`projectionEnabled`、
 * `tools`（工具名到 `true` 的 map，模板里用 `{% if tools.react_message %}` 判断某个工具是否装配）、
 * `scratchpad`（工作区临时文件目录，已去掉末尾 `/`）、
 * `skillsRoot`、`skills`（`name` / `description` / `path`）。
 *
 * 每次取快照都重新渲染：会变的只有群名，skill 目录启动时扫描、工具装配时定死。
 */
internal fun renderPrimarySystemPrompt(
    prompts: PromptRenderer,
    chatId: String,
    chatName: String,
    identityName: String,
    modelName: String,
    currentChannel: String,
    toolChoice: String,
    projectionEnabled: Boolean,
    tools: List<String>,
    scratchpad: String,
    skillCatalog: SkillCatalog,
): String {
    return prompts.renderVerbatim(
        templateName = PRIMARY_SYSTEM_PROMPT_TEMPLATE,
        variables = mapOf(
            "chatId" to chatId,
            "chatName" to chatName,
            "identityName" to identityName,
            "modelName" to modelName,
            "currentChannel" to currentChannel,
            "toolChoice" to toolChoice,
            "projectionEnabled" to projectionEnabled,
            "tools" to tools.associateWith { true },
            "scratchpad" to scratchpad.trimEnd('/').ifEmpty { "/" },
            "skillsRoot" to skillCatalog.root,
            "skills" to skillCatalog.skills.map {
                mapOf("name" to it.name, "description" to it.description, "path" to it.path)
            },
        ),
    )
}

private const val PRIMARY_SYSTEM_PROMPT_TEMPLATE = "primary-system.peb.md"
