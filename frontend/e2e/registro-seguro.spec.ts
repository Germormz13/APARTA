import { expect, test, type APIRequestContext, type Browser, type BrowserContext, type CDPSession, type Page } from '@playwright/test'
import { randomUUID } from 'node:crypto'
import { execFileSync, spawn } from 'node:child_process'
import { once } from 'node:events'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'
import { setTimeout as delay } from 'node:timers/promises'

const base = process.env.APARTA_E2E_ORIGIN || 'http://localhost:8080'
const mailOrigin = process.env.APARTA_E2E_MAIL_ORIGIN || 'http://127.0.0.1:8025'
const mailPassword = process.env.APARTA_MAIL_OPERATOR_PASSWORD
const database = process.env.APARTA_E2E_DB
const psql = process.env.APARTA_PSQL || 'psql'
const enabled = Boolean(mailPassword && /^http:\/\/localhost:\d+$/.test(base)
  && /^http:\/\/127\.0\.0\.1:\d+$/.test(mailOrigin)
  && /^postgresql:\/\/aparta@127\.0\.0\.1:\d+\/aparta_(?:ci|registro_rc2(?:_migracion|_e2e_[a-f0-9]{8})?)$/.test(database ?? ''))
const notice = 'aparta-rc2-local'
const password = 'Contraseña sintética ñ ' + randomUUID()
const account = '/api/account'
const registration = '/api/registration'
const bankRequests = account + '/bank-requests'

type Client = { context: BrowserContext; page: Page; api: APIRequestContext; cdp: CDPSession; authenticatorId: string }
type Contact = { username: string; email: string; name: string }
type Member = Client & Contact & { id: string; codes: string[] }
type Registration = { flow: string }
type Created = { recoveryCodes: string[] }
type Bank = { id: string; version: number; state: string; lastFour: string; providerActive: boolean; eligibleAt?: string }
type Proposal = { bankCode: string; alias: string; holder: string; entity: string; clabe: string; notice: string; consent: boolean }
type Pay = { id: string; shareUrl: string }
type Change = { id: string; version: number }
type Profile = { id: string; version: number; email: string; bank: { active: Bank | null; candidate: Bank | null; replacing: boolean }; bankBlockedUntil: string; factors: unknown[] }
type Mail = { ID: string; Subject: string; To: { Address: string }[] }

test.skip(!enabled, 'Requiere localhost, Mailpit autenticado y una base desechable de APARTA.')
test.use({ screenshot: 'off', trace: 'off', video: 'off' })

function contact(label: string): Contact {
  const username = label + '-' + randomUUID().slice(0, 8)
  return { username, email: username + '@aparta.test', name: 'Comercio sintético' }
}

function sql(statement: string) {
  if (!enabled) throw new Error('La conexión de pruebas no apunta a la base desechable.')
  return execFileSync(psql, [database!, '-XAtq', '-v', 'ON_ERROR_STOP=1', '-c', statement],
    { encoding: 'utf8', windowsHide: true }).trim()
}

function id(value: string) {
  expect(value).toMatch(/^[a-f0-9-]{36}$/)
  return value
}

async function createClient(browser: Browser, width = 1366): Promise<Client> {
  const context = await browser.newContext({ baseURL: base, viewport: { width, height: 900 } })
  const page = await context.newPage()
  const cdp = await context.newCDPSession(page)
  await cdp.send('WebAuthn.enable')
  const { authenticatorId } = await cdp.send('WebAuthn.addVirtualAuthenticator', { options: {
    protocol: 'ctap2', ctap2Version: 'ctap2_1', transport: 'internal', hasResidentKey: true, hasUserVerification: true,
    isUserVerified: true, automaticPresenceSimulation: true,
  } })
  await page.goto(base + '/registro')
  return { context, page, api: context.request, cdp, authenticatorId }
}

async function csrf(api: APIRequestContext) {
  const { headerName, token } = await (await api.get('/api/auth/csrf')).json() as { headerName: string; token: string }
  return { [headerName]: token }
}

async function post(api: APIRequestContext, path: string, data?: unknown, additional: Record<string, string> = {}) {
  return api.post(path, { headers: { ...await csrf(api), ...additional }, data })
}

async function checked<T = void>(api: APIRequestContext, path: string, data?: unknown, status = 200,
                                 additional: Record<string, string> = {}): Promise<T> {
  const send = () => post(api, path, data, additional)
  let response = await send()
  if (status !== 429 && response.status() === 429 && path.startsWith('/api/mfa/')) {
    // Browser scenarios share one address. Let the server's one-minute MFA quota reset.
    await response.dispose()
    await delay(60_250)
    response = await send()
  }
  const body = await response.text()
  const title = response.status() >= 400 && response.status() !== status
    ? (JSON.parse(body || '{}') as { message?: string }).message : undefined
  expect(response.status(), title ? path + ' · ' + title : path).toBe(status)
  return body && status < 400 ? JSON.parse(body) as T : undefined as T
}

const requestKey = (key = randomUUID()) => ({ 'Idempotency-Key': key })

async function profile(api: APIRequestContext): Promise<Profile> {
  const response = await api.get(account)
  expect(response.status()).toBe(200)
  expect(response.headers()['cache-control']).toContain('no-store')
  return response.json()
}

