import assert from 'node:assert/strict';
import { once, on } from 'node:events';
import { test } from 'node:test';
import { WebSocket } from 'ws';
import { createBridge, RpcError } from '../src/bridge.js';

test('一个模块启动中或启动失败时，其他模块仍可在同一连接收发事件和 RPC', { timeout: 5000 }, async () => {
  let fail!: (reason: Error) => void;
  const pending = new Promise<never>((_, reject) => { fail = reject; });
  const bridge = createBridge('key', {
    slow: () => ({ dispatch: () => pending }),
    echo: publish => ({
      async dispatch(method, params) {
        publish({ type: 'event', name: method, data: params });
        return params;
      },
    }),
  });
  try {
    bridge.server.listen(0, '127.0.0.1');
    await once(bridge.server, 'listening');
    const address = bridge.server.address();
    assert(address && typeof address !== 'string');
    const socket = new WebSocket(`ws://127.0.0.1:${address.port}/`, { headers: { Authorization: 'Bearer key' } });
    await once(socket, 'open');
    const messages = on(socket, 'message');
    const read = async () => JSON.parse((await messages.next()).value[0].toString());
    const call = (id: string, module: string) =>
      socket.send(JSON.stringify({ type: 'request', id, module, method: 'start', params: { id } }));

    call('1', 'slow');
    call('2', 'echo');
    assert.deepEqual(await read(), { type: 'event', module: 'echo', name: 'start', data: { id: '2' } });
    assert.deepEqual(await read(), { type: 'response', id: '2', result: { id: '2' } });
    fail(new RpcError('UNAVAILABLE', 'Failed'));
    assert.deepEqual(await read(), { type: 'response', id: '1', error: { code: 'UNAVAILABLE', message: 'Failed' } });
    call('3', 'echo');
    assert.equal((await read()).module, 'echo');
    assert.equal((await read()).result.id, '3');
  } finally {
    await bridge.close();
  }
});
