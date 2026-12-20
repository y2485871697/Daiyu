package app.daiyu.android.assistants

import android.database.sqlite.SQLiteDatabase
import app.daiyu.android.domain.ConversationId
import org.json.JSONArray

/** Missing means the legacy assistant default; [] is an explicit selection of no skills. */
internal object ConversationSkills {
    fun install(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE IF NOT EXISTS conversation_skills(
            owner TEXT NOT NULL, assistant TEXT NOT NULL, ids TEXT NOT NULL,
            PRIMARY KEY(owner,assistant))""")
        db.execSQL("""CREATE TRIGGER IF NOT EXISTS remove_conversation_skills AFTER DELETE ON conversations
            BEGIN DELETE FROM conversation_skills WHERE owner=OLD.id; END""")
        db.execSQL("""CREATE TRIGGER IF NOT EXISTS remove_assistant_skills AFTER DELETE ON assistants
            BEGIN DELETE FROM conversation_skills WHERE assistant=OLD.id; END""")
    }

    fun resolve(db: SQLiteDatabase, owner: ConversationId?, profile: AssistantProfile): AssistantProfile =
        db.rawQuery("SELECT ids FROM conversation_skills WHERE owner=? AND assistant=?",
            arrayOf(owner?.value.orEmpty(), profile.id)).use { row ->
            if (!row.moveToFirst()) profile else {
                val ids = JSONArray(row.getString(0))
                profile.copy(enabledSkillIds = List(ids.length()) { ids.getString(it) })
            }
        }

    fun save(db: SQLiteDatabase, owner: ConversationId?, profile: AssistantProfile) {
        if (owner != null && !db.rawQuery("SELECT 1 FROM conversations WHERE id=?", arrayOf(owner.value))
                .use { it.moveToFirst() }) throw StaleAssistantProfileException()
        db.execSQL("INSERT OR REPLACE INTO conversation_skills(owner,assistant,ids) VALUES(?,?,?)",
            arrayOf(owner?.value.orEmpty(), profile.id, JSONArray(profile.enabledSkillIds).toString()))
    }

    /** Copy in the same transaction as the conversation, including settings for alternate assistants. */
    fun inherit(db: SQLiteDatabase, source: ConversationId?, target: ConversationId) {
        db.execSQL("INSERT INTO conversation_skills(owner,assistant,ids) SELECT ?,assistant,ids FROM conversation_skills WHERE owner=?",
            arrayOf(target.value, source?.value.orEmpty()))
    }
}
