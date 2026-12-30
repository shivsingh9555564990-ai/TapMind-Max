package com.example.data

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "chat_sessions")
data class ChatSessionEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val title: String = "New Chat",
    val modeType: String = MODE_TASK, // "TASK" or "NORMAL" — strictly isolated histories
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    val isTaskCompleted: Boolean = false
) {
    companion object {
        const val MODE_TASK = "TASK"
        const val MODE_NORMAL = "NORMAL"
    }
}

@Entity(tableName = "chat_messages")
data class ChatMessageEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val sessionId: Long = 1L,
    val sender: String, // "USER", "PLAN", "STEP", "SYSTEM", "ERROR", "SUGGESTION", "NORMAL_AI"
    val text: String,
    val actionBadge: String? = null,
    val stepIndex: Int? = null,
    val suggestedNextTasks: String? = null, // Pipe-separated suggestions e.g. "Task 1|Task 2|Task 3"
    val timestamp: Long = System.currentTimeMillis()
)

@Entity(tableName = "agent_step_logs")
data class AgentStepLogEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val goal: String,
    val stepNumber: Int,
    val packageName: String,
    val actionType: String,
    val targetDescription: String,
    val outcome: String,
    val screenSummary: String,
    val timestamp: Long = System.currentTimeMillis()
)

@Entity(tableName = "agent_memory_checkpoint")
data class AgentCheckpointEntity(
    @PrimaryKey val id: Int = 1, // Singleton row for latest persistent agent state
    val lastGoal: String,
    val lastPackageName: String,
    val lastSearchQuery: String,
    val lastActionType: String,
    val lastThought: String,
    val completedStepsSummary: String,
    val suggestedNextTasks: String, // Pipe-separated next task suggestions
    val isTaskCompleted: Boolean,
    val updatedAt: Long = System.currentTimeMillis()
)

/**
 * Long-term personal memory vault for Normal AI Mode (name, class/exam, study goals, preferences).
 */
@Entity(tableName = "normal_ai_memories")
data class NormalMemoryEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val category: String = "Personal",
    val factKey: String,
    val factValue: String,
    val updatedAt: Long = System.currentTimeMillis()
)

/**
 * Saved Class / Meeting AI Short Notes + generated local PDF path (zero storage permissions).
 */
@Entity(tableName = "lecture_notes_pdf")
data class LectureNoteEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val title: String,
    val subject: String,
    val durationSeconds: Int,
    val summaryMarkdown: String,
    val spokenSummaryHindi: String,
    val pdfFilePath: String,
    val createdAt: Long = System.currentTimeMillis()
)
