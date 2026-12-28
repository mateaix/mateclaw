// Local acceptance fixture for test-board-dispatch.cjs --model-queue.
// Point the disposable workspace's OpenAI-compatible provider at http://127.0.0.1:18473/v1.
// Keep the application's default admission settings. No model output is synthesized.
const http = require('node:http')
const { setTimeout: delay } = require('node:timers/promises')

const upstream = new URL(process.env.MATECLAW_TEST_MODEL_URL || 'http://127.0.0.1:11434')
let heldWorker = false

http.createServer(async (req, res) => {
  try {
    const chunks = []
    for await (const chunk of req) chunks.push(chunk)
    const body = Buffer.concat(chunks)
    const messages = body.length ? JSON.parse(body).messages : []
    const hold = !heldWorker && messages?.some(message => message.role === 'user'
      && JSON.stringify(message.content).includes('[Assigned team task #'))
    const releaseAt = Date.now() + 128000
    if (hold) {
      heldWorker = true
      console.log('Holding one worker request beyond the default 120-second admission limit')
    }
    const headers = { 'content-type': 'application/json' }
    if (req.headers.authorization) headers.authorization = req.headers.authorization
    const url = new URL(upstream)
    url.pathname = new URL(req.url, 'http://localhost').pathname
    const response = await fetch(url, { method: req.method, headers, body: body.length ? body : undefined })
    res.writeHead(response.status, { 'content-type': response.headers.get('content-type') || 'application/json' })
    res.flushHeaders()
    if (hold) await delay(Math.max(0, releaseAt - Date.now()))
    if (response.body) for await (const chunk of response.body) res.write(chunk)
    res.end()
  } catch (error) {
    if (!res.headersSent) res.writeHead(502)
    res.end()
    console.error(error.message)
  }
}).listen(18473, '127.0.0.1')
