/**
 * dsh-eta-bridge — Eta MCP bridge for DeepSeek Harness.
 * Uses only standard fetch / AbortSignal so it runs on Node 18+ without extra dependencies.
 */

export const name = 'eta-bridge'
export const inject = ['tools']

const PLUGIN_VERSION = '1.0.0'
const DEFAULT_URL = 'http://127.0.0.1:8790/mcp'
const DEFAULT_TIMEOUT_MS = 300000
const MEDIA_TOOLS = { image: 'generate_image', video: 'generate_video', audio: 'generate_audio' }

let defineTool = (options) => options
try {
  const mod = await import('@deepseek-ai/dsh-tools')
  if (typeof mod?.defineTool === 'function') defineTool = mod.defineTool
} catch {
  // Running outside the host with peer packages unresolved: raw tool objects still work in tests.
}

function normalizeConfig(config = {}) {
  return {
    url: String(config.url || process.env.ETA_MCP_URL || DEFAULT_URL).trim(),
    token: String(config.token || process.env.ETA_MCP_TOKEN || '').trim(),
    timeoutMs: Math.max(5000, Number(config.timeoutMs) || DEFAULT_TIMEOUT_MS),
  }
}

function createClient(getConfig) {
  let sessionId = null
  let nextId = 1

  async function rawRequest(method, params, useSession = true) {
    const config = getConfig()
    if (!config.token) throw new Error('ETA_MCP_TOKEN_MISSING: set plugin config.token or ETA_MCP_TOKEN')
    const controller = new AbortController()
    const timer = setTimeout(() => controller.abort(), config.timeoutMs)
    try {
      const headers = {
        'Content-Type': 'application/json',
        'Authorization': `Bearer ${config.token}`,
      }
      if (useSession && sessionId) headers['Mcp-Session-Id'] = sessionId
      const response = await fetch(config.url, {
        method: 'POST',
        headers,
        body: JSON.stringify({ jsonrpc: '2.0', id: nextId++, method, params: params || {} }),
        signal: controller.signal,
      })
      const returnedSession = response.headers.get('mcp-session-id')
      if (returnedSession) sessionId = returnedSession
      const text = await response.text()
      let payload = null
      try { payload = text ? JSON.parse(text) : null } catch { /* handled below */ }
      if (!response.ok) {
        const message = payload?.error?.message || text || `HTTP ${response.status}`
        const error = new Error(`ETA_MCP_HTTP_${response.status}: ${message}`)
        error.status = response.status
        throw error
      }
      if (!payload) throw new Error('ETA_MCP_INVALID_RESPONSE: empty or non-JSON reply')
      if (payload.error) throw new Error(`ETA_MCP_ERROR ${payload.error.code ?? ''}: ${payload.error.message || 'unknown error'}`)
      return payload.result
    } catch (error) {
      if (error?.name === 'AbortError') throw new Error(`ETA_MCP_TIMEOUT: no reply within ${config.timeoutMs}ms`)
      throw error
    } finally {
      clearTimeout(timer)
    }
  }

  async function ensureSession() {
    if (sessionId) return
    await rawRequest('initialize', {
      protocolVersion: '2025-03-26',
      capabilities: {},
      clientInfo: { name: 'dsh-eta-bridge', version: PLUGIN_VERSION },
    }, false)
    if (!sessionId) throw new Error('ETA_MCP_NO_SESSION: server did not return Mcp-Session-Id')
  }

  async function request(method, params) {
    await ensureSession()
    try {
      return await rawRequest(method, params, true)
    } catch (error) {
      if (error?.status === 404) {
        sessionId = null
        await ensureSession()
        return await rawRequest(method, params, true)
      }
      throw error
    }
  }

  return {
    async listTools() {
      const result = await request('tools/list', {})
      return Array.isArray(result?.tools) ? result.tools : []
    },
    async callTool(toolName, args) {
      const result = await request('tools/call', { name: toolName, arguments: args || {} })
      const parts = Array.isArray(result?.content) ? result.content : []
      const text = parts.filter((part) => part?.type === 'text').map((part) => part.text).join('\n')
      let parsed = null
      try { parsed = text ? JSON.parse(text) : null } catch { /* keep plain text */ }
      return {
        isError: Boolean(result?.isError),
        text,
        data: parsed,
        content: parts,
      }
    },
  }
}

