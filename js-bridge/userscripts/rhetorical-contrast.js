/**
 * 反复用对比或反转接话。主要针对 DeepSeek V4.1 Flash 1017、Kimi K3.2 Flash。
 * 例句：「哪里是笔误，分明是留的密码本。」「这哪是人偶，这是男大标准出厂皮肤。」
 */
function assess(messages) {
    const patterns = [
        /哪(?:里)?是[^。！？\n]{1,32}?(?:这(?:分明|简直)?是|分明是|简直是)/u,
        /不是[^。！？\n]{1,24}?(?:而是|[，, ]是)/u,
        /与其说[^。！？\n]{1,24}?不如说/u,
        /别人的?[^。！？\n]{1,24}?[，, ](?:你|我|他|她)的?[^。！？\n]{0,12}已经/u,
    ];

    function matches(message) {
        if (message.hasAssignedWork) return false;
        const text = message.text.replace(/「[^」]*」|“[^”]*”|`[^`]*`/gu, "");
        return patterns.some(pattern => pattern.test(text));
    }

    if (messages.length && matches(messages.at(-1)) && messages.filter(matches).length >= 2) {
        return "最近几次接话都用了类似的反转或对比。原帖的笑点可以留给大家体会，有时贴个表情就够了。";
    }
}
