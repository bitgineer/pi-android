package app.pi.models

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderFormTest {

    @Test
    fun compatAndPerModelOverridesRoundTripLossless() {
        val raw = Json.parseToJsonElement(
            """
            {
              "name": "My Gateway",
              "baseUrl": "https://gw.example.com/v1",
              "api": "openai-completions",
              "apiKey": "${'$'}GW_KEY",
              "authHeader": true,
              "compat": {
                "thinkingFormat": "deepseek",
                "maxTokensField": "max_completion_tokens",
                "supportsDeveloperRole": false,
                "supportsReasoningEffort": true,
                "supportsStore": false,
                "supportsUsageInStreaming": false,
                "openRouterRouting": { "allow_fallbacks": false }
              },
              "modelOverrides": {
                "claude-sonnet-4-5": { "contextWindow": 200000 },
                "claude-opus-4-5": { "maxTokens": 16384 }
              },
              "models": [
                {
                  "id": "r1",
                  "name": "DeepSeek R1",
                  "api": "openai-responses",
                  "baseUrl": "https://r1.example.com/v1",
                  "reasoning": true,
                  "input": ["text", "image"],
                  "contextWindow": 131072,
                  "maxTokens": 16384,
                  "compat": {
                    "thinkingFormat": "qwen",
                    "supportsStore": true,
                    "vllmPriority": 2
                  }
                }
              ]
            }
            """.trimIndent(),
        ).jsonObject

        val form = ProviderForm.from("my-gw", raw)
        assertEquals(2, form.modelOverridesCount)
        assertEquals("deepseek", form.compat.thinkingFormat)
        assertEquals("max_completion_tokens", form.compat.maxTokensField)
        assertEquals(false, form.compat.supportsDeveloperRole)
        assertEquals(true, form.compat.supportsReasoningEffort)
        assertEquals(false, form.compat.supportsStore)
        assertTrue(form.compat.extra.containsKey("supportsUsageInStreaming"))
        assertTrue(form.compat.extra.containsKey("openRouterRouting"))

        assertEquals(1, form.models.size)
        val m = form.models.first()
        assertEquals("openai-responses", m.api)
        assertEquals("https://r1.example.com/v1", m.baseUrl)
        assertEquals("qwen", m.compat.thinkingFormat)
        assertEquals(true, m.compat.supportsStore)
        assertNull(m.compat.supportsDeveloperRole)
        assertTrue(m.compat.extra.containsKey("vllmPriority"))

        // Mutate a compat toggle and serialize back
        val edited = form.copy(
            compat = form.compat.copy(supportsDeveloperRole = null, thinkingFormat = "qwen"),
            models = listOf(m.copy(compat = m.compat.copy(maxTokensField = "max_tokens"))),
        )
        val result = edited.toJson()
        assertTrue(result is ProviderForm.Result.Ok)
        val out = (result as ProviderForm.Result.Ok).json

        // Provider compat preserves unknown keys and applies UI edits
        val outCompat = out["compat"]!!.jsonObject
        assertEquals("qwen", outCompat["thinkingFormat"]!!.jsonPrimitive.content)
        assertNull(outCompat["supportsDeveloperRole"])
        assertEquals(true, outCompat["supportsReasoningEffort"]!!.jsonPrimitive.boolean)
        assertEquals(false, outCompat["supportsUsageInStreaming"]!!.jsonPrimitive.boolean)
        assertTrue(outCompat.containsKey("openRouterRouting"))

        // modelOverrides preserved lossless
        assertEquals(2, out["modelOverrides"]!!.jsonObject.size)

        // Per-model api/baseUrl/compat preserved
        val outModel = out["models"]!!.jsonArray.first().jsonObject
        assertEquals("openai-responses", outModel["api"]!!.jsonPrimitive.content)
        assertEquals("https://r1.example.com/v1", outModel["baseUrl"]!!.jsonPrimitive.content)
        val outModelCompat = outModel["compat"]!!.jsonObject
        assertEquals("qwen", outModelCompat["thinkingFormat"]!!.jsonPrimitive.content)
        assertEquals("max_tokens", outModelCompat["maxTokensField"]!!.jsonPrimitive.content)
        assertEquals("2", outModelCompat["vllmPriority"]!!.jsonPrimitive.content)
    }

    @Test
    fun emptyCompatIsOmittedFromSerializedJson() {
        val form = ProviderForm(
            id = "clean",
            baseUrl = "https://api.example.com/v1",
            api = "openai-completions",
            models = listOf(ProviderForm.ModelForm(id = "gpt-4o")),
        )
        val out = (form.toJson() as ProviderForm.Result.Ok).json
        assertNull(out["compat"])
        val m = out["models"]!!.jsonArray.first().jsonObject
        assertNull(m["compat"])
        assertNull(m["api"])
        assertNull(m["baseUrl"])
    }

    @Test
    fun hasEffectiveOverrideMatchesPiSdkRules() {
        val apiOnly = (ProviderForm(id = "deepseek", api = "openai-responses").toJson() as ProviderForm.Result.Ok).json
        assertTrue(!ProviderForm.hasEffectiveOverride(apiOnly))

        val nameOnly = (ProviderForm(id = "deepseek", name = "My DeepSeek").toJson() as ProviderForm.Result.Ok).json
        assertTrue(!ProviderForm.hasEffectiveOverride(nameOnly))

        val withBaseUrl = (ProviderForm(id = "deepseek", baseUrl = "https://proxy.example.com/v1").toJson() as ProviderForm.Result.Ok).json
        assertTrue(ProviderForm.hasEffectiveOverride(withBaseUrl))

        val withCompat = (ProviderForm(id = "deepseek", compat = ProviderForm.CompatForm(supportsStore = false)).toJson() as ProviderForm.Result.Ok).json
        assertTrue(ProviderForm.hasEffectiveOverride(withCompat))
    }

    @Test
    fun imageOutputCostRoundTripsAndErrorFormatterCleansDuplicatePrefix() {
        val form = ProviderForm(
            id = "img-gw",
            baseUrl = "https://api.example.com/v1",
            models = listOf(
                ProviderForm.ModelForm(
                    id = "img-model",
                    costInput = "1.5",
                    costOutput = "6",
                    costImageOutput = "30",
                ),
            ),
        )
        val out = (form.toJson() as ProviderForm.Result.Ok).json
        val parsed = ProviderForm.from("img-gw", out)
        assertEquals("30", parsed.models.first().costImageOutput)

        val formatted = ProviderForm.formatSdkProviderError(
            raw = "Provider \"deepseek\": Provider deepseek: must specify \"baseUrl\", \"headers\", \"compat\", \"modelOverrides\", or \"models\".",
            providerId = "deepseek",
            overriding = true,
            hasExistingOverride = false,
        )
        assertTrue(!formatted.contains("Provider deepseek:"))
        assertTrue(formatted.contains("deepseek"))
    }

    @Test
    fun mergeProbedModelsPreservesExistingDropsBlankPlaceholderAndDeduplicates() {
        val handTuned = ProviderForm.ModelForm(
            id = "deepseek-r1",
            name = "My Hand-Tuned R1",
            contextWindow = "65536",
            reasoning = true,
            costInput = "0.55",
            costOutput = "2.19",
        )
        val blankPlaceholder = ProviderForm.ModelForm()
        val incoming = listOf(
            ProviderForm.fromProbedModel(
                id = " deepseek-r1 ",
                name = "Upstream R1",
                contextWindow = 131072,
                reasoning = false,
            ),
            ProviderForm.fromProbedModel(
                id = "gpt-4o",
                name = "gpt-4o",
                contextWindow = 128000,
                maxTokens = 16384,
                reasoning = null,
                acceptsImages = true,
            ),
            ProviderForm.fromProbedModel(id = "gpt-4o", name = "Duplicate"),
            ProviderForm.fromProbedModel(id = "   "),
            ProviderForm.fromProbedModel(
                id = "claude-sonnet-4-5",
                name = "Claude Sonnet 4.5",
                reasoning = true,
            ),
        )
        val merged = ProviderForm.mergeProbedModels(listOf(handTuned, blankPlaceholder), incoming)
        assertEquals(3, merged.size)
        // Existing model untouched, blank placeholder cleaned
        assertEquals("My Hand-Tuned R1", merged[0].name)
        assertEquals("65536", merged[0].contextWindow)
        assertEquals("0.55", merged[0].costInput)
        // Newly added models have clean metadata and serialize to valid Pi models.json
        assertEquals("gpt-4o", merged[1].id)
        assertEquals("", merged[1].name) // stripped when identical to id
        assertEquals("128000", merged[1].contextWindow)
        assertEquals("16384", merged[1].maxTokens)
        assertEquals(true, merged[1].acceptsImages)
        assertEquals(false, merged[1].reasoning)
        assertEquals("claude-sonnet-4-5", merged[2].id)
        assertEquals("Claude Sonnet 4.5", merged[2].name)
        assertEquals(true, merged[2].reasoning)

        val serialized = ProviderForm(
            id = "gw",
            baseUrl = "https://gw.example.com/v1",
            api = "openai-completions",
            models = merged,
        ).toJson()
        assertTrue(serialized is ProviderForm.Result.Ok)
        val arr = (serialized as ProviderForm.Result.Ok).json["models"]!!.jsonArray
        assertEquals(3, arr.size)
        assertEquals("gpt-4o", arr[1].jsonObject["id"]!!.jsonPrimitive.content)
        assertEquals("128000", arr[1].jsonObject["contextWindow"]!!.jsonPrimitive.content)
    }

    @Test
    fun thinkingLevelMapRoundTripToggleAndProbeImport() {
        // Default 5 levels when map is empty
        assertEquals(
            listOf("off", "minimal", "low", "medium", "high"),
            ProviderForm.effectiveThinkingLevels(emptyMap()),
        )

        // Enabling xhigh/max opts them in; toggling off/minimal hides via null; restoring converges back to empty
        val withMax = ProviderForm.toggleThinkingLevel(emptyMap(), "max")
        assertEquals(mapOf("max" to "max"), withMax)
        assertEquals(
            listOf("off", "minimal", "low", "medium", "high", "max"),
            ProviderForm.effectiveThinkingLevels(withMax),
        )
        val withoutOff = ProviderForm.toggleThinkingLevel(withMax, "off")
        assertTrue(withoutOff.containsKey("off") && withoutOff["off"] == null)
        assertEquals("max", withoutOff["max"])
        assertEquals(
            listOf("minimal", "low", "medium", "high", "max"),
            ProviderForm.effectiveThinkingLevels(withoutOff),
        )
        val restored = ProviderForm.toggleThinkingLevel(ProviderForm.toggleThinkingLevel(withoutOff, "off"), "max")
        assertTrue(restored.isEmpty())

        // Cannot disable the final remaining level
        val onlyHigh = mapOf<String, String?>("off" to null, "minimal" to null, "low" to null, "medium" to null)
        assertEquals(listOf("high"), ProviderForm.effectiveThinkingLevels(onlyHigh))
        assertEquals(onlyHigh, ProviderForm.toggleThinkingLevel(onlyHigh, "high"))

        // Round-trip through ProviderForm.toJson() and ProviderForm.from() preserves strings + nulls
        val form = ProviderForm(
            id = "gw-think",
            baseUrl = "https://gw.example.com/v1",
            api = "openai-completions",
            models = listOf(
                ProviderForm.fromProbedModel(
                    id = "claude-opus-4-6",
                    reasoning = true,
                    thinkingLevelMap = mapOf("off" to "none", "high" to "deep", "max" to "max"),
                ),
                ProviderForm.ModelForm(
                    id = "no-off-model",
                    reasoning = true,
                    thinkingLevelMap = mapOf("off" to null, "xhigh" to "xhigh"),
                ),
                ProviderForm.ModelForm(
                    id = "non-reasoning-drops-map",
                    reasoning = false,
                    thinkingLevelMap = mapOf("max" to "max"),
                ),
            ),
        )
        val out = (form.toJson() as ProviderForm.Result.Ok).json
        val modelsArr = out["models"]!!.jsonArray
        val firstMap = modelsArr[0].jsonObject["thinkingLevelMap"]!!.jsonObject
        assertEquals("none", firstMap["off"]!!.jsonPrimitive.content)
        assertEquals("deep", firstMap["high"]!!.jsonPrimitive.content)
        assertEquals("max", firstMap["max"]!!.jsonPrimitive.content)
        val secondMap = modelsArr[1].jsonObject["thinkingLevelMap"]!!.jsonObject
        assertTrue(secondMap["off"] is JsonNull)
        assertEquals("xhigh", secondMap["xhigh"]!!.jsonPrimitive.content)
        assertTrue(!modelsArr[2].jsonObject.containsKey("thinkingLevelMap"))

        val reparsed = ProviderForm.from("gw-think", out)
        assertEquals(mapOf<String, String?>("off" to "none", "high" to "deep", "max" to "max"), reparsed.models[0].thinkingLevelMap)
        assertEquals(mapOf<String, String?>("off" to null, "xhigh" to "xhigh"), reparsed.models[1].thinkingLevelMap)
        assertTrue(reparsed.models[2].thinkingLevelMap.isEmpty())

        // fromProbedModel infers reasoning = true if reasoning is omitted but thinkingLevelMap has a non-null level
        val inferred = ProviderForm.fromProbedModel(
            id = "inferred-max",
            reasoning = null,
            thinkingLevelMap = mapOf("max" to "max"),
        )
        assertTrue(inferred.reasoning)
        assertEquals(mapOf<String, String?>("max" to "max"), inferred.thinkingLevelMap)
    }

    @Test
    fun multimodalInputTogglePreservesExtraModalities() {
        val raw = Json.parseToJsonElement(
            """
            {
              "baseUrl": "https://gw.example.com/v1",
              "api": "openai-completions",
              "models": [
                {
                  "id": "omni-1",
                  "input": ["text", "image", "audio"]
                }
              ]
            }
            """.trimIndent(),
        ).jsonObject

        val parsed = ProviderForm.from("omni", raw)
        val m = parsed.models.first()
        assertTrue(m.acceptsImages)
        assertEquals(listOf("audio"), m.extraInputModalities)
        assertTrue(!m.extra.containsKey("input"))

        // Toggling acceptsImages OFF must actually remove "image" while preserving "audio"
        val offJson = (parsed.copy(models = listOf(m.copy(acceptsImages = false))).toJson() as ProviderForm.Result.Ok).json
        val offInput = offJson["models"]!!.jsonArray.first().jsonObject["input"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertEquals(listOf("text", "audio"), offInput)

        // Toggling acceptsImages back ON restores ["text", "image", "audio"]
        val reparsed = ProviderForm.from("omni", offJson)
        assertTrue(!reparsed.models.first().acceptsImages)
        val onJson = (reparsed.copy(models = listOf(reparsed.models.first().copy(acceptsImages = true))).toJson() as ProviderForm.Result.Ok).json
        val onInput = onJson["models"]!!.jsonArray.first().jsonObject["input"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertEquals(listOf("text", "image", "audio"), onInput)
    }

    @Test
    fun probedCostInputLimitsAndNonDestructiveEnrichment() {
        val limits = Json.parseToJsonElement(
            """{"images":{"resize":{"maxWidth":2000,"maxHeight":2000,"maxBytes":4718592,"jpegQuality":80}}}""",
        ).jsonObject
        val ref = ProviderForm.fromProbedModel(
            id = "global:deepseek-v4.1-flash-sg",
            name = "DeepSeek V4.1 Flash",
            contextWindow = 131072,
            maxTokens = 16384,
            reasoning = true,
            acceptsImages = true,
            thinkingLevelMap = mapOf("max" to "max"),
            costInput = 0.28,
            costOutput = 0.42,
            costCacheRead = 0.07,
            costCacheWrite = 0.0,
            costImageOutput = 1.5,
            inputLimits = limits,
        )
        assertEquals("0.28", ref.costInput)
        assertEquals("0.42", ref.costOutput)
        assertEquals("0.07", ref.costCacheRead)
        assertEquals("", ref.costCacheWrite)
        assertEquals("1.5", ref.costImageOutput)
        assertTrue(ref.extra.containsKey("inputLimits"))

        // Existing bare entry (missing input/reasoning/maxTokens/cost/inputLimits) with hand-tuned name & contextWindow
        val existing = ProviderForm.ModelForm(
            id = "global:deepseek-v4.1-flash-sg",
            name = "My Custom Label",
            contextWindow = "65536",
            acceptsImages = false,
            reasoning = false,
        )
        assertTrue(ProviderForm.canEnrich(existing, ref))
        val res = ProviderForm.enrichExistingModels(listOf(existing), listOf(ref))
        assertEquals(1, res.enrichedModelCount)
        assertTrue(res.enrichedFieldCount >= 5)
        val enriched = res.models.first()
        // User's hand-tuned fields MUST NOT be overwritten
        assertEquals("My Custom Label", enriched.name)
        assertEquals("65536", enriched.contextWindow)
        // Missing capabilities filled in cleanly
        assertTrue(enriched.acceptsImages)
        assertTrue(enriched.reasoning)
        assertEquals(mapOf<String, String?>("max" to "max"), enriched.thinkingLevelMap)
        assertEquals("16384", enriched.maxTokens)
        assertEquals("0.28", enriched.costInput)
        assertEquals("0.42", enriched.costOutput)
        assertEquals(limits, enriched.extra["inputLimits"])

        // Running enrich again is a clean no-op
        assertTrue(!ProviderForm.canEnrich(enriched, ref))

        // Bulk models.json enrichment preserves top-level fields and enriches models losslessly
        val root = Json.parseToJsonElement(
            """
            {
              "futureKey": 123,
              "providers": {
                "local-proxy": {
                  "baseUrl": "http://127.0.0.1:7863/v1",
                  "api": "openai-completions",
                  "models": [
                    { "id": "global:deepseek-v4.1-flash-sg" }
                  ]
                }
              }
            }
            """.trimIndent(),
        ).jsonObject
        val (enrichedRoot, count) = ProviderForm.enrichModelsConfigJson(root, mapOf(ref.id to ref))
        assertEquals(1, count)
        assertEquals("123", enrichedRoot["futureKey"]!!.jsonPrimitive.content)
        val outModel = enrichedRoot["providers"]!!.jsonObject["local-proxy"]!!.jsonObject["models"]!!.jsonArray.first().jsonObject
        assertEquals(listOf("text", "image"), outModel["input"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals(limits, outModel["inputLimits"]!!.jsonObject)
        assertEquals("131072", outModel["contextWindow"]!!.jsonPrimitive.content)

        // Explicit input/reasoning fields in raw JSON must NOT be overwritten
        val explicitRoot = Json.parseToJsonElement(
            """
            {
              "providers": {
                "local-proxy": {
                  "baseUrl": "http://127.0.0.1:7863/v1",
                  "api": "openai-completions",
                  "models": [
                    { "id": "global:deepseek-v4.1-flash-sg", "input": ["text"], "reasoning": false }
                  ]
                }
              }
            }
            """.trimIndent(),
        ).jsonObject
        val (explicitOut, explicitCount) = ProviderForm.enrichModelsConfigJson(explicitRoot, mapOf(ref.id to ref))
        assertEquals(1, explicitCount)
        val explicitModel = explicitOut["providers"]!!.jsonObject["local-proxy"]!!.jsonObject["models"]!!.jsonArray.first().jsonObject
        assertTrue(explicitModel["input"] == null)
        assertTrue(explicitModel["reasoning"] == null)
        assertEquals("131072", explicitModel["contextWindow"]!!.jsonPrimitive.content)
    }

    @Test
    fun supportsStrictModeCompatRoundTrips() {
        val raw = Json.parseToJsonElement(
            """
            {
              "baseUrl": "https://gw.example.com/v1",
              "api": "openai-completions",
              "compat": {
                "supportsStrictMode": false
              },
              "models": [
                {
                  "id": "m1",
                  "compat": {
                    "supportsStrictMode": true
                  }
                }
              ]
            }
            """.trimIndent(),
        ).jsonObject

        val form = ProviderForm.from("strict-gw", raw)
        assertEquals(false, form.compat.supportsStrictMode)
        assertTrue(!form.compat.extra.containsKey("supportsStrictMode"))
        assertEquals(true, form.models.first().compat.supportsStrictMode)

        val serialized = (form.toJson() as ProviderForm.Result.Ok).json
        assertEquals(false, serialized["compat"]!!.jsonObject["supportsStrictMode"]!!.jsonPrimitive.boolean)
        assertEquals(true, serialized["models"]!!.jsonArray.first().jsonObject["compat"]!!.jsonObject["supportsStrictMode"]!!.jsonPrimitive.boolean)

        val cleared = (form.copy(compat = form.compat.copy(supportsStrictMode = null)).toJson() as ProviderForm.Result.Ok).json
        assertNull(cleared["compat"])

        val overrideOnlyStrict = (ProviderForm(id = "deepseek", compat = ProviderForm.CompatForm(supportsStrictMode = false)).toJson() as ProviderForm.Result.Ok).json
        assertTrue(ProviderForm.hasEffectiveOverride(overrideOnlyStrict))
    }
}
