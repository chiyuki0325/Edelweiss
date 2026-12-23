export interface TelegramUser {
  id: string;
  displayName: string;
  isBot: boolean;
  username?: string;
  /** `string`: 有头衔；`null`: 明确无头衔；`undefined`（缺键）: 未观测。 */
  tag?: string | null;
  /** `'owner' | 'admin'`: 群管理员身份；`null`: 明确为普通成员；`undefined`（缺键）: 未观测。 */
  role?: string | null;
}

export interface TelegramEntity {
  type: string;
  offset: number;
  length: number;
  url?: string;
  language?: string;
  userId?: string;
  customEmojiId?: string;
  attachmentIndex?: number;
}

export interface TelegramAttachment {
  type: 'photo' | 'sticker' | 'animation' | 'video' | 'video_note' | 'audio' | 'voice' | 'document';
  fileId?: string;
  mediaKey?: string;
  fileSize?: number;
  fileName?: string;
  mimeType?: string;
  width?: number;
  height?: number;
  duration?: number;
  stickerSetId?: string;
  stickerSetName?: string;
  fallbackEmoji?: string;
  hasSpoiler?: boolean;
}

// 只供 bridge 判断晚到的完整正文能否补齐首条事件，JSON 序列化时省略。
export const partialRichMessage = Symbol('partialRichMessage');

export interface TelegramMessage {
  [partialRichMessage]?: boolean;
  chatId: string;
  messageId: string;
  dateMs: number;
  editDateMs?: number;
  text: string;
  sender?: TelegramUser;
  entities: TelegramEntity[];
  attachments: TelegramAttachment[];
  replyToMessageId?: string;
  replyQuoteText?: string;
  forwardInfo?: {
    fromUserId?: string;
    fromChatId?: string;
    senderName?: string;
    dateMs: number;
  };
  linkPreview?: {
    url: string;
    displayUrl?: string;
    siteName?: string;
    title?: string;
    description?: string;
    kind?: string;
  };
  service?: {
    type: string;
    members?: TelegramUser[];
    member?: TelegramUser;
    newTitle?: string;
    messageId?: string;
  };
  isMyself?: boolean;
  isSelfSent?: boolean;
  isAssociatedChannelPost?: boolean;
}

export interface BridgeEvent {
  type: 'event';
  name: string;
  data: unknown;
}

export interface TelegramTyping {
  chatId: string;
  userId: string;
}
