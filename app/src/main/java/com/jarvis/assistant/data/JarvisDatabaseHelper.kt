package com.jarvis.assistant.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

class JarvisDatabaseHelper(context: Context) : SQLiteOpenHelper(
    context.applicationContext,
    DB_NAME,
    null,
    DB_VERSION
) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE $TABLE_MESSAGES (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                role TEXT NOT NULL,
                content TEXT NOT NULL,
                timestamp_ms INTEGER NOT NULL,
                traces_json TEXT NOT NULL DEFAULT '[]'
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE $TABLE_MEMORIES (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                mem_key TEXT NOT NULL UNIQUE,
                content TEXT NOT NULL,
                category TEXT NOT NULL DEFAULT 'general',
                updated_at_ms INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE $TABLE_AUDIT (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                timestamp_ms INTEGER NOT NULL,
                tool_name TEXT NOT NULL,
                arguments_json TEXT NOT NULL,
                risk_level TEXT NOT NULL,
                approved INTEGER NOT NULL,
                success INTEGER NOT NULL,
                summary TEXT NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE $TABLE_PROTOCOLS (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                name TEXT NOT NULL UNIQUE,
                trigger_phrase TEXT NOT NULL,
                description TEXT NOT NULL,
                command_prompt TEXT NOT NULL,
                is_built_in INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        createRemindersTable(db)
        createMeshTables(db)
        createTokenUsageTable(db)
        createNotesTable(db)
        seedDefaultProtocols(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            createRemindersTable(db)
        }
        if (oldVersion < 3) {
            ensureReminderDismissedColumn(db)
            createMeshTables(db)
        }
        if (oldVersion < 4) {
            createTokenUsageTable(db)
        }
        if (oldVersion < 5) {
            createNotesTable(db)
        }
        seedDefaultProtocols(db)
    }

    override fun onOpen(db: SQLiteDatabase) {
        super.onOpen(db)
        if (!db.isReadOnly) {
            runCatching { seedDefaultProtocols(db) }
        }
    }

    private fun createRemindersTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_REMINDERS (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                title TEXT NOT NULL,
                message TEXT NOT NULL,
                trigger_at_ms INTEGER NOT NULL,
                repeat_daily INTEGER NOT NULL DEFAULT 0,
                is_briefing INTEGER NOT NULL DEFAULT 0,
                active INTEGER NOT NULL DEFAULT 1,
                dismissed_at_ms INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
    }

    private fun ensureReminderDismissedColumn(db: SQLiteDatabase) {
        var hasCol = false
        db.rawQuery("PRAGMA table_info($TABLE_REMINDERS)", null).use { cursor ->
            val nameIdx = cursor.getColumnIndex("name")
            while (cursor.moveToNext()) {
                if (nameIdx >= 0 && cursor.getString(nameIdx).equals("dismissed_at_ms", ignoreCase = true)) {
                    hasCol = true
                    break
                }
            }
        }
        if (!hasCol) {
            db.execSQL("ALTER TABLE $TABLE_REMINDERS ADD COLUMN dismissed_at_ms INTEGER NOT NULL DEFAULT 0")
        }
    }

    private fun createMeshTables(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_MESH_DEVICES (
                device_id TEXT PRIMARY KEY,
                display_name TEXT NOT NULL,
                device_type TEXT NOT NULL DEFAULT 'other',
                platform TEXT NOT NULL DEFAULT 'android',
                capabilities_json TEXT NOT NULL DEFAULT '[]',
                lan_urls_json TEXT NOT NULL DEFAULT '[]',
                vpn_urls_json TEXT NOT NULL DEFAULT '[]',
                per_device_settings_json TEXT NOT NULL DEFAULT '{}',
                battery_pct INTEGER NOT NULL DEFAULT -1,
                charging INTEGER NOT NULL DEFAULT 0,
                app_version TEXT NOT NULL DEFAULT '',
                last_seen_ms INTEGER NOT NULL DEFAULT 0,
                updated_at_ms INTEGER NOT NULL DEFAULT 0,
                revoked INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_MESH_GLOBAL_CONFIG (
                config_id TEXT PRIMARY KEY,
                updated_at_ms INTEGER NOT NULL DEFAULT 0,
                iv TEXT NOT NULL DEFAULT '',
                ciphertext TEXT NOT NULL DEFAULT ''
            )
            """.trimIndent()
        )
    }

    private fun createTokenUsageTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_MESH_TOKEN_USAGE (
                mesh_id TEXT NOT NULL,
                device_id TEXT NOT NULL,
                device_name TEXT NOT NULL DEFAULT '',
                platform TEXT NOT NULL DEFAULT 'android',
                prompt_tokens INTEGER NOT NULL DEFAULT 0,
                cached_tokens INTEGER NOT NULL DEFAULT 0,
                output_tokens INTEGER NOT NULL DEFAULT 0,
                thought_tokens INTEGER NOT NULL DEFAULT 0,
                request_count INTEGER NOT NULL DEFAULT 0,
                total_cost_usd REAL NOT NULL DEFAULT 0.0,
                by_model_json TEXT NOT NULL DEFAULT '{}',
                reset_epoch_ms INTEGER NOT NULL DEFAULT 0,
                updated_at_ms INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY (mesh_id, device_id)
            )
            """.trimIndent()
        )
    }

    private fun createNotesTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_NOTES (
                note_id TEXT PRIMARY KEY,
                title TEXT NOT NULL,
                notebook TEXT NOT NULL DEFAULT 'Inbox',
                tags_json TEXT NOT NULL DEFAULT '[]',
                content_md TEXT NOT NULL DEFAULT '',
                pinned INTEGER NOT NULL DEFAULT 0,
                archived INTEGER NOT NULL DEFAULT 0,
                deleted INTEGER NOT NULL DEFAULT 0,
                source_context TEXT NOT NULL DEFAULT '',
                created_at_ms INTEGER NOT NULL,
                updated_at_ms INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS idx_notes_active_updated ON $TABLE_NOTES (deleted, pinned DESC, updated_at_ms DESC)"
        )
    }

    private fun seedDefaultProtocols(db: SQLiteDatabase) {
        val defaults = listOf(
            arrayOf(
                "Suit Diagnostics",
                "suit diagnostics",
                "Full device battery, thermal, RAM, storage & network telemetry report.",
                "Run full device diagnostics and deliver a concise Stark status report."
            ),
            arrayOf(
                "Morning Briefing",
                "morning briefing",
                "Check notifications, upcoming calendar events, weather, and mesh device battery readiness.",
                "Run device diagnostics, check live weather, read active notifications, check today's calendar events, check mesh_list_devices battery status, and deliver a crisp morning briefing."
            ),
            arrayOf(
                "Night Protocol",
                "night protocol",
                "Dim screen to 10%, silence ringer, enable Do Not Disturb, check battery.",
                "Initiate Night Protocol: set screen brightness to 10%, switch ringer mode to silent, enable Do Not Disturb, and report battery level."
            ),
            arrayOf(
                "Focus Protocol",
                "focus protocol",
                "Mesh-wide focus: enable DND, lower volume, and pause distracting media across other mesh devices.",
                "Initiate Focus Protocol across the mesh: enable Do Not Disturb on this device, set media volume to 25%, and if other mesh devices are online use mesh_device_action(target_device='others', action='media_pause') to pause distracting media."
            ),
            arrayOf(
                "Study Mode",
                "study mode",
                "Multi-device study focus: enable DND, silence distractions, and pause media on other devices.",
                "Initiate Study Mode across all online mesh devices: enable Do Not Disturb on this device, silence ringer, pause media on all other online mesh devices via mesh_device_action(target_device='others', action='media_pause'), and confirm study readiness."
            ),
            arrayOf(
                "Gaming Mode",
                "gaming mode",
                "Coordinate gaming session: enable phone DND, quiet distractions, and prep PC audio/relay.",
                "Initiate Gaming Mode across the mesh: enable Do Not Disturb on this device, lower distracting notifications, and if a desktop/laptop PC is online coordinate gaming relay and report readiness."
            ),
            arrayOf(
                "Bedtime",
                "bedtime",
                "Multi-device Bedtime: lock online PCs, enable DND, pause media everywhere, dim display, and turn off lights.",
                "Initiate Bedtime across all online mesh devices: lock any online desktop or laptop via mesh_device_action(action='lock_pc'), pause media on all other devices via mesh_device_action(target_device='others', action='media_pause'), enable Do Not Disturb and dim screen to 10% on this device, and if Home Assistant lights are configured turn them off."
            ),
            arrayOf(
                "Leaving Home",
                "leaving home",
                "Multi-device departure: lock PCs, pause media everywhere, and check weather & transit readiness.",
                "Initiate Leaving Home across the mesh: lock any online desktop or laptop PCs via mesh_device_action(action='lock_pc'), pause media on all other devices via mesh_device_action(target_device='others', action='media_pause'), turn off Home Assistant lights if configured, and give a quick weather/battery readiness check."
            ),
            arrayOf(
                "Stealth Mode",
                "stealth mode",
                "Silent ringer, zero media volume, dim display to 15%, flashlight off.",
                "Initiate Stealth Mode: set ringer to silent, set media volume to 0%, turn flashlight off, and set brightness to 15%."
            )
        )
        defaults.forEach { row ->
            val values = ContentValues().apply {
                put("name", row[0])
                put("trigger_phrase", row[1])
                put("description", row[2])
                put("command_prompt", row[3])
                put("is_built_in", 1)
            }
            db.insertWithOnConflict(TABLE_PROTOCOLS, null, values, SQLiteDatabase.CONFLICT_IGNORE)
        }
    }

    companion object {
        const val DB_NAME = "jarvis_core.db"
        const val DB_VERSION = 5

        const val TABLE_MESSAGES = "chat_messages"
        const val TABLE_MEMORIES = "memories"
        const val TABLE_AUDIT = "audit_logs"
        const val TABLE_PROTOCOLS = "protocols"
        const val TABLE_REMINDERS = "reminders"
        const val TABLE_MESH_DEVICES = "mesh_devices"
        const val TABLE_MESH_GLOBAL_CONFIG = "mesh_global_config"
        const val TABLE_MESH_TOKEN_USAGE = "mesh_token_usage"
        const val TABLE_NOTES = "notes"
    }
}
