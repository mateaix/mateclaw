import type { Message } from '@/types'
import { salesDraft } from './salesAnalysis'

const prefixes = [salesDraft('', true), salesDraft('', false)]
type Turn = Pick<Message, 'role' | 'content' | 'status' | 'conversationId'>

export function reportRequests(messages: Turn[]) {
  const reports = new Map<number, string>()
  let source: Turn | undefined
  messages.forEach((m, i) => {
    if (m.role === 'user') {
      source = prefixes.some((prefix) => m.content?.startsWith(prefix)) ? m : undefined
    } else if (source && m.role === 'assistant' && m.content?.trim()) {
      if (source.conversationId === m.conversationId && (!m.status || m.status === 'completed')) {
        reports.set(i, source.content)
      }
      source = undefined
    }
  })
  return reports
}

// Rebuild from the actual submitted table, never from model prose or a saved preview.
export function parseSales(request: string) {
  const prefix = prefixes.find((p) => request.startsWith(p))
  if (!prefix || request.length > 10240) return null
  const lines = request
    .slice(prefix.length)
    .trim()
    .split(/\r?\n/)
    .filter((line) => line.trim())
  const explicit = lines[0]?.match(/^(?:单位|unit)\s*[:：]\s*(.+)$/i)
  if (explicit) lines.shift()
  const header = lines.shift()
  if (!header || !lines.length || lines.length > 200) return null
  const separator = header.includes('\t') ? '\t' : header.includes(',') ? ',' : /\s+/
  const split = (line: string) => line.split(separator).map((cell) => cell.trim())
  const [label, ...periods] = split(header)
  const match = label.match(/^(?:渠道|channel)(?:\s*[（(]([^()（）]+)[）)])?$/i)
  if (
    !match ||
    periods.length < 2 ||
    periods.length > 29 ||
    periods.some((p) => !p) ||
    new Set(periods).size !== periods.length
  )
    return null
  const unit = explicit?.[1] || match[1] || ''
  const totals = periods.map(() => 0)
  const channels = []
  const names = new Set<string>()
  // Use fixed-point sums to avoid floating point noise and reject ambiguous cells.
  const scale = 10000
  for (const line of lines) {
    const [name, ...cells] = split(line)
    if (
      !name ||
      names.has(name) ||
      /^(合计|总计|小计|总额|全部|total|subtotal|grand total)$/i.test(name) ||
      cells.length !== periods.length
    )
      return null
    names.add(name)
    if (cells.some((v) => !/^[-+]?\d+(?:\.\d{1,4})?$/.test(v))) return null
    const values = cells.map((v) => Math.round(Number(v) * scale))
    for (const [i, v] of values.entries()) {
      totals[i] += v
      if (Math.abs(v) > 1e15 || Math.abs(totals[i]) > 1e15) return null
    }
    channels.push({
      name,
      values: values.map((v) => v / scale),
      change: (values.at(-1)! - values.at(-2)!) / scale,
    })
  }
  const previous = totals.at(-2)!
  const change = totals.at(-1)! - previous
  return {
    unit,
    periods,
    channels,
    totals: totals.map((v) => v / scale),
    change: change / scale,
    rate: previous > 0 ? change / previous : null,
  }
}

export type SalesReportData = NonNullable<ReturnType<typeof parseSales>>

export function analysisLines(answer: string) {
  const clean = answer
    .replace(/<think(?:ing)?>[\s\S]*?(?:<\/think(?:ing)?>|$)/gi, '')
    .replace(/[\u0000-\u0008\u000b\u000c\u000e-\u001f]/g, '')
  return clean
    .split(/\r?\n/)
    .map((line) => line.trim())
    .filter((line) => line && !/^(?:```|[| :\-=]+$)/.test(line))
    .map((line) => ({
      heading: /^#{1,6}\s/.test(line),
      text: line
        .replace(/^#{1,6}\s+|^>\s*|^[-*]\s+/g, '')
        .replace(/\*\*|`/g, '')
        .replace(/^\||\|$/g, '')
        .replace(/\s*\|\s*/g, '    ')
        .trim(),
    }))
    .filter((line) => line.text)
}

