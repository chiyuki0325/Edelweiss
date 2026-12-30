import assert from 'node:assert/strict';
import { test } from 'node:test';
import { Api } from 'grammy';
import { editOwnMessage } from '../src/edit-message.js';
import type { TelegramMessage } from '../src/types.js';

const own: TelegramMessage = {
  chatId: '-7', messageId: '42', sender: { id: '1', displayName: 'bot', isBot: true },
  dateMs: 1000, text: 'original', attachments: [], entities: [],
};
const replacement = { text: '<b>corrected</b>', caption: 'caption', rich: false };

test('只允许修改当前聊天里自己发的消息', async () => {
  const api = new Api('test');
  let calls = 0;
  api.config.use(async () => { calls++; throw Error('unexpected edit'); });
  for (const original of [undefined, { ...own, chatId: '-8' }, { ...own, messageId: '41' }])
    await assert.rejects(editOwnMessage(api, '1', '-7', 42, original, replacement), { code: 'UNKNOWN_MESSAGE' });
  await assert.rejects(editOwnMessage(api, '2', '-7', 42, own, replacement), { code: 'NOT_OWN_MESSAGE' });
  assert.equal(calls, 0);
});

test('编辑保留媒体，内嵌图片仍按富文本编辑，重复提交相同内容无需重试', async () => {
  const api = new Api('test');
  const calls: unknown[] = [];
  api.config.use(async (_, method, payload) => {
    calls.push([method, payload]);
    return { ok: false, error_code: 400, description: 'Bad Request: message is not modified' };
  });
  const edit = (original: TelegramMessage, rich = false) =>
    editOwnMessage(api, '1', '-7', 42, original, { ...replacement, rich });
  assert.equal(await edit(own), null);
  await edit({ ...own, attachments: [{ type: 'photo', mediaKey: 'photo:3' }] });
  await edit({ ...own, attachments: [{ type: 'photo', mediaKey: 'photo:3' }],
    entities: [{ type: 'attachment', offset: 0, length: 12, attachmentIndex: 0 }] }, true);
  assert.deepEqual(calls, [
    ['editMessageText', { chat_id: '-7', message_id: 42, text: replacement.text, parse_mode: 'HTML' }],
    ['editMessageCaption', { chat_id: '-7', message_id: 42, caption: 'caption', parse_mode: 'HTML' }],
    ['editMessageText', { chat_id: '-7', message_id: 42, rich_message: { html: replacement.text } }],
  ]);
});