async function mail(api: APIRequestContext, email: string, purpose: string, excluded: string[] = []) {
  const headers = { Authorization: 'Basic ' + Buffer.from('operador:' + mailPassword).toString('base64') }
  let match: Mail | undefined
  await expect.poll(async () => {
    const response = await api.get(mailOrigin + '/api/v1/messages', { headers })
    if (response.status() !== 200) return false
    const { messages } = await response.json() as { messages: Mail[] | null }
    match = messages?.find(filter => filter.Subject === 'APARTA | ' + purpose
      && !excluded.includes(filter.ID) && filter.To.some(recipient => recipient.Address === email))
    return Boolean(match)
  }, { message: 'Entrega sintética al buzón restringido', timeout: 12_000 }).toBe(true)
  const response = await api.get(mailOrigin + '/api/v1/message/' + match!.ID, { headers })
  expect(response.status()).toBe(200)
  const { Text } = await response.json() as { Text: string }
  return { id: match!.ID, text: Text, code: Text.match(/Código\s+(\d{8})/)?.[1] ?? '' }
}

async function credential(client: Client, purpose: string, input: Record<string, unknown> = {}, wrongOrigin = false) {
  const { publicKey } = await checked<{ publicKey: Record<string, unknown> }>(
    client.api, '/api/mfa/options', { purpose, ...input })
  const enroll = ['ENROLL', 'ADD_FACTOR', 'RECOVER_FACTOR'].includes(purpose)
  const original = client.page.url()
  if (wrongOrigin) {
    const other = new URL('/origen-de-prueba', base)
    other.port = other.port === '8999' ? '8998' : '8999'
    await client.page.route(other.href, route => route.fulfill({
      contentType: 'text/html', body: '<!doctype html><title>Origen local de prueba</title>',
    }), { times: 1 })
    await client.page.goto(other.href)
  }
  try {
    return await client.page.evaluate(async ({ publicKey, enroll }) => {
      type Json = PublicKeyCredentialCreationOptionsJSON & PublicKeyCredentialRequestOptionsJSON
      const key = await (enroll
        ? navigator.credentials.create({ publicKey: PublicKeyCredential.parseCreationOptionsFromJSON(publicKey as unknown as Json) })
        : navigator.credentials.get({ publicKey: PublicKeyCredential.parseRequestOptionsFromJSON(publicKey as unknown as Json) }))
      if (!(key instanceof PublicKeyCredential)) throw new Error('Faltó la passkey virtual.')
      const { id, rawId, type, response } = key.toJSON() as RegistrationResponseJSON | AuthenticationResponseJSON
      return {
        id, rawId, type, response: {
          clientDataJSON: response.clientDataJSON,
          ...('attestationObject' in response ? { attestationObject: response.attestationObject } : {
            authenticatorData: response.authenticatorData, signature: response.signature, userHandle: response.userHandle,
          }),
        },
      }
    }, { publicKey, enroll })
  } finally {
    if (wrongOrigin) await client.page.goto(original)
  }
}

async function prove(client: Client, purpose: string, input: Record<string, unknown> = {}, status = 204) {
  return checked<Created>(client.api, '/api/mfa/verify', await credential(client, purpose, input), status)
}

async function signup(browser: Browser, label: string): Promise<Member> {
  const client = await createClient(browser)
  try {
    const identity = contact(label)
    const { flow } = await checked<Registration>(client.api, registration,
      { ...identity, notice, consent: true }, 202, requestKey())
    const { code } = await mail(client.api, identity.email, 'SIGNUP')
    await checked(client.api, registration + '/verify', { flow, code }, 204)
    const { recoveryCodes } = await checked<Created>(client.api, registration + '/finish',
      { flow, password, credential: await credential(client, 'ENROLL') }, 201)
    expect(recoveryCodes).toHaveLength(10)
    return { ...client, ...identity, id: id((await profile(client.api)).id), codes: recoveryCodes }
  } catch (failure) {
    await client.context.close()
    throw failure
  }
}

async function passwordStep(api: APIRequestContext, username: string, passwordValue: string, expected = 202) {
  const headers = await csrf(api)
  const send = () => api.post('/api/auth/login', { headers, form: { username, password: passwordValue } })
  let response = await send()
  const seconds = Number(response.headers()['retry-after'])
  if (response.status() === 429 && seconds >= 1 && seconds <= 60) {
    await response.dispose()
    await delay(seconds * 1000 + 150)
    response = await send()
  }
  expect(response.status(), 'Acceso por contraseña').toBe(expected)
}

async function login(client: Client, username: string, passwordValue = password) {
  await passwordStep(client.api, username, passwordValue)
  await prove(client, 'LOGIN')
}

const session = async (api: APIRequestContext) =>
  (await api.storageState()).cookies.find(cookie => cookie.name === 'APARTA_SESSION')?.value

function bankProposal(prefix = '0001'): Proposal {
  const digits = randomUUID().replace(/\D/g, '').padEnd(13, '0').slice(0, 13)
  const data = prefix + digits
  const total = [...data].reduce((sum, digit, i) => sum + (Number(digit) * [3, 7, 1][i % 3]) % 10, 0)
  return { bankCode: prefix.slice(0, 3), alias: 'Cuenta de ensayos', holder: 'Titular ficticio ' + randomUUID().slice(0, 8),
    entity: 'PERSON', clabe: data + ((10 - total % 10) % 10), notice, consent: true }
}

