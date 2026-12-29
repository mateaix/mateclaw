// Run against a disposable workspace with the board template, three reusable members,
// an active model, and a login response in MATECLAW_TEST_AUTH. Requires Playwright.
// Run --model-queue with board-model-queue-proxy.cjs. Add --single-timeout to both
// commands to verify unattended recovery when capacity returns on the first retry.
// Pass --inline to retry on the team roster, then supply missing input from history.
// Pass --entry to verify team entry and history links throughout recovery.
// Pass --reentry to also reload and reopen the recovered run from task history.
// Pass --recovery to interrupt one board member and resume from a partial conclusion.
// Pass --staffing-entry to staff from the roster and history, then confirm in place.
// Pass --staffing to cover both staffing choices, replay and dispatch confirmation.
const assert = require('node:assert/strict')
const fs = require('node:fs')
const path = require('node:path')
const { chromium } = require('playwright')

async function capture(locator, filename) {
  const dir = process.env.MATECLAW_TEST_EVIDENCE_DIR
  if (dir) await locator.screenshot({ path: path.join(dir, filename) })
}

function assertDispatchTimeline(events, expected, taskId) {
  const lifecycle = ['dispatched', 'failed', 'stale', 'retried', 'completed', 'cancelled']
  const actual = events.filter(event => lifecycle.includes(event.eventType))
    .map(event => event.eventType === 'retried' ? `retried:${event.actorType}` : event.eventType)
  assert.deepEqual(actual, expected, `Task ${taskId}: ${actual.join(' -> ')}`)
}

async function checkStaffingLayout(tab, team, form) {
  const select = await form.getByRole('combobox').boundingBox()
  const submit = await form.getByRole('button', { name: '补建并分配' }).boundingBox()
  assert.ok(select && submit && submit.x >= select.x + select.width)
  assert.ok(Math.abs(select.y + select.height / 2 - submit.y - submit.height / 2) < 2)
  const viewport = tab.viewportSize()
  try {
    await tab.setViewportSize({ width: 390, height: 844 })
    assert.ok(await team.evaluate(el => el.scrollWidth <= el.clientWidth))
    assert.ok(await form.evaluate(el => el.scrollWidth <= el.clientWidth))
    await capture(team, 'board-staffing-mobile.png')
  } finally {
    await tab.setViewportSize(viewport)
  }
}

async function staffBoard(page, teamId, headers, fromEntry) {
  const historyPage = fromEntry ? await page.context().newPage() : null
  const teamOn = tab => tab.locator('article.team-entry').filter({ has: tab.locator(`a[href*="teamId=${teamId}"]`) })
  if (historyPage) {
    await page.goto('/agents?filter=teams')
    await historyPage.goto('/agents?filter=teams')
    await teamOn(historyPage).getByRole('button', { name: '任务记录', exact: true }).click()
  }
  const surfaces = historyPage ? [teamOn(page), teamOn(historyPage)] : [page]

  const employee = await page.request.post('/api/v1/agents', { headers, data: {
    name: '活动预算复核员', description: '独立核算活动成本并检查预算上限。', runtimeType: 'native',
  } })
  const { data: available } = await employee.json()
  assert.ok(available?.id)
  const tasks = async () => (await (await page.request.get(`/api/v1/teams/${teamId}/tasks`, { headers })).json()).data
  for (const [activity, choice, action] of [['甲', available.id, '确认分配'], ['乙', 'new', '补建并分配']]) {
    const tab = activity === '乙' && historyPage ? historyPage : page
    const gap = surface => surface.getByRole('button', { name: new RegExp('分配负责人.*' + activity) })
    await Promise.all(surfaces.map(surface => gap(surface).waitFor({ timeout: 360000 })))
    const button = gap(historyPage ? teamOn(tab) : tab)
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
    if (historyPage && activity === '乙') {
      const decision = teamOn(tab).locator('.dispatch-question')
      assert.equal(await decision.evaluate(el => el.open), false)
      await checkStaffingLayout(tab, teamOn(tab), form)
    }
    if (historyPage || activity === '乙') await capture(form.locator('xpath=ancestor::article[1]'),
      historyPage ? (activity === '甲' ? 'board-v11-roster.png' : 'board-v11-history.png') : 'board-staffing.png')
    const posted = tab.waitForResponse(response => response.url().endsWith('/staffing') && response.request().method() === 'POST')
    await form.getByRole('button', { name: action }).click()
    const res = await posted
    assert.equal((await res.json()).code, 200)
    const replay = await page.request.post(res.url(), { headers, data: res.request().postDataJSON() })
    assert.equal((await replay.json()).code, 200)
    await Promise.all(surfaces.map(surface => gap(surface).waitFor({ state: 'hidden' })))
    assert.ok((await tasks()).every(row => Number(row.task.dispatchCount) === 0))
  }
  const confirm = page.getByRole('button', { name: '确认派发', exact: true })
  const confirmed = page.waitForResponse(res => res.url().endsWith('/confirm-dispatch') && res.request().method() === 'POST')
  await confirm.click()
  const response = await confirmed
  assert.equal((await response.json()).code, 200)
  if (historyPage) {
    const replay = await historyPage.request.post(response.url(), { headers })
    assert.equal((await replay.json()).code, 200)
    const runId = (await tasks())[0].task.runId
    for (const surface of surfaces) {
      await surface.getByRole('button', { name: '确认派发', exact: true }).waitFor({ state: 'hidden' })
    }
    await Promise.all(surfaces.map(surface => surface.locator(`[data-progress-link="${runId}"]`)
      .getByText('已有结论').waitFor({ timeout: 900000 })))
    assert.ok([page, historyPage].every(tab => new URL(tab.url()).pathname === '/agents'))
    await historyPage.close()
  }
  console.log('Existing employee assigned, vacant role hired, duplicate requests replayed, dispatch confirmed.')
}

