图中是聊天正文里动态自定义表情的 {{ frameCount }} 帧{% if duration %}（约 {{ duration }} 秒）{% endif %}。{% if frameCount > 1 %}按播放顺序从左到右、从上到下排列，忽略末行空白格。{% endif %}{% if frameTimestamps %}各帧时间：{{ frameTimestamps }}。{% endif %}{% if stickerSetName %}来自「{{ stickerSetName }}」。{% endif %}{% if fallbackEmoji %}参考表情：{{ fallbackEmoji }}（以实际画面为准）。{% endif %}

用一句简短中文直接描述其动作或情绪，30 字以内，单行输出，不要多余说明。
如有文字，保留原文。
