import { AlertCircle, ArrowUpRight, Banknote, CalendarDays, Check, CircleCheck, Clock3, QrCode, ShieldCheck } from 'lucide-react'
import { type ReactNode, useCallback, useEffect, useState } from 'react'
import { Link, useLocation } from 'react-router-dom'
import { ApiError, read, type OrderRow, type OrderStatus, type PaymentStatus, type Receipt } from './api'
import { day, moment, money, orderLabels, paymentLabels } from './format'

export function useResource<T>(path: string, poll = 0) {
  const [result, setResult] = useState<{ path: string; data?: T; error?: unknown }>()
  const [revision, setRevision] = useState(0)
  const reload = useCallback(() => setRevision(value => value + 1), [])
  useEffect(() => {
    const controller = new AbortController()
    let active = true
    let inFlight = false
    const load = async () => {
      if (inFlight) return
      inFlight = true
      try {
        const data = await read<T>(path, { signal: controller.signal })
        if (active) setResult({ path, data })
      } catch (error) {
        if (active) {
          setResult(previous => ({
            path, error, data: error instanceof ApiError && [401, 404, 410].includes(error.status)
              ? undefined : previous?.path === path ? previous.data : undefined,
          }))
        }
      } finally {
        inFlight = false
      }
    }
    void load()
    const timer = poll ? window.setInterval(() => {
      if (!document.hidden) void load()
    }, poll) : undefined
    return () => {
      active = false
      controller.abort()
      window.clearInterval(timer)
    }
  }, [path, poll, revision])
  return { data: result?.path === path ? result.data : undefined,
    error: result?.path === path ? result.error : undefined, reload }
}

export function RouteFocus() {
  const { pathname } = useLocation()
  useEffect(() => {
    window.scrollTo(0, 0)
    document.getElementById('main')?.focus({ preventScroll: true })
  }, [pathname])
  return null
}

export function Brand() {
  return <Link to="/" className="brand" aria-label="APARTA, inicio"><span className="brand-mark" aria-hidden="true" />aparta.</Link>
}

export function ModeNotice() {
  return <div className="mode-notice"><ShieldCheck size={16} aria-hidden="true" /> Entorno de pruebas. Sin transferencias reales.</div>
}

export function Feedback({ error, retry }: { error: unknown; retry?: () => void }) {
  const message = error instanceof ApiError ? error.message : 'Revisa tu conexión e inténtalo de nuevo.'
  return <div className="feedback" role="alert">
    <AlertCircle size={19} aria-hidden="true" />
    <div>{message}{error instanceof ApiError && error.correlationId &&
      <small>Referencia {error.correlationId}</small>}</div>
    {retry && <button className="button small outline" onClick={retry}>Reintentar</button>}
  </div>
}

export function Loading() {
  return <div className="loading" role="status"><span /> Cargando…</div>
}

export function Heading({ title, detail, action }: { title: string; detail?: string; action?: ReactNode }) {
  return <header className="page-heading">
    <div><h1>{title}</h1>{detail && <p>{detail}</p>}</div>{action}
  </header>
}

export function Badge({ order, payment }: { order?: OrderStatus; payment?: PaymentStatus }) {
  const label = order ? orderLabels[order] : payment ? paymentLabels[payment] : ''
  const tone = order === 'LIQUIDADO' || payment === 'CONFIRMADO' ? 'success'
    : order === 'ANTICIPADO' ? 'info' : order === 'CANCELADO' || payment === 'EXPIRADO' ? 'neutral' : 'attention'
  return <span className={'badge ' + tone}><span aria-hidden="true" />{label}</span>
}

export function OrderTable({ orders, empty }: { orders: OrderRow[]; empty: ReactNode }) {
  if (!orders.length) return <div className="empty"><span className="symbol blue"><QrCode size={22} aria-hidden="true" /></span>{empty}</div>
  return <div className="table-scroll"><table className="order-table">
    <thead><tr><th scope="col">Pedido</th><th scope="col">Estado</th><th scope="col">Total</th><th scope="col">Confirmado</th></tr></thead>
    <tbody>{orders.map(order => <tr key={order.id}>
      <th scope="row"><Link to={'/pedidos/' + order.id}>{order.description}<ArrowUpRight aria-hidden="true" size={15} /></Link>
        <small><CalendarDays size={13} aria-hidden="true" /> {day(order.createdAt)}</small></th>
      <td><Badge order={order.status} /></td><td>{money(order.totalCents)}</td><td>{money(order.confirmedCents)}</td>
    </tr>)}</tbody>
  </table></div>
}

export function SummaryCards({ income, pending, settled }: { income: number; pending: number; settled: number }) {
  return <div className="summary-grid">
    <div className="card metric"><span className="symbol green"><Banknote size={21} aria-hidden="true" /></span>
      <div><span>Ingresos confirmados</span><strong>{money(income)}</strong></div><small>Importes brutos en MXN</small></div>
    <div className="card metric"><span className="symbol blue"><Clock3 size={21} aria-hidden="true" /></span>
      <div><span>Pedidos con saldo</span><strong>{pending}</strong></div><small>Pedidos activos por cobrar</small></div>
    <div className="card metric"><span className="symbol green"><CircleCheck size={21} aria-hidden="true" /></span>
      <div><span>Pedidos liquidados</span><strong>{settled}</strong></div><small>Saldo cubierto en su totalidad</small></div>
  </div>
}

export function ReceiptCard({ receipt, simulated }: { receipt: Receipt; simulated: boolean }) {
  return <section className="receipt">
    <h3><Check aria-hidden="true" size={19} /> {simulated ? 'Comprobante de prueba' : 'Comprobante de pago'}</h3>
    <dl className="receipt-data"><dt>Importe confirmado</dt><dd>{money(receipt.amountCents)} MXN</dd>
      <dt>Referencia APARTA</dt><dd className="code">{receipt.reference}</dd>
      {receipt.providerReference && <><dt>Referencia de transacción</dt><dd className="code">{receipt.providerReference}</dd></>}
      <dt>Fecha de pago</dt><dd>{moment(receipt.paidAt)} (CDMX)</dd>
    </dl>
    <p>Comprobante informativo, sin validez fiscal.</p>
  </section>
}
