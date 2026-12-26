import { randomUUID } from 'node:crypto';
import type { TelegramAttachment, TelegramEntity } from './types.js';

// 列表缩进、表格转义都会改变字符位置。先标记实体边界，排版结束后再按 UTF-16 计算偏移。
export class RichEntities {
  private readonly attachments: TelegramAttachment[] = [];
  private prefix?: string;
  private readonly entities: TelegramEntity[] = [];

  attachment(media: TelegramAttachment, mediaKey: string): string {
    const attachmentIndex = this.attachments.push({ ...media, mediaKey }) - 1;
    return this.mark('[Attachment]', { type: 'attachment', attachmentIndex });
  }

  mark(text: string, entity: Omit<TelegramEntity, 'offset' | 'length'>): string {
    if (!text) return '';
    const index = this.entities.push({ ...entity, offset: -1, length: 0 }) - 1;
    this.prefix ??= randomUUID();
    const marker = `${this.prefix}:${index}:`;
    return marker + text + marker;
  }

  finish(markdown: string) {
    if (!this.prefix) return { text: markdown, entities: [], attachments: [] };
    const markers = new RegExp(this.prefix + ':(\\d+):', 'g');
    let text = '';
    let start = 0;
    for (const match of markdown.matchAll(markers)) {
      text += markdown.slice(start, match.index);
      start = match.index + match[0].length;
      const entity = this.entities[Number(match[1])]!;
      if (entity.offset < 0) entity.offset = text.length;
      else entity.length = text.length - entity.offset;
    }
    text += markdown.slice(start);
    const entities = this.entities.filter(e => e.length > 0).sort((a, b) => a.offset - b.offset);
    return { text, entities, attachments: this.attachments };
  }
}

export const escapeText = (value: string): string =>
  value.replace(/([\\`*_[\]<>#|])/g, '\\$1');

export const escapeLinkDestination = (value: string): string =>
  value.replaceAll(' ', '%20').replaceAll('>', '%3E');

export const link = (text: string, url: string) => `[${text}](<${escapeLinkDestination(url)}>)`;
export const math = (source: string) => `$$\n${source}\n$$`;

export const code = (body: string, language?: string): string => {
  const longest = (body.match(/`+/g) ?? []).reduce((max, run) => Math.max(max, run.length), 0);
  const fence = '`'.repeat(Math.max(language === undefined ? 1 : 3, longest + 1));
  if (language !== undefined) return `${fence}${language}\n${body}\n${fence}`;
  const pad = /^`|`$/.test(body) ? ' ' : '';
  return fence + pad + body + pad + fence;
};

export const paragraphs = (...parts: string[]) => parts.filter(Boolean).join('\n\n');

export const quote = (body: string, credit = '') =>
  [body, credit && `— ${credit}`].filter(Boolean).join('\n').replace(/^/gm, '> ');

export const listItem = (body: string, label: string, checkbox?: boolean, checked?: boolean) => {
  const bullet = !label || /^[•◦▪-]$/.test(label) ? '-' : label;
  const prefix = bullet + ' ' + (checkbox ? checked ? '[x] ' : '[ ] ' : '');
  return prefix + body.replaceAll('\n', '\n' + ' '.repeat(prefix.length));
};

interface Cell {
  text?: string;
  header?: boolean;
  colspan?: number;
  rowspan?: number;
}

export const table = (title: string, rows: Cell[][]): string => {
  if (!rows.length) return title;
  const complex = rows.some((row, i) => row.length !== rows[0]!.length || row.some(cell =>
    (cell.colspan ?? 1) > 1 || (cell.rowspan ?? 1) > 1 || (i > 0 && cell.header)));
  const caption = title && `**${title}**`;
  if (complex) {
    const body = rows.map(row => '<tr>' + row.map(cell => {
      if (cell.text === undefined) return '';
      const tag = cell.header ? 'th' : 'td';
      const spans = (cell.colspan ? ` colspan="${cell.colspan}"` : '')
        + (cell.rowspan ? ` rowspan="${cell.rowspan}"` : '');
      const value = cell.text.replaceAll('&', '&amp;').replaceAll('<', '&lt;').replaceAll('>', '&gt;');
      return `<${tag}${spans}>${value}</${tag}>`;
    }).join('') + '</tr>').join('\n');
    return paragraphs(caption, `<table>\n${body}\n</table>`);
  }
  const width = rows[0]!.length;
  if (!width) return title;
  const lines = rows.map(row => {
    const values = row.map(cell => (cell.text ?? '').replace(/(?<!\\)\|/g, '\\|').replaceAll('\n', '<br>'));
    return '| ' + values.join(' | ') + ' |';
  });
  if (!rows[0]!.some(cell => cell.header)) lines.unshift('| ' + ' | '.repeat(width));
  lines.splice(1, 0, '| ' + Array<string>(width).fill('---').join(' | ') + ' |');
  return paragraphs(caption, lines.join('\n'));
};
