/** Exact decimal helpers. Money never passes through a JavaScript number. */
interface Decimal {
  units: bigint
  scale: number
}

function parse(raw: string): Decimal | null {
  const match = /^(-?)(\d+)(?:\.(\d+))?(?:[eE]([+-]?\d{1,3}))?$/.exec(raw.trim())
  if (!match) return null
  const [, sign, whole = '', fraction = '', exponent = '0'] = match
  let units = BigInt(sign + whole + fraction)
  let scale = fraction.length - Number(exponent)
  if (scale < 0) {
    units *= 10n ** BigInt(-scale)
    scale = 0
  }
  return { units, scale }
}

function align(a: Decimal, b: Decimal): [bigint, bigint, number] {
  const scale = Math.max(a.scale, b.scale)
  return [a.units * 10n ** BigInt(scale - a.scale), b.units * 10n ** BigInt(scale - b.scale), scale]
}

/** Returns -1, 0 or 1, or null when either value is not a decimal. */
export function compareDecimals(a: string, b: string): -1 | 0 | 1 | null {
  const x = parse(a)
  const y = parse(b)
  if (!x || !y) return null
  const [left, right] = align(x, y)
  return left < right ? -1 : left > right ? 1 : 0
}

/** Rupees to whole paise, or null when the value is not a decimal or has a fraction of a paisa. */
export function toPaise(rupees: string): string | null {
  const value = parse(rupees)
  if (!value) return null
  const [units, , scale] = align(value, { units: 0n, scale: 2 })
  const perPaisa = 10n ** BigInt(scale - 2)
  return units % perPaisa === 0n ? (units / perPaisa).toString() : null
}

/** a - b as an exact decimal string, or null when either value is not a decimal. */
export function subtractDecimals(a: string, b: string): string | null {
  const x = parse(a)
  const y = parse(b)
  if (!x || !y) return null
  const [left, right, scale] = align(x, y)
  const units = left - right
  const digits = (units < 0n ? -units : units).toString().padStart(scale + 1, '0')
  const whole = digits.slice(0, digits.length - scale)
  return `${units < 0n ? '-' : ''}${whole}${scale ? `.${digits.slice(-scale)}` : ''}`
}
