import assert from 'node:assert/strict'
import { performance } from 'node:perf_hooks'

const origin = new URL(process.env.APP_BASE_URL || 'http://127.0.0.1:8080')
assert(['localhost', '127.0.0.1', '[::1]'].includes(origin.hostname), 'Usa una instancia local.')
assert(process.env.APARTA_TEST_PASSWORD, 'Configura la contraseña sintética de Mariana.')
const headers = await fetch(new URL('/api/config', origin))
assert.equal((await headers.json()).mode, 'local')

async function session() {
  const csrf = await fetch(new URL('/api/auth/csrf', origin))
  assert.equal(csrf.status, 200)
  const value = await csrf.json()
  const initialCookie = csrf.headers.getSetCookie()[0].split(';')[0]
  const login = await fetch(new URL('/api/auth/login', origin), {
    method: 'POST',
    headers: { Cookie: initialCookie, [value.headerName]: value.token },
    body: new URLSearchParams({ username: 'mariana', password: process.env.APARTA_TEST_PASSWORD }),
  })
  assert.equal(login.status, 204, 'El login de carga debe ejecutarse con el límite de intentos disponible.')
  return login.headers.getSetCookie().at(-1)?.split(';')[0] || initialCookie
}

const cookies = await Promise.all(Array.from({ length: 10 }, session))
const run = await Promise.all(cookies.map(async Cookie => {
  const result = []
  for (let index = 0; index < 20; index++) {
    const start = performance.now()
    const response = await fetch(new URL('/api/dashboard', origin), { headers: { Cookie } })
    assert.equal(response.status, 200)
    await response.arrayBuffer()
    result.push(performance.now() - start)
  }
  return result
}))
const timings = run.flat().sort((a, b) => a - b)
const p95 = timings[Math.ceil(timings.length * .95) - 1]
console.log(JSON.stringify({ concurrentes: cookies.length, lecturas: timings.length,
  p95Ms: Number(p95.toFixed(2)), maxMs: Number(timings.at(-1).toFixed(2)) }))
assert(p95 < 2000, 'RNF-03 requiere p95 menor a 2 segundos.')
