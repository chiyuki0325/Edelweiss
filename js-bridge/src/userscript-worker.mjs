import { readFileSync } from 'node:fs';
import { isPromise } from 'node:util/types';
import { Script } from 'node:vm';
import { parentPort } from 'node:worker_threads';

const compiled = new Map();

function load(name) {
  if (!compiled.has(name)) {
    const filename = name + '.js';
    const source = readFileSync(new URL('../userscripts/' + filename, import.meta.url), 'utf8');
    compiled.set(name, new Script(`${source}\n;assess(JSON.parse(input))`, { filename }));
  }
  return compiled.get(name);
}

parentPort.on('message', ({ id, scripts, input }) => {
  const feedback = [];
  for (const name of scripts) {
    try {
      const result = load(name).runInNewContext({ input }, {
        timeout: 50,
        microtaskMode: 'afterEvaluate',
        contextCodeGeneration: { strings: false, wasm: false },
      });
      if (result === undefined) continue;
      if (isPromise(result)) result.catch(() => {});
      if (typeof result !== 'string') throw new TypeError('assess must return a string or undefined');
      if (result.trim()) feedback.push({ script: name, feedback: result.trim() });
    } catch (error) {
      console.error(`UserScript ${name} failed: ${error?.message ?? String(error)}`);
    }
  }
  parentPort.postMessage({ id, feedback });
});
