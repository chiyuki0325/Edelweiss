function assess(messages) {
    function concedes(message) {
        return !message.hasAssignedWork
            && /(?:^|[，。！？、…\s,!?])(?:我认|我?认栽)(?:[了啦吧]?[，。！？…\s,!?]|[了啦吧]?$)/u.test(message.text);
    }

    if (messages.length && concedes(messages.at(-1)) && messages.filter(concedes).length >= 2) {
        return "最近几次发言都带着类似的认输口吻。把具体哪里说错了讲清楚就够了。";
    }
}
