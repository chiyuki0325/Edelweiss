import { Api, Rich } from 'teleproto';
import { gramDocument, gramPhoto } from './media.js';
import {
  code, escapeLinkDestination, escapeText, link, listItem, math, paragraphs, quote, RichEntities, table,
} from './rich-markdown.js';

export const renderPageBlocks = (
  page: Api.Page | Api.RichMessage,
  photo?: (id: string, caption: string) => string,
) => {
  const entities = new RichEntities();
  const photos = new Map(page.photos.map(p => [String(p.id), p]));
  const documents = new Map(page.documents.map(d => [String(d.id), d]));

  const renderPhoto = (id: string, caption: string, spoiler?: boolean) => {
    if (photo) return photo(id, caption);
    const image = photos.get(id);
    const label = image instanceof Api.Photo ? entities.attachment(gramPhoto(image, spoiler), `photo:${id}`) : '[Photo]';
    return paragraphs(label, caption);
  };

  const media = (id: string, kind: string, caption: string, spoiler?: boolean) => {
    if (page instanceof Api.Page) return [caption, `[${kind} ${id}]`].filter(Boolean).join('\n');
    const doc = documents.get(id);
    const label = doc instanceof Api.Document
      ? entities.attachment(gramDocument(doc, spoiler), `document:${id}`) : `[${kind}]`;
    return paragraphs(label, caption);
  };

  //region 行内内容
  const renderRichText = (text: Api.TypeRichText): string => {
    if (text instanceof Api.TextEmpty) return '';
    if (text instanceof Api.TextPlain) return escapeText(text.text);
    if (text instanceof Api.TextBold) return `**${renderRichText(text.text)}**`;
    if (text instanceof Api.TextItalic) return `*${renderRichText(text.text)}*`;
    if (text instanceof Api.TextUnderline) return `<u>${renderRichText(text.text)}</u>`;
    if (text instanceof Api.TextStrike) return `~~${renderRichText(text.text)}~~`;
    if (text instanceof Api.TextFixed) return code(Rich.renderRichText(text.text, 'text'));
    if (text instanceof Api.TextUrl)
      return link(renderRichText(text.text), text.url);
    if (text instanceof Api.TextEmail)
      return link(renderRichText(text.text), 'mailto:' + text.email);
    if (text instanceof Api.TextAutoUrl || text instanceof Api.TextAutoEmail || text instanceof Api.TextAutoPhone) {
      const prefix = text instanceof Api.TextAutoEmail ? 'mailto:' : text instanceof Api.TextAutoPhone ? 'tel:' : '';
      return link(renderRichText(text.text), prefix + Rich.renderRichText(text.text, 'text'));
    }
    if (text instanceof Api.TextConcat) return text.texts.map(renderRichText).join('');
    if (text instanceof Api.TextSubscript) return `<sub>${renderRichText(text.text)}</sub>`;
    if (text instanceof Api.TextSuperscript) return `<sup>${renderRichText(text.text)}</sup>`;
    if (text instanceof Api.TextMarked) return `==${renderRichText(text.text)}==`;
    if (text instanceof Api.TextPhone)
      return link(renderRichText(text.text), 'tel:' + text.phone);
    if (text instanceof Api.TextImage) return `[Inline image ${text.w}x${text.h}]`;
    if (text instanceof Api.TextMath) return `$${text.source}$`;
    if (text instanceof Api.TextCustomEmoji)
      return entities.mark(text.alt, { type: 'custom_emoji', customEmojiId: String(text.documentId) });
    if (text instanceof Api.TextMentionName)
      return entities.mark(renderRichText(text.text), { type: 'text_mention', userId: String(text.userId) });
    if (text instanceof Api.TextMention) return entities.mark(Rich.renderRichText(text, 'text'), { type: 'mention' });
    if (text instanceof Api.TextBotCommand) return entities.mark(Rich.renderRichText(text, 'text'), { type: 'bot_command' });
    if (text instanceof Api.TextSpoiler) return `||${renderRichText(text.text)}||`;
    if (text instanceof Api.TextAnchor) {
      const body = renderRichText(text.text);
      return body ? `[^${text.name}]: ${body}` : `[^${text.name}]:`;
    }
    if (text instanceof Api.TextButton) return button(text);
    if ('text' in text) return renderRichText(text.text);
    return '[Unsupported rich text]';
  };

  const captionText = (caption: Api.TypePageCaption): string => {
    if (!(caption instanceof Api.PageCaption)) return '';
    const text = renderRichText(caption.text);
    const credit = renderRichText(caption.credit);
    return [text, credit && `Credit: ${credit}`].filter(Boolean).join(' — ');
  };

  const button = (item: Api.TextButton | Api.PageButton) => {
    const label = renderRichText(item.text);
    return item.type instanceof Api.InlineButtonTypeUrl ? link(label, item.type.url) : `[Button: ${label}]`;
  };

  //endregion

  //region 块级内容
  const renderBlocks = (items: Api.TypePageBlock[]): string => paragraphs(...items.map(renderBlock));

  const renderBlock = (block: Api.TypePageBlock): string => {
    if (block instanceof Api.PageBlockHeading1 || block instanceof Api.PageBlockHeading2
      || block instanceof Api.PageBlockHeading3 || block instanceof Api.PageBlockHeading4
      || block instanceof Api.PageBlockHeading5 || block instanceof Api.PageBlockHeading6)
      return '#'.repeat(Number(block.className.at(-1))) + ' ' + renderRichText(block.text);
    if (block instanceof Api.PageBlockMath) return math(block.source);
    if (block instanceof Api.PageBlockThinking) return renderRichText(block.text);
    if (block instanceof Api.PageBlockButtonRow) return block.buttons.map(button).join(' ');
    if (block instanceof Api.PageBlockBlockquoteBlocks)
      return quote(renderBlocks(block.blocks), renderRichText(block.caption));
    if (block instanceof Api.PageBlockDocument)
      return media(String(block.documentId), 'Document', captionText(block.caption));
    if (block instanceof Api.PageBlockTitle) return `# ${renderRichText(block.text)}`;
    if (block instanceof Api.PageBlockSubtitle) return `## ${renderRichText(block.text)}`;
    if (block instanceof Api.PageBlockAuthorDate) {
      const author = renderRichText(block.author);
      const date = block.publishedDate > 0 ? new Date(block.publishedDate * 1000).toISOString().slice(0, 10) : '';
      return [author, date].filter(Boolean).join(' · ');
    }
    if (block instanceof Api.PageBlockHeader) return `## ${renderRichText(block.text)}`;
    if (block instanceof Api.PageBlockSubheader) return `### ${renderRichText(block.text)}`;
    if (block instanceof Api.PageBlockParagraph) return renderRichText(block.text);
    if (block instanceof Api.PageBlockPreformatted)
      return code(Rich.renderRichText(block.text, 'text'), block.language);
    if (block instanceof Api.PageBlockFooter) return `_${renderRichText(block.text)}_`;
    if (block instanceof Api.PageBlockDivider) return '---';
    if (block instanceof Api.PageBlockAnchor) return `[^${block.name}]:`;
    if (block instanceof Api.PageBlockList || block instanceof Api.PageBlockOrderedList) {
      const ordered = block instanceof Api.PageBlockOrderedList;
      let number = ordered ? block.start ?? (block.reversed ? block.items.length : 1) : 1;
      return block.items.map(item => {
        if ('value' in item && item.value != null) number = item.value;
        let label = ordered ? `${number}.` : '-';
        if ('num' in item && item.num) label = item.num.endsWith('.') ? item.num : item.num + '.';
        number += ordered && block.reversed ? -1 : 1;
        const body = 'text' in item ? renderRichText(item.text) : renderBlocks(item.blocks);
        return listItem(body, label, item.checkbox, item.checked);
      }).join('\n');
    }
    if (block instanceof Api.PageBlockBlockquote || block instanceof Api.PageBlockPullquote)
      return quote(renderRichText(block.text), renderRichText(block.caption));
    if (block instanceof Api.PageBlockPhoto)
      return renderPhoto(block.photoId.toString(), captionText(block.caption), block.spoiler);
    if (block instanceof Api.PageBlockVideo)
      return media(String(block.videoId), 'Video', captionText(block.caption), block.spoiler);
    if (block instanceof Api.PageBlockAudio)
      return media(String(block.audioId), 'Audio', captionText(block.caption));
    if (block instanceof Api.PageBlockCover) return renderBlock(block.cover);
    if (block instanceof Api.PageBlockEmbed) {
      const poster = block.posterPhotoId
        ? renderPhoto(block.posterPhotoId.toString(), 'Embed poster')
        : '';
      const link = block.url ? `[Embedded content](<${escapeLinkDestination(block.url)}>)` : '[Embedded content]';
      return [poster, link, captionText(block.caption)].filter(Boolean).join('\n');
    }
    if (block instanceof Api.PageBlockEmbedPost) {
      const header = `[Embedded post by ${escapeText(block.author)}](<${escapeLinkDestination(block.url)}>)`;
      return [header, renderBlocks(block.blocks), captionText(block.caption)].filter(Boolean).join('\n\n');
    }
    if (block instanceof Api.PageBlockCollage || block instanceof Api.PageBlockSlideshow)
      return [renderBlocks(block.items), captionText(block.caption)].filter(Boolean).join('\n\n');
    if (block instanceof Api.PageBlockChannel) {
      const channel = block.channel;
      return 'title' in channel ? `Channel: ${escapeText(channel.title)}` : '[Telegram channel]';
    }
    if (block instanceof Api.PageBlockKicker) return `**${renderRichText(block.text)}**`;
    if (block instanceof Api.PageBlockTable) {
      const rows = block.rows.map(row => row.cells.map(cell => ({
        text: cell.text ? renderRichText(cell.text) : undefined,
        header: cell.header, colspan: cell.colspan, rowspan: cell.rowspan,
      })));
      return table(renderRichText(block.title), rows);
    }
    if (block instanceof Api.PageBlockDetails)
      return [`**${renderRichText(block.title)}**`, renderBlocks(block.blocks)].filter(Boolean).join('\n\n');
    if (block instanceof Api.PageBlockRelatedArticles) {
      const articles = block.articles.map(article => {
        const label = escapeText(article.title ?? article.description ?? article.url);
        return `- [${label}](<${escapeLinkDestination(article.url)}>)`;
      }).join('\n');
      return [`## ${renderRichText(block.title)}`, articles].filter(Boolean).join('\n\n');
    }
    if (block instanceof Api.PageBlockMap) {
      const caption = captionText(block.caption);
      if (!(block.geo instanceof Api.GeoPoint)) return [caption, '[Map]'].filter(Boolean).join('\n');
      const mapUrl = `https://www.openstreetmap.org/?mlat=${block.geo.lat}&mlon=${block.geo.long}#map=${block.zoom}/${block.geo.lat}/${block.geo.long}`;
      return [caption, `[Map: ${block.geo.lat}, ${block.geo.long}](<${mapUrl}>)`].filter(Boolean).join('\n');
    }
    return `[Unsupported block: ${block.className}]`;
  };
  //endregion

  return entities.finish(renderBlocks(page.blocks).trim());
};
