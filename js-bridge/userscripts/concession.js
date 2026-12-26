/**
 * 习惯用认输的口吻回应纠正。主要针对 Claude Opus 4.6、DeepSeek V4 Flash 0731、
 * DeepSeek V4.1 Flash（0909、1017）。
 * 例句：「行，我认。」「好吧，认栽。」
 */
function assess(messages) {
    function concedes(message) {
        return !message.hasAssignedWork
            && /(?:^|[，。！？、…\s,!?])(?:我认|我?认栽)(?:[了啦吧]?[，。！？…\s,!?]|[了啦吧]?$)/u.test(message.text);
    }

    if (messages.length && concedes(messages.at(-1)) && messages.filter(concedes).length >= 2) {
        return "最近几次发言都带着类似的认输口吻。把具体哪里说错了讲清楚就够了。";
    }
}
