import { expect, test, type Browser, type BrowserContext, type Page } from '@playwright/test'

// The most important paths through the real pages, server and database. The rules behind them have their own integration tests.

const unique = (name: string) => `${name} ${Date.now().toString(36)}`

// Every test also checks that the pages never need something that the Content-Security-Policy forbids.
let violations: string[] = []
async function watchPolicy(context: BrowserContext) {
  await context.exposeBinding('reportViolation', (_, violation: string) => { violations.push(violation) })
  await context.addInitScript(() => addEventListener('securitypolicyviolation', (e) =>
    (window as unknown as { reportViolation(v: string): void }).reportViolation(`${e.violatedDirective} ${e.blockedURI}`)))
}
test.beforeEach(async ({ context }) => {
  violations = []
  await watchPolicy(context)
})
test.afterEach(() => expect(violations).toEqual([]))

async function signIn(page: Page, email: string, password = 'orchestrix-demo') {
  await page.goto('/')
  await expect(page.getByText('Demo accounts')).toBeVisible() // until then the page may still fill in an email itself
  await page.getByLabel('Email').fill(email)
  await page.getByLabel('Password').fill(password)
  await page.getByRole('button', { name: 'Sign in' }).click()
}

/** Every person gets a browser of their own, with nothing stored. */
async function person(browser: Browser, name: 'admin' | 'member' | 'outsider') {
  const context = await browser.newContext()
  await watchPolicy(context)
  const page = await context.newPage()
  await signIn(page, `${name}@demo.local`)
  await expect(page.getByRole('heading', { name: 'Workflows' })).toBeVisible()
  return page
}

const token = (page: Page) => page.evaluate(() => sessionStorage.getItem('orchestrix.token'))
const status = (page: Page, name: string) => page.getByRole('heading', { level: 2 }).getByText(name, { exact: true })

/** Writes, checks and publishes the sample workflow of the form, then runs it. It ends at a step that needs approval. */
async function publishAndRun(page: Page, name: string) {
  await page.getByRole('button', { name: 'New workflow' }).click()
  await page.getByLabel('Name', { exact: true }).fill(name)
  await page.getByRole('button', { name: 'Create draft' }).click()
  await expect(page.getByRole('heading', { name })).toBeVisible()
  await expect(page.getByRole('button', { name: 'Run', exact: true })).toBeDisabled() // a draft cannot run

  await page.getByRole('button', { name: 'Validate' }).click()
  await expect(page.getByText('Version 1 is valid.')).toBeVisible()
  await page.getByRole('button', { name: 'Publish' }).click()
  await expect(page.getByText('Version 1 is published.')).toBeVisible()

  await page.getByRole('button', { name: 'Run v1' }).click()
  await expect(status(page, 'WAITING FOR APPROVAL')).toBeVisible({ timeout: 20_000 })
  return new URL(page.url()).hash
}

test('a wrong password is refused and signing out ends the session on the server', async ({ page }) => {
  await signIn(page, 'member@demo.local', 'wrong')
  await expect(page.getByText('Invalid email or password')).toBeVisible()

  await signIn(page, 'member@demo.local')
  await expect(page.getByRole('button', { name: 'Sign out' })).toBeVisible()
  const headers = { Authorization: `Bearer ${await token(page)}` }
  expect((await page.request.get('/api/v1/me', { headers })).status()).toBe(200)

  const signedOut = page.waitForResponse('**/api/v1/auth/logout')
  await page.getByRole('button', { name: 'Sign out' }).click()
  expect((await signedOut).status()).toBe(204)
  await expect(page.getByRole('button', { name: 'Sign in' })).toBeVisible()
  // Somebody who copied the token before cannot use it any more.
  expect((await page.request.get('/api/v1/me', { headers })).status()).toBe(401)
})

test('a session that was ended elsewhere brings the user back to the sign-in page', async ({ browser }) => {
  const page = await person(browser, 'member')
  await page.request.post('/api/v1/auth/logout', { headers: { Authorization: `Bearer ${await token(page)}` } })
  await page.getByRole('link', { name: 'Schedules' }).click()
  await expect(page.getByRole('button', { name: 'Sign in' })).toBeVisible()
})

