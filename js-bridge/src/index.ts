import { createBridge } from './bridge.js';
import { requiredEnv } from './config.js';
import { telegramModule } from './telegram-module.js';
import { userScriptModule } from './userscript-module.js';

const key = requiredEnv('JS_BRIDGE_KEY', 'TELEGRAM_BRIDGE_KEY');
const bridge = createBridge(key, { telegram: telegramModule, userscript: userScriptModule });

let finish!: () => void;
const finished = new Promise<void>(resolve => { finish = resolve; });
for (const signal of ['SIGINT', 'SIGTERM'] as const) process.on(signal, finish);
try {
  const port = Number(process.env.JS_BRIDGE_PORT ?? process.env.TELEGRAM_BRIDGE_PORT ?? 13002);
  if (!Number.isInteger(port) || port < 1 || port > 65535) throw new Error('Invalid bridge port');
  await new Promise<void>((resolve, reject) => {
    bridge.server.once('error', reject);
    bridge.server.listen(port, process.env.JS_BRIDGE_HOST ?? process.env.TELEGRAM_BRIDGE_HOST ?? '127.0.0.1', resolve);
  });
  process.stdout.write(`JS bridge listening on port ${port}\n`);
  await finished;
} finally {
  await bridge.close();
}
