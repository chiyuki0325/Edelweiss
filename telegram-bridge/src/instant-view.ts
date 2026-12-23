import { randomUUID } from 'node:crypto';
import { Api, type TelegramClient } from 'teleproto';
import { renderPageBlocks } from './page-blocks.js';
import { RpcError } from './bridge.js';

const EMPTY_RETRY_DELAY_MS = 500;
const POSITIVE_DECIMAL = /^[1-9]\d*$/;

type InstantViewClient = Pick<TelegramClient, 'invoke'>;
type InstantViewDownloadClient = Pick<TelegramClient, 'invoke' | 'downloadMedia'>;

export interface InstantViewPhoto {
  token: string;
  photoId: string;
}

interface RenderState {
  photoIds: ReadonlySet<string>;
  tokens: Map<string, string>;
  photos: InstantViewPhoto[];
}

const sleep = async (milliseconds: number): Promise<void> =>
  await new Promise(resolve => setTimeout(resolve, milliseconds));

const requireHttpUrl = (value: string): string => {
  let url: URL;
  try {
    url = new URL(value);
  } catch {
    throw new RpcError('BAD_REQUEST', 'Invalid Instant View URL');
  }
  if (url.protocol !== 'http:' && url.protocol !== 'https:')
    throw new RpcError('BAD_REQUEST', 'Instant View URL must use HTTP or HTTPS');
  return url.toString();
};

const unwrapInstantView = (result: Api.messages.WebPage): { title?: string; page: Api.Page } | undefined => {
  const webpage = result.webpage;
  if (!(webpage instanceof Api.WebPage) || !webpage.cachedPage) return undefined;
  return { page: webpage.cachedPage, ...(webpage.title ? { title: webpage.title } : {}) };
};

// Telegram 首次查询可能只给 pending / empty 的占位页面，等一下再问一次。
const fetchInstantViewPage = async (
  client: InstantViewClient,
  url: string,
): Promise<{ title?: string; page: Api.Page } | undefined> => {
  const first = await client.invoke(new Api.messages.GetWebPage({ url, hash: 0 }));
  const ready = unwrapInstantView(first);
  if (ready) return ready;

  if (!(first.webpage instanceof Api.WebPageEmpty) && !(first.webpage instanceof Api.WebPagePending))
    return undefined;

  await sleep(EMPTY_RETRY_DELAY_MS);
  return unwrapInstantView(await client.invoke(new Api.messages.GetWebPage({ url, hash: 0 })));
};

// 图片只发占位 token，Kotlin 侧换成自己的 image_id；token 带随机 UUID，页面正文不可能撞上。
const renderPhoto = (photoId: string, caption: string, state: RenderState): string => {
  if (!state.photoIds.has(photoId))
    return caption || `[Unavailable Instant View photo ${photoId}]`;
  let token = state.tokens.get(photoId);
  if (!token) {
    token = `instant-view-photo:${randomUUID()}`;
    state.tokens.set(photoId, token);
    state.photos.push({ token, photoId });
  }
  return `![${caption || 'Instant View photo'}](<${token}>)`;
};

const renderInstantViewMarkdown = (page: Api.Page): { content: string; photos: InstantViewPhoto[] } => {
  const state: RenderState = {
    photoIds: new Set(page.photos
      .filter((photo): photo is Api.Photo => photo instanceof Api.Photo)
      .map(photo => photo.id.toString())),
    tokens: new Map(),
    photos: [],
  };
  const content = renderPageBlocks(page, (id, caption) => renderPhoto(id, caption, state)).text;
  return { content, photos: state.photos };
};

/** 取地址的 Instant View 页面并渲染成 markdown；Telegram 没有这个地址的 Instant View 时返回 undefined。 */
export const fetchInstantView = async (
  client: InstantViewClient,
  url: string,
): Promise<{ title?: string; content: string; photos: InstantViewPhoto[] } | undefined> => {
  const result = await fetchInstantViewPage(client, url);
  if (!result) return undefined;
  const rendered = renderInstantViewMarkdown(result.page);
  return { ...(result.title ? { title: result.title } : {}), ...rendered };
};

/** 按页面地址与 photoId 重新取 Instant View 并下载对应照片。 */
export const downloadInstantViewPhoto = async (
  client: InstantViewDownloadClient,
  pageUrl: string,
  photoId: string,
): Promise<Buffer> => {
  if (!POSITIVE_DECIMAL.test(photoId)) throw new RpcError('BAD_REQUEST', 'Invalid Instant View photo ID');
  const result = await fetchInstantViewPage(client, requireHttpUrl(pageUrl));
  if (!result) throw new RpcError('MEDIA_UNAVAILABLE', 'Instant View is no longer available for this URL.');

  const photo = result.page.photos.find(
    (candidate): candidate is Api.Photo => candidate instanceof Api.Photo && candidate.id.toString() === photoId,
  );
  if (!photo) throw new RpcError('MEDIA_UNAVAILABLE', `Instant View photo ${photoId} is no longer in this page.`);

  let downloaded: unknown;
  try {
    downloaded = await client.downloadMedia(new Api.MessageMediaPhoto({ photo }), {});
  } catch {
    throw new RpcError('MEDIA_UNAVAILABLE', `Failed to download Instant View photo ${photoId}.`);
  }
  if (!Buffer.isBuffer(downloaded) || downloaded.length === 0)
    throw new RpcError('MEDIA_UNAVAILABLE', `Failed to download Instant View photo ${photoId}.`);
  return downloaded;
};