test('a run is refused, rejected, retried, approved and completed by the right people', async ({ browser }) => {
  const member = await person(browser, 'member')
  const run = await publishAndRun(member, unique('e2e approval'))
  // The unreliable step of the sample fails twice before it works.
  await expect(member.getByRole('row').filter({ hasText: 'flaky' }).getByText('3/3')).toBeVisible()

  // Whoever wrote and started it cannot approve it: not on the page, and not by calling the server directly.
  await expect(member.getByText('You started this run, so another member has to approve it.')).toBeVisible()
  await expect(member.getByRole('button', { name: 'Approve', exact: true })).toBeDisabled()
  const headers = { Authorization: `Bearer ${await token(member)}`, 'X-Workspace-Id': '1' }
  const execution = await (await member.request.get(`/api/v1/executions/${run.split('/').at(-1)}`, { headers })).json()
  expect((await member.request.post(`/api/v1/approvals/${execution.approvals[0].id}/approve`, { headers, data: {} })).status()).toBe(403)

  const admin = await person(browser, 'admin')
  await admin.goto(`/${run}`)
  await admin.getByPlaceholder('Comment (optional)').fill('not yet')
  await admin.getByRole('button', { name: 'Reject' }).click()
  await expect(status(admin, 'FAILED')).toBeVisible()

  await admin.getByRole('button', { name: 'Retry failed tasks' }).click()
  await expect(status(admin, 'WAITING FOR APPROVAL')).toBeVisible()
  await admin.getByRole('button', { name: 'Approve', exact: true }).click()
  await expect(status(admin, 'COMPLETED')).toBeVisible({ timeout: 20_000 })
  await expect(status(member, 'COMPLETED')).toBeVisible() // the other open page follows without a reload
  await expect(member.getByText('Retry failed tasks')).toHaveCount(0) // a member is not an operator
})

test('the author of a workflow cannot approve a run that somebody else started', async ({ browser }) => {
  const admin = await person(browser, 'admin')
  await publishAndRun(admin, unique('e2e author'))
  const workflow = await admin.getByRole('button', { name: /^← e2e author/ }).click().then(() => new URL(admin.url()).hash)

  const member = await person(browser, 'member')
  await member.goto(`/${workflow}`)
  await member.getByRole('button', { name: 'Run v1' }).click()
  await expect(status(member, 'WAITING FOR APPROVAL')).toBeVisible({ timeout: 20_000 })

  await admin.goto(`/${new URL(member.url()).hash}`)
  await expect(admin.getByText('You wrote this version of the workflow, so another member has to approve it.')).toBeVisible()
  await expect(admin.getByRole('button', { name: 'Approve', exact: true })).toBeDisabled()
})

test('the demo link changes the account, and is offered only when the other account may approve', async ({ browser }) => {
  const page = await person(browser, 'member')
  await publishAndRun(page, unique('e2e switch'))
  const before = await token(page)
  await page.getByRole('button', { name: 'Continue as admin@demo.local' }).click()
  await expect(page.getByText('You are now admin@demo.local.')).toBeVisible()
  expect((await page.request.get('/api/v1/me', { headers: { Authorization: `Bearer ${before}` } })).status()).toBe(401)
  // The page asks for news all the time. Its last question for the old account must not end the new session.
  await page.getByRole('button', { name: 'Approve', exact: true }).click()
  await expect(status(page, 'COMPLETED')).toBeVisible({ timeout: 20_000 })

  // The admin wrote the samples, so the link would lead to an account that is refused as well.
  const member = await person(browser, 'member')
  await member.getByText('Weather alert with approval').click()
  await member.getByRole('button', { name: /^Run v/ }).click()
  await expect(member.getByText('You started this run, so another member has to approve it.')).toBeVisible({ timeout: 20_000 })
  await expect(member.getByRole('button', { name: /^Continue as/ })).toHaveCount(0)
})

test('another workspace sees neither the workflow nor the run', async ({ browser }) => {
  const member = await person(browser, 'member')
  const name = unique('e2e private')
  const run = await publishAndRun(member, name)
  await member.goto('/#/workflows')
  await expect(member.getByText(name)).toBeVisible()

  const outsider = await person(browser, 'outsider')
  await expect(outsider.getByText(name)).toHaveCount(0)
  await outsider.goto(`/${run}`)
  await expect(outsider.getByText(/not found/i)).toBeVisible()
})

test('an injected script does not run and cannot send data to another site', async ({ browser }) => {
  const page = await person(browser, 'member')
  const result = await page.evaluate(async () => {
    const script = document.createElement('script')
    script.textContent = 'window.injected = true'
    document.body.append(script)
    const sent = await fetch('https://example.invalid/').then(() => true, () => false)
    return { ran: 'injected' in window, sent }
  })
  expect(result).toEqual({ ran: false, sent: false })
  await expect.poll(() => violations).toEqual(['script-src-elem inline', 'connect-src https://example.invalid/'])
  violations = [] // these two were wanted
})
