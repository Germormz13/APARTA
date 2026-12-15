import { expect, test, type Browser, type Page } from '@playwright/test'
import { execFileSync, spawn, type ChildProcess } from 'node:child_process'
import { createHash, createHmac, randomBytes, randomUUID, X509Certificate } from 'node:crypto'
import { once } from 'node:events'
import { mkdirSync, readFileSync } from 'node:fs'
import { createServer, request, type Server } from 'node:http'
import { createServer as createTlsServer } from 'node:https'
import { delimiter, join, resolve } from 'node:path'
import { exerciseRedeliveries } from './pilot-load'

const runLoad = process.env.APARTA_E2E_LINK_LOAD === 'true'
const host = 'aparta-cloud.test'
const notice = 'aparta-cloud-qa'
const db = process.env.APARTA_CLOUD_E2E_DB
const enabled = process.env.APARTA_CLOUD_E2E === 'true'
const linkId = '00000000000000000000000003'
const transactionId = '00000000000000000000000004'
const webhookKey = randomBytes(32)
const configPassword = randomUUID()
const sessionKey = randomBytes(32).toString('base64')
const accountKey = randomBytes(32).toString('base64')

test.skip(!enabled, 'Requiere el laboratorio HTTPS local y la base aparta_cloud_e2e.')
test.use({ screenshot: 'off', trace: 'off', video: 'off' })

type Mail = { to: string[]; text: string; subject: string }

async function listen(server: Server) {
  server.listen(0, '127.0.0.1')
  await once(server, 'listening')
  const address = server.address()
  if (!address || typeof address === 'string') throw new Error('No se pudo abrir un puerto de prueba.')
  return address.port
}

function startApp(origin: string, mailPort: number, peyPort: number, registration: boolean, database = db) {
  const backend = resolve('../backend')
  const deps = readFileSync(join(backend, 'target', 'cloud-e2e-classpath.txt'), 'utf8').trim()
  const classpath = [join(backend, 'target', 'classes'), join(backend, 'target', 'test-classes'), deps].join(delimiter)
  const java = process.env.JAVA_HOME ? join(process.env.JAVA_HOME, 'bin', 'java') : 'java'
  const child = spawn(java, ['-cp', classpath, 'mx.aparta.identity.CloudBrowserFixture'], {
    windowsHide: true,
    stdio: ['ignore', 'pipe', 'pipe'],
    env: { ...process.env, APARTA_MODE: 'pey', APARTA_PAYMENTS_ISSUANCE_ENABLED: String(registration),
      PEY_API_CREDENTIAL: randomUUID(), PEY_API_KEY_ID: '00000000000000000000000001',
      PEY_VERIFIED_RECEIVER_BINDING: '00000000000000000000000001/00000000000000000000000002',
      WEBHOOK_SECRET: 'whsec_' + webhookKey.toString('base64'), PEY_MIN_CENTS: '1', PEY_MAX_CENTS: '100000',
      DATABASE_URL: database, DATABASE_USER: 'aparta',
      DATABASE_PASSWORD: process.env.APARTA_CLOUD_E2E_DB_PASSWORD ?? '', APP_BIND_ADDRESS: '127.0.0.1', PORT: '0',
      APP_BASE_URL: origin, APARTA_ORIGIN: origin, APARTA_RP_ID: host, SESSION_COOKIE_SECURE: 'true',
      APARTA_TRUSTED_PROXY_CIDRS: '127.0.0.1', SESSION_SECRET: sessionKey, APARTA_ACCOUNT_SECRET: accountKey,
      APARTA_MAIL_MODE: 'resend', APARTA_MAIL_FROM: 'avisos@aparta.test', RESEND_API_KEY: 'synthetic-token',
      APARTA_ACCOUNT_NOTICE_VERSION: notice, APARTA_PRIVACY_URL: origin + '/privacidad',
      APARTA_TERMS_URL: origin + '/terminos', APARTA_REGISTRATION_ENABLED: String(registration),
      APARTA_BANK_ONBOARDING_ENABLED: 'false', APARTA_BANK_CHANGES_ENABLED: 'false',
      APARTA_CLOUD_E2E_MAIL_PORT: String(mailPort), APARTA_CLOUD_E2E_PEY_PORT: String(peyPort), APARTA_CLOUD_E2E_CONFIG_PASSWORD: configPassword },
  })
  const log = { text: '' }
  child.stderr.on('data', (chunk: Buffer) => { log.text += chunk.toString('utf8') })
  const ready = new Promise<number>((resolve, reject) => {
    const limit = setTimeout(() => {
      child.kill()
      reject(new Error('Se agotó la espera de la instancia HTTPS de prueba.'))
    }, 65_000)
    child.stdout.on('data', (chunk: Buffer) => {
      log.text += chunk.toString('utf8')
      const port = /APARTA_E2E_READY=(\d+)\r?\n/.exec(log.text)?.[1]
      if (port) {
        clearTimeout(limit)
        resolve(Number(port))
      }
    })
    child.once('error', error => { clearTimeout(limit); reject(error) })
    child.once('exit', code => {
      clearTimeout(limit)
      reject(new Error('La instancia HTTPS de prueba terminó con código ' + code + '.'))
    })
  })
  return { child, ready, log }
}