async function openProgressEntry(page, teamId, runId, state, fromHistory) {
  await page.goto('/agents?filter=teams')
  const team = page.locator('article.team-entry').filter({ has: page.locator(`a[href*="teamId=${teamId}"]`) })
  const link = team.locator(`[data-progress-link="${runId}"]`)
  const stateText = state === '需要你处理' ? team.getByRole('button', { name: /需要你处理.*乙/ }) : link.getByText(state, { exact: false })
  await stateText.waitFor()
  if (state !== '已有结论') assert.match(await stateText.innerText(), /乙/)
  await capture(team, 'board-entry-' + ({ '需要你处理': 'action', '重试中': 'retry', '已有结论': 'result' })[state] + '.png')
  if (fromHistory) {
    await team.getByRole('button', { name: '任务记录', exact: true }).click()
    await team.locator('[data-team-run-row]').waitFor()
    await link.getByText(state, { exact: false }).waitFor()
    await capture(team, 'board-history-' + (state === '已有结论' ? 'result' : 'retry') + '.png')
  }
  await link.click()
  const card = page.locator(`[data-run-card="${runId}"]`)
  await card.locator('[data-team-run-toggle][aria-expanded="true"]').waitFor()
  await page.waitForFunction(id => {
    const target = document.querySelector(`[data-run-card="${id}"]`)
    const box = target?.getBoundingClientRect()
    return document.activeElement === target && box && box.height > 0 && box.top < innerHeight && box.bottom > 0
  }, runId)
  assert.equal(new URL(page.url()).searchParams.get('historyRunId'), runId)
}