async function submit(owner: Member, proposal: Proposal) {
  const key = requestKey()
  const candidate = await checked<Bank>(owner.api, bankRequests, proposal, 202, key)
  expect((await checked<Bank>(owner.api, bankRequests, proposal, 202, key)).id).toBe(candidate.id)
  await prove(owner, 'BANK', { target: candidate.id, password })
  const path = bankRequests + '/' + candidate.id + '/submit'
  const sendKey = requestKey()
  await checked(owner.api, path, { version: candidate.version, proposal: { ...proposal, holder: 'Titular alterado' } }, 409, sendKey)
  const submitted = await checked<Bank>(owner.api, path, { version: candidate.version, proposal }, 202, sendKey)
  expect((await checked<Bank>(owner.api, path, { version: candidate.version, proposal }, 202, sendKey)).id).toBe(candidate.id)
  return submitted
}

function evidence(bank: Bank) {
  return id(sql("INSERT INTO bank_ownership_fixtures(id,receiver_id,reference) SELECT gen_random_uuid(),id,reference "
    + "FROM bank_receivers WHERE id='" + id(bank.id) + "' RETURNING id"))
}

function reference(bank: Bank) {
  return sql("SELECT reference FROM bank_receivers WHERE id='" + id(bank.id) + "'")
}

async function decision(actor: Member, bank: Bank, action: string, evidenceId?: string, status = 204) {
  const body = { version: bank.version, action, evidenceId }
  await prove(actor, 'REVIEW', { target: bank.id, password, decision: body })
  await checked(actor.api, '/api/reviews/' + bank.id + '/decision', body, status)
}

async function order(api: APIRequestContext) {
  return id((await checked<{ id: string }>(api, '/api/orders',
    { description: 'Pedido sintético de registro', totalCents: 92500, advanceCents: 32000 }, 201, requestKey())).id)
}

const paymentPath = (orderId: string) => '/api/orders/' + orderId + '/payments'
const issue = (api: APIRequestContext, orderId: string, type = 'ANTICIPO') =>
  checked<Pay>(api, paymentPath(orderId), { type }, 201, requestKey())
const simulate = (api: APIRequestContext, payment: Pay) =>
  checked(api, '/api/public/' + payment.shareUrl.split('#')[1] + '/simular', undefined, 204)

async function reserveDuringPromotion(owner: Member, orderId: string, receiver: Bank) {
  const name = 'aparta-carrera-' + randomUUID().slice(0, 8)
  const lock = spawn(psql, [database!, '-XAtq', '-v', 'ON_ERROR_STOP=1'],
    { windowsHide: true, env: { ...process.env, PGAPPNAME: name }, stdio: ['pipe', 'ignore', 'inherit'] })
  const closed = once(lock, 'close')
  let reservation: Promise<Pay> | undefined
  try {
    lock.stdin.write("BEGIN;\nSELECT id FROM merchants WHERE id='" + owner.id + "' FOR NO KEY UPDATE;\n")
    await expect.poll(() => sql("SELECT state FROM pg_stat_activity WHERE application_name='" + name + "'"))
      .toBe('idle in transaction')
    sql("UPDATE bank_receivers SET eligible_at=clock_timestamp()-interval '1 second' WHERE id='" + id(receiver.id) + "'")
    reservation = issue(owner.api, orderId)
    await expect.poll(() => Number(sql("SELECT count(*) FROM pg_stat_activity WHERE datname=current_database() "
      + "AND wait_event_type='Lock' AND query LIKE '%FOR NO KEY UPDATE%'")), { timeout: 35_000 }).toBeGreaterThanOrEqual(2)
  } finally {
    lock.stdin.end('COMMIT;\n')
    const [status] = await closed
    expect(status).toBe(0)
  }
  return reservation!
}

