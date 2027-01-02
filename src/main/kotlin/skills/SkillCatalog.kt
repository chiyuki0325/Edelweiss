package ink.chyk.edelweiss.skills

import ink.chyk.edelweiss.runtime.WorkspaceRuntime
import java.util.UUID
import kotlin.time.Duration.Companion.seconds
import org.slf4j.LoggerFactory
import org.yaml.snakeyaml.Yaml

/** 一个 skill 目录的 front matter 摘要；正文不进内存，由模型自己读文件。 */
data class Skill(
    /** 目录名。 */
    val id: String,
    /** front matter 的 `name`，缺省时取目录名。 */
    val name: String,
    val description: String,
    /** `SKILL.md` 在 workspace 里的绝对路径。 */
    val path: String,
)

/**
 * 启动时先安装内置 Skill，再按配置顺序扫描用户目录。
 *
 * [folders] 是 workspace 里的绝对路径，顺序同配置的优先级（扫描失败时原样保留配置值）；
 * [skills] 按目录名排序。用户目录中同名的 Skill 覆盖内置版本。
 */
data class SkillCatalog(
    val folders: List<String>,
    val skills: List<Skill>,
)

private val logger = LoggerFactory.getLogger("ink.chyk.edelweiss.skills.SkillCatalog")
private val frontMatterYaml = ThreadLocal.withInitial { Yaml() }
private val SCAN_TIMEOUT = 30.seconds

/**
 * 按顺序扫描 workspace 里的 skills 根目录，读出每个 `<root>/<id>/SKILL.md` 的 front matter。
 *
 * 只认目录式 skill：单 md 文件不是 skill。根目录不存在或没有任何 skill 时跳过该根目录，不算错误。
 * 同名（front matter 的 `name`，缺省为目录名）的 skill 由靠后的根目录覆盖。
 */
suspend fun scanSkills(runtime: WorkspaceRuntime, folders: List<String>): SkillCatalog {
    val resolvedFolders = mutableListOf<String>()
    val skillsByName = LinkedHashMap<String, Skill>()
    val system = installSystemSkills(runtime)
    for (folder in listOfNotNull(system) + folders) {
        val (root, skills) = scanFolder(runtime, folder)
        resolvedFolders += root
        for (skill in skills) {
            skillsByName[skill.name] = skill
        }
    }
    val skills = skillsByName.values.sortedBy { it.id }
    logger.info("Loaded {} skill(s) from {}", skills.size, resolvedFolders)
    return SkillCatalog(resolvedFolders, skills)
}

/** 扫描单个根目录，返回解析出的绝对路径和其中的 skill。 */
private suspend fun scanFolder(runtime: WorkspaceRuntime, root: String): Pair<String, List<Skill>> {
    val nonce = UUID.randomUUID().toString()
    val result = runtime.exec(scanCommand(root, nonce), SCAN_TIMEOUT)
    if (result.exitCode != 0 || result.outputCapped) {
        logger.info(
            "No skills loaded: scan of '{}' failed (exit={}, timedOut={}, capped={}, output={})",
            root, result.exitCode, result.timedOut, result.outputCapped, result.output.trim(),
        )
        return root to emptyList()
    }

    val lines = result.output.lines()
    val workspaceRoot = lines.firstOrNull()?.trim().orEmpty()
    if (workspaceRoot.isEmpty()) {
        logger.warn("No skills loaded: scan of '{}' printed no working directory", root)
        return root to emptyList()
    }

    // 每段以 `<nonce> <目录名>` 开头，后面跟着 SKILL.md 全文；nonce 让正文里的任何一行都不会被误认成段头。
    val header = "$nonce "
    val segments = mutableListOf<Pair<String, MutableList<String>>>()
    for (line in lines.drop(1)) {
        if (line.startsWith(header)) {
            segments += line.removePrefix(header) to mutableListOf()
        } else {
            segments.lastOrNull()?.second?.add(line)
        }
    }

    val skills = segments
        .mapNotNull { (id, body) -> parseSkill(id, "$workspaceRoot/$id/SKILL.md", body.joinToString("\n")) }
        .sortedBy { it.id }
    return workspaceRoot to skills
}

/**
 * 一条 shell 命令列出所有 skill 并打印各自的 `SKILL.md`。
 *
 * `pwd` 给出 workspace 里的绝对根目录；每个文件后面补一个换行，防止上一个文件没有结尾换行时和下一个段头粘在一起。
 */
private fun scanCommand(root: String, nonce: String): String = buildString {
    append("cd ").append(shellSingleQuote(root)).append(" || exit 1\n")
    append("exec 2>/dev/null\n")
    append("pwd\n")
    append("for dir in */; do\n")
    append("  [ -f \"\$dir/SKILL.md\" ] || continue\n")
    append("  printf '%s %s\\n' ").append(shellSingleQuote(nonce)).append(" \"\${dir%/}\"\n")
    append("  cat \"\$dir/SKILL.md\"\n")
    append("  printf '\\n'\n")
    append("done\n")
}

/** POSIX shell 单引号转义：单引号本身写成 `'\''`，其余字符原样保留。 */
internal fun shellSingleQuote(value: String): String = "'" + value.replace("'", """'\''""") + "'"

/** 解析 `SKILL.md` 的 YAML front matter；不合规时记日志并返回 null。 */
private fun parseSkill(id: String, path: String, text: String): Skill? {
    fun reject(reason: String): Skill? {
        logger.warn("Skipping skill '{}': {} ({})", id, reason, path)
        return null
    }

    val lines = text.lines()
    if (lines.firstOrNull()?.trimEnd() != "---") return reject("missing front matter")
    val closing = lines.drop(1).indexOfFirst { it.trimEnd() == "---" }
    if (closing < 0) return reject("unterminated front matter")

    val fields = try {
        frontMatterYaml.get().load<Any?>(lines.subList(1, closing + 1).joinToString("\n"))
    } catch (error: Exception) {
        return reject("invalid front matter YAML: ${error.message}")
    } as? Map<*, *> ?: return reject("front matter is not a mapping")

    val description = (fields["description"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
        ?: return reject("front matter 'description' is missing or not a non-empty string")
    val name = (fields["name"] as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: id
    return Skill(
        id = id,
        name = name,
        // 目录清单每条占一行，块标量里的换行压成空格
        description = description.replace(Regex("\\s+"), " "),
        path = path,
    )
}