async function recoverFromCard(page, teamId, headers, reentry, entry) {
  const partial = page.locator('.run-card.is-partial')
  const confirm = page.locator('.run-card:not(:has(.staffing))').getByRole('button', { name: '确认派发', exact: true })
  await partial.or(confirm).first().waitFor({ timeout: 900000 })
  if (await confirm.isVisible()) await confirm.click()
  await partial.waitFor({ timeout: 900000 })
  const row = partial.getByRole('region', { name: '成员中断' })
  await row.getByRole('button', { name: '仅重试此任务' }).waitFor()
  assert.match(await row.innerText(), /Reasoning Analyst|推理分析师/i)
  assert.match(await row.innerText(), /材料/)
  const read = async suffix => (await (await page.request.get(`/api/v1/teams/${teamId}/tasks${suffix}`, { headers })).json()).data
  const before = await read('')
  assert.equal(before.length, 2)
  const done = before.find(item => item.task.status === 'completed').task
  const failed = before.find(item => item.task.status === 'failed').task
  assert.match(done.result, /100/)
  if (entry) await openProgressEntry(page, teamId, failed.runId, '需要你处理', false)
  await row.getByRole('textbox').fill('乙活动的材料费确认为35元。请用此金额加上场地费核算。')
  if (reentry) await partial.locator('[data-recovery-progress]').getByText('需要你处理', { exact: true }).waitFor()
  if (!entry) await capture(partial, reentry ? 'board-reentry-interrupted.png' : 'board-recovery.png')
  const posted = page.waitForResponse(res => res.url().endsWith('/recover') && res.request().method() === 'POST')
  await row.getByRole('button', { name: '补充并重试' }).click()
  const response = await posted
  assert.equal((await response.json()).code, 200)
  const replay = await page.request.post(response.url(), { headers, data: response.request().postDataJSON() })
  assert.notEqual((await replay.json()).code, 200)
  if (reentry) {
    async function verifyRetry() {
      const progress = page.locator('[data-recovery-progress]')
      await progress.getByText('无需处理', { exact: true }).waitFor()
      await progress.locator('div').filter({ hasText: /推理分析师|Reasoning Analyst/i })
        .getByText(/重试中|等待重试/).waitFor()
      await progress.locator('div').filter({ hasText: /通用助手|General Assistant/i })
        .getByText('已完成', { exact: true }).waitFor()
    }
    await page.reload()
    await verifyRetry()
    if (entry) {
      await openProgressEntry(page, teamId, failed.runId, '重试中', true)
    } else {
      await page.goto('/agents?filter=teams')
      const team = page.locator('article.team-entry').filter({ has: page.locator(`a[href*="teamId=${teamId}"]`) })
      await team.getByRole('button', { name: '任务记录', exact: true }).click()
      await team.locator('[data-team-run-row]').click()
      await team.getByRole('link', { name: '回到任务对话' }).click()
    }
    await verifyRetry()
    assert.equal(new URL(page.url()).searchParams.get('historyRunId'), failed.runId)
    await page.locator('textarea:visible').last().waitFor()
    if (!entry) await capture(page.locator('.run-card.is-running'), 'board-reentry-progress.png')
    console.log('Verified completed and retrying members after reload and re-entry.')
  }
  return async () => {
    const after = await read('')
    const retained = after.find(item => item.task.id === done.id).task
    for (const key of ['result', 'conversationId', 'updateTime']) assert.equal(retained[key], done[key])
    for (const [id, count] of [[done.id, 1], [failed.id, 2]]) {
      const events = await read(`/${id}/events`)
      assert.equal(events.filter(e => e.eventType === 'dispatched').length, count)
    }
  }
}

async function recoverInline(page, teamId, headers) {
  const partial = page.locator('.run-card.is-partial')
  const confirm = page.locator('.run-card:not(:has(.staffing))').getByRole('button', { name: '确认派发', exact: true })
  await partial.or(confirm).first().waitFor({ timeout: 900000 })
  if (await confirm.isVisible()) await confirm.click()
  await partial.waitFor({ timeout: 900000 })
  const read = async suffix => (await (await page.request.get(`/api/v1/teams/${teamId}/tasks${suffix}`, { headers })).json()).data
  const before = await read('')
  assert.equal(before.length, 2)
  const done = before.find(row => row.task.status === 'completed').task
  const failed = before.find(row => row.task.status === 'failed').task
  assert.match(done.result, /100/)
  const historyPage = await page.context().newPage()
  try {
    const teamOn = tab => tab.locator('article.team-entry').filter({ has: tab.locator(`a[href*="teamId=${teamId}"]`) })
    await page.goto('/agents?filter=teams')
    await historyPage.goto('/agents?filter=teams')
    const roster = teamOn(page)
    const history = teamOn(historyPage)
    await history.getByRole('button', { name: '任务记录', exact: true }).click()
    const link = team => team.locator(`[data-progress-link="${failed.runId}"]`)
    const action = team => team.getByRole('button', { name: /需要你处理.*乙/ })
    async function submit(tab, team, information) {
      await action(team).click({ timeout: 900000 })
      const form = team.getByRole('region', { name: '成员中断' })
      await form.getByRole('textbox').waitFor()
      assert.match(await form.innerText(), /材料/)
      if (information) await form.getByRole('textbox').fill(information)
      await capture(team, information ? 'board-inline-history.png' : 'board-inline-roster.png')
      const posted = tab.waitForResponse(res => res.url().endsWith('/recover') && res.request().method() === 'POST')
      await form.getByRole('button', { name: information ? '补充并重试' : '仅重试此任务' }).click()
      const response = await posted
      assert.ok(response.url().endsWith(`/tasks/${failed.id}/recover`))
      assert.equal((await response.json()).code, 200)
      assert.equal(response.request().postDataJSON().information, information)
      const replay = await tab.request.post(response.url(), { headers, data: response.request().postDataJSON() })
      assert.notEqual((await replay.json()).code, 200)
      await Promise.all([roster, history].map(surface => link(surface).getByText(/重试中.*乙/).waitFor({ timeout: 60000 })))
      assert.ok([page, historyPage].every(surface => new URL(surface.url()).pathname === '/agents'))
    }
    await submit(page, roster, '')
    console.log('Only the interrupted assignment was retried from the roster; both surfaces updated.')
    await submit(historyPage, history, '乙活动材料费确认为35元，请加上45元场地费核算。')
    await Promise.all([roster, history].map(surface => link(surface).getByText('已有结论').waitFor({ timeout: 900000 })))
    await capture(history, 'board-inline-finished.png')
    const retained = (await read('')).find(row => row.task.id === done.id).task
    for (const key of ['result', 'conversationId', 'updateTime']) assert.equal(retained[key], done[key])
    for (const [id, count] of [[done.id, 1], [failed.id, 3]]) {
      const events = await read(`/${id}/events`)
      assert.equal(events.filter(event => event.eventType === 'dispatched').length, count)
      assertDispatchTimeline(events, id === done.id ? ['dispatched', 'completed'] : [
        'dispatched', 'failed', 'retried:user', 'dispatched', 'failed', 'retried:user', 'dispatched', 'completed',
      ], id)
    }
    console.log('History supplied the missing amount; both open surfaces reached the conclusion without navigation.')
  } finally {
    await historyPage.close()
  }
}

