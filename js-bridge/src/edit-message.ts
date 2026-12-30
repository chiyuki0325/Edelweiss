import { type Api, GrammyError } from 'grammy';
import { RpcError } from './bridge.js';
import type { TelegramMessage } from './types.js';

export async function editOwnMessage(
  api: Pick<Api, 'editMessageText' | 'editMessageCaption'>,
  botId: string,
  chatId: string,
  id: number,
  original: Readonly<TelegramMessage> | undefined,
  replacement: { text: string; rich: boolean; caption: string },
) {
  if (!original || original.chatId !== chatId || original.messageId !== String(id))
    throw new RpcError('UNKNOWN_MESSAGE', `Message ${id} was not found in this chat`);
  if (original.sender?.id !== botId)
    throw new RpcError('NOT_OWN_MESSAGE', `Message ${id} was not sent by this bot`);

  const inline = new Set(original.entities.filter(e => e.type === 'attachment').map(e => e.attachmentIndex));
  const media = original.attachments.find((_, index) => !inline.has(index));
  if (media?.type === 'sticker' || media?.type === 'video_note')
    throw new RpcError('NO_CAPTION', `Message ${id} is a ${media.type} and has no editable caption`);
  try {
    return media
      ? await api.editMessageCaption(chatId, id, { caption: replacement.caption, parse_mode: 'HTML' })
      : replacement.rich
        ? await api.editMessageText(chatId, id, { html: replacement.text })
        : await api.editMessageText(chatId, id, replacement.text, { parse_mode: 'HTML' });
  } catch (error) {
    if (error instanceof GrammyError && error.error_code === 400 && /message is not modified/i.test(error.description))
      return null;
    throw error;
  }
}
