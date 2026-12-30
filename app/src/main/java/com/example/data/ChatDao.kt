package com.example.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface ChatDao {
    // Chat Sessions (strictly partitioned by modeType: TASK vs NORMAL)
    @Query("SELECT * FROM chat_sessions ORDER BY updatedAt DESC, id DESC")
    fun getAllSessions(): Flow<List<ChatSessionEntity>>

    @Query("SELECT * FROM chat_sessions WHERE modeType = :modeType ORDER BY updatedAt DESC, id DESC")
    fun getSessionsByMode(modeType: String): Flow<List<ChatSessionEntity>>

    @Query("SELECT * FROM chat_sessions ORDER BY updatedAt DESC, id DESC LIMIT 1")
    suspend fun getLatestSession(): ChatSessionEntity?

    @Query("SELECT * FROM chat_sessions WHERE modeType = :modeType ORDER BY updatedAt DESC, id DESC LIMIT 1")
    suspend fun getLatestSessionByMode(modeType: String): ChatSessionEntity?

    @Query("SELECT * FROM chat_sessions WHERE id = :sessionId LIMIT 1")
    suspend fun getSessionById(sessionId: Long): ChatSessionEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertSession(session: ChatSessionEntity): Long

    @Query("DELETE FROM chat_sessions WHERE modeType = :modeType")
    suspend fun clearSessionsByMode(modeType: String)

    @Query("UPDATE chat_sessions SET title = :title, updatedAt = :updatedAt WHERE id = :sessionId")
    suspend fun updateSessionTitleAndTime(sessionId: Long, title: String, updatedAt: Long)

    @Query("UPDATE chat_sessions SET updatedAt = :updatedAt, isTaskCompleted = :isCompleted WHERE id = :sessionId")
    suspend fun updateSessionStatus(sessionId: Long, updatedAt: Long, isCompleted: Boolean)

    @Query("DELETE FROM chat_sessions WHERE id = :sessionId")
    suspend fun deleteSessionById(sessionId: Long)

    // Session-isolated Chat Messages
    @Query("SELECT * FROM chat_messages WHERE sessionId = :sessionId ORDER BY timestamp ASC, id ASC")
    fun getMessagesForSession(sessionId: Long): Flow<List<ChatMessageEntity>>

    @Query("SELECT * FROM chat_messages WHERE sessionId = :sessionId ORDER BY timestamp DESC, id DESC LIMIT :limit")
    suspend fun getRecentMessagesForSession(sessionId: Long, limit: Int): List<ChatMessageEntity>

    @Query("SELECT * FROM chat_messages ORDER BY timestamp ASC, id ASC")
    fun getAllMessages(): Flow<List<ChatMessageEntity>>

    @Query("SELECT * FROM chat_messages ORDER BY timestamp DESC, id DESC LIMIT :limit")
    suspend fun getRecentMessages(limit: Int): List<ChatMessageEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertMessage(message: ChatMessageEntity): Long

    @Query("DELETE FROM chat_messages WHERE sessionId = :sessionId")
    suspend fun clearSessionMessages(sessionId: Long)

    @Query("DELETE FROM chat_messages")
    suspend fun clearAll()

    @Query("DELETE FROM chat_sessions")
    suspend fun clearAllSessions()

    // Persistent Step Logs
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertStepLog(stepLog: AgentStepLogEntity): Long

    @Query("SELECT * FROM agent_step_logs ORDER BY timestamp DESC, id DESC LIMIT :limit")
    suspend fun getRecentStepLogs(limit: Int): List<AgentStepLogEntity>

    @Query("DELETE FROM agent_step_logs")
    suspend fun clearStepLogs()

    // Persistent Agent Checkpoint
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun saveCheckpoint(checkpoint: AgentCheckpointEntity)

    @Query("SELECT * FROM agent_memory_checkpoint WHERE id = 1 LIMIT 1")
    suspend fun getLatestCheckpoint(): AgentCheckpointEntity?

    @Query("SELECT * FROM agent_memory_checkpoint WHERE id = 1 LIMIT 1")
    fun observeCheckpoint(): Flow<AgentCheckpointEntity?>

    @Query("DELETE FROM agent_memory_checkpoint")
    suspend fun clearCheckpoint()

    // Long-Term Personal Memory (Normal AI Mode)
    @Query("SELECT * FROM normal_ai_memories ORDER BY updatedAt DESC, id DESC")
    fun observeMemories(): Flow<List<NormalMemoryEntity>>

    @Query("SELECT * FROM normal_ai_memories ORDER BY updatedAt DESC, id DESC LIMIT :limit")
    suspend fun getRecentMemories(limit: Int = 40): List<NormalMemoryEntity>

    @Query("SELECT * FROM normal_ai_memories WHERE LOWER(factKey) = LOWER(:factKey) LIMIT 1")
    suspend fun findMemoryByKey(factKey: String): NormalMemoryEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertMemory(memory: NormalMemoryEntity): Long

    @Query("DELETE FROM normal_ai_memories WHERE id = :id")
    suspend fun deleteMemoryById(id: Long)

    @Query("DELETE FROM normal_ai_memories")
    suspend fun clearAllMemories()

    // Class / Meeting AI Short Notes PDF
    @Query("SELECT * FROM lecture_notes_pdf ORDER BY createdAt DESC, id DESC")
    fun observeLectureNotes(): Flow<List<LectureNoteEntity>>

    @Query("SELECT * FROM lecture_notes_pdf ORDER BY createdAt DESC, id DESC")
    suspend fun getAllLectureNotesList(): List<LectureNoteEntity>

    @Query("SELECT * FROM lecture_notes_pdf WHERE id = :id LIMIT 1")
    suspend fun getLectureNoteById(id: Long): LectureNoteEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertLectureNote(note: LectureNoteEntity): Long

    @Query("DELETE FROM lecture_notes_pdf WHERE id = :id")
    suspend fun deleteLectureNoteById(id: Long)
}
