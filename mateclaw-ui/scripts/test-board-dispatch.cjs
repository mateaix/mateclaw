// Run against a disposable workspace with the board template, three reusable members,
// an active model, and a login response in MATECLAW_TEST_AUTH. Requires Playwright.
const assert = require('node:assert/strict')
const fs = require('node:fs')
const { chromium } = require('playwright')

async function main() {
  const auth = JSON.parse(fs.readFileSync(process.env.MATECLAW_TEST_AUTH, 'utf8'))
  const base = process.env.MATECLAW_TEST_URL || 'http://localhost:5173'
  const browser = await chromium.launch({ channel: process.env.CHROME_CHANNEL || 'chrome' })
  try {
    const page = await browser.newPage({ baseURL: base, locale: 'zh-CN' })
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
    await input.fill('董事会需要在两场活动中选一场，上限为90元。请分派两项独立任务：请通用助手核算甲（场地60元、材料40元），请推理分析师核算乙（场地45元、材料35元），分别用一句话报告合计及是否达标。等两人完成后向董事会推荐唯一符合预算的活动。')
    await input.press('Enter')
    await page.locator('[data-team-run-toggle]').first().waitFor({ timeout: 360000 })
    console.log('Progress visible', await page.locator('[data-team-run-toggle]').first().innerText())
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
    const headers = {
      Authorization: 'Bearer ' + auth.token,
      'X-Workspace-Id': process.env.MATECLAW_TEST_WORKSPACE || '1',
    }
    const response = await page.request.get(`/api/v1/teams/${teamId}/tasks`, { headers })
    const { data: tasks } = await response.json()
    assert.equal(tasks.length, 2)
    for (const { task } of tasks) {
      assert.equal(task.status, 'completed')
      assert.equal(Number(task.dispatchCount), 1, 'Each member was dispatched exactly once')
    }
    assert.equal(await team.locator('[data-team-run-outcome] header span').innerText(), '综合结论')
    console.log('Recovered from task history', teamId, conclusion, results)
  } finally {
    await browser.close()
  }
}
main().catch(error => { console.error(error); process.exitCode = 1 })
