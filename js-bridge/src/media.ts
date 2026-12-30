import { parseUniqueFileId, tdFileId } from '@mtcute/file-id';
import { Api } from 'teleproto';
import type { Message, PhotoSize } from 'grammy/types';
import type { TelegramAttachment } from './types.js';
import { RpcError } from './bridge.js';

// file_id 是 Bot 下载凭据。file_unique_id 中的照片或文档 ID 才能与 UserBot 看到的对象对应。
export function botMediaKey(uniqueId: string): string {
  try {
    const parsed = parseUniqueFileId(uniqueId);
    if (parsed.type === tdFileId.UniqueFileIdType.Photo && parsed.location._ === 'photoId')
      return `photo:${parsed.location.id}`;
    if (parsed.type === tdFileId.UniqueFileIdType.Document) return `document:${parsed.id}`;
  } catch {
    // 未知版本仍可在 Bot 缓存有效时按原始标识取回。
  }
  return `bot:${uniqueId}`;
}

export const botPhoto = (photo: PhotoSize, hasSpoiler?: boolean): TelegramAttachment => ({
  type: 'photo', fileId: photo.file_id, mediaKey: botMediaKey(photo.file_unique_id), fileSize: photo.file_size, width: photo.width, height: photo.height, hasSpoiler,
});

type DocumentKind = Exclude<TelegramAttachment['type'], 'photo'>;

function botMimeType(media: NonNullable<Message[DocumentKind]>): string | undefined {
  if ('is_video' in media) {
    if (media.is_video) return 'video/webm';
    if (media.is_animated) return 'application/x-tgsticker';
    return 'image/webp';
  }
  return 'mime_type' in media ? media.mime_type : undefined;
}

export const botDocument = (
  type: DocumentKind, media: NonNullable<Message[DocumentKind]>, hasSpoiler?: boolean,
): TelegramAttachment => ({
  type, fileId: media.file_id, mediaKey: botMediaKey(media.file_unique_id), fileSize: media.file_size,
  fileName: 'file_name' in media ? media.file_name : undefined,
  mimeType: botMimeType(media),
  width: 'width' in media ? media.width : 'length' in media ? media.length : undefined,
  height: 'height' in media ? media.height : 'length' in media ? media.length : undefined,
  duration: 'duration' in media ? media.duration : undefined,
  stickerSetId: 'set_name' in media ? media.set_name : undefined,
  fallbackEmoji: 'emoji' in media ? media.emoji : undefined,
  hasSpoiler,
});

export function gramPhoto(photo: Api.Photo, hasSpoiler?: boolean): TelegramAttachment {
  const sizes = photo.sizes.filter(size => size instanceof Api.PhotoSize || size instanceof Api.PhotoSizeProgressive);
  const largest = sizes.toSorted((left, right) => right.w * right.h - left.w * left.h)[0];
  const fileSize = largest instanceof Api.PhotoSizeProgressive ? largest.sizes.at(-1) : largest?.size;
  return { type: 'photo', mediaKey: `photo:${photo.id}`, fileSize, width: largest?.w, height: largest?.h, hasSpoiler };
}

export function gramDocument(document: Api.Document, hasSpoiler?: boolean): TelegramAttachment {
  const video = document.attributes.find(a => a instanceof Api.DocumentAttributeVideo);
  const audio = document.attributes.find(a => a instanceof Api.DocumentAttributeAudio);
  const sticker = document.attributes.find(a => a instanceof Api.DocumentAttributeSticker);
  const filename = document.attributes.find(a => a instanceof Api.DocumentAttributeFilename);
  const animated = document.attributes.some(a => a instanceof Api.DocumentAttributeAnimated);
  return {
    type: sticker ? 'sticker' : video?.roundMessage ? 'video_note' : animated ? 'animation'
      : video ? 'video' : audio?.voice ? 'voice' : audio ? 'audio' : 'document',
    mediaKey: `document:${document.id}`, fileSize: Number(document.size),
    mimeType: document.mimeType, fileName: filename?.fileName,
    width: video?.w, height: video?.h, duration: video?.duration ?? audio?.duration,
    stickerSetId: sticker?.stickerset instanceof Api.InputStickerSetShortName ? sticker.stickerset.shortName : undefined,
    fallbackEmoji: sticker?.alt || undefined,
    hasSpoiler,
  };
}

export async function mediaByKey(message: Api.Message, key: string): Promise<Api.MessageMediaPhoto | Api.MessageMediaDocument> {
  const media = message.media;
  if (media instanceof Api.MessageMediaPhoto && media.photo instanceof Api.Photo && `photo:${media.photo.id}` === key)
    return media;
  if (media instanceof Api.MessageMediaDocument && media.document instanceof Api.Document && `document:${media.document.id}` === key)
    return media;
  if (message.richMessage?.part) await message.fetchRichMessage();
  const page = message.richMessage;
  const photo = page?.photos.find(p => `photo:${p.id}` === key);
  if (photo instanceof Api.Photo) return new Api.MessageMediaPhoto({ photo });
  const document = page?.documents.find(d => `document:${d.id}` === key);
  if (document instanceof Api.Document) return new Api.MessageMediaDocument({ document });
  throw new RpcError('MEDIA_UNAVAILABLE', 'The requested media is unavailable in this message.');
}
