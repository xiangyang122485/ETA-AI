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

export const name = 'corpus-tool-modern'
export const inject = ['tools']

class ModernCounter extends Service {
  constructor(ctx) {
    super(ctx, 'modernCounter')
    this.value = 41
  }
}

export function apply(ctx) {
  ctx.plugin(ModernCounter)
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
      }
    },
  })
}
