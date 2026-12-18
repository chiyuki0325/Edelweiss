export interface TelegramUser {
  id: string;
  displayName: string;
  isBot: boolean;
  username?: string;
}

export interface TelegramEntity {
  type: string;
  offset: number;
  length: number;
  url?: string;
  language?: string;
  userId?: string;
  customEmojiId?: string;
}

export interface TelegramAttachment {
  type: 'photo' | 'sticker' | 'animation' | 'video' | 'video_note' | 'audio' | 'voice' | 'document';
  fileId?: string;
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

export interface TelegramMessage {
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
