package com.example.data

import android.content.Context
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flatMapLatest

class ChatRepository(private val chatDao: ChatDao) {

    // Strictly isolated active session IDs: Task Mode vs Normal AI Mode NEVER mix!
    private val _activeTaskSessionId = MutableStateFlow(1L)
    val activeTaskSessionId: StateFlow<Long> = _activeTaskSessionId.asStateFlow()

    private val _activeNormalSessionId = MutableStateFlow(2L)
    val activeNormalSessionId: StateFlow<Long> = _activeNormalSessionId.asStateFlow()

    // Separate session streams
    val taskSessions: Flow<List<ChatSessionEntity>> =
        chatDao.getSessionsByMode(ChatSessionEntity.MODE_TASK)

    val normalSessions: Flow<List<ChatSessionEntity>> =
        chatDao.getSessionsByMode(ChatSessionEntity.MODE_NORMAL)

    // Separate message streams
    @OptIn(ExperimentalCoroutinesApi::class)
    val taskMessages: Flow<List<ChatMessageEntity>> = _activeTaskSessionId.flatMapLatest { sessionId ->
        chatDao.getMessagesForSession(sessionId)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    val normalMessages: Flow<List<ChatMessageEntity>> = _activeNormalSessionId.flatMapLatest { sessionId ->
        chatDao.getMessagesForSession(sessionId)
    }

    // Backward-compatible aliases (Task Mode primary)
    val activeSessionId: StateFlow<Long> = activeTaskSessionId
    val allSessions: Flow<List<ChatSessionEntity>> = taskSessions
    val allMessages: Flow<List<ChatMessageEntity>> = taskMessages

    val latestCheckpointFlow: Flow<AgentCheckpointEntity?> = chatDao.observeCheckpoint()

    suspend fun ensureActiveSessionInitialized(): Long {
        return ensureActiveSessionForMode(ChatSessionEntity.MODE_TASK)
    }

    suspend fun ensureActiveNormalSessionInitialized(): Long {
        return ensureActiveSessionForMode(ChatSessionEntity.MODE_NORMAL)
    }

    suspend fun ensureActiveSessionForMode(modeType: String): Long {
        val stateFlow = if (modeType == ChatSessionEntity.MODE_NORMAL) {
            _activeNormalSessionId
        } else {
            _activeTaskSessionId
        }
        val currentId = stateFlow.value
        val existing = chatDao.getSessionById(currentId)
        if (existing != null && existing.modeType == modeType) {
            return existing.id
        }
        val latest = chatDao.getLatestSessionByMode(modeType)
        if (latest != null) {
            stateFlow.value = latest.id
            return latest.id
        }
        val defaultTitle = if (modeType == ChatSessionEntity.MODE_NORMAL) {
            "New Normal AI Chat"
        } else {
            "New Task Chat"
        }
        val createdId = chatDao.insertSession(
            ChatSessionEntity(
                title = defaultTitle,
                modeType = modeType,
                createdAt = System.currentTimeMillis(),
                updatedAt = System.currentTimeMillis()
            )
        )
        stateFlow.value = createdId
        return createdId
    }

    /**
     * Creates a brand-new separate chat session strictly inside the specified mode (TASK or NORMAL)
     * without affecting sessions in the other mode.
     */
    suspend fun startNewSessionForMode(
        modeType: String,
        initialTitle: String = if (modeType == ChatSessionEntity.MODE_NORMAL) "New Normal AI Chat" else "New Task Chat"
    ): Long {
        if (modeType == ChatSessionEntity.MODE_TASK) {
            resetTaskExecutionMemory()
        }
        val now = System.currentTimeMillis()
        val newSessionId = chatDao.insertSession(
            ChatSessionEntity(
                title = initialTitle,
                modeType = modeType,
                createdAt = now,
                updatedAt = now,
                isTaskCompleted = false
            )
        )
        if (modeType == ChatSessionEntity.MODE_NORMAL) {
            _activeNormalSessionId.value = newSessionId
        } else {
            _activeTaskSessionId.value = newSessionId
        }
        return newSessionId
    }

    suspend fun startNewChatSession(initialTitle: String = "New Task Chat"): Long {
        return startNewSessionForMode(ChatSessionEntity.MODE_TASK, initialTitle)
    }

    suspend fun startNewNormalChatSession(initialTitle: String = "New Normal AI Chat"): Long {
        return startNewSessionForMode(ChatSessionEntity.MODE_NORMAL, initialTitle)
    }

    /**
     * Switches to an existing saved chat session by ID inside its own mode without mixing histories.
     */
    suspend fun switchToChatSession(sessionId: Long) {
        val session = chatDao.getSessionById(sessionId) ?: return
        if (session.modeType == ChatSessionEntity.MODE_NORMAL) {
            _activeNormalSessionId.value = session.id
        } else {
            resetTaskExecutionMemory()
            _activeTaskSessionId.value = session.id
        }
    }

    /**
     * Deletes a specific chat session from history; if active, switches to another session in the SAME mode.
     */
    suspend fun deleteChatSession(sessionId: Long) {
        val existing = chatDao.getSessionById(sessionId)
        val modeType = existing?.modeType ?: ChatSessionEntity.MODE_TASK
        chatDao.clearSessionMessages(sessionId)
        chatDao.deleteSessionById(sessionId)

        val stateFlow = if (modeType == ChatSessionEntity.MODE_NORMAL) {
            _activeNormalSessionId
        } else {
            _activeTaskSessionId
        }
        if (stateFlow.value == sessionId) {
            val latest = chatDao.getLatestSessionByMode(modeType)
            if (latest != null) {
                stateFlow.value = latest.id
            } else {
                startNewSessionForMode(modeType)
            }
        }
    }

    suspend fun markActiveSessionTaskCompleted() {
        val sessionId = ensureActiveSessionForMode(ChatSessionEntity.MODE_TASK)
        chatDao.updateSessionStatus(
            sessionId = sessionId,
            updatedAt = System.currentTimeMillis(),
            isCompleted = true
        )
    }

    // ===================== TASK MODE MESSAGES (ISOLATED) =====================

    suspend fun addUserMessage(text: String): Long {
        return addUserMessageForMode(ChatSessionEntity.MODE_TASK, text)
    }

    suspend fun addNormalUserMessage(text: String): Long {
        return addUserMessageForMode(ChatSessionEntity.MODE_NORMAL, text)
    }

    private suspend fun addUserMessageForMode(modeType: String, text: String): Long {
        val sessionId = ensureActiveSessionForMode(modeType)
        val cleanText = text.trim()
        val now = System.currentTimeMillis()
        val session = chatDao.getSessionById(sessionId)
        if (session != null) {
            val isDefaultTitle = session.title == "New Chat" ||
                session.title == "New Task Chat" ||
                session.title == "New Normal AI Chat" ||
                session.title.isBlank()
            val updatedTitle = if (isDefaultTitle) {
                cleanText.removePrefix("🎙️").removePrefix("⚡").trim().take(42).ifBlank { "Chat #$sessionId" }
            } else {
                session.title
            }
            chatDao.updateSessionTitleAndTime(sessionId, updatedTitle, now)
        }
        return chatDao.insertMessage(
            ChatMessageEntity(
                sessionId = sessionId,
                sender = "USER",
                text = cleanText,
                timestamp = now
            )
        )
    }

    suspend fun addPlanMessage(planText: String, modelUsed: String): Long {
        val sessionId = ensureActiveSessionForMode(ChatSessionEntity.MODE_TASK)
        return chatDao.insertMessage(
            ChatMessageEntity(
                sessionId = sessionId,
                sender = "PLAN",
                text = planText,
                actionBadge = "PLAN • $modelUsed"
            )
        )
    }

    suspend fun addStepMessage(
        stepNumber: Int,
        thought: String,
        actionBadge: String
    ): Long {
        val sessionId = ensureActiveSessionForMode(ChatSessionEntity.MODE_TASK)
        return chatDao.insertMessage(
            ChatMessageEntity(
                sessionId = sessionId,
                sender = "STEP",
                text = thought,
                actionBadge = actionBadge,
                stepIndex = stepNumber
            )
        )
    }

    suspend fun addSystemMessage(
        text: String,
        badge: String = "STATUS",
        suggestedTasks: List<String> = emptyList()
    ): Long {
        val sessionId = ensureActiveSessionForMode(ChatSessionEntity.MODE_TASK)
        return chatDao.insertMessage(
            ChatMessageEntity(
                sessionId = sessionId,
                sender = if (suggestedTasks.isNotEmpty()) "SUGGESTION" else "SYSTEM",
                text = text,
                actionBadge = badge,
                suggestedNextTasks = suggestedTasks.takeIf { it.isNotEmpty() }?.joinToString("|")
            )
        )
    }

    suspend fun addErrorMessage(text: String): Long {
        val sessionId = ensureActiveSessionForMode(ChatSessionEntity.MODE_TASK)
        return chatDao.insertMessage(
            ChatMessageEntity(
                sessionId = sessionId,
                sender = "ERROR",
                text = text,
                actionBadge = "ALERT"
            )
        )
    }

    // ===================== NORMAL AI MODE MESSAGES (ISOLATED) =====================

    suspend fun addNormalAiReplyMessage(
        text: String,
        badge: String = "NORMAL AI ⚡"
    ): Long {
        val sessionId = ensureActiveSessionForMode(ChatSessionEntity.MODE_NORMAL)
        chatDao.updateSessionStatus(sessionId, System.currentTimeMillis(), isCompleted = false)
        return chatDao.insertMessage(
            ChatMessageEntity(
                sessionId = sessionId,
                sender = "NORMAL_AI",
                text = text,
                actionBadge = badge
            )
        )
    }

    suspend fun addNormalSystemMessage(
        text: String,
        badge: String = "LIVE WS"
    ): Long {
        val sessionId = ensureActiveSessionForMode(ChatSessionEntity.MODE_NORMAL)
        return chatDao.insertMessage(
            ChatMessageEntity(
                sessionId = sessionId,
                sender = "SYSTEM",
                text = text,
                actionBadge = badge
            )
        )
    }

    suspend fun addNormalErrorMessage(text: String): Long {
        val sessionId = ensureActiveSessionForMode(ChatSessionEntity.MODE_NORMAL)
        return chatDao.insertMessage(
            ChatMessageEntity(
                sessionId = sessionId,
                sender = "ERROR",
                text = text,
                actionBadge = "ALERT"
            )
        )
    }

    // Long-Term Personal Memory (Normal AI Mode)
    val allMemories: Flow<List<NormalMemoryEntity>> = chatDao.observeMemories()

    suspend fun savePersonalMemory(
        factKey: String,
        factValue: String,
        category: String = "Personal"
    ): Long {
        val cleanKey = factKey.trim().take(80)
        val cleanVal = factValue.trim().take(240)
        if (cleanKey.isBlank() || cleanVal.isBlank()) return -1L
        val existing = chatDao.findMemoryByKey(cleanKey)
        val entity = if (existing != null) {
            existing.copy(
                category = category.trim().ifBlank { existing.category },
                factValue = cleanVal,
                updatedAt = System.currentTimeMillis()
            )
        } else {
            NormalMemoryEntity(
                category = category.trim().ifBlank { "Personal" },
                factKey = cleanKey,
                factValue = cleanVal,
                updatedAt = System.currentTimeMillis()
            )
        }
        return chatDao.upsertMemory(entity)
    }

    suspend fun getAllMemoriesList(limit: Int = 50): List<NormalMemoryEntity> {
        return chatDao.getRecentMemories(limit)
    }

    suspend fun deletePersonalMemoryByQuery(query: String): NormalMemoryEntity? {
        val clean = query.trim().lowercase()
        if (clean.isBlank()) return null
        val all = chatDao.getRecentMemories(100)
        val match = all.firstOrNull { it.factKey.trim().lowercase() == clean }
            ?: all.firstOrNull {
                it.factKey.lowercase().contains(clean) ||
                    it.factValue.lowercase().contains(clean)
            } ?: return null
        chatDao.deleteMemoryById(match.id)
        return match
    }

    suspend fun deletePersonalMemory(id: Long) {
        chatDao.deleteMemoryById(id)
    }

    suspend fun clearAllPersonalMemories() {
        chatDao.clearAllMemories()
    }

    suspend fun getFormattedPersonalMemories(limit: Int = 30): String {
        val items = chatDao.getRecentMemories(limit)
        if (items.isEmpty()) return ""
        return items.joinToString("\n") { "- [${it.category}] ${it.factKey}: ${it.factValue}" }
    }

    // Class / Meeting AI Short Notes PDF
    val allLectureNotes: Flow<List<LectureNoteEntity>> = chatDao.observeLectureNotes()

    suspend fun getAllLectureNotesList(): List<LectureNoteEntity> {
        return chatDao.getAllLectureNotesList()
    }

    suspend fun findLectureNoteByQuery(query: String): LectureNoteEntity? {
        val all = chatDao.getAllLectureNotesList()
        if (all.isEmpty()) return null
        val trimmed = query.trim()
        if (trimmed.isBlank()) return all.firstOrNull()
        val idNum = trimmed.toLongOrNull()
        if (idNum != null) {
            all.firstOrNull { it.id == idNum }?.let { return it }
        }
        val lower = trimmed.lowercase()
        return all.firstOrNull { it.title.trim().lowercase() == lower }
            ?: all.firstOrNull {
                it.title.lowercase().contains(lower) || it.subject.lowercase().contains(lower)
            }
    }

    suspend fun saveLectureNote(note: LectureNoteEntity): Long {
        return chatDao.insertLectureNote(note)
    }

    suspend fun deleteLectureNote(id: Long) {
        val existing = chatDao.getLectureNoteById(id)
        if (existing != null && existing.pdfFilePath.isNotBlank()) {
            runCatching { java.io.File(existing.pdfFilePath).delete() }
        }
        chatDao.deleteLectureNoteById(id)
    }

    /**
     * Returns recent conversational messages ONLY from the active TASK session.
     */
    suspend fun getRecentSessionConversationForAi(limit: Int = 8): String {
        val sessionId = ensureActiveSessionForMode(ChatSessionEntity.MODE_TASK)
        return formatRecentConversationForSession(sessionId, limit)
    }

    /**
     * Returns the top [limit] latest messages from the active TASK session (in chronological order),
     * including user goals, plans, executed step logs, errors, and system updates so Gemini 4 Live
     * always has accurate recent task memory on every fresh start or retry.
     */
    suspend fun getRecentTaskHistoryForGeminiLive(limit: Int = 10): String {
        val sessionId = ensureActiveSessionForMode(ChatSessionEntity.MODE_TASK)
        val latest = chatDao.getRecentMessagesForSession(sessionId, limit)
            .filter { it.text.isNotBlank() }
            .reversed()
        if (latest.isEmpty()) return ""
        return latest.joinToString("\n") { msg ->
            val role = when (msg.sender) {
                "USER" -> "User"
                "PLAN" -> "PreviousPlan"
                "STEP" -> "PreviousStep"
                "ERROR" -> "PreviousError"
                "NORMAL_AI" -> "TapMind"
                else -> msg.actionBadge?.takeIf { it.isNotBlank() }?.let { "System[$it]" } ?: "System"
            }
            "$role: ${msg.text.replace(Regex("\\s+"), " ").trim().take(280)}"
        }
    }

    /**
     * Returns recent conversational messages ONLY from the active NORMAL AI session.
     */
    suspend fun getRecentNormalConversationForAi(limit: Int = 10): String {
        val sessionId = ensureActiveSessionForMode(ChatSessionEntity.MODE_NORMAL)
        return formatRecentConversationForSession(sessionId, limit)
    }

    private suspend fun formatRecentConversationForSession(sessionId: Long, limit: Int): String {
        val recent = chatDao.getRecentMessagesForSession(sessionId, limit * 2)
            .filter {
                it.sender == "USER" ||
                    it.sender == "NORMAL_AI" ||
                    (it.sender == "SYSTEM" && it.actionBadge?.startsWith("DOST") == true)
            }
            .take(limit)
            .reversed()
        if (recent.isEmpty()) return ""
        return recent.joinToString("\n") { msg ->
            val role = if (msg.sender == "USER") "User" else "TapMind"
            "$role: ${msg.text.take(260)}"
        }
    }

    suspend fun recordStepProgress(
        goal: String,
        stepNumber: Int,
        packageName: String,
        actionType: String,
        targetDescription: String,
        outcome: String,
        screenSummary: String,
        lastSearchQuery: String,
        suggestedNextTasks: List<String> = emptyList(),
        isCompleted: Boolean = false
    ) {
        chatDao.insertStepLog(
            AgentStepLogEntity(
                goal = goal,
                stepNumber = stepNumber,
                packageName = packageName,
                actionType = actionType,
                targetDescription = targetDescription,
                outcome = outcome,
                screenSummary = screenSummary
            )
        )

        val recentLogs = chatDao.getRecentStepLogs(10).reversed()
        val summaryText = recentLogs.joinToString("\n") { log ->
            "Step ${log.stepNumber} [${log.packageName.substringAfterLast('.')}] ${log.actionType}: ${log.targetDescription} -> ${log.outcome}"
        }

        chatDao.saveCheckpoint(
            AgentCheckpointEntity(
                id = 1,
                lastGoal = goal,
                lastPackageName = packageName,
                lastSearchQuery = lastSearchQuery,
                lastActionType = actionType,
                lastThought = targetDescription,
                completedStepsSummary = summaryText,
                suggestedNextTasks = suggestedNextTasks.joinToString("|"),
                isTaskCompleted = isCompleted,
                updatedAt = System.currentTimeMillis()
            )
        )
    }

    suspend fun getLatestCheckpoint(): AgentCheckpointEntity? {
        return chatDao.getLatestCheckpoint()
    }

    suspend fun clearHistoryForMode(modeType: String) {
        val sessions = chatDao.getLatestSessionByMode(modeType)
        // Clear all sessions & messages belonging strictly to this mode
        chatDao.clearSessionsByMode(modeType)
        if (modeType == ChatSessionEntity.MODE_TASK) {
            chatDao.clearStepLogs()
            chatDao.clearCheckpoint()
        }
        startNewSessionForMode(modeType)
        if (sessions != null) {
            chatDao.clearSessionMessages(sessions.id)
        }
    }

    suspend fun clearHistory() {
        chatDao.clearAll()
        chatDao.clearAllSessions()
        chatDao.clearStepLogs()
        chatDao.clearCheckpoint()
        startNewSessionForMode(ChatSessionEntity.MODE_TASK)
        startNewSessionForMode(ChatSessionEntity.MODE_NORMAL)
    }

    /**
     * Clears only the active task's step logs and checkpoint so old task data NEVER leaks into a new task.
     */
    suspend fun resetTaskExecutionMemory() {
        chatDao.clearStepLogs()
        chatDao.clearCheckpoint()
    }

    companion object {
        @Volatile
        private var INSTANCE: ChatRepository? = null

        fun getInstance(context: Context): ChatRepository {
            return INSTANCE ?: synchronized(this) {
                val dao = TapMindDatabase.getInstance(context).chatDao()
                val repo = ChatRepository(dao)
                INSTANCE = repo
                repo
            }
        }
    }
}
