import { useId, useState } from 'react';
import { COLLAPSE_AFTER, COLLAPSED_ROWS, answerBlocks, emphasisParts, isStructured } from './waviAnswerFormat';

/** The server's words, with paired "**" emphasis shown as bold. Nothing else is added or inferred. */
function Text({ text }) {
  return emphasisParts(text).map((part, index) => (part.bold ? <strong key={index}>{part.text}</strong> : part.text));
}

/** One row: the server's own number for a numbered row, its text, then its continuation lines and nested lists in order. */
function Row({ row }) {
  return (
    <li className="wp-wavi-row">
      {row.marker && <span className="wp-wavi-row__number">{row.marker} </span>}
      <Text text={row.text} />
      {row.parts.map((part, index) => (part.list
        ? <Rows key={index} list={part.list} nested />
        : <span key={index} className="wp-wavi-row__more"><Text text={part.line} /></span>))}
    </li>
  );
}

function Rows({ list, nested = false, id, limit }) {
  const Tag = list.ordered ? 'ol' : 'ul';
  const rows = limit ? list.items.slice(0, limit) : list.items;
  return (
    <Tag id={id} className={`wp-wavi-rows${nested ? ' wp-wavi-rows--nested' : ''}`}>
      {rows.map((row, index) => <Row key={index} row={row} />)}
    </Tag>
  );
}

function AnswerList({ list }) {
  const [expanded, setExpanded] = useState(false);
  const listId = useId();
  const collapsible = list.items.length > COLLAPSE_AFTER;
  return (
    <div className="wp-wavi-group">
      {list.title && <p className="wp-wavi-group__title"><Text text={list.title} /></p>}
      <Rows list={list} id={listId} limit={collapsible && !expanded ? COLLAPSED_ROWS : 0} />
      {collapsible && (
        <button type="button" className="wp-wavi-toggle" aria-expanded={expanded} aria-controls={listId}
          onClick={() => setExpanded(!expanded)}>
          {expanded ? 'Show fewer' : `Show all ${list.items.length}`}
        </button>
      )}
    </div>
  );
}

function AnswerTable({ table }) {
  return (
    <div className="wp-wavi-group">
      {table.title && <p className="wp-wavi-group__title"><Text text={table.title} /></p>}
      <div className="wp-wavi-table-wrap">
        <table className="wp-wavi-table">
          {table.header && (
            <thead><tr>{table.header.map((cell, index) => <th key={index} scope="col"><Text text={cell} /></th>)}</tr></thead>
          )}
          <tbody>
            {table.rows.map((row, rowIndex) => (
              <tr key={rowIndex}>{row.map((cell, index) => <td key={index}><Text text={cell} /></td>)}</tr>
            ))}
          </tbody>
        </table>
      </div>
    </div>
  );
}

const PARAGRAPH_CLASS = { lead: 'wp-wavi-answer__lead', title: 'wp-wavi-group__title', note: 'wp-wavi-note' };

/**
 * One assistant reply, rendered faithfully and IN ORDER: each paragraph, list and table where the server put it,
 * nested lists inside their row, the opening sentence(s) prominent and later lines as small text. Long lists open on
 * their first rows with "Show all". Plain replies render as text, exactly as sent.
 */
export default function WaviAnswer({ text }) {
  const blocks = answerBlocks(text);
  if (!isStructured(blocks)) return <span className="wp-wavi-plain"><Text text={text} /></span>;
  return (
    <div className="wp-wavi-answer">
      {blocks.map((block, index) => {
        if (block.type === 'list') return <AnswerList key={index} list={block} />;
        if (block.type === 'table') return <AnswerTable key={index} table={block} />;
        return <p key={index} className={PARAGRAPH_CLASS[block.role]}><Text text={block.text} /></p>;
      })}
    </div>
  );
}
