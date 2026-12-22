import { createScanner, SyntaxKind } from 'jsonc-parser'
import { memo, type ReactNode } from 'react'

function tokenClass(kind: SyntaxKind, next: SyntaxKind) {
  switch (kind) {
    case SyntaxKind.StringLiteral:
      return next === SyntaxKind.ColonToken ? 'json-key' : 'json-value'
    case SyntaxKind.NumericLiteral:
      return 'json-number'
    case SyntaxKind.TrueKeyword:
    case SyntaxKind.FalseKeyword:
    case SyntaxKind.NullKeyword:
      return 'json-value'
    case SyntaxKind.LineCommentTrivia:
    case SyntaxKind.BlockCommentTrivia:
      return 'json-comment'
  }
}

export const JsonText = memo(function JsonText({ text }: { text: string }) {
  const scanner = createScanner(text)
  const parts: ReactNode[] = []
  let offset = 0
  let token = scanner.scan()
  while (token !== SyntaxKind.EOF) {
    const start = scanner.getTokenOffset()
    const end = start + scanner.getTokenLength()
    const current = token
    do {
      token = scanner.scan()
    } while (token === SyntaxKind.Trivia || token === SyntaxKind.LineBreakTrivia)
    const style = tokenClass(current, token)
    if (!style) continue
    if (start > offset) parts.push(text.slice(offset, start))
    parts.push(
      <span className={style} key={start}>
        {text.slice(start, end)}
      </span>,
    )
    offset = end
  }
  return (
    <span className="json-text">
      {parts}
      {text.slice(offset)}
    </span>
  )
})

export function isJson(text: string) {
  if (!/^\s*[\[{]/.test(text)) return false
  try {
    JSON.parse(text)
    return true
  } catch {
    return false
  }
}
