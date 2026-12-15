import { ArrowLeft, ArrowRight, Check, ChevronDown, Copy, ExternalLink, Link2, ReceiptText, RefreshCw } from 'lucide-react'
import { useRef, useState, type FormEvent } from 'react'
import { Link, useNavigate, useParams } from 'react-router-dom'
import { ApiError, write, type Detail, type OrderRow, type Payment, type PaymentType } from './api'
import { advancePreview, hundredths, moment, money, orderLabels, paymentLabels } from './format'
import { Badge, Feedback, Heading, Loading, ReceiptCard, useResource } from './ui'

export function NewOrder() {
  const navigate = useNavigate()
  const [description, setDescription] = useState('')
  const [price, setPrice] = useState('')
  const [advance, setAdvance] = useState('')
  const [kind, setKind] = useState<'fixed' | 'percent'>('fixed')
  const [error, setError] = useState<unknown>()
  const [validation, setValidation] = useState('')
  const [busy, setBusy] = useState(false)
  const request = useRef({ payload: '', key: '' })
  const total = hundredths(price)
  const inputAdvance = hundredths(advance)
  const cents = total !== null && inputAdvance !== null
    ? (kind === 'fixed' ? inputAdvance : advancePreview(total, inputAdvance)) : null
  const valid = total !== null && total > 0 && total <= 100_000_000 && cents !== null && cents > 0 && cents <= total
    && (kind === 'fixed' || (inputAdvance !== null && inputAdvance <= 10_000))

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    setValidation('')
    setError(undefined)
    if (!description.trim() || !valid || inputAdvance === null) {
      setValidation('Captura un total válido y un anticipo mayor a cero que no supere el total. Usa hasta dos decimales.')
      return
    }
    const payload = {
      description: description.trim(), totalCents: total,
      ...(kind === 'fixed' ? { advanceCents: inputAdvance } : { advancePercent: inputAdvance / 100 }),
    }
    const serialized = JSON.stringify(payload)
    if (request.current.payload !== serialized) request.current = { payload: serialized, key: crypto.randomUUID() }
    setBusy(true)
    try {
      const order = await write<OrderRow>('/api/orders', payload, request.current.key)
      navigate('/pedidos/' + order.id)
    } catch (failure) {
      setError(failure)
      setBusy(false)
    }
  }

  return <>
    <Link className="back-link" to="/"><ArrowLeft size={17} aria-hidden="true" /> Volver al panel</Link>
    <Heading title="Nuevo pedido" detail="Registra el precio total y define el anticipo que solicitarás." />
    {error != null && <Feedback error={error} />}
    {validation && <div className="feedback" role="alert">{validation}</div>}
    <form className="form-layout" onSubmit={submit}>
      <section className="card block form">
        <h2>Datos del pedido</h2>
        <label htmlFor="description">Concepto</label>
        <input id="description" value={description} onChange={e => setDescription(e.target.value)}
          maxLength={120} placeholder="Ej. Pastel personalizado" aria-describedby="concept-hint" required />
        <small id="concept-hint">El cliente verá este texto. Evita incluir datos personales.</small>
        <label htmlFor="price">Total del pedido en MXN</label>
        <input id="price" inputMode="decimal" placeholder="1200.00" value={price} onChange={e => setPrice(e.target.value)} required />
        <fieldset>
          <legend>Forma de calcular el anticipo</legend>
          <label className="radio"><input type="radio" name="kind" value="fixed" checked={kind === 'fixed'}
            onChange={() => { setKind('fixed'); setAdvance('') }} /> Importe fijo</label>
          <label className="radio"><input type="radio" name="kind" value="percent" checked={kind === 'percent'}
            onChange={() => { setKind('percent'); setAdvance('') }} /> Porcentaje</label>
        </fieldset>
        <label htmlFor="advance">{kind === 'fixed' ? 'Anticipo en MXN' : 'Porcentaje de anticipo'}</label>
        <input id="advance" inputMode="decimal" placeholder={kind === 'fixed' ? '600.00' : '50'}
          value={advance} onChange={e => setAdvance(e.target.value)} required />
      </section>
      <section className="card block form-summary" aria-label="Resumen del pedido">
        <span className="symbol blue"><ReceiptText size={21} aria-hidden="true" /></span><h2>Resumen</h2>
        <dl className="money-lines"><dt>Total</dt><dd>{total !== null ? money(total) : '—'}</dd>
          <dt>Anticipo previsto</dt><dd>{valid ? money(cents) : '—'}</dd>
          <dt>Saldo tras confirmar</dt><dd>{valid ? money(total - cents) : '—'}</dd></dl>
        <button className="button primary" disabled={busy} type="submit">
          {busy ? 'Guardando…' : 'Guardar pedido'}<ArrowRight size={17} aria-hidden="true" /></button>
      </section>
    </form>
  </>
}