async function verifyModelQueue(chat, teamId, headers, singleTimeout) {
  const read = async suffix => (await (await chat.request.get(`/api/v1/teams/${teamId}/tasks${suffix}`, { headers })).json()).data
  const rosterTab = await chat.context().newPage()
  const historyTab = await chat.context().newPage()
  try {
    const card = chat.locator('[data-run-card]').first()
    const runId = await card.getAttribute('data-run-card')
    const confirm = card.getByRole('button', { name: '确认派发', exact: true })
    const teamOn = tab => tab.locator('article.team-entry').filter({ has: tab.locator(`a[href*="teamId=${teamId}"]`) })
    await Promise.all([rosterTab, historyTab].map(tab => tab.goto('/agents?filter=teams')))
    const roster = teamOn(rosterTab)
    const history = teamOn(historyTab)
    await history.getByRole('button', { name: '任务记录', exact: true }).click()
    const queued = card.locator('[data-member-activity="queued"]').first()
    await queued.or(confirm).first().waitFor({ timeout: 360000 })
    if (await confirm.isVisible()) await confirm.click()
    await queued.waitFor({ timeout: 360000 })
    const surfaces = [card, roster, history]
    // Both workers can initially queue behind the lead. Record the identities actually
    // displayed on each surface, then match the timed-out worker against all three.
    const observed = await Promise.all(surfaces.map(async (surface, index) => {
      const row = surface.locator('[data-member-activity="queued"]').first()
      await row.waitFor({ timeout: 360000 })
      await capture(surface, `board-model-queued-${index}.png`)
      return surface.evaluateHandle(root => {
        const members = new Map()
        const collect = () => {
          for (const el of root.querySelectorAll('[data-member-activity="queued"]')) {
            if (el.textContent.includes('模型排队中') && el.textContent.includes('无需处理')) members.set(el.dataset.taskId, el.textContent)
          }
        }
        collect()
        const observer = new MutationObserver(collect)
        observer.observe(root, { childList: true, subtree: true, characterData: true })
        return { members, observer }
      })
    }))
    const automatic = card.locator('[data-member-activity="queued"]').filter({ hasText: '已重试 1 次' })
    await automatic.waitFor({ timeout: 360000 })
    const taskId = await automatic.getAttribute('data-task-id')
    const member = (await read(`/${taskId}`)).task.assigneeName
    assert.ok(member, 'The queued task must have a named assignee')
    for (const handle of observed) {
      const queueText = await handle.evaluate(({ members, observer }, id) => {
        observer.disconnect()
        return members.get(id)
      }, taskId)
      assert.ok(queueText?.includes(member), 'The timed-out employee must first appear by name in all three queues')
      await handle.dispose()
    }
    async function expectState(state, text, count, screenshot) {
      await Promise.all(surfaces.map(async (surface, index) => {
        const row = surface.locator(`[data-task-id="${taskId}"][data-member-activity="${state}"]`)
        await row.getByText(text, { exact: false }).waitFor({ timeout: 360000 })
        assert.ok((await row.innerText()).includes(member))
        assert.ok((await row.innerText()).includes(`已重试 ${count} 次`))
        assert.match(await row.innerText(), state === 'interrupted' ? /需要你处理/ : /无需处理/)
        await capture(surface, `board-model-${screenshot}-${index}.png`)
      }))
    }
    function checkDeadlines(events) {
      const attempts = events.filter(event => event.eventType === 'dispatched')
      const failures = events.filter(event => event.eventType === 'failed')
      for (const [i, failure] of failures.entries()) {
        assert.equal(failure.detail, 'MODEL_QUEUE_TIMEOUT')
        const elapsed = Date.parse(failure.createTime) - Date.parse(attempts[i].createTime)
        assert.ok(elapsed >= 119500 && elapsed <= 140000, `Expected a 120s model queue timeout, got ${elapsed}ms`)
        console.log('Queue timeout', taskId, i + 1, elapsed)
      }
    }
    await expectState('queued', '等待模型超时', 1, 'automatic')
    if (singleTimeout) {
      await Promise.all([roster, history].map(surface => surface.locator(`[data-progress-link="${runId}"]`)
        .getByText('已有结论').waitFor({ timeout: 900000 })))
      await card.locator('.is-completed').waitFor()
      const events = await read(`/${taskId}/events`)
      assertDispatchTimeline(events, ['dispatched', 'failed', 'retried:system', 'dispatched', 'completed'], taskId)
      checkDeadlines(events)
      const tasks = await read('')
      assert.equal(tasks.length, 2)
      const sibling = tasks.find(row => row.task.id !== taskId).task
      assertDispatchTimeline(await read(`/${sibling.id}/events`), ['dispatched', 'completed'], sibling.id)
      return taskId
    }
    await expectState('interrupted', '等待模型超时', 1, 'timeout')
    await card.locator('.is-partial').waitFor({ timeout: 900000 })
    const tasks = await read('')
    assert.equal(tasks.length, 2)
    const failed = tasks.find(row => row.task.id === taskId).task
    const sibling = tasks.find(row => row.task.id !== taskId).task
    assert.equal(failed.reason, 'MODEL_QUEUE_TIMEOUT')
    assert.equal(sibling.status, 'completed')
    const initialEvents = await read(`/${taskId}/events`)
    const beforeManual = ['dispatched', 'failed', 'retried:system', 'dispatched', 'failed']
    assertDispatchTimeline(initialEvents, beforeManual, taskId)
    checkDeadlines(initialEvents)
    await history.getByRole('button', { name: '需要你处理 · ' + failed.subject, exact: true }).click()
    const posted = historyTab.waitForResponse(r => r.url().endsWith(`/tasks/${taskId}/recover`) && r.request().method() === 'POST')
    await history.getByRole('button', { name: '仅重试此任务', exact: true }).click()
    const res = await posted
    assert.equal((await res.json()).code, 200)
    const replay = await historyTab.request.post(res.url(), { headers, data: res.request().postDataJSON() })
    assert.notEqual((await replay.json()).code, 200)
    await expectState('retrying', '等待模型超时', 2, 'retry')
    await Promise.all([roster, history].map(surface => surface.locator(`[data-progress-link="${runId}"]`)
      .getByText('已有结论').waitFor({ timeout: 900000 })))
    await card.locator('.is-completed').waitFor()
    assertDispatchTimeline(await read(`/${taskId}/events`), [...beforeManual, 'retried:user', 'dispatched', 'completed'], taskId)
    assertDispatchTimeline(await read(`/${sibling.id}/events`), ['dispatched', 'completed'], sibling.id)
    const retained = (await read('')).find(row => row.task.id === sibling.id).task
    for (const key of ['result', 'conversationId', 'updateTime']) assert.equal(retained[key], sibling[key])
  } finally {
    await Promise.all([rosterTab.close(), historyTab.close()])
  }
}

