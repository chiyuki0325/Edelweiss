这是一个穿插在聊天正文中的静态自定义表情。{% if stickerSetName %}它来自表情包「{{ stickerSetName }}」。{% endif %}{% if fallbackEmoji %}关联的参考默认表情是 {{ fallbackEmoji }}（仅供参考，请以实际画面为准）。{% endif %}

请用一句简短的行内中文描述这个表情的内容、神态或情绪，直接输出描述文本，控制在 30 字以内，不要换行，也不要附加多余说明。
如果画面中包含文字，请保留原文。
