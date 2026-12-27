// Run against a disposable workspace with the board template, three reusable members,
// an active model, and a login response in MATECLAW_TEST_AUTH. Requires Playwright.
// Pass --staffing to cover both staffing choices, replay and dispatch confirmation.
const assert = require('node:assert/strict')
const fs = require('node:fs')
const path = require('node:path')
const { chromium } = require('playwright')

async function capture(locator, filename) {
  const dir = process.env.MATECLAW_TEST_EVIDENCE_DIR
  if (dir) await locator.screenshot({ path: path.join(dir, filename) })
}

async function staffFromCard(page, teamId, headers) {
  const employee = await page.request.post('/api/v1/agents', { headers, data: {
    name: '活动预算复核员', description: '独立核算活动成本并检查预算上限。', runtimeType: 'native',
  } })
  const { data: available } = await employee.json()
  assert.ok(available?.id)
  const tasks = async () => (await (await page.request.get(`/api/v1/teams/${teamId}/tasks`, { headers })).json()).data
  for (const [activity, choice, action] of [['甲', available.id, '确认分配'], ['乙', 'new', '补建并分配']]) {
    const button = page.getByRole('button', { name: new RegExp('分配负责人.*' + activity) })
    await button.click({ timeout: 360000 })
    const form = button.locator('..')
    const select = form.getByRole('combobox')
    await select.waitFor()
    assert.ok((await form.locator('strong').innerText()).trim())
    const duty = await form.locator('.duty').first().innerText()
    for (const amount of activity === '甲' ? ['60', '40'] : ['45', '35']) assert.ok(duty.includes(amount), duty)
    await form.getByText('查看岗位分工', { exact: true }).click()
    assert.equal(await form.locator('dt').count(), 2)
    if (activity === '乙') assert.match(await form.locator('dl').innerText(), /活动预算复核员/)
    await select.selectOption(choice)
    if (activity === '乙') await capture(form.locator('xpath=ancestor::article[1]'), 'board-staffing.png')
    const posted = page.waitForResponse(response => response.url().endsWith('/staffing') && response.request().method() === 'POST')
    await form.getByRole('button', { name: action }).click()
    const res = await posted
    assert.equal((await res.json()).code, 200)
    const replay = await page.request.post(res.url(), { headers, data: res.request().postDataJSON() })
    assert.equal((await replay.json()).code, 200)
    assert.ok((await tasks()).every(row => Number(row.task.dispatchCount) === 0))
  }
  const confirm = page.getByRole('button', { name: '确认派发', exact: true })
  await confirm.click()
  console.log('Existing employee assigned, vacant role hired, duplicate requests replayed, dispatch confirmed.')
}

async function main() {
  const auth = JSON.parse(fs.readFileSync(process.env.MATECLAW_TEST_AUTH, 'utf8'))
  const base = process.env.MATECLAW_TEST_URL || 'http://localhost:5173'
  const browser = await chromium.launch({ channel: process.env.CHROME_CHANNEL || 'chrome' })
  try {
    const page = await browser.newPage({ baseURL: base, locale: 'zh-CN', viewport: { width: 1440, height: 1200 } })
    await page.addInitScript(({ auth, workspace }) => {
      for (const key of ['token', 'username', 'role']) localStorage.setItem(key, auth[key])
      localStorage.setItem('userId', String(auth.id))
      localStorage.setItem('mc-workspace-id', workspace)
      localStorage.setItem('mateclaw_locale', 'zh-CN')
    }, { auth, workspace: process.env.MATECLAW_TEST_WORKSPACE || '1' })

    await page.goto('/agents?filter=teams')
    await page.getByRole('button', { name: '使用模板', exact: true }).click()
    await page.getByLabel('选择模板').selectOption({ label: '董事会专班' })
    await page.getByRole('button', { name: '补建 1 位并进入对话' }).click()
    await page.waitForURL('**/chat?**')
    const teamId = new URL(page.url()).searchParams.get('teamId')
    assert.ok(teamId, 'Created team ID')
    const input = page.locator('textarea:visible').last()
    const staffing = process.argv.includes('--staffing')
    const headers = {
      Authorization: 'Bearer ' + auth.token,
      'X-Workspace-Id': process.env.MATECLAW_TEST_WORKSPACE || '1',
    }
    await input.fill(staffing
      ? '董事会需在两场活动中选择一场，预算上限90元。请建立两项独立分工：“核算甲活动”和“核算乙活动”。甲活动场地60元、材料40元；乙活动场地45元、材料35元。甲须由活动预算复核员核算，乙须由乙活动成本专员核算，这两个岗位都空缺。两位负责人均由我在进度卡选择，请保留缺口，把各自的费用数据写进岗位职责。派发前还需要我在卡片确认。核算完请推荐唯一符合预算的活动。'
      : '董事会需要在两场活动中选一场，上限为90元。请分派两项独立任务：请通用助手核算甲（场地60元、材料40元），请推理分析师核算乙（场地45元、材料35元），分别用一句话报告合计及是否达标。等两人完成后向董事会推荐唯一符合预算的活动。')
    await input.press('Enter')
    await page.locator('[data-team-run-toggle]').first().waitFor({ timeout: 360000 })
    console.log('Progress visible', await page.locator('[data-team-run-toggle]').first().innerText())
    if (staffing) await staffFromCard(page, teamId, headers)
    await page.locator('.run-card.is-completed [data-team-run-outcome-preview]').waitFor({ timeout: 900000 })
    await page.goto('/agents?filter=teams')
    const team = page.locator('article.team-entry').filter({ has: page.locator(`a[href*="teamId=${teamId}"]`) })
    await team.getByRole('button', { name: '任务记录', exact: true }).click()
    const row = team.locator('[data-team-run-row]')
    await row.first().waitFor()
    assert.equal(await row.count(), 1)
    await row.click()
    const outcome = team.locator('[data-team-run-outcome] .markdown-body')
    await outcome.waitFor()
    const conclusion = await outcome.innerText()
    assert.match(conclusion, /乙/)
    assert.match(conclusion, /80/)
    await team.locator('details summary').click()
    const contributions = team.locator('details div')
    assert.equal(await contributions.count(), 2)
    const names = await contributions.locator('strong').allInnerTexts()
    assert.equal(new Set(names).size, 2)
    const results = await contributions.allInnerTexts()
    assert.ok(results.some(result => result.includes('100')))
    assert.ok(results.some(result => result.includes('80')))
    const response = await page.request.get(`/api/v1/teams/${teamId}/tasks`, { headers })
    const { data: tasks } = await response.json()
    assert.equal(tasks.length, 2)
    for (const { task } of tasks) {
      assert.equal(task.status, 'completed')
      assert.equal(Number(task.dispatchCount), 1, 'Each member was dispatched exactly once')
    }
    assert.equal(await team.locator('[data-team-run-outcome] header span').innerText(), '综合结论')
    if (staffing) await capture(team, 'board-staffing-history.png')
    console.log('Recovered from task history', teamId, conclusion, results)
  } finally {
    await browser.close()
  }
}
main().catch(error => { console.error(error); process.exitCode = 1 })
