// Local acceptance fixture for test-board-dispatch.cjs --model-queue.
// Point the disposable workspace's OpenAI-compatible provider at http://127.0.0.1:18473/v1.
// Keep the application's default admission settings. No model output is synthesized.
const http = require('node:http')
const { setTimeout: delay } = require('node:timers/promises')

const upstream = new URL(process.env.MATECLAW_TEST_MODEL_URL || 'http://127.0.0.1:11434')
const releaseAfterMs = process.argv.includes('--single-timeout') ? 155000 : 255000
let heldWorker = false

http.createServer(async (req, res) => {
  try {
    const chunks = []
    for await (const chunk of req) chunks.push(chunk)
    const body = Buffer.concat(chunks)
    const messages = body.length ? JSON.parse(body).messages : []
    const hold = !heldWorker && messages?.some(message => message.role === 'user'
      && JSON.stringify(message.content).includes('[Assigned team task #'))
    const started = Date.now()
    if (hold) {
      heldWorker = true
      console.log('Holding one worker slot for', releaseAfterMs, 'ms')
    }
    const headers = { 'content-type': 'application/json' }
    if (req.headers.authorization) headers.authorization = req.headers.authorization
    const url = new URL(upstream)
    url.pathname = new URL(req.url, 'http://localhost').pathname
    const response = await fetch(url, { method: req.method, headers, body: body.length ? body : undefined })
    res.writeHead(response.status, { 'content-type': response.headers.get('content-type') || 'application/json' })
    res.flushHeaders()
    if (hold) {
      // Pace genuine SSE frames so the healthy worker keeps its provider slot
      // across two admission deadlines without triggering the stream idle timeout.
      const stream = await response.text()
      const boundaries = Array.from(stream.matchAll(/\r?\n\r?\n/g))
      if (boundaries.length < 2) throw new Error('Expected multiple worker SSE frames')
      const boundary = boundaries[Math.floor((boundaries.length - 1) / 2)]
      const split = boundary.index + boundary[0].length
      await delay(Math.max(0, started + 125000 - Date.now()))
      res.write(stream.slice(0, split))
      await delay(Math.max(0, started + releaseAfterMs - Date.now()))
      res.write(stream.slice(split))
    } else if (response.body) {
      for await (const chunk of response.body) res.write(chunk)
    }
    res.end()
  } catch (error) {
    if (!res.headersSent) res.writeHead(502)
    res.end()
    console.error(error.message)
  }
}).listen(Number(process.env.MATECLAW_TEST_PROXY_PORT || 18473), '127.0.0.1')
