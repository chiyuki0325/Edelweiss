import { Api, TelegramClient } from 'teleproto';
import { RpcError } from './bridge.js';
import type { TelegramTyping } from './types.js';

/** 轮询期间保持账号在线的心跳间隔；Telegram 的在线状态约 60 秒后过期。 */
const HEARTBEAT_INTERVAL_MS = 50_000;

const isTypingLikeAction = (action: Api.TypeSendMessageAction): boolean =>
  action instanceof Api.SendMessageTypingAction
  || action instanceof Api.SendMessageRecordAudioAction
  || action instanceof Api.SendMessageRecordVideoAction;

const typingEvent = (update: Api.TypeUpdate, chatId: string): TelegramTyping | null => {
  if (update instanceof Api.UpdateChannelUserTyping) {
    return update.fromId instanceof Api.PeerUser && isTypingLikeAction(update.action)
      ? { chatId, userId: update.fromId.userId.toString() } : null;
  }
  if (update instanceof Api.UpdateChatUserTyping) {
    return update.fromId instanceof Api.PeerUser && isTypingLikeAction(update.action)
      ? { chatId, userId: update.fromId.userId.toString() } : null;
  }
  return null;
};

interface ChannelState {
  timer: ReturnType<typeof setTimeout> | null;
  pts: number;
  channel: Api.InputChannel;
}

interface PollState {
  peer: Api.InputPeerChat | Api.InputPeerChannel;
  running: boolean;
  channel?: ChannelState;
}

/**
 * 主动 typing 轮询。
 *
 * MTProto 只向在线且已读的账号推送频道 typing 更新；推送没到时由这里按 pts 拉频道差集补上。
 * 仅在 Kotlin 侧等待对方把话说完期间开启，空闲时停止并恢复离线状态。
 * 基础群没有 pts 差集，只做在线心跳和已读标记，typing 仍靠推送。
 */
export const createTypingPollManager = (client: TelegramClient, onTyping: (event: TelegramTyping) => void) => {
  const polls = new Map<string, PollState>();
  const requested = new Set<string>();
  let heartbeat: ReturnType<typeof setInterval> | null = null;
  let heartbeatInFlight = false;

  const updateStatus = async (offline: boolean): Promise<void> => {
    try {
      await client.invoke(new Api.account.UpdateStatus({ offline }));
    } catch {
      process.stderr.write('Failed to update Telegram online status\n');
    }
  };

  const sendOnline = async (): Promise<void> => {
    if (heartbeatInFlight) return;
    heartbeatInFlight = true;
    try {
      await updateStatus(false);
    } finally {
      heartbeatInFlight = false;
    }
  };

  const stopHeartbeat = (offline: boolean): void => {
    if (!heartbeat) return;
    clearInterval(heartbeat);
    heartbeat = null;
    if (offline) void updateStatus(true);
  };

  const pollLoop = async (chatId: string, state: PollState): Promise<void> => {
    const channel = state.channel!;
    let nextSeconds = 30;
    try {
      const result = await client.invoke(new Api.updates.GetChannelDifference({
        channel: channel.channel,
        filter: new Api.ChannelMessagesFilterEmpty(),
        pts: channel.pts,
        limit: 100,
        force: false,
      }));
      if ('pts' in result) channel.pts = result.pts;
      if (result.timeout) nextSeconds = result.timeout;
      if ('otherUpdates' in result) {
        for (const update of result.otherUpdates) {
          const event = typingEvent(update, chatId);
          if (event) onTyping(event);
        }
      }
    } catch {
      process.stderr.write('Telegram channel difference poll failed\n');
    }
    if (state.running) channel.timer = setTimeout(() => { void pollLoop(chatId, state); }, nextSeconds * 1000);
  };

  const stop = (chatId: string, offlineIfIdle: boolean): void => {
    requested.delete(chatId);
    const state = polls.get(chatId);
    if (state) {
      state.running = false;
      if (state.channel?.timer) clearTimeout(state.channel.timer);
      polls.delete(chatId);
    }
    if (offlineIfIdle && polls.size === 0) stopHeartbeat(true);
  };

  const startPolling = async (chatId: string): Promise<void> => {
    requested.add(chatId);
    if (polls.has(chatId)) return;
    const peer = await client.getInputEntity(chatId);
    if (!(peer instanceof Api.InputPeerChannel) && !(peer instanceof Api.InputPeerChat))
      throw new RpcError('UNSUPPORTED_CHAT', 'Typing polling requires a group or channel');
    if (!requested.has(chatId)) return;

    const state: PollState = { peer, running: true };
    if (peer instanceof Api.InputPeerChannel) {
      state.channel = {
        timer: null, pts: 1,
        channel: new Api.InputChannel({ channelId: peer.channelId, accessHash: peer.accessHash }),
      };
    }
    polls.set(chatId, state);
    try {
      if (!heartbeat) {
        heartbeat = setInterval(() => { void sendOnline(); }, HEARTBEAT_INTERVAL_MS);
        await sendOnline();
      }
      await client.markAsRead(peer);
      if (!state.channel) return;
      const full = await client.invoke(new Api.channels.GetFullChannel({ channel: state.channel.channel }));
      if (full.fullChat instanceof Api.ChannelFull) state.channel.pts = full.fullChat.pts;
    } catch (error) {
      stop(chatId, true);
      throw error;
    }
    if (state.running) void pollLoop(chatId, state);
  };

  const stopPolling = (chatId: string): void => stop(chatId, true);

  const stopAll = async (): Promise<void> => {
    for (const chatId of [...polls.keys()]) stop(chatId, false);
    stopHeartbeat(false);
    await updateStatus(true);
  };

  return { startPolling, stopPolling, stopAll };
};