export async function reportWorkbook(r: SalesReportData, zh: boolean, answer = '') {
  const [{ Workbook }, { addReportCharts }] = await Promise.all([
    import('exceljs'),
    import('./salesWorkbookCharts'),
  ])
  const book = new Workbook()
  const overview = book.addWorksheet(zh ? '销售概览' : 'Overview')
  const detail = book.addWorksheet(zh ? '渠道明细' : 'Channels')
  const analysis = book.addWorksheet(zh ? 'AI 分析' : 'AI analysis')
  const unit = r.unit ? ' (' + r.unit + ')' : ''
  const title = (zh ? '销售分析报告' : 'Sales report') + unit + '     ' + r.periods.slice(-2).join(' – ')
  const delta = zh ? '净变化' : 'Change'
  const n = r.periods.length
  const total = r.channels.length + 3
  const last = n + 2
  const col = (i: number) => detail.getColumn(i).letter
  const number = '#,##0.00##;[Red]-#,##0.00##;0'
  const font = (bold = false, color = '203D3B', size = 10) => ({
    name: 'Helvetica Neue',
    bold,
    color: { argb: 'FF' + color },
    size,
  })
  const fill = (color: string) => ({
    type: 'pattern' as const,
    pattern: 'solid' as const,
    fgColor: { argb: 'FF' + color },
  })
  for (const [sheet, width] of [
    [overview, 4],
    [detail, last],
    [analysis, 1],
  ] as const) {
    sheet.views =
      sheet === detail
        ? [{ state: 'frozen', xSplit: 1, ySplit: 2, showGridLines: false }]
        : [{ showGridLines: false }]
    sheet.pageSetup = {
      orientation: 'landscape',
      fitToPage: true,
      fitToWidth: 1,
      fitToHeight: sheet === overview ? 1 : 0,
      horizontalCentered: true,
      margins: { top: 0.25, bottom: 0.25, left: 0.25, right: 0.25, header: 0.1, footer: 0.1 },
    }
    if (width > 1) sheet.mergeCells(1, 1, 1, width)
    const head = sheet.getCell('A1')
    head.value = sheet === overview ? title : sheet.name + unit
    head.font = font(true, 'FFFFFF', 14)
    head.fill = fill('164D47')
    head.alignment = { vertical: 'middle', indent: 1 }
    sheet.getRow(1).height = 34
    for (let i = 1; i <= width; i++)
      sheet.getColumn(i).width = sheet === overview ? 29 : sheet === analysis ? 114 : i === 1 ? 30 : 21
  }
  detail.pageSetup.printTitlesRow = '1:2'
  const rows = [...r.channels].sort((a, b) => Math.abs(b.change) - Math.abs(a.change))
  detail.addRow([zh ? '渠道' : 'Channel', ...r.periods, delta])
  rows.forEach((c, i) =>
    detail.addRow([
      c.name,
      ...c.values,
      { formula: `${col(n + 1)}${i + 3}-${col(n)}${i + 3}`, result: c.change },
    ]),
  )
  detail.addRow([
    zh ? '合计' : 'Total',
    ...[...r.totals, r.change].map((result, i) => ({
      formula: `SUM(${col(i + 2)}3:${col(i + 2)}${total - 1})`,
      result,
    })),
  ])
  detail.eachRow((row, i) => {
    if (i === 1) return
    row.height = 22
    row.eachCell((cell, j) => {
      cell.font = font(i === 2 || i === total)
      cell.fill = fill(i === total ? 'D8EEE8' : i === 2 ? 'E5F1EF' : i % 2 ? 'FFFFFF' : 'F4F8F8')
      cell.alignment = {
        horizontal: i === 2 ? 'center' : j === 1 ? 'left' : 'right',
        vertical: 'middle',
        shrinkToFit: true,
      }
      if (i > 2 && j > 1) cell.numFmt = number
    })
  })
  const link = (i: number, result: number) => ({ formula: `'${detail.name}'!${col(i)}${total}`, result })
  overview.getRow(2).height = 8
  overview.getRow(3).values = [
    ...r.periods.slice(-2).map((p) => p + (zh ? '销售额' : ' sales')),
    delta,
    zh ? '增长率' : 'Growth',
  ]
  overview.getRow(4).values = [
    link(n, r.totals[n - 2]),
    link(n + 1, r.totals[n - 1]),
    link(last, r.change),
    { formula: 'IF(A4>0,C4/A4,"n.a.")', result: r.rate ?? 'n.a.' },
  ]
  for (const i of [3, 4]) {
    const row = overview.getRow(i)
    row.height = i === 3 ? 24 : 32
    row.eachCell((cell, j) => {
      cell.fill = fill(['F1F5F5', 'E2F1ED', 'EFF4FA', 'E1F0EE'][j - 1])
      cell.font = font(i === 4, i === 3 ? '456461' : '104F48', i === 3 ? 10 : 15)
      cell.alignment = { horizontal: 'center', vertical: 'middle', shrinkToFit: true }
      if (i === 4) cell.numFmt = j === 4 ? '0.00%;[Red]-0.00%;0%' : number
    })
  }
  function band(row: number, start: number, end: number, text: string) {
    overview.mergeCells(row, start, row, end)
    const cell = overview.getCell(row, start)
    cell.value = text
    cell.fill = fill('E2F1ED')
    cell.font = font(true, '164D47')
    cell.alignment = { vertical: 'middle', indent: 1 }
    overview.getRow(row).height = 23
  }
  overview.getRow(5).height = 9
  band(
    6,
    1,
    2,
    (zh ? '渠道贡献' : 'Channel contribution') +
      unit +
      (rows.length > 10 ? (zh ? '  按变化幅度取前 10' : '  Top 10 by magnitude') : ''),
  )
  band(6, 3, 4, (zh ? '销售趋势' : 'Sales trend') + unit)
  for (let i = 7; i <= 18; i++) overview.getRow(i).height = 16
  band(20, 1, 4, zh ? 'AI 分析结论（基于导出时的数据）' : 'AI findings at export')
  const lines = analysisLines(answer)
  const paragraphs = lines.filter((l) => !l.heading && l.text.length >= 8)
  const marker =
    /^(?:[一二三四五六七八九十0-9]+[、.．)）]\s*)?(?:一句话结论|结论|核心结论|主要结论|摘要|summary|conclusion|key findings)/i
  const headingIndex = lines.findIndex((l) => marker.test(l.text) && (l.heading || l.text.length < 12))
  const conclusion =
    paragraphs.find((l) => marker.test(l.text) && l.text.length >= 12) ??
    (headingIndex >= 0
      ? lines.slice(headingIndex + 1).find((l) => !l.heading && !l.text.includes('    '))
      : undefined) ??
    paragraphs.find(
      (l) =>
        !l.text.includes('    ') &&
        /\d/.test(l.text) &&
        /增长|下降|环比|减少|增加|growth|decline/i.test(l.text),
    ) ??
    paragraphs.find((l) => !l.text.includes('    ')) ??
    lines[0]
  const summary = conclusion?.text ?? (zh ? '本轮没有可导出的分析正文。' : 'No analysis available.')
  overview.mergeCells('A21:D21')
  const note = overview.getCell('A21')
  note.value = Array.from(summary).length > 175 ? Array.from(summary).slice(0, 175).join('') + '…' : summary
  note.alignment = { wrapText: true, vertical: 'middle', indent: 1 }
  note.font = font()
  overview.getRow(21).height = 75
  overview.mergeCells('A22:D22')
  overview.getCell('A22').value = zh
    ? '完整回答见「AI 分析」工作表。'
    : 'See the AI analysis sheet for the full response.'
  overview.getCell('A22').font = font(false, '507470')
  overview.getRow(22).height = 19
  analysis.getCell('A2').value = zh
    ? '以下为本轮回答，修改明细后不会自动更新。'
    : 'This response reflects the original data and does not update after edits.'
  analysis.getCell('A2').font = font(false, '507470')
  analysis.getRow(2).height = 24
  for (const line of lines) {
    const chars = Array.from(line.text)
    for (let offset = 0; offset < chars.length; offset += 480) {
      const text = chars.slice(offset, offset + 480).join('')
      const row = analysis.addRow([text])
      const cell = row.getCell(1)
      cell.font = font(line.heading)
      cell.alignment = { wrapText: true, vertical: 'middle', indent: 1 }
      if (line.heading) cell.fill = fill('E2F1ED')
      const units = text.replace(/[^\x00-\x7F]/g, 'xx').length
      row.height = 10 + 17 * Math.ceil(units / 95)
    }
  }
  const top = rows.slice(0, 10)
  const ref = (column: string) => `'${detail.name}'!$${column}$3:$${column}$${top.length + 2}`
  const across = (row: number) => `'${detail.name}'!$B$${row}:$${col(n + 1)}$${row}`
  return addReportCharts(
    await book.xlsx.writeBuffer(),
    {
      labels: top.map((c) => c.name),
      values: top.map((c) => c.change),
      labelsRef: ref('A'),
      valuesRef: ref(col(last)),
    },
    { labels: r.periods, values: r.totals, labelsRef: across(2), valuesRef: across(total) },
  )
}