function restoredDatabase() {
  const container = process.env.APARTA_CLOUD_E2E_PG_CONTAINER
  if (!container) return db
  const name = 'aparta_cloud_e2e_restore_' + randomUUID().slice(0, 8)
  const dump = '/tmp/' + name + '.dump'
  const postgres = (...command: string[]) => execFileSync('docker', ['exec', container, ...command],
    { stdio: 'pipe', windowsHide: true, timeout: 30_000 })
  postgres('pg_dump', '--username=aparta', '--format=custom', '--file=' + dump, 'aparta_cloud_e2e')
  postgres('createdb', '--username=aparta', name)
  postgres('pg_restore', '--username=aparta', '--exit-on-error', '--dbname=' + name, dump)
  return db?.replace(/aparta_cloud_e2e$/, name)
}

async function stop(child: ChildProcess) {
  if (!child.pid || child.exitCode !== null || child.signalCode !== null) return
  const closed = once(child, 'exit')
  child.kill()
  await closed
}

async function authenticator(page: Page) {
  const cdp = await page.context().newCDPSession(page)
  await cdp.send('WebAuthn.enable')
  const { authenticatorId } = await cdp.send('WebAuthn.addVirtualAuthenticator', { options: {
    protocol: 'ctap2', ctap2Version: 'ctap2_1', transport: 'internal', hasResidentKey: true,
    hasUserVerification: true, isUserVerified: true, automaticPresenceSimulation: true,
  } })
  return { cdp, authenticatorId }
}

type Post = { data?: unknown; form?: Record<string, string>; key?: string; withoutCsrf?: boolean }

async function api<T = null>(page: Page, path: string, post?: Post) {
  return page.evaluate(async ({ path, post }) => {
    const headers = new Headers()
    if (post && !post.withoutCsrf) {
      const csrf = await (await fetch('/api/auth/csrf')).json() as { headerName: string; token: string }
      headers.set(csrf.headerName, csrf.token)
    }
    if (post?.key) headers.set('Idempotency-Key', post.key)
    let body: URLSearchParams | string | undefined
    if (post?.form) body = new URLSearchParams(post.form)
    if (post?.data !== undefined) {
      headers.set('Content-Type', 'application/json')
      body = JSON.stringify(post.data)
    }
    const response = await fetch(path, { method: post ? 'POST' : 'GET', headers, body, cache: 'no-store' })
    const result = await response.text()
    return { status: response.status, body: result ? JSON.parse(result) as T : null }
  }, { path, post })
}

async function login(page: Page, username: string, password: string) {
  await page.goto('/')
  await page.getByLabel('Usuario', { exact: true }).fill(username)
  await page.getByLabel('Contraseña', { exact: true }).fill(password)
  await page.getByRole('button', { name: 'Iniciar sesión' }).click()
  await page.getByRole('button', { name: 'Usar passkey' }).click()
  await expect(page.getByRole('button', { name: 'Cerrar sesión' })).toBeVisible()
}

