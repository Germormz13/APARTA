import { useState, type FormEvent } from 'react'
import { Link } from 'react-router-dom'
import { Clock3, ShieldCheck } from 'lucide-react'
import { accounts, AccountPage, CodeForm, Consent, PassInput, passkey, RecoveryCodes, StepTitle,
  text, useAction, type Decision } from './account-flow'
import { ApiError, write, type Config } from './api'
import { moment } from './format'
import { Feedback, Loading, useResource } from './ui'

type Receiver = {
  id: string; version: number; state: string; bank: string; lastFour: string; entity: 'PERSON' | 'BUSINESS'
  providerActive: boolean; ownershipVerified: boolean; eligibleAt?: string; assignedDuty?: 'REVIEW' | 'APPROVE'
  reason?: string
}
type Factor = { id: string; createdAt: string; lastUsedAt?: string }
type Activity = { action: string; at: string; to?: string; correlationId: string }
type Profile = {
  id: string; username: string; name: string; email: string; duty?: string; bankBlockedUntil?: string;
  version: number; factors: Factor[]; bank?: { active?: Receiver; candidate?: Receiver; lastClosed?: Receiver; replacing: boolean }; activity: Activity[]
}

const states: Record<string, string> = {
  PENDING: 'Por confirmar', REVIEW: 'En revisión', UNCERTAIN: 'Pendiente de conciliación', WAITING: 'En periodo de espera',
  ACTIVE: 'Vigente', REPLACED: 'Reemplazado', CANCELLED: 'Cancelado', EXPIRED: 'Vencido', REJECTED: 'Rechazado',
  SUSPENDED: 'Suspendido',
}
const changeLabels = {
  NAME: 'Nombre visible', USERNAME: 'Usuario', EMAIL: 'Correo', PASSWORD: 'Contraseña',
  FACTOR_ADD: 'Agregar passkey', FACTOR_REMOVE: 'Retirar passkey', CODES: 'Renovar códigos de recuperación',
}
type ChangeKind = keyof typeof changeLabels
type Change = { id: string; kind: ChangeKind; version: number; masked?: string }

function BankStatus({ value }: { value: Receiver }) {
  return <div className="bank-status">
    <strong>{value.bank} · CLABE terminada en {value.lastFour}</strong>
    <p role="status" className="bank-state">{value.state === 'ACTIVE' ? <ShieldCheck size={18} aria-hidden="true" />
      : <Clock3 size={18} aria-hidden="true" />}{states[value.state] ?? value.state}</p>
    {value.eligibleAt && value.state === 'WAITING' &&
      <p>Fecha más temprana de vigencia: {moment(value.eligibleAt)} (CDMX).</p>}
  </div>
}

export function AccountCenter() {
  const profile = useResource<Profile>(accounts)
  const { data: config } = useResource<Config>('/api/config')
  const action = useAction()
  const [revoked, setRevoked] = useState(false)
  const [codes, setCodes] = useState<string[]>([])
  return <AccountPage title="Mi cuenta" config={config}>
    {action.error}
    {codes.length > 0 ? <RecoveryCodes codes={codes} next="/acceso-seguro" label="Iniciar sesión de nuevo" /> :
      revoked ? <section className="account-card">
        <StepTitle>Cambio confirmado</StepTitle>
        <p role="status">Por seguridad, vuelve a iniciar sesión.</p>
        <Link to="/acceso-seguro" className="button primary">Iniciar sesión</Link>
      </section> : profile.error instanceof ApiError && profile.error.status === 401 ? <section className="account-card">
        <p>Inicia sesión con tu cuenta registrada para gestionar tus datos.</p>
        <Link to="/acceso-seguro" className="button primary">Iniciar sesión</Link>
      </section> : profile.error != null ? <Feedback error={profile.error} retry={profile.reload} /> :
        !profile.data || !config ? <Loading /> : <>
          <div className="account-toolbar">
            {!profile.data.duty && <Link to="/" className="button outline">Ir al panel</Link>}
            <button className="button outline" disabled={action.busy} onClick={() => void action.run(async () => {
              await write('/api/auth/logout')
              window.location.assign('/')
            })}>Cerrar sesión</button>
          </div>
          <section className="account-card">
            <h2>Identidad verificada</h2>
            <dl className="account-details">
              <div><dt>Usuario</dt><dd>{profile.data.username}</dd></div>
              <div><dt>Nombre visible</dt><dd>{profile.data.name}</dd></div>
              <div><dt>Correo</dt><dd>{profile.data.email}</dd></div>
              <div><dt>Passkeys activas</dt><dd>{profile.data.factors.length}</dd></div>
            </dl>
            <Changes profile={profile.data} changed={(newCodes, signedOut) => {
              setCodes(newCodes)
              setRevoked(signedOut)
              if (!signedOut) profile.reload()
            }} />
          </section>
          {profile.data.duty ? profile.data.duty === 'SUPPORT' ? <Incidents support /> : <>
            <ReviewQueue />{profile.data.duty === 'APPROVE' && <Incidents support={false} />}
          </> : <Bank profile={profile.data} config={config} updated={profile.reload} />}
          <section className="account-card">
            <h2>Actividad reciente</h2>
            {profile.data.activity.length ? <ul className="account-activity">
              {profile.data.activity.map((event, index) => <li key={event.correlationId + ':' + index}>
                <span>{activityLabel(event.action)}</span><time dateTime={event.at}>{moment(event.at)} (CDMX)</time>
              </li>)}</ul> : <p>No hay actividad registrada.</p>}
          </section>
        </>}
  </AccountPage>
}