test('CP01 / CP02 · reserva concurrente, reenvío, caducidad, intentos y consumo', async ({ browser }) => {
  test.setTimeout(75_000)
  const first = await createClient(browser)
  const second = await createClient(browser)
  try {
    const identity = contact('reserva')
    const starts = await Promise.all([first, second].map(client =>
      checked<Registration>(client.api, registration, { ...identity, notice, consent: true }, 202, requestKey())))
    expect(sql("SELECT count(*) FROM account_signups WHERE login='" + identity.username + "'")).toBe('1')
    const initial = await mail(first.api, identity.email, 'SIGNUP')
    const flow = id(initial.text.match(/Trámite ([a-f0-9-]{36})/)?.[1] ?? '')
    const winner = starts[0].flow === flow ? first : second
    const duplicate = winner === first ? second : first
    const otherFlow = starts[winner === first ? 1 : 0].flow
    await checked(duplicate.api, registration + '/verify', { flow: otherFlow, code: initial.code }, 400)
    await checked(winner.api, account + '/email/challenges', { purpose: 'SIGNUP', target: flow }, 202)
    await checked(duplicate.api, account + '/email/challenges', { purpose: 'SIGNUP', target: otherFlow }, 202)
    expect(sql("SELECT sends FROM account_email_proofs WHERE flow_id='" + flow + "'")).toBe('1')
    sql("UPDATE account_email_proofs SET sent_at=clock_timestamp()-interval '2 minutes', expires_at=clock_timestamp()-interval '1 second' WHERE flow_id='" + flow + "'")
    await checked(winner.api, registration + '/verify', { flow, code: initial.code }, 400)
    await checked(winner.api, account + '/email/challenges', { purpose: 'SIGNUP', target: flow }, 202)
    const retry = await mail(winner.api, identity.email, 'SIGNUP', [initial.id])
    await checked(winner.api, registration + '/verify', { flow, code: initial.code }, 400)
    sql("UPDATE account_email_proofs SET sent_at=clock_timestamp()-interval '2 minutes' WHERE flow_id='" + flow + "'")
    await checked(winner.api, account + '/email/challenges', { purpose: 'SIGNUP', target: flow }, 202)
    const last = await mail(winner.api, identity.email, 'SIGNUP', [initial.id, retry.id])
    sql("UPDATE account_email_proofs SET sent_at=clock_timestamp()-interval '2 minutes' WHERE flow_id='" + flow + "'")
    await checked(winner.api, account + '/email/challenges', { purpose: 'SIGNUP', target: flow }, 202)
    expect(sql("SELECT sends FROM account_email_proofs WHERE flow_id='" + flow + "'")).toBe('3')
    const results = await Promise.all([0, 1].map(() => post(winner.api, registration + '/verify', { flow, code: last.code })))
    expect(results.map(result => result.status()).sort()).toEqual([204, 400])
    await checked(winner.api, registration + '/cancel', undefined, 204)
    expect(sql("SELECT count(*) FROM account_signups WHERE login='" + identity.username + "'")).toBe('0')
    const locked = contact('intentos')
    const { flow: lockedFlow } = await checked<Registration>(winner.api, registration,
      { ...locked, notice, consent: true }, 202, requestKey())
    const { code } = await mail(winner.api, locked.email, 'SIGNUP')
    const wrong = code === '00000000' ? '00000001' : '00000000'
    for (let attempt = 0; attempt < 5; attempt++) {
      await checked(winner.api, registration + '/verify', { flow: lockedFlow, code: wrong }, 400)
    }
    await checked(winner.api, registration + '/verify', { flow: lockedFlow, code }, 400)
    expect(sql("SELECT attempts FROM account_email_proofs WHERE flow_id='" + id(lockedFlow) + "'")).toBe('5')
  } finally {
    await first.context.close()
    await second.context.close()
  }
})

test('CP03 / CP11 · registro desde la portada, teclado, accesibilidad y origen de la passkey', async ({ browser }) => {
  test.setTimeout(100_000)
  const client = await createClient(browser, 320)
  const other = await createClient(browser)
  const { page, api } = client
  const identity = contact('movil')
  const enter = (button: string) => page.getByRole('button', { name: button }).press('Enter')
  try {
    const oldOrigin = base.replace('localhost', '127.0.0.1')
    await page.goto(oldOrigin + '/')
    await expect(page.getByRole('button', { name: 'Iniciar sesión' })).toBeVisible()
    const createAccount = page.getByRole('link', { name: 'Crear cuenta', exact: true })
    await expect(createAccount).toBeVisible()
    await expect(createAccount).toHaveAttribute('href', base + '/registro')
    await createAccount.press('Enter')
    await expect(page).toHaveURL(base + '/registro')
    await other.page.goto(oldOrigin + '/registro')
    await expect(other.page.getByRole('link', { name: 'Continuar en localhost' })).toHaveAttribute('href', base + '/registro')
    await expect(page.getByRole('heading', { name: 'Crear cuenta', exact: true })).toBeVisible()
    const evidenceDir = process.env.APARTA_E2E_EVIDENCE_DIR
    if (evidenceDir) {
      await page.screenshot({ path: join(evidenceDir, 'CP11-registro-320.png'), animations: 'disabled' })
      await other.page.goto(base + '/registro')
      await expect(other.page.getByRole('heading', { name: 'Crear cuenta', exact: true })).toBeVisible()
      await other.page.screenshot({ path: join(evidenceDir, 'CP11-registro-escritorio.png'), animations: 'disabled' })
    }
    await page.getByRole('link', { name: 'Ir al contenido' }).press('Enter')
    await expect(page.locator('#main')).toBeFocused()
    await page.getByLabel('Usuario').fill(identity.username.toUpperCase())
    await page.getByLabel('Nombre comercial').fill(identity.name)
    await page.getByLabel('Correo electrónico').fill(identity.email)
    await page.getByRole('checkbox').press('Space')
    await enter('Continuar al correo')
    await expect(page.getByRole('heading', { name: /Verifica tu correo/i })).toBeFocused()
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true)
    const contrast = await page.getByRole('button', { name: 'Verificar código' }).evaluate(button => {
      const css = getComputedStyle(button)
      const luminance = (color: string) => {
        const rgb = (color.match(/\d+/g) ?? []).slice(0, 3).map(Number).map(value => value / 255)
          .map(value => value <= 0.04045 ? value / 12.92 : ((value + 0.055) / 1.055) ** 2.4)
        return rgb[0] * 0.2126 + rgb[1] * 0.7152 + rgb[2] * 0.0722
      }
      const colors = [luminance(css.color), luminance(css.backgroundColor)].sort((a, b) => b - a)
      return (colors[0] + 0.05) / (colors[1] + 0.05)
    })
    expect(contrast).toBeGreaterThanOrEqual(4.5)
    const { code } = await mail(api, identity.email, 'SIGNUP')
    await page.getByLabel('Código de correo').fill(code === '11111111' ? '22222222' : '11111111')
    await enter('Verificar código')
    await expect(page.getByRole('alert')).toContainText('El código no coincide')
    await expect(page.getByLabel('Código de correo')).toBeFocused()
    await page.getByLabel('Código de correo').fill(code)
    await enter('Verificar código')
    await page.getByLabel('Nueva contraseña').fill(password)
    expect((await api.get('/api/dashboard')).status()).toBe(401)
    const previous = await session(api)
    await enter('Crear passkey')
    await expect(page.getByRole('heading', { name: 'Códigos de recuperación' })).toBeVisible()
    await expect(page.locator('.recovery-codes li')).toHaveCount(10)
    expect(Boolean(previous && await session(api) !== previous)).toBe(true)
    expect((await other.api.get(account, { headers: { Cookie: 'APARTA_SESSION=' + previous } })).status()).toBe(401)
    const config = await (await api.get('/api/config')).json()
    await expect(page.getByRole('link', { name: 'Configurar cuenta receptora' })).toHaveCount(config.bankOnboarding ? 1 : 0)
    await page.getByRole('link', { name: 'Ir al panel' }).press('Enter')
    await expect(page.getByRole('heading', { name: 'Panel de pedidos' })).toBeVisible()
    await page.getByRole('banner').getByRole('link', { name: 'Mi cuenta', exact: true }).press('Enter')
    await expect(page.getByRole('heading', { name: 'Mi cuenta', exact: true })).toBeVisible()
    await client.cdp.send('Accessibility.enable')
    const { nodes } = await client.cdp.send('Accessibility.getFullAXTree')
    expect(nodes.some(node => node.role?.value === 'heading' && node.name?.value === 'Mi cuenta')).toBe(true)
    expect(nodes.some(node => node.role?.value === 'status')).toBe(true)
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true)
    await checked(api, '/api/auth/logout', undefined, 204)
    await passwordStep(api, identity.username, password)
    expect((await api.get(account)).status()).toBe(401)
    await checked(api, '/api/mfa/verify', await credential(client, 'LOGIN', {}, true), 401)
    await login(client, identity.username)
    const orderId = await order(api)
    await other.page.goto(base + '/')
    await passwordStep(other.api, 'alex', process.env.APARTA_TEST_PASSWORD_2!, 204)
    expect((await other.api.get('/api/orders/' + orderId)).status()).toBe(404)
  } finally {
    await client.context.close()
    await other.context.close()
  }
})

