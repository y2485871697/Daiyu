package app.daiyu.android.assistants

import app.daiyu.android.domain.ConversationId
import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import app.daiyu.android.storage.ConversationDatabase
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray

internal class AssistantInUseException : IllegalStateException("任务占用中")

/** Application-owned projection. The database, not preferences or the flow, is authoritative. */
class SqliteAssistantStore(private val database: ConversationDatabase) : AssistantStore {
    // An unavailable store is visible as an empty projection, never a replacement seed.
    // Initialization still throws to the controller recovery gate; source data is untouched.
    private data class Publication(val snapshot: LegacyAssistantCodec.Snapshot, val revision: Long)
    private fun publication(db: SQLiteDatabase) = Publication(readSnapshot(db), db.rawQuery(
        "SELECT revision FROM assistant_selection WHERE id=1", null).use { check(it.moveToFirst()); it.getLong(0) })
    private val initial = runCatching { current() }
    private val profiles = MutableStateFlow(initial.getOrNull()?.snapshot?.profiles.orEmpty())
    private val selected = MutableStateFlow(initial.getOrNull()?.snapshot?.selectedId.orEmpty())
    private val publicationLock = Any()
    private var publishedRevision = initial.getOrNull()?.revision ?: -1L
    fun requireReady() { initial.getOrThrow() }
    private fun current(): Publication {
        val db=database.readableDatabase
        db.beginTransaction()
        try { return publication(db).also { db.setTransactionSuccessful() } }
        finally { db.endTransaction() }
    }
    override val assistants = profiles.asStateFlow()
    override val selectedId = selected.asStateFlow()

    override fun read(id: String): AssistantProfile? = current().snapshot.profiles.firstOrNull { it.id == id }

    /** Only skill selection is local. The editor never writes it back into the shared profile. */
    internal fun forConversation(owner: ConversationId?): AssistantStore = ConversationView(owner)

    internal inner class ConversationView(private val owner: ConversationId?) : AssistantStore by this@SqliteAssistantStore {
        override fun read(id: String): AssistantProfile? = app.daiyu.android.context.DatabaseTransactions {
            database.readableDatabase
        }.run { db ->
            readSnapshot(db).profiles.firstOrNull { it.id == id }?.let { ConversationSkills.resolve(db, owner, it) }
        }

        override fun automaticMemoryWriteGrant(profile: AssistantProfile): Long? = synchronized(mutationLock) {
            val shared = this@SqliteAssistantStore.read(profile.id) ?: return@synchronized null
            if (read(profile.id) != profile) null else this@SqliteAssistantStore.automaticMemoryWriteGrant(shared)
        }

        override fun compareAndSet(expected: AssistantProfile, updated: AssistantProfile): AssistantProfile = change { db ->
            val shared = readSnapshot(db).profiles.singleOrNull { it.id == expected.id }
                ?: throw StaleAssistantProfileException()
            if (ConversationSkills.resolve(db, owner, shared) != expected) throw StaleAssistantProfileException()
            val saved = updateProfile(db, shared, updated.copy(enabledSkillIds = shared.enabledSkillIds))
            if (updated.enabledSkillIds != expected.enabledSkillIds) ConversationSkills.save(db, owner, updated)
            ConversationSkills.resolve(db, owner, saved)
        }
    }

    override fun automaticMemoryWriteGrant(profile: AssistantProfile): Long? = synchronized(mutationLock) {
        val state = current()
        state.revision.takeIf { profile.memoryEnabled && profile.autoMemoryWriteEnabled &&
            state.snapshot.profiles.any { it == profile } }
    }

    override fun withAutomaticMemoryWrite(id: String, grant: Long, deleting: Boolean, commit: () -> AssistantMemorySnapshot): AssistantMemorySnapshot =
        synchronized(mutationLock) {
            val state = current()
            if (state.revision != grant || state.snapshot.profiles.none {
                    it.id == id && it.memoryEnabled && it.autoMemoryWriteEnabled && (!deleting || it.autoMemoryDeleteEnabled)
                }) throw AssistantMemoryUnavailable()
            // The read transaction has ended, but profile modifications cannot pass this gate.
            commit()
        }

