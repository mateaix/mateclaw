import { expect, it } from 'vitest'
import { http, wikiApi } from '@/api'

it('requests fresh parsing for single and batch retries without losing IDs', async () => {
  const adapter = http.defaults.adapter
  const requests: unknown[] = []
  try {
    http.defaults.adapter = async config => {
      requests.push(config.data ? JSON.parse(config.data) : config.params)
      return { data: {}, status: 200, statusText: 'OK', headers: {}, config }
    }
    const ids = ['2133377289708429314']
    await wikiApi.reprocessRaw(1, 2)
    await wikiApi.batchReprocessRaw(1, { ids })
    await wikiApi.batchReprocessRaw(1, { status: 'failed' })
    expect(requests).toEqual([{ force: true }, { ids, force: true }, { status: 'failed', force: true }])
  } finally {
    http.defaults.adapter = adapter
  }
})
