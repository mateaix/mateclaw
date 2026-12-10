import { afterEach, expect, it, vi } from 'vitest'
import { fetchWikiImage, prepareWikiImageHtml, WikiImageLoader } from '../wikiImageAttachments'

const path = `/api/v1/wiki/knowledge-bases/7/raw/9/images/${'a'.repeat(64)}.png`
afterEach(() => { vi.restoreAllMocks(); vi.unstubAllGlobals() })

it('defers managed images before insertion while leaving ordinary images alone', () => {
  const html = prepareWikiImageHtml(`<img src="${path}" alt="figure"><img src="https://example.test/x.png">`)
  const root = document.createElement('div'); root.innerHTML = html
  expect(root.querySelector('img')?.getAttribute('src')).toBeNull()
  expect(root.querySelector('img')?.getAttribute('data-wiki-image-src')).toBe(path)
  expect(root.querySelectorAll('img')[1]?.getAttribute('src')).toBe('https://example.test/x.png')
})

it('uses authenticated fetch only for managed paths and revokes blobs on cleanup', async () => {
  vi.stubGlobal('IntersectionObserver', undefined)
  const create = vi.spyOn(URL, 'createObjectURL').mockReturnValue('blob:test-image')
  const revoke = vi.spyOn(URL, 'revokeObjectURL').mockImplementation(() => {})
  const fetch = vi.fn().mockResolvedValue(new Blob(['image'], { type: 'image/png' }))
  const loader = new WikiImageLoader(fetch)
  const root = document.createElement('div')
  root.innerHTML = prepareWikiImageHtml(`<img src="${path}"><img src="https://example.test/x.png">`)
  await loader.load(root, 'unavailable')
  expect(fetch).toHaveBeenCalledTimes(1)
  expect(fetch.mock.calls[0]?.[0]).toBe(path)
  expect(root.querySelector('img')?.getAttribute('src')).toBe('blob:test-image')
  expect(create).toHaveBeenCalledTimes(1)
  loader.clear()
  expect(revoke).toHaveBeenCalledWith('blob:test-image')
  expect(root.querySelector('img')?.getAttribute('src')).toBeNull()
})

it('ignores late responses after switching pages and marks failed loads', async () => {
  vi.stubGlobal('IntersectionObserver', undefined)
  const create = vi.spyOn(URL, 'createObjectURL').mockReturnValue('blob:stale')
  let resolve!: (value: Blob) => void
  const fetch = vi.fn().mockImplementation(() => new Promise<Blob>(done => { resolve = done }))
  const loader = new WikiImageLoader(fetch)
  const old = document.createElement('div'); old.innerHTML = prepareWikiImageHtml(`<img src="${path}">`)
  const loading = loader.load(old, 'unavailable')
  loader.clear()
  resolve(new Blob(['late']))
  await loading
  expect(create).not.toHaveBeenCalled()
  fetch.mockRejectedValue(new Error('403'))
  await loader.load(old, 'unavailable')
  expect(old.querySelector('img')?.dataset.wikiImageState).toBe('failed')
  expect(old.querySelector('img')?.title).toBe('unavailable')
})

 it('returns the Blob unwrapped by the shared HTTP interceptor', async () => {
  const { http } = await import('@/api/index')
  const adapter = http.defaults.adapter
  const blob = new Blob(['png'], { type: 'image/png' })
  try {
    http.defaults.adapter = async config => ({ data: blob, status: 200, statusText: 'OK', headers: {}, config })
    expect(await fetchWikiImage(path, new AbortController().signal)).toBe(blob)
  } finally { http.defaults.adapter = adapter }
})
