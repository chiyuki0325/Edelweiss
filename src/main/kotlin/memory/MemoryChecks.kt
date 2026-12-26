package ink.chyk.edelweiss.memory

import ink.chyk.edelweiss.history.HistoryQueryEnvironment
import ink.chyk.edelweiss.runtime.WorkspaceRuntime
import ink.chyk.edelweiss.tools.shellSingleQuote
import kotlin.time.Duration.Companion.seconds
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

internal val messageReference = Regex("""\[#([0-9]+)\]""")

internal suspend fun checkMemoryFiles(
    runtime: WorkspaceRuntime,
    directory: String,
    marker: String,
    diary: String,
    from: Long,
    history: HistoryQueryEnvironment,
): List<String> {
    val dir = shellSingleQuote(directory)
    val changed = runtime.exec(
        "find $dir/diary $dir/lingo -type f -name '*.md' -newer ${shellSingleQuote(marker)} -print0",
        10.seconds,
    )
    check(changed.exitCode == 0 && !changed.outputCapped) {
        "Cannot list changed notes (exit ${changed.exitCode}, truncated=${changed.outputCapped}): ${changed.output}"
    }
    val files = changed.output.split('\u0000').filter { it.isNotEmpty() }.map { it.removePrefix("$directory/") }
    return buildList {
        if (diary !in files) add("Missing or unchanged diary: $diary")
        for (name in files) {
            if (name != diary && !name.startsWith("lingo/")) continue
            val body = runtime.readFile("$directory/$name").decodeToString()
            if (name.startsWith("lingo/")) {
                fragmentedLingoLine(body)?.let { line ->
                    add(
                        "$name 第 ${line} 行附近连续出现短句。请用完整、自然的句子讲清词义和用法。" +
                            "顺便检查词条里有没有流水账。把事情经过留给日记，词条里只留指向原话或整段对话的引用。",
                    )
                }
            }
            val refs = messageReference.findAll(body).mapNotNull { match ->
                val seq = match.groupValues[1].toLongOrNull()
                if (seq == null) add("$name has invalid message seq: ${match.value}")
                seq
            }.toSet()
            if (refs.isEmpty()) {
                add("$name has no message references such as [#123].")
                continue
            }
            val found = history.query(
                "SELECT seq FROM chat_timeline WHERE seq IN (${refs.joinToString()}) " +
                    "AND kind IN ('message', 'message_edited') AND is_deleted = 0",
            ).rows.map { it.first().jsonPrimitive.long }.toSet()
            if (refs != found) add("$name has unknown message seq: ${refs - found}")
            if (name == diary && found.none { it >= from }) add("$diary has no references from this review.")
        }
    }
}
