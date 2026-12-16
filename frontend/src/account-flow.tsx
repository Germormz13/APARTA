import { useEffect, useRef, useState, type FormEvent, type ReactNode, type RefObject } from 'react'
import { Link, useNavigate } from 'react-router-dom'
import { ApiError, write, type Config } from './api'
import { Brand, Feedback, Heading, Loading, ModeNotice, useResource } from './ui'

export const accounts = '/api/account'
export type MailPurpose = 'SIGNUP' | 'RECOVERY' | 'OLD_EMAIL' | 'NEW_EMAIL'
type PasskeyPurpose = 'ENROLL' | 'LOGIN' | 'BANK' | 'CHANGE' | 'ADD_FACTOR' | 'REVIEW' | 'RECOVER_PASSWORD' | 'RECOVER_FACTOR'
  | 'REPORT_INCIDENT' | 'DECIDE_INCIDENT'
export type Verified = { recoveryCodes: string[] }
export type Decision = { version: number; action: 'VERIFY' | 'APPROVE' | 'REJECT' | 'PAUSE'; evidenceId?: string; reason?: string }

export async function passkey(purpose: PasskeyPurpose, target?: string, password?: string, decision?: Decision) {
  if (typeof PublicKeyCredential === 'undefined') {
    throw new ApiError(422, 'Este navegador no admite passkeys. Usa un navegador y dispositivo compatibles.')
  }
  const { publicKey } = await write<{ publicKey: PublicKeyCredentialCreationOptionsJSON & PublicKeyCredentialRequestOptionsJSON }>(
    '/api/mfa/options', { purpose, target, password: purpose === 'ENROLL' ? undefined : password, decision })
  const create = ['ENROLL', 'ADD_FACTOR', 'RECOVER_FACTOR'].includes(purpose)
  const credential = await (create ? navigator.credentials.create({
    publicKey: PublicKeyCredential.parseCreationOptionsFromJSON(publicKey),
  }) : navigator.credentials.get({
    publicKey: PublicKeyCredential.parseRequestOptionsFromJSON(publicKey),
  })).catch(() => { throw new ApiError(422, 'No se completó la comprobación del dispositivo. Intenta de nuevo.') })
  if (!(credential instanceof PublicKeyCredential)) {
    throw new ApiError(422, 'No se recibió una passkey.')
  }
  const serialized = credential.toJSON() as RegistrationResponseJSON | AuthenticationResponseJSON
  const response = serialized.response
  const proof = {
    id: serialized.id, rawId: serialized.rawId, type: serialized.type,
    response: {
      clientDataJSON: response.clientDataJSON,
      ...('attestationObject' in response ? { attestationObject: response.attestationObject } : {
        authenticatorData: response.authenticatorData, signature: response.signature, userHandle: response.userHandle,
      }),
    },
  }
  if (purpose === 'ENROLL') {
    return write<Verified>('/api/registration/finish', { flow: target, password, credential: proof })
  }
  return await write<Verified | undefined>('/api/mfa/verify', proof) ?? { recoveryCodes: [] }
}

export function loginPassword(username: string, password: string) {
  return write<{ mfa: true } | undefined>('/api/auth/login', new URLSearchParams({ username, password }))
}

export function text(form: FormData, name: string) {
  return String(form.get(name) ?? '')
}

export function useAction(invalidField?: RefObject<HTMLElement | null>) {
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<unknown>()
  const active = useRef(false)
  const feedback = useRef<HTMLDivElement>(null)
  const invalid = error instanceof ApiError && [400, 422].includes(error.status)
  useEffect(() => {
    if (error != null) ((invalid ? invalidField?.current : null) ?? feedback.current)?.focus()
  }, [error, invalid, invalidField])
  async function run(action: () => Promise<void>) {
    if (active.current) return
    active.current = true
    setBusy(true)
    setError(undefined)
    try {
      await action()
    } catch (failure) {
      setError(failure)
    } finally {
      active.current = false
      setBusy(false)
    }
  }
  return { busy, run, invalid,
    error: error == null ? null : <div ref={feedback} tabIndex={-1}><Feedback error={error} /></div> }
}

