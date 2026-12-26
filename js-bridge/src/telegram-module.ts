import { type BridgeModule, type Publish, RpcError } from './bridge.js';
import type { createTelegram } from './telegram.js';

type Telegram = Awaited<ReturnType<typeof createTelegram>>;

export function telegramModule(publish: Publish): BridgeModule {
  let telegram: Telegram | undefined;
  let session: Promise<void> | undefined;
  let stopping = Promise.resolve();

  function disconnect() {
    if (!session) return;
    const previous = session;
    session = undefined;
    stopping = previous.catch(() => {}).then(() => telegram?.stop()).catch(() => {
      process.stderr.write('Failed to stop Telegram services\n');
    });
  }

  function start(): Promise<void> {
    if (session) return session;
    const current = stopping.then(async () => {
      if (session !== current) return;
      const { createTelegram } = await import('./telegram.js');
      telegram ??= await createTelegram();
      if (session !== current) return;
      await telegram.start({
        publish(event) {
          if (session === current) publish(event);
        },
        onStopped() {
          if (session !== current) return;
          disconnect();
          publish({ type: 'event', name: 'stopped', data: {} });
        },
      });
    }).catch(error => {
      if (session === current) disconnect();
      const reason = error instanceof Error ? error.message : String(error);
      const token = process.env.TELEGRAM_BOT_TOKEN;
      process.stderr.write(`Telegram setup failed: ${token ? reason.replaceAll(token, '[REDACTED]') : reason}\n`);
      throw new RpcError('TELEGRAM_UNAVAILABLE', 'Telegram setup failed');
    });
    session = current;
    return current;
  }

  return {
    uploads: { '/media': 'sendMedia' },
    async dispatch(method, params, file) {
      if (method === 'start') {
        const current = start();
        await current;
        if (session !== current) throw new RpcError('TELEGRAM_UNAVAILABLE', 'Telegram startup cancelled');
        return null;
      }
      if (method === 'stop') {
        disconnect();
        await stopping;
        return null;
      }
      const current = session;
      await current;
      if (!current || current !== session || !telegram)
        throw new RpcError('TELEGRAM_UNAVAILABLE', 'Telegram is not running');
      return telegram.dispatch(method, params, file);
    },
    disconnect,
    async close() {
      disconnect();
      await stopping;
      await telegram?.close();
    },
  };
}
