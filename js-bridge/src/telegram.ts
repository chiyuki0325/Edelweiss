import { readFile } from 'node:fs/promises';
import { setTimeout as delay } from 'node:timers/promises';
import { Bot, GrammyError, InputFile } from 'grammy';
import type { Message as BotMessage, ReactionType, ReactionTypeEmoji } from 'grammy/types';
import { Api, TelegramClient } from 'teleproto';
import { Raw, DeletedMessage } from 'teleproto/events';
import { StringSession } from 'teleproto/sessions';
import { type Dispatch, type Publish, RpcError } from './bridge.js';
import { requiredEnv } from './config.js';
import { chatIdsFromEnv, userbotConfig } from './telegram-config.js';
import { downloadInstantViewPhoto, fetchInstantView } from './instant-view.js';
import { mediaByKey } from './media.js';
import { editOwnMessage } from './edit-message.js';
import { TelegramIngress } from './ingress.js';
import {
  botChat, botUser, fromBot as mapFromBot, fromGram as mapFromGram, fromGramService, gramLinkPreview, gramUser, peerId,
} from './mapping.js';
import { TelegramReactions, type ReactionActor } from './reactions.js';
import { createTypingPollManager } from './typing-poll.js';
import type { TelegramMessage, TelegramUser } from './types.js';

