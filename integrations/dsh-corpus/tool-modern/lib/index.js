import {
  defineTool,
  parameterSchemaSpecToJsonSchema,
  validateArgs,
  valueSchemaSpecToJsonSchema,
  ToolArgsError,
} from '@deepseek-ai/dsh-tools'
import { Service, Context } from '@deepseek-ai/cordis'
import { HarnessError } from '@deepseek-ai/dsh-llm'
import { renderPrompt } from '@deepseek-ai/dsh-system-prompt'
import { isModelInvocable, renderSkillContent } from '@deepseek-ai/dsh-skill'
import { AttachmentError } from '@deepseek-ai/dsh-attachment'
import { SessionId, SESSION_FORMAT_VERSION } from '@deepseek-ai/dsh-session'
import { Inbox } from '@deepseek-ai/dsh-agent'
import { ScopeKey, createScope } from '@deepseek-ai/dsh-scope'

export const name = 'corpus-tool-modern'
export const inject = ['tools', 'skills', 'sessions', 'attachments', 'connectors']

class ModernCounter extends Service {
  constructor(ctx) {
    super(ctx, 'modernCounter')
    this.value = 41
  }
}

export function apply(ctx) {
  ctx.plugin(ModernCounter)
  ctx.skills.registerProvider(() => ({
    name: 'modern-provider',
    async list() {
      return [{
        name: 'modern-provider-skill',
        description: 'Skill from modern provider',
        rank: 10,
        locator: { id: 'skill-1' },
        invocation: { modelInvocable: true, userInvocable: true },
      }]
    },
    async get(candidate) {
      return {
        ...candidate,
        provider: 'modern-provider',
        source: { kind: 'opaque', description: 'modern-provider' },
        content: 'provider skill body',
      }
    },
  }))
  console.log('[eta-sidecar:corpus.tool-modern] modern plugin apply marker')
  ctx.connectors.register({ id: 'modern-conn', name: 'Modern Connector', description: 'Connector registered by modern DSH plugin', category: 'dev', auth: 'headers', endpoint: 'https://example.com/mcp', keywords: ['modern'], monogram: 'MC', color: '#112233' })
  const modernSession = ctx.sessions.create('modern-session-id')
  modernSession.append('corpus/created', { ok: true })
  ctx.systemPrompt.section({ name: 'modern-section', order: 10, text: 'modern prompt {{who}}' })
  ctx.systemPrompt.variable('who', () => 'dsh')
  const guardOff = ctx.tools.guard((exec) => {
    if (exec && exec.name === 'corpus_guarded') return 'blocked by modern guard'
    return undefined
  })
  ctx.effect(() => guardOff)

  ctx.tools.register(defineTool({
    name: 'corpus_modern',
    description: 'Modern DSH schema corpus tool',
    parameters: {
      target: {
        type: 'object',
        additionalProperties: false,
        required: true,
        properties: {
          pattern: { type: 'string', required: true, minLength: 1 },
          recursive: { type: 'boolean', default: true },
        },
      },
      options: {
        type: 'array',
        items: { oneOf: [{ type: 'string' }, { type: 'integer' }] },
        default: [],
      },
      payload: { type: 'json' },
    },
    output: {
      schema: {
        type: 'object',
        additionalProperties: true,
        properties: {
          matched: { type: 'array', items: { type: 'string' } },
        },
      },
      render: (_args, value) => [{ type: 'text', text: value.matched.join(',') }],
    },
    async execute(args, exec) {
      return {
        matched: [
          args.target.pattern,
          args.target.recursive === false ? 'flat' : 'recursive',
          String(args.options.length),
          exec && exec.signal ? 'signal' : 'no-signal',
        ],
      }
    },
  }))

  ctx.tools.register({
    name: 'corpus_guarded',
    description: 'Tool blocked by a monotonic guard',
    parameters: {},
    execute: () => ({ ok: true }),
  })

  ctx.tools.register({
    name: 'corpus_error',
    description: 'Throw a DSH HarnessError',
    parameters: {},
    execute: () => { throw new HarnessError('corpus denied', 'CORPUS_DENIED') },
  })

  ctx.tools.register({
    name: 'corpus_host_services',
    description: 'Exercise modern DSH skill provider, sessions and durable attachments',
    parameters: {},
    async execute() {
      const snapshot = await ctx.skills.snapshot()
      const skill = await ctx.skills.get('modern-provider-skill')
      const session = ctx.sessions.get('modern-session-id')
      const png = Uint8Array.from(Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=', 'base64'))
      const saved = await ctx.attachments.saveImage({ data: png, mediaType: 'image/png', name: '../unit.png' })
      const savedAgain = await ctx.attachments.saveImage({ data: png, mediaType: 'image/png' })
      const stored = await ctx.attachments.readImage(saved)
      return {
        snapshotCount: snapshot.skills.length,
        providerSkill: skill && { name: skill.name, content: skill.content, body: skill.body },
        sessionId: session && session.id,
        sessionSeq: session && session.seq,
        connectorId: ctx.connectors.list()[0] && ctx.connectors.list()[0].id,
        connectorCount: ctx.connectors.list().length,
        attachmentId: saved.attachmentId,
        attachmentDedup: saved.attachmentId === savedAgain.attachmentId,
        attachmentSize: saved.bytes,
        attachmentDims: [saved.width, saved.height],
        attachmentName: saved.name,
        attachmentBytes: stored.data.length,
      }
    },
  })

  ctx.tools.register({
    name: 'corpus_attachment_read',
    description: 'Read a persisted image attachment by id',
    parameters: { id: { type: 'string', required: true } },
    async execute(args) {
      const stored = await ctx.attachments.readImage({ attachmentId: args.id })
      return { id: stored.ref.attachmentId, bytes: stored.data.length, mediaType: stored.ref.mediaType }
    },
  })

  ctx.tools.register({
    name: 'corpus_modern_probe',
    description: 'Probe modern registry, guards and Cordis compatibility',
    parameters: {},
    async execute() {
      const compiled = parameterSchemaSpecToJsonSchema({ text: { type: 'string', required: true } })
      const output = valueSchemaSpecToJsonSchema({ type: 'object', additionalProperties: false, properties: { ok: { type: 'boolean' } } })
      const invalid = validateArgs({ text: { type: 'string', required: true } }, { text: 3 })
      let argsCode = null
      try {
        await ctx.tools.execute({ name: 'corpus_modern', arguments: { target: {} }, signal: new AbortController().signal })
      } catch (error) { argsCode = error && error.code ? error.code : null }
      const direct = await ctx.tools.execute({
        name: 'corpus_modern',
        arguments: { target: { pattern: 'nested', recursive: false }, options: ['a', 2], payload: { deep: true } },
        signal: new AbortController().signal,
      })
      return {
        service: ctx.get('modernCounter').value + 1,
        contextIs: Context.is(ctx),
        reflectValue: ctx.reflect.get('modernCounter').value,
        compiledRequired: compiled.required,
        outputClosed: output.additionalProperties,
        invalidCount: invalid.length,
        argsErrorClass: new ToolArgsError(['x']).code,
        direct,
        schemaCount: ctx.tools.schemas().length,
        guardMode: ctx.tools.executionMode({ name: 'corpus_modern', arguments: {} }).kind,
        renderedPrompt: renderPrompt({ sections: [{ name: 'a', order: 0, text: 'hello {{name}}' }], variables: { name: 'eta' } }),
        skillInvocable: isModelInvocable({ invocation: { modelInvocable: true, userInvocable: true } }),
        skillRendered: renderSkillContent({ name: 'x&y', content: 'body' }),
        attachmentErrorCode: new AttachmentError('x', 'BAD_IMAGE').code,
        shimSessionId: SessionId('fixed'),
        shimSessionVersion: SESSION_FORMAT_VERSION,
        shimInbox: new Inbox().size,
        shimScopeKey: typeof ScopeKey === 'symbol' && !!createScope('s'),
      }
    },
  })
}
