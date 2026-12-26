import { Worker } from 'node:worker_threads';
import { type BridgeModule, RpcError } from './bridge.js';

interface ScriptFeedback { script: string; feedback: string }

export function userScriptModule(): BridgeModule {
  let worker: Worker | undefined;
  let nextId = 0;
  const pending = new Map<number, {
    resolve: (feedback: ScriptFeedback[]) => void;
    reject: (error: Error) => void;
    timer: NodeJS.Timeout;
  }>();

  function stop(error: Error) {
    const current = worker;
    worker = undefined;
    for (const request of pending.values()) {
      clearTimeout(request.timer);
      request.reject(error);
    }
    pending.clear();
    return current?.terminate();
  }

  function start() {
    const current = new Worker(new URL('./userscript-worker.mjs', import.meta.url));
    current.on('message', ({ id, feedback }: { id: number; feedback: ScriptFeedback[] }) => {
      const request = pending.get(id);
      if (!request) return;
      clearTimeout(request.timer);
      pending.delete(id);
      request.resolve(feedback);
    });
    current.on('error', error => console.error('UserScript worker failed', error));
    current.once('exit', code => {
      if (worker === current) void stop(new RpcError('WORKER_EXIT', `UserScript worker exited (${code})`));
    });
    return current;
  }

  return {
    async dispatch(method, { scripts, messages }): Promise<ScriptFeedback[]> {
      if (method !== 'assess') throw new RpcError('BAD_REQUEST', 'Expected userscript.assess');
      if (!Array.isArray(scripts) || !scripts.every(name => typeof name === 'string' && /^[\w-]+$/.test(name))
        || !Array.isArray(messages) || !messages.every(m => typeof m?.text === 'string')) {
        throw new RpcError('BAD_REQUEST', 'Expected script names and messages with text');
      }
      const current = worker ??= start();
      const id = ++nextId;
      return new Promise<ScriptFeedback[]>((resolve, reject) => {
        const timer = setTimeout(() => {
          void stop(new RpcError('WORKER_TIMEOUT', 'UserScript worker timed out'));
        }, 1500);
        pending.set(id, { resolve, reject, timer });
        current.postMessage({ id, scripts: [...new Set(scripts)], input: JSON.stringify(messages) });
      });
    },
    async close() {
      await stop(new RpcError('CLOSED', 'JS bridge closed'));
    },
  };
}
