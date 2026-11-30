import { afterEach, expect, it, vi } from 'vitest'
import { http, skillApi } from '@/api'
afterEach(() => vi.restoreAllMocks())
it('scopes lock and suggestion decisions with exact Snowflake identifiers', async () => {
  const put = vi.spyOn(http, 'put').mockResolvedValue({} as never)
  const get = vi.spyOn(http, 'get').mockResolvedValue({} as never)
  const post = vi.spyOn(http, 'post').mockResolvedValue({} as never)
  expect(skillApi).toHaveProperty('setLocked')
  await skillApi.setLocked('9007199254740993', true)
  expect(put).toHaveBeenCalledWith('/skills/9007199254740993/lock', { locked: true })
  await skillApi.suggestions('9007199254740993')
  expect(get).toHaveBeenCalledWith('/skills/9007199254740993/suggestions')
  await skillApi.applySuggestion('9007199254740993', '9007199254740995')
  await skillApi.dismissSuggestion('9007199254740993', '9007199254740995')
  expect(post).toHaveBeenCalledWith('/skills/9007199254740993/suggestions/9007199254740995/apply')
  expect(post).toHaveBeenCalledWith('/skills/9007199254740993/suggestions/9007199254740995/dismiss')
})
