import { Activity, ArrowLeft, ArrowRight, ArrowUpRight, Banknote, ChevronRight, ClipboardList, Eye, EyeOff,
  History, LayoutDashboard, LogOut, Plus, ShieldCheck, UserPlus } from 'lucide-react'
import { useState, type FormEvent } from 'react'
import { Link, NavLink, Route, Routes, useLocation } from 'react-router-dom'
import { ApiError, read, write, type Config, type Dashboard, type OrderStatus, type Session } from './api'
import { money, orderLabels } from './format'
import { Brand, Feedback, Heading, Loading, ModeNotice, OrderTable, SummaryCards, useResource } from './ui'
import { NewOrder, OrderDetail } from './orders'
import { loginPassword, passkey, StepTitle } from './account-flow'

export function MerchantApp() {
  const session = useResource<Session>('/api/session')
  const settings = useResource<Config>('/api/config')
  const location = useLocation()
  const [logoutError, setLogoutError] = useState<unknown>()
  const [loggingOut, setLoggingOut] = useState(false)
  const unauthenticated = session.error instanceof ApiError && session.error.status === 401

  async function logout() {
    setLoggingOut(true)
    setLogoutError(undefined)
    try {
      await write<void>('/api/auth/logout')
      window.location.assign('/')
    } catch (error) {
      setLogoutError(error)
      setLoggingOut(false)
    }
  }

  if (!session.data && unauthenticated) {
    return <Login signedIn={session.reload} config={settings.data} />
  }
  if (!session.data) {
    return <main className="initial" id="main" tabIndex={-1}>
      {session.error ? <Feedback error={session.error} retry={session.reload} /> : <Loading />}
    </main>
  }
  return <div className="app-shell">
    <aside className="sidebar">
      <Brand />
      <nav aria-label="Navegación del comercio">
        <NavLink to="/" end><LayoutDashboard size={18} aria-hidden="true" /> Panel</NavLink>
        <NavLink to="/historial"><History size={18} aria-hidden="true" /> Historial</NavLink>
        <NavLink to="/nuevo"><Plus size={18} aria-hidden="true" /> Nuevo pedido</NavLink>
      </nav>
      <div className="sidebar-footer"><ShieldCheck size={17} aria-hidden="true" /> Gestión de anticipos</div>
    </aside>
    <div className="work-area">
      <header className="top-bar">
        <span className="breadcrumb">Comercio <ChevronRight size={14} aria-hidden="true" />{' '}
          {location.pathname === '/historial' ? 'Historial' : location.pathname === '/nuevo' ? 'Nuevo pedido'
            : location.pathname.startsWith('/pedidos/') ? 'Detalle' : 'Panel'}</span>
        <div className="account"><span className="avatar" aria-hidden="true">{session.data.name.slice(0, 1)}</span>
          <span>{session.data.name}</span>
          {session.data.registered && <Link className="icon-button" to="/cuenta" aria-label="Mi cuenta" title="Mi cuenta">
            <ShieldCheck size={18} aria-hidden="true" /></Link>}
          <button aria-label="Cerrar sesión" title="Cerrar sesión" className="icon-button" onClick={logout} disabled={loggingOut}>
            <LogOut size={18} aria-hidden="true" />
          </button></div>
      </header>
      <main className="content" id="main" tabIndex={-1}>
        {settings.data?.mode === 'local' && <ModeNotice />}
        {session.data.registered && !session.data.canCharge && <p role="status" className="mode-notice">
          Puedes preparar pedidos. Para generar cobros, vincula un receptor vigente. <Link to="/cuenta">Mi cuenta</Link>
        </p>}
        {logoutError != null && <Feedback error={logoutError} />}
        <Routes>
          <Route index element={<Overview />} />
          <Route path="/historial" element={<OrdersHistory />} />
          <Route path="/nuevo" element={<NewOrder />} />
          <Route path="/pedidos/:id" element={<OrderDetail mode={settings.data?.mode} />} />
          <Route path="*" element={<><Heading title="Página no disponible" /><Link to="/" className="button outline">Volver al panel</Link></>} />
        </Routes>
      </main>
    </div>
  </div>
}

