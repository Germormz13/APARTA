import { expect } from '@playwright/test'
import { execFileSync } from 'node:child_process'
import { createHmac, randomUUID } from 'node:crypto'
import { setTimeout as delay } from 'node:timers/promises'

// SPEC 11, anexo B. El puerto procede del proceso de prueba y la URL siempre es loopback.
export async function exerciseRedeliveries(port: number, key: Buffer, body: string, database: string) {
  const container = process.env.APARTA_CLOUD_E2E_PG_CONTAINER
  const dbName = database.split('/').at(-1) ?? ''
  if (!container || !/^aparta_cloud_e2e_restore_[a-f0-9]{8}$/.test(dbName)) {
    throw new Error('La carga requiere la restauración desechable del laboratorio HTTPS.')
  }
  const query = (sql: string) => execFileSync('docker', ['exec', container, 'psql', '-XAtq',
    '-v', 'ON_ERROR_STOP=1', '-U', 'aparta', '-d', dbName, '-c', sql], { encoding: 'utf8', windowsHide: true }).trim()
  const prefix = 'load-' + randomUUID() + '-'
  const ledger = () => query('SELECT count(*) FROM payment_credits')
  const before = ledger()
  let received = 0
  for (const rate of [1, 3, 5]) {
    const latencies: number[] = []
    const start = performance.now()
    for (let i = 0; i < rate * 60; i++) {
      await delay(Math.max(0, start + i * 1000 / rate - performance.now()))
      const timestamp = Math.floor(Date.now() / 1000)
      const id = prefix + rate + '-' + Math.floor(i / 2)
      const signature = createHmac('sha256', key).update(id + '.' + timestamp + '.' + body).digest('base64')
      const sent = performance.now()
      const response = await fetch('http://127.0.0.1:' + port + '/api/webhooks/pey', {
        method: 'POST', redirect: 'error', signal: AbortSignal.timeout(2000), body,
        headers: { 'content-type': 'application/json', 'webhook-id': id, 'webhook-timestamp': String(timestamp),
          'webhook-signature': 'v1,' + signature },
      })
      expect(response.status).toBe(204)
      latencies.push(performance.now() - sent)
      received++
    }
    expect(ledger()).toBe(before)
    latencies.sort((a, b) => a - b)
    const p95 = latencies[Math.ceil(latencies.length * 0.95) - 1]
    console.log(`SPEC11 carga ${rate}/s, ${latencies.length} acuses, p95 ${p95.toFixed(1)} ms`)
  }
  const stop = performance.now()
  await expect.poll(() => query("SELECT count(*) FROM payment_link_notifications WHERE message_id LIKE '"
    + prefix + "%' AND outcome='VERIFICADO'"), { timeout: 300_000, intervals: [1000, 2500] }).toBe(String(received / 2))
  expect(ledger()).toBe(before)
  console.log(`SPEC11 drenaje ${((performance.now() - stop) / 1000).toFixed(1)} s, ${received / 2} mensajes únicos`)
}
