import type { RichBlock, RichBlockCaption, RichMessage, RichMessageButton, RichText } from 'grammy/types';
import { botMediaKey, botDocument, botPhoto } from './media.js';
import { code, escapeText, link, listItem, math, paragraphs, quote, RichEntities, table } from './rich-markdown.js';

const plain = (value: RichText): string => {
  if (typeof value === 'string') return value;
  if (Array.isArray(value)) return value.map(plain).join('');
  if (value.type === 'custom_emoji') return value.alternative_text;
  if (value.type === 'mathematical_expression') return value.expression;
  if (value.type === 'button') return plain(value.button.text);
  return 'text' in value ? plain(value.text) : '';
};

export const renderBotRichMessage = (message: RichMessage) => {
  const entities = new RichEntities();

  //region 行内内容
  const button = (item: RichMessageButton): string => {
    const label = inline(item.text);
    return 'url' in item ? link(label, item.url) : `[Button: ${label}]`;
  };

  const inline = (value: RichText): string => {
    if (typeof value === 'string') return escapeText(value);
    if (Array.isArray(value)) return value.map(inline).join('');
    switch (value.type) {
      case 'bold': return `**${inline(value.text)}**`;
      case 'italic': return `*${inline(value.text)}*`;
      case 'underline': return `<u>${inline(value.text)}</u>`;
      case 'strikethrough': return `~~${inline(value.text)}~~`;
      case 'spoiler': return `||${inline(value.text)}||`;
      case 'subscript': return `<sub>${inline(value.text)}</sub>`;
      case 'superscript': return `<sup>${inline(value.text)}</sup>`;
      case 'marked': return `==${inline(value.text)}==`;
      case 'code': return code(plain(value.text));
      case 'mathematical_expression': return `$${value.expression}$`;
      case 'custom_emoji': return entities.mark(value.alternative_text, {
        type: 'custom_emoji', customEmojiId: value.custom_emoji_id,
      });
      case 'text_mention': return entities.mark(inline(value.text), {
        type: 'text_mention', userId: String(value.user.id),
      });
      case 'mention':
      case 'bot_command': return entities.mark(plain(value.text), { type: value.type });
      case 'url': return link(inline(value.text), value.url);
      case 'email_address': return link(inline(value.text), 'mailto:' + value.email_address);
      case 'phone_number': return link(inline(value.text), 'tel:' + value.phone_number);
      case 'anchor': return `[^${value.name}]:`;
      case 'reference': return `[^${value.name}]: ${inline(value.text)}`;
      case 'anchor_link': return link(inline(value.text), '#' + value.anchor_name);
      case 'reference_link': return link(inline(value.text), '#' + value.reference_name);
      case 'button': return button(value.button);
      default: return 'text' in value ? inline(value.text) : '[Unsupported rich text]';
    }
  };

  const caption = (item?: RichBlockCaption): string => {
    if (!item) return '';
    const credit = item.credit && inline(item.credit);
    return [inline(item.text), credit && `Credit: ${credit}`].filter(Boolean).join(' — ');
  };
  //endregion

  //region 块级内容
  const blocks = (items: RichBlock[]): string => paragraphs(...items.map(block));

  const block = (item: RichBlock): string => {
    const kind = item.type;
    switch (kind) {
      case 'paragraph':
      case 'thinking': return inline(item.text);
      case 'heading': return '#'.repeat(item.size) + ' ' + inline(item.text);
      case 'pre': return code(plain(item.text), item.language ?? '');
      case 'footer': return `_${inline(item.text)}_`;
      case 'divider': return '---';
      case 'mathematical_expression': return math(item.expression);
      case 'anchor': return `[^${item.name}]:`;
      case 'list': return item.items.map(entry =>
        listItem(blocks(entry.blocks), entry.label, entry.has_checkbox, entry.is_checked)).join('\n');
      case 'blockquote': return quote(blocks(item.blocks), item.credit && inline(item.credit));
      case 'expandable_blockquote':
      case 'pullquote': return quote(inline(item.text), item.credit && inline(item.credit));
      case 'collage':
      case 'slideshow': return paragraphs(blocks(item.blocks), caption(item.caption));
      case 'buttons': return item.buttons.map(button).join(' ');
      case 'table': return table(item.caption ? inline(item.caption) : '', item.cells.map(row =>
        row.map(cell => ({
          text: cell.text === undefined ? undefined : inline(cell.text),
          header: cell.is_header, rowspan: cell.rowspan, colspan: cell.colspan,
        }))));
      case 'details': return paragraphs(`**${inline(item.summary)}**`, blocks(item.blocks));
      case 'map': {
        const { latitude, longitude } = item.location;
        const url = `https://www.openstreetmap.org/?mlat=${latitude}&mlon=${longitude}#map=${item.zoom}/${latitude}/${longitude}`;
        return [caption(item.caption), link(`Map: ${latitude}, ${longitude}`, url)].filter(Boolean).join('\n');
      }
      case 'photo': {
        const photo = item.photo.at(-1);
        const label = photo ? entities.attachment(botPhoto(photo, item.has_spoiler), botMediaKey(photo.file_unique_id)) : '[Photo]';
        return paragraphs(label, caption(item.caption));
      }
      case 'animation':
      case 'audio':
      case 'document':
      case 'video':
      case 'voice_note': {
        const media = kind === 'animation' ? item.animation : kind === 'audio' ? item.audio
          : kind === 'document' ? item.document : kind === 'video' ? item.video : item.voice_note;
        const attachment = botDocument(kind === 'voice_note' ? 'voice' : kind, media, 'has_spoiler' in item && item.has_spoiler);
        return paragraphs(entities.attachment(attachment, botMediaKey(media.file_unique_id)), caption(item.caption));
      }
      default: return `[Unsupported block: ${kind}]`;
    }
  };
  //endregion

  return entities.finish(blocks(message.blocks).trim());
};