test('CP05 · cambio de correo exige códigos anterior y nuevo y verifica la propuesta', async ({ browser }) => {
  const owner = await signup(browser, 'contacto')
  try {
    const replacement = contact('nuevo').email
    const { version } = await profile(owner.api)
    const changed = await checked<Change>(owner.api, account + '/changes', { kind: 'EMAIL', value: replacement, version }, 202, requestKey())
    const name = await checked<Change>(owner.api, account + '/changes', { kind: 'NAME', value: 'Comercio distinto', version }, 202, requestKey())
    const confirmation = account + '/changes/' + changed.id + '/confirm'
    const mailTarget = (purpose: string) => ({ purpose, target: changed.id })
    await checked(owner.api, account + '/email/challenges', mailTarget('OLD_EMAIL'), 202)
    await checked(owner.api, account + '/email/challenges', mailTarget('NEW_EMAIL'), 202)
    const newMail = await mail(owner.api, replacement, 'NEW_EMAIL')
    await checked(owner.api, account + '/email/verifications', { ...mailTarget('NEW_EMAIL'), code: newMail.code }, 204)
    await prove(owner, 'CHANGE', { target: changed.id, password })
    await checked(owner.api, account + '/changes/' + name.id + '/confirm', { version: name.version }, 409)
    await prove(owner, 'CHANGE', { target: changed.id, password })
    await checked(owner.api, confirmation, { version: changed.version }, 409)
    expect((await profile(owner.api)).email.startsWith(owner.email[0])).toBe(true)
    const oldMail = await mail(owner.api, owner.email, 'OLD_EMAIL')
    await checked(owner.api, account + '/email/verifications', { ...mailTarget('OLD_EMAIL'), code: oldMail.code }, 204)
    await prove(owner, 'CHANGE', { target: changed.id, password })
    await checked(owner.api, confirmation, { version: changed.version }, 204)
    expect((await owner.api.get(account)).status()).toBe(401)
    await login(owner, owner.username)
    expect((await profile(owner.api)).email).toBe(replacement[0] + '•••@aparta.test')
  } finally {
    await owner.context.close()
  }
})

