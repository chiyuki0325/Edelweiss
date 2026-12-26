import type { BridgeEvent } from './bridge.js';
import { partialRichMessage } from './types.js';
import type { TelegramAttachment, TelegramMessage } from './types.js';

// 两个入口给出的尺寸、下载凭据可能不同，富消息按正文中媒体的身份与顺序判重。
const sameAttachments = (before: TelegramAttachment[], after: TelegramAttachment[]) =>
  before.length === after.length && before.every((item, i) => {
    const other = after[i]!;
    return item.mediaKey
      ? item.mediaKey === other.mediaKey && !!item.hasSpoiler === !!other.hasSpoiler
      : JSON.stringify(item) === JSON.stringify(other);
  });

export class TelegramIngress {
  private readonly messages = new Map<string, TelegramMessage>();
  private readonly queues = new Map<string, Promise<void>>();
  /** Bot API 的 `sender_tag` 为准（`string | null`）；userbot 路径缺此字段时有记录才回填，否则保持 `undefined`（缺键表示未观测）。 */
  private readonly knownTags = new Map<string, string | null>();

  constructor(
    private readonly publish: (event: BridgeEvent) => void,
    private readonly chats: Set<string>,
    private readonly botId: string,
  ) {}

  hasKnownTag(chatId: string, userId: string): boolean {
    return this.knownTags.has(`${chatId}:${userId}`);
  }

  enqueue(chatId: string, task: () => Promise<void>): Promise<void> {
    if (!this.chats.has(chatId)) return Promise.resolve();
    const next = (this.queues.get(chatId) ?? Promise.resolve()).then(task);
    const settled = next.catch(() => {
      process.stderr.write('Telegram ingress operation failed\n');
    });
    this.queues.set(chatId, settled);
    void settled.then(() => {
      if (this.queues.get(chatId) === settled) this.queues.delete(chatId);
    });
    return next;
  }

  private syncTag(message: TelegramMessage, source: 'bot' | 'userbot' | 'send') {
    const sender = message.sender;
    if (!sender) return;
    const userKey = `${message.chatId}:${sender.id}`;
    if (source === 'bot') {
      const tag = sender.tag?.trim() || null;
      this.knownTags.delete(userKey);
      this.knownTags.set(userKey, tag);
      if (this.knownTags.size > 10_000) this.knownTags.delete(this.knownTags.keys().next().value!);
      message.sender = { ...sender, tag };
    } else if (source === 'userbot' && sender.tag === undefined && this.knownTags.has(userKey)) {
      message.sender = { ...sender, tag: this.knownTags.get(userKey)! };
    }
  }

  message(message: TelegramMessage, source: 'bot' | 'userbot' | 'send') {
    if (!this.chats.has(message.chatId)) return;
    this.syncTag(message, source);
    message.isMyself = message.sender?.id === this.botId;
    if (message.isMyself && source === 'userbot') return;
    message.isSelfSent = source === 'send';
    const key = `${message.chatId}:${message.messageId}`;
    const existing = this.messages.get(key);
    if (existing) {
      if ((source === 'bot' || source === 'send') && (message.editDateMs ?? 0) >= (existing.editDateMs ?? 0)) {
        existing.attachments = message.attachments;
        existing.sender = message.sender;
      }
      if (existing[partialRichMessage] && !message[partialRichMessage]
        && (message.editDateMs ?? 0) >= (existing.editDateMs ?? 0)) {
        this.edit(message);
        return;
      }
      if (message.linkPreview) this.completeLinkPreview(message);
      return;
    }
    this.messages.set(key, message);
    if (this.messages.size > 10_000) this.messages.delete(this.messages.keys().next().value!);
    this.publish({ type: 'event', name: 'message', data: message });
  }

  previewTarget(message: TelegramMessage): Readonly<TelegramMessage> | undefined {
    const existing = this.messages.get(`${message.chatId}:${message.messageId}`);
    if (!existing || existing.isMyself || existing.linkPreview || existing.text !== message.text
      || (existing.editDateMs ?? 0) > (message.editDateMs ?? 0)) return;
    return existing;
  }

  completeLinkPreview(message: TelegramMessage) {
    const existing = this.previewTarget(message);
    if (!existing || !message.linkPreview) return;
    this.edit({ ...existing, linkPreview: message.linkPreview });
  }

  edit(
    message: TelegramMessage,
    { previewKnown = true, source }: { previewKnown?: boolean; source?: 'bot' | 'userbot' } = {},
  ) {
    if (!this.chats.has(message.chatId)) return;
    if (source) this.syncTag(message, source);
    const key = `${message.chatId}:${message.messageId}`;
    const previous = this.messages.get(key);
    if (previous?.editDateMs && message.editDateMs && message.editDateMs < previous.editDateMs) return;
    if (previous && !previous[partialRichMessage] && message[partialRichMessage]
      && (message.editDateMs ?? 0) <= (previous.editDateMs ?? 0)) return;
    if (previous && previous.text === message.text
      && JSON.stringify(previous.entities) === JSON.stringify(message.entities)
      && sameAttachments(previous.attachments, message.attachments)
      && (!previewKnown || JSON.stringify(previous.linkPreview) === JSON.stringify(message.linkPreview))) {
      if (source === 'bot') previous.attachments = message.attachments;
      return;
    }
    this.messages.set(key, message);
    if (this.messages.size > 10_000) this.messages.delete(this.messages.keys().next().value!);
    this.publish({ type: 'event', name: 'edit', data: message });
  }

  delete(chatId: string, messageIds: string[]) {
    if (!this.chats.has(chatId)) return;
    for (const messageId of messageIds) this.messages.delete(`${chatId}:${messageId}`);
    this.publish({ type: 'event', name: 'delete', data: { chatId, messageIds, dateMs: Date.now() } });
  }

  cachedMessage(chatId: string, messageId: string): Readonly<TelegramMessage> | undefined {
    return this.messages.get(`${chatId}:${messageId}`);
  }

  fileId(chatId: string, messageId: string, mediaKey?: string): string | undefined {
    const message = this.cachedMessage(chatId, messageId);
    return message?.attachments.find(item => item.mediaKey === mediaKey)?.fileId;
  }
}
