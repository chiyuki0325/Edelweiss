/**
 * 习惯性附和。主要针对 DeepSeek V4 Flash。
 * 例句：「确实。」「那确实难受，整整一周都被拴住了。」
 */
function assess(messages) {
    function agrees(message) {
        if (message.hasAssignedWork || message.hasAttachments) return false;
        const text = message.text.trim();
        return text.length <= 32 && /^(?:嗯|啊|唔)?[，, ]*(?:那?确实|还真是|你说得对|有道理|也是[啊呀呢吧，。！\s])/u.test(text);
    }

    if (messages.length && agrees(messages.at(-1)) && messages.filter(agrees).length >= 2) {
        return "最近有几次短回复都从赞同对方开始。如果只是想让对方知道你也这么想，贴个表情就够了。";
    }
}