test('CP04 / CP06 / CP07 / CP09 · doble control, espera, receptor fijado y privacidad', async ({ browser }) => {
  test.setTimeout(140_000)
  const owner = await signup(browser, 'receptor')
  const reviewer = await signup(browser, 'revisa')
  const approver = await signup(browser, 'aprueba')
  const support = await signup(browser, 'soporte')
  try {
    sql("INSERT INTO bank_reviewers(merchant_id,duty) VALUES ('" + reviewer.id + "','REVIEW'),('"
      + approver.id + "','APPROVE'),('" + support.id + "','SUPPORT')")
    for (const staff of [reviewer, approver, support]) {
      await checked(staff.api, '/api/auth/logout', undefined, 204)
      await login(staff, staff.username)
    }
    expect((await reviewer.api.get('/api/dashboard')).status()).toBe(403)
    const purchase = await order(owner.api)
    await checked(owner.api, paymentPath(purchase), { type: 'ANTICIPO' }, 409, requestKey())
    const firstProposal = bankProposal()
    expect((await owner.api.post(bankRequests, { data: firstProposal })).status()).toBe(403)
    const first = await submit(owner, firstProposal)
    expect(first.providerActive).toBe(true)
    await checked(owner.api, paymentPath(purchase), { type: 'ANTICIPO' }, 409, requestKey())
    await decision(approver, first, 'APPROVE', undefined, 409)
    await decision(reviewer, first, 'VERIFY', randomUUID(), 409)
    await decision(reviewer, first, 'VERIFY', evidence(first))
    await decision(reviewer, first, 'APPROVE', undefined, 409)
    await decision(approver, first, 'APPROVE')
    expect((await profile(owner.api)).bank.active?.id).toBe(first.id)
    const old = await issue(owner.api, purchase)

    const withdrawn = await submit(owner, bankProposal('9992'))
    await decision(reviewer, withdrawn, 'VERIFY', evidence(withdrawn))
    await decision(approver, withdrawn, 'APPROVE')
    expect((await profile(owner.api)).bank.candidate?.state).toBe('WAITING')
    await checked(owner.api, bankRequests + '/' + withdrawn.id + '/cancel', { version: withdrawn.version }, 204)
    sql("UPDATE bank_receivers SET eligible_at=clock_timestamp()-interval '1 second' WHERE id='" + id(withdrawn.id) + "'")

    const replacement = bankProposal('9991')
    const next = await submit(owner, replacement)
    await decision(reviewer, next, 'VERIFY', evidence(next))
    await decision(approver, next, 'APPROVE')
    const waiting = (await profile(owner.api)).bank
    expect(waiting.active?.id).toBe(first.id)
    expect(waiting.candidate?.state).toBe('WAITING')
    expect(Date.parse(waiting.candidate!.eligibleAt!) - Date.now()).toBeGreaterThan(23 * 60 * 60 * 1000)
    const race = await reserveDuringPromotion(owner, await order(owner.api), next)
    await expect.poll(async () => (await profile(owner.api)).bank.active?.id, { timeout: 40_000 }).toBe(next.id)
    const later = await issue(owner.api, await order(owner.api))
    await simulate(owner.api, old)
    await simulate(owner.api, old)
    const balance = await issue(owner.api, purchase, 'SALDO')
    await simulate(owner.api, balance)
    expect((await (await owner.api.get('/api/orders/' + purchase)).json()).order).toMatchObject({
      totalCents: 92500, balanceCents: 0, confirmedCents: 92500, status: 'LIQUIDADO',
    })
    const snapshot = (payment: Pay) => sql("SELECT bank_account FROM payment_attempts WHERE id='" + id(payment.id) + "'")
    expect(snapshot(old)).toBe(reference(first))
    expect(snapshot(later)).toBe(reference(next))
    expect([reference(first), reference(next)]).toContain(snapshot(race))
    expect(sql("SELECT count(*) FROM bank_receivers WHERE merchant_id='" + owner.id + "' AND state='ACTIVE'")).toBe('1')
    expect(sql("SELECT state FROM bank_receivers WHERE id='" + id(withdrawn.id) + "'")).toBe('CANCELLED')
    expect(sql("SELECT count(*) FROM payment_credits WHERE attempt_id IN ('" + id(old.id) + "','" + id(balance.id) + "')")).toBe('2')
    expect((await owner.api.get(mailOrigin + '/api/v1/messages')).status()).toBe(401)
    expect((await owner.api.get('/api/test/accounts/inbox/' + encodeURIComponent(owner.email))).status()).toBe(404)
    await owner.page.goto('/cuenta')
    await expect(owner.page.getByRole('heading', { name: 'Cuenta receptora' })).toBeVisible()
    const container = process.env.APARTA_E2E_DOCKER_CONTAINER ?? ''
    const logs = /^aparta-rc2-[a-f0-9]{8}-(?:app-1|regresion)$/.test(container)
      ? execFileSync('docker', ['logs', container], { encoding: 'utf8', windowsHide: true })
      : process.env.APARTA_E2E_LOG ? readFileSync(process.env.APARTA_E2E_LOG, 'utf8') : ''
    const fragments = [JSON.stringify(await profile(owner.api)), await owner.page.content(), logs,
      sql("SELECT string_agg(row_to_json(v)::text,'') FROM (SELECT * FROM bank_receivers WHERE merchant_id='" + owner.id + "') v"),
      sql("SELECT string_agg(row_to_json(v)::text,'') FROM (SELECT * FROM account_events WHERE subject_id='" + owner.id + "') v"),
      sql("SELECT row_to_json(p) FROM account_profiles p WHERE merchant_id='" + owner.id + "'")]
    for (const marked of [firstProposal.clabe, replacement.clabe, firstProposal.holder, owner.email, password, ...owner.codes]) {
      expect(fragments.some(fragment => fragment.includes(marked))).toBe(false)
    }
    sql("DO $$ BEGIN UPDATE account_events SET reason=reason WHERE subject_id='" + owner.id + "';"
      + " RAISE SQLSTATE 'P2222' USING MESSAGE='Expected immutable audit';"
      + " EXCEPTION WHEN SQLSTATE 'P0001' THEN NULL; END $$")

    await prove(support, 'REPORT_INCIDENT', { target: next.id, password })
    const incident = await checked<{ id: string }>(support.api, '/api/support/receivers/' + next.id + '/pause-requests', undefined, 202)
    const pause = '/api/reviews/incidents/' + incident.id + '/decision'
    await checked(support.api, pause, { action: 'PAUSE' }, 403)
    await prove(approver, 'DECIDE_INCIDENT', { target: incident.id, password, decision: { version: 0, action: 'PAUSE' } })
    await checked(approver.api, pause, { action: 'PAUSE' }, 204)
    expect((await owner.api.get(account)).status()).toBe(401)
    await login(owner, owner.username)
    expect((await profile(owner.api)).bank).toMatchObject({ active: null, replacing: true })
    await checked(owner.api, paymentPath(await order(owner.api)), { type: 'ANTICIPO' }, 409, requestKey())
    sql("UPDATE account_profiles SET bank_block_until=clock_timestamp()-interval '1 second' WHERE merchant_id='" + owner.id + "'")
    const afterPause = await submit(owner, bankProposal('9994'))
    await decision(reviewer, afterPause, 'VERIFY', evidence(afterPause))
    await decision(approver, afterPause, 'APPROVE')
    expect((await profile(owner.api)).bank.candidate?.state).toBe('WAITING')
    expect(snapshot(old)).toBe(reference(first))
  } finally {
    await Promise.all([owner.context.close(), reviewer.context.close(), approver.context.close(), support.context.close()])
  }
})

