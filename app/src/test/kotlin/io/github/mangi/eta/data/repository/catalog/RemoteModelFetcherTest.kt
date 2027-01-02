package io.github.mangi.eta.data.repository.catalog

import io.github.mangi.eta.data.model.Model
import io.github.mangi.eta.data.model.ModelSource
import io.github.mangi.eta.data.model.OpenAiCompatibleProviderSetting
import io.github.mangi.eta.data.model.ProviderSourceTypes
import io.github.mangi.eta.data.model.ReasoningEffort
import io.github.mangi.eta.data.provider.OfficialModelCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

class RemoteModelFetcherTest {
    @Test
    fun grokNativeCatalogUsesInferenceModelIdsAndExcludesHiddenOrUnsupportedRoutes() {
        var skipped = 0
        val models = RemoteModelFetcher.parseGrokModels(
            """{"data":[
              {"id":"display-key","model":"actual-model","name":"显示名称","context_window":131072,
               "baseUrl":"https://untrusted.example","apiKey":"secret","extraHeaders":{"Authorization":"secret"}},
              {"modelId":"second-model","api_backend":"responses"},
              {"_meta":{"model":"meta-model","contextWindow":256000}},
              {"id":"hidden-top","hidden":true},
              {"id":"hidden-meta","_meta":{"hidden":true}},
              {"id":"chat-model","apiBackend":"chat_completions"},
              {"id":"messages-model","api_backend":"messages"}
            ]}"""
        ) { skipped = it }
        assertEquals(listOf("actual-model", "second-model", "meta-model"), models.map { it.modelId })
        assertEquals("显示名称", models.first().displayName)
        assertEquals(256000, models.last().contextWindow)
        assertEquals(2, skipped)
        assertTrue(models.all { it.customHeaders.isEmpty() && it.customBody.isEmpty() })
    }

    @Test
    fun grokCatalogUsesResponsesAndDistinguishesIncompatibleFromEmpty() {
        val models = RemoteModelFetcher.parseGrokModels(
            """{"object":"list","data":[
              {"id":"grok-build","object":"model","owned_by":"xai","context_length":131072},
              {"id":"grok-explicit-responses","apiBackend":"responses"},
              {"id":"grok-default","api_backend":null}
            ]}"""
        )
        assertEquals(3, models.size)
        for (backend in listOf("chat_completions", "messages", "unknown")) {
            val error = assertThrows(IllegalArgumentException::class.java) {
                RemoteModelFetcher.parseGrokModels("""{"data":[{"id":"model","apiBackend":"$backend"}]}""")
            }
            assertTrue(error.message.orEmpty().contains("当前订阅连接"))
        }
        assertTrue(RemoteModelFetcher.parseGrokModels("""{"data":[]}""").isEmpty())
        assertTrue(RemoteModelFetcher.parseGrokModels("""{"data":[{"id":"hidden","hidden":true}]}""").isEmpty())
        assertTrue(runCatching { RemoteModelFetcher.parseGrokModels("""{"models":[]}""") }.isFailure)
    }

    @Test
    fun grokCatalogDoesNotInterpretMalformedProtocolDeclarationsAsDefaults() {
        for (backend in listOf("42", "true", "{}", "[]", "[\"responses\"]")) {
            assertThrows(IllegalArgumentException::class.java) {
                RemoteModelFetcher.parseGrokModels("""{"data":[{"id":"model","api_backend":$backend}]}""")
            }
        }
    }

