import { createRequire } from 'node:module'
import { Context, FiberState, Service } from '@deepseek-ai/cordis'
import z from '@deepseek-ai/schemastery'
import {
  defineTool,
  isPlainJsonRecord,
  projectToolSchema,
  ToolNotFoundError,
  ToolsService,
  ToolRuntime,
} from '@deepseek-ai/dsh-tools'
import { AgentToolRegistry, NativeToolRegistry, DEFAULT_MAX_PARALLEL_TOOL_CALLS } from '@deepseek-ai/dsh-tools/pipeline'
import { HarnessError, errorMessage } from '@deepseek-ai/dsh-error'
import { brandString } from '@deepseek-ai/dsh-brand'
import { deepEqualJson, isJsonValue, snapshotJsonValue } from '@deepseek-ai/dsh-util-values'
import { Duration, canonicalClientTimeZone } from '@deepseek-ai/dsh-util-time'
import { SessionProjectionRegistry } from '@deepseek-ai/dsh-session-projection'
import { CommandRuntime, parseCommand } from '@deepseek-ai/dsh-commands'
import { WorkingDirectoryService } from '@deepseek-ai/dsh-working-directory'
import {
  AssistantOutputFold,
  ROOT_AGENT_NAME,
  SubagentError,
  assertSubagentMaxDepth,
  delegationDepthOf,
} from '@deepseek-ai/dsh-subagent'
import { UserQuestionError, isTimedAskUserQuestionSchema } from '@deepseek-ai/dsh-user-questions'
import { LlmService, LLM_FAILURE_CODES, createSystemMessage, extractTextContent } from '@deepseek-ai/dsh-llm'
import { createSystemMessage as createSystemMessageFromSubpath } from '@deepseek-ai/dsh-llm/message'
import {
  KNOWN_SESSION_EVENT_TYPES,
  SESSION_FORMAT_VERSION,
  SessionSeq,
  buildForkSeed,
  encodeSeqRanges,
} from '@deepseek-ai/dsh-session'
import { ImageVariantId, requestImageDimensions } from '@deepseek-ai/dsh-attachment'
import { BUNDLED_SKILL_RANK, SkillError } from '@deepseek-ai/dsh-skill'
import { PERSONA_PREFIX_SECTION } from '@deepseek-ai/dsh-system-prompt'

const require = createRequire(import.meta.url)

export const name = 'corpus-official-rc'
export const inject = ['tools', 'sessionProjections', 'commands', 'workingDirectory']

