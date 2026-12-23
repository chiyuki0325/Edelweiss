import assert from 'node:assert/strict';
import { test } from 'node:test';
import { Api, extensions, helpers } from 'teleproto';
import { fromBot, fromGram } from '../src/mapping.js';
import { TelegramIngress } from '../src/ingress.js';

const plain = (text: string) => new Api.TextPlain({ text });
const formula = String.raw`\frac{x_1}{2}`;
const telegram = (blocks: Api.TypePageBlock[], part = false) => Object.assign(new Api.Message({
  id: 42, date: 1, peerId: new Api.PeerChat({ chatId: helpers.returnBigInt(7) }), message: 'fallback',
}), {
  richMessage: new Api.RichMessage({ blocks, part, photos: [], documents: [] }),
});

test('两路收到同一张表和公式时，正文与实体一致，编辑只发布一次', async () => {
  const cell = { align: 'left', valign: 'middle' } as const;
  const bot = fromBot({
    message_id: 42, chat: { id: -7, type: 'group', title: 'test' }, date: 1,
    rich_message: { blocks: [
      { type: 'table', cells: [
        [{ ...cell, text: '👋 | A', is_header: true }, { ...cell, text: 'B', is_header: true }],
        [{ ...cell, text: { type: 'mention', username: 'test_user', text: '@test_user' } },
          { ...cell, text: { type: 'mathematical_expression', expression: formula } }],
      ] },
      { type: 'mathematical_expression', expression: formula },
    ] },
  });
  const gram = await fromGram(telegram([
    new Api.PageBlockTable({ title: new Api.TextEmpty(), rows: [
      new Api.PageTableRow({ cells: ['👋 | A', 'B'].map(text =>
        new Api.PageTableCell({ header: true, text: plain(text) })) }),
      new Api.PageTableRow({ cells: [
        new Api.PageTableCell({ text: new Api.TextMention({ text: plain('@test_user') }) }),
        new Api.PageTableCell({ text: new Api.TextMath({ source: formula }) }),
      ] }),
    ] }),
    new Api.PageBlockMath({ source: formula }),
  ]));
  assert.equal(bot.text, `| 👋 \\| A | B |\n| --- | --- |\n| @test_user | $${formula}$ |\n\n$$\n${formula}\n$$`);
  assert.equal(gram.text, bot.text);
  assert.deepEqual(bot.entities, [{ type: 'mention', offset: bot.text.indexOf('@'), length: 10 }]);
  assert.deepEqual(gram.entities, bot.entities);
  const events: string[] = [];
  const ingress = new TelegramIngress(event => events.push(event.name), new Set(['-7']), '1');
  ingress.edit(bot, { source: 'bot' });
  ingress.edit(gram, { source: 'userbot' });
  assert.deepEqual(events, ['edit']);
});

test('补全失败后允许另一路补齐正文，迟到的片段不能覆盖完整内容', async () => {
  const message = telegram([new Api.PageBlockParagraph({ text: plain('part') })], true);
  message.fetchRichMessage = async () => { throw new Error('offline'); };
  const partial = await fromGram(message);
  assert.match(partial.text, /part.*Incomplete/s);
  const full = fromBot({
    message_id: 42, chat: { id: -7, type: 'group', title: 'test' }, date: 1,
    rich_message: { blocks: [{ type: 'paragraph', text: 'part two' }] },
  });
  const texts: string[] = [];
  const ingress = new TelegramIngress(event => texts.push((event.data as typeof full).text), new Set(['-7']), '1');
  ingress.message(partial, 'userbot');
  ingress.message(full, 'bot');
  ingress.edit(partial, { source: 'userbot' });
  assert.deepEqual(texts, [partial.text, 'part two']);
});

test('MTProto 解码后的合并单元格保留跨度，跳过被覆盖的位置', async () => {
  const message = telegram([new Api.PageBlockTable({
    title: new Api.TextEmpty(),
    rows: [new Api.PageTableRow({ cells: [
      new Api.PageTableCell({ header: true, colspan: 2, text: plain('A') }),
      new Api.PageTableCell({}),
    ] })],
  })]);
  const decoded = new extensions.BinaryReader(message.getBytes()).tgReadObject();
  assert.equal((await fromGram(decoded)).text, '<table>\n<tr><th colspan="2">A</th></tr>\n</table>');
});
