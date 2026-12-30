package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.agent.PermissionUtils
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ExampleRobolectricTest {

    @Test
    fun `read app_name and check initial permission report`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val appName = context.getString(R.string.app_name)
        assertEquals("TapMind", appName)

        val status = PermissionUtils.checkAllPermissions(context)
        assertFalse(status.isAccessibilityEnabled)
        assertFalse(status.isOverlayEnabled)

        assertEquals(com.example.agent.LectureMicSource.PHONE_MIC, com.example.agent.AgentRuntimeState.state.value.lectureMicSource)
        assertTrue(com.example.agent.BandActivationMode.WAKE_WORD.shortHint.contains("Hey Mind"))
        assertFalse(com.example.agent.AgentRuntimeState.state.value.isHeyMindWakeWordEnabled)
        assertEquals(com.example.agent.BandActivationMode.BAND_BUTTON, com.example.agent.AgentRuntimeState.state.value.activationMode)
        assertFalse(com.example.band.BluetoothBandState().isAppUnlockedForBand)
    }

    @Test
    fun `customBaseUrl selected model persists without reverting on background fetch and parses SSE`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        com.example.ai.AiProviderConfigStore.init(context)

        val chosenCfg = com.example.ai.AiProviderConfig(
            mode = com.example.ai.AiProviderMode.CUSTOM_BASE_URL,
            customBaseUrlProfile = com.example.ai.ProviderProfileConfig(
                baseUrl = com.example.ai.AiProviderConfig.CUSTOM_BASE_URL,
                selectedModel = "deepseek-r1",
                cachedFetchedModels = listOf("gpt-4o-mini", "deepseek-r1", "qwen-2.5-72b")
            )
        )
        com.example.ai.AiProviderConfigStore.updateAndSave(context, chosenCfg, synchronousCommit = true)

        // Simulate a background model fetch returning in a different order; must NOT revert selectedModel!
        com.example.ai.AiProviderConfigStore.updateFetchedModelsCacheSafely(
            context = context,
            targetMode = com.example.ai.AiProviderMode.CUSTOM_BASE_URL,
            fetchedModels = listOf("gpt-4o-mini", "llama-3.1-8b"),
            preferredSelectedModelIfBlank = "gpt-4o-mini"
        )
        val after = com.example.ai.AiProviderConfigStore.current()
        assertEquals(com.example.ai.AiProviderMode.CUSTOM_BASE_URL, after.mode)
        assertEquals("deepseek-r1", after.customBaseUrlProfile.selectedModel)
        assertEquals("deepseek-r1", com.example.ai.AiProviderConfigStore.resolveEndpoint().selectedModel)
        assertTrue(after.customBaseUrlProfile.cachedFetchedModels.contains("deepseek-r1"))

        val ssePayload = """
            data: {"choices":[{"index":0,"delta":{"content":"नमस्ते "}}]}
            data: {"choices":[{"index":0,"delta":{"content":"दोस्त!"}}]}
            data: [DONE]
        """.trimIndent()
        val parsedSseJson = com.example.ai.TapMindDirectAiFallback.parseChatCompletionPayload(ssePayload)
        val parsedSseChoice = com.example.ai.TapMindDirectAiFallback.parseGroqChatResponse(parsedSseJson)
        assertEquals("नमस्ते दोस्त!", parsedSseChoice.text)
    }

    @Test
    fun `demo max toggles persist and highlight rect scales normalized coords cleanly`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        com.example.agent.AgentRuntimeState.setDemoMaxStreamingEnabled(context, true)
        com.example.agent.AgentRuntimeState.setScreenHighlighterEnabled(context, false)
        assertTrue(com.example.agent.AgentRuntimeState.state.value.isDemoMaxStreamingEnabled)
        assertFalse(com.example.agent.AgentRuntimeState.state.value.isScreenHighlighterEnabled)

        val rect = com.example.agent.TapMindScreenHighlightOverlay.computeNormalizedRectPx(
            normX = 500,
            normY = 500,
            normWidth = 200,
            normHeight = 100,
            screenWidthPx = 1000,
            screenHeightPx = 2000
        )
        assertEquals(400f, rect.left, 0.5f)
        assertEquals(600f, rect.right, 0.5f)
        assertEquals(900f, rect.top, 0.5f)
        assertEquals(1100f, rect.bottom, 0.5f)

        // Reset defaults cleanly
        com.example.agent.AgentRuntimeState.setDemoMaxStreamingEnabled(context, false)
        com.example.agent.AgentRuntimeState.setScreenHighlighterEnabled(context, true)
        com.example.agent.AgentRuntimeState.setLectureMicSource(context, com.example.agent.LectureMicSource.PHONE_MIC)
    }

    @Test
    fun `geminiNormal selected model updates cleanly from live fetch and preserves user choice`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        com.example.ai.AiProviderConfigStore.init(context)

        val initialGeminiCfg = com.example.ai.AiProviderConfig(
            mode = com.example.ai.AiProviderMode.GEMINI_API,
            geminiNormalProfile = com.example.ai.ProviderProfileConfig(
                apiKeys = listOf("AIzaSyDynamicTestKey1234567890"),
                baseUrl = com.example.ai.AiProviderConfig.GEMINI_REST_BASE_URL,
                selectedModel = "",
                cachedFetchedModels = emptyList()
            )
        )
        com.example.ai.AiProviderConfigStore.updateAndSave(context, initialGeminiCfg, synchronousCommit = true)

        com.example.ai.AiProviderConfigStore.updateFetchedModelsCacheSafely(
            context = context,
            targetMode = com.example.ai.AiProviderMode.GEMINI_API,
            fetchedModels = listOf("gemini-2.5-flash", "gemini-2.5-pro"),
            preferredSelectedModelIfBlank = "gemini-2.5-flash"
        )
        val afterFirstFetch = com.example.ai.AiProviderConfigStore.current()
        assertEquals(com.example.ai.AiProviderMode.GEMINI_API, afterFirstFetch.mode)
        assertEquals("gemini-2.5-flash", afterFirstFetch.geminiNormalProfile.selectedModel)

        // User chooses gemini-2.5-pro; subsequent fetch must preserve user choice
        com.example.ai.AiProviderConfigStore.updateAndSave(
            context = context,
            newConfig = afterFirstFetch.copy(
                geminiNormalProfile = afterFirstFetch.geminiNormalProfile.copy(selectedModel = "gemini-2.5-pro")
            ),
            synchronousCommit = true
        )
        com.example.ai.AiProviderConfigStore.updateFetchedModelsCacheSafely(
            context = context,
            targetMode = com.example.ai.AiProviderMode.GEMINI_API,
            fetchedModels = listOf("gemini-2.5-flash", "gemini-2.5-pro"),
            preferredSelectedModelIfBlank = "gemini-2.5-flash"
        )
        val afterSecondFetch = com.example.ai.AiProviderConfigStore.current()
        assertEquals("gemini-2.5-pro", afterSecondFetch.geminiNormalProfile.selectedModel)
        assertEquals("gemini-2.5-pro", com.example.ai.AiProviderConfigStore.resolveEndpoint().selectedModel)

        // Dynamic Gemini models parser filters strictly generateContent chat models & strips "models/" prefix
        val liveGeminiModelsJson = """
            {
              "models": [
                {"name": "models/gemini-2.5-flash", "supportedGenerationMethods": ["generateContent", "countTokens"]},
                {"name": "models/gemini-2.5-pro", "supportedGenerationMethods": ["generateContent"]},
                {"name": "models/text-embedding-004", "supportedGenerationMethods": ["embedContent"]},
                {"name": "models/imagen-3.0-generate-002", "supportedGenerationMethods": ["generateContent"]}
              ]
            }
        """.trimIndent()
        val parsedGeminiModels = com.example.ai.TapMindDirectAiFallback.parseGeminiModelsResponse(liveGeminiModelsJson)
        assertEquals(listOf("gemini-2.5-flash", "gemini-2.5-pro"), parsedGeminiModels)

        // Gemini response parser skips internal thought parts and captures functionCall + rawModelContent
        val geminiTurnJson = org.json.JSONObject(
            """
            {
              "candidates": [
                {
                  "content": {
                    "role": "model",
                    "parts": [
                      {"text": "Internal thinking...", "thought": true},
                      {"text": "YouTube खोल रहा हूँ।"},
                      {"functionCall": {"name": "app_control", "args": {"category": "mode_nav", "action": "dispatch_to_task_mode"}}, "thoughtSignature": "sig_123"}
                    ]
                  }
                }
              ]
            }
            """.trimIndent()
        )
        val parsedGeminiResp = com.example.ai.TapMindDirectAiFallback.parseGeminiNormalResponse(geminiTurnJson)
        assertEquals("YouTube खोल रहा हूँ।", parsedGeminiResp.text)
        assertEquals(1, parsedGeminiResp.functionCalls.size)
        assertEquals("app_control", parsedGeminiResp.functionCalls[0].optString("name"))
        assertTrue(parsedGeminiResp.rawModelContent != null)

        val openAiToolDef = org.json.JSONArray().put(
            org.json.JSONObject()
                .put("type", "function")
                .put(
                    "function",
                    org.json.JSONObject()
                        .put("name", "app_control")
                        .put("description", "Control app")
                        .put("parameters", org.json.JSONObject().put("type", "object"))
                )
        )
        val convertedGeminiTools = com.example.ai.TapMindDirectAiFallback.convertOpenAiToolsToGeminiTools(openAiToolDef)
        assertEquals(1, convertedGeminiTools.length())
        assertEquals(
            "app_control",
            convertedGeminiTools.getJSONObject(0).getJSONArray("functionDeclarations").getJSONObject(0).getString("name")
        )

        assertTrue(com.example.ai.TapMindDirectAiFallback.hasAnyAudioTranscriptionKey())
        val audioReqJson = org.json.JSONObject(
            com.example.ai.TapMindDirectAiFallback.buildGeminiAudioTranscriptionBodyJson(
                audioBase64 = "AAAA",
                mimeType = "audio/mp4",
                languageTag = "hi-IN"
            )
        )
        val inlinePart = audioReqJson.getJSONArray("contents")
            .getJSONObject(0)
            .getJSONArray("parts")
            .getJSONObject(1)
            .getJSONObject("inlineData")
        assertEquals("audio/mp4", inlinePart.getString("mimeType"))
        assertEquals("AAAA", inlinePart.getString("data"))

        val pttRes = com.example.agent.PushToTalkCaptureResult(
            transcript = "hello",
            durationSeconds = 3,
            hadVoiceActivity = true
        )
        assertEquals("hello", pttRes.transcript)
        assertTrue(pttRes.hadVoiceActivity)
    }

    @Test
    fun `permission gate requires all 8 A-to-Z permissions and named offline commands replace 1 and 2`() {
        val context = ApplicationProvider.getApplicationContext<Context>()

        // 1. A-to-Z permission gate check
        val missingLocation = com.example.agent.PermissionStatusReport(
            isAccessibilityEnabled = true,
            isNotificationEnabled = true,
            isMicrophoneEnabled = true,
            isDefaultAssistantEnabled = true,
            isBluetoothEnabled = true,
            isLocationEnabled = false,
            isOverlayEnabled = true,
            isBatteryOptimizationIgnored = true
        )
        assertFalse(missingLocation.allRequiredPermissionsGranted)
        assertEquals(7, missingLocation.grantedRequiredPermissionsCount)
        assertEquals(1, missingLocation.missingRequiredPermissionsCount)

        val allAllowed = missingLocation.copy(isLocationEnabled = true)
        assertTrue(allAllowed.allRequiredPermissionsGranted)
        assertEquals(8, allAllowed.grantedRequiredPermissionsCount)
        assertEquals(0, allAllowed.missingRequiredPermissionsCount)

        // 2. Old numeric "1" / "2" must NOT trigger offline shortcuts anymore
        assertEquals(null, com.example.band.TapMindUtilityEngine.matchLocalUtilityCommand(context, "1"))
        assertEquals(null, com.example.band.TapMindUtilityEngine.matchLocalUtilityCommand(context, "2"))
        assertEquals(null, com.example.band.TapMindUtilityEngine.matchLocalUtilityCommand(context, "ek"))
        assertEquals(null, com.example.band.TapMindUtilityEngine.matchLocalUtilityCommand(context, "do"))

        // 3. Exact named offline commands must match immediately
        assertTrue(
            com.example.band.TapMindUtilityEngine.matchLocalUtilityCommand(context, "Time btao")
                is com.example.band.LocalUtilityMatch.OfflineReply
        )
        assertTrue(
            com.example.band.TapMindUtilityEngine.matchLocalUtilityCommand(context, "Date btao")
                is com.example.band.LocalUtilityMatch.OfflineReply
        )
        assertTrue(
            com.example.band.TapMindUtilityEngine.matchLocalUtilityCommand(context, "Battery status")
                is com.example.band.LocalUtilityMatch.OfflineReply
        )
        assertEquals(
            com.example.band.LocalUtilityMatch.TriggerSos,
            com.example.band.TapMindUtilityEngine.matchLocalUtilityCommand(context, "Enable emergency sos")
        )
        assertEquals(
            com.example.band.LocalUtilityMatch.StartLectureRecording,
            com.example.band.TapMindUtilityEngine.matchLocalUtilityCommand(context, "Recording on karo")
        )
        assertEquals(
            com.example.band.LocalUtilityMatch.StopLectureRecording,
            com.example.band.TapMindUtilityEngine.matchLocalUtilityCommand(context, "Recording band karo")
        )
    }

    @Test
    fun `utility engine matches bidirectional Normal Plan Execute mode commands`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        assertEquals(
            com.example.band.LocalUtilityMatch.SwitchToNormalMode,
            com.example.band.TapMindUtilityEngine.matchLocalUtilityCommand(context, "Normal mode mein jao")
        )
        assertEquals(
            com.example.band.LocalUtilityMatch.SwitchToPlanMode,
            com.example.band.TapMindUtilityEngine.matchLocalUtilityCommand(context, "Plan mode kholo")
        )
        assertEquals(
            com.example.band.LocalUtilityMatch.SwitchToPlanMode,
            com.example.band.TapMindUtilityEngine.matchLocalUtilityCommand(context, "Wapas plan mode mein aao")
        )
        assertEquals(
            com.example.band.LocalUtilityMatch.SwitchToExecuteMode,
            com.example.band.TapMindUtilityEngine.matchLocalUtilityCommand(context, "Execute mode start karo")
        )
        assertEquals(
            com.example.band.LocalUtilityMatch.SwitchToExecuteMode,
            com.example.band.TapMindUtilityEngine.matchLocalUtilityCommand(context, "Wapas execute mode mein jao")
        )
    }

    @Test
    fun `strict hardware lock stays false by default and task submode updates cleanly without bypass`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        assertFalse(com.example.band.BluetoothBandState().isAppUnlockedForBand)
        assertFalse(com.example.band.BluetoothBandState().isAudioOutputPermitted)

        com.example.agent.AgentRuntimeState.setTaskSubMode(context, com.example.agent.TaskSubMode.EXECUTE_MODE)
        assertEquals(
            com.example.agent.TaskSubMode.EXECUTE_MODE,
            com.example.agent.AgentRuntimeState.state.value.taskSubMode
        )

        com.example.agent.AgentRuntimeState.setTaskSubMode(context, com.example.agent.TaskSubMode.PLAN_MODE)
        assertEquals(
            com.example.agent.TaskSubMode.PLAN_MODE,
            com.example.agent.AgentRuntimeState.state.value.taskSubMode
        )
    }

    @Test
    fun `compact JSON accessibility snapshot emits exact fields without empty bloat`() {
        val nodeInfo1 = android.view.accessibility.AccessibilityNodeInfo.obtain()
        val nodeInfo2 = android.view.accessibility.AccessibilityNodeInfo.obtain()
        val elements = listOf(
            com.example.agent.UiElementNode(
                id = 1,
                label = "Message",
                className = "android.widget.EditText",
                viewIdName = "com.whatsapp:id/entry",
                bounds = android.graphics.Rect(100, 2100, 880, 2240),
                isClickable = true,
                isLongClickable = false,
                isEditable = true,
                isScrollable = false,
                isFocused = true,
                nodeRef = nodeInfo1,
                rawText = "Message",
                hintText = "Type a message",
                regionZone = "bottom",
                rowContext = "Chat composer"
            ),
            com.example.agent.UiElementNode(
                id = 2,
                label = "Send",
                className = "android.widget.ImageButton",
                viewIdName = "com.whatsapp:id/send",
                bounds = android.graphics.Rect(910, 2100, 1050, 2240),
                isClickable = true,
                isLongClickable = false,
                isEditable = false,
                isScrollable = false,
                isFocused = false,
                nodeRef = nodeInfo2,
                contentDesc = "Send",
                regionZone = "bottom"
            )
        )
        val snapshot = com.example.agent.ScreenUiSnapshot(
            packageName = "com.whatsapp",
            elements = elements,
            isSensitiveScreen = false,
            screenWidthPx = 1080,
            screenHeightPx = 2400,
            activityShortName = ".Conversation",
            isKeyboardVisible = true,
            hasDialogOverlay = false,
            isScreenLoading = false
        )
        assertFalse(snapshot.needsVisionScreenshot())

        val formatted = snapshot.toFormattedPrompt(
            previousElementLabels = setOf("Message"),
            lastActionWarning = "Tap succeeded",
            lastToast = "Draft saved"
        )
        val parsed = kotlinx.serialization.json.Json.parseToJsonElement(formatted) as kotlinx.serialization.json.JsonObject
        assertEquals("com.whatsapp", (parsed["app"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertEquals("1080x2400", (parsed["screen"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertEquals(".Conversation", (parsed["activity"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertEquals("Draft saved", (parsed["last_toast"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertEquals("Tap succeeded", (parsed["warning"] as kotlinx.serialization.json.JsonPrimitive).content)

        val jsonElements = parsed["elements"] as kotlinx.serialization.json.JsonArray
        assertEquals(2, jsonElements.size)

        val el1 = jsonElements[0] as kotlinx.serialization.json.JsonObject
        assertEquals("EditText", (el1["type"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertEquals("entry", (el1["res_id"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertEquals("bottom", (el1["zone"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertEquals("Chat composer", (el1["ctx"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertFalse(el1.containsKey("new"))

        val el2 = jsonElements[1] as kotlinx.serialization.json.JsonObject
        assertEquals("ImageButton", (el2["type"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertEquals("Send", (el2["desc"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertEquals("send", (el2["res_id"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertEquals("true", (el2["new"] as kotlinx.serialization.json.JsonPrimitive).content)

        nodeInfo1.recycle()
        nodeInfo2.recycle()
    }

    @Test
    fun `gemini task live engine defaults to TEXT only modality without server audio`() {
        val engine = com.example.ai.GeminiTaskLiveWebSocketEngine(
            apiKeys = listOf("AIzaTestKey123"),
            selectedKeyIndex = 0
        )
        val setupJson = engine.buildSetupPayloadJson()
        assertTrue(setupJson.contains("\"responseModalities\":[\"TEXT\"]"))
        assertFalse(setupJson.contains("\"responseModalities\":[\"AUDIO\"]"))
        assertFalse(setupJson.contains("\"outputAudioTranscription\""))

        // Plan Mode tool declarations include both Plan controls AND live Google Search / app skills
        val planDecls = com.example.ai.GeminiTaskLiveWebSocketEngine.buildPlanModeFunctionDeclarations()
        val planToolNames = (0 until planDecls.length()).map {
            planDecls.getJSONObject(it).getString("name")
        }.toSet()
        assertTrue(planToolNames.contains("plan_chat_reply"))
        assertTrue(planToolNames.contains("save_task_plan"))
        assertTrue(planToolNames.contains("switch_to_execute_mode"))
        assertTrue(planToolNames.contains("switch_to_normal_mode"))
        assertTrue(planToolNames.contains("web_search_live"))
        assertTrue(planToolNames.contains("check_installed_apps"))
        assertTrue(planToolNames.contains("inspect_app"))
    }

    @Test
    fun `error memory store persists learned failures in shared preferences`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        com.example.agent.TapMindErrorMemoryStore.clearAll(context)
        com.example.agent.TapMindErrorMemoryStore.recordFailure(
            context = context,
            packageName = "com.example.brokenapp",
            failureNote = "Button #4 unresponsive after 2 taps"
        )
        com.example.agent.TapMindErrorMemoryStore.recordFailure(
            context = context,
            packageName = "com.example.brokenapp",
            failureNote = "Button #4 unresponsive after 2 taps"
        )
        val loaded = com.example.agent.TapMindErrorMemoryStore.loadRecentFailures(context)
        assertEquals(1, loaded.size)
        assertEquals(2, loaded[0].occurrences)
        val formatted = com.example.agent.TapMindErrorMemoryStore.formatMemorySummaryForAi(context)
        assertTrue(formatted.contains("PERSISTENT_ERROR_MEMORY"))
        assertTrue(formatted.contains("com.example.brokenapp (x2)"))
        com.example.agent.TapMindErrorMemoryStore.clearAll(context)
    }

    @Test
    fun `planMode Flash vault caches ranked Flash models independently from Execute Mode`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        com.example.ai.AiProviderConfigStore.init(context)

        val seeded = com.example.ai.AiProviderConfig(
            mode = com.example.ai.AiProviderMode.GROQ_API,
            geminiPlanProfile = com.example.ai.ProviderProfileConfig(
                apiKeys = listOf("AIzaPlanVaultTestKey123456"),
                selectedModel = "",
                cachedFetchedModels = emptyList()
            ),
            geminiTaskProfile = com.example.ai.ProviderProfileConfig(
                apiKeys = listOf("AIzaExecVaultTestKey123456")
            )
        )
        com.example.ai.AiProviderConfigStore.updateAndSave(context, seeded, synchronousCommit = true)

        com.example.ai.AiProviderConfigStore.updateFetchedModelsCacheSafely(
            context = context,
            targetMode = com.example.ai.AiProviderMode.GEMINI_PLAN_MODE,
            fetchedModels = listOf("gemini-2.5-pro", "gemini-2.0-flash", "gemini-3.5-flash"),
            preferredSelectedModelIfBlank = ""
        )
        val after = com.example.ai.AiProviderConfigStore.current()
        assertEquals("gemini-3.5-flash", after.geminiPlanProfile.selectedModel)
        assertEquals("gemini-3.5-flash", after.geminiPlanProfile.cachedFetchedModels.first())
        assertEquals("gemini-4-live", com.example.ai.AiProviderConfigStore.resolveTaskGeminiEndpoint().selectedModel)
        assertEquals("gemini-3.5-flash", com.example.ai.AiProviderConfigStore.resolvePlanGeminiEndpoint().selectedModel)
    }

    @Test
    fun `shared Plan and Execute sync notes accumulate and format cleanly`() {
        com.example.agent.AgentRuntimeState.clearPlanExecuteSyncNotes()
        com.example.ai.GeminiTaskLiveWebSocketEngine.clearSharedPlanRestHistory()

        com.example.agent.AgentRuntimeState.appendPlanExecuteSyncNote("Plan Mode saved 2 tasks for YouTube.")
        com.example.agent.AgentRuntimeState.appendPlanExecuteSyncNote("Execute Mode completed Task #1 cleanly.")
        com.example.ai.GeminiTaskLiveWebSocketEngine.recordSharedSyncNoteInPlanHistory("Execute Mode finished Task #1")

        val formatted = com.example.agent.AgentRuntimeState.getPlanExecuteSyncNotesFormatted(maxNotes = 5)
        assertTrue(formatted.contains("Plan Mode saved 2 tasks for YouTube."))
        assertTrue(formatted.contains("Execute Mode completed Task #1 cleanly."))

        com.example.agent.AgentRuntimeState.clearPlanExecuteSyncNotes()
        com.example.ai.GeminiTaskLiveWebSocketEngine.clearSharedPlanRestHistory()
    }

    @Test
    fun `plan mode custom base url cache persists independently from normal and flash vaults`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        com.example.ai.AiProviderConfigStore.init(context)
        val seed = com.example.ai.AiProviderConfigStore.createDefaultInitialConfig().copy(
            customBaseUrlProfile = com.example.ai.ProviderProfileConfig(
                baseUrl = "https://normal.example.com/v1",
                selectedModel = "normal-only-model",
                cachedFetchedModels = listOf("normal-only-model")
            ),
            geminiPlanProfile = com.example.ai.ProviderProfileConfig(
                baseUrl = com.example.ai.AiProviderConfig.GEMINI_REST_BASE_URL,
                apiKeys = listOf("AIzaFlashVaultKey12345"),
                selectedModel = "gemini-3.5-flash",
                cachedFetchedModels = listOf("gemini-3.5-flash")
            ),
            planModeProviderType = com.example.ai.PlanModeProviderType.CUSTOM_BASE_URL
        )
        com.example.ai.AiProviderConfigStore.updateAndSave(context, seed, synchronousCommit = true)

        com.example.ai.AiProviderConfigStore.updatePlanCustomModelsCacheSafely(
            context = context,
            fetchedModels = listOf("superavon-fast", "superavon-pro"),
            baseUrl = com.example.ai.AiProviderConfig.CUSTOM_BASE_URL,
            preferredSelectedModelIfBlank = "superavon-fast"
        )

        val after = com.example.ai.AiProviderConfigStore.current()
        assertEquals(com.example.ai.PlanModeProviderType.CUSTOM_BASE_URL, after.planModeProviderType)
        assertEquals(com.example.ai.AiProviderConfig.CUSTOM_BASE_URL, after.planCustomBaseUrlProfile.baseUrl)
        assertEquals("superavon-fast", after.planCustomBaseUrlProfile.selectedModel)
        assertEquals(listOf("superavon-fast", "superavon-pro"), after.planCustomBaseUrlProfile.cachedFetchedModels)
        assertEquals("normal-only-model", after.customBaseUrlProfile.selectedModel)
        assertEquals("gemini-3.5-flash", after.geminiPlanProfile.selectedModel)

        val tools = com.example.ai.GeminiTaskLiveWebSocketEngine.buildPlanModeOpenAiTools()
        assertEquals(8, tools.length())
        assertTrue(tools.toString().length < 3500)
        assertTrue(tools.toString().contains("get_detailed_system_state"))
        val firstTool = tools.getJSONObject(0)
        assertEquals("function", firstTool.getString("type"))
        val params = firstTool.getJSONObject("function").getJSONObject("parameters")
        assertEquals("object", params.getString("type"))

        val normalTools = com.example.ai.NormalLiveWebSocketEngine.buildNormalAiToolsJsonArray()
        assertEquals(4, normalTools.length())
        assertTrue(normalTools.toString().length < 4000)
    }

    @Test
    fun `embedded Base URL tool-call parser extracts allowed tools and cleans XML noise`() {
        val allowedPlanTools = setOf(
            "plan_chat_reply",
            "save_task_plan",
            "switch_to_execute_mode",
            "switch_to_normal_mode",
            "web_search_live",
            "check_installed_apps",
            "inspect_app",
            "get_detailed_system_state"
        )

        val savePlanReply = """
            <think>planning steps carefully</think>
            Plan ready hai!
            <tool_call>{"name":"save_task_plan","arguments":{"overviewHindi":"iPhone search plan","replyHindi":"Plan save ho gaya hai.","readyToExecuteNow":false,"tasks":[{"heading":"Open Amazon","detailedPrompt":"Open Amazon and search iPhone","subTasks":["Search iPhone"]}]}}</tool_call>
            <ElicitationsGroup message="Ab kya karein?">
              <Elicitation label="Aage badhein" query="execute mode se karwao"/>
            </ElicitationsGroup>
        """.trimIndent()

        val planCalls = com.example.ai.TapMindDirectAiFallback.extractEmbeddedToolCalls(
            rawText = savePlanReply,
            allowedToolNames = allowedPlanTools,
            idPrefix = "plan_test"
        )
        assertEquals(1, planCalls.size)
        assertEquals("save_task_plan", planCalls[0].second)
        val parsedArgs = kotlinx.serialization.json.Json.parseToJsonElement(planCalls[0].third.toString()) as kotlinx.serialization.json.JsonObject
        val planTurn = com.example.ai.LivePipeProtocol.parseToolCallToLiveTurn(
            toolName = planCalls[0].second,
            args = parsedArgs,
            roundTripMs = 120L,
            stepNumber = 0,
            modelTag = "Plan URL Test",
            batchPrefix = "Test"
        )
        assertTrue(planTurn.isPlanSaved)
        assertEquals(1, planTurn.plannedTasks.size)
        assertFalse(planTurn.switchToExecuteModeRequested)

        val cleanedPlanText = com.example.ai.TapMindDirectAiFallback.cleanBaseUrlAssistantText(
            rawText = savePlanReply,
            allowedToolNames = allowedPlanTools
        )
        assertEquals("Plan ready hai!", cleanedPlanText)
        assertFalse(cleanedPlanText.contains("Elicitation", ignoreCase = true))
        assertFalse(cleanedPlanText.contains("tool_call", ignoreCase = true))
        assertFalse(cleanedPlanText.contains("<think>", ignoreCase = true))

        val switchReply = """
            <tool_call>{"name":"switch_to_execute_mode","arguments":{"replyHindi":"Execute mode mein ja raha hoon."}}</tool_call>
        """.trimIndent()
        val switchCalls = com.example.ai.TapMindDirectAiFallback.extractEmbeddedToolCalls(
            rawText = switchReply,
            allowedToolNames = allowedPlanTools,
            idPrefix = "sw"
        )
        assertEquals(1, switchCalls.size)
        val switchArgs = kotlinx.serialization.json.Json.parseToJsonElement(switchCalls[0].third.toString()) as kotlinx.serialization.json.JsonObject
        val switchTurn = com.example.ai.LivePipeProtocol.parseToolCallToLiveTurn(
            toolName = switchCalls[0].second,
            args = switchArgs,
            roundTripMs = 80L,
            stepNumber = 0,
            modelTag = "Plan URL Test",
            batchPrefix = "Test"
        )
        assertTrue(switchTurn.switchToExecuteModeRequested)
        assertEquals("Execute mode mein ja raha hoon.", switchTurn.chatReplyHindi)

        // Fenced JSON matching NORMAL_EMBEDDED_TOOL_NAMES parses; disallowed tool name is ignored
        val fencedNormal = """
            Opening app:
            ```json
            {"name":"app_control","arguments":{"category":"direct_system","action":"open_app","query":"YouTube"}}
            ```
        """.trimIndent()
        val normalCalls = com.example.ai.TapMindDirectAiFallback.extractEmbeddedToolCalls(
            rawText = fencedNormal,
            allowedToolNames = com.example.ai.NormalLiveWebSocketEngine.NORMAL_EMBEDDED_TOOL_NAMES,
            idPrefix = "norm"
        )
        assertEquals(1, normalCalls.size)
        assertEquals("app_control", normalCalls[0].second)
        assertEquals("Opening app:", com.example.ai.TapMindDirectAiFallback.cleanBaseUrlAssistantText(fencedNormal, com.example.ai.NormalLiveWebSocketEngine.NORMAL_EMBEDDED_TOOL_NAMES))

        val strayJson = """
            ```json
            {"name":"unregistered_fake_tool","arguments":{"x":1}}
            ```
        """.trimIndent()
        val ignoredCalls = com.example.ai.TapMindDirectAiFallback.extractEmbeddedToolCalls(
            rawText = strayJson,
            allowedToolNames = com.example.ai.NormalLiveWebSocketEngine.NORMAL_EMBEDDED_TOOL_NAMES
        )
        assertTrue(ignoredCalls.isEmpty())
    }

    @Test
    fun `explicit execute mode switch gate accepts natural Hinglish causative phrases and blocks edits`() {
        assertTrue(com.example.band.TapMindUtilityEngine.hasExplicitPermissionToSwitchToExecute("execute mode se karwao", false))
        assertTrue(com.example.band.TapMindUtilityEngine.hasExplicitPermissionToSwitchToExecute("execute mode se ka4wao", false))
        assertTrue(com.example.band.TapMindUtilityEngine.hasExplicitPermissionToSwitchToExecute("amazon wala kaam execute mode se krwao", false))
        assertTrue(com.example.band.TapMindUtilityEngine.hasExplicitPermissionToSwitchToExecute("execute mode chalao", true))
        assertTrue(com.example.band.TapMindUtilityEngine.hasExplicitPermissionToSwitchToExecute("ha", true))
        assertTrue(com.example.band.TapMindUtilityEngine.hasExplicitPermissionToSwitchToExecute("ha ji", true))
        assertFalse(com.example.band.TapMindUtilityEngine.hasExplicitPermissionToSwitchToExecute("ha", false))

        assertFalse(com.example.band.TapMindUtilityEngine.hasExplicitPermissionToSwitchToExecute("execute mode mat chalao", true))
        assertFalse(com.example.band.TapMindUtilityEngine.hasExplicitPermissionToSwitchToExecute("plan me aur add karo", true))
        assertFalse(com.example.band.TapMindUtilityEngine.hasExplicitPermissionToSwitchToExecute("execute mode kya hai", true))

        assertTrue(
            com.example.ai.GeminiTaskLiveWebSocketEngine.PLAN_MODE_BASE_URL_TOOL_BRIDGE_PROMPT
                .contains("STRICT PLAN CARD RULE")
        )
        assertTrue(
            com.example.ai.GeminiTaskLiveWebSocketEngine.PLAN_MODE_LIGHTWEIGHT_SYSTEM_PROMPT
                .contains("NEVER type numbered/bulleted plan steps")
        )
    }

    @Test
    fun `sequential milestone verification blocks scroll and null lastStepVerified`() {
        val milestones = listOf("Open Settings", "Enable Dark Mode", "Confirm change")
        val completed = mutableSetOf<Int>()

        // SCROLL must NEVER tick a milestone even if both flags are true
        val scrollOutcome = com.example.agent.TapMindAgentService.verifyAndAdvanceSequentialMilestone(
            milestones = milestones,
            completedMilestones = completed,
            stepNum = 2,
            lastStepConfirmedSuccess = true,
            decision = com.example.ai.AgentActionDecision(
                thought = "Scrolling screen",
                action = com.example.ai.AgentActionType.SCROLL,
                lastStepVerified = true,
                verificationNote = "Scrolled down",
                completedMilestoneIndex = 0
            )
        )
        org.junit.Assert.assertNull(scrollOutcome.advancedMilestoneIndex)
        assertTrue(scrollOutcome.blockedReason.isNotBlank())
        assertTrue(completed.isEmpty())

        // Null lastStepVerified must NEVER tick a non-DONE milestone even with verificationNote
        val nullVerifiedOutcome = com.example.agent.TapMindAgentService.verifyAndAdvanceSequentialMilestone(
            milestones = milestones,
            completedMilestones = completed,
            stepNum = 2,
            lastStepConfirmedSuccess = true,
            decision = com.example.ai.AgentActionDecision(
                thought = "Clicking next without verifying",
                action = com.example.ai.AgentActionType.CLICK,
                lastStepVerified = null,
                verificationNote = "Looks fine maybe",
                completedMilestoneIndex = 0
            )
        )
        org.junit.Assert.assertNull(nullVerifiedOutcome.advancedMilestoneIndex)
        assertTrue(nullVerifiedOutcome.blockedReason.isNotBlank())
        assertTrue(completed.isEmpty())

        // Non-scroll + confirmed + lastStepVerified == true MUST advance
        val validOutcome = com.example.agent.TapMindAgentService.verifyAndAdvanceSequentialMilestone(
            milestones = milestones,
            completedMilestones = completed,
            stepNum = 2,
            lastStepConfirmedSuccess = true,
            decision = com.example.ai.AgentActionDecision(
                thought = "Settings opened, now toggle dark mode",
                action = com.example.ai.AgentActionType.CLICK,
                lastStepVerified = true,
                verificationNote = "Settings title visible",
                completedMilestoneIndex = 0
            )
        )
        assertEquals(0, validOutcome.advancedMilestoneIndex)
        assertEquals("", validOutcome.blockedReason)
        assertEquals(setOf(0), completed)
    }

    @Test
    fun `save_task_plan supports append and clear planOperation with hard-locked planner prompt`() {
        val appendArgs = kotlinx.serialization.json.Json.parseToJsonElement(
            """{"planOperation":"append","overviewHindi":"Extra task","replyHindi":"Add ho gaya — aur kuch add ya edit karna hai ya Execute shuru karoon?","readyToExecuteNow":false,"tasks":[{"heading":"Check Cart","detailedPrompt":"Open cart and verify items","subTasks":["Open cart"]}]}"""
        ) as kotlinx.serialization.json.JsonObject
        val appendTurn = com.example.ai.LivePipeProtocol.parseToolCallToLiveTurn(
            toolName = "save_task_plan",
            args = appendArgs,
            roundTripMs = 50L,
            stepNumber = 0,
            modelTag = "Test",
            batchPrefix = "Test"
        )
        assertTrue(appendTurn.isPlanSaved)
        assertEquals("append", appendTurn.planOperation)
        assertEquals(1, appendTurn.plannedTasks.size)
        assertFalse(appendTurn.switchToExecuteModeRequested)

        val clearArgs = kotlinx.serialization.json.Json.parseToJsonElement(
            """{"planOperation":"clear","replyHindi":"Plan hata diya hai."}"""
        ) as kotlinx.serialization.json.JsonObject
        val clearTurn = com.example.ai.LivePipeProtocol.parseToolCallToLiveTurn(
            toolName = "save_task_plan",
            args = clearArgs,
            roundTripMs = 40L,
            stepNumber = 0,
            modelTag = "Test",
            batchPrefix = "Test"
        )
        assertTrue(clearTurn.isPlanSaved)
        assertEquals("clear", clearTurn.planOperation)
        assertTrue(clearTurn.plannedTasks.isEmpty())

        val light = com.example.ai.GeminiTaskLiveWebSocketEngine.PLAN_MODE_LIGHTWEIGHT_SYSTEM_PROMPT
        assertTrue(light.length < 1200)
        assertTrue(light.contains("HARD-LOCKED Planner"))
        assertTrue(light.contains("LIVE_EXEC_TRUTH"))
    }

    @Test
    fun `plain-text bottom command tags convert detailed steps to Plan Card and leave untagged chat untouched`() {
        val rawTaskReply = """
            ### Quick Steps to Update "Shiv" to "Shiv Singh"
            1. **Open Contacts App:**
               - Launch Contacts (`com.google.android.contacts`)
               - Search for Shiv
            2. **Edit & Save Contact:**
               - Tap Edit button
               - Change name to Shiv Singh and tap Save
            [[SAVE_PLAN_CARD]]
        """.trimIndent()

        val saveTurn = com.example.ai.TapMindDirectAiFallback.parsePlainTextPlanCommandTag(
            rawText = rawTaskReply,
            roundTripMs = 310L,
            modelTag = "Plan URL Test"
        )
        org.junit.Assert.assertNotNull(saveTurn)
        assertTrue(saveTurn!!.isPlanSaved)
        assertEquals("replace", saveTurn.planOperation)
        assertEquals(2, saveTurn.plannedTasks.size)
        assertEquals("Open Contacts App", saveTurn.plannedTasks[0].heading)
        assertEquals(2, saveTurn.plannedTasks[0].subTasks.size)
        assertTrue(saveTurn.plannedTasks[1].detailedPrompt.contains("Shiv Singh"))
        assertFalse(saveTurn.chatReplyHindi.contains("[[SAVE_PLAN_CARD]]"))
        assertFalse(saveTurn.chatReplyHindi.contains("Open Contacts App"))
        assertFalse(saveTurn.switchToExecuteModeRequested)

        val appendTurn = com.example.ai.TapMindDirectAiFallback.parsePlainTextPlanCommandTag(
            rawText = "1. Open WhatsApp\n- Check synced contact name\n[[APPEND_PLAN_CARD]]",
            roundTripMs = 120L,
            modelTag = "Plan URL Test"
        )
        org.junit.Assert.assertNotNull(appendTurn)
        assertEquals("append", appendTurn!!.planOperation)
        assertEquals(1, appendTurn.plannedTasks.size)

        val clearTurn = com.example.ai.TapMindDirectAiFallback.parsePlainTextPlanCommandTag(
            rawText = "Plan cleared.\n[[CLEAR_PLAN_CARD]]",
            roundTripMs = 90L,
            modelTag = "Plan URL Test"
        )
        org.junit.Assert.assertNotNull(clearTurn)
        assertEquals("clear", clearTurn!!.planOperation)
        assertTrue(clearTurn.plannedTasks.isEmpty())

        val execTurn = com.example.ai.TapMindDirectAiFallback.parsePlainTextPlanCommandTag(
            rawText = "Starting now.\n[[EXECUTE_NOW]]",
            roundTripMs = 70L,
            modelTag = "Plan URL Test"
        )
        org.junit.Assert.assertNotNull(execTurn)
        assertTrue(execTurn!!.switchToExecuteModeRequested)
        assertFalse(execTurn.chatReplyHindi.contains("[[EXECUTE_NOW]]"))

        val normalTurn = com.example.ai.TapMindDirectAiFallback.parsePlainTextPlanCommandTag(
            rawText = "Normal mode khol raha hoon.\n[[NORMAL_MODE]]",
            roundTripMs = 60L,
            modelTag = "Plan URL Test"
        )
        org.junit.Assert.assertNotNull(normalTurn)
        assertTrue(normalTurn!!.switchToNormalModeRequested)

        // Untagged normal chat or plain text MUST return null (zero forced parsing / zero hardcoding!)
        org.junit.Assert.assertNull(
            com.example.ai.TapMindDirectAiFallback.parsePlainTextPlanCommandTag(
                rawText = "Namaste! Main theek hoon. 1. Chai peeyo 2. Khush raho",
                roundTripMs = 50L,
                modelTag = "Plan URL Test"
            )
        )
    }

    @Test
    fun `in-app music catalog parsers, Room MusicDao persistence, and Normal AI music tools work offline`() =
        kotlinx.coroutines.runBlocking {
            val context = ApplicationProvider.getApplicationContext<Context>()

            // 1. Audius host + track parser + Internet Archive + custom URL JSON parsers
            val hosts = com.example.music.TapMindMusicCatalogClient.parseAudiusHostDiscovery(
                """{"data":["https://discoveryprovider.audius.co/","http://insecure.ignored","https://audius-dn.example.org"]}"""
            )
            assertEquals(2, hosts.size)
            assertEquals("https://discoveryprovider.audius.co", hosts[0])

            val audiusTracks = com.example.music.TapMindMusicCatalogClient.parseAudiusTracksJson(
                rawJson = """{"data":[{"id":"t99","title":"Sunset Lofi","duration":185,"user":{"name":"Aarav Beats"},"artwork":{"480x480":"https://img.example.com/art.jpg"}}]}""",
                discoveryHost = "https://discoveryprovider.audius.co"
            )
            assertEquals(1, audiusTracks.size)
            assertEquals("aud_t99", audiusTracks[0].trackId)
            assertEquals("Sunset Lofi", audiusTracks[0].title)
            assertEquals("Aarav Beats", audiusTracks[0].artist)
            assertTrue(audiusTracks[0].streamUrl.contains("/v1/tracks/t99/stream"))

            val pickedFile = com.example.music.TapMindMusicCatalogClient.pickPlayableArchiveFile(
                """{"result":[{"name":"cover.jpg"},{"name":"bhajan_audio.mp3","length":"241.8"}]}"""
            )
            assertEquals("bhajan_audio.mp3", pickedFile?.fileName)
            assertEquals(241, pickedFile?.durationSec)

            val multiFiles = com.example.music.TapMindMusicCatalogClient.pickPlayableArchiveFiles(
                """{"result":[{"name":"track1_64kb.mp3","length":"180"},{"name":"01_Kesariya_Lofi.mp3","length":"210","title":"Kesariya Lofi"},{"name":"02_Tum_Hi_Ho.mp3","length":"260"}]}""",
                maxPerItem = 3
            )
            assertEquals(2, multiFiles.size)
            assertEquals("01_Kesariya_Lofi.mp3", multiFiles[0].fileName)
            assertEquals("Kesariya Lofi", multiFiles[0].trackTitle)

            assertTrue(com.example.music.TapMindMusicCatalogClient.isLikelyIndianMusicQuery(""))
            assertTrue(com.example.music.TapMindMusicCatalogClient.isLikelyIndianMusicQuery("Arijit Singh Hindi songs"))
            assertTrue(com.example.music.TapMindMusicCatalogClient.isLikelyIndianMusicQuery("हिंदी गाना"))
            assertFalse(com.example.music.TapMindMusicCatalogClient.isLikelyIndianMusicQuery("Mozart symphony"))

            val defaultLucene = com.example.music.TapMindMusicCatalogClient.buildArchiveLuceneQuery("")
            assertTrue(defaultLucene.contains("hindi") && defaultLucene.contains("bollywood"))
            assertTrue(defaultLucene.contains("mediatype:(audio)"))

            val customTracks = com.example.music.TapMindMusicCatalogClient.parseCustomMusicTracksJson(
                """{"tracks":[{"id":"c1","title":"Focus Rain","artist":"TapMind","durationSec":300,"url":"https://cdn.example.com/rain.mp3"}]}"""
            )
            assertEquals(1, customTracks.size)
            assertEquals("Focus Rain", customTracks[0].title)

            // 2. Room Database v6 MusicDao persistence
            val db = androidx.room.Room.inMemoryDatabaseBuilder(
                context,
                com.example.data.TapMindDatabase::class.java
            ).allowMainThreadQueries().build()
            try {
                val dao = db.musicDao()
                dao.upsertTrack(
                    com.example.data.DownloadedMusicEntity(
                        trackId = "aud_t99",
                        title = "Sunset Lofi",
                        artist = "Aarav Beats",
                        durationSec = 185,
                        artworkUrl = "",
                        streamUrl = "https://discoveryprovider.audius.co/v1/tracks/t99/stream",
                        localFilePath = "/tmp/sunset_lofi.mp3",
                        sourceProvider = com.example.data.DownloadedMusicEntity.PROVIDER_AUDIUS,
                        fileSizeBytes = 3_200_000L
                    )
                )
                val queried = dao.searchOfflineTracks("Sunset")
                assertEquals(1, queried.size)
                assertEquals("aud_t99", queried[0].trackId)
                dao.deleteTrackById("aud_t99")
                assertEquals(0, dao.getAllTracksList().size)
            } finally {
                db.close()
            }

            // 3. Normal AI tools array keeps length 4 and includes music category/actions
            val normalTools = com.example.ai.NormalLiveWebSocketEngine.buildNormalAiToolsJsonArray()
            assertEquals(4, normalTools.length())
            assertTrue(normalTools.toString().contains("play_music"))

            // 4. Virtual browser JS string decoding handles quoted JSON strings cleanly
            assertEquals(
                "{\"ok\":true}",
                com.example.browser.TapMindVirtualBrowserManager.decodeJsStringResult("\"{\\\"ok\\\":true}\"")
            )
        }

    @Test
    fun `exact song matching, Archive multi-file ranking, and same-criteria fallback preserve user intent`() {
        // 1. Hinglish & Devanagari criteria parsing strips filler words cleanly
        val arijitSad = com.example.music.TapMindMusicCatalogClient.parseSongCriteria(
            rawQuery = "Arijit Singh ka sad gaana bajao"
        )
        assertEquals("arijit singh", arijitSad.matchedArtistPhrase)
        assertTrue(arijitSad.criteriaTokens.contains("sad"))
        assertFalse(arijitSad.hasSpecificSongName)

        val specificHindi = com.example.music.TapMindMusicCatalogClient.parseSongCriteria(
            rawQuery = "तुम ही हो गाना बजाओ"
        )
        assertEquals(listOf("tum", "hi", "ho"), specificHindi.songTitleTokens)
        assertTrue(specificHindi.hasSpecificSongName)
        assertTrue(specificHindi.isIndianPreferred)

        val hanuman = com.example.music.TapMindMusicCatalogClient.parseSongCriteria(
            rawQuery = "हनुमान चालीसा चलाओ"
        )
        assertTrue(hanuman.criteriaTokens.contains("chalisa"))
        assertTrue(hanuman.cleanedQuery.contains("hanuman"))

        // 2. Multi-file Archive album picks the exact requested song inside the album first
        val albumJson = """{"result":[
            {"name":"01_Meri_Aashiqui.mp3","length":"240","title":"Meri Aashiqui"},
            {"name":"02_Chahu_Main_Ya_Naa.mp3","length":"255","title":"Chahu Main Ya Naa"},
            {"name":"05_Tum_Hi_Ho.mp3","length":"262","title":"Tum Hi Ho"}
        ]}"""
        val rankedFiles = com.example.music.TapMindMusicCatalogClient.pickPlayableArchiveFiles(
            rawFilesMetaJson = albumJson,
            maxPerItem = 2,
            queryTokens = listOf("tum", "hi", "ho"),
            rawQueryPhrase = "tum hi ho"
        )
        assertEquals(2, rankedFiles.size)
        assertEquals("05_Tum_Hi_Ho.mp3", rankedFiles[0].fileName)

        // 3. Track scoring ranks exact song title strictly above generic mood/cover tracks
        val parsedTumHiHo = com.example.music.TapMindMusicCatalogClient.parseSongCriteria(
            rawQuery = "Tum Hi Ho",
            artistHint = "Arijit Singh",
            criteriaHint = "romantic hindi"
        )
        val unrelatedEdm = com.example.music.TapMindMusicTrack(
            trackId = "edm_1",
            title = "Random EDM Beat",
            artist = "DJ Zero",
            durationSec = 190
        )
        val sameCriteriaOther = com.example.music.TapMindMusicTrack(
            trackId = "arch_2",
            title = "Channa Mereya",
            artist = "Arijit Singh",
            durationSec = 280,
            sourceProvider = com.example.data.DownloadedMusicEntity.PROVIDER_ARCHIVE,
            criteriaTags = "hindi romantic bollywood"
        )
        val exactSong = com.example.music.TapMindMusicTrack(
            trackId = "arch_3",
            title = "Tum Hi Ho",
            artist = "Arijit Singh",
            durationSec = 262,
            sourceProvider = com.example.data.DownloadedMusicEntity.PROVIDER_ARCHIVE,
            criteriaTags = "hindi romantic bollywood"
        )
        val rankedTracks = com.example.music.TapMindMusicCatalogClient.rankAndDedupeTracks(
            tracks = listOf(unrelatedEdm, sameCriteriaOther, exactSong),
            parsed = parsedTumHiHo,
            limit = 5
        )
        assertEquals("arch_3", rankedTracks[0].trackId)
        assertEquals("arch_2", rankedTracks[1].trackId)
        assertTrue(com.example.music.TapMindMusicCatalogClient.isStrongExactMatch(rankedTracks[0], parsedTumHiHo))
        assertFalse(com.example.music.TapMindMusicCatalogClient.isStrongExactMatch(rankedTracks[1], parsedTumHiHo))

        // 4. Same-criteria fallback queries preserve artist + mood/genre + language when exact song missing
        val fallbacks = com.example.music.TapMindMusicCatalogClient.buildCriteriaFallbackQueries(
            com.example.music.TapMindMusicCatalogClient.parseSongCriteria(
                rawQuery = "Raabta Arijit Singh romantic",
                artistHint = "Arijit Singh",
                criteriaHint = "romantic hindi"
            )
        )
        assertTrue(fallbacks.any { it.contains("arijit singh") && it.contains("romantic") })
        assertTrue(fallbacks.any { it.contains("hindi") && it.contains("romantic") })

        // 5. Normal AI app_control schema exposes artist & criteria fields while keeping length 4
        val normalTools = com.example.ai.NormalLiveWebSocketEngine.buildNormalAiToolsJsonArray()
        assertEquals(4, normalTools.length())
        assertTrue(normalTools.toString().contains("\"artist\""))
        assertTrue(normalTools.toString().contains("\"criteria\""))
    }

    @Test
    fun `deepx integration isolates host intents, keeps recording section in band hub, and locks speaker audio`() {
        val context = ApplicationProvider.getApplicationContext<Context>()

        // 1. Recording / NotesPdf is shifted inside SmartBandHubScreen sections
        assertEquals(
            setOf(
                com.example.ui.SmartBandHubSection.BAND_HUB,
                com.example.ui.SmartBandHubSection.CLASS_RECORDING
            ),
            com.example.ui.SmartBandHubSection.entries.toSet()
        )

        // 2. DeepX audio gate strictly refuses output when authorized Mini boost 4 band is disconnected (zero bypass)
        assertFalse(ai.skydive.agent.voice.DeepXBandSpeakerGate.isAuthorizedBandConnected(context))
        org.junit.Assert.assertNull(
            ai.skydive.agent.voice.DeepXBandSpeakerGate.findAuthorizedOutputDevice(context)
        )

        // 2b. Bluetooth A2DP loudspeakers must NEVER be treated as sealed headsets so echo suppression stays active
        assertFalse(
            ai.skydive.agent.voice.DeepXBandSpeakerGate.isSealedHeadsetDeviceType(
                android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
            )
        )
        assertFalse(
            ai.skydive.agent.voice.DeepXBandSpeakerGate.isSealedHeadsetDeviceType(
                android.media.AudioDeviceInfo.TYPE_BLE_SPEAKER
            )
        )
        assertTrue(
            ai.skydive.agent.voice.DeepXBandSpeakerGate.isSealedHeadsetDeviceType(
                android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET
            )
        )
        // Residual loudspeaker echo (RMS 1400 during loud 5000 speaker playback) must NOT false-trigger barge-in
        assertFalse(
            ai.skydive.agent.voice.JarvisLoudAudioEngine.detectAdaptiveBargeIn(
                micRms = 1400.0,
                micZcr = 0.12f,
                speakerRms = 5000.0,
                echoCouplingRatio = 0.24,
                externalHeadsetActive = false
            )
        )

        // 3. DeepXHostBridge launch intents target com.example.MainActivity and emit DeepX tab signal
        val launchIntent = ai.skydive.agent.core.DeepXHostBridge.createLaunchDeepXIntent(
            context = context,
            authorizeVoice = true
        )
        assertEquals("com.example.MainActivity", launchIntent.component?.className)
        assertTrue(launchIntent.getBooleanExtra(ai.skydive.agent.core.DeepXHostBridge.EXTRA_OPEN_DEEPX_TAB, false))

        val beforeTabSig = ai.skydive.agent.core.DeepXHostBridge.openDeepXTabSignal.value
        val beforeVoiceSig = ai.skydive.agent.core.DeepXHostBridge.autoListenSignal.value
        ai.skydive.agent.core.DeepXHostBridge.onHostIntent(launchIntent, isFreshCreate = true)
        assertEquals(beforeTabSig + 1, ai.skydive.agent.core.DeepXHostBridge.openDeepXTabSignal.value)
        assertEquals(beforeVoiceSig + 1, ai.skydive.agent.core.DeepXHostBridge.autoListenSignal.value)
    }

    @Test
    fun `deepx defaults to Gemini Live while keeping Cartesia, Standard, Local, and Offline switchable`() {
        val context = ApplicationProvider.getApplicationContext<Context>()

        // 1. Fresh AgentPrefs defaults active voice provider to Gemini Live ("gemini")
        assertEquals("gemini", ai.skydive.agent.core.AgentPrefs.getActiveVoiceProvider(context))

        // 2. Call-mode router prioritizes Gemini Live by default even if Cartesia is also configured
        assertEquals(
            "gemini_live",
            ai.skydive.agent.voice.VoiceAssistantEngine.resolveLiveCallMode(
                voicePref = "gemini",
                hasGeminiKey = true,
                hasCartesiaConfigured = true,
                hasLocalNeuralConfigured = true
            )
        )
        assertEquals(
            "gemini_live",
            ai.skydive.agent.voice.VoiceAssistantEngine.resolveLiveCallMode(
                voicePref = "auto",
                hasGeminiKey = true,
                hasCartesiaConfigured = true,
                hasLocalNeuralConfigured = true
            )
        )

        // 3. Explicit user switches honor Cartesia, Standard, Local, and Offline immediately
        assertEquals(
            "cartesia",
            ai.skydive.agent.voice.VoiceAssistantEngine.resolveLiveCallMode(
                voicePref = "cartesia",
                hasGeminiKey = true,
                hasCartesiaConfigured = true,
                hasLocalNeuralConfigured = false
            )
        )
        assertEquals(
            "standard",
            ai.skydive.agent.voice.VoiceAssistantEngine.resolveLiveCallMode(
                voicePref = "standard",
                hasGeminiKey = true,
                hasCartesiaConfigured = false,
                hasLocalNeuralConfigured = false
            )
        )
        assertEquals(
            "local_tts",
            ai.skydive.agent.voice.VoiceAssistantEngine.resolveLiveCallMode(
                voicePref = "local_tts",
                hasGeminiKey = true,
                hasCartesiaConfigured = false,
                hasLocalNeuralConfigured = true
            )
        )
        assertEquals(
            "offline",
            ai.skydive.agent.voice.VoiceAssistantEngine.resolveLiveCallMode(
                voicePref = "offline",
                hasGeminiKey = true,
                hasCartesiaConfigured = true,
                hasLocalNeuralConfigured = true
            )
        )

        // 4. NaturalVoicePipeline route resolver prefers Gemini for default/auto & honors user switches
        assertEquals(
            "gemini",
            ai.skydive.agent.voice.NaturalVoicePipeline.resolveVoiceRoute(
                activePref = "auto",
                hasCartesiaKey = true,
                hasCartesiaVoice = true,
                cartesiaEnabled = true,
                hasGeminiKey = true,
                geminiTtsEnabled = true,
                hasLocalNeuralServer = false
            )
        )
        assertEquals(
            "cartesia",
            ai.skydive.agent.voice.NaturalVoicePipeline.resolveVoiceRoute(
                activePref = "cartesia",
                hasCartesiaKey = true,
                hasCartesiaVoice = true,
                cartesiaEnabled = true,
                hasGeminiKey = true,
                geminiTtsEnabled = true,
                hasLocalNeuralServer = false
            )
        )
    }
}
