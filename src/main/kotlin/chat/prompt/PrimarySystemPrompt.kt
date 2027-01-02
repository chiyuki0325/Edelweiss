package ink.chyk.edelweiss.chat.prompt

import ink.chyk.edelweiss.prompt.PromptRenderer
import ink.chyk.edelweiss.skills.SkillCatalog

/**
 * 渲染主聊天 agent 的系统提示词。
 *
 * 入口模板固定为 `primary-system.peb.md`，[prompts] 按该 chat 的覆盖文件夹（默认 `./prompts`）、
 * classpath `prompts/` 的顺序查找；入口模板用 `{% include "xxx.md" %}` 内联其它文件，被 include 的文件同样走这套顺序。
 * 模板可用的变量：`identityName`、`modelName`、`currentChannel`、
 * `toolChoice`、`tools`（工具名到 `true` 的 map，模板里用 `{% if tools.react_message %}` 判断某个工具是否装配）、
 * `scratchpad`（工作区临时文件目录，已去掉末尾 `/`）、
 * `skillsRoots`（按优先级排列的绝对路径列表）、`skills`（`name` / `description` / `path`）。
 *
 * 仅在装配 agent 时渲染一次：群 ID 与稳定群名写入会话头部 `<meta>`，系统提示词在整个会话生命周期内保持不变。
 */
internal fun renderPrimarySystemPrompt(
    prompts: PromptRenderer,
    identityName: String,
    modelName: String,
    currentChannel: String,
    toolChoice: String,
    tools: List<String>,
    scratchpad: String,
    skillCatalog: SkillCatalog,
): String {
    return prompts.renderVerbatim(
        templateName = PRIMARY_SYSTEM_PROMPT_TEMPLATE,
        variables = mapOf(
            "identityName" to identityName,
            "modelName" to modelName,
            "currentChannel" to currentChannel,
            "toolChoice" to toolChoice,
            "tools" to tools.associateWith { true },
        ) + workspacePromptVariables(scratchpad, skillCatalog),
    )
}

internal fun renderSubagentSystemPrompt(
    prompts: PromptRenderer,
    scratchpad: String,
    skillCatalog: SkillCatalog,
): String = prompts.render("subagent-system.peb.md", workspacePromptVariables(scratchpad, skillCatalog))

private fun workspacePromptVariables(scratchpad: String, catalog: SkillCatalog) = mapOf(
    "scratchpad" to scratchpad.trimEnd('/').ifEmpty { "/" },
    "skillsRoots" to catalog.folders,
    "skills" to catalog.skills.map {
        mapOf("name" to it.name, "description" to it.description, "path" to it.path)
    },
)

private const val PRIMARY_SYSTEM_PROMPT_TEMPLATE = "primary-system.peb.md"