test('CP01/03/07–09 · alta y reingreso HTTPS, aislamiento, reinicio y recuperación con registro pausado', async ({ playwright }, testInfo) => {
  test.setTimeout(runLoad ? 700_000 : 185_000)
  expect(db).toMatch(/^jdbc:postgresql:\/\/127\.0\.0\.1:\d+\/aparta_cloud_e2e$/)
  const tlsDir = testInfo.outputPath('tls')
  mkdirSync(tlsDir, { recursive: true })
  const keyPath = join(tlsDir, 'tls.key')
  const certPath = join(tlsDir, 'tls.pem')
  execFileSync(process.env.APARTA_OPENSSL || 'openssl', ['req', '-x509', '-newkey', 'rsa:2048', '-nodes', '-days', '1',
    '-subj', '/CN=' + host, '-addext', 'subjectAltName=DNS:' + host, '-keyout', keyPath, '-out', certPath],
  { stdio: 'pipe', windowsHide: true })
  const cert = readFileSync(certPath)
  const spki = new X509Certificate(cert).publicKey.export({ type: 'spki', format: 'der' })
  const pinnedCert = createHash('sha256').update(spki).digest('base64')

  const messages: Mail[] = []
  const mail = createServer(async (incoming, outgoing) => {
    if (incoming.url !== '/emails' || incoming.method !== 'POST') {
      outgoing.writeHead(404).end()
      return
    }
    const chunks: Buffer[] = []
    for await (const chunk of incoming) chunks.push(chunk as Buffer)
    messages.push(JSON.parse(Buffer.concat(chunks).toString('utf8')) as Mail)
    outgoing.writeHead(200, { 'Content-Type': 'application/json' }).end(JSON.stringify({ id: randomUUID() }))
  })
  async function codeFor(email: string, purpose: string) {
    const code = () => /Código ([0-9]{8})/.exec(messages.find(
      message => message.to.includes(email) && message.subject.endsWith(purpose))?.text ?? '')?.[1]
    await expect.poll(() => Boolean(code()), { timeout: 10_000 }).toBe(true)
    return code()!
  }

  let link: { amount: number; clientReferenceId: string; successUrl: string; backUrl: string } | undefined
  let posted = 0
  let paidAt = 0
  const pey = createServer(async (req, res) => {
    const bank = '00000000000000000000000002'
    const entry = { id: transactionId, transactionId, amount: 150, amountBreakdown: { base: 150 },
      datePaid: paidAt, status: 'PAID', paymentMethod: 'CODI', currency: 'MXN', payableType: 'PAYMENT_LINK', payableId: linkId }
    let result: unknown
    switch (req.url) {
      case '/bank-account/' + bank:
        result = { id: bank, name: 'Taller de prueba', codiStatus: 'ACTIVE' }
        break
      case '/payment-link/create': {
        const chunks: Buffer[] = []
        for await (const chunk of req) chunks.push(chunk as Buffer)
        link = JSON.parse(Buffer.concat(chunks).toString('utf8')) as typeof link
        posted++
        result = { id: linkId, url: 'https://app.pey.mx/payment-link/' + linkId }
        break
      }
      case '/payment-link/' + linkId:
        result = { ...link, id: linkId, paymentMethods: ['CODI'], status: paidAt ? 'PAID' : 'PENDING', remainingAmount: paidAt ? 0 : 150,
          transactionCount: paidAt ? 1 : 0, transactions: paidAt ? [entry] : [] }
        break
      case '/transaction/' + transactionId: result = entry; break
      case '/transaction/api-key': result = { items: [entry] }; break
      default: res.writeHead(404).end(); return
    }
    res.writeHead(200, { 'Content-Type': 'application/json' }).end(JSON.stringify(result))
  })

  let upstream = 0
  const proxy = createTlsServer({ key: readFileSync(keyPath), cert }, (incoming, outgoing) => {
    const forward = request({ hostname: '127.0.0.1', port: upstream, method: incoming.method, path: incoming.url,
      headers: { ...incoming.headers, 'cf-connecting-ip': '198.51.100.22' } }, response => {
      outgoing.writeHead(response.statusCode ?? 502, response.headers)
      response.pipe(outgoing)
    })
    forward.on('error', () => outgoing.writeHead(502).end())
    incoming.pipe(forward)
  })
  let browser: Browser | undefined
  const runs: ReturnType<typeof startApp>[] = []
  try {
    const origin = 'https://' + host + ':' + await listen(proxy)
    const mailPort = await listen(mail)
    const peyPort = await listen(pey)
    const open = startApp(origin, mailPort, peyPort, true)
    runs.push(open)
    upstream = await open.ready
    browser = await playwright.chromium.launch({ executablePath: process.env.APARTA_BROWSER_PATH, args: [
      '--no-proxy-server',
      '--host-resolver-rules=MAP ' + host + ' 127.0.0.1',
      '--ignore-certificate-errors-spki-list=' + pinnedCert,
    ] })
    const context = await browser.newContext({ baseURL: origin, viewport: { width: 360, height: 850 } })
    const page = await context.newPage()
    const factor = await authenticator(page)
    await page.goto('/')
    const health = await api(page, '/actuator/health')
    expect(health.status).toBe(200)
    expect(health.body).toMatchObject({ status: 'UP' })
    expect((await api(page, '/api/config')).body).toEqual({
      mode: 'pey', registration: true, secureAccounts: true, accountCapture: false,
      bankOnboarding: false, bankChanges: false, accountOrigin: origin, accountNotice: notice,
      privacyUrl: origin + '/privacidad', termsUrl: origin + '/terminos',
    })
    const draft = { username: 'pendiente-' + randomUUID().slice(0, 8), name: 'Alta pendiente', notice, consent: true }
    const pending = { ...draft, email: draft.username + '@aparta.test' }
    const key = randomUUID()
    expect((await api(page, '/api/registration', { key, data: pending, withoutCsrf: true })).status).toBe(403)
    const firstCsrf = await api(page, '/api/auth/csrf')
    expect(firstCsrf.status).toBe(200)
    const duplicate = await Promise.all([
      api<{ flow: string }>(page, '/api/registration', { key, data: pending }),
      api<{ flow: string }>(page, '/api/registration', { key, data: pending }),
    ])
    expect(duplicate.map(result => result.status)).toEqual([202, 202])
    expect(duplicate[1].body).toEqual(duplicate[0].body)
    expect((await api(page, '/api/registration', { key, data: { ...pending, name: 'Otro nombre' } })).status).toBe(409)
    await codeFor(pending.email, 'SIGNUP')
    expect(messages.filter(message => message.to.includes(pending.email))).toHaveLength(1)
    expect((await api(page, '/api/registration/cancel', {})).status).toBe(204)
    const before = (await context.cookies()).find(cookie => cookie.name === 'APARTA_SESSION')
    expect(before).toMatchObject({ secure: true, httpOnly: true, sameSite: 'Lax' })

    const signup = page.getByRole('link', { name: 'Crear cuenta' })
    await expect(signup).toHaveAttribute('href', '/registro')
    await signup.click()
    await expect(page).toHaveURL(origin + '/registro')
    await expect(page.getByText('Aviso de privacidad (' + notice + ')')).toBeVisible()
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true)
    const username = 'autocloud-' + randomUUID().slice(0, 8)
    const email = username + '@aparta.test'
    const password = 'Acceso de prueba ' + randomUUID()
    await page.getByLabel('Usuario').fill(username)
    await page.getByLabel('Nombre comercial').fill('Comercio HTTPS sintético')
    await page.getByLabel('Correo electrónico').fill(email)
    await page.getByRole('checkbox', { name: 'Acepto el aviso de privacidad.' }).check()
    await page.getByRole('button', { name: 'Continuar al correo' }).click()
    await expect(page.getByText(/buzón de pruebas|localhost/i)).toHaveCount(0)
    const signupCode = await codeFor(email, 'SIGNUP')
    await page.getByLabel('Código de correo').fill(signupCode)
    await page.getByRole('button', { name: 'Verificar código' }).click()
    await page.getByLabel('Nueva contraseña').fill(password)
    await page.getByRole('button', { name: 'Crear passkey' }).click()
    await expect(page.getByRole('heading', { name: 'Códigos de recuperación' })).toBeVisible()
    await expect(page.locator('.recovery-codes li')).toHaveCount(10)
    expect((await context.cookies()).find(cookie => cookie.name === 'APARTA_SESSION')?.value !== before?.value).toBe(true)
    await page.getByRole('link', { name: 'Ir al panel' }).click()
    await expect(page.getByRole('button', { name: 'Cerrar sesión' })).toBeVisible()
    await page.getByRole('button', { name: 'Cerrar sesión' }).click()
    await expect(page.getByRole('heading', { name: 'Acceso a comercios' })).toBeVisible()
    await login(page, username, password)
    const ownProfile = await api<{ id: string }>(page, '/api/account')
    expect(ownProfile.status).toBe(200)
    const order = await api<{ id: string }>(page, '/api/orders', { key: randomUUID(), data: {
      description: 'Pedido sintético HTTPS', totalCents: 101, advancePercent: 50,
    } })
    expect(order.status).toBe(201)
    expect(order.body).toMatchObject({ totalCents: 101, advanceCents: 51, confirmedCents: 0 })
    const orderPath = '/api/orders/' + order.body?.id
    expect((await api(page, orderPath + '/payments', { key: randomUUID(), data: { type: 'ANTICIPO' } })).status).toBe(403)

    const merchant = await browser.newPage({ baseURL: origin })
    await merchant.goto('/')
    expect((await api(merchant, '/api/auth/login', { form: { username: 'comercio-config', password: configPassword } })).status).toBe(204)
    const sale = await api<{ id: string }>(merchant, '/api/orders', { key: randomUUID(),
      data: { description: 'Pedido privado', totalCents: 50000, advanceCents: 15000 } })
    const paymentPath = '/api/orders/' + sale.body!.id + '/payments'
    const issue = { key: randomUUID(), data: { type: 'ANTICIPO' } }
    const charge = await api<{ id: string; shareUrl: string }>(merchant, paymentPath, issue)
    expect(charge.status).toBe(201)
    expect((await api(merchant, paymentPath, issue)).body).toEqual(charge.body)
    expect(posted).toBe(1)
    expect(link).toMatchObject({ clientReferenceId: charge.body!.id, amount: 150, hasTip: false, isMultiplePayments: false })
    const guest = await browser.newPage({ baseURL: origin })
    await guest.goto(charge.body!.shareUrl)
    await expect(guest.getByRole('link', { name: 'Abrir checkout' })).toHaveAttribute('href', 'https://app.pey.mx/payment-link/' + linkId)
    await expect(guest.getByText('Pedido privado')).toHaveCount(0)
    await guest.goto(charge.body!.shareUrl.replace('/p#', '/p?paid=true#'))
    await expect(guest.getByText('Pendiente', { exact: true })).toBeVisible()

    await stop(open.child)
    const restored = restoredDatabase()
    const paused = startApp(origin, mailPort, peyPort, false, restored)
    runs.push(paused)
    upstream = await paused.ready
    await page.goto('/')
    await expect(page.getByRole('button', { name: 'Iniciar sesión' })).toBeVisible()
    expect((await api(page, '/api/config')).body).toMatchObject({ registration: false, secureAccounts: true })
    await expect(page.getByRole('link', { name: 'Crear cuenta' })).toHaveCount(0)
    await page.goto('/registro')
    await expect(page.getByText('El registro está pausado.')).toBeVisible()
    for (const [route, data] of [
      ['/api/registration', pending],
      ['/api/registration/verify', { flow: duplicate[0].body?.flow, code: '00000000' }],
      ['/api/account/email/challenges', { purpose: 'SIGNUP', target: duplicate[0].body?.flow }],
      ['/api/registration/finish', { flow: duplicate[0].body?.flow, password }],
      ['/api/mfa/options', { purpose: 'ENROLL', target: duplicate[0].body?.flow }],
    ] as const) {
      expect((await api(page, route, { data, key: randomUUID() })).status).toBe(404)
    }
    await login(page, username, password)
    expect((await api(page, '/api/account')).body).toMatchObject({ id: ownProfile.body?.id, bank: { active: null } })
    expect((await api(page, orderPath)).body).toMatchObject({ order: order.body, payments: [] })

    const legacy = await browser.newPage({ baseURL: origin })
    await legacy.goto('/')
    expect((await api(legacy, '/api/auth/login', { form: { username: 'comercio-config', password: configPassword } })).status).toBe(204)
    expect((await api(legacy, '/api/session')).body).toMatchObject({ registered: false, canCharge: false })
    expect((await api(legacy, orderPath)).status).toBe(404)
    expect((await api(legacy, paymentPath, issue)).body).toEqual(charge.body)
    paidAt = Math.floor(Date.now() / 1000)
    const event = JSON.stringify({ type: 'payment_link.status_updated', apiKeyId: '00000000000000000000000001',
      paymentLinkId: linkId, status: 'paid', clientReferenceId: charge.body!.id, transactions: [{ transactionId }] })
    const message = randomUUID()
    const signature = createHmac('sha256', webhookKey).update(message + '.' + paidAt + '.' + event).digest('base64')
    for (let delivery = 0; delivery < 2; delivery++) {
      const status = await page.evaluate(async ({ event, message, paidAt, signature }) => {
        const result = await fetch('/api/webhooks/pey', { method: 'POST', headers: { 'Content-Type': 'application/json',
          'webhook-id': message, 'webhook-timestamp': String(paidAt), 'webhook-signature': 'v1,' + signature }, body: event })
        return result.status
      }, { event, message, paidAt, signature })
      expect(status).toBe(204)
    }
    await expect.poll(async () => (await api<{ order: { balanceCents: number } }>(legacy,
      '/api/orders/' + sale.body!.id)).body?.order.balanceCents, { timeout: 20_000 }).toBe(35000)
    expect((await api(legacy, paymentPath, { key: randomUUID(), data: { type: 'SALDO' } })).status).toBe(503)
    expect(posted).toBe(1)
    if (runLoad) await exerciseRedeliveries(upstream, webhookKey, event, restored!)
    expect((await api(legacy, '/api/auth/logout', {})).status).toBe(204)

    const recovery = await browser.newPage({ baseURL: origin })
    const recoveryFactor = await authenticator(recovery)
    const { credentials } = await factor.cdp.send('WebAuthn.getCredentials', { authenticatorId: factor.authenticatorId })
    await recoveryFactor.cdp.send('WebAuthn.addCredential', { authenticatorId: recoveryFactor.authenticatorId, credential: credentials[0] })
    await recovery.goto('/recuperar')
    await recovery.getByLabel('Correo verificado').fill(email)
    const startedRecovery = recovery.waitForResponse(response => response.url().endsWith('/api/recovery/start') && response.status() === 202)
    await recovery.getByRole('button', { name: 'Solicitar recuperación' }).click()
    const { id } = await (await startedRecovery).json() as { id: string }
    expect((await api(legacy, '/api/recovery/finish', { data: { id, password } })).status).toBe(401)
    const recoveryCode = await codeFor(email, 'RECOVERY')
    await recovery.getByLabel('Código de correo').fill(recoveryCode)
    await recovery.getByRole('button', { name: 'Verificar código' }).click()
    await recovery.getByRole('button', { name: 'Verificar con passkey' }).click()
    const replacement = 'Contraseña del ensayo ' + randomUUID()
    await recovery.getByLabel('Nueva contraseña').fill(replacement)
    await recovery.getByRole('button', { name: 'Guardar nueva contraseña' }).click()
    await expect(recovery.getByRole('heading', { name: 'Acceso recuperado' })).toBeVisible()
    expect((await api(page, '/api/session')).status).toBe(401)
    await login(recovery, username, replacement)
    for (const { log } of runs) {
      expect([pending.email, email, signupCode, recoveryCode, accountKey, sessionKey].every(secret => !log.text.includes(secret))).toBe(true)
    }
  } finally {
    await browser?.close()
    await Promise.all(runs.map(run => stop(run.child)))
    proxy.close()
    mail.close()
    pey.close()
  }
})