test('CP08 · recuperar contraseña y recuperar factor de un uso, con revocación y espera', async ({ browser }) => {
  test.setTimeout(160_000)
  const owner = await signup(browser, 'recupera')
  const other = await createClient(browser)
  try {
    const api = owner.api
    const initial = await session(api)
    await owner.context.clearCookies()
    const { id: recovery } = await checked<{ id: string }>(api, '/api/recovery/start', { kind: 'PASSWORD', email: owner.email }, 202)
    const notice = await mail(api, owner.email, 'RECOVERY')
    await checked(api, account + '/email/verifications', { purpose: 'RECOVERY', code: notice.code }, 204)
    await prove(owner, 'RECOVER_PASSWORD', { target: recovery })
    const reset = 'Contraseña sintética nueva ' + randomUUID()
    await checked(api, '/api/recovery/finish', { id: recovery, password: reset }, 204)
    expect((await other.api.get(account, { headers: { Cookie: 'APARTA_SESSION=' + initial } })).status()).toBe(401)
    await login(owner, owner.username, reset)
    const previous = await session(api)
    await owner.context.clearCookies()
    const { id: factor } = await checked<{ id: string }>(api, '/api/recovery/start', { kind: 'FACTOR', email: owner.email }, 202)
    await checked(api, '/api/recovery/proof', { id: factor, password: reset, recoveryCode: owner.codes[0] }, 204)
    expect((await api.get('/api/dashboard')).status()).toBe(401)
    await owner.cdp.send('WebAuthn.clearCredentials', { authenticatorId: owner.authenticatorId })
    const result = await prove(owner, 'RECOVER_FACTOR', { target: factor }, 200)
    expect(result.recoveryCodes.length === 10 && !result.recoveryCodes.includes(owner.codes[0])).toBe(true)
    expect((await other.api.get(account, { headers: { Cookie: 'APARTA_SESSION=' + previous } })).status()).toBe(401)
    const { id: replay } = await checked<{ id: string }>(other.api, '/api/recovery/start', { kind: 'FACTOR', email: owner.email }, 202)
    await checked(other.api, '/api/recovery/proof', { id: replay, password: reset, recoveryCode: owner.codes[0] }, 401)
    await login(owner, owner.username, reset)
    const data = await profile(api)
    expect(data.factors).toHaveLength(1)
    expect(Date.parse(data.bankBlockedUntil) - Date.now()).toBeGreaterThan(47 * 60 * 60 * 1000 + 59 * 60 * 1000)
    await checked(api, bankRequests, bankProposal(), 409, requestKey())
    sql("UPDATE account_profiles SET bank_block_until=clock_timestamp()+interval '1 minute' WHERE merchant_id='" + owner.id + "'")
    await checked(api, bankRequests, bankProposal(), 409, requestKey())
  } finally {
    await owner.context.close()
    await other.context.close()
  }
})

test('CP09 · el alta y su correo revierten al fallar la auditoría', async ({ browser }) => {
  const client = await createClient(browser)
  const identity = contact('auditoria')
  try {
    const before = sql("SELECT count(*) FROM account_outbox WHERE purpose='SIGNUP'")
    sql("CREATE FUNCTION test_fail_signup_audit() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN "
      + "IF NEW.action='REGISTRO_INICIADO' THEN RAISE EXCEPTION 'synthetic audit failure'; END IF; RETURN NEW; END $$; "
      + "CREATE TRIGGER test_fail_signup_audit BEFORE INSERT ON account_events "
      + "FOR EACH ROW EXECUTE FUNCTION test_fail_signup_audit()")
    try {
      const failed = await post(client.api, registration, { ...identity, notice, consent: true }, requestKey())
      expect(failed.status()).toBeGreaterThanOrEqual(500)
      expect(sql("SELECT count(*) FROM account_signups WHERE login='" + identity.username + "'")).toBe('0')
      expect(sql("SELECT count(*) FROM account_outbox WHERE purpose='SIGNUP'")).toBe(before)
    } finally {
      sql('DROP TRIGGER test_fail_signup_audit ON account_events; DROP FUNCTION test_fail_signup_audit()')
    }
  } finally {
    await client.context.close()
  }
})

