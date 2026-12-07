import { signal } from 'alien-signals';
import { afterEach, describe, expect, it, vi } from 'vitest';

import { setupLogger, useLogger } from '../config/logger';
import { createDriverScheduler } from '../driver/scheduler';
import { createSchedulerState } from '../driver/turn-state';
import type { PipelineEvent } from '../pipeline';
import { createEmptyIC, reduce } from '../projection';
import { render } from '../rendering';
import type { RenderedContext } from '../rendering';
import type { TelegramEventSink } from './event-sink';
import { createTelegramLiveHandlers } from './live-handlers';
import type { TelegramManager } from './manager';
import type { TelegramMessage, TelegramMessageEdit, TelegramReactionCountUpdate, TelegramReactionSnapshotEntry, TelegramReactionUpdate, TelegramUser, TelegramUserReactionUpdate } from './message/types';
import type { TelegramMessageStore, TelegramReactionStore } from './stores';

setupLogger();

const user: TelegramUser = {
  id: '42',
  firstName: 'Alice',
  isBot: false,
  isPremium: false,
};

const userReaction = (overrides: Partial<TelegramUserReactionUpdate> = {}): TelegramUserReactionUpdate => ({
  kind: 'user',
  chatId: '-100123',
  messageId: 10,
  sender: user,
  oldReactions: [],
  newReactions: ['👍'],
  date: 1_700_000_000,
  receivedAtMs: 1_700_000_000_000,
  utcOffsetMin: 480,
  ...overrides,
});

const countReaction = (overrides: Partial<TelegramReactionCountUpdate> = {}): TelegramReactionCountUpdate => ({
  kind: 'count',
  chatId: '-100123',
  messageId: 10,
  counts: {},
  date: 1_700_000_000,
  receivedAtMs: 1_700_000_000_000,
  utcOffsetMin: 480,
  ...overrides,
});

const createHarness = async (options?: { botUserId?: string; botUsername?: string }) => {
  const botUserId = options?.botUserId ?? '0';
  const botUsername = options?.botUsername;
  let onMessage: ((msg: TelegramMessage) => void) | undefined;
  let onMessageEdit: ((edit: TelegramMessageEdit) => void) | undefined;
  let onReactionUpdate: ((update: TelegramReactionUpdate) => void) | undefined;
  const commands = new Map<string, (chatId: string) => Promise<void>>();
  const sendMessage = vi.fn(async () => ({ messageId: 1, date: 1, text: '' }));
  const manager = {
    start: vi.fn(async () => {}),
    onMessage: vi.fn((handler: (msg: TelegramMessage) => void) => {
      onMessage = handler;
    }),
    onMessageEdit: vi.fn((handler: (edit: TelegramMessageEdit) => void) => {
      onMessageEdit = handler;
    }),
    onMessageDelete: vi.fn(),
    onReactionUpdate: vi.fn((handler: (update: TelegramReactionUpdate) => void) => {
      onReactionUpdate = handler;
    }),
    onTyping: vi.fn(),
    bot: {
      registerCommand: vi.fn((name: string, _description: string, handler: (chatId: string) => Promise<void>) => {
        commands.set(name, handler);
      }),
      sendMessage,
      botInfo: vi.fn(() => (botUsername ? { id: Number(botUserId), firstName: 'Bot', username: botUsername } : undefined)),
    },
  } as unknown as TelegramManager;

  const accepted: PipelineEvent[] = [];
  const published: PipelineEvent[] = [];
  const eventSink = {
    accept: vi.fn((event: PipelineEvent) => {
      accepted.push(event);
      return undefined;
    }),
    persist: vi.fn(),
    publish: vi.fn((event: PipelineEvent) => {
      published.push(event);
      return undefined;
    }),
    isConfiguredChat: vi.fn(() => true),
  } satisfies TelegramEventSink;

  const snapshotKey = (chatId: string, messageId: string) => `${chatId}:${messageId}`;
  const snapshots = new Map<string, TelegramReactionSnapshotEntry[]>();
  const reactionStore = {
    loadSnapshot: vi.fn((chatId: string, messageId: string) => snapshots.get(snapshotKey(chatId, messageId))),
    upsertSnapshot: vi.fn((chatId: string, messageId: string, entries: TelegramReactionSnapshotEntry[]) => {
      snapshots.set(snapshotKey(chatId, messageId), entries);
    }),
  } satisfies TelegramReactionStore;

  const requestCompaction = vi.fn(async () => ({ status: 'skipped' as const, reason: 'no_content' as const }));
  const handlers = createTelegramLiveHandlers({
    manager,
    logger: useLogger('test'),
    botUserId,
    eventSink,
    chatPolicy: {
      isBlocked: vi.fn(() => false),
      toBlockedMessageEvent: vi.fn(),
      blockedSenderIdsForChat: vi.fn(),
    },
    messageStore: {
      loadLatestMessageContent: vi.fn(),
      persistMessage: vi.fn(),
      persistMessageEdit: vi.fn(),
      persistMessageDelete: vi.fn(),
    } satisfies TelegramMessageStore,
    reactionStore,
    driverControl: {
      handleTyping: vi.fn(),
      setOfflineMode: vi.fn(),
      requestCompaction,
    },
  });
  await handlers.start();

  if (!onMessage || !onMessageEdit || !onReactionUpdate)
    throw new Error('live handlers were not registered');
  return {
    accepted,
    published,
    eventSink,
    emitMessage: onMessage,
    emitEdit: onMessageEdit,
    emitReaction: onReactionUpdate,
    snapshots,
    commands,
    requestCompaction,
    sendMessage,
  };
};

