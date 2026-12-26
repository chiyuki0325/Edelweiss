import { timingSafeEqual } from 'node:crypto';
import { createWriteStream } from 'node:fs';
import { mkdtemp, rm } from 'node:fs/promises';
import { createServer, type IncomingMessage } from 'node:http';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { pipeline } from 'node:stream/promises';
import busboy from 'busboy';
import { WebSocket, WebSocketServer } from 'ws';

export interface BridgeEvent {
  type: 'event';
  name: string;
  data: unknown;
}

export type Publish = (event: BridgeEvent) => void;
export type Dispatch = (method: string, params: Record<string, unknown>, file?: string) => Promise<unknown>;

export interface BridgeModule {
  dispatch: Dispatch;
  uploads?: Record<string, string>;
  disconnect?(): void;
  close?(): Promise<void>;
}

export class RpcError extends Error {
  constructor(readonly code: string, message: string) {
    super(message);
  }
}

const withUpload = async <T>(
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
  factories: Record<string, (publish: Publish) => BridgeModule>,
) => {
  if (!key.trim()) throw new Error('Bridge key must not be empty');
  let client: WebSocket | undefined;
  const modules = new Map<string, BridgeModule>();
  const uploads = new Map<string, { name: string; method: string }>();
  for (const [name, create] of Object.entries(factories)) {
    const module = create(event => {
      if (client?.readyState === WebSocket.OPEN)
        client.send(JSON.stringify({ ...event, module: name }));
    });
    modules.set(name, module);
    for (const [path, method] of Object.entries(module.uploads ?? {})) {
      if (uploads.has(path)) throw new Error(`Duplicate upload path: ${path}`);
      uploads.set(path, { name, method });
    }
  }
  const dispatch = (name: string, method: string, params: Record<string, unknown>, file?: string) => {
    const module = modules.get(name);
    if (!module) throw new RpcError('UNKNOWN_MODULE', `Unknown module: ${name}`);
    return module.dispatch(method, params, file);
  };
  const details = (error: unknown) => error instanceof RpcError
    ? { code: error.code, message: error.message }
    : { code: 'BRIDGE_ERROR', message: 'Bridge operation failed' };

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
    const upload = uploads.get(request.url ?? '');
    if (request.method !== 'POST' || !upload) {
      response.writeHead(404).end();
      return;
    }
    try {
      const result = await withUpload(request, (params, file) => dispatch(upload.name, upload.method, params, file));
      response.writeHead(200, { 'Content-Type': 'application/json' }).end(JSON.stringify({ result }));
    } catch (error) {
      response.writeHead(400, { 'Content-Type': 'application/json' }).end(JSON.stringify({ error: details(error) }));
    }
  });
  const sockets = new WebSocketServer({ noServer: true, maxPayload: 0 });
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
      connection.on('pong', () => { alive = true; });
      connection.on('error', () => connection.terminate());
      connection.on('close', () => {
        if (client !== connection) return;
        client = undefined;
        for (const module of modules.values()) module.disconnect?.();
      });
      connection.on('message', (bytes, binary) => {
        void (async () => {
          if (connection.readyState !== WebSocket.OPEN) return;
          let id: string | undefined;
          try {
            if (binary) throw new RpcError('BAD_REQUEST', 'Expected JSON text');
            const request: unknown = JSON.parse(bytes.toString());
            if (!request || typeof request !== 'object') throw new RpcError('BAD_REQUEST', 'Invalid request');
            const envelope = request as Record<string, unknown>;
            if (envelope.type !== 'request' || typeof envelope.id !== 'string')
              throw new RpcError('BAD_REQUEST', 'Invalid request');
            id = envelope.id;
            if (typeof envelope.module !== 'string' || typeof envelope.method !== 'string'
              || !envelope.params || typeof envelope.params !== 'object' || Array.isArray(envelope.params)) {
              throw new RpcError('BAD_REQUEST', 'Invalid request');
            }
            const result = await dispatch(envelope.module, envelope.method, envelope.params as Record<string, unknown>);
            if (connection.readyState === WebSocket.OPEN)
              connection.send(JSON.stringify({ type: 'response', id, result }));
          } catch (error) {
            if (!id) {
              connection.close(1008, 'Invalid request');
              return;
            }
            if (connection.readyState === WebSocket.OPEN)
              connection.send(JSON.stringify({ type: 'response', id, error: details(error) }));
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
    async close() {
      clearInterval(heartbeat);
      client?.terminate();
      client = undefined;
      sockets.close();
      if (server.listening) await new Promise<void>((resolve, reject) =>
        server.close(error => error ? reject(error) : resolve()));
      await Promise.all(Array.from(modules.values(), module => module.close?.()));
    },
  };
};
