# Skills 加载与内置 Skill 分发

在会话启动时将随程序打包的 `system-skills.zip` 安装到工作区 `.edelweiss/skills`，再与 `chat.skills.folders` 指定的用户目录合并扫描生成 `SkillCatalog`，供主聊天和子代理的提示词使用。

## 内置 Skill 物化（`SystemSkills`）

构建时 Gradle 的 `bundleSkills` 任务将仓库根目录的 `skills/` 打包为 `system-skills.zip` 放进应用 JAR。会话启动扫描前，`installSystemSkills` 通过 `WorkspaceRuntime` 将其安装到工作区的 `.edelweiss/skills`：

- 拒绝指向符号链接的 `.edelweiss` 或 `.edelweiss/skills`，也拒绝覆盖不含 `.marker` 的非托管目录。
- `.marker` 记录压缩包的 SHA-256 指纹；指纹一致且所有内置文件均存在时直接跳过安装。
- 需要更新时先写入同目录下的临时目录，确认文件齐全并写好 `.marker` 后再原子替换，失败时自动清理临时目录并回滚旧目录。
- 多聊天共用工作区时由进程内锁串行化安装；安装失败记警告日志并继续扫描用户目录，不阻断会话启动。

## 目录扫描与覆盖顺序（`SkillCatalog`）

`scanSkills` 按「内置目录 → `chat.skills.folders`」的顺序扫描各根目录下的 `<id>/SKILL.md`，只解析 front matter 中的 `name`（省略时取目录名）和 `description`，正文由模型按路径自行读取。同名 Skill 以靠后的目录为准，因此用户目录中的同名 Skill 可以覆盖内置版本。配置说明见[用 Skills 扩展领域知识与流程](../../../../docs/customizing-edelweiss.md#4-用-skills-扩展领域知识与流程)。
