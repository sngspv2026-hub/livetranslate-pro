package com.livetranslate.pro.core.glossary

import kotlinx.coroutines.flow.Flow
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class GlossaryRepository @Inject constructor(
    private val dao: GlossaryDao,
    val processor: GlossaryProcessor
) {
    val dictionaries: Flow<List<GlossaryDictionaryEntity>> = dao.observeDictionaries()
    val allTerms: Flow<List<GlossaryTermEntity>> = dao.observeAllTerms()

    suspend fun ensureSeeded() {
        if (dao.countTerms() > 0) return
        val dicts = listOf(
            GlossaryDictionaryEntity("builtin_drilling", "Бурение и КРС", "drilling", enabled = true, isBuiltIn = true),
            GlossaryDictionaryEntity("builtin_oil_gas", "Нефтегаз и переработка", "oil_gas", enabled = true, isBuiltIn = true),
            GlossaryDictionaryEntity("builtin_mechanical", "Механика и гидравлика", "mechanical", enabled = true, isBuiltIn = true),
            GlossaryDictionaryEntity("builtin_electrical", "Электрика и КИПиА", "electrical", enabled = true, isBuiltIn = true),
            GlossaryDictionaryEntity("builtin_it", "IT и АСУ ТП", "it", enabled = true, isBuiltIn = true)
        )
        dicts.forEach { dao.upsertDictionary(it) }

        val seedTerms = listOf(
            // Drilling (EN -> RU & TR -> RU)
            GlossaryTermEntity(dictionaryId = "builtin_drilling", domain = "drilling", sourceLang = "en", targetLang = "ru", sourceTerm = "blowout preventer", targetTerm = "противовыбросовый превентор (ПВО)", priority = 20),
            GlossaryTermEntity(dictionaryId = "builtin_drilling", domain = "drilling", sourceLang = "en", targetLang = "ru", sourceTerm = "BOP", targetTerm = "ПВО", priority = 25, caseSensitive = true, matchInflections = false),
            GlossaryTermEntity(dictionaryId = "builtin_drilling", domain = "drilling", sourceLang = "en", targetLang = "ru", sourceTerm = "mud pump", targetTerm = "буровой насос", priority = 20),
            GlossaryTermEntity(dictionaryId = "builtin_drilling", domain = "drilling", sourceLang = "en", targetLang = "ru", sourceTerm = "drill string", targetTerm = "бурильная колонна", priority = 20),
            GlossaryTermEntity(dictionaryId = "builtin_drilling", domain = "drilling", sourceLang = "en", targetLang = "ru", sourceTerm = "top drive", targetTerm = "верхний привод (СВП)", priority = 20),
            GlossaryTermEntity(dictionaryId = "builtin_drilling", domain = "drilling", sourceLang = "en", targetLang = "ru", sourceTerm = "bottom hole assembly", targetTerm = "КНБК", priority = 20),
            GlossaryTermEntity(dictionaryId = "builtin_drilling", domain = "drilling", sourceLang = "en", targetLang = "ru", sourceTerm = "MWD", targetTerm = "телеметрия MWD", priority = 25, caseSensitive = true, matchInflections = false),
            GlossaryTermEntity(dictionaryId = "builtin_drilling", domain = "drilling", sourceLang = "en", targetLang = "ru", sourceTerm = "casing", targetTerm = "обсадная колонна", priority = 15),
            GlossaryTermEntity(dictionaryId = "builtin_drilling", domain = "drilling", sourceLang = "tr", targetLang = "ru", sourceTerm = "sondaj çamuru", targetTerm = "буровой раствор", priority = 20),
            GlossaryTermEntity(dictionaryId = "builtin_drilling", domain = "drilling", sourceLang = "tr", targetLang = "ru", sourceTerm = "matkap ucu", targetTerm = "буровое долото", priority = 20),
            // Oil & Gas
            GlossaryTermEntity(dictionaryId = "builtin_oil_gas", domain = "oil_gas", sourceLang = "en", targetLang = "ru", sourceTerm = "wellhead", targetTerm = "устье скважины", priority = 18),
            GlossaryTermEntity(dictionaryId = "builtin_oil_gas", domain = "oil_gas", sourceLang = "en", targetLang = "ru", sourceTerm = "christmas tree", targetTerm = "фонтанная арматура", priority = 22),
            GlossaryTermEntity(dictionaryId = "builtin_oil_gas", domain = "oil_gas", sourceLang = "en", targetLang = "ru", sourceTerm = "manifold", targetTerm = "манифольд", priority = 15),
            GlossaryTermEntity(dictionaryId = "builtin_oil_gas", domain = "oil_gas", sourceLang = "en", targetLang = "ru", sourceTerm = "flare stack", targetTerm = "факельная установка", priority = 18),
            GlossaryTermEntity(dictionaryId = "builtin_oil_gas", domain = "oil_gas", sourceLang = "tr", targetLang = "ru", sourceTerm = "basınç vanası", targetTerm = "предохранительный клапан", priority = 20),
            // Mechanical
            GlossaryTermEntity(dictionaryId = "builtin_mechanical", domain = "mechanical", sourceLang = "en", targetLang = "ru", sourceTerm = "torque wrench", targetTerm = "динамометрический ключ", priority = 18),
            GlossaryTermEntity(dictionaryId = "builtin_mechanical", domain = "mechanical", sourceLang = "en", targetLang = "ru", sourceTerm = "shaft seal", targetTerm = "сальник вала", priority = 18),
            GlossaryTermEntity(dictionaryId = "builtin_mechanical", domain = "mechanical", sourceLang = "en", targetLang = "ru", sourceTerm = "bearing housing", targetTerm = "корпус подшипника", priority = 18),
            GlossaryTermEntity(dictionaryId = "builtin_mechanical", domain = "mechanical", sourceLang = "tr", targetLang = "ru", sourceTerm = "rulman", targetTerm = "подшипник", priority = 16),
            // Electrical
            GlossaryTermEntity(dictionaryId = "builtin_electrical", domain = "electrical", sourceLang = "en", targetLang = "ru", sourceTerm = "circuit breaker", targetTerm = "автоматический выключатель", priority = 18),
            GlossaryTermEntity(dictionaryId = "builtin_electrical", domain = "electrical", sourceLang = "en", targetLang = "ru", sourceTerm = "switchgear", targetTerm = "распределительное устройство (РУ)", priority = 18),
            GlossaryTermEntity(dictionaryId = "builtin_electrical", domain = "electrical", sourceLang = "en", targetLang = "ru", sourceTerm = "ground fault", targetTerm = "замыкание на землю", priority = 18),
            GlossaryTermEntity(dictionaryId = "builtin_electrical", domain = "electrical", sourceLang = "tr", targetLang = "ru", sourceTerm = "elektrik panosu", targetTerm = "электрощит", priority = 18),
            // IT / Automation
            GlossaryTermEntity(dictionaryId = "builtin_it", domain = "it", sourceLang = "en", targetLang = "ru", sourceTerm = "PLC", targetTerm = "ПЛК", priority = 25, caseSensitive = true, matchInflections = false),
            GlossaryTermEntity(dictionaryId = "builtin_it", domain = "it", sourceLang = "en", targetLang = "ru", sourceTerm = "SCADA", targetTerm = "SCADA", priority = 25, caseSensitive = true, matchInflections = false),
            GlossaryTermEntity(dictionaryId = "builtin_it", domain = "it", sourceLang = "en", targetLang = "ru", sourceTerm = "firmware", targetTerm = "прошивка", priority = 15),
            GlossaryTermEntity(dictionaryId = "builtin_it", domain = "it", sourceLang = "en", targetLang = "ru", sourceTerm = "deadlock", targetTerm = "взаимная блокировка", priority = 16)
        )
        dao.upsertTerms(seedTerms)
    }

    suspend fun getActiveTerms(domains: Set<String>, sourceLang: String, targetLang: String): List<GlossaryTermEntity> {
        ensureSeeded()
        val domainList = domains.ifEmpty { setOf("drilling", "oil_gas", "mechanical", "electrical", "it") }.toList()
        return dao.getActiveTerms(domainList, sourceLang.lowercase(), targetLang.lowercase())
    }

    suspend fun addOrUpdateTerm(term: GlossaryTermEntity): Long = dao.upsertTerm(term)
    suspend fun deleteTerm(id: Long) = dao.deleteTerm(id)
    suspend fun setDictionaryEnabled(id: String, enabled: Boolean) = dao.setDictionaryEnabled(id, enabled)

    suspend fun createDictionary(name: String, domain: String): GlossaryDictionaryEntity {
        val id = "user_${System.currentTimeMillis()}"
        val entity = GlossaryDictionaryEntity(id = id, name = name.trim(), domain = domain, enabled = true, isBuiltIn = false)
        dao.upsertDictionary(entity)
        return entity
    }

    suspend fun deleteDictionary(id: String) {
        dao.deleteTermsByDictionary(id)
        dao.deleteDictionary(id)
    }

    suspend fun importCsv(csvText: String, dictionaryId: String = "imported_csv"): Int {
        dao.upsertDictionary(
            GlossaryDictionaryEntity(
                id = dictionaryId,
                name = "Импорт CSV",
                domain = "drilling",
                enabled = true,
                isBuiltIn = false
            )
        )
        val parsed = processor.importCsv(csvText, dictionaryId)
        if (parsed.isNotEmpty()) dao.upsertTerms(parsed)
        return parsed.size
    }

    suspend fun importJson(jsonText: String, dictionaryId: String = "imported_json"): Int {
        dao.upsertDictionary(
            GlossaryDictionaryEntity(
                id = dictionaryId,
                name = "Импорт JSON",
                domain = "drilling",
                enabled = true,
                isBuiltIn = false
            )
        )
        val parsed = processor.importJson(jsonText, dictionaryId)
        if (parsed.isNotEmpty()) dao.upsertTerms(parsed)
        return parsed.size
    }
}
