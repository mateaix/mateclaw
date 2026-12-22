import { describe, expect, it } from 'vitest'
import JSZip from 'jszip'
import { Workbook } from 'exceljs'
import { salesDraft, sample } from '../salesAnalysis'
import { parseSales, reportRequests, reportWorkbook } from '../salesReport'

describe('sales report', () => {
  it.each([true, false])('reconciles the sample in either language (%s)', (zh) => {
    const r = parseSales(salesDraft(sample(zh), zh))!
    expect(r.totals).toEqual([200, 220])
    expect(r.channels.map((c) => c.change)).toEqual([40, -20])
    expect(r.rate).toBe(0.1)
  })
  it('uses all periods for trends and the last two for the comparison', () => {
    const r = parseSales(
      salesDraft('渠道(万元)\t4月\t5月\t6月\n门店\t0.1\t0\t-0.3\n线上\t0.2\t0\t0.1', true),
    )!
    expect(r.totals).toEqual([0.3, 0, -0.2])
    expect(r.rate).toBeNull()
    expect(r.unit).toBe('万元')
  })
  it.each([
    '普通聊天',
    '渠道,A,B\nx,1,',
    '渠道,A,B\nx,1,2\n合计,1,2',
    '渠道,A,B\nx,1,2\nx,3,4',
    '渠道,A,B\nx,1,不详',
  ])('does not guess invalid data %s', (data) => {
    expect(parseSales(salesDraft(data, true))).toBeNull()
  })
  it('associates only completed sales turns with the source request', () => {
    const user = { role: 'user' as const, content: salesDraft(sample(true), true), conversationId: 'c' }
    const reply = { ...user, role: 'assistant' as const, content: 'answer' }
    expect([
      ...reportRequests([
        user,
        reply,
        { ...user, content: 'why?' },
        reply,
        user,
        { ...reply, status: 'failed' },
      ]).keys(),
    ]).toEqual([1])
  })
  it('round-trips numeric data and treats labels as text', async () => {
    const r = parseSales(salesDraft('渠道,4月,5月\n=SUM(A1),100,140\n门店,100,80', true))!
    const book = new Workbook()
    const bytes = await reportWorkbook(r, true, '<think>hidden</think>\n## 发现\n**结论** 销售增长了 10%。')
    const zip = await JSZip.loadAsync(bytes)
    expect(await zip.file('[Content_Types].xml')!.async('string')).toContain('drawingml.chart+xml')
    const bar = await zip.file('xl/charts/chart1.xml')!.async('string')
    const line = await zip.file('xl/charts/chart2.xml')!.async('string')
    expect(bar).toContain("'渠道明细'!$D$3:$D$4")
    expect(line).toContain("'渠道明细'!$B$5:$C$5")
    await book.xlsx.load(bytes)
    expect(book.worksheets[2].getCell('A4').value).toBe('结论 销售增长了 10%。')
    expect(book.worksheets[0].getCell('A21').value).toBe('结论 销售增长了 10%。')
    expect(await zip.file('xl/sharedStrings.xml')!.async('string')).not.toContain('hidden')
    expect(book.worksheets[0].getCell('D4').result).toBe(0.1)
    expect(book.worksheets[1].getRow(3).values).toEqual([
      undefined,
      '=SUM(A1)',
      100,
      140,
      { formula: 'C3-B3', result: 40 },
    ])
  })
  it('selects the actual conclusion under a numbered heading and handles zero base', async () => {
    const r = parseSales(salesDraft('渠道,1月,2月\n直营,0,30', true))!
    const book = new Workbook()
    await book.xlsx.load(
      await reportWorkbook(
        r,
        true,
        '复述目标并确认分析口径。\n## 六、结论（一句话）\n直营销售增加 30 万元。',
      ),
    )
    expect(book.worksheets[0].getCell('A21').value).toBe('直营销售增加 30 万元。')
    expect(book.worksheets[0].getCell('D4').result).toBe('n.a.')
  })
})