function activityLabel(action: string) {
  const labels: Record<string, string> = {
    CUENTA_ACTIVADA: 'Cuenta activada', REGISTRO_INICIADO: 'Registro iniciado', CORREO_VERIFICADO: 'Correo verificado',
    ACCESO_MFA: 'Acceso verificado', CAMBIO_PROPUESTO: 'Cambio solicitado', CAMBIO_CONFIRMADO: 'Cambio confirmado',
    CAMBIO_CANCELADO: 'Cambio cancelado', RECEPTOR_PROPUESTO: 'Receptor propuesto', RECEPTOR_PRESENTADO: 'Receptor enviado',
    RECEPTOR_APROBADO: 'Receptor aprobado', TITULARIDAD_VERIFICADA: 'Titularidad verificada',
    ESTADO_RECEPTOR: 'Estado del receptor actualizado', RECEPTOR_REEMPLAZADO: 'Receptor reemplazado',
    RECEPTOR_CANCELADO: 'Receptor cancelado', SESIONES_REVOCADAS: 'Sesiones cerradas',
    RECUPERACION_INICIADA: 'Recuperación iniciada', RECUPERACION_COMPLETADA: 'Acceso recuperado',
  }
  return labels[action] || 'Verificación registrada'
}

function Changes({ profile, changed }: { profile: Profile; changed: (codes: string[], signedOut: boolean) => void }) {
  const [kind, setKind] = useState<ChangeKind>('NAME')
  const [current, setCurrent] = useState<Change>()
  const [oldMail, setOldMail] = useState(false)
  const [newMail, setNewMail] = useState(false)
  const [secondFactor, setSecondFactor] = useState(false)
  const action = useAction()
  function start(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    const form = new FormData(event.currentTarget)
    void action.run(async () => {
      setCurrent(await write<Change>(accounts + '/changes',
        { kind, value: text(form, 'value'), version: profile.version }, crypto.randomUUID()))
      setOldMail(false)
      setNewMail(false)
      setSecondFactor(false)
    })
  }
  return <details className="account-actions" open={current ? true : undefined}>
    <summary>Cambiar datos de acceso</summary>
    {action.error}
    {!current ? <form className="form" onSubmit={start}>
      <label htmlFor="change-kind">Dato que deseas cambiar</label>
      <select id="change-kind" value={kind} onChange={event => setKind(event.target.value as ChangeKind)}>
        {Object.entries(changeLabels).filter(([key]) => key !== 'FACTOR_REMOVE' || profile.factors.length > 1)
          .map(([key, label]) => <option key={key} value={key}>{label}</option>)}
      </select>
      {kind === 'PASSWORD' ? <PassInput fresh id="value" /> : kind === 'FACTOR_REMOVE' ? <>
        <label htmlFor="change-value">Passkey que deseas retirar</label>
        <select id="change-value" name="value" required defaultValue="">
          <option value="" disabled>Elige una passkey</option>
          {profile.factors.map((factor, index) => <option key={factor.id} value={factor.id}>
            Passkey {index + 1} · {moment(factor.createdAt)} (CDMX)
          </option>)}
        </select>
        <small>Durante la confirmación, usa otra passkey registrada.</small>
      </> : ['USERNAME', 'NAME', 'EMAIL'].includes(kind) && <>
        <label htmlFor="change-value">Nuevo dato</label>
        <input id="change-value" name="value" key={kind} type={kind === 'EMAIL' ? 'email' : 'text'}
          maxLength={kind === 'NAME' ? 120 : kind === 'USERNAME' ? 32 : 254} autoComplete="off" required />
      </>}
      <button className="button outline" disabled={action.busy}>Preparar cambio</button>
    </form> : <div className="account-proof">
      <StepTitle>Confirma {changeLabels[current.kind].toLowerCase()}</StepTitle>
      {current.masked && <p className="candidate-value">Dato propuesto: <strong>{current.masked}</strong></p>}
      {current.kind === 'EMAIL' && <>
        {oldMail ? <p role="status">Correo actual verificado.</p> :
          <CodeForm purpose="OLD_EMAIL" target={current.id} label="Código del correo actual" verified={() => setOldMail(true)} />}
        {newMail ? <p role="status">Correo nuevo verificado.</p> :
          <CodeForm purpose="NEW_EMAIL" target={current.id} label="Código del correo nuevo" verified={() => setNewMail(true)} />}
      </>}
      {secondFactor ? <button className="button primary" disabled={action.busy} onClick={() => void action.run(async () => {
        await passkey('ADD_FACTOR', current.id)
        changed([], true)
      })}>Registrar passkey alternativa</button> :
        (current.kind !== 'EMAIL' || (oldMail && newMail)) && <form className="form" onSubmit={event => {
          event.preventDefault()
          const form = new FormData(event.currentTarget)
          void action.run(async () => {
            await passkey('CHANGE', current.id, text(form, 'change-password'))
            if (current.kind === 'FACTOR_ADD') {
              setSecondFactor(true)
              return
            }
            const result = await write<{ recoveryCodes: string[]; signedOut: boolean } | undefined>(
              accounts + '/changes/' + current.id + '/confirm', { version: current.version })
            setCurrent(undefined)
            changed(result?.recoveryCodes ?? [], result?.signedOut ?? current.kind !== 'NAME')
          })
        }}>
          <PassInput id="change-password" />
          <button className="button primary" disabled={action.busy}>Verificar con passkey y confirmar</button>
        </form>}
      <button className="button outline" disabled={action.busy} onClick={() => void action.run(async () => {
        await write(accounts + '/changes/' + current.id + '/cancel', { version: current.version })
        setCurrent(undefined)
      })}>Cancelar cambio</button>
    </div>}
  </details>
}

