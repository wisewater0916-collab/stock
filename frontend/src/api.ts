// 백엔드 API 호출. 세션 쿠키(HttpOnly)와 CSRF(XSRF-TOKEN 쿠키 → X-XSRF-TOKEN 헤더)를 쓴다.

export class ApiError extends Error {
  constructor(public status: number, message: string) {
    super(message)
  }
}

function xsrfToken(): string | null {
  const m = document.cookie.match(/(?:^|;\s*)XSRF-TOKEN=([^;]+)/)
  return m ? decodeURIComponent(m[1]) : null
}

let onUnauthorized: () => void = () => {}
export function setUnauthorizedHandler(fn: () => void) {
  onUnauthorized = fn
}

async function request<T>(method: string, url: string, body?: unknown): Promise<T> {
  const headers: Record<string, string> = { Accept: 'application/json' }
  if (method !== 'GET') {
    // 첫 요청이면 CSRF 쿠키를 먼저 받는다
    if (!xsrfToken()) await fetch('/api/auth/state', { credentials: 'same-origin' })
    const t = xsrfToken()
    if (t) headers['X-XSRF-TOKEN'] = t
  }
  if (body !== undefined) headers['Content-Type'] = 'application/json'
  const res = await fetch(url, {
    method,
    headers,
    credentials: 'same-origin',
    body: body === undefined ? undefined : JSON.stringify(body),
  })
  const text = await res.text()
  let data: unknown = null
  try {
    data = text ? JSON.parse(text) : null
  } catch {
    data = text
  }
  if (!res.ok) {
    if (res.status === 401 && !url.startsWith('/api/auth/')) onUnauthorized()
    const msg = (data && typeof data === 'object' && 'error' in data ? String((data as { error: unknown }).error) : '') ||
      `${res.status} ${res.statusText}`
    throw new ApiError(res.status, msg)
  }
  return data as T
}

export const api = {
  get: <T>(url: string) => request<T>('GET', url),
  post: <T>(url: string, body?: unknown) => request<T>('POST', url, body ?? {}),
}

// --- 응답 형태 ---

export interface AuthState {
  setupRequired: boolean
  authenticated: boolean
  username: string | null
  totpPending: boolean
}

export interface Account {
  accountId: string
  controlState: string
  entryHalted: boolean
  haltReason: string | null
  version: number
  exitTier: string
}

export interface Position {
  symbol: string
  quantity: number
  avgCost: number
  stopPrice: number | null
  openedSession: string | null
  exitRequestedSession: string | null
}

export interface Halt { reason: string; actor: string; since: string }
export interface NavRow { session_date: string; cash: number; holdings_value: number; nav: number; unpriced_symbols?: string }
export interface JobRun {
  job_name: string; run_key: string; status: string; attempts: number
  started_at: string; finished_at?: string; error?: string
}

export interface Status {
  account: Account
  halts: Halt[]
  cash: number
  positions: Position[]
  nav: NavRow[]
  jobs: JobRun[]
}

export interface PlanRow {
  plan_id: string
  target_session: string
  revision: number
  status: string
  content_hash: string
  content: string
  created_at: string
  expires_at: string
}

export interface PlanItemRow {
  item_no: number; symbol: string; side: string; intent_role: string; quantity: number
  limit_price?: number; stop_price?: number; reserved_cash: number; reserved_risk: number; evidence: string
}

export interface OrderRow {
  target_session: string; symbol: string; side: string; intent_role: string; order_type: string; quantity: number
  limit_price?: number; stop_price?: number; state: string; cumulative_filled: number; avg_fill_price?: number
  broker_order_id?: string; updated_at: string
}
