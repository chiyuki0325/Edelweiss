import { readFile, writeFile } from 'node:fs/promises';
import { createInterface } from 'node:readline/promises';
import { TelegramClient } from 'teleproto';
import { StringSession } from 'teleproto/sessions';
import { userbotConfig } from './telegram-config.js';

const config = userbotConfig();
let saved = '';
try { saved = (await readFile(config.sessionFile, 'utf8')).trim(); } catch (error) {
  if ((error as NodeJS.ErrnoException).code !== 'ENOENT') throw error;
}
const session = new StringSession(saved);
const client = new TelegramClient(session, config.apiId, config.apiHash, { connectionRetries: 3 });
const input = createInterface({ input: process.stdin, output: process.stdout });
try {
  await client.start({
    phoneNumber: () => input.question('Phone number: '),
    phoneCode: () => input.question('Login code: '),
    password: () => input.question('2FA password (visible input): '),
    onError: () => { process.stderr.write('Telegram login failed\n'); },
  });
  await writeFile(config.sessionFile, session.save(), { mode: 0o600 });
  process.stdout.write(`Session saved to ${config.sessionFile}\n`);
} finally {
  input.close();
  await client.destroy();
}