    @Test
    fun grokReasoningMenusUseAdvertisedLevelsAndDefaultsWithoutGuessing() {
        val models = RemoteModelFetcher.parseGrokModels(
            """{"data":[
              {"id":"public-model","capabilities":{"reasoning_effort":["low","high","xhigh"],"default_reasoning_effort":"high"}},
              {"id":"explicit-model","reasoningEfforts":[{"value":"none"},{"value":"high","default":true},"quantum"],
               "capabilities":{"reasoning_effort":["low"],"default_reasoning_effort":"low"}},
              {"id":"unknown-default","capabilities":{"reasoning_effort":["low","high"],"default_reasoning_effort":"medium"}},
              {"id":"legacy-flag","supportsReasoningEffort":true},
              {"id":"plain"}
            ]}"""
        ).associateBy { it.modelId }
        val public = models.getValue("public-model").reasoningCapabilities!!
        assertEquals(listOf(ReasoningEffort.LOW, ReasoningEffort.HIGH, ReasoningEffort.XHIGH), public.supportedEfforts)
        assertEquals(ReasoningEffort.HIGH, public.defaultEffort)
        assertTrue(public.mandatory)
        val explicit = models.getValue("explicit-model").reasoningCapabilities!!
        assertEquals(listOf(ReasoningEffort.HIGH), explicit.supportedEfforts)
        assertEquals(ReasoningEffort.HIGH, explicit.defaultEffort)
        assertTrue(explicit.canDisable)
        assertFalse(explicit.mandatory)
        assertEquals(null, models.getValue("unknown-default").reasoningCapabilities!!.defaultEffort)
        assertEquals(listOf(ReasoningEffort.DEFAULT), models.getValue("legacy-flag").reasoningCapabilities!!.selectableEfforts)
        assertEquals(null, models.getValue("plain").reasoningCapabilities)
    }

    @Test
    fun codexCatalogUsesRemoteVisibilityCapabilitiesAndPriorityWithoutPresetEnrichment() {
        val models = RemoteModelFetcher.parseCodexModels("""{"models":[
          {"slug":"gpt-6-astra","display_name":"远端 Astra","visibility":"list","priority":20,
           "input_modalities":["text"],"context_window":128000,
           "supported_reasoning_levels":[{"effort":"none"},{"effort":"low"}],"default_reasoning_level":"none"},
          {"slug":"gpt-6.1-sol","display_name":"远端 Sol","visibility":"list","priority":1,
           "max_context_window":200000,"supported_in_api":false,
           "supported_reasoning_levels":[{"effort":"high"},{"effort":"future-effort"}],"default_reasoning_level":"high"},
          {"slug":"hidden","visibility":"hide"},
          {"slug":"unlisted","visibility":"none"}
        ]}""")
        assertEquals(listOf("gpt-6.1-sol", "gpt-6-astra"), models.map { it.modelId })
        assertEquals(listOf("远端 Sol", "远端 Astra"), models.map { it.displayName })
        assertEquals(200000, models.first().contextWindow)
        assertEquals(128000, models.last().contextWindow)
        assertFalse(models.last().supportsVision)
        assertEquals(listOf(ReasoningEffort.HIGH), models.first().reasoningCapabilities!!.supportedEfforts)
        assertTrue(models.last().reasoningCapabilities!!.canDisable)
        assertTrue(models.all { it.source == ModelSource.REMOTE })
        assertTrue(RemoteModelFetcher.parseCodexModels("""{"models":[]}""").isEmpty())
        for (invalid in listOf("""{"models":[{}]}""", """{"models":[{"slug":"model","visibility":"unknown"}]}""")) {
            assertTrue(runCatching { RemoteModelFetcher.parseCodexModels(invalid) }.isFailure)
        }
    }

    @Test
    fun kiloCatalogKeepsOnlyFreeModels() {
        val models = RemoteModelFetcher.parseKiloFreeModels(
            """{"data":[
              {"id":"kilo-auto/free","name":"Kilo Auto (free)","context_length":256000,
               "architecture":{"input_modalities":["text"],"output_modalities":["text"]},
               "isFree":true,"tools":true,"reasoning":true},
              {"id":"vendor/paid-model","context_length":128000,"isFree":false},
              {"id":"vendor/no-flag","context_length":128000}
            ]}"""
        )

        val model = models.single()
        assertEquals("kilo-auto/free", model.modelId)
        assertEquals("Kilo Auto (free)", model.displayName)
        assertEquals("kilo", model.ownedBy)
        assertEquals(256000, model.contextWindow)
        assertTrue(model.supportsTools)
        assertTrue(model.supportsReasoning)
        assertEquals(ModelSource.REMOTE, model.source)
        assertTrue(RemoteModelFetcher.parseKiloFreeModels("""{"data":[]}""").isEmpty())
        assertTrue(runCatching { RemoteModelFetcher.parseKiloFreeModels("""{"models":[]}""") }.isFailure)
    }

