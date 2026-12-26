import { defineTool } from '@deepseek-ai/dsh-tools'

export const name = 'corpus-tool-esm'
export const inject = ['tools']

export function apply(ctx) {
  const dispose = ctx.tools.register(defineTool({
    name: 'corpus_echo',
    description: 'Echo text from the ESM DSH corpus plugin',
    parameters: {
      text: { type: 'string', description: 'text to echo', required: true },
      count: { type: 'natural', description: 'repeat count', default: 1 },
    },
    output: {
      schema: { type: 'object', properties: { echoed: { type: 'string' } } },
      render: (_args, value) => [{ type: 'text', text: String(value.echoed) }],
    },
    async execute(args) {
      const count = Math.max(1, Math.min(3, Number(args.count) || 1))
      return { echoed: String(args.text).repeat(count) }
    },
  }))
  ctx.effect(() => dispose)
}
