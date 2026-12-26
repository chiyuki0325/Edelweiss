function assess(messages) {
    // 「但这只能说明经过了使用公网地址的路由器，不能单凭它认定流量经过了公共互联网。」
    // 同一条发言只计一次。再说「单凭追踪还分不清。」才会触发提醒。
    // 「仅凭日志无法判断。查完代码，确认是配置写错了。」末句已有结论，不计入。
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
        return "你最近几次回答都在结尾补充限制条件。只保留影响回答的那部分。例如对方问「追到目标了吗？」，答「还没，追到第 12 跳就停了。」就够了。对方问「流量经过公网了吗？」，再解释「路径里有公网 IP，实际走的网络还看不出来。」";
    }
}