const auditLabels: Record<string, string> = {
  PEDIDO_CREADO: 'Pedido creado', PEDIDO_CANCELADO: 'Pedido cancelado', COBRO_SOLICITADO: 'Cobro solicitado',
  ESTADO_COBRO: 'Actualización del cobro', PAGO_ACREDITADO: 'Pago acreditado',
}
const reasons: Record<string, string> = {
  NO_COINCIDE_COBRO: 'El importe, la cuenta o la referencia requieren revisión.',
  PAGO_TARDIO_O_ESTADO_INVALIDO: 'Se recibió una confirmación tardía o fuera del estado esperado.',
  PAGO_ADICIONAL: 'Se observó otra transacción para el mismo cobro.',
  TRANSACCION_REUTILIZADA: 'La transacción ya se acreditó en otro intento.',
  REVISION_PENDIENTE: 'El pedido requiere conciliación.',
  RESPUESTA_INCIERTA: 'El proveedor aún no ha resuelto la creación.',
  CREACION_INTERRUMPIDA: 'Se interrumpió el proceso de creación del cobro.',
  VIGENCIA_TERMINADA: 'Terminó la vigencia del cobro.',
  RECHAZO_PROVEEDOR: 'El proveedor rechazó la solicitud.',
}
function stateName(value: string) {
  return orderLabels[value as keyof typeof orderLabels] || paymentLabels[value as keyof typeof paymentLabels] || value
}

export function OrderDetail({ mode, canCharge }: { mode?: string; canCharge: boolean }) {
  const { id } = useParams()
  const base = '/api/orders/' + encodeURIComponent(id || '')
  const { data, error, reload } = useResource<Detail>(base, 7000)
  const [operation, setOperation] = useState('')
  const [actionError, setActionError] = useState<unknown>()
  const [cancelOpen, setCancelOpen] = useState(false)
  const requestKey = useRef<string | null>(null)
  async function perform(action: string, path: string, type?: PaymentType) {
    setOperation(action)
    setActionError(undefined)
    try {
      if (type) requestKey.current ??= crypto.randomUUID()
      await write(path, type ? { type } : undefined, type ? requestKey.current ?? undefined : undefined)
      requestKey.current = null
      setCancelOpen(false)
    } catch (failure) {
      setActionError(failure)
      if (failure instanceof ApiError) requestKey.current = null
    } finally {
      reload()
      setOperation('')
    }
  }

  if (!data) return <><Link to="/" className="back-link"><ArrowLeft size={17} aria-hidden="true" /> Volver al panel</Link>
    {error != null ? <Feedback error={error} retry={reload} /> : <Loading />}</>

  const { order, payments, audit } = data
  const active = payments.some(payment => ['CREANDO', 'PENDIENTE', 'INCIERTO'].includes(payment.status))
  const review = payments.some(payment => payment.reviewRequired)
  const type = order.status === 'PENDIENTE_ANTICIPO' ? 'ANTICIPO' : order.status === 'ANTICIPADO' ? 'SALDO' : null
  const actionable = !active && !review && type !== null && order.balanceCents > 0 && canCharge

  return <>
    <Link to="/" className="back-link"><ArrowLeft size={17} aria-hidden="true" /> Volver al panel</Link>
    <Heading title={order.description} detail={'Pedido creado el ' + moment(order.createdAt) + ' (CDMX)'}
      action={<Badge order={order.status} />} />
    {error != null && <Feedback error={error} retry={reload} />}
    {actionError != null && <Feedback error={actionError} />}
    <div className="detail-layout">
      <div className="detail-main">
        <section className="card block charges">
          <div className="section-heading no-padding"><div><h2>Cobros del pedido</h2>
            <p>Genera y comparte el enlace de cada cobro.</p></div></div>
          {review && <div className="feedback" role="status">El pedido tiene una discrepancia. Contacta a soporte con la referencia de actividad.</div>}
          {!canCharge && <div className="feedback" role="status">La emisión de cobros está pausada o no está habilitada para esta cuenta.</div>}
          {actionable && <div className="charge-action">
            <div><strong>{type === 'ANTICIPO' ? 'Anticipo previsto' : 'Saldo por liquidar'}</strong>
              <span>{money(type === 'ANTICIPO' ? order.advanceCents : order.balanceCents)} MXN</span></div>
            <button className="button primary" disabled={!!operation} onClick={() => perform('issue', base + '/payments', type)}>
              <Link2 size={17} aria-hidden="true" />{operation === 'issue' ? 'Generando…'
                : type === 'ANTICIPO' ? 'Generar cobro de anticipo' : 'Generar cobro del saldo'}</button>
          </div>}
          {payments.map((payment, index) => <PaymentCard key={payment.id} payment={payment} simulated={mode === 'local'}
            disabled={!!operation} operation={operation}
            reconcile={() => perform(payment.id, base + '/payments/' + payment.id + '/reconcile')}
            first={index === 0} />)}
          {payments.length === 0 && !actionable && <p className="muted">Este pedido aún no tiene cobros.</p>}
        </section>
        <section className="card block activity">
          <h2>Actividad del pedido</h2>
          <ol>{audit.map((entry, index) => <li key={entry.correlationId + ':' + index}>
            <span aria-hidden="true" className="timeline-dot" /><div>
              <strong>{auditLabels[entry.action] || entry.action}</strong>
              {entry.to && <span>{stateName(entry.to)}</span>}
              {entry.reason && <p>{reasons[entry.reason] || entry.reason}</p>}
              <details><summary>Referencia de actividad</summary><code>{entry.correlationId}</code></details>
            </div><time dateTime={entry.at}>{moment(entry.at)}</time>
          </li>)}</ol>
        </section>
      </div>
      <div className="detail-side">
        <section className="card block amounts"><h2>Importes del pedido</h2>
          <dl className="money-lines"><dt>Total</dt><dd>{money(order.totalCents)}</dd>
            <dt>Anticipo previsto</dt><dd>{money(order.advanceCents)}</dd>
            <dt>Confirmado</dt><dd className="green-text">{money(order.confirmedCents)}</dd>
            <dt>Saldo pendiente</dt><dd>{money(order.balanceCents)}</dd></dl>
          <progress value={order.confirmedCents} max={order.totalCents} aria-label="Progreso del pago" />
          <small>Importes en pesos mexicanos (MXN)</small>
        </section>
        {!active && !review && order.status === 'PENDIENTE_ANTICIPO' && <section className="card block">
          <h2>Cancelar pedido</h2>
          {cancelOpen ? <><p>Confirma la cancelación. Se conservará la actividad del pedido.</p>
            <div className="button-row"><button className="button danger small" disabled={!!operation}
              onClick={() => perform('cancel', base + '/cancel')}>Confirmar cancelación</button>
              <button className="button outline small" onClick={() => setCancelOpen(false)}>Volver</button></div></>
            : <button className="button outline small" onClick={() => setCancelOpen(true)}>Cancelar pedido</button>}
        </section>}
      </div>
    </div>
  </>
}