function Login({ signedIn, config }: { signedIn: () => void; config?: Config }) {
  const [error, setError] = useState<unknown>()
  const [busy, setBusy] = useState(false)
  const [passwordVisible, setPasswordVisible] = useState(false)
  const [needsMfa, setNeedsMfa] = useState(false)
  const [startOnTrustedOrigin, setStartOnTrustedOrigin] = useState(false)
  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    const form = new FormData(event.currentTarget)
    setBusy(true)
    setError(undefined)
    try {
      const result = await loginPassword(String(form.get('username')), String(form.get('password')))
      if (result?.mfa) {
        setStartOnTrustedOrigin(Boolean(config?.accountOrigin && config.accountOrigin !== window.location.origin))
        setNeedsMfa(true)
        return
      }
      await read<Session>('/api/session')
      signedIn()
    } catch (failure) {
      setError(failure)
    } finally {
      setBusy(false)
    }
  }
  return <div className="login-layout">
    <main className="login-main" id="main" tabIndex={-1}>
      <Brand />
      <div className="login-form-area">
        <img className="login-logo" src="/marca.jpg" alt="APARTA" width="98" height="78" />
        <Heading title="Acceso a comercios" detail="Inicia sesión para gestionar tus pedidos y anticipos." />
        {config?.mode === 'local' && <ModeNotice />}
        {error != null && <Feedback error={error} />}
        {needsMfa ? <section className="account-card">
          <StepTitle>Verifica con tu dispositivo</StepTitle>
          {startOnTrustedOrigin ? <a className="button primary" href={config?.accountOrigin + '/acceso-seguro'}>Continuar en localhost</a> :
            <button className="button primary" disabled={busy} onClick={async () => {
              setBusy(true)
              setError(undefined)
              try {
                await passkey('LOGIN')
                try {
                  await read<Session>('/api/session')
                  signedIn()
                } catch (failure) {
                  if (failure instanceof ApiError && failure.status === 403) window.location.assign('/cuenta')
                  else throw failure
                }
              } catch (failure) {
                setError(failure)
              } finally {
                setBusy(false)
              }
            }}>Usar passkey</button>}
          <button className="button outline" disabled={busy} onClick={() => setNeedsMfa(false)}>Volver a ingresar contraseña</button>
        </section> : <form className="form" onSubmit={submit}>
          <label htmlFor="username">Usuario</label>
          <input id="username" name="username" autoComplete="username" maxLength={120} required />
          <label htmlFor="password">Contraseña</label>
          <div className="password-control">
            <input id="password" name="password" type={passwordVisible ? 'text' : 'password'} autoComplete="current-password"
              maxLength={config?.secureAccounts ? 256 : 72} required />
            <button type="button" className="icon-button" aria-label={passwordVisible ? 'Ocultar contraseña' : 'Mostrar contraseña'}
              onClick={() => setPasswordVisible(value => !value)}>{passwordVisible ? <EyeOff size={19} /> : <Eye size={19} />}</button>
          </div>
          <button type="submit" className="button primary login-submit" disabled={busy}>
            {busy ? 'Iniciando sesión…' : 'Iniciar sesión'}<ArrowRight size={18} aria-hidden="true" />
          </button>
        </form>}
        {(config?.registration || config?.secureAccounts) && <div className="account-login-links">
          {config.registration && <a className="button outline" href={config.accountOrigin ? config.accountOrigin + '/registro' : '/registro'}>
            <UserPlus size={18} aria-hidden="true" />Crear cuenta
          </a>}
          {config.secureAccounts && <Link to="/recuperar">Recuperar acceso</Link>}
        </div>}
      </div>
    </main>
    <div className="login-feature">
      <div className="login-feature-body">
        <span className="feature-icon"><ClipboardList size={26} aria-hidden="true" /></span>
        <h2>Gestiona tus anticipos y el saldo de cada pedido</h2>
        <p>Comparte el cobro con tu cliente y consulta su confirmación en el historial.</p>
        <div className="feature-sample">
          <div className="sample-heading"><span><Banknote size={17} aria-hidden="true" /> Ejemplo de pedido</span><small>MXN</small></div>
          <strong>{money(120000)}</strong>
          <progress aria-label="Ejemplo de avance de pago" value={50} max={100} />
          <div className="sample-balance"><span>{money(60000)} confirmado</span><span>50 %</span></div>
        </div>
      </div>
    </div>
  </div>
}

