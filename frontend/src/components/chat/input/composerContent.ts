import {
  $createLineBreakNode,
  $createParagraphNode,
  $createTextNode,
  $getRoot,
  $getSelection,
  $isElementNode,
  $isRangeSelection,
  $isTextNode,
  ElementNode,
  IS_BOLD,
  IS_ITALIC,
  LexicalEditor,
  LexicalNode,
} from 'lexical';
import { $createListItemNode, $createListNode, $isListItemNode, $isListNode, ListItemNode, ListNode } from '@lexical/list';
import type { ChatAttachment, NoteFormatting } from '../../../types/chat';
import {
  escapeListStarts,
  formatMarkdownBlocks,
  isEmptyListItem,
  isListStart,
  parseMarkdownLists,
  type MarkdownList,
  type MarkdownListBlock,
} from '../shared/markdownLists';
import { $createImageNode } from './ImageNode';
import { $createReferenceNode, type ReferenceKind } from './ReferenceNode';

// Marks the selection while the composer is rebuilt from its text.
const CARET = '\uE000';

const NOTE_FORMATS = IS_BOLD | IS_ITALIC;

interface InlineFormatting {
  ranges: NoteFormatting;
  // List edits rebuild the selected blocks. Record the caret in the same coordinates as the styles.
  caret?: number;
  select?: () => void;
}

function textReader(styles?: InlineFormatting) {
  let offset = 0;
  return (node: LexicalNode) => {
    const text = node.getTextContent();
    if (styles && $isTextNode(node)) {
      const format = node.getFormat() & NOTE_FORMATS;
      if (format && text) styles.ranges.push([offset, offset + text.length, format]);
      if (styles.caret === -1 && text.includes(CARET)) styles.caret = offset + text.indexOf(CARET);
      offset += text.length;
    }
    return text;
  };
}

/** The composer content as prompt text: lists in Markdown and inline attachments as placeholders. */
export function $composerText(styles?: InlineFormatting): string {
  const read = textReader(styles);
  return formatMarkdownBlocks($getRoot().getChildren().map((block): MarkdownListBlock => {
    if ($isListNode(block)) return { type: 'list', list: $markdownList(block, read) };
    const text = styles && $isElementNode(block) ? block.getChildren().map(read).join('') : block.getTextContent();
    return { type: 'text', text };
  }));
}

export function restoreComposerContent(
  editor: LexicalEditor,
  inputValue: string,
  attachments: ChatAttachment[],
  onUpdate?: () => void,
  selectEnd = true,
  formatting?: NoteFormatting
) {
  editor.update(() => {
    const root = $getRoot();
    root.clear();
    root.append(...$blockNodes(inputValue, attachments, formatting && { ranges: formatting }));
    if (selectEnd) root.selectEnd();
  }, { onUpdate });
}

/** Inserts prompt text at the selection. Lists in the text become lists. */
export function $insertComposerText(text: string, attachments: ChatAttachment[]) {
  if (!$isRangeSelection($getSelection())) $getRoot().selectEnd();
  const selection = $getSelection();
  if (!$isRangeSelection(selection)) return;
  // Text without lists goes in as it is, which leaves the rest of the composer as it was.
  const [first, ...rest] = parseMarkdownLists(text);
  if (first.type === 'text' && rest.length === 0) {
    selection.insertNodes($appendInline($createParagraphNode(), first.text, inlineContent(attachments)).getChildren());
    return;
  }

  selection.insertText(CARET);
  const edit: InlineFormatting = { ranges: [], caret: -1 };
  const content = $composerText(edit);
  const caret = content.indexOf(CARET);
  let before = content.slice(0, caret);
  const lineStart = before.lastIndexOf('\n') + 1;
  const line = before.slice(lineStart);
  // A list starts on a line of its own at the level of the line it goes into, and replaces an empty item.
  if (line.trim() && isListStart(text.split('\n', 1)[0])) {
    const indent = /^ */.exec(line)![0];
    before = isEmptyListItem(line) ? before.slice(0, lineStart) : `${before}\n`;
    text = text.replace(/^/gm, indent);
  }
  $replaceBlocks($getRoot().getChildren(), `${before}${text}${CARET}${content.slice(caret + CARET.length)}`, attachments, edit);
}

/** Turns the lines of the selected paragraph that start lists into lists, when the user has typed a list marker. */
export function $applyTypedListMarker(attachments: ChatAttachment[]) {
  const selection = $getSelection();
  if (!$isRangeSelection(selection)) return;
  const paragraph = selection.anchor.getNode().getTopLevelElementOrThrow();
  if (!parseMarkdownLists(paragraph.getTextContent()).some((block) => block.type === 'list')) return;
  selection.insertText(CARET);
  const edit: InlineFormatting = { ranges: [], caret: -1 };
  const text = paragraph.getChildren().map(textReader(edit)).join('');
  $replaceBlocks([paragraph], escapeListStarts(text, CARET), attachments, edit);
}