export function apply(ctx) {
  ctx.tools.register(defineTool({
    name: 'official_rc_probe',
    description: 'Exercise official DSH 0.4.0-rc.1 package surface under Eta sidecar compatibility',
    parameters: {},
    async execute() {
      const shape = z.object({
        mode: z.union([z.const('safe'), z.const('fast')]).default('safe'),
        retries: z.natural().min(0).max(5).default(2),
        tags: z.array(z.string()).default([]),
      })
      let invalidRetriesRejected = false
      let patternRejected = false
      try { shape({ mode: 'fast', retries: 9, tags: [] }) } catch { invalidRetriesRejected = true }
      try { z.string().pattern(/^[a-z]+$/)( 'ABC' ) } catch { patternRejected = true }

      const agentTools = new AgentToolRegistry()
      agentTools.register({ name: 'alpha', description: 'a', parameters: {}, execute: () => 1 })
      const moreTools = new NativeToolRegistry()
      moreTools.register({ name: 'beta', description: 'b', parameters: {}, execute: () => 2 })
      agentTools.include(moreTools)

      const session = ctx.sessions.create('official-rc-projection')
      const handle = ctx.sessionProjections.register({
        key: 'probe.count',
        stateVersion: 0,
        init: () => 0,
        apply: (state, event) => event.type === 'corpus/proj' ? state + 1 : state,
      })
      session.append('corpus/proj', { ok: true })
      session.append('corpus/proj', { ok: true })
      const projected = handle.stateOf(session)
      const reader = handle.readerFor(session)
      const awaited = await handle
      await handle.dispose()
      ctx.sessionProjections.unregister('probe.count')

      const offCommand = ctx.commands.register({
        name: 'probe-cmd',
        description: 'Probe command',
        handler: ({ rawInput }) => ({ kind: 'success', text: 'ran:' + rawInput }),
      })
      const commandResult = await ctx.commands.execute({ id: 'agent-probe' }, 'probe-cmd', ' hello ', {})
      const commandListed = ctx.commands.list({ id: 'agent-probe' }).some((item) => item.name === 'probe-cmd')
      offCommand()

      const cwdSession = ctx.sessions.create('official-rc-cwd')
      await ctx.workingDirectory.set({ session: cwdSession }, '/tmp/eta-official-rc')
      const cwdAfter = ctx.workingDirectory.get(cwdSession)

      let maxDepthCode = null
      try { assertSubagentMaxDepth({ delegationDepth: 2 }, 2) } catch (error) { maxDepthCode = error instanceof SubagentError ? error.code : 'wrong-error' }
      const fold = new AssistantOutputFold()
      fold.apply({ type: 'assistant/message', data: { text: 'done' } })

      const cjs = {
        error: require('@deepseek-ai/dsh-error').errorMessage(new (require('@deepseek-ai/dsh-error').HarnessError)('cjs-boom', 'CJS')),
        pipeline: typeof require('@deepseek-ai/dsh-tools/pipeline').AgentToolRegistry,
        schema: require('@deepseek-ai/schemastery').natural().max(2)(2),
        commands: typeof require('@deepseek-ai/dsh-commands').parseCommand,
        llmMessage: typeof require('@deepseek-ai/dsh-llm/message').createSystemMessage,
      }
      let cjsSchemaRejected = false
      try { require('@deepseek-ai/schemastery').natural().max(2)(5) } catch { cjsSchemaRejected = true }

      return {
        contextIs: Context.is(ctx),
        fiberActive: FiberState.ACTIVE,
        serviceClass: typeof Service,
        configAccepted: shape({ mode: 'fast', retries: 3, tags: ['a'] }),
        invalidRetriesRejected,
        patternRejected,
        toolNames: agentTools.getAll().map((tool) => tool.name),
        pipelineTypes: [typeof ToolsService, typeof ToolRuntime],
        defaultParallel: DEFAULT_MAX_PARALLEL_TOOL_CALLS,
        projected,
        reader: reader(),
        awaitedHandle: !!awaited && typeof awaited.stateOf === 'function',
        projectionCount: ctx.sessionProjections.list().filter((item) => item.key === 'probe.count').length,
        commandResult,
        commandListed,
        commandsAfterDispose: ctx.commands.list({ id: 'agent-probe' }).length,
        cwdAfter,
        cwdEvent: cwdSession.events.filter((event) => event.type === 'workspace-root/change').length,
        parsed: parseCommand('/plan do it'),
        rootAgentName: ROOT_AGENT_NAME,
        depth: delegationDepthOf({ delegationDepth: 2 }),
        subagentDepthProbes: [delegationDepthOf(undefined), delegationDepthOf({ meta: { delegationDepth: 1 } })],
        maxDepthCode,
        subagentErrorCode: new SubagentError('x', 'SUB_TEST').code,
        foldOutput: fold.text,
        timedSchema: isTimedAskUserQuestionSchema({ properties: { wait: {} } }),
        userQuestionCode: new UserQuestionError('x', 'Q_TEST').code,
        projectionClass: typeof SessionProjectionRegistry,
        commandsClass: typeof CommandRuntime,
        workdirClass: typeof WorkingDirectoryService,
        llm: {
          systemRole: createSystemMessage('sys').role,
          subpathRole: createSystemMessageFromSubpath('sys2').role,
          text: extractTextContent([{ type: 'text', text: 'a' }, { type: 'text', text: 'b' }], { separator: ', ' }),
          failureCodes: Object.keys(LLM_FAILURE_CODES).length,
          service: typeof LlmService,
        },
        session: {
          seq: SessionSeq(3),
          format: SESSION_FORMAT_VERSION,
          knownUserMessage: KNOWN_SESSION_EVENT_TYPES.has('user/message'),
          ranges: encodeSeqRanges([1, 2, 4]),
          forkSeed: buildForkSeed([], 2)[0].type,
        },
        attachment: { variant: ImageVariantId(), dims: requestImageDimensions(400, 200, 100, 20000) },
        skill: { rank: BUNDLED_SKILL_RANK, code: new SkillError('x', 'S_TEST').code },
        promptConstant: PERSONA_PREFIX_SECTION,
        errorCode: new HarnessError('boom', 'E_BOOM').code,
        errorText: errorMessage({ message: 'readable' }),
        brand: brandString('brand-value'),
        json: {
          plain: isPlainJsonRecord({ a: 1 }),
          equal: deepEqualJson({ a: [1] }, { a: [1] }),
          snapshot: snapshotJsonValue({ a: 1 }).a,
          isJson: isJsonValue({ a: [1, 'x'] }),
        },
        schema: {
          schemaAlias: typeof z.string().Schema === 'function',
          projectedName: projectToolSchema({ name: 'p', description: 'd', parameters: {} }).name,
          notFound: new ToolNotFoundError('missing').code,
          jsonTypes: z.array(z.string()).toJSONSchema().type,
        },
        time: { parts: Duration.fromMilliseconds(90061001).decompose(), zone: canonicalClientTimeZone('UTC') },
        cjs,
        cjsSchemaRejected,
      }
    },
  }))
}