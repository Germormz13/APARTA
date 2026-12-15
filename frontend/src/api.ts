export type OrderStatus = 'PENDIENTE_ANTICIPO' | 'ANTICIPADO' | 'LIQUIDADO' | 'CANCELADO'
export type PaymentType = 'ANTICIPO' | 'SALDO'
export type PaymentStatus = 'CREANDO' | 'PENDIENTE' | 'INCIERTO' | 'CONFIRMADO' | 'FALLIDO' | 'EXPIRADO' | 'REVISION'
export type Session = { name: string; registered?: boolean; canCharge?: boolean }
export type Config = {
  mode: string; privacyUrl: string; termsUrl: string
  registration: boolean; secureAccounts: boolean; bankOnboarding: boolean; bankChanges: boolean
  accountNotice: string | null; accountOrigin: string | null; accountCapture: boolean
}

export type OrderRow = {
  id: string; description: string; status: OrderStatus; createdAt: string
  totalCents: number; advanceCents: number; confirmedCents: number
}
export type Dashboard = {
  orders: OrderRow[]; incomeCents: number; orderCount: number; pendingCount: number
  settledCount: number; page: number; pageSize: number
}
export type Receipt = { reference: string; providerReference: string | null; amountCents: number; paidAt: string }
export type Payment = {
  id: string; type: PaymentType; amountCents: number; status: PaymentStatus; shareUrl: string | null
  createdAt: string; expiresAt: string | null; reviewRequired: boolean; receipt: Receipt | null
}
export type AuditEntry = {
  at: string; action: string; from: string | null; to: string | null; reason: string | null; correlationId: string
}
export type Detail = { order: OrderRow & { balanceCents: number }; payments: Payment[]; audit: AuditEntry[] }
export type PublicPayment = {
  type: PaymentType; description: string | null; recipient: string | null; reference: string; checkoutUrl: string | null; amountCents: number; status: PaymentStatus
  expiresAt: string | null; qr: string | null; simulated: boolean; receipt: Receipt | null
}

export class ApiError extends Error {
  status: number
  correlationId?: string

  constructor(status: number, message: string, correlationId?: string) {
    super(message)
    this.status = status
    this.correlationId = correlationId
  }
}

export async function read<T>(path: string, options: RequestInit = {}): Promise<T> {
  const response = await fetch(path, { ...options, credentials: 'same-origin', cache: 'no-store' })
  if (!response.ok) {
    const body: { message?: string; correlationId?: string } = await response.json().catch(() => ({}))
    throw new ApiError(response.status, body.message || 'La solicitud no se pudo completar.', body.correlationId)
  }
  if (response.status === 204) return undefined as T
  const body = await response.text()
  return body ? JSON.parse(body) as T : undefined as T
}

export async function write<T>(path: string, payload?: unknown, key?: string): Promise<T> {
  const csrf = await read<{ headerName: string; token: string }>('/api/auth/csrf')
  const headers = new Headers({ [csrf.headerName]: csrf.token })
  if (key) headers.set('Idempotency-Key', key)
  if (payload instanceof URLSearchParams) return read<T>(path, { method: 'POST', headers, body: payload })
  if (payload !== undefined) headers.set('Content-Type', 'application/json')
  return read<T>(path, { method: 'POST', headers, body: payload === undefined ? undefined : JSON.stringify(payload) })
}
