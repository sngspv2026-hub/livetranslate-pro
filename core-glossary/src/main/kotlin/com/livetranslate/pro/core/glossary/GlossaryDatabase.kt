package com.livetranslate.pro.core.glossary

import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomDatabase
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.Serializable

@Entity(tableName = "glossary_dictionaries")
@Serializable
data class GlossaryDictionaryEntity(
    @PrimaryKey val id: String,
    val name: String,
    val domain: String,
    val enabled: Boolean = true,
    val isBuiltIn: Boolean = false
)

@Entity(tableName = "glossary_terms")
@Serializable
data class GlossaryTermEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val dictionaryId: String = "default_engineering",
    val domain: String = "drilling",
    val sourceLang: String = "en",
    val targetLang: String = "ru",
    val sourceTerm: String,
    val targetTerm: String,
    val priority: Int = 10,
    val caseSensitive: Boolean = false,
    val matchInflections: Boolean = true,
    val notes: String = ""
)

@Dao
interface GlossaryDao {
    @Query("SELECT * FROM glossary_dictionaries ORDER BY isBuiltIn DESC, name ASC")
    fun observeDictionaries(): Flow<List<GlossaryDictionaryEntity>>

    @Query("SELECT * FROM glossary_terms ORDER BY priority DESC, length(sourceTerm) DESC")
    fun observeAllTerms(): Flow<List<GlossaryTermEntity>>

    @Query(
        """
        SELECT t.* FROM glossary_terms t
        LEFT JOIN glossary_dictionaries d ON t.dictionaryId = d.id
        WHERE (d.enabled IS NULL OR d.enabled = 1)
          AND t.domain IN (:domains)
          AND (t.sourceLang = :sourceLang OR t.sourceLang = '*')
          AND (t.targetLang = :targetLang OR t.targetLang = '*')
        ORDER BY t.priority DESC, length(t.sourceTerm) DESC
        """
    )
    suspend fun getActiveTerms(
        domains: List<String>,
        sourceLang: String,
        targetLang: String
    ): List<GlossaryTermEntity>

    @Query("SELECT COUNT(*) FROM glossary_terms")
    suspend fun countTerms(): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertDictionary(dict: GlossaryDictionaryEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertTerm(term: GlossaryTermEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertTerms(terms: List<GlossaryTermEntity>)

    @Query("UPDATE glossary_dictionaries SET enabled = :enabled WHERE id = :id")
    suspend fun setDictionaryEnabled(id: String, enabled: Boolean)

    @Query("DELETE FROM glossary_terms WHERE id = :id")
    suspend fun deleteTerm(id: Long)

    @Query("DELETE FROM glossary_terms WHERE dictionaryId = :dictId")
    suspend fun deleteTermsByDictionary(dictId: String)

    @Query("DELETE FROM glossary_dictionaries WHERE id = :dictId AND isBuiltIn = 0")
    suspend fun deleteDictionary(dictId: String)
}

@Database(
    entities = [GlossaryDictionaryEntity::class, GlossaryTermEntity::class],
    version = 1,
    exportSchema = false
)
abstract class GlossaryDatabase : RoomDatabase() {
    abstract fun glossaryDao(): GlossaryDao
}
