export function usd(v: number | null | undefined): string {
  if (v === null || v === undefined) return '-'
  return Number(v).toLocaleString('en-US', { style: 'currency', currency: 'USD', minimumFractionDigits: 2 })
}

export function num(v: number | null | undefined, digits = 2): string {
  if (v === null || v === undefined) return '-'
  return Number(v).toLocaleString('en-US', { maximumFractionDigits: digits })
}

/** 시각은 사용자의 브라우저 시간대로 보여준다. */
export function time(v: string | null | undefined): string {
  if (!v) return '-'
  const d = new Date(v)
  return isNaN(d.getTime()) ? v : d.toLocaleString('ko-KR', { hour12: false })
}

export function shortHash(h: string): string {
  return h.length > 16 ? `${h.slice(0, 8)}…${h.slice(-8)}` : h
}