export function AccountPage({ title, children, config }: { title: string; children: ReactNode; config?: Config }) {
  return <main className="account-page" id="main" tabIndex={-1}>
    <header className="account-navigation"><Brand /><Link to="/">Volver al inicio</Link></header>
    <div className="account-surface">
      {config?.mode === 'local' && <ModeNotice />}
      <Heading title={title} />
      {children}
    </div>
  </main>
}

export function accountPath(path: string, config?: Config) {
  return config?.accountCapture && config.accountOrigin ? config.accountOrigin + path : path
}

export function AccountOriginNotice({ config, path }: { config: Config; path: string }) {
  return config.accountCapture
    ? <a className="button primary" href={accountPath(path, config)}>Continuar en localhost</a>
    : <p role="status">Abre APARTA en {config.accountOrigin} para usar tu passkey.</p>
}

export function StepTitle({ children }: { children: ReactNode }) {
  const title = useRef<HTMLHeadingElement>(null)
  useEffect(() => { title.current?.focus() }, [])
  return <h2 ref={title} tabIndex={-1}>{children}</h2>
}

export function PassInput({ id = 'secret', fresh = false }: { id?: string; fresh?: boolean }) {
  return <><label htmlFor={id}>{fresh ? 'Nueva contraseña' : 'Contraseña actual'}</label>
    <input id={id} name={id} type="password" autoComplete={fresh ? 'new-password' : 'current-password'}
      minLength={fresh ? 15 : undefined} maxLength={256} required />
    {fresh && <small>Usa de 15 a 128 caracteres. Puedes pegar una frase o usar un gestor de contraseñas.</small>}
  </>
}

export function CodeForm({ purpose, target, label, verified }: {
  purpose: MailPurpose; target?: string; label: string; verified: () => void
}) {
  const field = useRef<HTMLInputElement>(null)
  const action = useAction(field)
  const [sent, setSent] = useState(false)
  const [until, setUntil] = useState(() => ['SIGNUP', 'RECOVERY'].includes(purpose) ? Date.now() + 60_000 : 0)
  const [now, setNow] = useState(Date.now)
  useEffect(() => {
    if (!until) return
    const timer = window.setInterval(() => setNow(Date.now()), 1000)
    return () => window.clearInterval(timer)
  }, [until])
  const wait = Math.max(0, Math.ceil((until - now) / 1000))
  const prefix = 'code-' + purpose.toLowerCase()
  function verify(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    const form = new FormData(event.currentTarget)
    void action.run(async () => {
      const code = text(form, 'code')
      if (purpose === 'SIGNUP') await write('/api/registration/verify', { flow: target, code })
      else await write(accounts + '/email/verifications', { purpose, target, code })
      verified()
    })
  }
  return <section className="account-proof">
    {action.error && <div id={prefix + '-feedback'}>{action.error}</div>}
    {sent && <p role="status">Si la verificación está disponible, se envió un código.</p>}
    <form className="form" onSubmit={verify}>
      <label htmlFor={prefix}>{label}</label>
      <input id={prefix} ref={field} name="code" inputMode="numeric" autoComplete="one-time-code" pattern="[0-9]{8}"
        maxLength={8} required aria-invalid={action.invalid || undefined}
        aria-describedby={prefix + '-hint' + (action.invalid ? ' ' + prefix + '-feedback' : '')} />
      <small id={prefix + '-hint'}>Ocho dígitos. El código vence en 10 minutos.</small>
      <div className="button-row">
        <button className="button primary" disabled={action.busy}>Verificar código</button>
        <button className="button outline" type="button" disabled={action.busy || wait > 0} onClick={() => void action.run(async () => {
          await write(accounts + '/email/challenges', { purpose, target })
          setSent(true)
          setNow(Date.now())
          setUntil(Date.now() + 60_000)
        })}>{wait > 0 ? 'Reenviar en ' + wait + ' s' : ['SIGNUP', 'RECOVERY'].includes(purpose) || sent ? 'Reenviar código' : 'Enviar código'}</button>
      </div>
    </form>
  </section>
}

