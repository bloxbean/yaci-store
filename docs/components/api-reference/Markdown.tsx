import React from 'react'

// Minimal markdown for OpenAPI description strings: paragraphs, bullet lists, `code`,
// **bold**, *italic* and [links](url). Descriptions are trusted (from our own spec), but we
// still build React nodes rather than injecting HTML.

const INLINE = /(`[^`]+`|\*\*[^*]+\*\*|\*[^*\s][^*]*\*|\[[^\]]+\]\([^)\s]+\))/g

function renderInline(text: string, keyPrefix: string): React.ReactNode[] {
  const out: React.ReactNode[] = []
  let last = 0
  let i = 0
  for (const match of text.matchAll(INLINE)) {
    const token = match[0]
    const start = match.index ?? 0
    if (start > last) out.push(text.slice(last, start))
    const key = `${keyPrefix}-${i++}`
    if (token.startsWith('`')) {
      out.push(<code key={key}>{token.slice(1, -1)}</code>)
    } else if (token.startsWith('**')) {
      out.push(<strong key={key}>{token.slice(2, -2)}</strong>)
    } else if (token.startsWith('[')) {
      const m = /^\[([^\]]+)\]\(([^)\s]+)\)$/.exec(token)
      if (m) {
        const external = /^https?:/.test(m[2])
        out.push(
          <a key={key} href={m[2]} {...(external ? { target: '_blank', rel: 'noreferrer' } : {})}>
            {m[1]}
          </a>
        )
      } else out.push(token)
    } else {
      out.push(<em key={key}>{token.slice(1, -1)}</em>)
    }
    last = start + token.length
  }
  if (last < text.length) out.push(text.slice(last))
  return out
}

export function Markdown({ text, className }: { text?: string; className?: string }) {
  if (!text) return null
  const blocks = text.trim().split(/\n\s*\n/)
  return (
    <div className={['api-md', className].filter(Boolean).join(' ')}>
      {blocks.map((block, b) => {
        const lines = block.split('\n')
        if (lines.every((l) => /^\s*[-*]\s+/.test(l))) {
          return (
            <ul key={b}>
              {lines.map((l, i) => (
                <li key={i}>{renderInline(l.replace(/^\s*[-*]\s+/, ''), `${b}-${i}`)}</li>
              ))}
            </ul>
          )
        }
        return <p key={b}>{renderInline(lines.join(' '), `${b}`)}</p>
      })}
    </div>
  )
}