    @Test
    fun kiloFreeModelsAreEnrichedFromOfficialCatalog() {
        val provider = OpenAiCompatibleProviderSetting(
            id = "builtin-kilo",
            name = "Kilo",
            baseUrl = "https://ai-gateway.kilo.ai/api/v1",
            sourceType = ProviderSourceTypes.KILO,
        )

        val models = OfficialModelCatalog.enrich(
            provider = provider,
            models = RemoteModelFetcher.parseKiloFreeModels(
                """{"data":[{"id":"dots-studio/dots-3-note-preview:free","isFree":true}]}"""
            )
        )

        val model = models.single()
        assertEquals("dots-studio/dots-3-note-preview:free", model.modelId)
        assertTrue(model.displayName != model.modelId)
        assertEquals(512_000, model.contextWindow)
        assertTrue(model.supportsVision)
    }

    @Test
    fun pollinationsCatalogUsesStandardOpenAiListing() {
        val provider = OpenAiCompatibleProviderSetting(
            id = "builtin-pollinations",
            name = "Pollinations",
            baseUrl = "https://text.pollinations.ai/openai",
            sourceType = ProviderSourceTypes.POLLINATIONS,
        )

        val model = OfficialModelCatalog.enrich(
            provider,
            RemoteModelFetcher.parseOpenAiModels(
                """{"object":"list","data":[{"id":"openai-fast","owned_by":"ovh"}]}"""
            ),
        ).single()

        assertEquals("openai-fast", model.modelId)
        assertEquals("GPT-OSS 20B", model.displayName)
        assertEquals(131_072, model.contextWindow)
        assertTrue(model.supportsTools)
        assertTrue(model.supportsReasoning)
    }

    @Test
    fun invalidCatalogAndServerErrorsAreNotReportedAsSuccessfulEmptyLists() {
        val parsers = listOf<(String) -> List<Model>>(
            RemoteModelFetcher::parseOpenAiModels,
            RemoteModelFetcher::parseCodexModels,
            RemoteModelFetcher::parseAnthropicModels,
        )
        parsers.forEach { parse ->
            listOf("{}", "[]", """{"error":{"message":"fixture-error"}}""").forEach { body ->
                assertTrue(runCatching { parse(body) }.isFailure)
            }
        }
        assertTrue(RemoteModelFetcher.parseOpenAiModels("""{"data":[]}""").isEmpty())
    }

    @Test
    fun parsesOpenAiCompatibleModelsFromExplicitMetadata() {
        val models = RemoteModelFetcher.parseOpenAiModels(
            """
            {
              "object":"list",
              "data":[
                {
                  "id":"gpt-5.5",
                  "owned_by":"openai",
                  "input_modalities":["text","image"],
                  "tool_call":true,
                  "reasoning":true,
                  "context_window":400000
                },
                {
                  "id":"qwen3.7-plus",
                  "display_name":"Qwen 3.7 Plus",
                  "vision":true
                }
              ]
            }
            """.trimIndent()
        )

        assertEquals(listOf("gpt-5.5", "qwen3.7-plus"), models.map { it.modelId })
        assertTrue(models.first().supportsVision)
        assertTrue(models.first().supportsTools)
        assertTrue(models.first().supportsReasoning)
        assertEquals(400000, models.first().contextWindow)
        assertEquals("Qwen 3.7 Plus", models.last().displayName)
        assertTrue(models.all { it.source == ModelSource.REMOTE })
    }

