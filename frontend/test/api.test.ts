import assert from 'node:assert/strict'
import { test } from 'node:test'
import { api, session, setUnauthorizedHandler } from '../src/api.ts'

const store = new Map<string, string>()
globalThis.sessionStorage = {
  getItem: (key: string) => store.get(key) ?? null,
  setItem: (key: string, value: string) => { store.set(key, value) },
  removeItem: (key: string) => { store.delete(key) },
} as unknown as Storage

test('regression: a late 401 of the old session does not end the new one', async () => {
  let ended = 0
  setUnauthorizedHandler(() => { ended++ })
  let answer: (response: Response) => void = () => {}
  globalThis.fetch = () => new Promise((resolve) => { answer = resolve })

  session.save('old', 1)
  const late = api.me()
  session.save('new', 1) // signed in as somebody else before the answer arrives
  answer(new Response(null, { status: 401 }))
  await assert.rejects(late)
  assert.equal(ended, 0)

  const current = api.me()
  answer(new Response(null, { status: 401 }))
  await assert.rejects(current)
  assert.equal(ended, 1)
})
