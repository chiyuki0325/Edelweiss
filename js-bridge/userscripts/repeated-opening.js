/**
 * 不同话题反复用同一句话开场。
 * 例句：「好家伙，这也能跑。」「好家伙，已经有移植版了。」
 */
function assess(messages) {
    const familiar = /^(好家伙|有一说一|你还真别说|你别说|笑死|绷不住)/u;
    function opening(message) {
        if (message.hasAssignedWork) return;
        const text = message.text.trim();
        return text.match(familiar)?.[1]
            ?? text.match(/^([\p{Script=Han}]{2,6})(?:[，,！!…\s]|$)/u)?.[1];
    }

    const latest = messages.length && opening(messages.at(-1));
    if (!latest) return;
    const count = messages.filter(m => opening(m) === latest).length;
    if (count >= (familiar.test(latest) ? 2 : 3)) {
        return "最近几次开场很相似。留意自己是不是习惯性地给每条分享配一句评论，看到有趣的内容也可以只是看看。";
    }
}
