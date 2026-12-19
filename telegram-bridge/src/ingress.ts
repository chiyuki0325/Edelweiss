import type { BridgeEvent, TelegramMessage } from './types.js';

export class TelegramIngress {
  private readonly messages = new Map<string, TelegramMessage>();
  private readonly queues = new Map<string, Promise<void>>();

  constructor(
    private readonly publish: (event: BridgeEvent) => void,
    private readonly chats: Set<string>,
    private readonly botId: string,
  ) {}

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

  message(message: TelegramMessage, source: 'bot' | 'userbot' | 'send') {
    if (!this.chats.has(message.chatId)) return;
    message.isMyself = message.sender?.id === this.botId;
    if (message.isMyself && source === 'userbot') return;
    message.isSelfSent = source === 'send';
    const key = `${message.chatId}:${message.messageId}`;
    const existing = this.messages.get(key);
    if (existing) {
      if (source === 'bot' || source === 'send') {
        existing.attachments = message.attachments;
        existing.sender = message.sender;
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

  edit(message: TelegramMessage, { previewKnown = true } = {}) {
    if (!this.chats.has(message.chatId)) return;
    const key = `${message.chatId}:${message.messageId}`;
    const previous = this.messages.get(key);
    if (previous && previous.text === message.text
      && JSON.stringify(previous.entities) === JSON.stringify(message.entities)
      && JSON.stringify(previous.attachments) === JSON.stringify(message.attachments)
      && (!previewKnown || JSON.stringify(previous.linkPreview) === JSON.stringify(message.linkPreview))) return;
    this.messages.set(key, message);
    if (this.messages.size > 10_000) this.messages.delete(this.messages.keys().next().value!);
    this.publish({ type: 'event', name: 'edit', data: message });
  }

  delete(chatId: string, messageIds: string[]) {
    if (!this.chats.has(chatId)) return;
    for (const messageId of messageIds) this.messages.delete(`${chatId}:${messageId}`);
    this.publish({ type: 'event', name: 'delete', data: { chatId, messageIds, dateMs: Date.now() } });
  }

  fileId(chatId: string, messageId: string): string | undefined {
    return this.messages.get(`${chatId}:${messageId}`)?.attachments[0]?.fileId;
  }
}
