import { timingSafeEqual } from 'node:crypto';
import { createWriteStream } from 'node:fs';
import { mkdtemp, rm } from 'node:fs/promises';
import { createServer, type IncomingMessage } from 'node:http';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { pipeline } from 'node:stream/promises';
import busboy from 'busboy';
import { WebSocket, WebSocketServer } from 'ws';
import type { BridgeEvent } from './types.js';

export class RpcError extends Error {
  constructor(readonly code: string, message: string) {
    super(message);
  }
}

const withMediaUpload = async <T>(
  request: IncomingMessage,
  send: (params: Record<string, unknown>, file: string) => Promise<T>,
): Promise<T> => {
  const directory = await mkdtemp(join(tmpdir(), 'edelweiss-upload-'));
  const file = join(directory, 'attachment');
  const transfers: Promise<void>[] = [];
  try {
    const parser = busboy({ headers: request.headers, limits: { fieldSize: Infinity } });
    let paramsText: string | undefined;
    let hasFile = false;
    let failure: Error | undefined;
    parser.on('field', (name, value) => {
      if (name !== 'params' || paramsText !== undefined) {
        failure = new RpcError('BAD_REQUEST', 'Expected one params field');
      } else paramsText = value;
    });
    parser.on('file', (name, stream) => {
      if (name !== 'file' || hasFile) {
        failure = new RpcError('BAD_REQUEST', 'Expected one file');
        stream.resume();
        return;
      }
      hasFile = true;
      transfers.push(pipeline(stream, createWriteStream(file)).catch(error => {
        failure = error;
        parser.destroy(error);
      }));
    });
    await pipeline(request, parser);
    await Promise.all(transfers);
    if (failure) throw failure;
    if (!hasFile || paramsText === undefined) throw new RpcError('BAD_REQUEST', 'Missing params or file');
    let params: unknown;
    try {
      params = JSON.parse(paramsText);
    } catch {
      throw new RpcError('BAD_REQUEST', 'Invalid params');
    }
    if (!params || typeof params !== 'object' || Array.isArray(params))
      throw new RpcError('BAD_REQUEST', 'Invalid params');
    return await send(params as Record<string, unknown>, file);
  } finally {
    await Promise.all(transfers);
    await rm(directory, { recursive: true, force: true });
  }
};

export const createBridge = (
  key: string,
  dispatch: (method: string, params: Record<string, unknown>, file?: string) => Promise<unknown>,
  onClientConnected: () => void | Promise<void> = () => {},
  onClientClosed: () => void = () => {},
) => {
  if (!key) throw new Error('Bridge key must not be empty');
  const authorized = (authorization: string | undefined) => {
    const actual = Buffer.from(authorization ?? '');
    const expected = Buffer.from(`Bearer ${key}`);
    return actual.length === expected.length && timingSafeEqual(actual, expected);
  };
  const server = createServer(async (request, response) => {
    if (!authorized(request.headers.authorization)) {
      response.writeHead(401).end();
      return;
    }
    if (request.method !== 'POST' || request.url !== '/media') {
      response.writeHead(404).end();
      return;
    }
    try {
      const result = await withMediaUpload(request, (params, file) => dispatch('sendMedia', params, file));
      response.writeHead(200, { 'Content-Type': 'application/json' }).end(JSON.stringify({ result }));
    } catch (error) {
      const details = error instanceof RpcError
        ? { code: error.code, message: error.message }
        : { code: 'TELEGRAM_ERROR', message: 'Telegram operation failed' };
      response.writeHead(400, { 'Content-Type': 'application/json' }).end(JSON.stringify({ error: details }));
    }
  });
  const sockets = new WebSocketServer({ noServer: true, maxPayload: 0 });
  let client: WebSocket | undefined;
  let alive = true;
  server.on('upgrade', (request, socket, head) => {
    if (!authorized(request.headers.authorization)) {
      socket.end('HTTP/1.1 401 Unauthorized\r\nConnection: close\r\n\r\n');
      return;
    }
    if (request.url !== '/' || client) {
      socket.end('HTTP/1.1 409 Conflict\r\nConnection: close\r\n\r\n');
      return;
    }
    sockets.handleUpgrade(request, socket, head, connection => {
      client = connection;
      alive = true;
      const ready = Promise.resolve().then(onClientConnected);
      void ready.catch(() => {
        if (connection.readyState === WebSocket.OPEN)
          connection.close(1011, 'Client setup failed');
      });
      connection.on('pong', () => { alive = true; });
      connection.on('error', () => connection.terminate());
      connection.on('close', () => {
        if (client !== connection) return;
        client = undefined;
        onClientClosed();
      });
      connection.on('message', (bytes, binary) => {
        void (async () => {
          await ready;
          if (connection.readyState !== WebSocket.OPEN) return;
          let id: string | undefined;
          try {
            if (binary) throw new RpcError('BAD_REQUEST', 'Expected JSON text');
            const request: unknown = JSON.parse(bytes.toString());
            if (!request || typeof request !== 'object') throw new RpcError('BAD_REQUEST', 'Invalid request');
            const envelope = request as Record<string, unknown>;
            if (envelope.type !== 'request' || typeof envelope.id !== 'string'
              || typeof envelope.method !== 'string'
              || !envelope.params || typeof envelope.params !== 'object' || Array.isArray(envelope.params)) {
              throw new RpcError('BAD_REQUEST', 'Invalid request');
            }
            id = envelope.id;
            const result = await dispatch(envelope.method, envelope.params as Record<string, unknown>);
            if (connection.readyState === WebSocket.OPEN)
              connection.send(JSON.stringify({ type: 'response', id, result }));
          } catch (error) {
            if (!id) {
              connection.close(1008, 'Invalid request');
              return;
            }
            const details = error instanceof RpcError
              ? { code: error.code, message: error.message }
              : { code: 'TELEGRAM_ERROR', message: 'Telegram operation failed' };
            if (connection.readyState === WebSocket.OPEN)
              connection.send(JSON.stringify({ type: 'response', id, error: details }));
          }
        })().catch(() => {});
      });
    });
  });
  const heartbeat = setInterval(() => {
    if (client?.readyState !== WebSocket.OPEN) return;
    if (!alive) {
      client.terminate();
      return;
    }
    alive = false;
    client.ping();
  }, 20_000);
  heartbeat.unref();
  return {
    server,
    publish(event: BridgeEvent) {
      if (client?.readyState !== WebSocket.OPEN) return;
      client.send(JSON.stringify(event));
    },
    closeClient() {
      if (client?.readyState === WebSocket.OPEN) client.close(1011, 'Telegram service stopped');
    },
    async close() {
      clearInterval(heartbeat);
      client?.terminate();
      sockets.close();
      if (server.listening) await new Promise<void>((resolve, reject) =>
        server.close(error => error ? reject(error) : resolve()));
    },
  };
};
