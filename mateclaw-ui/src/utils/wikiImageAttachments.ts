import { http } from '@/api/index'

const managedImage = /^\/api\/v1\/wiki\/knowledge-bases\/[1-9]\d*\/raw\/[1-9]\d*\/images\/[a-f0-9]{64}\.png$/

/** Prevent unauthenticated browser requests before the authenticated loader runs. */
export function prepareWikiImageHtml(html: string): string {
  const template = document.createElement('template')
  template.innerHTML = html
  template.content.querySelectorAll<HTMLImageElement>('img').forEach(image => {
    const source = image.getAttribute('src') || ''
    if (!source.startsWith('/api/v1/wiki/knowledge-bases/') || !source.includes('/images/')) return
    image.removeAttribute('src')
    if (managedImage.test(source)) image.dataset.wikiImageSrc = source
    else image.dataset.wikiImageState = 'failed'
  })
  return template.innerHTML
}

export async function fetchWikiImage(path: string, signal: AbortSignal): Promise<Blob> {
  return http.get<Blob, Blob>(path.slice('/api/v1'.length), { responseType: 'blob', signal })
}

export class WikiImageLoader {
  private controller?: AbortController
  private observer?: IntersectionObserver
  private generation = 0
  private blobs = new Map<HTMLImageElement, string>()

  constructor(private fetchImage: (path: string, signal: AbortSignal) => Promise<Blob>) {}

  async load(root: HTMLElement, failure: string, loaded?: () => void): Promise<void> {
    this.clear()
    const generation = this.generation
    const controller = this.controller = new AbortController()
    const fetch = async (image: HTMLImageElement) => {
      const path = image.dataset.wikiImageSrc || ''
      if (!managedImage.test(path)) return
      image.dataset.wikiImageState = 'loading'
      try {
        const data = await this.fetchImage(path, controller.signal)
        if (generation !== this.generation || controller.signal.aborted) return
        if (data.type && data.type !== 'image/png') throw new Error('Unexpected image response')
        const url = URL.createObjectURL(data)
        this.blobs.set(image, url)
        image.src = url
        image.loading = 'lazy'
        image.dataset.wikiImageState = 'loaded'
        loaded?.()
      } catch {
        if (generation !== this.generation || controller.signal.aborted) return
        image.dataset.wikiImageState = 'failed'
        image.title = failure
        image.alt = `${image.alt || ''} (${failure})`
      }
    }
    const images = Array.from(root.querySelectorAll<HTMLImageElement>('img[data-wiki-image-src]'))
    if (typeof IntersectionObserver === 'undefined') {
      await Promise.all(images.map(fetch))
      return
    }
    this.observer = new IntersectionObserver(entries => {
      for (const entry of entries) {
        if (!entry.isIntersecting || generation !== this.generation) continue
        this.observer?.unobserve(entry.target)
        void fetch(entry.target as HTMLImageElement)
      }
    }, { rootMargin: '200px' })
    images.forEach(image => this.observer?.observe(image))
  }

  clear(): void {
    this.generation++
    this.controller?.abort()
    this.observer?.disconnect()
    this.observer = undefined
    for (const [image, url] of this.blobs) {
      image.removeAttribute('src')
      URL.revokeObjectURL(url)
    }
    this.blobs.clear()
  }
}