function Bank({ profile, config, updated }: { profile: Profile; config: Config; updated: () => void }) {
  const [draft, setDraft] = useState<Receiver>()
  const [confirmed, setConfirmed] = useState(false)
  const [idempotency, setIdempotency] = useState('')
  const action = useAction()
  const candidate = draft || profile.bank?.candidate
  const active = profile.bank?.active
  const enabled = profile.bank?.replacing ? config.bankChanges : config.bankOnboarding
  const blocked = profile.bankBlockedUntil && Date.parse(profile.bankBlockedUntil) > Date.now()
  const notice = config.accountNotice ?? ''
  function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    const form = new FormData(event.currentTarget)
    const proposal = {
      bankCode: text(form, 'bankCode'), alias: text(form, 'alias'), holder: text(form, 'holder'),
      entity: text(form, 'entity'), clabe: text(form, 'clabe'),
      consent: form.has('consent'), notice,
    }
    const html = event.currentTarget
    html.reset()
    void action.run(async () => {
      if (draft) {
        await passkey('BANK', draft.id, text(form, 'bank-password'))
        setDraft(await write<Receiver>(accounts + '/bank-requests/' + draft.id + '/submit', {
          version: draft.version, proposal,
        }, idempotency))
        setConfirmed(true)
      } else {
        setDraft(await write<Receiver>(accounts + '/bank-requests', proposal, crypto.randomUUID()))
        setIdempotency(crypto.randomUUID())
        setConfirmed(false)
      }
      updated()
    })
  }
  return <section className="account-card">
    <h2>{active ? 'Cuenta receptora' : 'Paso 3 de 3 · Cuenta receptora'}</h2>
    {action.error}
    {active ? <BankStatus value={active} /> : <>
      <p role="status">Los nuevos cobros estarán disponibles cuando haya un receptor vigente.</p>
      {!candidate && <Link to="/" className="button outline">Completar después</Link>}
    </>}
    {active && candidate && <p role="status">Sigues cobrando en ••{active.lastFour}. La cuenta ••{candidate.lastFour} sigue en trámite.</p>}
    {!candidate && profile.bank?.lastClosed?.state === 'REJECTED' && <p role="status">
      La última solicitud fue rechazada. {rejectionText(profile.bank.lastClosed.reason)}
    </p>}
    {blocked && <p role="status">Cambios bancarios en espera hasta {moment(profile.bankBlockedUntil!)} (CDMX).</p>}
    {candidate && <>
      <h3>Solicitud de receptor</h3><BankStatus value={candidate} />
      {confirmed && <p role="status">Solicitud enviada a revisión.</p>}
      <div className="button-row">
        <button className="button outline" disabled={action.busy} onClick={() => void action.run(async () => {
          setDraft(undefined)
          updated()
        })}>Actualizar estado</button>
        {['PENDING', 'REVIEW', 'WAITING', 'UNCERTAIN'].includes(candidate.state) &&
          <button className="button outline" disabled={action.busy} onClick={() => void action.run(async () => {
            await write(accounts + '/bank-requests/' + candidate.id + '/cancel', { version: candidate.version })
            setDraft(undefined)
            setConfirmed(false)
            updated()
          })}>Cancelar solicitud</button>}
      </div>
    </>}
    {enabled && !blocked && (!candidate || draft?.state === 'PENDING') &&
      <form className="form account-proof" onSubmit={submit} key={draft?.id ?? 'new-bank'}>
        {draft ? <StepTitle>Confirma los datos del receptor</StepTitle> : <h3>{active ? 'Proponer reemplazo' : 'Vincular receptor'}</h3>}
        {draft && <p>Vuelve a ingresar los mismos datos de la propuesta.</p>}
        <label htmlFor="bank-code">Banco</label>
        <select id="bank-code" name="bankCode">
          <option value="000">Banco de prueba APARTA (000)</option>
          <option value="999">Cooperativa de prueba (999)</option>
        </select>
        <label htmlFor="bank-alias">Alias de la cuenta</label>
        <input id="bank-alias" name="alias" maxLength={80} autoComplete="off" required />
        <label htmlFor="bank-holder">Titular sintético</label>
        <input id="bank-holder" name="holder" maxLength={120} autoComplete="off" required />
        <label htmlFor="bank-entity">Tipo de titular</label>
        <select id="bank-entity" name="entity"><option value="PERSON">Persona física</option>
          <option value="BUSINESS">Persona moral</option></select>
        <label htmlFor="bank-clabe">CLABE sintética</label>
        <input id="bank-clabe" name="clabe" type="password" inputMode="numeric" pattern="[0-9]{18}" maxLength={18}
          autoComplete="off" aria-describedby="bank-clabe-hint" required />
        <small id="bank-clabe-hint">18 dígitos. El prefijo debe coincidir con el banco de prueba.</small>
        <Consent bank version={notice} />
        {draft && <PassInput id="bank-password" />}
        <button className="button primary" disabled={action.busy}>{draft ? 'Verificar con passkey y enviar' : 'Preparar receptor'}</button>
      </form>}
    {!enabled && <p role="status">La vinculación de receptores está pausada.</p>}
  </section>
}

