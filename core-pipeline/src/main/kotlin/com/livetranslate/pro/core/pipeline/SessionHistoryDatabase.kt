package com.livetranslate.pro.core.pipeline

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Singleton

@Entity(tableName = "translation_sessions")
@Serializable
data class SessionEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val startedAtMs: Long,
    val title: String,
    val sourceLanguage: String,
    val targetLanguage: String
)

@Entity(tableName = "session_subtitles")
@Serializable
data class SubtitleEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val sessionId: Long,
    val timestampMs: Long,
    val sourceLang: String,
    val targetLang: String,
    val sourceText: String,
    val translatedText: String,
    val asrConfidence: Float,
    val latencyMs: Long,
    val appliedTerms: String = ""
)

@Dao
interface SessionHistoryDao {
    @Query("SELECT * FROM translation_sessions ORDER BY startedAtMs DESC")
    fun observeSessions(): Flow<List<SessionEntity>>

    @Query("SELECT * FROM session_subtitles ORDER BY timestampMs DESC LIMIT 500")
    fun observeAllSubtitles(): Flow<List<SubtitleEntity>>

    @Query("SELECT * FROM session_subtitles WHERE sessionId = :sessionId ORDER BY timestampMs ASC")
    suspend fun getSubtitlesForSession(sessionId: Long): List<SubtitleEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertSession(session: SessionEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertSubtitle(subtitle: SubtitleEntity): Long

    @Query("DELETE FROM session_subtitles WHERE sessionId = :sessionId")
    suspend fun deleteSubtitlesForSession(sessionId: Long)

    @Query("DELETE FROM translation_sessions WHERE id = :sessionId")
    suspend fun deleteSession(sessionId: Long)

    @Query("DELETE FROM session_subtitles")
    suspend fun clearAllSubtitles()

    @Query("DELETE FROM translation_sessions")
    suspend fun clearAllSessions()
}

@Database(
    entities = [SessionEntity::class, SubtitleEntity::class],
    version = 1,
    exportSchema = false
)
abstract class SessionHistoryDatabase : RoomDatabase() {
    abstract fun dao(): SessionHistoryDao
}

@Module
@InstallIn(SingletonComponent::class)
object PipelineDatabaseModule {
    @Provides
    @Singleton
    fun provideSessionHistoryDb(@ApplicationContext context: Context): SessionHistoryDatabase =
        Room.databaseBuilder(context, SessionHistoryDatabase::class.java, "livetranslate_history.db")
            .fallbackToDestructiveMigration()
            .build()

    @Provides
    fun provideSessionHistoryDao(db: SessionHistoryDatabase): SessionHistoryDao = db.dao()
}

object SessionExporter {
    private val json = Json { prettyPrint = true }

    fun toTxt(subtitles: List<SubtitleEntity>): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val sb = StringBuilder()
        for (s in subtitles) {
            sb.append("[${fmt.format(Date(s.timestampMs))}] (${s.sourceLang.uppercase()}→${s.targetLang.uppercase()}, ${s.latencyMs}ms)\n")
            sb.append("SRC: ${s.sourceText}\n")
            sb.append("TRN: ${s.translatedText}\n\n")
        }
        return sb.toString()
    }

    fun toSrt(subtitles: List<SubtitleEntity>): String {
        if (subtitles.isEmpty()) return ""
        val originMs = subtitles.minOf { it.timestampMs }
        val sb = StringBuilder()
        subtitles.forEachIndexed { idx, item ->
            val startRel = (item.timestampMs - originMs).coerceAtLeast(0L)
            val nextStart = subtitles.getOrNull(idx + 1)?.let { (it.timestampMs - originMs).coerceAtLeast(startRel + 800L) }
            val endRel = minOf(startRel + 3500L, nextStart ?: (startRel + 3500L))
            sb.append(idx + 1).append('\n')
            sb.append(formatSrtTime(startRel)).append(" --> ").append(formatSrtTime(endRel)).append('\n')
            sb.append(item.translatedText).append('\n')
            sb.append("(${item.sourceText})").append("\n\n")
        }
        return sb.toString()
    }

    fun toJson(subtitles: List<SubtitleEntity>): String = json.encodeToString(subtitles)

    internal fun formatSrtTime(ms: Long): String {
        val hours = ms / 3_600_000L
        val mins = (ms % 3_600_000L) / 60_000L
        val secs = (ms % 60_000L) / 1_000L
        val millis = ms % 1_000L
        return String.format(Locale.US, "%02d:%02d:%02d,%03d", hours, mins, secs, millis)
    }
}