export function RecoveryCodes({ codes, next, label, children }: {
  codes: string[]; next: string; label: string; children?: ReactNode
}) {
  return <section className="account-card">
    <StepTitle>Códigos de recuperación</StepTitle>
    <p>Guárdalos en un lugar seguro. Cada código se usa una vez y esta pantalla los muestra únicamente al emitirlos.</p>
    <ul className="recovery-codes">{codes.map(code => <li key={code}><code>{code}</code></li>)}</ul>
    <div className="button-row">
      <Link className="button primary" to={next}>{label}</Link>
      {children}
    </div>
  </section>
}

export function Consent({ version, bank = false, config }: { version: string; bank?: boolean; config?: Config }) {
  const id = bank ? 'bank-consent' : 'account-consent'
  const cloud = !bank && config && !config.accountCapture
  return <div className="account-consent">
    <details id={id + '-notice'}>
      <summary>{cloud ? 'Aviso de privacidad' : 'Aviso del entorno de pruebas'} ({version})</summary>
      {cloud ? <p>APARTA usa tu correo para verificar tu cuenta, recuperar el acceso y enviarte avisos de seguridad.
        Resend procesa los mensajes. Consulta el <a href={config.privacyUrl}>aviso de privacidad</a> para conocer
        el canal de contacto y revisa los <a href={config.termsUrl}>términos de uso</a>.</p>
        : <p>APARTA utiliza datos ficticios para verificar el acceso{bank ? ' y probar la autorización de un receptor' : ''}.
          Usa datos sintéticos. El correo de prueba se protege y queda disponible solo en el buzón autorizado.</p>}
      {bank && <p>La CLABE sintética se usa al confirmar la propuesta. El historial conserva una máscara y la referencia del caso.</p>}
    </details>
    <label className="account-check" htmlFor={id}>
      <input id={id} name="consent" type="checkbox" required aria-describedby={id + '-notice'} />
      <span>{bank ? 'Autorizo tratar los datos bancarios de prueba para verificar este receptor.'
        : cloud ? 'Acepto el aviso de privacidad.' : 'Acepto el aviso de privacidad del entorno de pruebas.'}</span>
    </label>
  </div>
}

export function Registration() {
  const { data: config, error } = useResource<Config>('/api/config')
  const resume = useResource<{ flow: string; verified: boolean }>('/api/registration')
  const [step, setStep] = useState<'signup' | 'mail' | 'password' | 'codes'>()
  const [current, setCurrent] = useState<string>()
  const [codes, setCodes] = useState<string[]>([])
  const action = useAction()
  const submission = useRef<{ payload: string; key: string }>(null)
  const flow = current ?? resume.data?.flow
  const stage = step ?? (resume.data ? resume.data.verified ? 'password' : 'mail' : 'signup')
  function cancel() {
    void action.run(async () => {
      await write('/api/registration/cancel')
      submission.current = null
      setCurrent(undefined)
      setStep('signup')
    })
  }
  return <AccountPage title="Crear cuenta" config={config}>
    {error != null ? <Feedback error={error} /> : !config ? <Loading /> : !config.registration ?
      <p role="status">El registro está pausado.</p> : config.accountOrigin !== window.location.origin ?
        <div className="account-card">
          <AccountOriginNotice config={config} path="/registro" />
        </div> : <>
      {action.error}
      {stage === 'signup' && <form className="form account-card" onSubmit={event => {
        event.preventDefault()
        const form = new FormData(event.currentTarget)
        void action.run(async () => {
          const input = {
            username: text(form, 'username'), name: text(form, 'name'), email: text(form, 'email'), notice: config.accountNotice,
            consent: form.has('consent'),
          }
          const payload = JSON.stringify(input)
          if (submission.current?.payload !== payload) submission.current = { payload, key: crypto.randomUUID() }
          const result = await write<{ flow: string; verified: boolean }>('/api/registration', input, submission.current.key)
          setCurrent(result.flow)
          setStep(result.verified ? 'password' : 'mail')
        })
      }}>
        <h2>Paso 1 de 3 · Tus datos</h2>
        <label htmlFor="registration-user">Usuario</label>
        <input id="registration-user" name="username" autoComplete="username" minLength={3} maxLength={32} required />
        <label htmlFor="registration-name">Nombre comercial</label>
        <input id="registration-name" name="name" autoComplete="organization" maxLength={120} required />
        <label htmlFor="registration-email">Correo electrónico</label>
        <input id="registration-email" type="email" name="email" autoComplete={config.accountCapture ? 'off' : 'email'} maxLength={254} required
          aria-describedby="email-hint" />
        <small id="email-hint">{config.accountCapture ? 'En este piloto usa un correo ficticio.' : 'Usa un correo al que tengas acceso.'}</small>
        <Consent version={config.accountNotice ?? ''} config={config} />
        <button className="button primary" disabled={action.busy}>Continuar al correo</button>
      </form>}
      {stage === 'mail' && <div className="account-card">
        <StepTitle>Paso 2 de 3 · Verifica tu correo</StepTitle>
        <p role="status">{config.accountCapture ? 'Si procede, recibirás un código. Consulta el buzón de pruebas.'
          : 'Si la solicitud es válida, recibirás un código en tu correo.'}</p>
        <CodeForm purpose="SIGNUP" target={flow} label="Código de correo" verified={() => setStep('password')} />
        <button className="button outline" disabled={action.busy} onClick={cancel}>Corregir correo</button>
      </div>}
      {stage === 'password' && <form className="form account-card" onSubmit={event => {
        event.preventDefault()
        const form = new FormData(event.currentTarget)
        void action.run(async () => {
          setCodes((await passkey('ENROLL', flow, text(form, 'secret'))).recoveryCodes)
          setStep('codes')
        })
      }}>
        <StepTitle>Paso 3 de 3 · Protege tu acceso</StepTitle>
        <p>Confirma con el PIN, la biometría o la llave de seguridad de tu dispositivo.</p>
        <PassInput fresh />
        <button className="button primary" disabled={action.busy}>Crear passkey</button>
        <button className="button outline" type="button" disabled={action.busy} onClick={cancel}>Cancelar alta</button>
      </form>}
      {stage === 'codes' && <RecoveryCodes codes={codes} next="/" label="Ir al panel">
        {config.bankOnboarding && <Link className="button outline" to="/cuenta">Configurar cuenta receptora</Link>}
      </RecoveryCodes>}
    </>}
  </AccountPage>
}

