const currency = new Intl.NumberFormat('es-MX', { style: 'currency', currency: 'MXN' })
const date = new Intl.DateTimeFormat('es-MX', { dateStyle: 'medium', timeZone: 'America/Mexico_City' })
const time = new Intl.DateTimeFormat('es-MX', {
  dateStyle: 'medium', timeStyle: 'short', timeZone: 'America/Mexico_City',
})

export const money = (cents: number) => currency.format(cents / 100)
export const day = (iso: string) => date.format(new Date(iso))
export const moment = (iso: string) => time.format(new Date(iso))

export function hundredths(input: string): number | null {
  const match = /^([0-9]{1,7})(?:[.,]([0-9]{1,2}))?$/.exec(input.trim())
  if (!match) return null
  return Number(match[1]) * 100 + Number((match[2] || '').padEnd(2, '0'))
}

export function advancePreview(total: number, hundredthsOfPercent: number): number {
  return Number((BigInt(total) * BigInt(hundredthsOfPercent) + 5000n) / 10_000n)
}

export const orderLabels = {
  PENDIENTE_ANTICIPO: 'Pendiente de anticipo', ANTICIPADO: 'Anticipo confirmado',
  LIQUIDADO: 'Liquidado', CANCELADO: 'Cancelado',
} as const

export const paymentLabels = {
  CREANDO: 'Creando cobro', PENDIENTE: 'Pendiente', INCIERTO: 'Por verificar', CONFIRMADO: 'Confirmado',
  FALLIDO: 'Fallido', EXPIRADO: 'Vencido', REVISION: 'En revisión',
} as const