function PaymentCard({ payment, simulated, disabled, operation, reconcile, first }: {
  payment: Payment; simulated: boolean; disabled: boolean; operation: string; reconcile: () => void; first: boolean
}) {
  const [copyState, setCopyState] = useState('')
  const field = useRef<HTMLInputElement>(null)
  const url = payment.shareUrl
  async function share() {
    if (!url) return
    try {
      await navigator.share({ url })
    } catch (error) {
      if (error instanceof DOMException && error.name === 'AbortError') return
      field.current?.focus()
      field.current?.select()
      setCopyState('Selecciona Copiar enlace o usa el comando Copiar de tu dispositivo.')
    }
  }
  async function copy() {
    if (!url) return
    try {
      await navigator.clipboard.writeText(url)
      setCopyState('Enlace copiado.')
    } catch {
      field.current?.focus()
      field.current?.select()
      setCopyState('Enlace seleccionado. Usa el comando Copiar de tu dispositivo.')
    }
  }
  return <article className="payment-card">
    <div className="payment-title"><div><h3>{payment.type === 'ANTICIPO' ? 'Cobro de anticipo' : 'Cobro del saldo'}</h3>
      <strong>{money(payment.amountCents)} MXN</strong></div><Badge payment={payment.status} /></div>
    {payment.expiresAt && payment.status === 'PENDIENTE' && <p>Vigencia hasta {moment(payment.expiresAt)} (CDMX)</p>}
    {url && <div className="share-box">
      <label htmlFor={'link-' + payment.id}>{payment.receipt ? 'Enlace al comprobante' : 'Enlace para el cliente'}</label>
      <div className="share-field"><input ref={field} id={'link-' + payment.id} value={url} readOnly />
        <button className="button outline small" onClick={copy}><Copy size={16} aria-hidden="true" /> Copiar enlace</button></div>
      <div className="button-row">
        <a className="text-link" href={url} target="_blank" rel="noreferrer">Abrir enlace <ExternalLink size={14} aria-hidden="true" /></a>
        {typeof navigator.share === 'function' && <button className="button outline small" onClick={share}>Compartir enlace</button>}
        {!payment.receipt && <a className="text-link" target="_blank" rel="noreferrer"
          href={'https://wa.me/?text=' + encodeURIComponent(url)}>Compartir por WhatsApp <ExternalLink size={14} aria-hidden="true" /></a>}
      </div>
      <div role="status">{copyState}</div>
    </div>}
    {payment.receipt && <details className="receipt-expander" open={first}>
      <summary>Ver comprobante <ChevronDown aria-hidden="true" size={16} /></summary>
      <ReceiptCard receipt={payment.receipt} simulated={simulated} />
    </details>}
    {payment.status !== 'FALLIDO' && (payment.status !== 'CONFIRMADO' || !simulated) &&
      <button className="button outline small" disabled={disabled} onClick={reconcile}>
        <RefreshCw size={16} aria-hidden="true" />{operation === payment.id ? 'Consultando…' : 'Consultar estado'}</button>}
    {payment.status === 'INCIERTO' && <p>No solicites otro cobro mientras se verifica el intento.</p>}
    {payment.status === 'CONFIRMADO' && simulated && <span className="confirmed-note"><Check aria-hidden="true" size={15} /> Confirmación simulada</span>}
  </article>
}