function compactArguments(args) {
  const out = {}
  if (args.prompt) out.prompt = args.prompt
  if (args.aspectRatio) out.aspect_ratio = args.aspectRatio
  if (args.resolution) out.resolution = args.resolution
  if (args.count != null) out.count = args.count
  if (args.duration != null) out.duration = args.duration
  if (args.voice != null) out.voice = args.voice
  if (args.speed != null) out.speed = args.speed
  return out
}

export function apply(ctx, config = {}) {
  const getConfig = () => normalizeConfig(typeof config === 'function' ? config() : config)
  const client = createClient(getConfig)

  const registerPrompt = (promptCtx) => {
    if (typeof promptCtx?.systemPrompt?.section !== 'function') return
    promptCtx.systemPrompt.section({
      name: 'eta-bridge',
      order: 230,
      text: 'Eta 手机桥接已加载：用 eta_generate_media 在手机上生成图片、视频或音频，用 eta_mcp_list 查看手机当前开放的能力，用 eta_mcp_call 调用其它 Eta MCP 工具。多模态结果保存在手机端；失败时读取返回的错误码并先检查手机端开关与配置，不要原样重复调用。',
    })
  }
  if (ctx?.systemPrompt && typeof ctx.systemPrompt.section === 'function') {
    registerPrompt(ctx)
  } else if (typeof ctx?.inject === 'function') {
    ctx.inject(['systemPrompt'], registerPrompt)
  }

  const tools = [
    defineTool({
      name: 'eta_mcp_list',
      description: 'List tools currently exposed by Eta MCP on the paired Android phone.',
      parameters: {},
      output: { schema: { type: 'object', additionalProperties: true } },
      async execute() {
        const list = await client.listTools()
        return {
          ok: true,
          count: list.length,
          tools: list.map((tool) => ({ name: tool.name, description: tool.description || '' })),
        }
      },
    }),
    defineTool({
      name: 'eta_generate_media',
      description: 'Generate images, video or audio on the paired Eta phone through its multimodal generation providers. Check Eta settings first: the matching provider must be enabled and the Eta MCP media tier must be allowed.',
      parameters: {
        kind: { type: 'string', enum: ['image', 'video', 'audio'], description: 'Media kind to generate.', required: true },
        prompt: { type: 'string', description: 'Prompt or text to synthesize.', required: true },
        aspectRatio: { type: 'string', description: 'Optional image/video aspect ratio, e.g. 16:9, 9:16, 1:1.' },
        resolution: { type: 'string', description: 'Optional resolution for image/video when the provider supports it.' },
        count: { type: 'integer', description: 'Image count, 1-4.' },
        duration: { type: 'integer', description: 'Video duration in seconds when supported.' },
        voice: { type: 'string', description: 'Audio voice name when supported.' },
        speed: { type: 'number', description: 'Audio speech speed, 0.5-2.0.' },
      },
      output: { schema: { type: 'object', additionalProperties: true } },
      timeoutMs: 300000,
      async execute(args, exec) {
        const kind = String(args?.kind || '').toLowerCase()
        const toolName = MEDIA_TOOLS[kind]
        if (!toolName) throw new Error('kind must be one of image, video, audio')
        if (!args?.prompt || !String(args.prompt).trim()) throw new Error('prompt is required')
        if (exec?.signal?.aborted) throw new Error('ETA_CALL_ABORTED')
        const result = await client.callTool(toolName, compactArguments(args))
        return { ok: !result.isError && result.data?.ok !== false, tool: toolName, ...result }
      },
    }),
    defineTool({
      name: 'eta_mcp_call',
      description: 'Invoke any tool exposed by the paired Eta MCP server. Use eta_mcp_list first to discover tool names and schemas.',
      parameters: {
        tool: { type: 'string', description: 'Exact Eta MCP tool name.', required: true },
        arguments: { type: 'object', description: 'Arguments object matching that tool schema.' },
      },
      output: { schema: { type: 'object', additionalProperties: true } },
      timeoutMs: 300000,
      async execute(args) {
        const toolName = String(args?.tool || '').trim()
        if (!toolName) throw new Error('tool is required')
        const result = await client.callTool(toolName, args?.arguments || {})
        return { ok: !result.isError && result.data?.ok !== false, tool: toolName, ...result }
      },
    }),
  ]

  const register = (toolCtx) => {
    for (const tool of tools) toolCtx.tools.register(tool)
  }
  if (ctx?.tools && typeof ctx.tools.register === 'function') {
    register(ctx)
  } else if (typeof ctx?.inject === 'function') {
    ctx.inject(['tools'], register)
  }
}

export const __test__ = { normalizeConfig, compactArguments, MEDIA_TOOLS }