async function main() {
  const auth = JSON.parse(fs.readFileSync(process.env.MATECLAW_TEST_AUTH, 'utf8'))
  const base = process.env.MATECLAW_TEST_URL || 'http://localhost:5173'
  const browser = await chromium.launch({ channel: process.env.CHROME_CHANNEL || 'chrome' })
  try {
    const context = await browser.newContext({ baseURL: base, locale: 'zh-CN', viewport: { width: 1440, height: 1200 } })
    const page = await context.newPage()
    await context.addInitScript(({ auth, workspace }) => {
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
    const modelQueue = process.argv.includes('--model-queue')
    const inline = process.argv.includes('--inline')
    const entry = process.argv.includes('--entry')
    const reentry = entry || process.argv.includes('--reentry')
    const recovery = inline || reentry || process.argv.includes('--recovery')
    const staffingEntry = process.argv.includes('--staffing-entry')
    const staffing = staffingEntry || process.argv.includes('--staffing')
    const headers = {
      Authorization: 'Bearer ' + auth.token,
      'X-Workspace-Id': process.env.MATECLAW_TEST_WORKSPACE || '1',
    }
    await input.fill(modelQueue
      ? '董事会预算上限90元。请为通用助手分派甲活动预算核算（场地60元、材料40元），为推理分析师分派乙活动预算核算（场地45元、材料35元）。给两位成员的任务说明都写清完整背景：甲场地60元加材料40元，乙场地45元加材料35元，预算上限90元。每位成员只需报告自己负责的一项的总额与是否达标，不需要对方的信息；两人的独立任务均可立即完成。最终比较由负责人汇总。直接派发。排队超时由系统按规则恢复，负责人不要另建分工或代为重试。'
      : recovery
      ? '董事会预算上限90元，需在甲乙活动中选一项。立即分派两项独立任务：通用助手核算甲（场地60元、材料40元）；推理分析师核算乙（场地45元，材料费暂缺，必须等我提供，不得估算）。两项负责人已确定，请立即派发。请在乙任务指令中要求成员使用 team_tasks 的 blocker 评论报告缺少材料费并停止，等待我从进度卡补充。甲正常完成。最终请推荐唯一符合预算的活动。'
      : staffing
      ? '董事会需在两场活动中选择一场，预算上限90元。请建立两项独立分工：“核算甲活动”和“核算乙活动”。甲活动场地60元、材料40元；乙活动场地45元、材料35元。甲须由活动预算复核员核算，乙须由乙活动成本专员核算，这两个岗位都空缺。两位负责人均由我在进度卡选择，请保留缺口，把各自的费用数据写进岗位职责。派发前还需要我在卡片确认。核算完请推荐唯一符合预算的活动。'
      : '董事会需要在两场活动中选一场，上限为90元。请分派两项独立任务：请通用助手核算甲（场地60元、材料40元），请推理分析师核算乙（场地45元、材料35元），分别用一句话报告合计及是否达标。等两人完成后向董事会推荐唯一符合预算的活动。')
    await input.press('Enter')
    await page.locator('[data-team-run-toggle]').first().waitFor({ timeout: 360000 })
    console.log('Progress visible', await page.locator('[data-team-run-toggle]').first().innerText())
    const automaticallyCompleted = modelQueue
      ? await verifyModelQueue(page, teamId, headers, process.argv.includes('--single-timeout')) : null
    if (inline) await recoverInline(page, teamId, headers)
    const verifyRecovery = recovery && !inline ? await recoverFromCard(page, teamId, headers, reentry, entry) : null
    if (staffing) await staffBoard(page, teamId, headers, staffingEntry)
    if (!inline && !staffingEntry) await page.locator('.run-card.is-completed [data-team-run-outcome-preview]').waitFor({ timeout: 900000 })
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
      if (staffing) {
        const response = await page.request.get(`/api/v1/teams/${teamId}/tasks/${task.id}/events`, { headers })
        assert.equal(response.status(), 200)
        assertDispatchTimeline((await response.json()).data, ['dispatched', 'completed'], task.id)
      }
      assert.equal(Number(task.dispatchCount), task.id === automaticallyCompleted ? 2 : 1,
        'Dispatch count must match the exact number of attempts in the current budget')
    }
    assert.equal(await team.locator('[data-team-run-outcome] header span').innerText(), '综合结论')
    if (verifyRecovery) {
      await verifyRecovery()
      if (!entry) await capture(team, reentry ? 'board-reentry-history.png' : 'board-recovery-history.png')
    }
    if (entry) {
      await openProgressEntry(page, teamId, tasks[0].task.runId, '已有结论', true)
      assert.match(await page.locator('.run-card.is-completed [data-team-run-outcome]').innerText(), /80/)
    }
    if (modelQueue) await capture(team, 'board-model-conclusion.png')
    if (staffing) await capture(team, staffingEntry ? 'board-v11-conclusion.png' : 'board-staffing-history.png')
    console.log('Recovered from task history', teamId, conclusion, results)
  } finally {
    await browser.close()
  }
}
main().catch(error => { console.error(error); process.exitCode = 1 })
