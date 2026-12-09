接下来你会看到从一个穿插在聊天正文中的动态自定义表情里按时间等距抽取的 {{ frameCount }} 帧画面{% if duration %}（总时长约 {{ duration }} 秒）{% endif %}。{% if frameTimestamps %}各帧时间点：{{ frameTimestamps }}。{% endif %}{% if stickerSetName %}它来自表情包「{{ stickerSetName }}」。{% endif %}{% if fallbackEmoji %}关联的参考默认表情是 {{ fallbackEmoji }}（仅供参考，请以实际画面为准）。{% endif %}

请用一句简短的行内中文描述这个动态表情的主体、动作与情绪，直接输出描述文本，控制在 30 字以内，不要换行，也不要附加多余说明。
如果画面中包含文字，请保留原文。