describe('createTelegramLiveHandlers commands', () => {
  it('registers /compact and reports a no-op compaction', async () => {
    const { commands, requestCompaction, sendMessage } = await createHarness();

    await commands.get('compact')!('-100123');

    expect(requestCompaction).toHaveBeenCalledWith('-100123');
    expect(sendMessage.mock.calls).toEqual([
      ['-100123', 'Compacting conversation context. Messages will not be processed until compaction completes.'],
      ['-100123', 'Nothing to compact.'],
    ]);
  });
});

describe('createTelegramLiveHandlers reaction debounce', () => {
  afterEach(() => {
    vi.useRealTimers();
  });

  it('delays reaction events before they enter the pipeline', async () => {
    vi.useFakeTimers();
    const { accepted, emitReaction } = await createHarness();

    emitReaction(userReaction());

    expect(accepted).toEqual([]);
    await vi.advanceTimersByTimeAsync(499);
    expect(accepted).toEqual([]);

    await vi.advanceTimersByTimeAsync(1);
    expect(accepted).toMatchObject([{
      type: 'reaction',
      chatId: '-100123',
      messageId: '10',
      sender: { id: '42', displayName: 'Alice' },
      emoji: '👍',
      count: 1,
    }]);
  });

  it('drops a user reaction that is removed inside the debounce window', async () => {
    vi.useFakeTimers();
    const { accepted, emitReaction, snapshots } = await createHarness();

    emitReaction(userReaction());
    await vi.advanceTimersByTimeAsync(250);
    emitReaction(userReaction({ oldReactions: ['👍'], newReactions: [] }));
    await vi.advanceTimersByTimeAsync(500);

    expect(accepted).toEqual([]);
    expect(snapshots.get('-100123:10')).toEqual([]);
  });

  it('cancels pending reaction events from count snapshots when the actor disappears', async () => {
    vi.useFakeTimers();
    const { accepted, emitReaction } = await createHarness();

    emitReaction(userReaction());
    await vi.advanceTimersByTimeAsync(250);
    emitReaction(countReaction({
      snapshot: [],
    }));
    await vi.advanceTimersByTimeAsync(500);

    expect(accepted).toEqual([]);
  });
});

describe('createTelegramLiveHandlers @username mention wake-up', () => {
  it('resolves Telegram @username mentions to botUserId and wakes offline mode', async () => {
    const botUserId = '987654';
    const { emitMessage, published } = await createHarness({
      botUserId,
      botUsername: 'ExampleBot',
    });

    const rcSignal = signal<RenderedContext>([]);
    const offline = signal(true);
    const lastProcessedMs = signal(0);
    const startTurn = vi.fn(() => {
      const abortController = new AbortController();
      scheduler.attachAbortController(abortController);
      return abortController;
    });
    const scheduler = createDriverScheduler({
      chatId: '-100123',
      rc: rcSignal,
      offline,
      running: signal(false),
      chatLoopBlocked: signal(false),
      lastProcessedMs,
      failedRc: signal<RenderedContext | null>(null),
      lastTRInterrupted: signal(false),
      focusMode: signal(false),
      scheduler: createSchedulerState(),
    }, {
      initialDelayMs: 5_000,
      typingExtendMs: 5_000,
      maxDelayMs: 30_000,
      interruptInFlight: true,
      startTurn,
      log: useLogger('test'),
    });

    emitMessage({
      messageId: 100,
      chatId: '-100123',
      sender: user,
      date: 1_700_000_000,
      receivedAtMs: 1_000,
      utcOffsetMin: 480,
      text: '@OtherBot ping',
      entities: [{ type: 'mention', offset: 0, length: 9 }],
      source: 'bot',
    });

    let ic = reduce(createEmptyIC('-100123'), published[0]!);
    let rc = render(ic, { botUserId });
    expect(rc[0]?.mentionsMe).toBeUndefined();
    rcSignal(rc);
    scheduler.onContextUpdated();
    expect(startTurn).not.toHaveBeenCalled();
    expect(offline()).toBe(true);

    emitMessage({
      messageId: 101,
      chatId: '-100123',
      sender: user,
      date: 1_700_000_060,
      receivedAtMs: 2_000,
      utcOffsetMin: 480,
      text: '@examplebot are you there',
      entities: [{ type: 'mention', offset: 0, length: 11 }],
      source: 'bot',
    });

    ic = reduce(ic, published[1]!);
    rc = render(ic, { botUserId });
    expect(rc[1]?.mentionsMe).toBe(true);
    rcSignal(rc);
    scheduler.onContextUpdated();
    expect(startTurn).toHaveBeenCalledTimes(1);

    lastProcessedMs(2_000);
    expect(scheduler.finishTurn(startTurn.mock.results[0]!.value, true)).toBe(true);
    expect(offline()).toBe(false);
    scheduler.stop();
  });

  it('resolves Telegram @username mentions added via message edits', async () => {
    const botUserId = '987654';
    const { emitMessage, emitEdit, published } = await createHarness({
      botUserId,
      botUsername: 'ExampleBot',
    });

    emitMessage({
      messageId: 200,
      chatId: '-100123',
      sender: user,
      date: 1_700_000_000,
      receivedAtMs: 1_000,
      utcOffsetMin: 480,
      text: 'ping',
      source: 'bot',
    });

    emitEdit({
      messageId: 200,
      chatId: '-100123',
      sender: user,
      date: 1_700_000_000,
      editDate: 1_700_000_010,
      receivedAtMs: 2_000,
      utcOffsetMin: 480,
      text: '@ExampleBot ping',
      entities: [{ type: 'mention', offset: 0, length: 11 }],
    });

    let ic = reduce(createEmptyIC('-100123'), published[0]!);
    ic = reduce(ic, published[1]!);
    const rc = render(ic, { botUserId });
    expect(rc[0]?.mentionsMe).toBe(true);
  });
});