function rejectionText(reason?: string) {
  if (reason === 'DATOS_DISCREPANTES') return 'Revisa el banco y los datos del titular.'
  if (reason === 'SIN_TITULARIDAD') return 'Se requiere evidencia que acredite la titularidad.'
  return 'Revisa la evidencia antes de presentar otra solicitud.'
}

function ReviewQueue() {
  const { data, error, reload } = useResource<Receiver[]>('/api/reviews')
  return <section className="account-card">
    <h2>Casos asignados</h2>
    {error != null ? <Feedback error={error} retry={reload} /> : !data ? <Loading /> :
      data.length ? data.map(receiver => <ReviewItem key={receiver.id} receiver={receiver} updated={reload} />) :
        <p role="status">No hay casos asignados.</p>}
  </section>
}

function ReviewItem({ receiver, updated }: { receiver: Receiver; updated: () => void }) {
  const action = useAction()
  const [decision, setDecision] = useState<Decision['action']>('REJECT')
  return <article className="account-proof">
    <BankStatus value={receiver} />
    <p>{receiver.providerActive ? 'Activación confirmada por el proveedor.' : 'Activación del proveedor pendiente.'}
      {' '}{receiver.ownershipVerified ? 'Titularidad comprobada.' : 'Titularidad pendiente.'}</p>
    {action.error}
    {receiver.state === 'REVIEW' && <form className="form" onSubmit={event => {
      event.preventDefault()
      const form = new FormData(event.currentTarget)
      const payload = { version: receiver.version, action: decision,
        evidenceId: decision === 'VERIFY' ? text(form, 'evidence') : undefined,
        reason: decision === 'REJECT' ? text(form, 'reason') : undefined }
      void action.run(async () => {
        await passkey('REVIEW', receiver.id, text(form, 'decision-secret'), payload)
        await write('/api/reviews/' + receiver.id + '/decision', payload)
        updated()
      })
    }}>
      <label htmlFor={'decision-' + receiver.id}>Decisión del caso</label>
      <select id={'decision-' + receiver.id} value={decision} onChange={event => setDecision(event.target.value as Decision['action'])}>
        <option value="REJECT">Rechazar</option>
        {receiver.assignedDuty === 'REVIEW' && !receiver.ownershipVerified && <option value="VERIFY">Verificar titularidad</option>}
        {receiver.assignedDuty === 'APPROVE' && receiver.ownershipVerified && receiver.providerActive &&
          <option value="APPROVE">Aprobar receptor</option>}
      </select>
      {decision === 'VERIFY' && <>
        <label htmlFor={'evidence-' + receiver.id}>Referencia de evidencia sintética</label>
        <input id={'evidence-' + receiver.id} name="evidence" maxLength={36} required />
      </>}
      {decision === 'REJECT' && <>
        <label htmlFor={'reason-' + receiver.id}>Motivo del rechazo</label>
        <select id={'reason-' + receiver.id} name="reason" required>
          <option value="EVIDENCIA_INSUFICIENTE">Evidencia insuficiente</option>
          <option value="DATOS_DISCREPANTES">Datos discrepantes</option>
          <option value="SIN_TITULARIDAD">Titularidad sin validar</option>
        </select>
      </>}
      <label htmlFor={'decision-secret-' + receiver.id}>Contraseña actual</label>
      <input id={'decision-secret-' + receiver.id} name="decision-secret" type="password" autoComplete="current-password"
        maxLength={256} required />
      <button className="button primary" disabled={action.busy}>Verificar con passkey y decidir</button>
    </form>}
  </article>
}

