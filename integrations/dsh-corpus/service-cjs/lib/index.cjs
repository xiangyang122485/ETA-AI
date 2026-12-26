'use strict'
const { Service } = require('cordis')
const z = require('@deepseek-ai/schemastery')

class CorpusCounter extends Service {
  static inject = ['tools']
  static Config = z.object({ count: z.natural().default(2) })

  constructor(ctx, config) {
    super(ctx, 'corpusCounter')
    this.count = Number(config.count)
    ctx.tools.register({
      name: 'corpus_count',
      description: 'Increment and return the corpus counter',
      parameters: { by: { type: 'number', default: 1 } },
      execute: async (args) => {
        this.count += Number(args.by) || 1
        return { count: this.count }
      },
    })
  }
}

module.exports = CorpusCounter
