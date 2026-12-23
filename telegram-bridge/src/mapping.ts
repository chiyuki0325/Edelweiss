import { Api } from 'teleproto';
import type { Message, User, Chat } from 'grammy/types';
import { renderBotRichMessage } from './bot-rich-message.js';
import { renderPageBlocks } from './page-blocks.js';
import { partialRichMessage } from './types.js';
import type { TelegramAttachment, TelegramMessage, TelegramUser } from './types.js';

export const botUser = (user: User): TelegramUser => ({
  id: String(user.id),
  displayName: [user.first_name, user.last_name].filter(Boolean).join(' '),
  username: user.username,
  isBot: user.is_bot,
});

export const botChat = (chat: Chat): TelegramUser => ({
  id: String(chat.id),
  displayName: ('title' in chat ? chat.title : [chat.first_name, chat.last_name].filter(Boolean).join(' ')) || String(chat.id),
  username: 'username' in chat ? chat.username : undefined,
  isBot: false,
});

export const fromBot = (message: Message): TelegramMessage => {
  const attachments: TelegramAttachment[] = [];
  const rich = message.rich_message && renderBotRichMessage(message.rich_message);
  const photo = message.photo?.at(-1);
  if (photo) attachments.push({
    type: 'photo', fileId: photo.file_id, fileSize: photo.file_size, width: photo.width, height: photo.height,
    hasSpoiler: message.has_media_spoiler,
  });
  for (const type of ['sticker', 'animation', 'video', 'video_note', 'audio', 'voice', 'document'] as const) {
    const media = message[type];
    if (!media) continue;
    attachments.push({
      type, fileId: media.file_id,
      fileSize: 'file_size' in media ? media.file_size : undefined,
      fileName: 'file_name' in media ? media.file_name : undefined,
      mimeType: 'mime_type' in media ? media.mime_type : undefined,
      width: 'width' in media ? media.width : 'length' in media ? media.length : undefined,
      height: 'height' in media ? media.height : 'length' in media ? media.length : undefined,
      duration: 'duration' in media ? media.duration : undefined,
      stickerSetId: 'set_name' in media ? media.set_name : undefined,
      fallbackEmoji: 'emoji' in media ? media.emoji : undefined,
      hasSpoiler: message.has_media_spoiler,
    });
    break;
  }
  const origin = message.forward_origin;
  const service: TelegramMessage['service'] = message.new_chat_members
    ? { type: 'members_joined', members: message.new_chat_members.map(botUser) }
    : message.left_chat_member
      ? { type: 'member_left', member: botUser(message.left_chat_member) }
      : message.new_chat_title !== undefined
        ? { type: 'chat_renamed', newTitle: message.new_chat_title }
        : message.new_chat_photo ? { type: 'chat_photo_changed' }
          : message.delete_chat_photo ? { type: 'chat_photo_deleted' }
            : message.pinned_message ? { type: 'message_pinned', messageId: String(message.pinned_message.message_id) }
              : undefined;
  const senderBase = message.sender_chat ? botChat(message.sender_chat) : message.from ? botUser(message.from) : undefined;
  const senderTag = message.sender_tag?.trim() || null;
  const sender = senderBase ? { ...senderBase, tag: senderTag } : undefined;
  return {
    chatId: String(message.chat.id), messageId: String(message.message_id),
    dateMs: message.date * 1000, editDateMs: message.edit_date ? message.edit_date * 1000 : undefined,
    text: rich?.text ?? message.text ?? message.caption ?? '',
    sender,
    entities: rich?.entities ?? (message.entities ?? message.caption_entities ?? []).map(entity => ({
      type: entity.type, offset: entity.offset, length: entity.length,
      url: 'url' in entity ? entity.url : undefined,
      language: 'language' in entity ? entity.language : undefined,
      userId: 'user' in entity ? String(entity.user.id) : undefined,
      customEmojiId: 'custom_emoji_id' in entity ? entity.custom_emoji_id : undefined,
    })),
    attachments,
    replyToMessageId: message.reply_to_message ? String(message.reply_to_message.message_id) : undefined,
    replyQuoteText: message.quote?.text,
    forwardInfo: origin ? {
      dateMs: origin.date * 1000,
      fromUserId: origin.type === 'user' ? String(origin.sender_user.id) : undefined,
      fromChatId: origin.type === 'channel' ? String(origin.chat.id)
        : origin.type === 'chat' ? String(origin.sender_chat.id) : undefined,
      senderName: origin.type === 'hidden_user' ? origin.sender_user_name : undefined,
    } : undefined,
    isAssociatedChannelPost: message.is_automatic_forward ?? false,
    service,
  };
};

