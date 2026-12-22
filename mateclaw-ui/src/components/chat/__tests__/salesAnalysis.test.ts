import { describe, expect, it } from 'vitest'
import { Workbook } from 'exceljs'
import { salesDraft, sample, readSalesSheet, allowSales } from '../salesAnalysis'

describe('sales workbench', () => {
  it('keeps preview answers out of requests', () => {
    const draft = salesDraft(sample(true), true)
    expect(draft).toContain('140')
    expect(draft).not.toMatch(/220|10%/)
    expect(salesDraft('real data', false)).not.toContain('140')
  })
  it('protects drafts and restricted conversations', () => {
    expect(allowSales(false, false, '', 0)).toBe(true)
    expect(allowSales(true, false, '', 0)).toBe(false)
    expect(allowSales(false, true, '', 0)).toBe(false)
    expect(allowSales(false, false, 'draft', 0)).toBe(false)
    expect(allowSales(false, false, '', 1)).toBe(false)
  })
  it('imports an actual worksheet and rejects ambiguous workbooks', async () => {
    const book = new Workbook()
    book.addWorksheet('Sales').addRows([
      ['Channel', 'April', 'May'],
      ['Store', 100, 80],
    ])
    expect(await readSalesSheet(await book.xlsx.writeBuffer())).toContain('Store\t100\t80')
    book.addWorksheet('Other')
    await expect(readSalesSheet(await book.xlsx.writeBuffer())).rejects.toThrow()
  })
})