    private fun <T> change(work: (SQLiteDatabase) -> T): T = synchronized(mutationLock) {

        val db = database.writableDatabase
        db.beginTransaction()
        val result: T
        val next: Publication
        try {
            result = work(db)
            db.execSQL("UPDATE assistant_selection SET revision=revision+1 WHERE id=1")
            next = publication(db)
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        // Publish only after SQLite commits.
        LiveAssistant.changed()
        synchronized(publicationLock) {
            if(next.revision > publishedRevision) {
                profiles.value = next.snapshot.profiles
                selected.value = next.snapshot.selectedId
                publishedRevision = next.revision
            }
        }
        result
    }

    override fun save(profile: AssistantProfile): AssistantProfile = change { db ->
        AssistantStorage.id(profile.id)
        val value = profile.copy(name = profile.name.trim().ifBlank { AssistantPrompt.DEFAULT_NAME },
            enabledSkillIds = profile.enabledSkillIds.toList())
        val position = db.rawQuery("SELECT position FROM assistants WHERE id=?", arrayOf(value.id)).use {
            if (it.moveToFirst()) it.getLong(0) else db.rawQuery("SELECT coalesce(max(position),-1)+1 FROM assistants", null).use { c -> c.moveToFirst(); c.getLong(0) }
        }
        val values = values(value, position)
        if (db.update("assistants", values, "id=?", arrayOf(value.id)) == 0)
            check(db.insertOrThrow("assistants", null, values) != -1L)
        check(readSnapshot(db).profiles.single { it.id == value.id } == value) { "助手保存回执不匹配" }
        value
    }

    override fun compareAndSet(expected: AssistantProfile, updated: AssistantProfile): AssistantProfile =
        change { db -> updateProfile(db, expected, updated) }

    private fun updateProfile(db: SQLiteDatabase, expected: AssistantProfile, updated: AssistantProfile): AssistantProfile {
        require(expected.id == updated.id)
        AssistantStorage.id(updated.id)
        // The same SQLite transaction owns comparison AND UPDATE. No insert/upsert here:
        // an editor whose row was deleted cannot resurrect it.
        if (readSnapshot(db).profiles.firstOrNull { it.id == expected.id } != expected)
            throw StaleAssistantProfileException()
        val value = updated.copy(name = updated.name.trim().ifBlank { AssistantPrompt.DEFAULT_NAME },
            enabledSkillIds = updated.enabledSkillIds.toList())
        val position = db.rawQuery("SELECT position FROM assistants WHERE id=?", arrayOf(expected.id)).use {
            check(it.moveToFirst()); it.getLong(0)
        }
        check(db.update("assistants", values(value, position), "id=?", arrayOf(expected.id)) == 1)
        check(readSnapshot(db).profiles.single { it.id == value.id } == value) { "助手保存回执不匹配" }
        return value
    }

    override fun delete(id: String) = change { db ->
        val before = readSnapshot(db)
        require(before.profiles.any { it.id == id }) { "助手不存在" }
        require(before.profiles.size > 1) { "必须保留至少一个助手" }
        if (db.rawQuery("SELECT 1 FROM conversations c JOIN messages m ON m.conversation_id=c.id WHERE c.assistant_id=? AND m.status='RUNNING' LIMIT 1",
            arrayOf(id)).use { it.moveToFirst() }) throw AssistantInUseException()
        check(db.delete("assistants", "id=?", arrayOf(id)) == 1)
        if (before.selectedId == id) check(db.update("assistant_selection", ContentValues().apply {
            put("selected_id", before.profiles.first { it.id != id }.id)
        }, "id=1", null) == 1)
        // Deliberately retain conversation assistant_id. A deleted binding is not a fallback.
        Unit
    }

    override fun select(id: String) = change { db ->
        require(readSnapshot(db).profiles.any { it.id == id }) { "助手不存在" }
        check(db.update("assistant_selection", ContentValues().apply { put("selected_id", id) }, "id=1", null) == 1)
        check(readSnapshot(db).selectedId == id) { "助手选择回执不匹配" }
        Unit
    }

    companion object {
        // Process-wide, including across multiple instances of this store.
        private val mutationLock = Any()
        private const val AUTO_MEMORY_COLUMN = "auto_memory_write_enabled INTEGER NOT NULL DEFAULT 0 CHECK(auto_memory_write_enabled IN (0,1))"

        private const val DELETE_MEMORY_COLUMN = "auto_memory_delete_enabled INTEGER NOT NULL DEFAULT 0 CHECK(auto_memory_delete_enabled IN (0,1))"

        // Additive on-open migration for v36 installations. An append grant never implies deletion.
        internal fun installDeleteMemoryColumn(db: SQLiteDatabase) {
            val present = db.rawQuery("PRAGMA table_info(assistants)", null).use { cursor ->
                generateSequence { if (cursor.moveToNext()) cursor.getString(1) else null }.any { it == "auto_memory_delete_enabled" }
            }
            if (!present) db.execSQL("ALTER TABLE assistants ADD COLUMN $DELETE_MEMORY_COLUMN")
        }

        internal fun installAutoMemoryColumn(db: SQLiteDatabase) {
            val present = db.rawQuery("PRAGMA table_info(assistants)", null).use { cursor ->
                generateSequence { if (cursor.moveToNext()) cursor.getString(1) else null }.any { it == "auto_memory_write_enabled" }
            }
            if (!present) db.execSQL("ALTER TABLE assistants ADD COLUMN $AUTO_MEMORY_COLUMN")
        }

        /** Called only in SQLiteOpenHelper's create/upgrade transaction. A parse failure rolls
         * back schema AND data/version. The source preferences remain intact even on success. */
        internal fun install(db: SQLiteDatabase, legacy: String?) {
            val seed = legacy?.let(LegacyAssistantCodec::decode) ?: LegacyAssistantCodec.Snapshot(
                listOf(SharedPreferencesAssistantStore.defaultProfile()), AssistantPrompt.DEFAULT_ID)
            db.execSQL("CREATE TABLE assistants(id TEXT PRIMARY KEY NOT NULL,name TEXT NOT NULL,prompt TEXT NOT NULL,description TEXT NOT NULL DEFAULT '',avatar_file_name TEXT,created_at INTEGER NOT NULL,memory_enabled INTEGER NOT NULL CHECK(memory_enabled IN (0,1)),enabled_skill_ids TEXT NOT NULL,position INTEGER NOT NULL UNIQUE,$AUTO_MEMORY_COLUMN,$DELETE_MEMORY_COLUMN)")
            db.execSQL("CREATE TABLE assistant_selection(id INTEGER PRIMARY KEY CHECK(id=1),selected_id TEXT NOT NULL,revision INTEGER NOT NULL DEFAULT 0)")
            seed.profiles.forEachIndexed { index, profile -> check(db.insertOrThrow("assistants", null, values(profile, index.toLong())) != -1L) }
            check(db.insertOrThrow("assistant_selection", null, ContentValues().apply { put("id", 1); put("selected_id", seed.selectedId) }) != -1L)
            check(readSnapshot(db) == seed) { "助手迁移回执不匹配；原数据保留" }
        }

        private fun values(p: AssistantProfile, position: Long) = ContentValues().apply {
            put("id", p.id); put("name", p.name); put("prompt", p.prompt); put("description", p.description); put("avatar_file_name", p.avatarFileName)
            put("created_at", p.createdAt); put("memory_enabled", if (p.memoryEnabled) 1 else 0)
            put("auto_memory_delete_enabled", if (p.autoMemoryDeleteEnabled) 1 else 0)
            put("auto_memory_write_enabled", if (p.autoMemoryWriteEnabled) 1 else 0)
            put("enabled_skill_ids", JSONArray(p.enabledSkillIds).toString()); put("position", position)
        }

        private fun readSnapshot(db: SQLiteDatabase): LegacyAssistantCodec.Snapshot {
            val profiles = db.rawQuery("SELECT id,name,prompt,avatar_file_name,created_at,memory_enabled,enabled_skill_ids,description,auto_memory_write_enabled,auto_memory_delete_enabled FROM assistants ORDER BY position", null).use { c ->
                buildList { while (c.moveToNext()) {
                    val skills = JSONArray(c.getString(6))
                    add(AssistantProfile(AssistantStorage.id(c.getString(0)), c.getString(1), c.getString(2), c.getString(3),
                        c.getLong(4), c.getInt(5) == 1, (0 until skills.length()).map { skills.getString(it) }, c.getString(7), c.getInt(8) == 1, c.getInt(9) == 1))
                } }
            }
            val selected = db.rawQuery("SELECT selected_id FROM assistant_selection WHERE id=1", null).use { check(it.moveToFirst()); it.getString(0) }
            check(profiles.any { it.id == selected }) { "助手选择损坏；原数据保留" }
            return LegacyAssistantCodec.Snapshot(profiles, selected)
        }
    }
}
