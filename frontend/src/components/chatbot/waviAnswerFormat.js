/**
 * Layout-only structure for a Wavi reply. The backend composes every answer (records, statuses, hours and totals
 * are computed and authorized there). This module only splits the text the server sent into blocks, IN THE ORDER THE
 * SERVER WROTE THEM: paragraphs, bulleted or numbered lists (nested by indentation) and pipe tables. It never adds,
 * removes, reorders or reinterprets a word: no status badges, no inferred fields. Every character shown is the
 * server's own, apart from bullet markers, table borders, heading "#" marks and paired "**" emphasis markers, which
 * are shown as layout instead. A numbered row keeps its own number.
 */

const ITEM = /^([ \t]*)([-*+•]|\d{1,3}[.)])[ \t]+(\S.*)$/;
const TABLE_ROW = /^\s*\|.*\|\s*$/;
const TABLE_RULE = /^\s*\|?\s*:?-{3,}:?\s*(\|\s*:?-{3,}:?\s*)*\|?\s*$/;
const HEADING = /^\s{0,3}#{1,6}\s+(\S.*)$/;

const indentOf = (whitespace) => whitespace.replace(/\t/g, '    ').length;
const cells = (row) => row.trim().replace(/^\|/, '').replace(/\|$/, '').split('|').map((cell) => cell.trim());
const lastItem = (list) => list.items[list.items.length - 1];
const newList = (ordered) => ({ type: 'list', ordered, title: null, items: [] });

/**
 * The reply as ordered blocks:
 * - { type: 'paragraph', text, role }: role 'lead' (before any list or table), 'title' (a "#" heading) or 'note'
 *   (any other line after a list or table);
 * - { type: 'list', ordered, title, items: [{ marker, text, parts }] }: marker is the server's own number ("1.")
 *   for numbered rows; parts are what is indented under the row, in order: { line } continuation lines and
 *   { list } nested lists;
 * - { type: 'table', title, header, rows }: header is null when the table has no separator row.
 * A line that introduces a list or table ("By submission:") is that block's title, so it is never shown apart from
 * it; the reply's first line stays the lead even when it introduces a list.
 */
export function answerBlocks(text) {
  const lines = (typeof text === 'string' ? text : '').replace(/\r\n?/g, '\n').split('\n').map((line) => line.trimEnd());
  const blocks = [];
  let stack = []; // open lists, outermost first: { indent, list }
  let structured = false;
  let title = null; // a line waiting for the list or table it introduces

  const place = (block) => {
    block.title = title;
    title = null;
    blocks.push(block);
  };
  // A title whose list or table never came (a lone "|" line) is shown as the line it is.
  const flushTitle = () => {
    if (title !== null) blocks.push({ type: 'paragraph', text: title, role: structured ? 'note' : 'lead' });
    title = null;
  };
  const nextLine = (from) => {
    for (let index = from + 1; index < lines.length; index += 1) if (lines[index].trim()) return lines[index];
    return null;
  };

  for (let index = 0; index < lines.length; index += 1) {
    const line = lines[index];
    if (!line.trim()) continue;

    if (TABLE_ROW.test(line) && index + 1 < lines.length
        && (TABLE_RULE.test(lines[index + 1]) || TABLE_ROW.test(lines[index + 1]))) {
      stack = [];
      const table = { type: 'table', title: null, header: null, rows: [] };
      if (TABLE_RULE.test(lines[index + 1])) {
        table.header = cells(line);
        index += 1;
      } else {
        table.rows.push(cells(line));
      }
      while (index + 1 < lines.length && TABLE_ROW.test(lines[index + 1])) {
        index += 1;
        if (!TABLE_RULE.test(lines[index])) table.rows.push(cells(lines[index]));
      }
      place(table);
      structured = true;
      continue;
    }

    const item = line.match(ITEM);
    if (item) {
      const indent = indentOf(item[1]);
      const ordered = /\d/.test(item[2]);
      const entry = { marker: ordered ? item[2] : null, text: item[3], parts: [] };
      while (stack.length && stack[stack.length - 1].indent > indent) stack.pop();
      let top = stack[stack.length - 1];
      // A different kind of list at the same depth starts a new list there.
      if (top && top.indent === indent && top.list.ordered !== ordered) {
        stack.pop();
        top = stack[stack.length - 1];
      }
      if (top && top.indent === indent) {
        top.list.items.push(entry);
      } else {
        const list = newList(ordered);
        list.items.push(entry);
        if (top) lastItem(top.list).parts.push({ list });
        else place(list);
        stack.push({ indent, list });
      }
      structured = true;
      continue;
    }

    const indent = indentOf(line.match(/^[ \t]*/)[0]);
    if (stack.length && indent > stack[0].indent) {
      // An indented line under a row continues that row (the deepest open row it is indented under), after
      // anything already under it; a nested list above it is closed, so rows after it start a new one.
      let level = stack.length - 1;
      while (level > 0 && stack[level].indent >= indent) level -= 1;
      stack = stack.slice(0, level + 1);
      lastItem(stack[level].list).parts.push({ line: line.trim() });
      continue;
    }

    stack = [];
    flushTitle();
    const heading = line.match(HEADING);
    const content = heading ? heading[1] : line.trim();
    const next = nextLine(index);
    const introduces = next !== null && (ITEM.test(next) || TABLE_ROW.test(next));
    if (introduces && blocks.length > 0) {
      title = content;
    } else {
      blocks.push({ type: 'paragraph', text: content, role: heading ? 'title' : structured ? 'note' : 'lead' });
    }
  }
  flushTitle();
  return blocks;
}