function Overview() {
  const { data, error, reload } = useResource<Dashboard>('/api/dashboard')
  return <>
    <Heading title="Panel de pedidos" detail="Consulta tus anticipos confirmados y los pedidos por liquidar."
      action={<Link className="button primary" to="/nuevo"><Plus size={18} aria-hidden="true" /> Nuevo pedido</Link>} />
    {error != null && <Feedback error={error} retry={reload} />}
    {!data && error == null && <Loading />}
    {data && <>
      <SummaryCards income={data.incomeCents} pending={data.pendingCount} settled={data.settledCount} />
      <section className="card list-card">
        <div className="section-heading"><div><h2>Pedidos recientes</h2><p>{data.orderCount} {data.orderCount === 1 ? 'pedido registrado' : 'pedidos registrados'}</p></div>
          <Link className="button outline small" to="/historial">Ver historial <ArrowUpRight size={16} aria-hidden="true" /></Link>
        </div>
        <OrderTable orders={data.orders.slice(0, 6)} empty={<>
          <h3>Aún no hay pedidos</h3><p>Registra un pedido para solicitar su primer anticipo.</p>
          <Link to="/nuevo" className="button outline small">Crear pedido <ArrowRight size={16} aria-hidden="true" /></Link>
        </>} />
      </section>
    </>}
  </>
}

function OrdersHistory() {
  const [criteria, setCriteria] = useState({ from: '', to: '', status: '' })
  const [page, setPage] = useState(0)
  const params = new URLSearchParams({ page: String(page) })
  for (const [key, value] of Object.entries(criteria)) {
    if (value) params.set(key, value)
  }
  const { data, error, reload } = useResource<Dashboard>('/api/dashboard?' + params)
  function filter(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    const values = new FormData(event.currentTarget)
    setPage(0)
    setCriteria({ from: String(values.get('from')), to: String(values.get('to')), status: String(values.get('status')) })
  }
  return <>
    <Heading title="Historial" detail="Filtra tus pedidos y consulta los ingresos confirmados." />
    <form className="card filters" onSubmit={filter}>
      <div><label htmlFor="from">Desde</label><input type="date" id="from" name="from" /></div>
      <div><label htmlFor="to">Hasta</label><input type="date" id="to" name="to" /></div>
      <div><label htmlFor="status">Estado</label><select id="status" name="status">
        <option value="">Todos los estados</option>
        {(Object.keys(orderLabels) as OrderStatus[]).map(status =>
          <option key={status} value={status}>{orderLabels[status]}</option>)}
      </select></div>
      <button className="button primary" type="submit">Aplicar filtros</button>
    </form>
    {error != null && <Feedback error={error} retry={reload} />}
    {!data && error == null && <Loading />}
    {data && <section className="card list-card">
      <div className="section-heading"><div><h2>Resultados</h2><p>{data.orderCount} {data.orderCount === 1 ? 'pedido' : 'pedidos'}</p></div>
        <span className="history-income"><Activity size={17} aria-hidden="true" /> Confirmado <strong>{money(data.incomeCents)} MXN</strong></span></div>
      <OrderTable orders={data.orders} empty={<><h3>Sin pedidos para estos filtros</h3><p>Selecciona otro periodo o estado.</p></>} />
      {(page > 0 || data.orderCount > data.pageSize) && <div className="pagination">
        <button className="button outline small" disabled={page === 0} onClick={() => setPage(value => value - 1)}>
          <ArrowLeft size={16} aria-hidden="true" /> Anterior</button>
        <span>Página {page + 1}</span>
        <button className="button outline small" disabled={(page + 1) * data.pageSize >= data.orderCount}
          onClick={() => setPage(value => value + 1)}>Siguiente <ArrowRight size={16} aria-hidden="true" /></button>
      </div>}
    </section>}
  </>
}