    @Test
    fun enrichesKnownModelsFromOfficialCatalog() {
        val provider = OpenAiCompatibleProviderSetting(
            id = "p1",
            name = "Bailian",
            baseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1",
            sourceType = ProviderSourceTypes.BAILIAN,
        )

        val models = OfficialModelCatalog.enrich(
            provider = provider,
            models = RemoteModelFetcher.parseOpenAiModels(
                """{"data":[{"id":"qwen4-max"},{"id":"deepseek-v4.1-flash-1214"}]}"""
            )
        )

        val byId = models.associateBy { it.modelId }
        assertTrue(byId.getValue("qwen4-max").supportsVision)
        assertTrue(byId.getValue("deepseek-v4.1-flash-1214").supportsVision)
        assertTrue(byId.getValue("deepseek-v4.1-flash-1214").supportsTools)
        assertEquals("Qwen4 Max", byId.getValue("qwen4-max").displayName)
    }

    @Test
    fun enrichesMimoMiniMaxAndStepfunFromOfficialCatalog() {
        val mimoModels = OfficialModelCatalog.enrich(
            provider = OpenAiCompatibleProviderSetting(
                id = "mimo",
                name = "MiMo",
                baseUrl = "https://api.xiaomimimo.com/v1",
                sourceType = ProviderSourceTypes.MIMO,
            ),
            models = RemoteModelFetcher.parseOpenAiModels("""{"data":[{"id":"mimo-v2.6-flash"},{"id":"mimo-v2.6-pro"}]}""")
        ).associateBy { it.modelId }
        assertTrue(mimoModels.getValue("mimo-v2.6-flash").supportsVision)
        assertEquals(1_000_000, mimoModels.getValue("mimo-v2.6-pro").contextWindow)

        val minimaxModels = OfficialModelCatalog.enrich(
            provider = OpenAiCompatibleProviderSetting(
                id = "minimax",
                name = "MiniMax",
                baseUrl = "https://api.minimaxi.com/v1",
                sourceType = ProviderSourceTypes.MINIMAX,
            ),
            models = RemoteModelFetcher.parseOpenAiModels("""{"data":[{"id":"MiniMax-M4"},{"id":"MiniMax-M3.1-Flash"}]}""")
        ).associateBy { it.modelId }
        assertTrue(minimaxModels.getValue("MiniMax-M4").supportsVision)
        assertEquals(1_000_000, minimaxModels.getValue("MiniMax-M4").contextWindow)
        assertTrue(minimaxModels.getValue("MiniMax-M3.1-Flash").supportsVision)

        val stepfunModels = OfficialModelCatalog.enrich(
            provider = OpenAiCompatibleProviderSetting(
                id = "stepfun",
                name = "StepFun",
                baseUrl = "https://api.stepfun.com/v1",
                sourceType = ProviderSourceTypes.STEPFUN,
            ),
            models = RemoteModelFetcher.parseOpenAiModels("""{"data":[{"id":"step-5-preview"}]}""")
        ).associateBy { it.modelId }
        assertTrue(stepfunModels.getValue("step-5-preview").supportsVision)
        assertEquals(1, stepfunModels.size)
    }

    @Test
    fun keepsExplicitRemoteCapabilitiesAheadOfOfficialCatalog() {
        val provider = OpenAiCompatibleProviderSetting(
            id = "p1",
            name = "Bailian",
            baseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1",
            sourceType = ProviderSourceTypes.BAILIAN,
        )

        val models = OfficialModelCatalog.enrich(
            provider = provider,
            models = RemoteModelFetcher.parseOpenAiModels(
                """
                {
                  "data":[
                    {
                      "id":"qwen3.7-plus",
                      "input_modalities":["text"],
                      "vision":false,
                      "tool_call":false,
                      "reasoning":false
                    }
                  ]
                }
                """.trimIndent()
            )
        )

        val model = models.single()
        assertEquals(listOf("text"), model.inputModalities)
        assertFalse(model.supportsVision)
        assertFalse(model.supportsTools)
        assertFalse(model.supportsReasoning)
    }

