package com.example

import com.example.agent.AppLauncherHelper
import com.example.agent.TapMindAccessibilityService
import com.example.agent.TapMindVoiceController
import com.example.ai.AgentActionDecision
import com.example.ai.AgentActionType
import com.example.ai.AgentPlanResult
import com.example.ai.AiProviderConfig
import com.example.ai.AiProviderConfigStore
import com.example.ai.AiProviderMode
import com.example.ai.ChainedSubAction
import com.example.ai.SuperAvonAiClient
import com.example.ai.UpfrontInputFieldSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExampleUnitTest {
    @Test
    fun rankModels_returnsOnlyLiveChatModelsWithZeroHardcodedFallback() {
        // Zero hardcoded fallback when live list is empty
        assertTrue(SuperAvonAiClient.rankModels(emptyList()).isEmpty())

        val ranked = SuperAvonAiClient.rankModels(
            listOf(
                "whisper-large-v3-turbo",
                "llama-3.1-8b-instant",
                "llama-3.3-70b-versatile",
                "meta-llama/llama-4-scout-17b-16e-instruct",
                "playai-tts"
            )
        )
        assertEquals(3, ranked.size)
        assertFalse(ranked.any { it.contains("whisper") || it.contains("tts") })
        assertEquals(
            listOf(
                "llama-3.1-8b-instant",
                "llama-3.3-70b-versatile",
                "meta-llama/llama-4-scout-17b-16e-instruct"
            ),
            ranked
        )
    }

    @Test
    fun rankModels_keepsAllUserSelectableGroqChatModels() {
        val ranked = SuperAvonAiClient.rankModels(
            listOf(
                "qwen/qwen3-32b",
                "openai/gpt-oss-120b",
                "llama-3.3-70b-versatile"
            )
        )
        assertEquals(3, ranked.size)
        assertTrue(ranked.contains("qwen/qwen3-32b"))
        assertTrue(ranked.contains("openai/gpt-oss-120b"))
    }

    @Test
    fun aiProviderConfigStore_resolvesSeparateGroqAndGemini4LiveTaskRouting() {
        val cfg = AiProviderConfig(
            mode = AiProviderMode.GROQ_API,
            groqProfile = com.example.ai.ProviderProfileConfig(
                apiKeys = listOf("gsk_test_key_1", "gsk_backup_key_2"),
                selectedModel = "qwen/qwen3-32b"
            ),
            geminiTaskProfile = com.example.ai.ProviderProfileConfig(
                apiKeys = listOf("AQ.test_gemini_key_1", "AIzaTestBackup2")
            )
        )
        // Normal AI & PDF route strictly to Groq with user-selected dynamic model
        val groqResolved = AiProviderConfigStore.resolveEndpoint(cfg)
        assertTrue(groqResolved.useGroqApi)
        assertEquals(AiProviderConfig.GROQ_BASE_URL, groqResolved.baseUrl)
        assertEquals("gsk_test_key_1", groqResolved.apiKey)
        assertEquals("qwen/qwen3-32b", groqResolved.selectedModel)

        // Task Mode routes strictly to hardcoded Gemini 4 Live WebSocket with dedicated Gemini key vault
        val taskResolved = AiProviderConfigStore.resolveTaskGeminiEndpoint(cfg)
        assertFalse(taskResolved.useGroqApi)
        assertEquals(AiProviderMode.GEMINI_TASK_LIVE, taskResolved.mode)
        assertEquals("gemini-4-live", taskResolved.selectedModel)
        assertEquals("AQ.test_gemini_key_1", taskResolved.apiKey)
        assertEquals(2, taskResolved.apiKeys.size)

        // Serialization round-trip preserves both vaults cleanly
        val json = AiProviderConfigStore.serializeConfig(cfg)
        val restored = AiProviderConfigStore.deserializeConfig(json)
        assertEquals("gsk_test_key_1", restored?.groqProfile?.primaryApiKey())
        assertEquals("AQ.test_gemini_key_1", restored?.geminiTaskProfile?.primaryApiKey())
        assertEquals("gemini-4-live", restored?.geminiTaskProfile?.selectedModel)

        // Silent Tool-Only + Plan/Execute Gemini 4 Live engine declares 24 task tools (including music & selective virtual browser!)
        val geminiTools = com.example.ai.GeminiTaskLiveWebSocketEngine.GEMINI_TASK_TOOL_NAMES
        assertEquals(24, geminiTools.size)
        assertFalse(geminiTools.contains("chat_reply"))
        assertTrue(geminiTools.contains("execute_actions"))
        assertTrue(geminiTools.contains("finish_task"))
        assertTrue(geminiTools.contains("check_installed_apps"))
        assertTrue(geminiTools.contains("inspect_screen_vision"))
        assertTrue(geminiTools.contains("web_search_live"))
        assertTrue(geminiTools.contains("mark_on_screen"))
        assertTrue(geminiTools.contains("plan_chat_reply"))
        assertTrue(geminiTools.contains("save_task_plan"))
        assertTrue(geminiTools.contains("switch_to_execute_mode"))
        assertTrue(geminiTools.contains("switch_to_normal_mode"))
        assertTrue(geminiTools.contains("switch_to_plan_mode"))
        assertTrue(geminiTools.contains("music_control"))
        assertTrue(geminiTools.contains("virtual_browser_open"))
        assertTrue(geminiTools.contains("virtual_browser_inspect"))
        assertTrue(geminiTools.contains("virtual_browser_action"))
        assertTrue(geminiTools.contains("virtual_browser_screenshot"))
        assertTrue(geminiTools.contains("virtual_browser_close"))
        assertTrue(com.example.ai.GeminiTaskLiveWebSocketEngine.SILENT_TOOL_ONLY_HEADER.contains("ZERO SPEECH"))
    }

    @Test
    fun extractOtpCodesFromText_detectsFourToEightDigitOtps() {
        val otps1 = TapMindAccessibilityService.extractOtpCodesFromText(
            "Your verification code for login is 482910. Do not share this OTP with anyone."
        )
        assertTrue(otps1.contains("482910"))

        val otps2 = TapMindAccessibilityService.extractOtpCodesFromText(
            "5931 is your One Time Password for transaction."
        )
        assertTrue(otps2.contains("5931"))
    }

    @Test
    fun fullPageScrollAndRealAiControlIntentModels_supportScrollParamsAndControlIntents() {
        val scrollDecision = AgentActionDecision(
            thought = "Scroll down 2 slices (2560px) to reach Option 120",
            action = AgentActionType.SCROLL,
            direction = "DOWN",
            scrollSteps = 2,
            scrollPixels = 2560
        )
        assertEquals(2, scrollDecision.scrollSteps)
        assertEquals(2560, scrollDecision.scrollPixels)

        val closePlan = AgentPlanResult(
            goalSummary = "Close TapMind assistant",
            firstSingleStep = "",
            steps = emptyList(),
            initialActionHint = null,
            modelUsed = "gemini-3.7-flash",
            spokenHindiIntro = "ठीक है दोस्त, मैं बंद हो रहा हूँ।",
            agentControlIntent = com.example.ai.UserAgentControlIntent.CLOSE_AGENT
        )
        assertEquals(com.example.ai.UserAgentControlIntent.CLOSE_AGENT, closePlan.agentControlIntent)

        val adCloseTaskPlan = AgentPlanResult(
            goalSummary = "Close ad popup on screen",
            firstSingleStep = "Tap ad close button",
            steps = listOf("Tap ad close button"),
            initialActionHint = "CLICK",
            modelUsed = "gemini-3.7-flash",
            agentControlIntent = com.example.ai.UserAgentControlIntent.NONE
        )
        assertEquals(com.example.ai.UserAgentControlIntent.NONE, adCloseTaskPlan.agentControlIntent)

        val voiceEval = com.example.ai.VoiceReplyAiEvaluation(
            intent = com.example.ai.UserVoiceReplyIntent.NEW_TASK_OR_INSTRUCTION,
            spokenHindiResponse = "ठीक है, एड बंद कर रहा हूँ।",
            extractedCommand = "ads band karo"
        )
        assertEquals(com.example.ai.UserVoiceReplyIntent.NEW_TASK_OR_INSTRUCTION, voiceEval.intent)
        assertEquals("ads band karo", voiceEval.extractedCommand)
    }

    @Test
    fun voiceController_normalizesEnglishTechTermsIntoClearDevanagariHindi() {
        val normalized = TapMindVoiceController.normalizeToClearDevanagariSpeech(
            "दोस्त मैं Chrome open करके weather search कर रहा हूँ"
        )
        assertTrue(normalized.contains("क्रोम"))
        assertTrue(normalized.contains("ओपन"))
        assertTrue(normalized.contains("मौसम"))
        assertTrue(normalized.contains("सर्च"))
        assertFalse(normalized.contains("Chrome"))
    }

    @Test
    fun resolveExpectedPackage_extractsPackageInsideParenthesesFromInstalledSummary() {
        assertEquals(
            "com.whatsapp",
            AppLauncherHelper.resolveExpectedPackage("WhatsApp (com.whatsapp)")
        )
        assertEquals(
            "com.google.android.youtube",
            AppLauncherHelper.resolveExpectedPackage("YouTube")
        )
        assertEquals(
            "com.google.android.apps.youtube.music",
            AppLauncherHelper.resolveExpectedPackage("YouTube Music")
        )
        assertEquals(
            "com.whatsapp.w4b",
            AppLauncherHelper.resolveExpectedPackage("WhatsApp Business")
        )
        // Must NOT hijack unrelated multi-word app names to hardcoded system packages
        assertEquals(null, AppLauncherHelper.resolveExpectedPackage("Samsung Gallery"))
        assertEquals(null, AppLauncherHelper.resolveExpectedPackage("Google Settings"))

        // Strict isTargetAppAlreadyOpen checks (never falsely skip Chrome when a random WebView or partial string matches)
        assertTrue(AppLauncherHelper.isTargetAppAlreadyOpen("com.android.chrome", "Chrome"))
        assertFalse(AppLauncherHelper.isTargetAppAlreadyOpen("com.example.webviewapp", "Chrome"))
        assertFalse(AppLauncherHelper.isTargetAppAlreadyOpen("com.google.android.apps.youtube.music", "YouTube"))
    }

    @Test
    fun chainedActions_formatsMultiActionBadgeAndSupportsTeleportAndPeek() {
        val decision = AgentActionDecision(
            thought = "Open Chrome and type weather query",
            action = AgentActionType.OPEN_APP,
            appNameOrPackage = "Chrome (com.android.chrome)",
            chainedActions = listOf(
                ChainedSubAction(
                    subAgentName = "SubAgent-1 (Open Chrome)",
                    action = AgentActionType.OPEN_APP,
                    appNameOrPackage = "Chrome (com.android.chrome)"
                ),
                ChainedSubAction(
                    subAgentName = "SubAgent-2 (Type Search)",
                    action = AgentActionType.TYPE,
                    elementId = 4,
                    targetViewIdName = "url_bar",
                    targetLabel = "Search or type web address",
                    text = "Delhi weather today",
                    pressEnter = true
                )
            ),
            extractedMemoryNote = "Searched Delhi weather on Chrome"
        )
        assertTrue(decision.toActionBadge().contains("CHAIN x2"))
        assertEquals("SubAgent-2 (Type Search)", decision.chainedActions[1].subAgentName)
        assertEquals("url_bar", decision.chainedActions[1].targetViewIdName)
        assertEquals("Searched Delhi weather on Chrome", decision.extractedMemoryNote)

        val teleportDecision = AgentActionDecision(
            thought = "Teleport directly to Wifi settings activity",
            action = AgentActionType.OPEN_ACTIVITY,
            appNameOrPackage = "com.android.settings",
            activityName = "com.android.settings.Settings\$WifiSettingsActivity"
        )
        assertTrue(teleportDecision.toActionBadge().startsWith("TELEPORT"))

        val pauseDecision = AgentActionDecision(
            thought = "Pause for user to solve captcha",
            action = AgentActionType.PAUSE_FOR_USER,
            pauseReasonHindi = "दोस्त, कृपया कैप्चा पूरा करें।"
        )
        assertEquals("PAUSED BY AI ⏸️", pauseDecision.toActionBadge())
    }

    @Test
    fun agentPlanResult_supportsUpfrontInputFieldsDeepAppXRayAndSensitivePermission() {
        val plan = AgentPlanResult(
            goalSummary = "Fill form and submit",
            firstSingleStep = "Open Chrome",
            steps = listOf("Open Chrome", "Fill form", "Submit"),
            initialActionHint = "OPEN_APP:Chrome (com.android.chrome)",
            modelUsed = "gemini-3.7-flash",
            milestones = listOf("Open Chrome", "Fill form", "Submit"),
            requestDeepAppInfo = listOf("com.android.chrome"),
            requiredUserInputsUpfront = listOf(
                UpfrontInputFieldSpec(
                    key = "phone_number",
                    labelHindi = "मोबाइल नंबर यहाँ डालें",
                    placeholder = "10 अंकों का नंबर"
                )
            ),
            needsPreTaskPermission = false
        )
        assertFalse(plan.needsPreTaskPermission)
        assertEquals(1, plan.requiredUserInputsUpfront.size)
        assertEquals("phone_number", plan.requiredUserInputsUpfront.first().key)
    }

    @Test
    fun highScrollStepsAndChainedActions_supportedWithoutLowHardcodedCaps() {
        val decision = AgentActionDecision(
            thought = "Scroll 10 slices down and tap final button",
            action = AgentActionType.SCROLL,
            direction = "DOWN",
            scrollSteps = 10,
            scrollPixels = 9500,
            chainedActions = listOf(
                ChainedSubAction(
                    subAgentName = "Sub-1",
                    action = AgentActionType.SCROLL,
                    direction = "DOWN",
                    scrollSteps = 10,
                    scrollPixels = 9500
                ),
                ChainedSubAction(
                    subAgentName = "Sub-2",
                    action = AgentActionType.CLICK,
                    targetLabel = "Confirm",
                    targetViewIdName = "confirm_btn"
                )
            )
        )
        assertEquals(AgentActionType.SCROLL, decision.action)
        assertEquals(10, decision.scrollSteps)
        assertEquals(9500, decision.scrollPixels)
        assertEquals(2, decision.chainedActions.size)
        assertEquals(10, decision.chainedActions[0].scrollSteps)
        assertEquals("confirm_btn", decision.chainedActions[1].targetViewIdName)
        assertEquals("{\"ok\":true}", SuperAvonAiClient.extractJsonString("```json\n{\"ok\":true}\n```"))
    }

    @Test
    fun buildDefaultNextTaskSuggestions_alwaysGeneratesTaskRelatedSuggestionsOnPause() {
        val suggestions = SuperAvonAiClient.buildDefaultNextTaskSuggestions(
            goal = "WhatsApp me privacy settings khol kar read receipts off karo",
            currentPackage = "com.whatsapp",
            remainingMilestones = listOf(
                "Click Privacy option in Settings",
                "Toggle off Read receipts switch"
            ),
            searchKeywords = "Privacy Read receipts"
        )
        assertEquals(3, suggestions.size)
        assertTrue(suggestions.first().contains("Click Privacy option in Settings"))
        assertTrue(suggestions[1].contains("Toggle off Read receipts switch"))
    }

    @Test
    fun detectHeyMindWakeWord_matchesEnglishHindiAndExtractsInlineCommand() {
        val m1 = TapMindVoiceController.detectHeyMindWakeWord("Hey Mind")
        assertTrue(m1.detected)
        assertEquals("", m1.inlineCommand)

        val m2 = TapMindVoiceController.detectHeyMindWakeWord("Hey Mind Chrome open karo")
        assertTrue(m2.detected)
        assertEquals("Chrome open karo", m2.inlineCommand)

        val m3 = TapMindVoiceController.detectHeyMindWakeWord("हे माइंड, यूट्यूब चलाओ")
        assertTrue(m3.detected)
        assertEquals("यूट्यूब चलाओ", m3.inlineCommand)

        val m4 = TapMindVoiceController.detectHeyMindWakeWord("Hello dost aaj mausam kaisa hai")
        assertFalse(m4.detected)
    }

    @Test
    fun aiProviderConfigStore_exposesExclusiveGroqApiRootWithNoHardcodedModel() {
        assertEquals(
            listOf(
                AiProviderMode.GROQ_API,
                AiProviderMode.GEMINI_API,
                AiProviderMode.CUSTOM_BASE_URL,
                AiProviderMode.GEMINI_TASK_LIVE,
                AiProviderMode.GEMINI_PLAN_MODE
            ),
            AiProviderMode.entries
        )

        val groqEp = AiProviderConfigStore.resolveEndpoint(
            AiProviderConfig(
                mode = AiProviderMode.GROQ_API,
                groqProfile = com.example.ai.ProviderProfileConfig(
                    apiKeys = listOf("gsk_primary_key", "gsk_backup_key"),
                    selectedKeyIndex = 0,
                    selectedModel = "openai/gpt-oss-120b"
                )
            )
        )
        assertTrue(groqEp.useGroqApi)
        assertEquals("gsk_primary_key", groqEp.apiKey)
        assertEquals(AiProviderConfig.GROQ_BASE_URL, groqEp.baseUrl)
        assertEquals("openai/gpt-oss-120b", groqEp.selectedModel)

        assertEquals("https://superavon-1.onrender.com/v1", AiProviderConfig.CUSTOM_BASE_URL)
        val defaultCfg = AiProviderConfigStore.createDefaultInitialConfig()
        assertEquals(AiProviderMode.GROQ_API, defaultCfg.mode)

        val customEp = AiProviderConfigStore.resolveEndpoint(
            defaultCfg.copy(
                mode = AiProviderMode.CUSTOM_BASE_URL,
                customBaseUrlProfile = com.example.ai.ProviderProfileConfig(
                    baseUrl = AiProviderConfig.CUSTOM_BASE_URL,
                    selectedModel = "gemini-2.5-flash",
                    cachedFetchedModels = listOf("claude-3.7", "gemini-2.5-flash", "gpt-4o")
                )
            )
        )
        assertFalse(customEp.useGroqApi)
        assertEquals("", customEp.apiKey)
        assertEquals(AiProviderConfig.CUSTOM_BASE_URL, customEp.baseUrl)
        assertEquals("gemini-2.5-flash", customEp.selectedModel)

        val roundTripCustom = AiProviderConfigStore.deserializeConfig(
            AiProviderConfigStore.serializeConfig(
                defaultCfg.copy(
                    mode = AiProviderMode.CUSTOM_BASE_URL,
                    customBaseUrlProfile = com.example.ai.ProviderProfileConfig(
                        baseUrl = AiProviderConfig.CUSTOM_BASE_URL,
                        selectedModel = "gemini-2.5-flash",
                        cachedFetchedModels = listOf("claude-3.7", "gemini-2.5-flash", "gpt-4o")
                    )
                )
            )
        )
        assertEquals(AiProviderMode.CUSTOM_BASE_URL, roundTripCustom?.mode)
        assertEquals("gemini-2.5-flash", roundTripCustom?.customBaseUrlProfile?.selectedModel)
        assertTrue(roundTripCustom?.customBaseUrlProfile?.cachedFetchedModels?.contains("gemini-2.5-flash") == true)

        // New Normal Mode provider: AiProviderMode.GEMINI_API (zero hardcoded model, isolated from Task Mode)
        val geminiNormalCfg = defaultCfg.copy(
            mode = AiProviderMode.GEMINI_API,
            geminiNormalProfile = com.example.ai.ProviderProfileConfig(
                apiKeys = listOf("AIzaSyNormalLiveKey1234567890"),
                selectedKeyIndex = 0,
                selectedModel = "gemini-2.5-pro",
                cachedFetchedModels = listOf("gemini-2.5-flash", "gemini-2.5-pro"),
                baseUrl = AiProviderConfig.GEMINI_REST_BASE_URL
            )
        )
        val geminiEp = AiProviderConfigStore.resolveEndpoint(geminiNormalCfg)
        assertEquals(AiProviderMode.GEMINI_API, geminiEp.mode)
        assertFalse(geminiEp.useGroqApi)
        assertEquals("AIzaSyNormalLiveKey1234567890", geminiEp.apiKey)
        assertEquals(AiProviderConfig.GEMINI_REST_BASE_URL, geminiEp.baseUrl)
        assertEquals("gemini-2.5-pro", geminiEp.selectedModel)

        val roundTripGemini = AiProviderConfigStore.deserializeConfig(
            AiProviderConfigStore.serializeConfig(geminiNormalCfg)
        )
        assertEquals(AiProviderMode.GEMINI_API, roundTripGemini?.mode)
        assertEquals("gemini-2.5-pro", roundTripGemini?.geminiNormalProfile?.selectedModel)
        assertEquals(listOf("gemini-2.5-flash", "gemini-2.5-pro"), roundTripGemini?.geminiNormalProfile?.cachedFetchedModels)

        assertTrue(
            com.example.ai.TapMindDirectAiFallback.buildGeminiModelsListUrl("AIzaTest")
                .contains("/v1beta/models?key=AIzaTest")
        )
        assertTrue(
            com.example.ai.TapMindDirectAiFallback.buildGeminiGenerateContentUrl("models/gemini-2.5-flash", "AIzaTest")
                .contains("/v1beta/models/gemini-2.5-flash:generateContent?key=AIzaTest")
        )
    }

    @Test
    fun strictHindiMaleTts_neverSelectsFemaleOrEnglishVoice() {
        val candidates = listOf(
            com.example.ai.GeminiMaleVoiceTtsEngine.TtsVoiceDescriptor(
                name = "hi-in-x-hia-local",
                language = "hi",
                isNetworkRequired = false
            ),
            com.example.ai.GeminiMaleVoiceTtsEngine.TtsVoiceDescriptor(
                name = "hi-in-x-hib-local",
                language = "hi",
                isNetworkRequired = false
            ),
            com.example.ai.GeminiMaleVoiceTtsEngine.TtsVoiceDescriptor(
                name = "en-in-x-ena-local",
                language = "en",
                isNetworkRequired = false
            ),
            com.example.ai.GeminiMaleVoiceTtsEngine.TtsVoiceDescriptor(
                name = "hi-in-x-hid-local",
                language = "hi",
                isNetworkRequired = false
            ),
            com.example.ai.GeminiMaleVoiceTtsEngine.TtsVoiceDescriptor(
                name = "hi-in-x-hif-local",
                language = "hi",
                isNetworkRequired = false
            )
        )
        assertEquals(
            "hi-in-x-hid-local",
            com.example.ai.GeminiMaleVoiceTtsEngine.selectStrictHindiMaleVoiceName(candidates)
        )

        // When only female voices / default language aliases exist, must NEVER pick any female voice
        val femaleOnly = listOf(
            com.example.ai.GeminiMaleVoiceTtsEngine.TtsVoiceDescriptor(
                name = "hi-in-x-hia-local",
                language = "hi",
                isNetworkRequired = false
            ),
            com.example.ai.GeminiMaleVoiceTtsEngine.TtsVoiceDescriptor(
                name = "hi-in-x-hif-local",
                language = "hi",
                isNetworkRequired = false
            ),
            com.example.ai.GeminiMaleVoiceTtsEngine.TtsVoiceDescriptor(
                name = "hi-IN-language",
                language = "hi",
                isNetworkRequired = false
            ),
            com.example.ai.GeminiMaleVoiceTtsEngine.TtsVoiceDescriptor(
                name = "hi-in-x-cfn-local",
                language = "hi",
                isNetworkRequired = false
            )
        )
        assertEquals(
            null,
            com.example.ai.GeminiMaleVoiceTtsEngine.selectStrictHindiMaleVoiceName(femaleOnly)
        )
        assertTrue(com.example.ai.GeminiMaleVoiceTtsEngine.isKnownFemaleTtsVoice("hi-IN-language"))
        assertTrue(com.example.ai.GeminiMaleVoiceTtsEngine.isKnownFemaleTtsVoice("hi-in-x-cfn-local"))
        assertTrue(com.example.ai.GeminiMaleVoiceTtsEngine.isKnownHindiMaleTtsVoice("hi-in-x-hie-local"))
    }

    @Test
    fun explicitSelfCloseTapMindCommand_onlyMatchesDirectSelfCloseCommands() {
        assertTrue(SuperAvonAiClient.isExplicitSelfCloseTapMindCommand("TapMind close karo"))
        assertTrue(SuperAvonAiClient.isExplicitSelfCloseTapMindCommand("Hey Mind band karo"))
        assertTrue(SuperAvonAiClient.isExplicitSelfCloseTapMindCommand("khud band ho jao"))
        assertTrue(SuperAvonAiClient.isExplicitSelfCloseTapMindCommand("close yourself"))
        assertTrue(SuperAvonAiClient.isExplicitSelfCloseTapMindCommand("टैपमाइंड बंद करो"))

        assertFalse(SuperAvonAiClient.isExplicitSelfCloseTapMindCommand("ads band karo"))
        assertFalse(SuperAvonAiClient.isExplicitSelfCloseTapMindCommand("Hey Mind ads band karo"))
        assertFalse(SuperAvonAiClient.isExplicitSelfCloseTapMindCommand("TapMind Chrome close karo"))
        assertFalse(SuperAvonAiClient.isExplicitSelfCloseTapMindCommand("popup band karo"))
        assertFalse(SuperAvonAiClient.isExplicitSelfCloseTapMindCommand("band karo"))
        assertFalse(SuperAvonAiClient.isExplicitSelfCloseTapMindCommand("close karo"))
        assertFalse(SuperAvonAiClient.isExplicitSelfCloseTapMindCommand("stop"))
    }

    @Test
    fun nanobrowserTurboEngine_supportsInitialActionsMultiBatchAndSmartAutoVision() {
        val sparseSnapshot = com.example.agent.ScreenUiSnapshot(
            packageName = "com.android.chrome",
            elements = emptyList(),
            isSensitiveScreen = false
        )
        assertTrue(sparseSnapshot.needsVisionScreenshot(lastStepFailed = false, identicalScreenCount = 0, stepNum = 1))

        val ownAppSnapshot = com.example.agent.ScreenUiSnapshot(
            packageName = "com.aistudio.tapmind.vqxkpm",
            elements = emptyList(),
            isSensitiveScreen = false,
            isOwnTapMindAppScreen = true
        )
        assertFalse(ownAppSnapshot.needsVisionScreenshot(lastStepFailed = true, identicalScreenCount = 2, stepNum = 4))

        val planWithInitialActions = AgentPlanResult(
            goalSummary = "Open Chrome and search weather",
            firstSingleStep = "Open Chrome",
            steps = listOf("Open Chrome", "Search weather"),
            initialActionHint = "OPEN_APP:Chrome (com.android.chrome)",
            modelUsed = "gemini-3.7-flash",
            initialActions = listOf(
                ChainedSubAction(
                    subAgentName = "Step-1 (OPEN_APP)",
                    action = AgentActionType.OPEN_APP,
                    appNameOrPackage = "Chrome (com.android.chrome)"
                ),
                ChainedSubAction(
                    subAgentName = "Step-2 (TYPE)",
                    action = AgentActionType.TYPE,
                    targetLabel = "Search or type web address",
                    text = "Delhi weather today",
                    pressEnter = true
                )
            )
        )
        assertEquals(2, planWithInitialActions.initialActions.size)
        assertEquals(AgentActionType.OPEN_APP, planWithInitialActions.initialActions[0].action)
        assertEquals(AgentActionType.TYPE, planWithInitialActions.initialActions[1].action)

        val multiActionDecision = AgentActionDecision(
            thought = "Fill email, fill password, and click Login in one turn",
            action = AgentActionType.TYPE,
            elementId = 3,
            text = "user@example.com",
            chainedActions = listOf(
                ChainedSubAction(
                    subAgentName = "Step-1 (TYPE)",
                    action = AgentActionType.TYPE,
                    elementId = 3,
                    text = "user@example.com",
                    pressEnter = false,
                    targetLabel = "Email"
                ),
                ChainedSubAction(
                    subAgentName = "Step-2 (TYPE)",
                    action = AgentActionType.TYPE,
                    elementId = 4,
                    text = "secret123",
                    pressEnter = false,
                    targetLabel = "Password"
                ),
                ChainedSubAction(
                    subAgentName = "Step-3 (CLICK)",
                    action = AgentActionType.CLICK,
                    elementId = 7,
                    targetLabel = "Login"
                )
            )
        )
        assertEquals(3, multiActionDecision.chainedActions.size)
        assertTrue(multiActionDecision.toActionBadge().contains("CHAIN x3"))
    }

    @Test
    fun groqTaskEngine_resolvesModeAndParsesToolBatches() {
        val liveEp = AiProviderConfigStore.resolveEndpoint(
            AiProviderConfig(
                mode = AiProviderMode.GROQ_API,
                groqProfile = com.example.ai.ProviderProfileConfig(
                    apiKeys = listOf("gsk_test_key"),
                    selectedModel = "meta-llama/llama-4-scout-17b-16e-instruct"
                )
            )
        )
        assertTrue(liveEp.useGroqApi)
        assertEquals("meta-llama/llama-4-scout-17b-16e-instruct", liveEp.selectedModel)

        val batchArray = kotlinx.serialization.json.JsonArray(
            listOf(
                kotlinx.serialization.json.JsonObject(
                    mapOf(
                        "action" to kotlinx.serialization.json.JsonPrimitive("CLICK"),
                        "elementId" to kotlinx.serialization.json.JsonPrimitive(5),
                        "targetLabel" to kotlinx.serialization.json.JsonPrimitive("Search")
                    )
                ),
                kotlinx.serialization.json.JsonObject(
                    mapOf(
                        "action" to kotlinx.serialization.json.JsonPrimitive("SCROLL"),
                        "direction" to kotlinx.serialization.json.JsonPrimitive("DOWN")
                    )
                ),
                kotlinx.serialization.json.JsonObject(
                    mapOf(
                        "action" to kotlinx.serialization.json.JsonPrimitive("CLICK"),
                        "elementId" to kotlinx.serialization.json.JsonPrimitive(99)
                    )
                )
            )
        )
        val parsed = com.example.ai.LivePipeProtocol.parseLiveActionsJsonArray(batchArray)
        assertEquals(3, parsed.size)
        assertEquals(AgentActionType.CLICK, parsed[0].action)
        assertEquals(5, parsed[0].elementId)
        assertEquals(AgentActionType.SCROLL, parsed[1].action)
        assertEquals(AgentActionType.CLICK, parsed[2].action)
        assertEquals(99, parsed[2].elementId)

        val upfrontTurn = com.example.ai.LivePipeProtocol.parseToolCallToLiveTurn(
            toolName = "request_upfront_inputs",
            args = mapOf(
                "reasonHindi" to kotlinx.serialization.json.JsonPrimitive("दोस्त, लॉगिन के लिए ईमेल चाहिए।"),
                "fields" to kotlinx.serialization.json.JsonArray(
                    listOf(
                        kotlinx.serialization.json.JsonObject(
                            mapOf(
                                "key" to kotlinx.serialization.json.JsonPrimitive("email"),
                                "labelHindi" to kotlinx.serialization.json.JsonPrimitive("आपका ईमेल आईडी"),
                                "placeholder" to kotlinx.serialization.json.JsonPrimitive("name@example.com")
                            )
                        )
                    )
                )
            ),
            roundTripMs = 120L,
            stepNumber = 1,
            modelTag = "gemini-4-live",
            batchPrefix = "LiveWS"
        )
        assertEquals(1, upfrontTurn.upfrontInputsRequested.size)
        assertEquals("email", upfrontTurn.upfrontInputsRequested.first().key)
        assertTrue(upfrontTurn.upfrontInputsReasonHindi.contains("ईमेल"))
    }

    @Test
    fun livePipeProtocol_compactsHistoricalScreenTextAndParsesGroqModels() {
        val parsedGroqModels = com.example.ai.TapMindDirectAiFallback.parseGroqModelsResponse(
            """{"data":[
                {"id":"whisper-large-v3-turbo","active":true},
                {"id":"llama-3.3-70b-versatile","active":true},
                {"id":"qwen/qwen3-32b","active":true},
                {"id":"disabled-model","active":false}
            ]}"""
        )
        assertTrue(parsedGroqModels.contains("llama-3.3-70b-versatile"))
        assertTrue(parsedGroqModels.contains("qwen/qwen3-32b"))
        assertFalse(parsedGroqModels.contains("whisper-large-v3-turbo"))
        assertFalse(parsedGroqModels.contains("disabled-model"))

        val compacted = com.example.ai.LivePipeProtocol.compactHistoricalScreenText(
            "STEP #3 | APP: com.android.chrome | OK: true\nRESULT: Clicked Search\nLIVE_SCREEN_UI:\n[1] Huge dump..."
        )
        assertTrue(compacted.contains("Clicked Search"))
        assertFalse(compacted.contains("Huge dump"))
    }

    @Test
    fun livePipeProtocol_parsesSmartWaitAndWatchDeepBreakdownAndFullAutonomyActions() {
        val waitTurn = com.example.ai.LivePipeProtocol.parseToolCallToLiveTurn(
            toolName = "wait_and_watch",
            args = mapOf(
                "waitSeconds" to kotlinx.serialization.json.JsonPrimitive(120),
                "waitUntilText" to kotlinx.serialization.json.JsonPrimitive("Open,Uninstall"),
                "reasonHindi" to kotlinx.serialization.json.JsonPrimitive("दोस्त, ऐप डाउनलोड हो रहा है, मैं इंतज़ार कर रहा हूँ।"),
                "completedMilestoneIndex" to kotlinx.serialization.json.JsonPrimitive(2)
            ),
            roundTripMs = 95L,
            stepNumber = 3,
            modelTag = "gemini-3.8-live",
            batchPrefix = "LiveWS"
        )
        assertEquals(AgentActionType.WAIT, waitTurn.decision.action)
        assertEquals(120, waitTurn.decision.waitSeconds)
        assertEquals("Open,Uninstall", waitTurn.decision.waitUntilText)
        assertEquals(2, waitTurn.decision.completedMilestoneIndex)
        assertTrue(waitTurn.decision.toActionBadge().contains("SMART WAIT 120s"))

        val clampedWaitTurn = com.example.ai.LivePipeProtocol.parseToolCallToLiveTurn(
            toolName = "wait_and_watch",
            args = mapOf("waitSeconds" to kotlinx.serialization.json.JsonPrimitive(9999)),
            roundTripMs = 80L,
            stepNumber = 4,
            modelTag = "groq-live",
            batchPrefix = "GroqLive"
        )
        assertEquals(9999, clampedWaitTurn.decision.waitSeconds)

        val deepTurn = com.example.ai.LivePipeProtocol.parseToolCallToLiveTurn(
            toolName = "execute_actions",
            args = mapOf(
                "thought" to kotlinx.serialization.json.JsonPrimitive("Deep plan + long click and normalized tap"),
                "spokenHindi" to kotlinx.serialization.json.JsonPrimitive("मैं पूरा प्लान बनाकर आगे बढ़ रहा हूँ।"),
                "milestones" to kotlinx.serialization.json.JsonArray(
                    listOf(
                        kotlinx.serialization.json.JsonPrimitive("Open Play Store"),
                        kotlinx.serialization.json.JsonPrimitive("Search target app"),
                        kotlinx.serialization.json.JsonPrimitive("Tap Install and wait until Open appears"),
                        kotlinx.serialization.json.JsonPrimitive("Launch installed app")
                    )
                ),
                "updatedMilestones" to kotlinx.serialization.json.JsonArray(
                    listOf(
                        kotlinx.serialization.json.JsonPrimitive("Wait for download to reach 100%"),
                        kotlinx.serialization.json.JsonPrimitive("Tap Open button")
                    )
                ),
                "successCriteria" to kotlinx.serialization.json.JsonPrimitive("Open button visible and app launched"),
                "actions" to kotlinx.serialization.json.JsonArray(
                    listOf(
                        kotlinx.serialization.json.JsonObject(
                            mapOf(
                                "action" to kotlinx.serialization.json.JsonPrimitive("LONG_CLICK"),
                                "elementId" to kotlinx.serialization.json.JsonPrimitive(12),
                                "targetLabel" to kotlinx.serialization.json.JsonPrimitive("Download link"),
                                "targetViewIdName" to kotlinx.serialization.json.JsonPrimitive("dl_link")
                            )
                        ),
                        kotlinx.serialization.json.JsonObject(
                            mapOf(
                                "action" to kotlinx.serialization.json.JsonPrimitive("TAP_XY"),
                                "x" to kotlinx.serialization.json.JsonPrimitive(920),
                                "y" to kotlinx.serialization.json.JsonPrimitive(110)
                            )
                        ),
                        kotlinx.serialization.json.JsonObject(
                            mapOf(
                                "action" to kotlinx.serialization.json.JsonPrimitive("WAIT"),
                                "waitSeconds" to kotlinx.serialization.json.JsonPrimitive(30),
                                "waitUntilText" to kotlinx.serialization.json.JsonPrimitive("Completed")
                            )
                        ),
                        kotlinx.serialization.json.JsonObject(
                            mapOf(
                                "action" to kotlinx.serialization.json.JsonPrimitive("CLICK"),
                                "elementId" to kotlinx.serialization.json.JsonPrimitive(99)
                            )
                        )
                    )
                )
            ),
            roundTripMs = 140L,
            stepNumber = 1,
            modelTag = "gemini-3.8-live",
            batchPrefix = "LiveWS"
        )
        assertEquals(4, deepTurn.milestones.size)
        assertEquals(2, deepTurn.updatedMilestones?.size)
        assertEquals("Open button visible and app launched", deepTurn.successCriteria)
        // Full AI batch is preserved (including follow-up actions after WAIT) so AI is never artificially truncated!
        assertEquals(4, deepTurn.decision.chainedActions.size)
        assertEquals(AgentActionType.LONG_CLICK, deepTurn.decision.chainedActions[0].action)
        assertEquals("dl_link", deepTurn.decision.chainedActions[0].targetViewIdName)
        assertEquals(AgentActionType.TAP_XY, deepTurn.decision.chainedActions[1].action)
        assertEquals(920, deepTurn.decision.chainedActions[1].x)
        assertEquals(110, deepTurn.decision.chainedActions[1].y)
        assertEquals(AgentActionType.WAIT, deepTurn.decision.chainedActions[2].action)
        assertEquals(30, deepTurn.decision.chainedActions[2].waitSeconds)
        assertEquals("Completed", deepTurn.decision.chainedActions[2].waitUntilText)
        assertEquals(AgentActionType.CLICK, deepTurn.decision.chainedActions[3].action)
        assertEquals(99, deepTurn.decision.chainedActions[3].elementId)

        val verifiedEditTurn = com.example.ai.LivePipeProtocol.parseToolCallToLiveTurn(
            toolName = "execute_actions",
            args = mapOf(
                "thought" to kotlinx.serialization.json.JsonPrimitive("Verify previous search and add login step"),
                "lastStepVerified" to kotlinx.serialization.json.JsonPrimitive(true),
                "verificationNote" to kotlinx.serialization.json.JsonPrimitive("Search results loaded properly; next click aligns with goal"),
                "completedMilestoneIndex" to kotlinx.serialization.json.JsonPrimitive(1),
                "addMilestones" to kotlinx.serialization.json.JsonArray(
                    listOf(kotlinx.serialization.json.JsonPrimitive("Handle unexpected promo dialog"))
                ),
                "removeMilestoneIndices" to kotlinx.serialization.json.JsonArray(
                    listOf(kotlinx.serialization.json.JsonPrimitive(3))
                ),
                "planChangeReason" to kotlinx.serialization.json.JsonPrimitive("Already signed in; promo popup appeared"),
                "actions" to kotlinx.serialization.json.JsonArray(
                    listOf(
                        kotlinx.serialization.json.JsonObject(
                            mapOf(
                                "action" to kotlinx.serialization.json.JsonPrimitive("CLICK"),
                                "elementId" to kotlinx.serialization.json.JsonPrimitive(4),
                                "targetLabel" to kotlinx.serialization.json.JsonPrimitive("Close")
                            )
                        )
                    )
                )
            ),
            roundTripMs = 110L,
            stepNumber = 2,
            modelTag = "gemini-3.8-live",
            batchPrefix = "LiveWS"
        )
        assertEquals(true, verifiedEditTurn.decision.lastStepVerified)
        assertTrue(verifiedEditTurn.decision.verificationNote.contains("Search results loaded"))
        assertEquals(listOf("Handle unexpected promo dialog"), verifiedEditTurn.addMilestones)
        assertEquals(listOf(3), verifiedEditTurn.removeMilestoneIndices)
        assertEquals("Already signed in; promo popup appeared", verifiedEditTurn.planChangeReason)

        val finishTurn = com.example.ai.LivePipeProtocol.parseToolCallToLiveTurn(
            toolName = "finish_task",
            args = mapOf(
                "thought" to kotlinx.serialization.json.JsonPrimitive("Alarm 7:00 AM is visibly enabled"),
                "verificationEvidence" to kotlinx.serialization.json.JsonPrimitive("7:00 AM • Alarm set for 8 hours"),
                "completedGoalCheck" to kotlinx.serialization.json.JsonPrimitive("Matches requested 7 AM alarm"),
                "completedMilestoneIndex" to kotlinx.serialization.json.JsonPrimitive(2),
                "summaryHindi" to kotlinx.serialization.json.JsonPrimitive("सुबह 7 बजे का अलार्म सेट हो गया है।")
            ),
            roundTripMs = 90L,
            stepNumber = 4,
            modelTag = "gemini-3.8-live",
            batchPrefix = "LiveWS"
        )
        assertEquals(AgentActionType.DONE, finishTurn.decision.action)
        assertEquals("7:00 AM • Alarm set for 8 hours", finishTurn.decision.verificationEvidence)
        assertEquals("Matches requested 7 AM alarm", finishTurn.decision.verificationNote)
        assertEquals(2, finishTurn.decision.completedMilestoneIndex)
    }

    @Test
    fun directGroqProviderProfile_persistsMultiKeysFailoverOrderAndUserSelectedModel() {
        val original = AiProviderConfig(
            mode = AiProviderMode.GROQ_API,
            groqProfile = com.example.ai.ProviderProfileConfig(
                apiKeys = listOf("gsk_primary_1", "gsk_backup_2", "gsk_backup_3"),
                selectedKeyIndex = 1,
                selectedModel = "moonshotai/kimi-k2-instruct",
                cachedFetchedModels = listOf(
                    "llama-3.3-70b-versatile",
                    "moonshotai/kimi-k2-instruct",
                    "meta-llama/llama-4-scout-17b-16e-instruct"
                )
            )
        )

        // Primary selected index comes first, followed by backup keys for automatic fallback
        assertEquals(
            listOf("gsk_backup_2", "gsk_primary_1", "gsk_backup_3"),
            original.groqProfile.orderedKeysForFailover()
        )

        // JSON round-trip preserves keys, cached models & user's chosen model (NO hardcoded lock!)
        val json = AiProviderConfigStore.serializeConfig(original)
        val restored = AiProviderConfigStore.deserializeConfig(json)!!
        assertEquals(AiProviderMode.GROQ_API, restored.mode)
        assertEquals("moonshotai/kimi-k2-instruct", restored.groqProfile.selectedModel)
        assertEquals(1, restored.groqProfile.selectedKeyIndex)
        assertEquals(3, restored.groqProfile.cachedFetchedModels.size)

        // BuildConfig demo key never leaks placeholder
        val seededDefaults = AiProviderConfigStore.createDefaultInitialConfig()
        assertFalse(seededDefaults.groqProfile.apiKeys.any { it.contains("YOUR_GROQ_API_KEY") })
        val groqBuildKey = AiProviderConfigStore.configuredBuildGroqApiKey()
        if (groqBuildKey.isNotBlank()) {
            assertTrue(seededDefaults.groqProfile.apiKeys.contains(groqBuildKey))
            assertEquals(groqBuildKey, seededDefaults.groqProfile.primaryApiKey())
        }

        // Groq REST URLs & reasoning tag stripper work cleanly
        assertEquals("https://api.groq.com/openai/v1/chat/completions", com.example.ai.TapMindDirectAiFallback.buildChatCompletionsUrl())
        assertEquals("https://api.groq.com/openai/v1/models", com.example.ai.TapMindDirectAiFallback.buildModelsUrl())
        assertEquals("https://api.groq.com/openai/v1/audio/transcriptions", com.example.ai.TapMindDirectAiFallback.buildAudioTranscriptionsUrl())
        assertEquals("Final clean answer", com.example.ai.TapMindDirectAiFallback.stripReasoningThinkTags("<think>internal reasoning</think>\nFinal clean answer"))
    }

    @Test
    fun taskAgentGroqEngine_disables1FpsVideoAndDetectsVisionModels() {
        val taskEngine = com.example.ai.TaskAgentGroqEngine(
            apiKeys = listOf("gsk_test_key"),
            selectedKeyIndex = 0,
            preferredModel = "meta-llama/llama-4-scout-17b-16e-instruct"
        )
        assertFalse(taskEngine.supportsLiveVideoStream)
        assertEquals("meta-llama/llama-4-scout-17b-16e-instruct", taskEngine.connectedModel)
        assertTrue(com.example.ai.TaskAgentGroqEngine.isVisionCapableGroqModel("meta-llama/llama-4-scout-17b-16e-instruct"))
        assertTrue(com.example.ai.TaskAgentGroqEngine.isVisionCapableGroqModel("meta-llama/llama-4-maverick-17b-128e-instruct"))
        assertFalse(com.example.ai.TaskAgentGroqEngine.isVisionCapableGroqModel("llama-3.3-70b-versatile"))
        assertTrue(com.example.ai.LivePipeProtocol.FULL_AUTONOMY_SYSTEM_PROMPT.contains("ZERO-SKIP SCROLL RULE"))
    }

    @Test
    fun sequentialVerificationAndAntiFakeCompletion_guardsPreventJumpingAndFakeDone() {
        // 1. Phone commands are NEVER misclassified as pure chat-only goals
        assertFalse(com.example.ai.LivePipeProtocol.isLikelyPureConversationalGoal("Chrome khol ke weather search karo"))
        assertFalse(com.example.ai.LivePipeProtocol.isLikelyPureConversationalGoal("WhatsApp open karo"))
        assertFalse(com.example.ai.LivePipeProtocol.isLikelyPureConversationalGoal("Settings me WiFi on karo"))
        assertTrue(com.example.ai.LivePipeProtocol.isLikelyPureConversationalGoal("hello dost kaise ho"))

        // 2. Sequential verification lock: must NOT jump over unverified #0 or tick unconfirmed step
        val milestones = listOf("Open Chrome", "Search Delhi weather", "Verify temperature")
        val completed = mutableSetOf<Int>()

        // Attempting to jump directly to #1 while #0 is active -> BLOCKED!
        val jumpAttempt = com.example.agent.TapMindAgentService.verifyAndAdvanceSequentialMilestone(
            milestones = milestones,
            completedMilestones = completed,
            stepNum = 2,
            lastStepConfirmedSuccess = false,
            decision = AgentActionDecision(
                thought = "Jump straight to search",
                action = AgentActionType.TYPE,
                lastStepVerified = true,
                completedMilestoneIndex = 1
            )
        )
        assertTrue(jumpAttempt.wasOutOfOrderJump)
        assertTrue(jumpAttempt.blockedReason.isNotBlank())
        assertTrue(completed.isEmpty())

        // Attempting to mark #0 complete when lastStepConfirmedSuccess == false -> BLOCKED!
        val unconfirmedZero = com.example.agent.TapMindAgentService.verifyAndAdvanceSequentialMilestone(
            milestones = milestones,
            completedMilestones = completed,
            stepNum = 2,
            lastStepConfirmedSuccess = false,
            decision = AgentActionDecision(
                thought = "Claiming Chrome opened without confirmation",
                action = AgentActionType.CLICK,
                lastStepVerified = true,
                completedMilestoneIndex = 0
            )
        )
        assertFalse(unconfirmedZero.wasOutOfOrderJump)
        assertTrue(unconfirmedZero.blockedReason.isNotBlank())
        assertFalse(0 in completed)

        // Marking #0 complete when AI itself says lastStepVerified == false -> BLOCKED!
        val aiRejectedZero = com.example.agent.TapMindAgentService.verifyAndAdvanceSequentialMilestone(
            milestones = milestones,
            completedMilestones = completed,
            stepNum = 2,
            lastStepConfirmedSuccess = true,
            decision = AgentActionDecision(
                thought = "Screen changed to wrong dialog",
                action = AgentActionType.BACK,
                lastStepVerified = false,
                completedMilestoneIndex = 0
            )
        )
        assertTrue(aiRejectedZero.blockedReason.isNotBlank())
        assertFalse(0 in completed)

        // Marking #0 complete ONLY when BOTH mechanical confirmation & AI verification pass -> ADVANCED to #1!
        val validZero = com.example.agent.TapMindAgentService.verifyAndAdvanceSequentialMilestone(
            milestones = milestones,
            completedMilestones = completed,
            stepNum = 2,
            lastStepConfirmedSuccess = true,
            decision = AgentActionDecision(
                thought = "Chrome opened cleanly; now type query",
                action = AgentActionType.TYPE,
                lastStepVerified = true,
                verificationNote = "Chrome URL bar visible",
                completedMilestoneIndex = 0
            )
        )
        assertEquals("", validZero.blockedReason)
        assertEquals(0, validZero.advancedMilestoneIndex)
        assertEquals(setOf(0), completed)

        // 3. Strict anti-fake-complete evidence verification
        assertFalse(
            com.example.agent.TapMindAgentService.verifyEvidenceAgainstLiveScreenStrict(
                evidenceText = "Chrome opened done successfully",
                packageName = "com.android.chrome",
                visibleLabels = listOf("Search or type URL", "Google", "Discover")
            )
        )
        assertFalse(
            com.example.agent.TapMindAgentService.verifyEvidenceAgainstLiveScreenStrict(
                evidenceText = "Delhi weather 34°C Sunny shown",
                packageName = "com.android.chrome",
                visibleLabels = listOf("Search or type URL", "Google", "Chrome")
            )
        )
        assertTrue(
            com.example.agent.TapMindAgentService.verifyEvidenceAgainstLiveScreenStrict(
                evidenceText = "Delhi weather 34°C Sunny visible",
                packageName = "com.android.chrome",
                visibleLabels = listOf("Delhi weather", "34°C", "Sunny", "Humidity 42%")
            )
        )
    }

    @Test
    fun scrollLoopBreaker_detectsOscillationAndConsecutiveScrollLoops() {
        // 1-2 scrolls in a row should NOT trigger the hard block (allows normal page exploration)
        assertFalse(
            com.example.agent.TapMindAgentService.hasScrollLoopOrOscillation(
                directions = listOf("DOWN", "DOWN"),
                consecutiveCount = 2
            )
        )

        // Oscillating DOWN -> UP -> DOWN across 3 scrolls triggers hard scroll-loop breaker
        assertTrue(
            com.example.agent.TapMindAgentService.hasScrollLoopOrOscillation(
                directions = listOf("DOWN", "UP", "DOWN"),
                consecutiveCount = 3
            )
        )

        // 4+ consecutive same-direction scrolls without clicking/acting also triggers breaker
        assertTrue(
            com.example.agent.TapMindAgentService.hasScrollLoopOrOscillation(
                directions = listOf("DOWN", "DOWN", "DOWN", "DOWN"),
                consecutiveCount = 4
            )
        )

        // Single direction for 3 scrolls is allowed (long list scanning) until 4th consecutive scroll
        assertFalse(
            com.example.agent.TapMindAgentService.hasScrollLoopOrOscillation(
                directions = listOf("DOWN", "DOWN", "DOWN"),
                consecutiveCount = 3
            )
        )
    }

    @Test
    fun taskCompletionGuard_blocksQueryEchoFakeCompleteAndAlwaysAnnouncesCompletion() {
        // Merely echoing typed query text from an editable input box must be BLOCKED (zero hardcoding!)
        assertFalse(
            com.example.agent.TapMindAgentService.verifyEvidenceAgainstLiveScreenStrict(
                evidenceText = "Delhi weather",
                packageName = "com.android.chrome",
                visibleLabels = listOf("Delhi weather", "Search"),
                editableLabels = listOf("Delhi weather"),
                alreadySearchedQuery = "Delhi weather"
            )
        )

        // Genuine non-editable result text on screen passes cleanly
        assertTrue(
            com.example.agent.TapMindAgentService.verifyEvidenceAgainstLiveScreenStrict(
                evidenceText = "34°C Mostly Sunny Humidity 42%",
                packageName = "com.android.chrome",
                visibleLabels = listOf("Delhi weather", "34°C", "Mostly Sunny", "Humidity 42%"),
                editableLabels = listOf("Delhi weather"),
                alreadySearchedQuery = "Delhi weather"
            )
        )

        // Guaranteed Hindi completion announcement even if raw spokenHindi is blank or omits completion words
        val emptyFallback = com.example.agent.TapMindAgentService.buildCompletionAnnouncementHindi(
            rawSpokenHindi = "",
            thought = "Done",
            activeGoal = "Open YouTube"
        )
        assertTrue(emptyFallback.contains("पूरा"))

        val partialSpoken = com.example.agent.TapMindAgentService.buildCompletionAnnouncementHindi(
            rawSpokenHindi = "मौसम 34 डिग्री है।",
            thought = "Done",
            activeGoal = "Check weather"
        )
        assertTrue(partialSpoken.contains("पूरा"))
    }

    @Test
    fun smartBandHardwareLockAndWavHeaderParser_workAccurately() {
        // When hardware lock is ON and M3 Band MAC is bound, only matching band passes
        assertTrue(
            com.example.band.TapMindBluetoothBandManager.matchesAuthorizedBand(
                deviceName = "M3",
                deviceAddress = "AA:BB:CC:11:22:33",
                authorizedName = "M3",
                authorizedAddress = "AA:BB:CC:11:22:33",
                hardwareLockEnabled = true
            )
        )
        assertFalse(
            com.example.band.TapMindBluetoothBandManager.matchesAuthorizedBand(
                deviceName = "Other Speaker",
                deviceAddress = "FF:EE:DD:99:88:77",
                authorizedName = "M3",
                authorizedAddress = "AA:BB:CC:11:22:33",
                hardwareLockEnabled = true
            )
        )

        // Valid 44-byte RIFF/WAVE header parses exact PCM sample rate, channels, bits & data length
        val wav = java.nio.ByteBuffer.allocate(60).order(java.nio.ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(52)
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16)
            putShort(1) // PCM
            putShort(1) // Mono
            putInt(22050)
            putInt(44100)
            putShort(2)
            putShort(16)
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(16)
            put(ByteArray(16))
        }.array()
        val parsed = com.example.band.TapMindBandAudioEngine.parseWavHeader(wav)
        assertEquals(22050, parsed?.sampleRate)
        assertEquals(1, parsed?.channels)
        assertEquals(16, parsed?.bitsPerSample)
        assertEquals(44, parsed?.dataOffset)
        assertEquals(16, parsed?.dataLength)
    }

    @Test
    fun normalAiUtilities_parseTimersTranslatorMemoryAndLectureNotesJson() {
        val studyTimer = com.example.band.TapMindUtilityEngine.parseTimerCommand("25 minute ka study timer lagao")
        assertEquals(25 * 60, studyTimer?.durationSeconds)
        assertEquals("Study Timer", studyTimer?.label)

        val cancelTimer = com.example.band.TapMindUtilityEngine.parseTimerCommand("timer cancel karo")
        assertTrue(cancelTimer?.isCancelRequest == true)

        assertEquals(
            com.example.agent.TranslatorDirection.HI_TO_EN,
            com.example.band.TapMindUtilityEngine.parseTranslatorToggleCommand("hindi to english translator on karo")
        )
        assertEquals(
            com.example.agent.TranslatorDirection.OFF,
            com.example.band.TapMindUtilityEngine.parseTranslatorToggleCommand("translator band karo")
        )

        val (cleanReply, extractedMem) = com.example.ai.TapMindNormalAiEngine.extractAndStripMemoryDirectives(
            "बिल्कुल राहुल, मैं याद रखूँगा कि आप NEET की तैयारी कर रहे हैं।\n[MEMORY_SAVE: Target Exam=NEET 2026]"
        )
        assertFalse(cleanReply.contains("MEMORY_SAVE"))
        assertEquals(listOf("Target Exam" to "NEET 2026"), extractedMem)

        val notes = com.example.notes.NotesPdfGenerator.parseStructuredNotesJson(
            """```json
            {"title":"Newton Laws of Motion","subject":"Physics","keyHighlights":["Inertia","F = ma"],"bulletPoints":["First law defines inertia"],"definitionsOrFormulas":["F = m * a"],"revisionQa":["Q: Unit of force? A: Newton"],"spokenSummaryHindi":"न्यूटन के नियमों के शॉर्ट नोट्स तैयार हैं।"}
            ```"""
        )
        assertEquals("Newton Laws of Motion", notes.title)
        assertEquals("Physics", notes.subject)
        assertTrue(notes.toReadableMarkdown().contains("F = m * a"))
    }

    @Test
    fun intentRouter_parsesTaskAndNormalJsonStrictlyWithoutHardcoding() {
        val taskDecision = com.example.ai.TapMindIntentRouter.parseIntentRouteJson(
            """```json
            {"route":"TASK","reason":"User wants to open WhatsApp and message Rahul"}
            ```"""
        )
        assertEquals(com.example.ai.AutoRouteTarget.TASK, taskDecision.target)
        assertTrue(taskDecision.reason.contains("WhatsApp"))

        val normalDecision = com.example.ai.TapMindIntentRouter.parseIntentRouteJson(
            """{"route":"NORMAL","reason":"General science question about black holes"}"""
        )
        assertEquals(com.example.ai.AutoRouteTarget.NORMAL, normalDecision.target)
        assertTrue(normalDecision.reason.contains("black holes"))

        val bareTokenFallback = com.example.ai.TapMindIntentRouter.parseIntentRouteJson("TASK")
        assertEquals(com.example.ai.AutoRouteTarget.TASK, bareTokenFallback.target)
    }

    @Test
    fun normalGroqEngineAndSeparatedHistories_areConfiguredProperly() {
        assertEquals("https://api.groq.com/openai/v1", com.example.ai.AiProviderConfig.GROQ_BASE_URL)
        // Zero hardcoded default model — live models are always fetched from /models
        assertEquals("", com.example.ai.AiProviderConfigStore.createDefaultInitialConfig().selectedModel)
        assertEquals("Fetch Live Model", com.example.ai.AiProviderConfig.shortModelDisplayName(""))

        // Live /models JSON parser discovers both chat and Whisper audio models dynamically
        val sampleModelsJson = """
            {"data":[
              {"id":"custom-live-chat-model","active":true},
              {"id":"whisper-live-v3","active":true},
              {"id":"inactive-model","active":false}
            ]}
        """.trimIndent()
        val allLiveIds = com.example.ai.TapMindDirectAiFallback.parseAllActiveGroqModelIds(sampleModelsJson)
        assertEquals(listOf("custom-live-chat-model", "whisper-live-v3"), allLiveIds)
        val chatOnlyIds = com.example.ai.TapMindDirectAiFallback.parseGroqModelsResponse(sampleModelsJson)
        assertEquals(listOf("custom-live-chat-model"), chatOnlyIds)

        // HTTP 404 model-not-found detection triggers automatic live-model recovery
        val err404 = com.example.ai.TapMindDirectAiFallback.GroqHttpException(
            statusCode = 404,
            rawBody = """{"error":{"message":"The model `llama-3.3-70b-versatile` does not exist or you do not have access to it.","code":"model_not_found"}}""",
            message = "HTTP 404: The model `llama-3.3-70b-versatile` does not exist or you do not have access to it."
        )
        assertTrue(com.example.ai.TapMindDirectAiFallback.isModelUnavailableError(err404))
        val err429 = com.example.ai.TapMindDirectAiFallback.GroqHttpException(
            statusCode = 429,
            rawBody = """{"error":{"message":"Rate limit reached"}}""",
            message = "HTTP 429: Rate limit reached"
        )
        assertFalse(com.example.ai.TapMindDirectAiFallback.isModelUnavailableError(err429))

        val taskSession = com.example.data.ChatSessionEntity(
            title = "Open YouTube",
            modeType = com.example.data.ChatSessionEntity.MODE_TASK
        )
        val normalSession = com.example.data.ChatSessionEntity(
            title = "Live Physics Chat",
            modeType = com.example.data.ChatSessionEntity.MODE_NORMAL
        )
        assertEquals("TASK", taskSession.modeType)
        assertEquals("NORMAL", normalSession.modeType)
        assertTrue(taskSession.modeType != normalSession.modeType)

        // Strict Mini boost 4 hardware lock active by default until verified MAC connects
        val defaultBandState = com.example.band.BluetoothBandState()
        assertTrue(defaultBandState.hardwareLockEnabled)
        assertFalse(defaultBandState.isAppUnlockedForBand)
        assertFalse(defaultBandState.isAudioOutputPermitted)
    }

    @Test
    fun taskModeGroqEngineAndLiveGoogleSearch_wiredInBothModes() {
        // 1. Live Web Search uses `web_search_live` tool name
        assertEquals("web_search_live", com.example.ai.TapMindLiveGoogleSearchEngine.TOOL_NAME_WEB_SEARCH)
        val searchTool = com.example.ai.TapMindLiveGoogleSearchEngine.buildWebSearchToolDeclaration()
        assertTrue(searchTool.toString().isNotBlank())

        // 2. Task Mode Groq Engine registers all 13 OpenAI tools (including on-demand skills)
        val toolNames = com.example.ai.TaskAgentGroqEngine.TASK_TOOL_NAMES
        assertEquals(13, toolNames.size)
        assertTrue(toolNames.contains("execute_actions"))
        assertTrue(toolNames.contains("place_call"))
        assertTrue(toolNames.contains("send_sms_message"))
        assertTrue(toolNames.contains("device_clipboard"))
        assertTrue(toolNames.contains("web_search_live"))
        assertTrue(toolNames.contains("inspect_screen_vision"))
        assertTrue(toolNames.contains("check_installed_apps"))
        assertTrue(toolNames.contains("inspect_app"))

        // 3. Task Mode system prompt explicitly documents web_search_live and on-demand skills
        assertTrue(com.example.ai.LivePipeProtocol.FULL_AUTONOMY_SYSTEM_PROMPT.contains("web_search_live"))
        assertTrue(com.example.ai.LivePipeProtocol.FULL_AUTONOMY_SYSTEM_PROMPT.contains("inspect_screen_vision"))
        assertTrue(com.example.ai.LivePipeProtocol.FULL_AUTONOMY_SYSTEM_PROMPT.contains("check_installed_apps"))

        // 4. Tier-2 Direct Live Web parsers (Google News RSS & DuckDuckGo HTML) and AI Rescue JSON parser work accurately
        val rssXml = """
            <rss><channel>
              <item>
                <title>India vs Australia 2nd Test Live Score &amp; Updates</title>
                <link>https://news.google.com/articles/demo</link>
                <pubDate>Sun, 13 Dec 2026 06:00:00 GMT</pubDate>
                <source url="https://espncricinfo.com">ESPNcricinfo</source>
              </item>
            </channel></rss>
        """.trimIndent()
        val parsedRss = com.example.ai.TapMindLiveGoogleSearchEngine.parseGoogleNewsRssXml(rssXml)
        assertEquals(1, parsedRss.size)
        assertEquals("India vs Australia 2nd Test Live Score & Updates", parsedRss.first().title)
        assertEquals("ESPNcricinfo", parsedRss.first().source)

        val ddgHtml = """
            <div class="result">
              <a class="result__a" href="https://www.cricbuzz.com">Live Cricket Score - Today&#39;s Matches</a>
              <a class="result__snippet">IND vs AUS live match schedule &amp; commentary today.</a>
            </div>
        """.trimIndent()
        val parsedDdg = com.example.ai.TapMindLiveGoogleSearchEngine.parseDuckDuckGoHtml(ddgHtml)
        assertEquals(1, parsedDdg.size)
        assertTrue(parsedDdg.first().title.contains("Today's Matches"))
        assertTrue(parsedDdg.first().snippet.contains("IND vs AUS"))

        val rescue = com.example.ai.TapMindLiveGoogleSearchEngine.parseRescueEvaluationJson(
            """```json
            {"needsLiveSearch":true,"searchQuery":"today live cricket match schedule India","reason":"AI refused live match query"}
            ```"""
        )
        assertEquals(true, rescue?.needsLiveSearch)
        assertEquals("today live cricket match schedule India", rescue?.searchQuery)

        val dynamicPauseSuggestions = com.example.ai.TapMindLiveGoogleSearchEngine.parsePauseSuggestionsJson(
            """{"suggestions":["Open 2048 game first link","Search 2048 tips on Chrome","Play 2048 fullscreen"]}"""
        )
        assertEquals(3, dynamicPauseSuggestions.size)
        assertEquals("Open 2048 game first link", dynamicPauseSuggestions.first())

        // 5. Runtime state cleanly tracks persistent Task Live WS and Live Google Search independently of Normal Live WS
        val defaultState = com.example.agent.AgentLiveState()
        assertFalse(defaultState.isTaskLiveWsConnected)
        assertFalse(defaultState.isTaskLiveWsConnecting)
        assertFalse(defaultState.isTaskLiveVoiceLoopActive)
        assertEquals("", defaultState.liveGoogleSearchStatus)
    }

    @Test
    fun upfrontDocumentVaultAndAutoOtpCapture_workEndToEnd() {
        // 1. Pre-task Upfront Document & Text fields parsing
        val fieldsArray = kotlinx.serialization.json.JsonArray(
            listOf(
                kotlinx.serialization.json.JsonObject(
                    mapOf(
                        "key" to kotlinx.serialization.json.JsonPrimitive("aadhaar_pdf"),
                        "labelHindi" to kotlinx.serialization.json.JsonPrimitive("आधार कार्ड PDF / फोटो"),
                        "placeholder" to kotlinx.serialization.json.JsonPrimitive("Aadhaar.pdf"),
                        "fieldType" to kotlinx.serialization.json.JsonPrimitive("DOCUMENT")
                    )
                ),
                kotlinx.serialization.json.JsonObject(
                    mapOf(
                        "key" to kotlinx.serialization.json.JsonPrimitive("full_name"),
                        "labelHindi" to kotlinx.serialization.json.JsonPrimitive("आपका पूरा नाम"),
                        "fieldType" to kotlinx.serialization.json.JsonPrimitive("TEXT")
                    )
                )
            )
        )
        val parsedFields = com.example.ai.LivePipeProtocol.parseUpfrontInputsArray(fieldsArray)
        assertEquals(2, parsedFields.size)
        assertTrue(parsedFields[0].isDocument)
        assertEquals("DOCUMENT", parsedFields[0].fieldType)
        assertFalse(parsedFields[1].isDocument)
        assertEquals("TEXT", parsedFields[1].fieldType)

        // 2. Permanent Saved Document Vault JSON round-trip serialization
        val vaultSample = mapOf(
            "aadhaar_pdf" to com.example.agent.SavedDocumentRecord(
                key = "aadhaar_pdf",
                labelHindi = "Aadhaar",
                displayName = "my_aadhaar.pdf",
                mimeType = "application/pdf",
                localFilePath = "/data/user/0/tapmind/files/tapmind_doc_vault/aadhaar.pdf",
                savedAtMs = 1700000000000L
            )
        )
        val encoded = com.example.agent.AgentRuntimeState.serializeDocumentsMap(vaultSample)
        val decoded = com.example.agent.AgentRuntimeState.deserializeDocumentsMap(encoded)
        assertEquals(1, decoded.size)
        assertEquals("my_aadhaar.pdf", decoded["aadhaar_pdf"]?.displayName)
        assertEquals("application/pdf", decoded["aadhaar_pdf"]?.mimeType)

        // 3. Enhanced Auto-OTP extraction (G-prefix, hyphenated, bank SMS, year filtering)
        val googleOtp = com.example.agent.TapMindAccessibilityService.extractOtpCodesFromText(
            "G-482910 is your Google verification code."
        )
        assertTrue(googleOtp.contains("482910"))

        val hyphenOtp = com.example.agent.TapMindAccessibilityService.extractOtpCodesFromText(
            "Your login OTP code is 739-204 valid for 5 mins."
        )
        assertTrue(hyphenOtp.contains("739204"))

        val yearOnly = com.example.agent.TapMindAccessibilityService.extractOtpCodesFromText(
            "Meeting scheduled for December 2026 in Delhi."
        )
        assertTrue(yearOnly.isEmpty())

        // 4. Full Autonomy prompt enforces Auto-OTP and Pre-Task Document Vault rules
        assertTrue(com.example.ai.LivePipeProtocol.FULL_AUTONOMY_SYSTEM_PROMPT.contains("SAVED_DOCUMENTS_VAULT"))
        assertTrue(com.example.ai.LivePipeProtocol.FULL_AUTONOMY_SYSTEM_PROMPT.contains("AUTO-OTP"))
    }

    @Test
    fun unconstrainedNotesPdf_geminiMaleVoiceChunking_andZeroHardcodedLimits() {
        // 1. Dynamic Notes PDF supports arbitrary AI-chosen headings and unlimited points
        val dynamicJson = """
            {
              "title": "Electrostatics & Gauss Law Full Lecture Notes",
              "subject": "Physics Class 12",
              "summary": "Complete breakdown of electric flux, Gaussian surfaces, and derivations discussed in class.",
              "sections": [
                {
                  "heading": "Core Concept of Electric Flux",
                  "points": [
                    "Flux Phi = E · A = E A cos(theta) measures field lines crossing an area.",
                    "SI unit is N·m^2/C and it is a scalar quantity."
                  ]
                },
                {
                  "heading": "Gauss Law Derivation & Applications",
                  "points": [
                    "Total flux through any closed surface equals q_enclosed / epsilon_0.",
                    "For an infinite line charge, E = lambda / (2 * pi * epsilon_0 * r).",
                    "For a thin infinite sheet, E = sigma / (2 * epsilon_0), independent of distance."
                  ]
                }
              ]
            }
        """.trimIndent()
        val parsed = com.example.notes.NotesPdfGenerator.parseStructuredNotesJson(dynamicJson)
        assertEquals("Electrostatics & Gauss Law Full Lecture Notes", parsed.title)
        assertEquals(2, parsed.resolvedSections().size)
        assertEquals("Core Concept of Electric Flux", parsed.resolvedSections()[0].heading)
        assertEquals(3, parsed.resolvedSections()[1].points.size)
        assertTrue(parsed.toReadablePreview().contains("GAUSS LAW DERIVATION & APPLICATIONS"))

        // 2. Gemini Male Voice TTS chunks long paragraphs seamlessly with zero truncation
        val longReply = buildString {
            repeat(15) { i ->
                append("यह पैराग्राफ नंबर ${i + 1} है जिसमें विस्तार से पूरी जानकारी बिना किसी कटौती के समझाई गई है। ")
            }
        }
        val chunks = com.example.ai.GeminiMaleVoiceTtsEngine.chunkTextForSeamlessSpeech(longReply)
        assertTrue(chunks.size >= 2)
        val rejoined = chunks.joinToString(" ")
        assertTrue(rejoined.contains("पैराग्राफ नंबर 1"))
        assertTrue(rejoined.contains("पैराग्राफ नंबर 15"))
        assertEquals(24_000, com.example.ai.GeminiMaleVoiceTtsEngine.parseSampleRateFromMime("audio/L16;codec=pcm;rate=24000"))

        // 3. Hardcoded max 12 words cap is removed from LivePipeProtocol
        assertFalse(com.example.ai.LivePipeProtocol.FULL_AUTONOMY_SYSTEM_PROMPT.contains("max 12 words"))
    }

    @Test
    fun heyRemindWakeWordAndVoiceNoiseFilter_workAccurately() {
        val r1 = TapMindVoiceController.detectHeyMindWakeWord("Hey Mind")
        assertTrue(r1.detected)
        assertEquals("", r1.inlineCommand)

        val r2 = TapMindVoiceController.detectHeyMindWakeWord("Hey Mind Chrome open karo")
        assertTrue(r2.detected)
        assertEquals("Chrome open karo", r2.inlineCommand)

        val r3 = TapMindVoiceController.detectHeyMindWakeWord("हे माइंड, यूट्यूब चलाओ")
        assertTrue(r3.detected)
        assertEquals("यूट्यूब चलाओ", r3.inlineCommand)

        val r4 = TapMindVoiceController.detectHeyMindWakeWord("hey mined open settings")
        assertTrue(r4.detected)
        assertEquals("open settings", r4.inlineCommand)

        val r5 = TapMindVoiceController.detectHeyMindWakeWord("ये माइंड")
        assertTrue(r5.detected)

        assertFalse(TapMindVoiceController.detectHeyMindWakeWord("Please mind the gap tomorrow at 8").detected)
        assertFalse(TapMindVoiceController.detectHeyMindWakeWord("Hey Remind").detected)

        // Noise / filler utterances are rejected cleanly
        assertFalse(TapMindVoiceController.isValidVoiceUtterance(""))
        assertFalse(TapMindVoiceController.isValidVoiceUtterance("   "))
        assertFalse(TapMindVoiceController.isValidVoiceUtterance("hmm"))
        assertFalse(TapMindVoiceController.isValidVoiceUtterance("uh"))
        assertFalse(TapMindVoiceController.isValidVoiceUtterance("हम्म"))
        assertFalse(TapMindVoiceController.isValidVoiceUtterance("j"))
        assertFalse(TapMindVoiceController.isValidVoiceUtterance("..."))

        // Meaningful short and normal utterances are accepted cleanly
        assertTrue(TapMindVoiceController.isValidVoiceUtterance("हाँ"))
        assertTrue(TapMindVoiceController.isValidVoiceUtterance("ok"))
        assertTrue(TapMindVoiceController.isValidVoiceUtterance("Open Chrome and search weather"))
    }

    @Test
    fun alarmCommandParsing_detectsEnglishHindiAndCancelRequests() {
        val alarmEn = com.example.band.TapMindUtilityEngine.parseTimerCommand("set a 2 minute alarm")
        assertTrue(alarmEn != null)
        assertEquals(120, alarmEn!!.durationSeconds)
        assertEquals("TapMind Alarm", alarmEn.label)
        assertFalse(alarmEn.isCancelRequest)

        val alarmHi = com.example.band.TapMindUtilityEngine.parseTimerCommand("10 सेकंड का अलार्म लगाओ")
        assertTrue(alarmHi != null)
        assertEquals(10, alarmHi!!.durationSeconds)
        assertEquals("TapMind Alarm", alarmHi.label)

        val alarmStop = com.example.band.TapMindUtilityEngine.parseTimerCommand("alarm band karo")
        assertTrue(alarmStop != null)
        assertTrue(alarmStop!!.isCancelRequest)
    }

    @Test
    fun modeIsolationAndTaskModeConversationalFastPath_workWithoutAutoDetection() {
        val defaultState = com.example.agent.AgentLiveState()
        assertFalse(defaultState.isAutoIntentRoutingEnabled)

        // Longer casual questions in Task Mode take the fast conversational path cleanly
        assertTrue(
            com.example.ai.LivePipeProtocol.isLikelyPureConversationalGoal(
                "bharat ki rajdhani kya hai aur iske itihas ke bare me batao"
            )
        )
        // Actual phone tasks still run full UI automation
        assertFalse(
            com.example.ai.LivePipeProtocol.isLikelyPureConversationalGoal(
                "WhatsApp khol kar Rahul ko good morning message bhejo"
            )
        )
        assertTrue(
            com.example.ai.LivePipeProtocol.FULL_AUTONOMY_SYSTEM_PROMPT.contains(
                "Flash Pure-TEXT Conversation & Planning"
            )
        )
    }

    @Test
    fun unrestrictedToolsAndNoHardcodedCaps_inLivePipeProtocolAndDynamicGroqConfigIntact() {
        // Default fallback is Groq only when blank — never locks user-selected model
        assertEquals("https://api.groq.com/openai/v1", com.example.ai.AiProviderConfig.GROQ_BASE_URL)

        // Direct call tool
        val callTurn = com.example.ai.LivePipeProtocol.parseToolCallToLiveTurn(
            toolName = "place_call",
            args = mapOf(
                "phoneNumber" to kotlinx.serialization.json.JsonPrimitive("+919876543210"),
                "spokenHindi" to kotlinx.serialization.json.JsonPrimitive("मैं डायलर खोल रहा हूँ।")
            ),
            roundTripMs = 45L,
            stepNumber = 1,
            modelTag = "gemini-4-live",
            batchPrefix = "LiveWS"
        )
        assertEquals(AgentActionType.DIAL_NUMBER, callTurn.decision.action)
        assertEquals("+919876543210", callTurn.decision.phoneNumber)

        // Direct SMS tool (multi-recipient)
        val smsTurn = com.example.ai.LivePipeProtocol.parseToolCallToLiveTurn(
            toolName = "send_sms_message",
            args = mapOf(
                "phoneNumber" to kotlinx.serialization.json.JsonPrimitive("+919876543210;9123456789"),
                "text" to kotlinx.serialization.json.JsonPrimitive("Meeting at 5 PM"),
                "spokenHindi" to kotlinx.serialization.json.JsonPrimitive("SMS तैयार है।")
            ),
            roundTripMs = 50L,
            stepNumber = 2,
            modelTag = "gemini-4-live",
            batchPrefix = "LiveWS"
        )
        assertEquals(AgentActionType.SEND_SMS, smsTurn.decision.action)
        assertEquals("+919876543210;9123456789", smsTurn.decision.phoneNumber)
        assertEquals("Meeting at 5 PM", smsTurn.decision.text)

        // Clipboard tool
        val clipGetTurn = com.example.ai.LivePipeProtocol.parseToolCallToLiveTurn(
            toolName = "device_clipboard",
            args = mapOf("mode" to kotlinx.serialization.json.JsonPrimitive("GET")),
            roundTripMs = 20L,
            stepNumber = 3,
            modelTag = "gemini-4-live",
            batchPrefix = "LiveWS"
        )
        assertEquals(AgentActionType.CLIPBOARD_GET, clipGetTurn.decision.action)

        val clipSetTurn = com.example.ai.LivePipeProtocol.parseToolCallToLiveTurn(
            toolName = "device_clipboard",
            args = mapOf(
                "mode" to kotlinx.serialization.json.JsonPrimitive("SET"),
                "text" to kotlinx.serialization.json.JsonPrimitive("OTP-4421")
            ),
            roundTripMs = 20L,
            stepNumber = 4,
            modelTag = "gemini-4-live",
            batchPrefix = "LiveWS"
        )
        assertEquals(AgentActionType.CLIPBOARD_SET, clipSetTurn.decision.action)
        assertEquals("OTP-4421", clipSetTurn.decision.text)

        // Uncapped action batch (>15 actions) + new action types parsed completely
        val bigActions = kotlinx.serialization.json.JsonArray(
            (1..18).map { idx ->
                when (idx) {
                    1 -> kotlinx.serialization.json.JsonObject(
                        mapOf(
                            "action" to kotlinx.serialization.json.JsonPrimitive("SWIPE"),
                            "x" to kotlinx.serialization.json.JsonPrimitive(500),
                            "y" to kotlinx.serialization.json.JsonPrimitive(800),
                            "x2" to kotlinx.serialization.json.JsonPrimitive(500),
                            "y2" to kotlinx.serialization.json.JsonPrimitive(200),
                            "durationMs" to kotlinx.serialization.json.JsonPrimitive(350)
                        )
                    )
                    2 -> kotlinx.serialization.json.JsonObject(
                        mapOf(
                            "action" to kotlinx.serialization.json.JsonPrimitive("KEY_PRESS"),
                            "text" to kotlinx.serialization.json.JsonPrimitive("NOTIFICATIONS")
                        )
                    )
                    3 -> kotlinx.serialization.json.JsonObject(
                        mapOf(
                            "action" to kotlinx.serialization.json.JsonPrimitive("MEDIA_CONTROL"),
                            "text" to kotlinx.serialization.json.JsonPrimitive("NEXT")
                        )
                    )
                    4 -> kotlinx.serialization.json.JsonObject(
                        mapOf(
                            "action" to kotlinx.serialization.json.JsonPrimitive("SYSTEM_SETTINGS"),
                            "text" to kotlinx.serialization.json.JsonPrimitive("BLUETOOTH")
                        )
                    )
                    5 -> kotlinx.serialization.json.JsonObject(
                        mapOf(
                            "action" to kotlinx.serialization.json.JsonPrimitive("DEVICE_UTILITY"),
                            "text" to kotlinx.serialization.json.JsonPrimitive("TORCH_ON")
                        )
                    )
                    else -> kotlinx.serialization.json.JsonObject(
                        mapOf(
                            "action" to kotlinx.serialization.json.JsonPrimitive("CLICK"),
                            "elementId" to kotlinx.serialization.json.JsonPrimitive(idx)
                        )
                    )
                }
            }
        )
        val uncappedTurn = com.example.ai.LivePipeProtocol.parseToolCallToLiveTurn(
            toolName = "execute_actions",
            args = mapOf("actions" to bigActions),
            roundTripMs = 100L,
            stepNumber = 5,
            modelTag = "gemini-4-live",
            batchPrefix = "LiveWS"
        )
        assertEquals(18, uncappedTurn.decision.chainedActions.size)
        assertEquals(AgentActionType.SWIPE, uncappedTurn.decision.chainedActions[0].action)
        assertEquals(500, uncappedTurn.decision.chainedActions[0].x2)
        assertEquals(200, uncappedTurn.decision.chainedActions[0].y2)
        assertEquals(350, uncappedTurn.decision.chainedActions[0].durationMs)
        assertEquals(AgentActionType.KEY_PRESS, uncappedTurn.decision.chainedActions[1].action)
        assertEquals(AgentActionType.MEDIA_CONTROL, uncappedTurn.decision.chainedActions[2].action)
        assertEquals(AgentActionType.SYSTEM_SETTINGS, uncappedTurn.decision.chainedActions[3].action)
        assertEquals(AgentActionType.DEVICE_UTILITY, uncappedTurn.decision.chainedActions[4].action)

        // Long 35+ word conversational query is no longer artificially capped at 30 words
        val longQuestion =
            "Please explain in simple words why the sky looks blue during daytime and turns orange red at sunset " +
                "and also tell me how Rayleigh scattering scatters shorter blue wavelengths more than red wavelengths " +
                "in our atmosphere today"
        assertTrue(com.example.ai.LivePipeProtocol.isLikelyPureConversationalGoal(longQuestion))

        // Action intents trigger full agent tools
        assertFalse(com.example.ai.LivePipeProtocol.isLikelyPureConversationalGoal("Rahul ko phone call lagao"))
        assertFalse(com.example.ai.LivePipeProtocol.isLikelyPureConversationalGoal("clipboard copy check karo"))
    }

    @Test
    fun singleRecipientSosHelpers_sanitizeSingleNumberFormatExactLocationAndPromotePrimary() {
        assertEquals(
            com.example.band.TapMindUtilityEngine.normalizePhoneKey("+91 98765-43210"),
            com.example.band.TapMindUtilityEngine.normalizePhoneKey("9876543210")
        )
        // Strictly 1 recipient number only (strips spaces, dashes, and any accidental secondary numbers after ; or ,)
        assertEquals(
            "+919876543210",
            com.example.band.TapMindUtilityEngine.sanitizeSinglePhoneNumber("+91 98765-43210; 9123456789")
        )
        assertEquals(
            "smsto:+919876543210",
            com.example.band.TapMindUtilityEngine.buildSingleRecipientSmsUriString("+91 98765 43210")
        )
        assertEquals(
            "https://maps.google.com/?q=28.613939,77.209021",
            com.example.band.TapMindUtilityEngine.formatExactLocationMapsLink(28.6139391, 77.2090212)
        )

        val invalid = com.example.band.TapMindUtilityEngine.saveSosContactInMemory(emptyList(), "Test", "12")
        assertEquals(com.example.band.SosSaveStatus.INVALID, invalid.status)

        val firstSave = com.example.band.TapMindUtilityEngine.saveSosContactInMemory(emptyList(), "Papa", "+91 98765 43210")
        assertEquals(com.example.band.SosSaveStatus.SAVED, firstSave.status)
        assertEquals(1, firstSave.contacts.size)

        val duplicateSave = com.example.band.TapMindUtilityEngine.saveSosContactInMemory(firstSave.contacts, "Papa 2", "9876543210")
        assertEquals(com.example.band.SosSaveStatus.ALREADY_SAVED, duplicateSave.status)
        assertEquals(1, duplicateSave.contacts.size)

        val secondSave = com.example.band.TapMindUtilityEngine.saveSosContactInMemory(duplicateSave.contacts, "Mummy", "9123456789")
        assertEquals(com.example.band.SosSaveStatus.SAVED, secondSave.status)
        assertEquals(2, secondSave.contacts.size)

        val promoted = com.example.band.TapMindUtilityEngine.promotePrimarySosContactInMemory(secondSave.contacts, "9123456789")
        assertEquals("Mummy", promoted.first().name)
        assertEquals("Papa", promoted[1].name)

        val afterRemove = com.example.band.TapMindUtilityEngine.removeSosContactInMemory(promoted, "+919876543210")
        assertEquals(1, afterRemove.size)
        assertEquals("Mummy", afterRemove.first().name)

        // Crash-regression test: zero-plugin JSON serialization/deserialization must never throw SerializationException
        val serializedSos = com.example.band.TapMindUtilityEngine.serializeSosContacts(promoted)
        val deserializedSos = com.example.band.TapMindUtilityEngine.deserializeSosContacts(serializedSos)
        assertEquals(2, deserializedSos.size)
        assertEquals("Mummy", deserializedSos[0].name)
        assertEquals("9123456789", deserializedSos[0].phone)
        assertEquals("Papa", deserializedSos[1].name)
        assertEquals("+91 98765 43210", deserializedSos[1].phone)

        // Permanent document vault round-trip preserves both primary internal path and mirrored phone storage backup path
        val docRecord = com.example.agent.SavedDocumentRecord(
            key = "aadhaar",
            labelHindi = "Aadhaar",
            displayName = "aadhaar.pdf",
            mimeType = "application/pdf",
            localFilePath = "/data/user/0/app/files/tapmind_doc_vault/aadhaar_aadhaar.pdf",
            backupFilePath = "/storage/emulated/0/Android/data/app/files/Documents/TapMindVault/Documents/aadhaar_aadhaar.pdf",
            savedAtMs = 1734150000000L
        )
        val serializedDocs = com.example.agent.AgentRuntimeState.serializeDocumentsMap(mapOf("aadhaar" to docRecord))
        val deserializedDocs = com.example.agent.AgentRuntimeState.deserializeDocumentsMap(serializedDocs)
        assertEquals(1, deserializedDocs.size)
        assertEquals(docRecord.localFilePath, deserializedDocs["aadhaar"]?.localFilePath)
        assertEquals(docRecord.backupFilePath, deserializedDocs["aadhaar"]?.backupFilePath)

        // WhatsApp SOS single-recipient formatting (auto +91 for 10-digit Indian numbers, preserves explicit country codes)
        assertEquals("919876543210", com.example.band.TapMindUtilityEngine.formatWhatsAppDigits("9876543210"))
        assertEquals("919876543210", com.example.band.TapMindUtilityEngine.formatWhatsAppDigits("+91 98765-43210"))
        assertEquals("14155550199", com.example.band.TapMindUtilityEngine.formatWhatsAppDigits("+1 415-555-0199"))
        val waUrl = com.example.band.TapMindUtilityEngine.buildWhatsAppSosUrl(
            "9876543210",
            "EMERGENCY SOS https://maps.google.com/?q=28.613939,77.209021"
        )
        assertTrue(waUrl.startsWith("https://wa.me/919876543210?text="))
        assertTrue(waUrl.contains("maps.google.com"))
    }

    @Test
    fun bingNewsRssAndPayloadClamping_avoidSearchTimeoutsAndParseSnippets() {
        val sampleRss = """
            <rss version="2.0"><channel>
              <item>
                <title><![CDATA[India defeats Australia in T20 series opener]]></title>
                <description><![CDATA[India posted <b>210/4</b> in 20 overs with strong bowling display.]]></description>
                <pubDate>Wed, 16 Dec 2026 14:30:00 GMT</pubDate>
                <link>https://example.com/news/ind-aus</link>
              </item>
            </channel></rss>
        """.trimIndent()
        val parsed = com.example.ai.TapMindLiveGoogleSearchEngine.parseBingNewsRssXml(sampleRss)
        assertEquals(1, parsed.size)
        assertEquals("India defeats Australia in T20 series opener", parsed.first().title)
        assertTrue(parsed.first().snippet.contains("210/4"))
        assertEquals("Bing News", parsed.first().source)

        val oversizedSummary = "Live score update. ".repeat(300)
        val res = com.example.ai.LiveGoogleSearchResult(
            query = "India cricket match score",
            summaryText = oversizedSummary,
            sources = listOf("Bing News", "Google News"),
            succeeded = true,
            groundedViaWeb = true
        )
        assertTrue(res.toToolPayloadText(maxChars = 1300).length <= 1300)
        assertTrue(res.toToolPayloadText(maxChars = 2500).length <= 2500)
    }

    @Test
    fun longRecordingPdfHelpers_splitChunkMergeAndBuildTranscriptFallbackCleanly() {
        val longTranscript = (1..250).joinToString(" ") { idx ->
            "Concept number $idx explains cellular respiration ATP synthesis in mitochondria."
        }
        val chunks = com.example.notes.NotesPdfGenerator.splitTranscriptIntoChunks(
            transcript = longTranscript,
            maxChunkChars = 2000,
            overlapChars = 150
        )
        assertTrue(chunks.size >= 4)
        assertTrue(chunks.all { it.length <= 2050 })

        val part1 = com.example.notes.StructuredLectureNotes(
            title = "Cellular Respiration",
            subject = "Biology",
            summary = "Overview of glycolysis.",
            sections = listOf(
                com.example.notes.DynamicNoteSection(
                    heading = "Key Processes",
                    points = listOf("Glycolysis occurs in cytoplasm", "Net gain 2 ATP")
                )
            )
        )
        val part2 = com.example.notes.StructuredLectureNotes(
            title = "Part 2",
            subject = "General",
            summary = "Overview of Krebs cycle.",
            sections = listOf(
                com.example.notes.DynamicNoteSection(
                    heading = "key processes",
                    points = listOf("Net gain 2 ATP", "Krebs cycle runs in mitochondrial matrix")
                ),
                com.example.notes.DynamicNoteSection(
                    heading = "Electron Transport Chain",
                    points = listOf("Produces ~34 ATP via oxidative phosphorylation")
                )
            )
        )
        val merged = com.example.notes.NotesPdfGenerator.mergeChunkedStructuredNotes(listOf(part1, part2))
        assertEquals("Cellular Respiration", merged.title)
        assertEquals("Biology", merged.subject)
        assertTrue(merged.summary.contains("glycolysis"))
        assertTrue(merged.summary.contains("Krebs"))
        assertEquals(2, merged.sections.size)
        // Deduplicated overlapping point across chunks
        assertEquals(3, merged.sections[0].points.size)

        val fallback = com.example.notes.NotesPdfGenerator.buildTranscriptFallbackNotes(
            transcript = "Sentence one explains Ohm's law. Sentence two gives V equals I times R.",
            durationSeconds = 3600,
            partLabel = "Part 1/3"
        )
        assertTrue(fallback.title.contains("Part 1/3"))
        assertTrue(fallback.sections.first().points.size >= 2)
    }

    @Test
    fun switchToTaskModeAndSosLookup_matchNaturalCommandsWithoutFalsePositives() {
        assertTrue(com.example.band.TapMindUtilityEngine.isSwitchToTaskModeCommand("switch to task mode"))
        assertTrue(com.example.band.TapMindUtilityEngine.isSwitchToTaskModeCommand("task mode on karo"))
        assertTrue(com.example.band.TapMindUtilityEngine.isSwitchToTaskModeCommand("टास्क मोड में स्विच करो"))
        assertTrue(com.example.band.TapMindUtilityEngine.isSwitchToTaskModeCommand("task mode chalu karo"))

        assertFalse(com.example.band.TapMindUtilityEngine.isSwitchToTaskModeCommand("task mode kya hai?"))
        assertFalse(com.example.band.TapMindUtilityEngine.isSwitchToTaskModeCommand("what is task mode"))

        val contacts = listOf(
            com.example.band.SosContact("Papa", "+91 98765 43210"),
            com.example.band.SosContact("Mummy", "9123456789")
        )
        assertEquals(
            "Mummy",
            com.example.band.TapMindUtilityEngine.findMatchingSosContactInMemory(contacts, "mummy")?.name
        )
        assertEquals(
            "Papa",
            com.example.band.TapMindUtilityEngine.findMatchingSosContactInMemory(contacts, "9876543210")?.name
        )

        val cats = com.example.ai.NormalLiveWebSocketEngine.APP_CONTROL_CATEGORIES
        assertTrue(cats.containsAll(listOf("recording", "notes_pdf", "sos", "documents", "band", "memory_fields", "mode_nav", "utility")))

        val actions = com.example.ai.NormalLiveWebSocketEngine.APP_CONTROL_ACTIONS
        assertTrue(actions.containsAll(listOf(
            "start_recording", "stop_recording_make_pdf",
            "save_sos_contact", "delete_sos_contact", "set_primary_sos_contact",
            "save_text_document", "pick_document_from_phone", "release_or_share_document", "delete_document",
            "connect_band", "disconnect_band", "switch_to_task_mode"
        )))
    }

    @Test
    fun fastBatchingAndDirectIntentOptimizations_parseMultiStepImeBatchCleanly() {
        assertTrue(com.example.ai.LivePipeProtocol.FULL_AUTONOMY_SYSTEM_PROMPT.contains("20x HUMAN-SPEED BATCHING"))
        assertTrue(com.example.ai.LivePipeProtocol.FULL_AUTONOMY_SYSTEM_PROMPT.contains("ACTION_IME_ENTER"))
        assertTrue(com.example.ai.LivePipeProtocol.FULL_AUTONOMY_SYSTEM_PROMPT.contains("ZERO-SKIP SCROLL RULE"))

        val batchTurn = com.example.ai.LivePipeProtocol.parseToolCallToLiveTurn(
            toolName = "execute_actions",
            args = mapOf(
                "thought" to kotlinx.serialization.json.JsonPrimitive("Open Chrome, focus url bar, type search query with IME enter"),
                "milestones" to kotlinx.serialization.json.JsonArray(
                    listOf(
                        kotlinx.serialization.json.JsonPrimitive("Open Chrome"),
                        kotlinx.serialization.json.JsonPrimitive("Search weather directly with IME enter")
                    )
                ),
                "successCriteria" to kotlinx.serialization.json.JsonPrimitive("Weather temperature card shown"),
                "actions" to kotlinx.serialization.json.JsonArray(
                    listOf(
                        kotlinx.serialization.json.JsonObject(
                            mapOf(
                                "action" to kotlinx.serialization.json.JsonPrimitive("OPEN_APP"),
                                "appNameOrPackage" to kotlinx.serialization.json.JsonPrimitive("Chrome")
                            )
                        ),
                        kotlinx.serialization.json.JsonObject(
                            mapOf(
                                "action" to kotlinx.serialization.json.JsonPrimitive("TYPE"),
                                "targetViewIdName" to kotlinx.serialization.json.JsonPrimitive("url_bar"),
                                "text" to kotlinx.serialization.json.JsonPrimitive("Delhi weather today"),
                                "pressEnter" to kotlinx.serialization.json.JsonPrimitive(true)
                            )
                        ),
                        kotlinx.serialization.json.JsonObject(
                            mapOf(
                                "action" to kotlinx.serialization.json.JsonPrimitive("WAIT"),
                                "waitSeconds" to kotlinx.serialization.json.JsonPrimitive(2),
                                "waitUntilText" to kotlinx.serialization.json.JsonPrimitive("°C")
                            )
                        )
                    )
                )
            ),
            roundTripMs = 85L,
            stepNumber = 1,
            modelTag = "gemini-4-live",
            batchPrefix = "Gemini4Live"
        )
        assertEquals(3, batchTurn.decision.chainedActions.size)
        assertEquals(AgentActionType.OPEN_APP, batchTurn.decision.chainedActions[0].action)
        assertEquals("Chrome", batchTurn.decision.chainedActions[0].appNameOrPackage)
        assertEquals(AgentActionType.TYPE, batchTurn.decision.chainedActions[1].action)
        assertEquals("url_bar", batchTurn.decision.chainedActions[1].targetViewIdName)
        assertEquals("Delhi weather today", batchTurn.decision.chainedActions[1].text)
        assertTrue(batchTurn.decision.chainedActions[1].pressEnter)
        assertEquals(AgentActionType.WAIT, batchTurn.decision.chainedActions[2].action)
        assertEquals("°C", batchTurn.decision.chainedActions[2].waitUntilText)
    }

    @Test
    fun hudOverlay_resolvesLiveExecutionPhasesWithoutHardcoding() {
        val thinking = com.example.agent.OnScreenHudOverlay.resolveHudDisplay(
            badge = "THINKING • 2/4",
            statusText = "Analyzing chrome (38 UI)",
            isPaused = false,
            isListeningMic = false
        )
        assertEquals(com.example.agent.OnScreenHudOverlay.HudExecutionPhase.THINKING, thinking.phase)
        assertEquals("THINKING • 2/4", thinking.phaseLabel)
        assertEquals("Analyzing chrome (38 UI)", thinking.detailText)
        assertTrue(thinking.shouldPulse)

        val skill = com.example.agent.OnScreenHudOverlay.resolveHudDisplay(
            badge = "SKILL • SEARCH",
            statusText = "Delhi weather today",
            isPaused = false,
            isListeningMic = false
        )
        assertEquals(com.example.agent.OnScreenHudOverlay.HudExecutionPhase.SKILL, skill.phase)
        assertEquals("Delhi weather today", skill.detailText)
        assertTrue(skill.shouldPulse)

        val action = com.example.agent.OnScreenHudOverlay.resolveHudDisplay(
            badge = "ACTION • CLICK",
            statusText = "Click Search",
            isPaused = false,
            isListeningMic = false
        )
        assertEquals(com.example.agent.OnScreenHudOverlay.HudExecutionPhase.ACTION, action.phase)
        assertEquals("Click Search", action.detailText)
        assertTrue(action.shouldPulse)

        val waiting = com.example.agent.OnScreenHudOverlay.resolveHudDisplay(
            badge = "WAIT 8s ⏳",
            statusText = "Waiting for download",
            isPaused = false,
            isListeningMic = false
        )
        assertEquals(com.example.agent.OnScreenHudOverlay.HudExecutionPhase.WAITING, waiting.phase)
        assertTrue(waiting.shouldPulse)

        val paused = com.example.agent.OnScreenHudOverlay.resolveHudDisplay(
            badge = "DONE • PAUSED ⏸️",
            statusText = "Verified on screen",
            isPaused = true,
            isListeningMic = false
        )
        assertEquals(com.example.agent.OnScreenHudOverlay.HudExecutionPhase.PAUSED, paused.phase)
        assertFalse(paused.shouldPulse)

        val listening = com.example.agent.OnScreenHudOverlay.resolveHudDisplay(
            badge = "LISTENING 🎙️",
            statusText = "Speak command",
            isPaused = false,
            isListeningMic = true
        )
        assertEquals(com.example.agent.OnScreenHudOverlay.HudExecutionPhase.LISTENING, listening.phase)
        assertTrue(listening.shouldPulse)
    }

    @Test
    fun floatingSkydiveDualBrain_resolvesStandbyListeningDispatchAndMidTaskInjection() {
        // 1. Standby T/ON orb in floating mode has NO pulse animation
        val standby = com.example.agent.OnScreenHudOverlay.resolveHudDisplay(
            badge = "IDLE",
            statusText = "",
            isPaused = false,
            isListeningMic = false,
            isFloatingSkydiveMode = true
        )
        assertEquals(com.example.agent.OnScreenHudOverlay.HudExecutionPhase.IDLE, standby.phase)
        assertTrue(standby.showOrbStandbyLogo)
        assertFalse(standby.shouldPulse)

        // 2. Listening state shows T/MIC with animated blue glow pulse
        val floatListening = com.example.agent.OnScreenHudOverlay.resolveHudDisplay(
            badge = "LISTENING 🎙️",
            statusText = "Listening",
            isPaused = false,
            isListeningMic = true,
            isFloatingSkydiveMode = true
        )
        assertEquals(com.example.agent.OnScreenHudOverlay.HudExecutionPhase.LISTENING, floatListening.phase)
        assertTrue(floatListening.showOrbStandbyLogo)
        assertTrue(floatListening.shouldPulse)

        // 3. Dispatched task execution updates orb to live action phase
        val floatExecuting = com.example.agent.OnScreenHudOverlay.resolveHudDisplay(
            badge = "THINKING • 1/3",
            statusText = "Opening Chrome",
            isPaused = false,
            isListeningMic = false,
            isFloatingSkydiveMode = true
        )
        assertEquals(com.example.agent.OnScreenHudOverlay.HudExecutionPhase.THINKING, floatExecuting.phase)
        assertFalse(floatExecuting.showOrbStandbyLogo)
        assertTrue(floatExecuting.shouldPulse)

        // 4. Default Groq model preference picks openai/gpt-oss-120b when blank while preserving explicit selection
        val models = listOf("llama-3.3-70b-versatile", "openai/gpt-oss-120b", "qwen/qwen3-32b")
        assertEquals(
            "openai/gpt-oss-120b",
            com.example.ai.TapMindDirectAiFallback.pickDefaultGroqModel(models, "")
        )
        assertEquals(
            "qwen/qwen3-32b",
            com.example.ai.TapMindDirectAiFallback.pickDefaultGroqModel(models, "qwen/qwen3-32b")
        )

        // 5. Dual-Brain dispatch & follow-up task queue actions are registered in Normal AI
        val actions = com.example.ai.NormalLiveWebSocketEngine.APP_CONTROL_ACTIONS
        assertTrue(actions.contains("dispatch_to_task_mode"))
        assertTrue(actions.contains("update_running_task"))

        // 6. Sequential follow-up queue banner formats queued tasks cleanly without mid-run interleaving
        val queueBanner = com.example.agent.TapMindAgentService.formatSequentialQueueBanner(
            queuePosition = 2,
            taskLabel = "YouTube par lofi study beats search karo"
        )
        assertTrue(queueBanner.contains("#2"))
        assertTrue(queueBanner.contains("after current task finishes"))
        assertTrue(queueBanner.contains("lofi study beats"))
        assertEquals("", com.example.agent.TapMindAgentService.formatSequentialQueueBanner(1, "   "))

        // 7. Transparent floating typewriter calculates progressive typing speed & bounded auto-dismiss hold delay
        assertEquals(1, com.example.agent.OnScreenHudOverlay.computeTypewriterCharsPerTick(45))
        assertEquals(2, com.example.agent.OnScreenHudOverlay.computeTypewriterCharsPerTick(120))
        assertEquals(3, com.example.agent.OnScreenHudOverlay.computeTypewriterCharsPerTick(240))
        val shortHold = com.example.agent.OnScreenHudOverlay.computeReplyHoldDurationMs(30)
        val longHold = com.example.agent.OnScreenHudOverlay.computeReplyHoldDurationMs(300)
        assertTrue(shortHold in 2800L..5200L)
        assertEquals(5200L, longHold)

        // 8. Custom Base URL builder & Floating Orb TTS Mode default OFF
        assertEquals(
            "https://superavon-1.onrender.com/v1/models",
            com.example.ai.TapMindDirectAiFallback.buildModelsUrl(AiProviderConfig.CUSTOM_BASE_URL)
        )
        assertEquals(
            "https://superavon-1.onrender.com/v1/chat/completions",
            com.example.ai.TapMindDirectAiFallback.buildChatCompletionsUrl(AiProviderConfig.CUSTOM_BASE_URL)
        )
        assertFalse(com.example.agent.AgentLiveState().isFloatingTtsModeEnabled)

        // 9. Custom Base URL model discovery supports id/model/name & resolveEndpoint preserves exact model
        val parsedModels = com.example.ai.TapMindDirectAiFallback.parseEndpointModelsResponse(
            rawJson = """{"data":[{"id":"gpt-4o-mini"},{"model":"deepseek-r1"},{"name":"qwen-2.5-72b"}]}""",
            filterGroqChatOnly = false
        )
        assertEquals(listOf("deepseek-r1", "gpt-4o-mini", "qwen-2.5-72b"), parsedModels)

        val customCfg = AiProviderConfig(
            mode = AiProviderMode.CUSTOM_BASE_URL,
            customBaseUrlProfile = com.example.ai.ProviderProfileConfig(
                baseUrl = AiProviderConfig.CUSTOM_BASE_URL,
                selectedModel = "deepseek-r1",
                cachedFetchedModels = listOf("gpt-4o-mini", "deepseek-r1")
            )
        )
        val resolvedCustom = AiProviderConfigStore.resolveEndpoint(customCfg)
        assertEquals(AiProviderMode.CUSTOM_BASE_URL, resolvedCustom.mode)
        assertEquals("deepseek-r1", resolvedCustom.selectedModel)
        val roundTripped = AiProviderConfigStore.deserializeConfig(AiProviderConfigStore.serializeConfig(customCfg))
        assertEquals(AiProviderMode.CUSTOM_BASE_URL, roundTripped?.mode)
        assertEquals("deepseek-r1", roundTripped?.customBaseUrlProfile?.selectedModel)
    }

    @Test
    fun bandButtonRouter_tones_andDynamicVoiceUpdates_workAccurately() {
        var single = 0
        var dbl = 0
        var triple = 0
        var scheduled: (() -> Unit)? = null
        val router = com.example.band.BandButtonTapRouter(
            tapWindowMs = 0L,
            bounceDebounceMs = 110L,
            scheduleFlush = { _, action -> scheduled = action },
            cancelPendingFlush = { scheduled = null },
            onSingleTap = { single++ },
            onDoubleTap = { dbl++ },
            onTripleTap = { triple++ }
        )

        // 0ms immediate single click + sub-110ms electrical bounce ignored
        assertEquals(1, router.registerTap(nowMs = 1000L))
        assertEquals(0, router.registerTap(nowMs = 1045L))
        assertEquals(1, single)
        assertEquals(0, dbl)
        assertEquals(0, triple)
        assertEquals(null, scheduled)

        // 2nd deliberate click after debounce triggers immediately (Push-to-Talk stop toggle)
        assertEquals(1, router.registerTap(nowMs = 1220L))
        assertEquals(2, single)
        assertEquals(0, dbl)
        assertEquals(0, triple)

        // A-to-Z Permission Gate requires all 8 permissions
        val partialPerms = com.example.agent.PermissionStatusReport(
            isAccessibilityEnabled = true,
            isNotificationEnabled = true,
            isMicrophoneEnabled = true,
            isDefaultAssistantEnabled = true,
            isBluetoothEnabled = true,
            isLocationEnabled = false,
            isOverlayEnabled = true,
            isBatteryOptimizationIgnored = true
        )
        assertFalse(partialPerms.allRequiredPermissionsGranted)
        assertEquals(7, partialPerms.grantedRequiredPermissionsCount)
        assertEquals(1, partialPerms.missingRequiredPermissionsCount)
        assertTrue(partialPerms.copy(isLocationEnabled = true).allRequiredPermissionsGranted)

        // Strict Bluetooth hardware lock constants & anti-spoofing MAC check
        assertEquals("Mini boost 4", com.example.band.TapMindBluetoothBandManager.AUTHORIZED_BAND_NAME)
        assertEquals("41:42:1B:85:1D:85", com.example.band.TapMindBluetoothBandManager.AUTHORIZED_BAND_MAC)
        assertFalse(com.example.band.BluetoothBandState().isAppUnlockedForBand)
        assertTrue(
            com.example.band.TapMindBluetoothBandManager.matchesAuthorizedBand(
                deviceName = "Mini boost 4",
                deviceAddress = "41:42:1b:85:1d:85",
                authorizedName = "Mini boost 4",
                authorizedAddress = "41:42:1B:85:1D:85",
                hardwareLockEnabled = true
            )
        )
        // Spoofed device with identical name "Mini boost 4" but different MAC must be rejected
        assertFalse(
            com.example.band.TapMindBluetoothBandManager.matchesAuthorizedBand(
                deviceName = "Mini boost 4",
                deviceAddress = "AA:BB:CC:DD:EE:FF",
                authorizedName = "Mini boost 4",
                authorizedAddress = "41:42:1B:85:1D:85",
                hardwareLockEnabled = true
            )
        )
        assertFalse(
            com.example.band.TapMindBluetoothBandManager.matchesAuthorizedBand(
                deviceName = "Mini boost 4",
                deviceAddress = "02:00:00:00:00:00",
                authorizedName = "Mini boost 4",
                authorizedAddress = "41:42:1B:85:1D:85",
                hardwareLockEnabled = true
            )
        )

        // Synthesized BT cue tones produce valid even-byte 16-bit PCM
        for (tone in com.example.band.BandCueTone.values()) {
            val pcm = com.example.band.TapMindBandAudioEngine.generateTonePcm16(tone, sampleRate = 24000)
            assertTrue("Tone $tone must be non-empty", pcm.size > 1000)
            assertEquals("Tone $tone must be 16-bit aligned", 0, pcm.size % 2)
        }

        // Dynamic zero-hardcode Task Step Voice Builder
        val startLine = com.example.band.DynamicTaskStepVoiceBuilder.buildStartAnnouncement("मौसम चेक करो")
        assertTrue(startLine.contains("काम शुरू"))
        assertTrue(startLine.contains("मौसम चेक करो"))

        val openAnyApp = com.example.band.DynamicTaskStepVoiceBuilder.buildVerifiedStepAnnouncement(
            action = com.example.ai.AgentActionType.OPEN_APP,
            afterAppDisplayLabel = "MyCustomPlayer",
            beforePackage = "com.example",
            afterPackage = "com.custom.player",
            targetElementLabel = null,
            typedText = null,
            isSearchSubmit = false
        )
        assertEquals("MyCustomPlayer खुल चुका है।", openAnyApp)

        val duplicateSuppressed = com.example.band.DynamicTaskStepVoiceBuilder.buildVerifiedStepAnnouncement(
            action = com.example.ai.AgentActionType.OPEN_APP,
            afterAppDisplayLabel = "MyCustomPlayer",
            beforePackage = "com.example",
            afterPackage = "com.custom.player",
            targetElementLabel = null,
            typedText = null,
            isSearchSubmit = false,
            lastSpokenStepLine = openAnyApp
        )
        assertEquals(null, duplicateSuppressed)

        val searchLine = com.example.band.DynamicTaskStepVoiceBuilder.buildVerifiedStepAnnouncement(
            action = com.example.ai.AgentActionType.TYPE,
            afterAppDisplayLabel = "Browser",
            beforePackage = "com.browser",
            afterPackage = "com.browser",
            targetElementLabel = "Search box",
            typedText = "Delhi weather",
            isSearchSubmit = true
        )
        assertEquals("Delhi weather सर्च हो रहा है।", searchLine)

        val clickLine = com.example.band.DynamicTaskStepVoiceBuilder.buildVerifiedStepAnnouncement(
            action = com.example.ai.AgentActionType.CLICK,
            afterAppDisplayLabel = "Browser",
            beforePackage = "com.browser",
            afterPackage = "com.browser",
            targetElementLabel = "Play",
            typedText = null,
            isSearchSubmit = false
        )
        assertEquals("Play पर क्लिक किया।", clickLine)

        val doneLine = com.example.band.DynamicTaskStepVoiceBuilder.buildFinalDoneAnnouncement(
            rawGoal = "गाना चलाओ",
            verificationEvidence = "Song playing",
            fallbackHindi = ""
        )
        assertTrue(doneLine.contains("गाना चलाओ"))
        assertTrue(doneLine.contains("आप देख सकते हैं"))
    }

    @Test
    fun demoMaxStreamingAndScreenHighlightTool_modelsAndProtocolParseCorrectly() {
        // 2. Runtime state defaults stay safe out of the box
        val defaults = com.example.agent.AgentLiveState()
        assertFalse(defaults.isDemoMaxStreamingEnabled)
        assertTrue(defaults.isScreenHighlighterEnabled)
        assertEquals(0, defaults.demoMaxLiveFramesSentCount)
        assertEquals("", defaults.activeScreenHighlightLabel)

        // 3. mark_on_screen Gemini Live tool parses cleanly into HIGHLIGHT_SCREEN turn
        val markArgs: Map<String, kotlinx.serialization.json.JsonElement> = mapOf(
            "elementId" to kotlinx.serialization.json.JsonPrimitive(14),
            "targetLabel" to kotlinx.serialization.json.JsonPrimitive("Subscribe"),
            "label" to kotlinx.serialization.json.JsonPrimitive("Yahan Subscribe Karein"),
            "shape" to kotlinx.serialization.json.JsonPrimitive("SPOTLIGHT_BOX"),
            "spotlight" to kotlinx.serialization.json.JsonPrimitive(true),
            "x" to kotlinx.serialization.json.JsonPrimitive(520),
            "y" to kotlinx.serialization.json.JsonPrimitive(340),
            "width" to kotlinx.serialization.json.JsonPrimitive(260),
            "height" to kotlinx.serialization.json.JsonPrimitive(90),
            "durationMs" to kotlinx.serialization.json.JsonPrimitive(6000)
        )
        val parsedMark = com.example.ai.LivePipeProtocol.parseToolCallToLiveTurn(
            toolName = "mark_on_screen",
            args = markArgs,
            roundTripMs = 120L,
            stepNumber = 2,
            modelTag = "Gemini 4 Live",
            batchPrefix = "TEST"
        )
        assertEquals(AgentActionType.HIGHLIGHT_SCREEN, parsedMark.decision.action)
        assertEquals(14, parsedMark.decision.elementId)
        assertEquals("Yahan Subscribe Karein", parsedMark.decision.text)
        assertEquals("SPOTLIGHT_BOX", parsedMark.decision.highlightShape)
        assertTrue(parsedMark.decision.spotlight)
        assertEquals(260, parsedMark.decision.width)
        assertEquals(90, parsedMark.decision.height)
        assertEquals(6000, parsedMark.decision.durationMs)

        // 4. Normal Live WebSocket declares screen_highlight category & actions
        assertTrue(com.example.ai.NormalLiveWebSocketEngine.APP_CONTROL_CATEGORIES.contains("screen_highlight"))
        assertTrue(com.example.ai.NormalLiveWebSocketEngine.APP_CONTROL_ACTIONS.contains("inspect_current_screen"))
        assertTrue(com.example.ai.NormalLiveWebSocketEngine.APP_CONTROL_ACTIONS.contains("highlight_on_screen"))
        assertTrue(com.example.ai.NormalLiveWebSocketEngine.APP_CONTROL_ACTIONS.contains("clear_screen_highlight"))

        // 5. Voice builder formats HIGHLIGHT_SCREEN announcements dynamically
        val voiceHighlight = com.example.band.DynamicTaskStepVoiceBuilder.buildVerifiedStepAnnouncement(
            action = AgentActionType.HIGHLIGHT_SCREEN,
            afterAppDisplayLabel = "YouTube",
            beforePackage = "com.google.android.youtube",
            afterPackage = "com.google.android.youtube",
            targetElementLabel = "Subscribe button",
            typedText = "Yahan Subscribe Karein",
            isSearchSubmit = false
        )
        assertEquals("स्क्रीन पर Subscribe button दिखाया।", voiceHighlight)
    }

    @Test
    fun permissionGate_allowsUserToSkipSelectedOrAllMissingPermissions() {
        val batteryOnlyMissing = com.example.agent.PermissionStatusReport(
            isAccessibilityEnabled = true,
            isNotificationEnabled = true,
            isMicrophoneEnabled = true,
            isDefaultAssistantEnabled = true,
            isBluetoothEnabled = true,
            isLocationEnabled = true,
            isOverlayEnabled = true,
            isBatteryOptimizationIgnored = false
        )
        assertFalse(batteryOnlyMissing.allRequiredPermissionsGranted)
        assertEquals(setOf(com.example.agent.PermissionGateIds.BATTERY), batteryOnlyMissing.missingPermissionIds)
        assertFalse(batteryOnlyMissing.isGateSatisfied(emptySet()))
        assertTrue(batteryOnlyMissing.isGateSatisfied(setOf(com.example.agent.PermissionGateIds.BATTERY)))

        val batteryAndLocationMissing = batteryOnlyMissing.copy(isLocationEnabled = false)
        assertEquals(
            setOf(
                com.example.agent.PermissionGateIds.BATTERY,
                com.example.agent.PermissionGateIds.LOCATION
            ),
            batteryAndLocationMissing.missingPermissionIds
        )
        // Skipping only battery is not enough until location is either granted or also skipped
        assertFalse(batteryAndLocationMissing.isGateSatisfied(setOf(com.example.agent.PermissionGateIds.BATTERY)))
        assertTrue(
            batteryAndLocationMissing.isGateSatisfied(batteryAndLocationMissing.missingPermissionIds)
        )
    }

    @Test
    fun longTaskCheckpointStore_roundTripsFullMultiHourTaskState() {
        val original = com.example.agent.LongTaskCheckpoint(
            activeUserCommand = "Youtube pe 3 hours study music play karo aur ads skip karo",
            stepNum = 47,
            taskStartTimeMs = 1700000000000L,
            lastUpdatedAtMs = 1700003600000L,
            status = com.example.agent.LongTaskCheckpoint.STATUS_INTERRUPTED,
            interruptReason = "Mini boost 4 डिस्कनेक्ट हुआ",
            milestones = listOf("Open YouTube", "Search study music", "Skip ads continuously"),
            completedMilestones = setOf(0, 1),
            workingMemoryNotes = listOf("Video playing: Deep Focus 3h", "Skipped 2 ads"),
            recentActionHistory = listOf("Step 45 [CLICK]: Skip Ad", "Step 46 [WAIT]: Watch 60s"),
            failedElementsBlacklist = listOf("'Dismiss' in com.google.android.youtube"),
            expectedEndScreen = "Video continues playing ad-free",
            lastStepVerificationSummary = "Skipped ad cleanly",
            lastStepConfirmedSuccess = true,
            activeSearchQueryInSession = "3 hours study music",
            archivedProgressDigest = "Opened YouTube -> Started 3h stream -> Skipped pre-roll ad",
            autoRecoveryAttemptCount = 2
        )

        val serialized = com.example.agent.LongTaskCheckpointStore.serializeCheckpoint(original)
        val restored = com.example.agent.LongTaskCheckpointStore.deserializeCheckpoint(serialized)!!

        assertEquals(original.activeUserCommand, restored.activeUserCommand)
        assertEquals(47, restored.stepNum)
        assertEquals(com.example.agent.LongTaskCheckpoint.STATUS_INTERRUPTED, restored.status)
        assertEquals(original.interruptReason, restored.interruptReason)
        assertEquals(listOf("Open YouTube", "Search study music", "Skip ads continuously"), restored.milestones)
        assertEquals(setOf(0, 1), restored.completedMilestones)
        assertEquals(original.workingMemoryNotes, restored.workingMemoryNotes)
        assertEquals(original.recentActionHistory, restored.recentActionHistory)
        assertEquals(original.failedElementsBlacklist, restored.failedElementsBlacklist)
        assertEquals(original.expectedEndScreen, restored.expectedEndScreen)
        assertEquals(original.archivedProgressDigest, restored.archivedProgressDigest)
        assertEquals(2, restored.autoRecoveryAttemptCount)

        // Blank / malformed JSON safely yields null
        assertEquals(null, com.example.agent.LongTaskCheckpointStore.deserializeCheckpoint(""))
        assertEquals(null, com.example.agent.LongTaskCheckpointStore.deserializeCheckpoint("{\"stepNum\":2}"))
    }

    @Test
    fun bandButtonTapRouter_debouncesDuplicateAccessibilityAndMediaSessionCallbacks() {
        var triggerCount = 0
        val router = com.example.band.BandButtonTapRouter(
            tapWindowMs = 0L,
            bounceDebounceMs = 160L,
            onSingleTap = { triggerCount++ }
        )

        // Same physical button press arriving via Accessibility onKeyEvent and MediaSession within 50ms counts ONCE
        assertEquals(1, router.registerTap(nowMs = 1000L))
        assertEquals(0, router.registerTap(nowMs = 1050L))
        assertEquals(1, triggerCount)

        // Second deliberate click 250ms later triggers cleanly as click #2
        assertEquals(1, router.registerTap(nowMs = 1250L))
        assertEquals(2, triggerCount)
    }

    @Test
    fun geminiTaskEngine_defaultsToNotNeedingRehydrateBeforeMidTaskReconnect() {
        val engine = com.example.ai.GeminiTaskLiveWebSocketEngine(
            apiKeys = listOf("AIzaTestKey123"),
            selectedKeyIndex = 0
        )
        assertFalse(engine.needsContextRehydrate)
        engine.markContextRehydrated()
        assertFalse(engine.needsContextRehydrate)
    }

    @Test
    fun chatImageExtractor_extractsMarkdownAndDirectImageLinksWithoutHardcoding() {
        val sample = """
            Ye raha tumhara photo:
            ![Sunset view](https://cdn.example.org/photos/sunset.jpg?w=1080)
            Aur ek direct image: https://assets.myhost.dev/output/cat_image.webp.
            Format hint link: https://api.customserver.ai/render?id=42&format=png
            <Image alt="Shiny red apples" caption="Red Apples" src="image_agent_tag_7200925669203039055"/>
            <img alt="Mountain" src="https://photos.example.net/mountain.png"/>
            Normal webpage (ignore): https://example.com/articles/hello-world
            Duplicate link (dedupe): https://assets.myhost.dev/output/cat_image.webp
        """.trimIndent()

        val extracted = com.example.ui.extractImageUrlsFromText(sample)
        assertEquals(5, extracted.size)
        assertEquals("https://cdn.example.org/photos/sunset.jpg?w=1080", extracted[0].url)
        assertEquals("Sunset view", extracted[0].altText)
        assertTrue(extracted[0].isMarkdownImage)
        assertTrue(extracted[0].isRenderableUrl)
        assertEquals("image_agent_tag_7200925669203039055", extracted[1].url)
        assertEquals("Red Apples", extracted[1].caption)
        assertFalse(extracted[1].isRenderableUrl)
        assertEquals("https://photos.example.net/mountain.png", extracted[2].url)
        assertTrue(extracted[2].isRenderableUrl)
        assertEquals("https://assets.myhost.dev/output/cat_image.webp", extracted[3].url)
        assertEquals("https://api.customserver.ai/render?id=42&format=png", extracted[4].url)

        val stripped = com.example.ui.stripRenderedMarkdownImages(sample)
        assertFalse(stripped.contains("![Sunset view]"))
        assertFalse(stripped.contains("<Image"))
        assertFalse(stripped.contains("<img"))
        assertTrue(stripped.contains("Ye raha tumhara photo:"))
        assertTrue(stripped.contains("https://example.com/articles/hello-world"))

        val spoken = com.example.ui.sanitizeTextForCleanSpeech(
            "Yeh rahi photo 🔥! <Image alt=\"Red apple\" src=\"image_agent_tag_12345\"/> Check https://example.com/a.jpg ,, **Mast** hai!"
        )
        assertFalse(spoken.contains("http"))
        assertFalse(spoken.contains("Image"))
        assertFalse(spoken.contains("image_agent_tag"))
        assertFalse(spoken.contains("🔥"))
        assertFalse(spoken.contains("**"))
        assertFalse(spoken.contains(",,"))
        assertTrue(spoken.contains("Yeh rahi photo"))
        assertTrue(spoken.contains("Mast hai!"))

        val highlighted = com.example.ui.buildHighlightedReplyAnnotatedString("Yeh **Red Apple** hai, price ₹500 at 10:56 AM")
        assertFalse(highlighted.text.contains("**"))
        assertTrue(highlighted.spanStyles.isNotEmpty())

        // Plain text without links returns empty list cleanly
        assertTrue(com.example.ui.extractImageUrlsFromText("Namaste, kaise ho?").isEmpty())

        // Devanagari wake & utility matching remain intact
        val inlineHindiWake = TapMindVoiceController.detectHeyMindWakeWord("हे माइंड टाइम बताओ")
        assertTrue(inlineHindiWake.detected)
        assertEquals("टाइम बताओ", inlineHindiWake.inlineCommand)
        assertTrue(com.example.band.TapMindUtilityEngine.isSwitchToTaskModeCommand("टास्क मोड में जाओ"))
    }

    @Test
    fun directSystemApiAndSettingsBlock_clampValuesAndRejectSettingsPackages() {
        assertEquals(3, com.example.agent.TapMindDirectSystemApi.percentToBrightnessByte(-10.0))
        assertEquals(255, com.example.agent.TapMindDirectSystemApi.percentToBrightnessByte(120.0))
        assertEquals(128, com.example.agent.TapMindDirectSystemApi.percentToBrightnessByte(50.0))

        assertEquals(0, com.example.agent.TapMindDirectSystemApi.percentToAudioIndex(-5.0, 0, 15))
        assertEquals(15, com.example.agent.TapMindDirectSystemApi.percentToAudioIndex(100.0, 0, 15))
        assertEquals(8, com.example.agent.TapMindDirectSystemApi.percentToAudioIndex(50.0, 0, 15))

        assertTrue(com.example.agent.AppLauncherHelper.isBlockedSettingsTarget("com.android.settings"))
        assertTrue(com.example.agent.AppLauncherHelper.isBlockedSettingsTarget("com.miui.securitycenter"))
        assertTrue(com.example.agent.AppLauncherHelper.isBlockedSettingsTarget("Settings"))
        assertFalse(com.example.agent.AppLauncherHelper.isBlockedSettingsTarget("com.whatsapp"))
        assertTrue(com.example.agent.AppLauncherHelper.isBlockedSettingsIntent("android.settings.WIFI_SETTINGS"))
        assertFalse(com.example.agent.AppLauncherHelper.isBlockedSettingsIntent("android.intent.action.VIEW"))
    }

    @Test
    fun livePipeProtocol_parsesPlanReplySavePlanAndSwitchToExecute() {
        val replyDecision = com.example.ai.LivePipeProtocol.parseToolCallToLiveTurn(
            toolName = "plan_chat_reply",
            args = mapOf(
                "replyHindi" to kotlinx.serialization.json.JsonPrimitive("बताइए किन स्टेप्स में प्लान बनाऊँ?")
            ),
            roundTripMs = 95L,
            stepNumber = 0,
            modelTag = "gemini-4-live",
            batchPrefix = "PLAN"
        )
        assertTrue(replyDecision.isConversationalChatOnly)
        assertEquals("बताइए किन स्टेप्स में प्लान बनाऊँ?", replyDecision.chatReplyHindi)

        val savePlanArgs = mapOf(
            "overviewHindi" to kotlinx.serialization.json.JsonPrimitive("2 मुख्य टास्क तैयार हैं"),
            "replyHindi" to kotlinx.serialization.json.JsonPrimitive("प्लान सेव हो गया है"),
            "readyToExecuteNow" to kotlinx.serialization.json.JsonPrimitive(false),
            "tasks" to kotlinx.serialization.json.buildJsonArray {
                add(kotlinx.serialization.json.buildJsonObject {
                    put("heading", kotlinx.serialization.json.JsonPrimitive("Camera khol kar 2 photo click karo"))
                    put("detailedPrompt", kotlinx.serialization.json.JsonPrimitive("Open camera app, wait for preview, tap shutter twice."))
                    put("subTasks", kotlinx.serialization.json.buildJsonArray {
                        add(kotlinx.serialization.json.JsonPrimitive("Camera app kholo"))
                        add(kotlinx.serialization.json.JsonPrimitive("2 baar shutter dabao"))
                    })
                })
                add(kotlinx.serialization.json.buildJsonObject {
                    put("heading", kotlinx.serialization.json.JsonPrimitive("Papa ko message bhejo"))
                    put("detailedPrompt", kotlinx.serialization.json.JsonPrimitive("Open Messages, find Papa, send photo update."))
                })
            }
        )
        val saveDecision = com.example.ai.LivePipeProtocol.parseToolCallToLiveTurn(
            toolName = "save_task_plan",
            args = savePlanArgs,
            roundTripMs = 120L,
            stepNumber = 0,
            modelTag = "gemini-4-live",
            batchPrefix = "PLAN"
        )
        assertTrue(saveDecision.isPlanSaved)
        assertFalse(saveDecision.readyToExecuteNow)
        assertEquals(2, saveDecision.plannedTasks.size)
        assertEquals(2, saveDecision.plannedTasks[0].subTasks.size)
        assertEquals("Camera khol kar 2 photo click karo", saveDecision.plannedTasks[0].heading)

        val switchDecision = com.example.ai.LivePipeProtocol.parseToolCallToLiveTurn(
            toolName = "switch_to_execute_mode",
            args = mapOf("replyHindi" to kotlinx.serialization.json.JsonPrimitive("अभी शुरू कर रहा हूँ")),
            roundTripMs = 50L,
            stepNumber = 0,
            modelTag = "gemini-4-live",
            batchPrefix = "EXEC"
        )
        assertTrue(switchDecision.switchToExecuteModeRequested)
        assertTrue(switchDecision.readyToExecuteNow)
    }

    @Test
    fun runtimePlanChecklist_transitionsHeadingsAndSubTasksSequentially() {
        val items = listOf(
            com.example.agent.TaskPlanHeadingItem(
                id = 1,
                heading = "Task 1",
                detailedPrompt = "Do task 1",
                subTasks = listOf(
                    com.example.agent.TaskSubStepItem("Sub 1A"),
                    com.example.agent.TaskSubStepItem("Sub 1B")
                )
            ),
            com.example.agent.TaskPlanHeadingItem(
                id = 2,
                heading = "Task 2",
                detailedPrompt = "Do task 2"
            )
        )
        com.example.agent.AgentRuntimeState.setTaskPlanItems("2 Tasks Overview", items)
        com.example.agent.AgentRuntimeState.markTaskPlanItemRunning(0)
        com.example.agent.AgentRuntimeState.updateTaskPlanItemSubSteps(0, 1)
        var live = com.example.agent.AgentRuntimeState.state.value
        assertEquals(com.example.agent.TaskPlanStatus.RUNNING, live.taskPlanItems[0].status)
        assertTrue(live.taskPlanItems[0].subTasks[0].isCompleted)
        assertFalse(live.taskPlanItems[0].subTasks[1].isCompleted)

        com.example.agent.AgentRuntimeState.markTaskPlanItemCompleted(0)
        com.example.agent.AgentRuntimeState.markTaskPlanItemRunning(1)
        live = com.example.agent.AgentRuntimeState.state.value
        assertEquals(com.example.agent.TaskPlanStatus.COMPLETED, live.taskPlanItems[0].status)
        assertTrue(live.taskPlanItems[0].subTasks[1].isCompleted)
        assertEquals(com.example.agent.TaskPlanStatus.RUNNING, live.taskPlanItems[1].status)

        com.example.agent.AgentRuntimeState.clearTaskPlanItems()
        assertTrue(com.example.agent.AgentRuntimeState.state.value.taskPlanItems.isEmpty())
    }

    @Test
    fun geminiTaskEngine_extractsNonThoughtTextAndEnforcesZeroServerAudioHeader() {
        val header = com.example.ai.GeminiTaskLiveWebSocketEngine.SILENT_TOOL_ONLY_HEADER
        assertTrue(header.contains("ZERO SERVER AUDIO"))
        assertTrue(header.contains("ZERO SPEECH"))

        val serverContent = kotlinx.serialization.json.buildJsonObject {
            put(
                "modelTurn",
                kotlinx.serialization.json.buildJsonObject {
                    put(
                        "parts",
                        kotlinx.serialization.json.buildJsonArray {
                            add(
                                kotlinx.serialization.json.buildJsonObject {
                                    put("thought", kotlinx.serialization.json.JsonPrimitive(true))
                                    put("text", kotlinx.serialization.json.JsonPrimitive("Internal reasoning..."))
                                }
                            )
                            add(
                                kotlinx.serialization.json.buildJsonObject {
                                    put("text", kotlinx.serialization.json.JsonPrimitive("नमस्ते "))
                                }
                            )
                            add(
                                kotlinx.serialization.json.buildJsonObject {
                                    put("text", kotlinx.serialization.json.JsonPrimitive("बताइए?"))
                                }
                            )
                        }
                    )
                }
            )
        }
        assertEquals(
            "नमस्ते बताइए?",
            com.example.ai.GeminiTaskLiveWebSocketEngine.extractModelTurnTextFromServerContent(serverContent)
        )

        // Audio detector counts incoming audio/pcm inlineData bytes vs 0L for text parts
        val textOnlyParts = kotlinx.serialization.json.buildJsonArray {
            add(kotlinx.serialization.json.buildJsonObject {
                put("text", kotlinx.serialization.json.JsonPrimitive("Hello"))
            })
        }
        val audioParts = kotlinx.serialization.json.buildJsonArray {
            add(kotlinx.serialization.json.buildJsonObject {
                put("inlineData", kotlinx.serialization.json.buildJsonObject {
                    put("mimeType", kotlinx.serialization.json.JsonPrimitive("audio/pcm;rate=24000"))
                    put("data", kotlinx.serialization.json.JsonPrimitive("AAAA"))
                })
            })
        }
        assertEquals(0L, com.example.ai.GeminiTaskLiveWebSocketEngine.inspectServerAudioBytes(textOnlyParts))
        assertTrue(com.example.ai.GeminiTaskLiveWebSocketEngine.inspectServerAudioBytes(audioParts) > 0L)
    }

    @Test
    fun planMode_neverAutoSwitchesWithoutExplicitUserPermission() {
        // 1. Even if model passes readyToExecuteNow=true in save_task_plan, parser refuses auto-switch & asks user
        val greedySaveArgs = mapOf(
            "overviewHindi" to kotlinx.serialization.json.JsonPrimitive("1 task"),
            "replyHindi" to kotlinx.serialization.json.JsonPrimitive("प्लान तैयार है।"),
            "readyToExecuteNow" to kotlinx.serialization.json.JsonPrimitive(true),
            "tasks" to kotlinx.serialization.json.buildJsonArray {
                add(kotlinx.serialization.json.buildJsonObject {
                    put("heading", kotlinx.serialization.json.JsonPrimitive("Camera khol kar photo lo"))
                    put("detailedPrompt", kotlinx.serialization.json.JsonPrimitive("Open camera and take photo"))
                })
            }
        )
        val savedDecision = com.example.ai.LivePipeProtocol.parseToolCallToLiveTurn(
            toolName = "save_task_plan",
            args = greedySaveArgs,
            roundTripMs = 80L,
            stepNumber = 0,
            modelTag = "Gemini TEXT",
            batchPrefix = "PLAN"
        )
        assertTrue(savedDecision.isPlanSaved)
        assertFalse(savedDecision.readyToExecuteNow)
        assertFalse(savedDecision.switchToExecuteModeRequested)
        assertTrue(savedDecision.chatReplyHindi.contains("Execute Mode"))

        // 2. Explicit user permission gate rejects task descriptions, edits, negations, and accepts explicit switch consent
        assertFalse(
            com.example.band.TapMindUtilityEngine.hasExplicitPermissionToSwitchToExecute(
                rawText = "Camera khol kar 2 photo click karo",
                hasSavedPlan = true
            )
        )
        assertFalse(
            com.example.band.TapMindUtilityEngine.hasExplicitPermissionToSwitchToExecute(
                rawText = "haan aur Papa ko message bhi jod do",
                hasSavedPlan = true
            )
        )
        assertFalse(
            com.example.band.TapMindUtilityEngine.hasExplicitPermissionToSwitchToExecute(
                rawText = "abhi nahi",
                hasSavedPlan = true
            )
        )
        assertFalse(
            com.example.band.TapMindUtilityEngine.hasExplicitPermissionToSwitchToExecute(
                rawText = "execute mode me mat jao",
                hasSavedPlan = true
            )
        )
        assertFalse(
            com.example.band.TapMindUtilityEngine.hasExplicitPermissionToSwitchToExecute(
                rawText = "haan",
                hasSavedPlan = false
            )
        )
        assertTrue(
            com.example.band.TapMindUtilityEngine.hasExplicitPermissionToSwitchToExecute(
                rawText = "haan switch ho jao",
                hasSavedPlan = true
            )
        )
        assertTrue(
            com.example.band.TapMindUtilityEngine.hasExplicitPermissionToSwitchToExecute(
                rawText = "haan",
                hasSavedPlan = true
            )
        )
        assertTrue(
            com.example.band.TapMindUtilityEngine.hasExplicitPermissionToSwitchToExecute(
                rawText = "Execute mode me switch karo",
                hasSavedPlan = false
            )
        )
    }

    @Test
    fun tapMindErrorMemoryStore_detectsPingPongLoopsAndPromptsEnforceRules() {
        val trail = mutableListOf<String>()
        com.example.agent.TapMindErrorMemoryStore.recordTransition(trail, "com.app.one")
        com.example.agent.TapMindErrorMemoryStore.recordTransition(trail, "com.app.two")
        assertFalse(
            com.example.agent.TapMindErrorMemoryStore.detectAppPingPongLoop(trail, "com.app.two").detected
        )

        com.example.agent.TapMindErrorMemoryStore.recordTransition(trail, "com.app.one")
        val loopReport = com.example.agent.TapMindErrorMemoryStore.detectAppPingPongLoop(trail, "com.app.one")
        assertTrue(loopReport.detected)
        assertTrue(loopReport.bouncedPackages.contains("com.app.one"))

        // Serialization round-trip preserves failure records without Android framework calls
        val entries = listOf(
            com.example.agent.LearnedFailureEntry(
                packageName = "com.app.one",
                note = "Unresponsive button on screen",
                occurrences = 2,
                lastSeenAtMs = 123456789L
            )
        )
        val raw = com.example.agent.TapMindErrorMemoryStore.serializeEntries(entries)
        val decoded = com.example.agent.TapMindErrorMemoryStore.deserializeEntries(raw)
        assertEquals(1, decoded.size)
        assertEquals("com.app.one", decoded[0].packageName)
        assertEquals(2, decoded[0].occurrences)

        val prompt = com.example.ai.LivePipeProtocol.FULL_AUTONOMY_SYSTEM_PROMPT
        assertTrue(prompt.contains("ZERO RESPONSE LENGTH LIMIT"))
        assertTrue(prompt.contains("LIVE GOOGLE SEARCH"))
        assertTrue(prompt.contains("ANTI-LOOP, PERSISTENT ERROR MEMORY & ALTERNATE SOURCES"))
        assertTrue(prompt.contains("CRITICAL-ONLY HUMAN-ASSIST WAIT MODE"))
        assertTrue(prompt.contains("NEVER move to the next milestone or the next planned task"))
    }

    @Test
    fun planModeFlashRanking_endpointIsolationAndModeSwitchToolCallsWork() {
        val ranked = AiProviderConfig.rankPlanFlashModels(
            listOf(
                "gemini-2.5-pro",
                "gemini-2.5-flash-lite",
                "gemini-2.0-flash",
                "gemini-3.5-flash",
                "gemini-2.5-flash",
                "gemini-3-flash"
            )
        )
        assertEquals(
            listOf(
                "gemini-3.5-flash",
                "gemini-3-flash",
                "gemini-2.5-flash",
                "gemini-2.0-flash",
                "gemini-2.5-pro",
                "gemini-2.5-flash-lite"
            ),
            ranked
        )

        val cfg = AiProviderConfig(
            mode = AiProviderMode.GROQ_API,
            geminiPlanProfile = com.example.ai.ProviderProfileConfig(
                apiKeys = listOf("AIzaPlanPrimary1234567890"),
                selectedModel = "gemini-3.5-flash",
                cachedFetchedModels = ranked
            ),
            geminiTaskProfile = com.example.ai.ProviderProfileConfig(
                apiKeys = listOf("AIzaExecuteKey1234567890")
            )
        )
        val planEp = AiProviderConfigStore.resolvePlanGeminiEndpoint(cfg)
        assertEquals(AiProviderMode.GEMINI_PLAN_MODE, planEp.mode)
        assertEquals("AIzaPlanPrimary1234567890", planEp.apiKey)
        assertEquals("gemini-3.5-flash", planEp.selectedModel)

        val execEp = AiProviderConfigStore.resolveTaskGeminiEndpoint(cfg)
        assertEquals(AiProviderMode.GEMINI_TASK_LIVE, execEp.mode)
        assertEquals("gemini-4-live", execEp.selectedModel)
        assertEquals("AIzaExecuteKey1234567890", execEp.apiKey)

        val roundTrip = AiProviderConfigStore.deserializeConfig(
            AiProviderConfigStore.serializeConfig(cfg)
        )
        assertEquals("AIzaPlanPrimary1234567890", roundTrip?.geminiPlanProfile?.primaryApiKey())
        assertEquals("gemini-3.5-flash", roundTrip?.geminiPlanProfile?.selectedModel)

        val toNormal = com.example.ai.LivePipeProtocol.parseToolCallToLiveTurn(
            toolName = "switch_to_normal_mode",
            args = mapOf("replyHindi" to kotlinx.serialization.json.JsonPrimitive("Normal mode khol raha hoon.")),
            roundTripMs = 55L,
            stepNumber = 0,
            modelTag = "PlanFlash",
            batchPrefix = "PLAN"
        )
        assertTrue(toNormal.switchToNormalModeRequested)

        val toPlan = com.example.ai.LivePipeProtocol.parseToolCallToLiveTurn(
            toolName = "switch_to_plan_mode",
            args = mapOf("replyHindi" to kotlinx.serialization.json.JsonPrimitive("Plan mode me wapas aa gaya.")),
            roundTripMs = 60L,
            stepNumber = 2,
            modelTag = "gemini-4-live",
            batchPrefix = "EXEC"
        )
        assertTrue(toPlan.switchToPlanModeRequested)
    }

    @Test
    fun planModeCustomBaseUrl_defaultsPreloadRoundTripAndSchemaConversion() {
        val defaults = AiProviderConfigStore.createDefaultInitialConfig()
        assertEquals(com.example.ai.PlanModeProviderType.GEMINI_FLASH, defaults.planModeProviderType)
        assertEquals(
            AiProviderConfig.CUSTOM_BASE_URL,
            defaults.planCustomBaseUrlProfile.baseUrl
        )

        val customCfg = defaults.copy(
            planModeProviderType = com.example.ai.PlanModeProviderType.CUSTOM_BASE_URL,
            planCustomBaseUrlProfile = com.example.ai.ProviderProfileConfig(
                baseUrl = "https://superavon-1.onrender.com/v1/",
                apiKeys = listOf("sk-plan-optional-key"),
                selectedKeyIndex = 0,
                selectedModel = "gpt-4o-mini",
                cachedFetchedModels = listOf("gpt-4o-mini", "llama-3.3-70b")
            ),
            customBaseUrlProfile = com.example.ai.ProviderProfileConfig(
                baseUrl = "https://normal-only.example.com/v1",
                selectedModel = "normal-model"
            )
        )

        val serialized = AiProviderConfigStore.serializeConfig(customCfg)
        val restored = AiProviderConfigStore.deserializeConfig(serialized)
        org.junit.Assert.assertNotNull(restored)
        assertEquals(com.example.ai.PlanModeProviderType.CUSTOM_BASE_URL, restored?.planModeProviderType)
        assertEquals("https://superavon-1.onrender.com/v1", restored?.planCustomBaseUrlProfile?.baseUrl)
        assertEquals("gpt-4o-mini", restored?.planCustomBaseUrlProfile?.selectedModel)
        assertEquals("sk-plan-optional-key", restored?.planCustomBaseUrlProfile?.primaryApiKey())
        assertEquals("https://normal-only.example.com/v1", restored?.customBaseUrlProfile?.baseUrl)
        assertEquals("normal-model", restored?.customBaseUrlProfile?.selectedModel)

        val ep = AiProviderConfigStore.resolvePlanCustomBaseUrlEndpoint(restored!!)
        assertEquals(AiProviderMode.CUSTOM_BASE_URL, ep.mode)
        assertEquals("https://superavon-1.onrender.com/v1", ep.baseUrl)
        assertEquals("gpt-4o-mini", ep.selectedModel)
        assertEquals("sk-plan-optional-key", ep.apiKey)
        assertTrue(restored.planBadgeLabel().contains("URL"))

        val lightPrompt = com.example.ai.GeminiTaskLiveWebSocketEngine.PLAN_MODE_LIGHTWEIGHT_SYSTEM_PROMPT
        assertTrue(lightPrompt.length < 1200)
        assertTrue(lightPrompt.contains("TapMind AI"))
        assertTrue(lightPrompt.contains("Shiv Singh"))
        assertTrue(lightPrompt.contains("save_task_plan"))
        assertTrue(lightPrompt.contains("web_search_live"))
        assertTrue(lightPrompt.contains("switch_to_execute_mode"))
    }

    @Test
    fun livePipeProtocol_normalizesAllActionAliasesDirectionsAndTopLevelCalls() {
        val actionsJson = kotlinx.serialization.json.Json.parseToJsonElement(
            """
            [
              {"action":"SCROLL_DOWN","scrollSteps":2,"scrollPixels":550},
              {"action":"SCROLL_UP"},
              {"action":"SCROLL_LEFT"},
              {"action":"SCROLL_RIGHT"},
              {"action":"SWIPE_LEFT"},
              {"action":"LONG_PRESS","x":400,"y":600},
              {"action":"TAP","x":500,"y":700},
              {"action":"INPUT_TEXT","value":"hello","submit":true},
              {"action":"PRESS_BACK"},
              {"action":"RECENTS"},
              {"action":"TAKE_SCREENSHOT"}
            ]
            """.trimIndent()
        ).let { it as kotlinx.serialization.json.JsonArray }

        val parsed = com.example.ai.LivePipeProtocol.parseLiveActionsJsonArray(actionsJson, prefix = "Test")
        assertEquals(11, parsed.size)
        assertEquals(AgentActionType.SCROLL, parsed[0].action)
        assertEquals("DOWN", parsed[0].direction)
        assertEquals(2, parsed[0].scrollSteps)
        assertEquals(550, parsed[0].scrollPixels)
        assertEquals(AgentActionType.SCROLL, parsed[1].action)
        assertEquals("UP", parsed[1].direction)
        assertEquals(AgentActionType.SCROLL, parsed[2].action)
        assertEquals("LEFT", parsed[2].direction)
        assertEquals(AgentActionType.SCROLL, parsed[3].action)
        assertEquals("RIGHT", parsed[3].direction)
        assertEquals(AgentActionType.SWIPE, parsed[4].action)
        assertEquals("LEFT", parsed[4].direction)
        assertEquals(AgentActionType.LONG_CLICK, parsed[5].action)
        assertEquals(400, parsed[5].x)
        assertEquals(AgentActionType.TAP_XY, parsed[6].action)
        assertEquals(AgentActionType.TYPE, parsed[7].action)
        assertEquals("hello", parsed[7].text)
        assertTrue(parsed[7].pressEnter)
        assertEquals(AgentActionType.BACK, parsed[8].action)
        assertEquals(AgentActionType.KEY_PRESS, parsed[9].action)
        assertEquals("RECENTS", parsed[9].text)
        assertEquals(AgentActionType.KEY_PRESS, parsed[10].action)
        assertEquals("TAKE_SCREENSHOT", parsed[10].text)

        val directTurn = com.example.ai.LivePipeProtocol.parseToolCallToLiveTurn(
            toolName = "scroll_right",
            args = mapOf("scrollSteps" to kotlinx.serialization.json.JsonPrimitive(2)),
            roundTripMs = 100L,
            stepNumber = 1,
            modelTag = "Test",
            batchPrefix = "Test"
        )
        assertEquals(AgentActionType.SCROLL, directTurn.decision.action)
        assertEquals("RIGHT", directTurn.decision.direction)
        assertEquals(2, directTurn.decision.scrollSteps)
    }

    @Test
    fun musicUtilityAndSelectiveVirtualBrowserRouting_followStrictSafetyPolicies() {
        val nextMatch = com.example.band.TapMindUtilityEngine.parseMusicControlCommand("next song")
        assertEquals("next_track", nextMatch?.action)

        val pauseMatch = com.example.band.TapMindUtilityEngine.parseMusicControlCommand("gaana pause karo")
        assertEquals("pause_music", pauseMatch?.action)

        val stopMatch = com.example.band.TapMindUtilityEngine.parseMusicControlCommand("stop music")
        assertEquals("stop_music", stopMatch?.action)

        val offlinePlay = com.example.band.TapMindUtilityEngine.parseMusicControlCommand("offline song chalao")
        assertEquals("play_music", offlinePlay?.action)
        assertEquals("", offlinePlay?.query)
        assertEquals(true, offlinePlay?.offlineOnly)

        val offlineSpecificPlay = com.example.band.TapMindUtilityEngine.parseMusicControlCommand("offline Arijit song chalao")
        assertEquals("play_music", offlineSpecificPlay?.action)
        assertEquals("Arijit", offlineSpecificPlay?.query)
        assertEquals(true, offlineSpecificPlay?.offlineOnly)

        // YouTube requests must NOT be stolen by the music transport shortcut
        assertEquals(null, com.example.band.TapMindUtilityEngine.parseMusicControlCommand("YouTube par pause karo"))

        // Virtual browser URL normalization enforces HTTP/HTTPS and blocks file:// or javascript:// schemes
        assertEquals(
            "https://example.com",
            com.example.browser.TapMindVirtualBrowserManager.normalizeRequestedUrl("https://example.com")
        )
        assertEquals(
            "https://wikipedia.org/wiki/India",
            com.example.browser.TapMindVirtualBrowserManager.normalizeRequestedUrl("wikipedia.org/wiki/India")
        )
        assertEquals(
            null,
            com.example.browser.TapMindVirtualBrowserManager.normalizeRequestedUrl("file:///etc/passwd")
        )
        assertEquals(
            null,
            com.example.browser.TapMindVirtualBrowserManager.normalizeRequestedUrl("javascript:alert(1)")
        )

        val prompt = com.example.ai.LivePipeProtocol.FULL_AUTONOMY_SYSTEM_PROMPT
        assertTrue(prompt.contains("music_control"))
        assertTrue(prompt.contains("SELECTIVE BACKGROUND VIRTUAL BROWSER"))
        assertTrue(prompt.contains("virtual_browser_open"))
    }
}
