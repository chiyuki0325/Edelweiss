import { requiredEnv } from './config.js';

export const chatIdsFromEnv = (): Set<string> => {
  const chats = requiredEnv('TELEGRAM_CHAT_IDS').split(',').map(value => value.trim());
  if (chats.some(chat => !/^-?\d+$/.test(chat))) throw new Error('Invalid TELEGRAM_CHAT_IDS');
  return new Set(chats);
};

export const userbotConfig = () => {
  const apiId = Number(requiredEnv('TELEGRAM_API_ID'));
  if (!Number.isSafeInteger(apiId) || apiId <= 0) throw new Error('Invalid TELEGRAM_API_ID');
  return {
    apiId,
    apiHash: requiredEnv('TELEGRAM_API_HASH'),
    sessionFile: process.env.TELEGRAM_SESSION_FILE ?? 'session.txt',
  };
};
