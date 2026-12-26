import type { BridgeEvent } from './bridge.js';
import type { TelegramUser } from './types.js';

/** 防抖窗口：窗口内同一条反应的添加与撤销互相抵消，都不发布。 */
const DEBOUNCE_MS = 500;

/** 快照按消息保留，最多跟踪这么多条消息，超出后丢弃最早的一条。 */
const MAX_TRACKED_MESSAGES = 10_000;

export interface ReactionActor {
  emoji: string;
  sender?: TelegramUser;
}

interface ReactionUpdate {
  chatId: string;
  messageId: string;
  dateMs: number;
  sender?: TelegramUser;
}

const messageKey = (chatId: string, messageId: string) => `${chatId}:${messageId}`;
const actorKey = (emoji: string, senderId: string) => `${emoji}\u0000${senderId}`;

/**
 * 反应事件的出口。
 *
 * 实名更新按用户旧／新集合生成增减；匿名计数更新先用 MTProto 拉回反应者名单，与上一份快照做差集。
 * 两条路径共用同一份快照和同一个防抖窗口，快照不跨进程重启保留。
 */
export class TelegramReactions {
  private readonly snapshots = new Map<string, Map<string, ReactionActor>>();
  private readonly pending = new Map<string, { added: boolean; timer: ReturnType<typeof setTimeout> }>();

  constructor(
    private readonly publish: (event: BridgeEvent) => void,
    private readonly fetchActors: (chatId: string, messageId: string) => Promise<ReactionActor[]>,
  ) {}

  /** 实名反应更新：[oldEmojis] 与 [newEmojis] 是同一用户在这条消息上的普通 emoji 集合。 */
  named(update: ReactionUpdate, oldEmojis: Iterable<string>, newEmojis: Iterable<string>): void {
    const previous = new Set(oldEmojis);
    const next = new Set(newEmojis);
    const key = messageKey(update.chatId, update.messageId);
    const senderId = update.sender?.id ?? '';
    const snapshot = this.snapshots.get(key) ?? new Map<string, ReactionActor>();
    for (const emoji of previous) {
      if (next.has(emoji)) continue;
      snapshot.delete(actorKey(emoji, senderId));
      this.change(update, emoji, false);
    }
    for (const emoji of next) {
      if (previous.has(emoji)) continue;
      snapshot.set(actorKey(emoji, senderId), { emoji, sender: update.sender });
      this.change(update, emoji, true);
    }
    this.remember(key, snapshot);
  }

  /**
   * 匿名计数更新。反应者名单拉取失败时跳过本次更新；没有上一份快照时只记录、不出事件，
   * 否则重启后的第一份快照会被当成「这些人同时点了反应」。
   */
  async counted(chatId: string, messageId: string, dateMs: number): Promise<void> {
    let actors: ReactionActor[];
    try {
      actors = await this.fetchActors(chatId, messageId);
    } catch {
      process.stderr.write('Failed to fetch Telegram reaction actors\n');
      return;
    }
    const key = messageKey(chatId, messageId);
    const previous = this.snapshots.get(key);
    const next = new Map(actors.map(actor => [actorKey(actor.emoji, actor.sender?.id ?? ''), actor]));
    this.remember(key, next);
    if (!previous) return;
    for (const [entry, actor] of previous) {
      if (!next.has(entry)) this.change({ chatId, messageId, dateMs, sender: actor.sender }, actor.emoji, false);
    }
    for (const [entry, actor] of next) {
      if (!previous.has(entry)) this.change({ chatId, messageId, dateMs, sender: actor.sender }, actor.emoji, true);
    }
  }

  private change(update: ReactionUpdate, emoji: string, added: boolean): void {
    const key = `${update.chatId}\u0000${update.messageId}\u0000${emoji}\u0000${update.sender?.id ?? ''}`;
    const pending = this.pending.get(key);
    if (pending) {
      clearTimeout(pending.timer);
      this.pending.delete(key);
      if (pending.added !== added) return;
    }
    this.pending.set(key, {
      added,
      timer: setTimeout(() => {
        this.pending.delete(key);
        this.publish({ type: 'event', name: 'reaction', data: { ...update, emoji, count: added ? 1 : -1 } });
      }, DEBOUNCE_MS),
    });
  }

  private remember(key: string, snapshot: Map<string, ReactionActor>): void {
    if (snapshot.size === 0) this.snapshots.delete(key);
    else this.snapshots.set(key, snapshot);
    if (this.snapshots.size > MAX_TRACKED_MESSAGES) this.snapshots.delete(this.snapshots.keys().next().value!);
  }
}