type Incident = { id: string; receiverId: string; state: 'PENDING' | 'PAUSED' | 'REJECTED'; createdAt: string }

function Incidents({ support }: { support: boolean }) {
  const list = useResource<Incident[]>(support ? '/api/support/cases' : '/api/reviews/incidents')
  const action = useAction()
  return <section className="account-card">
    <h2>Pausas de seguridad</h2>
    {action.error}
    {support && <form className="form" onSubmit={event => {
      event.preventDefault()
      const form = new FormData(event.currentTarget)
      void action.run(async () => {
        const id = text(form, 'receiver')
        await passkey('REPORT_INCIDENT', id, text(form, 'incident-secret'))
        await write('/api/support/receivers/' + encodeURIComponent(id) + '/pause-requests')
        list.reload()
      })
    }}>
      <label htmlFor="receiver">Referencia del receptor</label>
      <input id="receiver" name="receiver" pattern="[0-9a-fA-F-]{36}" maxLength={36} required />
      <PassInput id="incident-secret" />
      <button className="button primary" disabled={action.busy}>Solicitar pausa con passkey</button>
    </form>}
    {list.error != null ? <Feedback error={list.error} retry={list.reload} /> : !list.data ? <Loading /> :
      list.data.map(item => <article className="account-proof" key={item.id}>
        <p role="status">{item.state === 'PENDING' ? 'Pausa solicitada' : item.state === 'PAUSED' ? 'Receptor suspendido' : 'Pausa rechazada'}</p>
        <small>Referencia {item.receiverId}</small>
        {!support && item.state === 'PENDING' && <form className="form" onSubmit={event => {
          event.preventDefault()
          const form = new FormData(event.currentTarget)
          void action.run(async () => {
            const decision = text(form, 'decision') as 'PAUSE' | 'REJECT'
            await passkey('DECIDE_INCIDENT', item.id, text(form, 'pause-secret'), { version: 0, action: decision })
            await write('/api/reviews/incidents/' + item.id + '/decision', { action: decision })
            list.reload()
          })
        }}>
          <label htmlFor={item.id + '-decision'}>Decisión de pausa</label>
          <select id={item.id + '-decision'} name="decision"><option value="PAUSE">Pausar receptor</option>
            <option value="REJECT">Rechazar pausa</option></select>
          <label htmlFor={item.id + '-password'}>Contraseña actual</label>
          <input id={item.id + '-password'} name="pause-secret" type="password" autoComplete="current-password" required />
          <button className="button primary" disabled={action.busy}>Confirmar con passkey</button>
        </form>}
      </article>)}
  </section>
}