    @Test
    fun leavesMissingStandardModelMetadataAvailableForCatalogEnrichment() {
        val parsed = RemoteModelFetcher.parseOpenAiModels(
            """{"data":[{"id":"qwen4-max","owned_by":"qwen"}]}"""
        ).single()

        assertTrue(parsed.inputModalities.isEmpty())
        assertTrue(parsed.outputModalities.isEmpty())

        val enriched = OfficialModelCatalog.enrich(
            catalogId = ProviderSourceTypes.BAILIAN,
            models = listOf(parsed),
        ).single()
        assertEquals(listOf("text", "image", "video"), enriched.inputModalities)
        assertEquals(listOf("text"), enriched.outputModalities)
        assertTrue(enriched.supportsVision)
    }

    @Test
    fun parsesKimiListModelsMetadata() {
        val models = RemoteModelFetcher.parseOpenAiModels(
            """
            {
              "object":"list",
              "data":[
                {
                  "id":"kimi-k2.6",
                  "owned_by":"moonshot",
                  "context_length":256000,
                  "supports_image_in":true,
                  "supports_video_in":true,
                  "supports_reasoning":true
                }
              ]
            }
            """.trimIndent()
        )

        val model = models.single()
        assertEquals("kimi-k2.6", model.modelId)
        assertEquals(256000, model.contextWindow)
        assertTrue(model.supportsVision)
        assertTrue(model.supportsReasoning)
        assertEquals(listOf("text", "image", "video"), model.inputModalities)
    }

    @Test
    fun parsesCurrentOpenRouterModelSchema() {
        val models = RemoteModelFetcher.parseOpenAiModels(
            """
            {
              "data":[
                {
                  "id":"google/gemini-3.6-flash",
                  "name":"Google: Gemini 3.6 Flash",
                  "context_length":1048576,
                  "architecture":{
                    "input_modalities":["text","image","video"],
                    "output_modalities":["text"]
                  },
                  "reasoning":{
                    "mandatory":true,
                    "default_enabled":true,
                    "supported_efforts":["high","medium","low","minimal"]
                  },
                  "supported_parameters":[
                    "reasoning",
                    "structured_outputs",
                    "temperature",
                    "tool_choice",
                    "tools"
                  ]
                }
              ]
            }
            """.trimIndent()
        )

        val model = models.single()
        assertEquals("google/gemini-3.6-flash", model.modelId)
        assertEquals("Google: Gemini 3.6 Flash", model.displayName)
        assertEquals(1_048_576, model.contextWindow)
        assertEquals(listOf("text", "image", "video"), model.inputModalities)
        assertEquals(listOf("text"), model.outputModalities)
        assertTrue(model.supportsVision)
        assertTrue(model.supportsTools)
        assertTrue(model.supportsReasoning)
        assertEquals(
            listOf(
                ReasoningEffort.DEFAULT,
                ReasoningEffort.MINIMAL,
                ReasoningEffort.LOW,
                ReasoningEffort.MEDIUM,
                ReasoningEffort.HIGH,
            ),
            model.reasoningCapabilities?.selectableEfforts,
        )
        assertTrue(model.reasoningCapabilities?.mandatory == true)
        assertEquals(true, model.structuredOutput)
        assertEquals(true, model.supportsTemperature)
    }

    @Test
    fun parsesThinkingBudgetAndToggleMetadata() {
        val model = RemoteModelFetcher.parseOpenAiModels(
            """
            {
              "data":[
                {
                  "id":"vendor/reasoning-model",
                  "supported_parameters":["enable_thinking","thinking_budget"]
                }
              ]
            }
            """.trimIndent()
        ).single()

        assertTrue(model.supportsReasoning)
        assertEquals(
            listOf(
                ReasoningEffort.OFF,
                ReasoningEffort.DEFAULT,
                ReasoningEffort.LOW,
                ReasoningEffort.MEDIUM,
                ReasoningEffort.HIGH,
                ReasoningEffort.XHIGH,
                ReasoningEffort.MAX,
            ),
            model.reasoningCapabilities?.selectableEfforts,
        )
        assertTrue(model.reasoningCapabilities?.supportsBudget == true)
    }

