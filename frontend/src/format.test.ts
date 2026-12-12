import assert from 'node:assert/strict'
import { test } from 'node:test'
import { advancePreview, hundredths } from './format.ts'

test('RF-03 convierte pesos escritos sin sumar en punto flotante', () => {
  assert.equal(hundredths('1200.05'), 120005)
  assert.equal(hundredths(' 12,5 '), 1250)
  assert.equal(hundredths('0.01'), 1)
  for (const invalid of ['', '1,200.00', '12.345', '-1', '1e4', '10000000']) {
    assert.equal(hundredths(invalid), null)
  }
})

test('RN-02 redondea HALF_UP en el centavo límite', () => {
  assert.equal(advancePreview(101, 5000), 51)
  assert.equal(advancePreview(1, 4999), 0)
  assert.equal(advancePreview(120000, 5000), 60000)
})
