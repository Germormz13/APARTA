import { ExternalLink, Info, QrCode, RefreshCw, ShieldCheck } from 'lucide-react'
import { QRCodeSVG } from 'qrcode.react'
import { useState } from 'react'
import { useLocation } from 'react-router-dom'
import { write, type Config, type PublicPayment } from './api'
import { moment, money } from './format'
import { Badge, Brand, Feedback, Loading, ModeNotice, ReceiptCard, useResource } from './ui'

export function PublicCheckout() {
  const location = useLocation()
  const token = location.hash.slice(1)
  const path = '/api/public/' + encodeURIComponent(token || 'invalido')
  const { data, error, reload } = useResource<PublicPayment>(path, 6500)
  const config = useResource<Config>('/api/config')
  const [readTerms, setReadTerms] = useState(false)
  const [showQr, setShowQr] = useState(false)
  const [busy, setBusy] = useState(false)
  const [failure, setFailure] = useState<unknown>()

  async function simulate() {
    setBusy(true)
    setFailure(undefined)
    try {
      await write<void>(path + '/simular')
      reload()
    } catch (error) {
      setFailure(error)
    } finally {
      setBusy(false)
    }
  }

  return <div className="public-shell">
    <header className="public-top"><Brand /><span><ShieldCheck aria-hidden="true" size={17} /> Resumen de cobro</span></header>
    <main className="public-main" id="main" tabIndex={-1}>
      {data?.simulated && <ModeNotice />}
      {error != null && <Feedback error={error} retry={reload} />}
      {!data && error == null && <Loading />}
      {failure != null && <Feedback error={failure} />}
      {data && <section className="card checkout">
        <span className="symbol blue"><QrCode size={24} aria-hidden="true" /></span>
        <h1>{data.type === 'ANTICIPO' ? 'Anticipo del pedido' : 'Liquidación del pedido'}</h1>
        {data.description && <p className="checkout-description">{data.description}</p>}
        <div className="checkout-amount"><span>Importe del cobro</span><strong>{money(data.amountCents)} <small>MXN</small></strong></div>
        <dl className="money-lines">{data.recipient && <><dt>Destinatario</dt><dd>{data.recipient}</dd></>}
          <dt>Referencia</dt><dd>{data.reference}</dd>
          <dt>Estado</dt><dd><Badge payment={data.status} /></dd>
          {data.status === 'PENDIENTE' && data.expiresAt &&
            <><dt>Vigencia</dt><dd>{moment(data.expiresAt)} (CDMX)</dd></>}</dl>
        {data.receipt && <ReceiptCard receipt={data.receipt} simulated={data.simulated} />}
        {data.status === 'REVISION' && <p className="mode-notice">El cobro está en revisión. Contacta al comercio para consultar su estado.</p>}
        {data.status === 'PENDIENTE' && data.simulated &&
          <div className="pay-actions"><p><Info size={17} aria-hidden="true" /> Esta operación registra una confirmación de prueba.</p>
            <button className="button primary" disabled={busy} onClick={simulate}>{busy ? 'Procesando prueba…' : 'Simular pago'}</button></div>}
        {data.status === 'PENDIENTE' && data.checkoutUrl && <div className="pay-actions">
          <p>Verifica el receptor, el importe y el medio de pago en el checkout. Regresa aquí para consultar la confirmación.</p>
          <a className="button primary" rel="noreferrer" href={data.checkoutUrl}>Abrir checkout</a>
        </div>}
        {data.status === 'PENDIENTE' && data.qr && config.data?.mode === 'pey' &&
          <div className="pay-actions">
            <p><Info size={17} aria-hidden="true" /> Abre CoDi en tu app bancaria. Verifica el importe y el destinatario antes de confirmar.</p>
            <div className="button-row">
              <a className="text-link" href={config.data.privacyUrl} rel="noreferrer" target="_blank">Aviso de privacidad <ExternalLink size={14} /></a>
              <a className="text-link" href={config.data.termsUrl} rel="noreferrer" target="_blank">Condiciones del anticipo <ExternalLink size={14} /></a>
            </div>
            <label className="radio"><input type="checkbox" checked={readTerms} onChange={e => {
              setReadTerms(e.target.checked)
              if (!e.target.checked) setShowQr(false)
            }} /> He leído el aviso y las condiciones del cobro.</label>
            {showQr ? <div className="qr-block">
              <QRCodeSVG value={data.qr} level="L" size={252} marginSize={4} title="Código CoDi para escanear con la app bancaria" />
              <p>Escanea el código desde tu aplicación bancaria. Si tu banco requiere la cámara, abre este enlace en otra pantalla.</p>
            </div> : <button className="button primary" disabled={!readTerms} onClick={() => setShowQr(true)}>Mostrar QR CoDi</button>}
          </div>}
        {data.status === 'PENDIENTE' && <button className="button outline small" onClick={reload}>
          <RefreshCw size={16} aria-hidden="true" /> Actualizar estado</button>}
      </section>}
    </main>
  </div>
}