export function SecureLogin() {
  const { data: config } = useResource<Config>('/api/config')
  const [ready, setReady] = useState(false)
  const navigate = useNavigate()
  const action = useAction()
  return <AccountPage title="Acceso con passkey" config={config}>
    {action.error}
    {config?.accountOrigin && config.accountOrigin !== window.location.origin ?
      <AccountOriginNotice config={config} path="/acceso-seguro" />
      : ready ? <section className="account-card">
      <StepTitle>Verifica con tu dispositivo</StepTitle>
      <div className="button-row">
        <button className="button primary" disabled={action.busy} onClick={() => void action.run(async () => {
          await passkey('LOGIN')
          navigate('/cuenta')
        })}>Usar passkey</button>
        <button className="button outline" disabled={action.busy} onClick={() => setReady(false)}>Volver a ingresar contraseña</button>
      </div>
    </section> : <form className="form account-card" onSubmit={event => {
      event.preventDefault()
      const form = new FormData(event.currentTarget)
      void action.run(async () => {
        const result = await loginPassword(text(form, 'username'), text(form, 'secret'))
        if (result?.mfa) setReady(true)
        else navigate('/')
      })
    }}>
      <label htmlFor="secure-username">Usuario</label>
      <input id="secure-username" name="username" autoComplete="username" maxLength={32} required />
      <PassInput />
      <button className="button primary" disabled={action.busy}>Continuar con passkey</button>
    </form>}
    <a href={accountPath('/recuperar', config)}>Recuperar acceso</a>
  </AccountPage>
}

type RecoveryKind = 'PASSWORD' | 'FACTOR' | 'REVIEW'