    @Test
    fun parsesAnthropicContextAndCapabilityMetadata() {
        val model = RemoteModelFetcher.parseAnthropicModels(
            """
            {
              "data":[
                {
                  "id":"claude-opus-4-8",
                  "display_name":"Claude Opus 4.8",
                  "max_input_tokens":1000000,
                  "capabilities":{
                    "image_input":{"supported":true},
                    "structured_outputs":{"supported":true},
                    "effort":{
                      "supported":true,
                      "low":{"supported":true},
                      "medium":{"supported":true},
                      "high":{"supported":true},
                      "xhigh":{"supported":true},
                      "max":{"supported":true}
                    },
                    "thinking":{"supported":true}
                  }
                }
              ]
            }
            """.trimIndent()
        ).single()

        assertEquals(1_000_000, model.contextWindow)
        assertTrue(model.supportsVision)
        assertTrue(model.supportsReasoning)
        assertEquals(true, model.structuredOutput)
        assertEquals(
            listOf(
                ReasoningEffort.OFF,
                ReasoningEffort.DEFAULT,
                ReasoningEffort.LOW,
                ReasoningEffort.MEDIUM,
                ReasoningEffort.HIGH,
                ReasoningEffort.XHIGH,
                ReasoningEffort.MAX,
            ),
            model.reasoningCapabilities?.selectableEfforts,
        )
    }

    @Test
    fun ignoresNonPositiveContextMetadata() {
        val models = RemoteModelFetcher.parseOpenAiModels(
            """{"data":[{"id":"zero","context_length":0},{"id":"negative","context_window":-1}]}"""
        )
        val anthropic = RemoteModelFetcher.parseAnthropicModels(
            """{"data":[{"id":"claude-test","max_input_tokens":0}]}"""
        ).single()

        assertTrue(models.all { it.contextWindow == null })
        assertEquals(null, anthropic.contextWindow)
    }

    @Test
    fun ignoresUnexpectedMetadataTypesWithoutFailingWholeModelList() {
        val models = RemoteModelFetcher.parseOpenAiModels(
            """
            {
              "data":[
                {
                  "id":"example/chat-model",
                  "display_name":{"localized":"Example"},
                  "owned_by":{"name":"example"},
                  "context_length":{"tokens":128000},
                  "reasoning":{"default_enabled":false},
                  "input_modalities":["text",{"type":"image"}],
                  "supported_parameters":["tools",{"name":"temperature"}]
                }
              ]
            }
            """.trimIndent()
        )

        val model = models.single()
        assertEquals("example/chat-model", model.displayName)
        assertEquals(null, model.ownedBy)
        assertEquals(null, model.contextWindow)
        assertEquals(listOf("text"), model.inputModalities)
        assertTrue(model.supportsTools)
        assertTrue(model.supportsReasoning)
    }

    @Test
    fun keepsConversationalModelsFromRemoteCatalog() {
        val chatIds = listOf(
            "qwen3.7-plus",
            "qwen3-vl-plus",
            "kimi-k2.7-code",
            "glm-5.2",
            "gpt-5.5",
            "step-3.7-flash",
        )
        chatIds.forEach { id ->
            assertTrue(id, RemoteModelFetcher.isChatCapableModel(modelWithId(id)))
        }
    }

