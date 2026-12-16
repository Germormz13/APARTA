// Node 24. Solo comprueba si pey acepta la credencial para una lectura.
const credential = process.env.PEY_API_CREDENTIAL

if (!credential || /\s/.test(credential)) {
  console.error('Configura PEY_API_CREDENTIAL con la llave completa, sin espacios.')
  process.exitCode = 1
} else {
  try {
    const response = await fetch('https://api.pey.mx/transaction/api-key', {
      method: 'GET',
      headers: { Authorization: `Bearer ${credential}`, Accept: 'application/json' },
      redirect: 'error',
      signal: AbortSignal.timeout(10000),
    })
    // No leer ni imprimir el historial financiero. Una lista vacía también produce HTTP 200.
    await response.body?.cancel()
    if (response.status === 200) {
      console.log('HTTP 200. pey aceptó la credencial para consultar transacciones.')
    } else {
      console.error(`pey respondió HTTP ${response.status}. Revisa la llave y el acceso a la API.`)
      process.exitCode = 1
    }
  } catch {
    console.error('No se pudo completar la consulta HTTPS a api.pey.mx.')
    process.exitCode = 1
  }
}
