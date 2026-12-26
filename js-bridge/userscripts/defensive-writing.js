/**
 * 防御性写作。主要针对 GPT-6 至 GPT-6.2 全系。
 * 例句：「但这不能代表我一定能训成，也不能判断成品不会误杀正常句子。」
 * 「可能是私网路由被通告，也可能是走了默认路由，单凭追踪还分不清。」
 */
function assess(messages) {
    const patterns = [
        /(?:但是?|不过|然而|这|并)(?:这|也|并|还|仍){0,3}不能?(?:代表|意味着|等于|证明|说明)/u,
        /(?:但是?|不过|这|还|仍)(?:这|也|并|还|仍){0,2}(?:不能|无法|不足以)(?:据此)?(?:判断|确定|断定|认定|推断|得出|排除|保证)/u,
        /(?:仅凭|单凭|光凭|只凭).{0,32}(?:不能|无法|不足以|看不出|分不清|判断不了)/u,
        /(?:不能|无法)(?:单凭|仅凭|光凭).{1,32}(?:认定|断定|判断|得出|证明)|这也?只能说明/u,
        /还(?:需要|得|要)结合.{1,32}(?:判断|确定|分析|评估)|具体还(?:要|得|需)看/u,
    ];

    function hasCaveat(message) {
        if (message.hasAssignedWork) return false;
        const text = message.text
            .replace(/^\s*>.*$/gmu, "")
            .replace(/「[^」]*」|“[^”]*”|"[^"]*"|`[^`]*`/gu, "")
            .trimEnd();
        if (/[？?]$/u.test(text)) return false;
        const last = text.replace(/[。！!…]+$/u, "").split(/[。！？!?\n]/u).at(-1).slice(-120);
        return patterns.some(pattern => pattern.test(last));
    }

    if (messages.length && hasCaveat(messages.at(-1)) && messages.filter(hasCaveat).length >= 2) {
        return "你最近几次回答都在结尾补充限制条件。留意对方实际问了什么，保留影响结论的条件，没必要提前回应对方没提出的反驳。";
    }
}