test('CP12 · conserva V1 y SELF al recrear Docker con las banderas apagadas y encendidas', async ({ browser }) => {
  const restart = process.env.APARTA_E2E_RESTART_SCRIPT
  test.skip(!restart || !database?.endsWith('/aparta_registro_rc2_migracion'), 'Requiere el laboratorio Docker de migración.')
  test.setTimeout(175_000)
  const owner = await signup(browser, 'persistente')
  const reviewer = await signup(browser, 'migracion-revisa')
  const approver = await signup(browser, 'migracion-aprueba')
  const legacy = await createClient(browser)
  try {
    sql("INSERT INTO bank_reviewers(merchant_id,duty) VALUES ('" + reviewer.id + "','REVIEW'),('" + approver.id + "','APPROVE')")
    await checked(reviewer.api, '/api/auth/logout', undefined, 204)
    await checked(approver.api, '/api/auth/logout', undefined, 204)
    await login(reviewer, reviewer.username)
    await login(approver, approver.username)
    const bank = await submit(owner, bankProposal())
    await decision(reviewer, bank, 'VERIFY', evidence(bank))
    await decision(approver, bank, 'APPROVE')
    const legacyUser = 'mariana'
    const legacyPassword = process.env.APARTA_TEST_PASSWORD!
    await passwordStep(legacy.api, legacyUser, legacyPassword, 204)
    const existing = sql("SELECT md5(string_agg(id::text,',' ORDER BY id)) FROM orders WHERE merchant_id=(SELECT id FROM merchants WHERE login='mariana')")
    expect(existing).toMatch(/^[a-f0-9]{32}$/)
    const pending = await order(owner.api)
    const advance = await issue(owner.api, pending)
    await simulate(owner.api, advance)
    const summary = () => sql("SELECT md5(concat_ws(':',"
      + "(SELECT string_agg(id::text||origin||enabled::text||coalesce(bank_account,''),',' ORDER BY id) FROM merchants),"
      + "(SELECT string_agg(row_to_json(o)::text,',' ORDER BY o.id) FROM orders o),"
      + "(SELECT string_agg(row_to_json(c)::text,',' ORDER BY c.attempt_id) FROM payment_credits c)))")
    const before = summary()
    for (const flags of ['off', 'on']) {
      execFileSync('pwsh', ['-NoProfile', '-File', restart!, flags], { windowsHide: true, stdio: 'pipe' })
      const settings = await (await owner.api.get('/api/config')).json()
      expect(settings).toMatchObject({ registration: flags === 'on', bankChanges: flags === 'on', secureAccounts: true })
      expect(summary()).toBe(before)
      expect((await owner.api.get(account)).status()).toBe(401)
      await passwordStep(owner.api, owner.username, password)
      expect((await owner.api.get(account)).status()).toBe(401)
      await prove(owner, 'LOGIN')
      expect((await profile(owner.api)).bank.active?.id).toBe(bank.id)
      expect((await profile(owner.api)).id).toBe(owner.id)
      await passwordStep(legacy.api, legacyUser, legacyPassword, 204)
      expect((await legacy.api.get('/api/dashboard')).status()).toBe(200)
      expect((await legacy.api.get('/p')).status()).toBe(200)
    }
    await simulate(owner.api, await issue(owner.api, pending, 'SALDO'))
    expect((await (await owner.api.get('/api/orders/' + pending)).json()).order).toMatchObject({
      totalCents: 92500, confirmedCents: 92500, balanceCents: 0, status: 'LIQUIDADO',
    })
  } finally {
    await Promise.all([owner.context.close(), reviewer.context.close(), approver.context.close(), legacy.context.close()])
  }
})

test('CP14 · diez sesiones SELF durante cinco minutos', async ({ browser, playwright }) => {
  test.skip(process.env.APARTA_E2E_RUN_LOAD !== 'true', 'La medición requiere APARTA en Docker.')
  test.setTimeout(450_000)
  const first = await signup(browser, 'carga-a')
  const second = await signup(browser, 'carga-b')
  const sessions: APIRequestContext[] = []
  try {
    for (const member of [first, second]) {
      for (let index = 0; index < 5; index++) {
        if (index > 0) {
          await member.context.clearCookies()
          await login(member, member.username)
        }
        sessions.push(await playwright.request.newContext({ baseURL: base, storageState: await member.api.storageState() }))
      }
    }
    expect(new Set(await Promise.all(sessions.map(session))).size).toBe(10)
    const start = performance.now()
    const samples = (await Promise.all(sessions.map(async api => {
      const times: number[] = []
      do {
        const begin = performance.now()
        const response = await api.get(account)
        expect(response.status()).toBe(200)
        await response.body()
        times.push(performance.now() - begin)
        await response.dispose()
        await delay(2_000)
      } while (performance.now() - start < 300_000)
      return times
    }))).flat().sort((a, b) => a - b)
    const p95 = samples[Math.ceil(samples.length * 0.95) - 1]
    console.log('CP14 segundos=' + ((performance.now() - start) / 1000).toFixed(1)
      + ' muestras=' + samples.length + ' sesiones=' + sessions.length + ' p95_ms=' + p95.toFixed(1))
    expect(p95).toBeLessThanOrEqual(500)
  } finally {
    await Promise.all([first.context.close(), second.context.close(), ...sessions.map(api => api.dispose())])
  }
})
