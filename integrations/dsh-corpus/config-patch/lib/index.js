import z from '@deepseek-ai/schemastery'

export const name = 'corpus-config-patch'
export const Config = z.object({
  workspace: z.string().required(),
  maxDepth: z.natural().default(3),
  retries: z.natural().default(1),
  mode: z.string().default('standard'),
  enabled: z.boolean().default(true),
  tags: z.array(z.string()).default([]),
})
export const inject = ['tools', 'sessions', 'agents', 'skills', 'subagents']

export function apply(ctx, config) {
  const session = ctx.sessions.create({ id: 'corpus-session', meta: { plugin: 'corpus-config-patch' } })
  session.append('corpus/ready', { mode: config.mode })
  ctx.effect(() => () => session.close())
  ctx.agents.register({ id: 'corpus-agent', name: 'Corpus Agent' })
  ctx.skills.register({ name: 'corpus-skill', description: 'Corpus skill' })
  ctx.subagents.registerProvider({ name: 'corpus-provider', spawn: async () => ({ ok: true }) })
  ctx.tools.register({
    name: 'corpus_config',
    description: 'Return resolved plugin config and host adapter state',
    parameters: {},
    execute: async () => ({
      config,
      sessionId: session.id,
      sessionEvents: session.snapshot().events.length,
      agentCount: ctx.agents.list().length,
      skillCount: ctx.skills.list().length,
      providerCount: ctx.subagents.list().length,
      subagent: await ctx.subagents.spawn({ provider: 'corpus-provider' }),
    }),
  })
}