export function RecoverAccount() {
  const { data: config } = useResource<Config>('/api/config')
  const [flow, setFlow] = useState<{ id: string; kind: RecoveryKind }>()
  const [stage, setStage] = useState<'mail' | 'identity' | 'complete' | 'done'>('mail')
  const [codes, setCodes] = useState<string[]>([])
  const action = useAction()
  if (config?.accountOrigin && config.accountOrigin !== window.location.origin) {
    return <AccountPage title="Recuperar acceso" config={config}>
      <AccountOriginNotice config={config} path="/recuperar" />
    </AccountPage>
  }
  return <AccountPage title="Recuperar acceso" config={config}>
    {action.error}
    {!flow ? <form className="form account-card" onSubmit={event => {
      event.preventDefault()
      const form = new FormData(event.currentTarget)
      const kind = text(form, 'kind') as RecoveryKind
      void action.run(async () => {
        const { id } = await write<{ id: string }>('/api/recovery/start', { email: text(form, 'email'), kind })
        setFlow({ id, kind })
        if (kind === 'FACTOR') setStage('identity')
      })
    }}>
      <label htmlFor="recovery-email">Correo verificado</label>
      <input id="recovery-email" name="email" type="email" autoComplete="off" maxLength={254} required />
      <label htmlFor="recovery-kind">Qué necesitas recuperar</label>
      <select id="recovery-kind" name="kind"><option value="PASSWORD">Contraseña</option>
        <option value="FACTOR">Passkey</option><option value="REVIEW">Ya no tengo las pruebas necesarias</option></select>
      <button className="button primary" disabled={action.busy}>Solicitar recuperación</button>
    </form> : flow.kind === 'REVIEW' ? <p role="status">Si la cuenta coincide, se registró una solicitud pendiente de revisión.</p>
      : stage === 'mail' ? <section className="account-card"><StepTitle>Verifica el correo anterior</StepTitle>
        <p role="status">Si la cuenta coincide, recibirás un código en el canal verificado.</p>
        <CodeForm purpose="RECOVERY" label="Código de correo" verified={() => setStage('identity')} /></section>
        : stage === 'identity' ? <section className="account-card">
          <StepTitle>Comprueba tu identidad</StepTitle>
          {flow.kind === 'PASSWORD' ? <button className="button primary" disabled={action.busy}
            onClick={() => void action.run(async () => {
              await passkey('RECOVER_PASSWORD', flow.id)
              setStage('complete')
            })}>Verificar con passkey</button> : <form className="form" onSubmit={event => {
            event.preventDefault()
            const form = new FormData(event.currentTarget)
            void action.run(async () => {
              await write('/api/recovery/proof', {
                id: flow.id, password: text(form, 'secret'), recoveryCode: text(form, 'recoveryCode'),
              })
              setStage('complete')
            })
          }}>
            <PassInput />
            <label htmlFor="recovery-code">Código de recuperación</label>
            <input id="recovery-code" name="recoveryCode" type="password" autoComplete="off" maxLength={22} required />
            <button className="button primary" disabled={action.busy}>Verificar identidad</button>
          </form>}
        </section> : stage === 'complete' ? <section className="account-card">
          <StepTitle>{flow.kind === 'PASSWORD' ? 'Establece tu nueva contraseña' : 'Registra una passkey nueva'}</StepTitle>
          {flow.kind === 'FACTOR' && <p>Usa el dispositivo o la llave de seguridad que conservarás para iniciar sesión.</p>}
          {flow.kind === 'PASSWORD' ? <form className="form" onSubmit={event => {
            event.preventDefault()
            const form = new FormData(event.currentTarget)
            void action.run(async () => {
              await write('/api/recovery/finish', { id: flow.id, password: text(form, 'secret') })
              setStage('done')
            })
          }}>
            <PassInput fresh /><button className="button primary" disabled={action.busy}>Guardar nueva contraseña</button>
          </form> : <button className="button primary" disabled={action.busy} onClick={() => void action.run(async () => {
            setCodes((await passkey('RECOVER_FACTOR', flow.id)).recoveryCodes)
            setStage('done')
          })}>Crear passkey nueva</button>}
        </section> : codes.length ? <RecoveryCodes codes={codes} next="/acceso-seguro" label="Volver a iniciar sesión" />
          : <section className="account-card"><StepTitle>Acceso recuperado</StepTitle>
            <p role="status">{config?.accountCapture
              ? 'Se cerraron las sesiones. El destino de cobro se mantiene y los cambios bancarios quedan en espera durante 48 horas.'
              : 'Se cerraron las sesiones. Vuelve a iniciar sesión con tu nueva contraseña.'}</p>
            <Link className="button primary" to="/acceso-seguro">Volver a iniciar sesión</Link>
          </section>}
  </AccountPage>
}