export async function createTelegram() {
  let session: { publish: Publish; onStopped: () => void } | undefined;
  const publish: Publish = event => session?.publish(event);

  const chats = chatIdsFromEnv();
  const bot = new Bot(requiredEnv('TELEGRAM_BOT_TOKEN'));
  const redactBotTokenText = (text: string): string => text.replaceAll(bot.token, '[REDACTED]');
  const redactBotToken = (value: unknown): unknown => {
    if (typeof value === 'string') return redactBotTokenText(value);
    if (Array.isArray(value)) return value.map(redactBotToken);
    if (value !== null && typeof value === 'object') {
      return Object.fromEntries(Object.entries(value).map(([key, child]) => [key, redactBotToken(child)]));
    }
    return value;
  };
  const config = userbotConfig();
  const sessionText = (await readFile(config.sessionFile, 'utf8')).trim();

  const stringParam = (params: Record<string, unknown>, name: string): string => {
    const value = params[name];
    if (typeof value !== 'string' || !value) throw new RpcError('BAD_REQUEST', `Missing ${name}`);
    return value;
  };
  const messageId = (value: unknown): number => {
    if (typeof value !== 'string' || !/^\d+$/.test(value)
      || !Number.isSafeInteger(Number(value)) || Number(value) <= 0) {
      throw new RpcError('BAD_REQUEST', 'Invalid message ID');
    }
    return Number(value);
  };
  const chatParam = (params: Record<string, unknown>): string => {
    const chatId = stringParam(params, 'chatId');
    if (!chats.has(chatId)) throw new RpcError('CHAT_NOT_ALLOWED', 'Chat is not configured');
    return chatId;
  };
  const requireSharedChat = (chatId: string) => {
    if (!chatId.startsWith('-'))
      throw new RpcError('UNSUPPORTED_CHAT', 'UserBot queries are only available for groups and channels');
  };

  // UserBot 的可用反应列表很少变化，用 Telegram 提供的 hash 让 GetAvailableReactions 在未变化时返回
  // AvailableReactionsNotModified，避免每次查询都重新传输整份列表。
  let availableReactionsHash = 0;
  let globalReactionEmojis: string[] = [];

  const isPlainReaction = (reaction: Api.TypeAvailableReaction): reaction is Api.AvailableReaction =>
    reaction instanceof Api.AvailableReaction && !reaction.inactive && !reaction.premium;

  const refreshGlobalReactionEmojis = async (): Promise<string[]> => {
    const result = await userbot.invoke(new Api.messages.GetAvailableReactions({ hash: availableReactionsHash }));
    if (result instanceof Api.messages.AvailableReactionsNotModified) return globalReactionEmojis;
    if (result instanceof Api.messages.AvailableReactions) {
      availableReactionsHash = result.hash;
      globalReactionEmojis = [...new Set(result.reactions.filter(isPlainReaction).map(reaction => reaction.reaction))];
    }
    return globalReactionEmojis;
  };

  const reactionEmoji = (reaction: Api.TypeReaction): string | undefined =>
    reaction instanceof Api.ReactionEmoji ? reaction.emoticon : undefined;

  const resolveChatReactionEmojis = (
    availableReactions: Api.TypeChatReactions | undefined,
    globalEmojis: string[],
  ): string[] => {
    if (!availableReactions || availableReactions instanceof Api.ChatReactionsAll) return globalEmojis;
    if (availableReactions instanceof Api.ChatReactionsNone) return [];
    if (availableReactions instanceof Api.ChatReactionsSome) {
      const allowed = new Set(availableReactions.reactions.flatMap(reaction => {
        const emoji = reactionEmoji(reaction);
        return emoji ? [emoji] : [];
      }));
      return globalEmojis.filter(emoji => allowed.has(emoji));
    }
    return globalEmojis;
  };

  // 只支持群和频道的可用反应查询；Edelweiss 不使用 Telegram 私聊，UserBot 也无法解析 Bot 的私聊实体。
  const getAvailableReactionEmojis = async (chatId: string): Promise<string[]> => {
    requireSharedChat(chatId);
    const globalEmojis = await refreshGlobalReactionEmojis();
    const peer = await userbot.getInputEntity(chatId);

    if (peer instanceof Api.InputPeerChannel) {
      const full = await userbot.invoke(new Api.channels.GetFullChannel({ channel: peer }));
      if (full.fullChat instanceof Api.ChannelFull)
        return resolveChatReactionEmojis(full.fullChat.availableReactions, globalEmojis);
    } else if (peer instanceof Api.InputPeerChat) {
      const full = await userbot.invoke(new Api.messages.GetFullChat({ chatId: peer.chatId }));
      if (full.fullChat instanceof Api.ChatFull)
        return resolveChatReactionEmojis(full.fullChat.availableReactions, globalEmojis);
    }

    return globalEmojis;
  };

  const stickerSetTitleCache = new Map<string, string>();
  const stickerSetTitleInflight = new Map<string, Promise<string | undefined>>();
  // 匿名反应拿不到 actor，用 UserBot 分页拉取反应者名单；只保留普通 emoji。
  const fetchReactionActors = async (chatId: string, messageId: string): Promise<ReactionActor[]> => {
    const peer = await userbot.getInputEntity(chatId);
    const actors: ReactionActor[] = [];
    let offset: string | undefined;
    do {
      const result = await userbot.invoke(new Api.messages.GetMessageReactionsList({
        peer, id: Number(messageId), limit: 100, offset,
      }));
      const senders = new Map<string, TelegramUser>();
      for (const entity of [...result.users, ...result.chats]) {
        const sender = gramUser(entity);
        if (sender) senders.set(sender.id, sender);
      }
      for (const reaction of result.reactions) {
        if (!(reaction.reaction instanceof Api.ReactionEmoji)) continue;
        const id = peerId(reaction.peerId);
        actors.push({ emoji: reaction.reaction.emoticon, sender: senders.get(id) ?? { id, displayName: id, isBot: false } });
      }
      offset = result.nextOffset;
    } while (offset);
    return actors;
  };

  const resolveStickerSetTitle = async (setName: string): Promise<string | undefined> => {
    const cached = stickerSetTitleCache.get(setName);
    if (cached !== undefined) return cached;
    const inflight = stickerSetTitleInflight.get(setName);
    if (inflight) return await inflight;

    const task = (async () => {
      try {
        const stickerSet = await bot.api.getStickerSet(setName);
        if (stickerSet.title) {
          stickerSetTitleCache.set(setName, stickerSet.title);
          return stickerSet.title;
        }
      } catch {
        // 贴纸包被删除或无法访问时退回原始 set_name。
      }
      return undefined;
    })().finally(() => {
      stickerSetTitleInflight.delete(setName);
    });
    stickerSetTitleInflight.set(setName, task);
    return await task;
  };

  const withStickerSetTitles = async (message: TelegramMessage): Promise<TelegramMessage> => {
    const stickerSetIds = [...new Set(message.attachments.flatMap(attachment =>
      attachment.stickerSetId && !attachment.stickerSetName ? [attachment.stickerSetId] : []))];
    if (stickerSetIds.length === 0) return message;

    const titles = new Map(await Promise.all(stickerSetIds.map(async id =>
      [id, await resolveStickerSetTitle(id)] as const)));
    return {
      ...message,
      attachments: message.attachments.map(attachment => {
        if (!attachment.stickerSetId || attachment.stickerSetName) return attachment;
        return {
          ...attachment,
          stickerSetName: titles.get(attachment.stickerSetId) ?? attachment.stickerSetId,
        };
      }),
    };
  };

  const fromBot = async (message: BotMessage): Promise<TelegramMessage> =>
    await withStickerSetTitles(mapFromBot(message));

  const fromGram = async (message: Api.Message): Promise<TelegramMessage> =>
    await withStickerSetTitles(await mapFromGram(message));

  // 一页历史最多 100 条，逐批处理，限制长富消息补全请求的并发数。
  const mapHistory = async (messages: Api.Message[]): Promise<TelegramMessage[]> => {
    const result: TelegramMessage[] = [];
    let start = 0;
    let partialCount = 0;
    for (const [index, message] of messages.entries()) {
      if (message.richMessage?.part) partialCount++;
      if (partialCount < 5 && index + 1 < messages.length) continue;
      result.push(...await Promise.all(messages.slice(start, index + 1).map(fromGram)));
      start = index + 1;
      partialCount = 0;
    }
    return result.map(message => ({ ...message, isMyself: message.sender?.id === String(bot.botInfo.id) }));
  };

  const downloadBotFile = async (fileId: string): Promise<Buffer> => {
    const file = await bot.api.getFile(fileId);
    if (!file.file_path) throw new RpcError('MEDIA_UNAVAILABLE', 'File has no download path');
    const response = await fetch(`https://api.telegram.org/file/bot${bot.token}/${file.file_path}`, {
      signal: AbortSignal.timeout(60_000),
    });
    if (!response.ok || !response.body) throw new RpcError('MEDIA_UNAVAILABLE', 'Download failed');
    const chunks: Uint8Array[] = [];
    for await (const chunk of response.body) {
      chunks.push(chunk);
    }
    return Buffer.concat(chunks);
  };

  await bot.init();
  const userbot = new TelegramClient(
    new StringSession(sessionText), config.apiId, config.apiHash, { connectionRetries: 3 },
  );
  try {
    await bot.api.setMyCommands([
      { command: 'online', description: '恢复聊天' },
      { command: 'offline', description: '暂停聊天' },
      { command: 'compact', description: '压缩当前会话的上下文' },
      { command: 'inspect', description: '打开本群的 Edelweiss Inspector' },
    ]);
  } catch (error) {
    const reason = error instanceof GrammyError ? error.description : String(error);
    process.stderr.write(`Telegram command registration failed: ${redactBotTokenText(reason)}\n`);
  }

  //region Telegram RPC
  const dispatch: Dispatch = async (method, params, uploadedFile) => {
    try {
      if (method === 'getMe') return botUser(bot.botInfo);
      if (method === 'getCustomEmojiStickers') {
        const ids = params.customEmojiIds;
        if (!Array.isArray(ids) || ids.length === 0 || ids.length > 200 || ids.some(id => typeof id !== 'string' || !id)) {
          throw new RpcError('BAD_REQUEST', 'Expected 1..200 customEmojiIds');
        }
        const stickers = await bot.api.getCustomEmojiStickers(ids);
        return await Promise.all(stickers.map(async sticker => ({
          customEmojiId: sticker.custom_emoji_id ?? '',
          fileId: sticker.file_id,
          isAnimated: sticker.is_animated,
          isVideo: sticker.is_video,
          emoji: sticker.emoji,
          setName: sticker.set_name,
          setTitle: sticker.set_name ? await resolveStickerSetTitle(sticker.set_name) : undefined,
        })));
      }
      if (method === 'downloadFile') {
        const data = await downloadBotFile(stringParam(params, 'fileId'));
        return { base64: data.toString('base64') };
      }
      if (method === 'getInstantView') {
        return await fetchInstantView(userbot, stringParam(params, 'url')) ?? null;
      }
      if (method === 'downloadInstantViewPhoto') {
        const data = await downloadInstantViewPhoto(
          userbot,
          stringParam(params, 'url'),
          stringParam(params, 'photoId'),
        );
        return { base64: data.toString('base64') };
      }
      if (method === 'callBotApi') {
        const apiMethod = stringParam(params, 'method');
        if (!/^[A-Za-z][A-Za-z0-9]*$/.test(apiMethod)) {
          throw new RpcError('BAD_REQUEST', 'Invalid Telegram Bot API method name');
        }
        const apiParams = params.params;
        if (!apiParams || typeof apiParams !== 'object' || Array.isArray(apiParams)) {
          throw new RpcError('BAD_REQUEST', 'Expected params object');
        }
        const rawParams = apiParams as Record<string, unknown>;
        if (rawParams.chat_id !== undefined) {
          const rawChatId = typeof rawParams.chat_id === 'number' || typeof rawParams.chat_id === 'string'
            ? String(rawParams.chat_id)
            : '';
          if (!chats.has(rawChatId)) throw new RpcError('CHAT_NOT_ALLOWED', 'Chat is not configured');
        }
        const rawApi = bot.api.raw as unknown as Record<string, unknown>;
        const call = rawApi[apiMethod];
        if (typeof call !== 'function') {
          throw new RpcError('UNKNOWN_METHOD', `Unknown Telegram Bot API method: "${apiMethod}"`);
        }
        try {
          const result = Object.keys(rawParams).length === 0 ? await call() : await call(rawParams);
          return redactBotToken(result);
        } catch (error) {
          if (error instanceof GrammyError) {
            throw new RpcError(`BOT_${error.error_code}`, redactBotTokenText(error.description));
          }
          throw error;
        }
      }
      const chatId = chatParam(params);
      switch (method) {
        case 'getChat': {
          const chat = await bot.api.getChat(chatId);
          return { id: chatId, title: 'title' in chat ? chat.title : chat.first_name };
        }
        case 'getAvailableReactions':
          return { emojis: await getAvailableReactionEmojis(chatId) };
        case 'editMessage': {
          const id = messageId(params.messageId);
          let original = ingress.cachedMessage(chatId, String(id));
          if (!original) {
            requireSharedChat(chatId);
            const [message] = await userbot.getMessages(chatId, { ids: [id] });
            if (message instanceof Api.Message) original = await fromGram(message);
          }
          const edited = await editOwnMessage(bot.api, botUserId, chatId, id, original, {
            text: stringParam(params, 'text'),
            rich: params.rich === true,
            caption: stringParam(params, 'caption'),
          });
          if (edited === null) return { unchanged: true };
          if (edited === true) return { unchanged: false };
          const mapped = await fromBot(edited);
          await ingress.enqueue(chatId, async () => { ingress.edit(mapped, { source: 'bot', previewKnown: false }); });
          return { editedAtMs: mapped.editDateMs };
        }
        case 'sendRichMessage':
        case 'sendMessage': {
          const text = stringParam(params, 'text');
          const reply = params.replyToMessageId ? { message_id: messageId(params.replyToMessageId) } : undefined;
          const sent = method === 'sendRichMessage'
            ? await bot.api.sendRichMessage(chatId, { html: text }, { reply_parameters: reply })
            : await bot.api.sendMessage(chatId, text, {
              link_preview_options: params.disableLinkPreview === true ? { is_disabled: true } : undefined,
              reply_parameters: reply,
              parse_mode: params.html === true ? 'HTML' : undefined,
            });
          const mapped = await fromBot(sent);
          await ingress.enqueue(chatId, async () => { ingress.message(mapped, 'send'); });
          return mapped;
        }
        case 'sendMedia': {
          if (!uploadedFile) throw new RpcError('BAD_REQUEST', 'Media must be uploaded over HTTP');
          const file = new InputFile(uploadedFile, typeof params.fileName === 'string' ? params.fileName : undefined);
          const options = {
            caption: typeof params.caption === 'string' ? params.caption : undefined,
            parse_mode: params.html === true ? 'HTML' as const : undefined,
            reply_parameters: params.replyToMessageId ? { message_id: messageId(params.replyToMessageId) } : undefined,
          };
          const type = stringParam(params, 'mediaType');
          const sent = await (type === 'photo' ? bot.api.sendPhoto(chatId, file, options)
            : type === 'video' ? bot.api.sendVideo(chatId, file, options)
              : type === 'audio' ? bot.api.sendAudio(chatId, file, options)
                : type === 'voice' ? bot.api.sendVoice(chatId, file, options)
                  : type === 'animation' ? bot.api.sendAnimation(chatId, file, options)
                    : type === 'video_note' ? bot.api.sendVideoNote(chatId, file, options)
                      : type === 'document' ? bot.api.sendDocument(chatId, file, options)
                        : Promise.reject(new RpcError('BAD_REQUEST', 'Unsupported media type')));
          const mapped = await fromBot(sent);
          await ingress.enqueue(chatId, async () => { ingress.message(mapped, 'send'); });
          return mapped;
        }
        case 'sendReaction': {
          const emoji = params.emoji;
          if (typeof emoji !== 'string') throw new RpcError('BAD_REQUEST', 'Missing emoji');
          await bot.api.setMessageReaction(chatId, messageId(params.messageId),
            emoji ? [{ type: 'emoji', emoji: emoji as ReactionTypeEmoji['emoji'] }] : []);
          return null;
        }
        case 'sendTyping':
          await bot.api.sendChatAction(chatId, 'typing');
          return null;
        case 'startTypingPoll':
          requireSharedChat(chatId);
          await typingPoll.startPolling(chatId);
          return null;
        case 'stopTypingPoll':
          typingPoll.stopPolling(chatId);
          return null;
        case 'getHistory': {
          requireSharedChat(chatId);
          const limit = params.limit ?? 50;
          if (!Number.isInteger(limit) || Number(limit) < 1 || Number(limit) > 100)
            throw new RpcError('BAD_REQUEST', 'Limit must be 1..100');
          const messages = await userbot.getMessages(chatId, {
            limit: Number(limit),
            offsetId: params.beforeMessageId ? messageId(params.beforeMessageId) : undefined,
          });
          return mapHistory(messages.filter(message => message instanceof Api.Message));
        }
        case 'getMessages': {
          requireSharedChat(chatId);
          if (!Array.isArray(params.messageIds) || params.messageIds.length > 100)
            throw new RpcError('BAD_REQUEST', 'Expected up to 100 message IDs');
          const messages = await userbot.getMessages(chatId, { ids: params.messageIds.map(messageId) });
          return mapHistory(messages.filter(message => message instanceof Api.Message));
        }
        case 'downloadMedia': {
          const id = messageId(params.messageId);
          const mediaKey = params.mediaKey === undefined ? undefined : stringParam(params, 'mediaKey');
          const fileId = ingress.fileId(chatId, String(id), mediaKey);
          if (fileId) {
            try {
              return { base64: (await downloadBotFile(fileId)).toString('base64') };
            } catch (error) {
              if (!mediaKey || mediaKey.startsWith('bot:') || !chatId.startsWith('-')) throw error;
            }
          }
          if (mediaKey?.startsWith('bot:'))
            throw new RpcError('MEDIA_UNAVAILABLE', 'Bot file ID is no longer cached and this media has no MTProto ID.');
          requireSharedChat(chatId);
          const [message] = await userbot.getMessages(chatId, { ids: [id] });
          if (!(message instanceof Api.Message))
            throw new RpcError('MEDIA_UNAVAILABLE', 'Message is unavailable');
          if (!mediaKey && !message.media) throw new RpcError('MEDIA_UNAVAILABLE', 'Message has no media');
          const target = mediaKey ? await mediaByKey(message, mediaKey) : message;
          const data = await userbot.downloadMedia(target);
          if (!Buffer.isBuffer(data) || !data.length) throw new RpcError('MEDIA_UNAVAILABLE', 'Download failed');
          return { base64: data.toString('base64') };
        }
        default:
          throw new RpcError('UNKNOWN_METHOD', 'Unknown bridge method');
      }
    } catch (error) {
      if (error instanceof GrammyError)
        throw new RpcError(`BOT_${error.error_code}`, error.description);
      if (error instanceof RpcError) throw error;
      throw new RpcError('TELEGRAM_ERROR', 'Telegram operation failed');
    }
  };
  //endregion

  //region Telegram 事件
  const botUserId = String(bot.botInfo.id);
  const ingress = new TelegramIngress(event => publish(event), chats, botUserId);
  const reactions = new TelegramReactions(event => publish(event), fetchReactionActors);
  // 机器人自己发出的 typing 会作为普通用户 typing 更新回到 UserBot；不能转发给 Kotlin，
  // 否则聊天防抖会一直把机器人自己的 typing 当成对方还在输入。
  const typingPoll = createTypingPollManager(userbot, event => {
    if (event.userId === botUserId) return;
    publish({ type: 'event', name: 'typing', data: event });
  });

  let botPolling: Promise<void> | undefined;

  const startBotPolling = async (): Promise<void> => {
    if (bot.isRunning()) return;
    const started = new Promise<void>((resolve, reject) => {
      let didStart = false;
      const polling = bot.start({
        allowed_updates: [
          'message', 'channel_post', 'edited_message', 'edited_channel_post', 'message_reaction', 'message_reaction_count',
        ],
        onStart: () => {
          didStart = true;
          resolve();
        },
      });
      botPolling = polling;
      void polling.catch(error => {
        if (!didStart) reject(error);
        else {
          process.stderr.write('Telegram Bot polling stopped\n');
          session?.onStopped();
        }
      }).finally(() => {
        if (botPolling === polling) botPolling = undefined;
      });
    });
    await started;
  };

  const stopBotPolling = async (): Promise<void> => {
    if (bot.isRunning()) await bot.stop();
    const polling = botPolling;
    if (polling) await polling.catch(() => {});
    botPolling = undefined;
  };

  const stopTelegramServices = async (): Promise<void> => {
    await stopBotPolling();
    if (!userbot.connected) return;
    await typingPoll.stopAll();
    await userbot.disconnect();
  };

  interface CachedAdminInfo {
    role: 'owner' | 'admin';
    customTitle?: string;
  }

  const ADMIN_CACHE_TTL_MS = 10 * 60_000;
  const adminCache = new Map<string, { expiresAt: number; members: Map<string, CachedAdminInfo> }>();
  const adminRequests = new Map<string, Promise<Map<string, CachedAdminInfo> | undefined>>();

  const getChatAdminMap = async (chatId: string): Promise<Map<string, CachedAdminInfo> | undefined> => {
    if (!chatId.startsWith('-')) return new Map();
    const now = Date.now();
    const cached = adminCache.get(chatId);
    if (cached && cached.expiresAt > now) return cached.members;
    const inflight = adminRequests.get(chatId);
    if (inflight) return inflight;
    const request = bot.api.getChatAdministrators(Number(chatId))
      .then(admins => {
        const members = new Map<string, CachedAdminInfo>();
        for (const admin of admins) {
          const role = admin.status === 'creator' ? 'owner' : 'admin';
          const customTitle = 'custom_title' in admin ? admin.custom_title?.trim() || undefined : undefined;
          members.set(String(admin.user.id), { role, customTitle });
        }
        adminCache.set(chatId, { expiresAt: Date.now() + ADMIN_CACHE_TTL_MS, members });
        return members;
      })
      .catch(() => cached?.members)
      .finally(() => { adminRequests.delete(chatId); });
    adminRequests.set(chatId, request);
    return request;
  };

  const enrichSenderProfile = async (
    message: TelegramMessage,
    source: 'bot' | 'userbot',
  ): Promise<TelegramMessage> => {
    const sender = message.sender;
    if (!sender || !message.chatId.startsWith('-')) return message;
    const admins = await getChatAdminMap(message.chatId);
    if (!admins) return message;
    const admin = admins.get(sender.id);
    const tag = sender.tag
      ?? (source === 'bot'
        ? (admin?.customTitle ?? null)
        : (!ingress.hasKnownTag(message.chatId, sender.id) ? admin?.customTitle : undefined));
    return {
      ...message,
      sender: {
        ...sender,
        role: admin?.role ?? null,
        ...(tag !== undefined ? { tag } : {}),
      },
    };
  };

  bot.on(['message', 'channel_post'], async context => {
    const message = context.message ?? context.channelPost;
    if (!message) return;
    await ingress.enqueue(String(message.chat.id), async () => {
      ingress.message(await enrichSenderProfile(await fromBot(message), 'bot'), 'bot');
    });
  });
  bot.on(['edited_message', 'edited_channel_post'], async context => {
    const message = context.editedMessage ?? context.editedChannelPost;
    if (!message) return;
    await ingress.enqueue(String(message.chat.id), async () => {
      ingress.edit(await enrichSenderProfile(await fromBot(message), 'bot'), { previewKnown: false, source: 'bot' });
    });
  });
  bot.on('message_reaction', async context => {
    const update = context.messageReaction;
    const chatId = String(update.chat.id);
    const plainEmojis = (types: ReactionType[]) =>
      types.flatMap(reaction => reaction.type === 'emoji' ? [reaction.emoji] : []);
    await ingress.enqueue(chatId, async () => {
      reactions.named({
        chatId, messageId: String(update.message_id), dateMs: update.date * 1000,
        sender: update.user ? botUser(update.user) : update.actor_chat ? botChat(update.actor_chat) : undefined,
      }, plainEmojis(update.old_reaction), plainEmojis(update.new_reaction));
    });
  });
  bot.on('message_reaction_count', async context => {
    const update = context.messageReactionCount;
    const chatId = String(update.chat.id);
    await ingress.enqueue(chatId, async () => {
      await reactions.counted(chatId, String(update.message_id), update.date * 1000);
    });
  });
  bot.catch(() => { process.stderr.write('Bot update processing failed\n'); });

  const refreshPendingPreview = async (message: TelegramMessage, pending: Api.WebPagePending) => {
    const generation = session;
    const target = ingress.previewTarget(message);
    if (!generation || !target) return;
    const stillPending = () => generation === session && ingress.previewTarget(message) === target;
    for (const waitMs of [1_000, 3_000, 6_000]) {
      await delay(waitMs, undefined, { ref: false });
      if (!stillPending()) return;
      const [current] = await userbot.getMessages(message.chatId, { ids: [Number(message.messageId)] });
      if (!(current instanceof Api.Message) || !(current.media instanceof Api.MessageMediaWebPage)) return;
      const page = current.media.webpage;
      if (!(page instanceof Api.WebPagePending || page instanceof Api.WebPage)
        || page.id.toString() !== pending.id.toString()) return;
      if (page instanceof Api.WebPagePending) continue;
      await ingress.enqueue(message.chatId, async () => {
        if (stillPending()) ingress.completeLinkPreview({ ...message, linkPreview: gramLinkPreview(page) });
      });
      return;
    }
  };

  const ingestGramMessage = async (message: Api.Message, edited: boolean) => {
    const page = message.media instanceof Api.MessageMediaWebPage ? message.media.webpage : undefined;
    if (edited && !message.editDate && !(page instanceof Api.WebPage)) return;
    const mapped = await enrichSenderProfile(await fromGram(message), 'userbot');
    if (!edited) ingress.message(mapped, 'userbot');
    else if (!message.editDate) ingress.completeLinkPreview(mapped);
    else ingress.edit(mapped, { previewKnown: !(page instanceof Api.WebPagePending), source: 'userbot' });

    if (page instanceof Api.WebPagePending && mapped.sender?.id !== botUserId) {
      void refreshPendingPreview(mapped, page).catch(() => {
        process.stderr.write('Failed to refresh pending Telegram link preview\n');
      });
    }
  };

  userbot.updates.on(['newMessage', 'newChannelMessage', 'editMessage', 'editChannelMessage'], update => {
    const message = update.message;
    if (message instanceof Api.MessageEmpty || message.peerId instanceof Api.PeerUser) return;
    const edited = update instanceof Api.UpdateEditMessage || update instanceof Api.UpdateEditChannelMessage;
    void ingress.enqueue(peerId(message.peerId), async () => {
      if (message instanceof Api.Message) return ingestGramMessage(message, edited);
      if (edited) return;
      const service = await fromGramService(message);
      if (service) ingress.message(service, 'userbot');
    }).catch(() => {});
  });
  userbot.addEventHandler(event => {
    if (!(event.peer instanceof Api.PeerChannel)) {
      process.stderr.write('Skipped deletion without an unambiguous chat ID\n');
      return;
    }
    const chatId = peerId(event.peer);
    void ingress.enqueue(chatId, async () => {
      ingress.delete(chatId, event.deletedIds.map(String));
    }).catch(() => {});
  }, new DeletedMessage({}));
  userbot.addEventHandler(update => {
    if (!(update instanceof Api.UpdateChannelUserTyping || update instanceof Api.UpdateChatUserTyping)) return;
    const chatId = update instanceof Api.UpdateChannelUserTyping ? `-100${update.channelId}` : `-${update.chatId}`;
    if (!chats.has(chatId) || !(update.fromId instanceof Api.PeerUser)
      || !(update.action instanceof Api.SendMessageTypingAction
        || update.action instanceof Api.SendMessageRecordAudioAction
        || update.action instanceof Api.SendMessageRecordVideoAction)) return;
    const userId = update.fromId.userId.toString();
    if (userId === botUserId) return;
    publish({ type: 'event', name: 'typing', data: { chatId, userId } });
  }, new Raw({ types: [Api.UpdateChannelUserTyping, Api.UpdateChatUserTyping] }));

  //endregion

  return {
    dispatch,
    async start(client: NonNullable<typeof session>) {
      session = client;
      await userbot.connect();
      if (!await userbot.isUserAuthorized()) throw new Error('Run pnpm login first');
      await userbot.getDialogs({});
      await startBotPolling();
    },
    async stop() {
      session = undefined;
      await stopTelegramServices();
    },
    async close() {
      await userbot.destroy();
    },
  };
}