export const peerId = (peer: Api.TypePeer): string => {
  if (peer instanceof Api.PeerChannel) return `-100${peer.channelId}`;
  if (peer instanceof Api.PeerChat) return `-${peer.chatId}`;
  return peer.userId.toString();
};

export const gramUser = (entity: unknown): TelegramUser | undefined => {
  if (entity instanceof Api.User) return {
    id: entity.id.toString(),
    displayName: [entity.firstName, entity.lastName].filter(Boolean).join(' ') || entity.id.toString(),
    username: entity.username, isBot: entity.bot ?? false,
  };
  if (entity instanceof Api.Channel || entity instanceof Api.Chat) return {
    id: entity instanceof Api.Channel ? `-100${entity.id}` : `-${entity.id}`,
    displayName: entity.title, isBot: false,
  };
  return undefined;
};

const entityTypes: Record<string, string> = {
  MessageEntityBold: 'bold', MessageEntityItalic: 'italic', MessageEntityCode: 'code',
  MessageEntityPre: 'pre', MessageEntityTextUrl: 'text_link', MessageEntityUrl: 'url',
  MessageEntityMention: 'mention', MessageEntityMentionName: 'text_mention',
  MessageEntityBotCommand: 'bot_command',
  MessageEntityUnderline: 'underline', MessageEntityStrike: 'strikethrough',
  MessageEntitySpoiler: 'spoiler', MessageEntityCustomEmoji: 'custom_emoji',
  MessageEntityBlockquote: 'blockquote',
};

const gramSender = async (message: Api.Message | Api.MessageService): Promise<TelegramUser | undefined> => {
  let sender = gramUser(message.sender);
  if (!sender) {
    try { sender = gramUser(await message.getSender()); } catch {}
  }
  if (!sender && message.fromId) sender = {
    id: peerId(message.fromId), displayName: peerId(message.fromId), isBot: false,
  };
  return sender;
};

export const gramLinkPreview = (page: Api.WebPage): TelegramMessage['linkPreview'] => ({
  url: page.url, displayUrl: page.displayUrl, siteName: page.siteName,
  title: page.title, description: page.description, kind: page.type,
});

