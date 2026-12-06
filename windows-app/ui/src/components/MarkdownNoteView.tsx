import React from "react";

interface MarkdownNoteViewProps {
  markdown: string;
  onToggleCheckbox?: (lineIndex: number) => void;
  disabled?: boolean;
  emptyText?: string;
}

const CHECKBOX_RE = /^(\s*)(?:[-*+]\s+|\d+\.\s+)?\[([ xX])\]\s*(.*)$/;
const BULLET_RE = /^(\s*)[-*+]\s+(.*)$/;
const ORDERED_RE = /^(\s*)(\d+)\.\s+(.*)$/;
const HEADING_RE = /^(#{1,4})\s+(.*)$/;
const HR_RE = /^\s*(?:---+|\*\*\*+|___+)\s*$/;

function renderInline(text: string): React.ReactNode[] {
  const nodes: React.ReactNode[] = [];
  const pattern = /(`[^`]+`|\*\*[^*]+\*\*|__[^_]+__|~~[^~]+~~|\*[^*\n]+\*)/g;
  let lastIdx = 0;
  let match: RegExpExecArray | null;
  let keyIdx = 0;

  while ((match = pattern.exec(text)) !== null) {
    if (match.index > lastIdx) {
      nodes.push(text.slice(lastIdx, match.index));
    }
    const token = match[0];
    if (token.startsWith("`") && token.endsWith("`")) {
      nodes.push(
        <code key={`ic-${keyIdx++}`} className="md-inline-code">
          {token.slice(1, -1)}
        </code>
      );
    } else if (
      (token.startsWith("**") && token.endsWith("**")) ||
      (token.startsWith("__") && token.endsWith("__"))
    ) {
      nodes.push(<strong key={`b-${keyIdx++}`}>{token.slice(2, -2)}</strong>);
    } else if (token.startsWith("~~") && token.endsWith("~~")) {
      nodes.push(<del key={`d-${keyIdx++}`}>{token.slice(2, -2)}</del>);
    } else if (token.startsWith("*") && token.endsWith("*")) {
      nodes.push(<em key={`i-${keyIdx++}`}>{token.slice(1, -1)}</em>);
    } else {
      nodes.push(token);
    }
    lastIdx = pattern.lastIndex;
  }

  if (lastIdx < text.length) {
    nodes.push(text.slice(lastIdx));
  }
  return nodes.length > 0 ? nodes : [text];
}

function isTableRow(line: string): boolean {
  const s = line.trim();
  return s.startsWith("|") && s.endsWith("|") && s.length >= 3;
}

function isTableSeparator(line: string): boolean {
  const s = line.trim();
  if (!isTableRow(s)) return false;
  const cells = s
    .slice(1, -1)
    .split("|")
    .map((c) => c.trim());
  return cells.length > 0 && cells.every((c) => /^:?-{2,}:?$/.test(c));
}

function splitTableCells(line: string): string[] {
  return line
    .trim()
    .slice(1, -1)
    .split("|")
    .map((c) => c.trim());
}

export const MarkdownNoteView: React.FC<MarkdownNoteViewProps> = ({
  markdown,
  onToggleCheckbox,
  disabled = false,
  emptyText = "Empty note. Ask J.A.R.V.I.S. to capture from screen or click Edit.",
}) => {
  const raw = String(markdown || "");
  if (!raw.trim()) {
    return <div className="md-empty">{emptyText}</div>;
  }

  const lines = raw.split(/\r?\n/);
  const blocks: React.ReactNode[] = [];
  let i = 0;

  while (i < lines.length) {
    const line = lines[i];
    const trimmed = line.trim();

    if (!trimmed) {
      i += 1;
      continue;
    }

    // Fenced code block
    if (trimmed.startsWith("```")) {
      const lang = trimmed.slice(3).trim();
      const codeLines: string[] = [];
      const startIdx = i;
      i += 1;
      while (i < lines.length && !lines[i].trim().startsWith("```")) {
        codeLines.push(lines[i]);
        i += 1;
      }
      if (i < lines.length) i += 1;
      blocks.push(
        <pre key={`code-${startIdx}`} className="md-code-block" data-lang={lang || undefined}>
          <code>{codeLines.join("\n")}</code>
        </pre>
      );
      continue;
    }

    // Markdown table
    if (isTableRow(line) && i + 1 < lines.length && isTableSeparator(lines[i + 1])) {
      const startIdx = i;
      const headers = splitTableCells(line);
      i += 2;
      const rows: string[][] = [];
      while (i < lines.length && isTableRow(lines[i])) {
        rows.push(splitTableCells(lines[i]));
        i += 1;
      }
      blocks.push(
        <div key={`tbl-${startIdx}`} className="md-table-wrap">
          <table className="md-table">
            <thead>
              <tr>
                {headers.map((h, ci) => (
                  <th key={ci}>{renderInline(h)}</th>
                ))}
              </tr>
            </thead>
            <tbody>
              {rows.map((r, ri) => (
                <tr key={ri}>
                  {headers.map((_h, ci) => (
                    <td key={ci}>{renderInline(r[ci] || "")}</td>
                  ))}
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      );
      continue;
    }

    // Horizontal rule
    if (HR_RE.test(line)) {
      blocks.push(<hr key={`hr-${i}`} className="md-hr" />);
      i += 1;
      continue;
    }

    // Headings
    const hm = HEADING_RE.exec(trimmed);
    if (hm) {
      const level = hm[1].length;
      const text = hm[2];
      const cls = `md-h md-h${level}`;
      blocks.push(
        <div key={`h-${i}`} className={cls}>
          {renderInline(text)}
        </div>
      );
      i += 1;
      continue;
    }

    // Blockquote
    if (trimmed.startsWith(">")) {
      const startIdx = i;
      const quoteLines: string[] = [];
      while (i < lines.length && lines[i].trim().startsWith(">")) {
        quoteLines.push(lines[i].trim().replace(/^>\s?/, ""));
        i += 1;
      }
      blocks.push(
        <blockquote key={`bq-${startIdx}`} className="md-quote">
          {quoteLines.map((ql, qi) => (
            <div key={qi}>{renderInline(ql)}</div>
          ))}
        </blockquote>
      );
      continue;
    }

    // Interactive Checkbox list item
    const cm = CHECKBOX_RE.exec(line);
    if (cm) {
      const startIdx = i;
      const items: { idx: number; indent: number; checked: boolean; text: string }[] = [];
      while (i < lines.length) {
        const m = CHECKBOX_RE.exec(lines[i]);
        if (!m) break;
        items.push({
          idx: i,
          indent: Math.min(3, Math.floor(m[1].length / 2)),
          checked: m[2].trim().toLowerCase() === "x",
          text: m[3],
        });
        i += 1;
      }
      blocks.push(
        <div key={`chk-${startIdx}`} className="md-checklist">
          {items.map((item) => (
            <label
              key={item.idx}
              className={`md-check-item ${item.checked ? "checked" : ""}`}
              style={{ paddingLeft: item.indent * 14 }}
            >
              <input
                type="checkbox"
                checked={item.checked}
                disabled={disabled || !onToggleCheckbox}
                onChange={() => onToggleCheckbox?.(item.idx)}
              />
              <span className="md-check-text">{renderInline(item.text)}</span>
            </label>
          ))}
        </div>
      );
      continue;
    }

    // Bullet list
    const bm = BULLET_RE.exec(line);
    if (bm) {
      const startIdx = i;
      const items: { idx: number; indent: number; text: string }[] = [];
      while (i < lines.length) {
        if (CHECKBOX_RE.test(lines[i])) break;
        const m = BULLET_RE.exec(lines[i]);
        if (!m) break;
        items.push({
          idx: i,
          indent: Math.min(3, Math.floor(m[1].length / 2)),
          text: m[2],
        });
        i += 1;
      }
      blocks.push(
        <ul key={`ul-${startIdx}`} className="md-ul">
          {items.map((item) => (
            <li key={item.idx} style={{ marginLeft: item.indent * 12 }}>
              {renderInline(item.text)}
            </li>
          ))}
        </ul>
      );
      continue;
    }

    // Ordered list
    const om = ORDERED_RE.exec(line);
    if (om) {
      const startIdx = i;
      const items: { idx: number; num: string; text: string }[] = [];
      while (i < lines.length) {
        if (CHECKBOX_RE.test(lines[i])) break;
        const m = ORDERED_RE.exec(lines[i]);
        if (!m) break;
        items.push({ idx: i, num: m[2], text: m[3] });
        i += 1;
      }
      blocks.push(
        <ol key={`ol-${startIdx}`} className="md-ol">
          {items.map((item) => (
            <li key={item.idx} value={Number(item.num) || undefined}>
              {renderInline(item.text)}
            </li>
          ))}
        </ol>
      );
      continue;
    }

    // Regular paragraph (group contiguous plain lines)
    const startIdx = i;
    const paraLines: string[] = [];
    while (
      i < lines.length &&
      lines[i].trim() !== "" &&
      !lines[i].trim().startsWith("```") &&
      !HEADING_RE.test(lines[i].trim()) &&
      !HR_RE.test(lines[i]) &&
      !lines[i].trim().startsWith(">") &&
      !CHECKBOX_RE.test(lines[i]) &&
      !BULLET_RE.test(lines[i]) &&
      !ORDERED_RE.test(lines[i]) &&
      !(isTableRow(lines[i]) && i + 1 < lines.length && isTableSeparator(lines[i + 1]))
    ) {
      paraLines.push(lines[i]);
      i += 1;
    }
    blocks.push(
      <p key={`p-${startIdx}`} className="md-p">
        {paraLines.map((pl, pi) => (
          <React.Fragment key={pi}>
            {pi > 0 && <br />}
            {renderInline(pl)}
          </React.Fragment>
        ))}
      </p>
    );
  }

  return <div className="md-note-body">{blocks}</div>;
};
