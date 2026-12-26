import { loadEnvFile } from 'node:process';

try { loadEnvFile('.env'); } catch (error) {
  if ((error as NodeJS.ErrnoException).code !== 'ENOENT') throw error;
}

export const requiredEnv = (name: string, legacyName?: string): string => {
  const value = process.env[name] ?? (legacyName ? process.env[legacyName] : undefined);
  if (!value?.trim()) throw new Error(`Missing ${name}`);
  return value;
};