function $replaceBlocks(blocks: LexicalNode[], text: string, attachments: ChatAttachment[], edit: InlineFormatting) {
  const nodes = $blockNodes(text, attachments, edit);
  nodes.forEach((node) => blocks[0].insertBefore(node));
  blocks.forEach((block) => block.remove());
  edit.select?.();
}

function inlineContent(attachments: ChatAttachment[], styles?: InlineFormatting) {
  return { byId: new Map(attachments.map((item) => [item.id, item])), styles, offset: 0, index: 0 };
}

type InlineContent = ReturnType<typeof inlineContent>;

function $blockNodes(text: string, attachments: ChatAttachment[], styles?: InlineFormatting): ElementNode[] {
  const content = inlineContent(attachments, styles);
  return parseMarkdownLists(text).map((block) => block.type === 'list'
    ? $listNode(block.list, content)
    : $appendInline($createParagraphNode(), block.text, content));
}

function $markdownList(node: ListNode, read: (node: LexicalNode) => string): MarkdownList {
  const list: MarkdownList = { ordered: node.getListType() === 'number', start: node.getStart(), items: [] };
  for (const item of node.getChildren()) {
    if (!$isListItemNode(item)) continue;
    const children = item.getChildren();
    const text = children.filter((child) => !$isListNode(child)).map(read).join('');
    const lists = children.filter($isListNode).map((child) => $markdownList(child, read));
    const previous = list.items[list.items.length - 1];
    // Lexical holds the nested lists of an item in an item of their own after it.
    if (lists.length > 0 && !text && previous) {
      previous.lists.push(...lists);
    } else {
      list.items.push({ text, lists });
    }
  }
  return list;
}

function $listNode(list: MarkdownList, content: InlineContent): ListNode {
  const node = $createListNode(list.ordered ? 'number' : 'bullet', list.start);
  for (const item of list.items) {
    node.append($appendInline($createListItemNode(), item.text, content));
    for (const nested of item.lists) node.append($createListItemNode().append($listNode(nested, content)));
  }
  return node;
}

// Only text advances the formatting offset. Each range is consumed in document order.
function $appendText(element: ElementNode, text: string, content: InlineContent) {
  if (!text) return;
  const { styles, offset } = content;
  const end = offset + text.length;
  const limit = Math.min(end, styles?.caret ?? end);
  let pos = offset;
  while (styles && pos < limit && content.index < styles.ranges.length) {
    const range = styles.ranges[content.index];
    if (!Array.isArray(range) || range.length !== 3 || !range.every(Number.isSafeInteger)) break;
    const [from, to, format] = range;
    if (from >= limit) break;
    const start = Math.max(pos, from);
    const stop = Math.min(limit, to);
    if (start < stop) {
      if (pos < start) element.append($createTextNode(text.slice(pos - offset, start - offset)));
      element.append($createTextNode(text.slice(start - offset, stop - offset)).setFormat(format & NOTE_FORMATS));
      pos = stop;
    }
    if (to > limit) break;
    content.index++;
  }
  if (pos < end) element.append($createTextNode(text.slice(pos - offset)));
  content.offset = end;
}

function $appendInline<T extends ElementNode>(element: T, text: string, content: InlineContent): T {
  const { styles, byId } = content;
  let last = 0;
  for (const match of text.matchAll(/\n|\uE000|\[(image|code-ref|quote)-([a-z0-9-]+)]/g)) {
    const [token, kind, id] = match;
    $appendText(element, text.slice(last, match.index), content);
    last = match.index! + token.length;
    const attachment = byId.get(id);
    if (token === '\n') {
      element.append($createLineBreakNode());
    } else if (token === CARET && styles?.caret != null) {
      const at = element.getChildrenSize();
      const left = element.getLastChild();
      styles.select = () => $isTextNode(left) ? left.selectEnd() : element.select(at, at);
      // Skip inserted text or a consumed list marker and resume the original styles.
      content.offset = styles.caret + CARET.length;
      styles.caret = undefined;
    } else if (kind === 'image' && attachment?.mimeType.startsWith('image/')) {
      element.append($createImageNode(id));
    } else if (kind !== 'image' && attachment) {
      element.append($createReferenceNode(id, kind as ReferenceKind));
    } else {
      $appendText(element, token, content);
    }
  }
  $appendText(element, text.slice(last), content);
  return element;
}

/** The list item that holds the selection. */
export function $selectedListItem(): ListItemNode | null {
  const selection = $getSelection();
  for (let node = $isRangeSelection(selection) ? selection.anchor.getNode() : null; node; node = node.getParent()) {
    if ($isListItemNode(node)) return node;
  }
  return null;
}