/** True when the reply has a list or a table; otherwise it is shown as plain text, exactly as sent. */
export const isStructured = (blocks) => blocks.some((block) => block.type !== 'paragraph');

/**
 * Every piece of text the blocks show, in display order. The tests use it to prove that nothing is added, dropped
 * or moved: it must equal the reply's own text pieces in the reply's own order.
 */
export function blockTexts(blocks) {
  const out = [];
  const walk = (list) => {
    for (const row of list.items) {
      if (row.marker) out.push(row.marker);
      out.push(row.text);
      for (const part of row.parts) {
        if (part.list) walk(part.list);
        else out.push(part.line);
      }
    }
  };
  for (const block of blocks) {
    if (block.type === 'paragraph') {
      out.push(block.text);
      continue;
    }
    if (block.title) out.push(block.title);
    if (block.type === 'list') walk(block);
    else [block.header, ...block.rows].filter(Boolean).forEach((row) => out.push(...row));
  }
  return out;
}

/** Lists longer than this open on the first COLLAPSED_ROWS rows, with "Show all" for the rest. */
export const COLLAPSE_AFTER = 6;
export const COLLAPSED_ROWS = 4;

/**
 * Text split into plain and bold parts from paired "**" markers. An unpaired marker is dropped rather than shown
 * as stray asterisks; the words themselves are never changed.
 */
export function emphasisParts(text) {
  const source = typeof text === 'string' ? text : '';
  const parts = [];
  const pattern = /\*\*(.+?)\*\*/g;
  let last = 0;
  let match;
  while ((match = pattern.exec(source)) !== null) {
    if (match.index > last) parts.push({ text: source.slice(last, match.index), bold: false });
    parts.push({ text: match[1], bold: true });
    last = match.index + match[0].length;
  }
  if (last < source.length) parts.push({ text: source.slice(last), bold: false });
  return parts.map((part) => ({ ...part, text: part.text.replace(/\*\*/g, '') })).filter((part) => part.text);
}

/**
 * A user-facing message for a failed chat request, from the HTTP status only (no server text is echoed). Returns
 * { text, retry }: whether sending the same question again can help.
 */
export function chatErrorMessage(error) {
  const status = error?.response?.status;
  if (status === 401) return { text: 'Your Waypoint session has expired. Please sign in again to continue.', retry: false };
  if (status === 403) return { text: "Your account doesn't have access to that. Wavy only shows what your role can see.", retry: false };
  if (status === 429) return { text: 'Wavy is getting a lot of questions right now. Please wait a moment and try again.', retry: true };
  if (status === 400) return { text: "Wavy couldn't read that message. Please rephrase it and try again.", retry: false };
  return { text: 'The Waypoint Assistant is temporarily unavailable. Please try again shortly.', retry: true };
}
