/** A number that must be written into JSON exactly as typed. */
export class RawNumber {
  constructor(readonly text: string) {
    if (!/^-?(0|[1-9]\d*)(\.\d+)?$/.test(text)) throw new Error('Not a plain JSON number')
  }
}

export type JsonInput = string | RawNumber | { [key: string]: JsonInput }

/** Pretty JSON writer that keeps RawNumber digits intact. */
export function writeJson(value: JsonInput, indent = ''): string {
  if (typeof value === 'string') return JSON.stringify(value)
  if (value instanceof RawNumber) return value.text
  const inner = `${indent}  `
  const lines = Object.entries(value).map(([key, item]) => `${inner}${JSON.stringify(key)}: ${writeJson(item, inner)}`)
  return lines.length ? `{\n${lines.join(',\n')}\n${indent}}` : '{}'
}

const STRING_OR_NUMBER = /"(?:\\.|[^"\\])*"|-?\d+(?:\.\d+)?(?:[eE][+-]?\d+)?/g

/** The same JSON on one line. */
export function writeCompactJson(value: JsonInput): string {
  if (typeof value === 'string' || value instanceof RawNumber) return writeJson(value)
  return `{${Object.entries(value).map(([key, item]) => `${JSON.stringify(key)}:${writeCompactJson(item)}`).join(',')}}`
}

/** Parse JSON with every number kept as its original text. Throws on invalid JSON. */
export function parseJsonKeepingNumbers(text: string): unknown {
  JSON.parse(text)
  return JSON.parse(text.replace(STRING_OR_NUMBER, (token) => (token[0] === '"' ? token : `"${token}"`)))
}

/** Re-indent valid JSON without reformatting its numbers. */
export function prettyJson(text: string): string {
  let depth = 0
  const newline = () => `\n${'  '.repeat(depth)}`
  const tokens = text.match(/"(?:\\.|[^"\\])*"|[{}[\],:]|[^\s{}[\],:"]+/g) ?? []
  let out = ''
  tokens.forEach((token, index) => {
    if (token === '{' || token === '[') {
      const empty = tokens[index + 1] === (token === '{' ? '}' : ']')
      depth += 1
      out += token + (empty ? '' : newline())
    } else if (token === '}' || token === ']') {
      depth -= 1
      const empty = tokens[index - 1] === (token === '}' ? '{' : '[')
      out += (empty ? '' : newline()) + token
    } else if (token === ',') out += token + newline()
    else if (token === ':') out += ': '
    else out += token
  })
  return out
}