    @Test
    fun filtersNonConversationalModelsFromRemoteCatalog() {
        val nonChatIds = listOf(
            "fun-asr-flash-2026-06-15",
            "paraformer-realtime-v2",
            "qwen-tts-2026-05-20",
            "cosyvoice-v3-plus",
            "qwen-image-2.0-pro-2026-06-22",
            "wanx2.1-t2v-turbo",
            "text-embedding-v4",
            "gte-rerank-v2",
            "qwen-ocr",
        )
        nonChatIds.forEach { id ->
            assertFalse(id, RemoteModelFetcher.isChatCapableModel(modelWithId(id)))
        }
    }

    @Test
    fun modelWithoutTextOutputIsNotChatCapable() {
        val imageOnly = modelWithId("custom-model").copy(outputModalities = listOf("image"))
        assertFalse(RemoteModelFetcher.isChatCapableModel(imageOnly))
    }

    @Test
    fun openAiCatalogReadsAdditionalContextWindowAliases() {
        val models = RemoteModelFetcher.parseOpenAiModels(
            """{"data":[
              {"id":"alias-max-context-length","max_context_length":262144},
              {"id":"alias-max-input-token","max_input_token":131072},
              {"id":"no-window"}
            ]}"""
        ).associateBy { it.modelId }
        assertEquals(262144, models.getValue("alias-max-context-length").contextWindow)
        assertEquals(131072, models.getValue("alias-max-input-token").contextWindow)
        assertEquals(null, models.getValue("no-window").contextWindow)
    }

    @Test
    fun openAiCatalogReadsNestedContextWindows() {
        val models = RemoteModelFetcher.parseOpenAiModels(
            """{"data":[
              {"id":"routed","top_provider":{"context_length":200000}},
              {"id":"local-llama","meta":{"n_ctx":32768}},
              {"id":"vllm-model","max_model_len":65536},
              {"id":"limited","limits":{"context_window":1048576}}
            ]}"""
        ).associateBy { it.modelId }
        assertEquals(200000, models.getValue("routed").contextWindow)
        assertEquals(32768, models.getValue("local-llama").contextWindow)
        assertEquals(65536, models.getValue("vllm-model").contextWindow)
        assertEquals(1048576, models.getValue("limited").contextWindow)
    }

    @Test
    fun parsesGatewayReasoningLevelsAndMetadataAliasesFromOpenAiModels() {
        val models = RemoteModelFetcher.parseOpenAiModels(
            """{"data":[
              {"id":"anthropic/claude-sonnet-5","display_name":"Claude Sonnet 5","context":200000,"output":64000,
               "images":true,"reasoning":true,"reasoning_levels":["low","medium","high","max"]},
              {"id":"group/daily","reasoning":true,
               "supported_reasoning_levels":[{"effort":"low"},{"effort":"high"}]},
              {"id":"deepseek/deepseek-chat","reasoning":false,"reasoning_levels":["low","high"]},
              {"id":"plain/non-thinking","reasoning":false,"reasoning_levels":[]}
            ]}""",
        ).associateBy { it.modelId }

        val claude = models.getValue("anthropic/claude-sonnet-5")
        assertEquals(200_000, claude.contextWindow)
        assertEquals(64_000, claude.maxOutputTokens)
        assertTrue(claude.supportsVision)
        assertEquals(true, claude.reasoning)
        assertEquals(
            listOf(ReasoningEffort.LOW, ReasoningEffort.MEDIUM, ReasoningEffort.HIGH, ReasoningEffort.MAX),
            claude.reasoningCapabilities?.supportedEfforts,
        )
        assertEquals(true, claude.reasoningCapabilities?.canDisable)

        val group = models.getValue("group/daily")
        assertEquals(
            listOf(ReasoningEffort.LOW, ReasoningEffort.HIGH),
            group.reasoningCapabilities?.supportedEfforts,
        )

        val disabled = models.getValue("deepseek/deepseek-chat")
        assertEquals(false, disabled.reasoning)
        assertEquals(null, disabled.reasoningCapabilities)

        val plain = models.getValue("plain/non-thinking")
        assertEquals(false, plain.reasoning)
        assertEquals(null, plain.reasoningCapabilities)
    }