export const fromGram = async (message: Api.Message): Promise<TelegramMessage> => {
  if (message.richMessage?.part) {
    try {
      await message.fetchRichMessage();
    } catch {
      process.stderr.write(`Failed to fetch full rich message ${peerId(message.peerId)}/${message.id}\n`);
    }
  }
  const rich = message.richMessage && renderPageBlocks(message.richMessage);
  const partial = message.richMessage?.part;
  const text = rich?.text || message.message || '';
  const sender = await gramSender(message);
  const attachments: TelegramAttachment[] = [];
  const media = message.media;
  if (media instanceof Api.MessageMediaPhoto && media.photo instanceof Api.Photo) {
    const sizes = media.photo.sizes.filter((size): size is Api.PhotoSize => size instanceof Api.PhotoSize);
    const largest = sizes.toSorted((left, right) => right.w * right.h - left.w * left.h)[0];
    attachments.push({ type: 'photo', fileSize: largest?.size, width: largest?.w, height: largest?.h, hasSpoiler: media.spoiler });
  }
  if (media instanceof Api.MessageMediaDocument && media.document instanceof Api.Document) {
    const document = media.document;
    const video = document.attributes.find((attribute): attribute is Api.DocumentAttributeVideo =>
      attribute instanceof Api.DocumentAttributeVideo);
    const audio = document.attributes.find((attribute): attribute is Api.DocumentAttributeAudio =>
      attribute instanceof Api.DocumentAttributeAudio);
    const sticker = document.attributes.find((attribute): attribute is Api.DocumentAttributeSticker =>
      attribute instanceof Api.DocumentAttributeSticker);
    const filename = document.attributes.find((attribute): attribute is Api.DocumentAttributeFilename =>
      attribute instanceof Api.DocumentAttributeFilename);
    const animated = document.attributes.some(attribute => attribute instanceof Api.DocumentAttributeAnimated);
    attachments.push({
      type: sticker ? 'sticker' : video?.roundMessage ? 'video_note' : animated ? 'animation'
        : video ? 'video' : audio?.voice ? 'voice' : audio ? 'audio' : 'document',
      fileSize: Number(document.size),
      mimeType: document.mimeType, fileName: filename?.fileName,
      width: video?.w, height: video?.h, duration: video?.duration ?? audio?.duration,
      stickerSetId: sticker?.stickerset instanceof Api.InputStickerSetShortName ? sticker.stickerset.shortName : undefined,
      fallbackEmoji: sticker?.alt || undefined,
      hasSpoiler: media.spoiler,
    });
  }
  const forward = message.fwdFrom;
  const reply = message.replyTo instanceof Api.MessageReplyHeader ? message.replyTo : undefined;
  const webpage = media instanceof Api.MessageMediaWebPage && media.webpage instanceof Api.WebPage
    ? media.webpage : undefined;
  return {
    chatId: peerId(message.peerId), messageId: String(message.id),
    dateMs: message.date * 1000, editDateMs: message.editDate ? message.editDate * 1000 : undefined,
    text: partial ? `${text}\n\n[Incomplete rich message]` : text,
    [partialRichMessage]: partial,
    sender, attachments,
    entities: rich?.entities ?? (message.entities ?? []).map(entity => ({
      type: entityTypes[entity.className] ?? 'unknown', offset: entity.offset, length: entity.length,
      url: entity instanceof Api.MessageEntityTextUrl ? entity.url : undefined,
      language: entity instanceof Api.MessageEntityPre ? entity.language : undefined,
      userId: entity instanceof Api.MessageEntityMentionName ? entity.userId.toString() : undefined,
      customEmojiId: entity instanceof Api.MessageEntityCustomEmoji ? entity.documentId.toString() : undefined,
    })),
    replyToMessageId: reply?.replyToMsgId ? String(reply.replyToMsgId) : undefined,
    replyQuoteText: reply?.quoteText,
    forwardInfo: forward ? {
      dateMs: forward.date * 1000, senderName: forward.fromName,
      fromUserId: forward.fromId instanceof Api.PeerUser ? peerId(forward.fromId) : undefined,
      fromChatId: forward.fromId && !(forward.fromId instanceof Api.PeerUser) ? peerId(forward.fromId) : undefined,
    } : undefined,
    linkPreview: webpage ? gramLinkPreview(webpage) : undefined,
  };
};

/**
 * UserBot 独有的服务消息。Bot API 的服务消息由 [fromBot] 覆盖，这里处理 MTProto 的 `MessageService`：
 * 只映射统一模型已有的动作，其余动作返回 null，由调用方丢弃。
 */
export const fromGramService = async (message: Api.MessageService): Promise<TelegramMessage | null> => {
  const action = message.action;
  const actionEntities: unknown[] = message.actionEntities ?? [];
  const actionUser = (id: { toString(): string }, index: number): TelegramUser =>
    gramUser(actionEntities[index]) ?? { id: id.toString(), displayName: id.toString(), isBot: false };
  const base = {
    chatId: peerId(message.peerId), messageId: String(message.id), dateMs: message.date * 1000,
    text: '', sender: await gramSender(message), entities: [], attachments: [],
  };

  if (action instanceof Api.MessageActionChatAddUser
    || action instanceof Api.MessageActionChatJoinedByLink
    || action instanceof Api.MessageActionChatJoinedByRequest) {
    const members = action instanceof Api.MessageActionChatAddUser
      ? action.users.map((userId, index) => actionUser(userId, index))
      : base.sender ? [base.sender] : [];
    return members.length > 0 ? { ...base, service: { type: 'members_joined', members } } : null;
  }
  if (action instanceof Api.MessageActionChatDeleteUser)
    return { ...base, service: { type: 'member_left', member: actionUser(action.userId, 0) } };
  if (action instanceof Api.MessageActionChatEditTitle)
    return { ...base, service: { type: 'chat_renamed', newTitle: action.title } };
  if (action instanceof Api.MessageActionChatEditPhoto)
    return { ...base, service: { type: 'chat_photo_changed' } };
  if (action instanceof Api.MessageActionChatDeletePhoto)
    return { ...base, service: { type: 'chat_photo_deleted' } };
  if (action instanceof Api.MessageActionPinMessage) {
    const replyTo = message.replyTo instanceof Api.MessageReplyHeader ? message.replyTo : undefined;
    return replyTo?.replyToMsgId
      ? { ...base, service: { type: 'message_pinned', messageId: String(replyTo.replyToMsgId) } }
      : null;
  }
  return null;
};
