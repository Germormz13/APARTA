import { expect, test, type Browser, type Locator, type Page } from '@playwright/test'
import { randomUUID } from 'node:crypto'

const primary = process.env.APARTA_TEST_PASSWORD
const secondary = process.env.APARTA_TEST_PASSWORD_2

async function login(page: Page, user: string, password: string | undefined) {
  if (!password) throw new Error('Configura las credenciales sintéticas para Playwright.')
  await page.goto('/')
  await page.getByLabel('Usuario').fill(user)
  const field = page.getByLabel('Contraseña', { exact: true })
  await field.fill(password)
  await field.press('Enter')
  await expect(page.getByRole('heading', { name: 'Panel de pedidos' })).toBeVisible({ timeout: 15_000 })
}

async function activate(locator: Locator) {
  await locator.focus()
  await locator.press('Enter')
}

async function receive(browser: Browser, link: string, mobile: boolean) {
  const guest = await browser.newContext({ viewport: mobile ? { width: 360, height: 800 } : { width: 1366, height: 900 } })
  try {
    const page = await guest.newPage()
    await page.goto(link)
    await expect(page.getByText('Taller Mariana (prueba)')).toBeVisible()
    await expect(page.getByRole('heading', { name: 'Comprobante de prueba' })).toHaveCount(0)
    await expect(page.getByText('$600.00', { exact: false })).toBeVisible()
    if (mobile) {
      await activate(page.getByRole('link', { name: 'Ir al contenido' }))
      await expect(page.locator('#main')).toBeFocused()
      expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true)
    }
    await activate(page.getByRole('button', { name: 'Simular pago' }))
    await expect(page.getByRole('heading', { name: 'Comprobante de prueba' })).toBeVisible()
    await expect(page.getByText('Referencia de transacción')).toHaveCount(0)
  } finally {
    await guest.close()
  }
}

test('CP-03/08/10 · registra, cobra, liquida y usa el historial en escritorio', async ({ page, browser }) => {
  await page.addInitScript(() => {
    Object.defineProperty(navigator, 'share', { value: async ({ url }: ShareData) => {
      document.documentElement.dataset.shared = url
      throw new DOMException('Cancelado', 'AbortError')
    } })
  })
  await login(page, 'mariana', primary)
  const description = 'Pastel de prueba ' + randomUUID().slice(0, 8)
  await page.getByRole('main').getByRole('link', { name: 'Nuevo pedido' }).click()
  await page.getByLabel('Concepto').fill(description)
  await page.getByLabel('Total del pedido en MXN').fill('1200')
  await page.getByLabel('Anticipo en MXN').fill('600')
  await page.getByRole('button', { name: 'Guardar pedido' }).click()
  await expect(page.getByRole('heading', { name: description })).toBeVisible()
  const orderLink = page.url()
  await page.getByRole('button', { name: 'Generar cobro de anticipo' }).click()
  const initial = page.getByRole('article').filter({ has: page.getByRole('heading', { name: 'Cobro de anticipo' }) })
  await expect(initial.getByLabel('Enlace para el cliente')).toBeVisible()
  const shareUrl = await initial.getByLabel('Enlace para el cliente').inputValue()
  expect(await initial.getByRole('link', { name: 'Compartir por WhatsApp' }).getAttribute('href'))
    .toBe('https://wa.me/?text=' + encodeURIComponent(shareUrl))
  await initial.getByRole('button', { name: 'Compartir enlace' }).click()
  expect(await page.locator('html').getAttribute('data-shared')).toBe(shareUrl)
  await initial.getByRole('button', { name: 'Copiar enlace' }).click()
  await expect(initial.getByRole('status')).toContainText(/copiado|seleccionado/)
  await receive(browser, shareUrl, false)
  await expect(page.getByRole('button', { name: 'Generar cobro del saldo' })).toBeVisible({ timeout: 13_000 })
  await page.getByRole('button', { name: 'Generar cobro del saldo' }).click()
  const balance = page.getByRole('article').filter({ has: page.getByRole('heading', { name: 'Cobro del saldo' }) })
  await expect(balance.getByLabel('Enlace para el cliente')).toBeVisible()
  await receive(browser, await balance.getByLabel('Enlace para el cliente').inputValue(), false)
  await expect(page.getByText('Liquidado', { exact: true }).first()).toBeVisible({ timeout: 13_000 })
  await page.getByRole('navigation').getByRole('link', { name: 'Historial' }).click()
  await page.getByLabel('Estado').selectOption('LIQUIDADO')
  await page.getByRole('button', { name: 'Aplicar filtros' }).click()
  await expect(page.getByRole('link', { name: description })).toBeVisible()
  await page.getByRole('button', { name: 'Cerrar sesión' }).click()
  await expect(page.getByRole('heading', { name: 'Acceso a comercios' })).toBeVisible()

  await login(page, 'alex', secondary)
  await page.goto(orderLink)
  await expect(page.getByRole('alert')).toContainText('Recurso no disponible')
  await expect(page.getByText(description)).toHaveCount(0)
})

test('CP-11 · 360 px con teclado desde ingreso a comprobante', async ({ page, browser }) => {
  await page.setViewportSize({ width: 360, height: 800 })
  await login(page, 'mariana', primary)
  await activate(page.getByRole('navigation').getByRole('link', { name: 'Nuevo pedido' }))
  const description = 'Pedido móvil ' + randomUUID().slice(0, 8)
  await page.getByLabel('Concepto').fill(description)
  await page.getByLabel('Total del pedido en MXN').fill('1200,00')
  const fixed = page.getByRole('radio', { name: 'Importe fijo' })
  await fixed.focus()
  await fixed.press('ArrowRight')
  await expect(page.getByRole('radio', { name: 'Porcentaje' })).toBeChecked()
  await page.getByLabel('Porcentaje de anticipo').fill('50')
  await activate(page.getByRole('button', { name: 'Guardar pedido' }))
  await expect(page.getByRole('heading', { name: description })).toBeVisible()
  await activate(page.getByRole('button', { name: 'Generar cobro de anticipo' }))
  const link = page.getByLabel('Enlace para el cliente')
  await expect(link).toBeVisible()
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true)
  await receive(browser, await link.inputValue(), true)
  await expect(page.getByRole('button', { name: 'Generar cobro del saldo' })).toBeVisible({ timeout: 13_000 })
})