    @Test
    fun parsesCapabilitiesReasoningObjectAndBooleanFromOpenAiModels() {
        val models = RemoteModelFetcher.parseOpenAiModels(
            """{"data":[
              {"id":"deepseek-v4.1-flash",
               "capabilities":{"reasoning":{"supported":true,"effort":["low","high","max"]}}},
              {"id":"mandatory-default",
               "capabilities":{"reasoning":{"supported":true,"effort":["low","high"],"default":"high","mandatory":true}}},
              {"id":"disabled-with-efforts",
               "capabilities":{"reasoning":{"supported":false,"effort":["low","high"]}}},
              {"id":"bool-true","capabilities":{"reasoning":true}},
              {"id":"bool-false","capabilities":{"reasoning":false}},
              {"id":"empty-object","capabilities":{"reasoning":{}}},
              {"id":"top-level-disabled","reasoning":false,
               "capabilities":{"reasoning":{"supported":true,"effort":["high"]}}}
            ]}""",
        ).associateBy { it.modelId }

        val deepseek = models.getValue("deepseek-v4.1-flash")
        assertEquals(true, deepseek.reasoning)
        assertEquals(
            listOf(ReasoningEffort.LOW, ReasoningEffort.HIGH, ReasoningEffort.MAX),
            deepseek.reasoningCapabilities?.supportedEfforts,
        )
        assertEquals(true, deepseek.reasoningCapabilities?.canDisable)
        assertEquals(
            listOf(
                ReasoningEffort.OFF,
                ReasoningEffort.DEFAULT,
                ReasoningEffort.LOW,
                ReasoningEffort.HIGH,
                ReasoningEffort.MAX,
            ),
            deepseek.reasoningCapabilities?.selectableEfforts,
        )

        val mandatory = models.getValue("mandatory-default")
        assertEquals(true, mandatory.reasoning)
        assertEquals(ReasoningEffort.HIGH, mandatory.reasoningCapabilities?.defaultEffort)
        assertEquals(true, mandatory.reasoningCapabilities?.mandatory)
        assertEquals(false, mandatory.reasoningCapabilities?.canDisable)
        assertEquals(
            listOf(ReasoningEffort.DEFAULT, ReasoningEffort.LOW, ReasoningEffort.HIGH),
            mandatory.reasoningCapabilities?.selectableEfforts,
        )

        val disabledWithEfforts = models.getValue("disabled-with-efforts")
        assertEquals(false, disabledWithEfforts.reasoning)
        assertEquals(null, disabledWithEfforts.reasoningCapabilities)

        val boolTrue = models.getValue("bool-true")
        assertEquals(true, boolTrue.reasoning)
        assertEquals(null, boolTrue.reasoningCapabilities)

        val boolFalse = models.getValue("bool-false")
        assertEquals(false, boolFalse.reasoning)
        assertEquals(null, boolFalse.reasoningCapabilities)

        val emptyObject = models.getValue("empty-object")
        assertEquals(null, emptyObject.reasoning)
        assertEquals(null, emptyObject.reasoningCapabilities)

        val topLevelDisabled = models.getValue("top-level-disabled")
        assertEquals(false, topLevelDisabled.reasoning)
        assertEquals(null, topLevelDisabled.reasoningCapabilities)
    }

    @Test
    fun anthropicModelsPreserveCapabilitiesReasoningWhenNativeFieldsAbsent() {
        val model = RemoteModelFetcher.parseAnthropicModels(
            """{"data":[{"id":"proxy-claude","capabilities":{"reasoning":{"supported":true,"effort":["low","max"]}}}]}""",
        ).single()

        assertEquals(true, model.reasoning)
        assertEquals(
            listOf(ReasoningEffort.LOW, ReasoningEffort.MAX),
            model.reasoningCapabilities?.supportedEfforts,
        )
    }

    private fun modelWithId(modelId: String): Model =
        Model(id = modelId, modelId = modelId, displayName = modelId)
}
