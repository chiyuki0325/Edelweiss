/**
 * 给不同话题套上相同的收尾。
 * 例句：「姜圣板书的含金量还在上升。」「这下老任法务部的含金量还在上升。」
 */
function assess(messages) {
    function ending(message) {
        if (message.hasAssignedWork) return "";
        return message.text.trim().replace(/[。！!？?~～…]+$/u, "");
    }

    const latest = messages.length && ending(messages.at(-1));
    if (!latest) return;
    const phrase = latest.match(/(?:含金量[又还]?在上升|属于是|就完事了)$/u)?.[0];
    const tail = phrase ?? latest.match(/[\p{Script=Han}]{5}$/u)?.[0];
    if (!tail) return;
    const variations = new Set(messages.map(ending).filter(text => text.endsWith(tail)));
    if (variations.size >= (phrase ? 2 : 3)) {
        return "你最近几次发言有很相似的收尾。想说的内容讲完就可以停了，留点余味也很好。";
    }
}
