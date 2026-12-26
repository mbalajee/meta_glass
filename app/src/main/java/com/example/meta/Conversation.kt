package com.example.meta

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.io.File
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

internal enum class Direction(val label: String) {
    GLASSES_TO_APP("Glasses → App"),
    APP_TO_GLASSES("App → Glasses"),
    APP("App"),
}

internal enum class EntryType(val label: String) {
    TRANSCRIPT("Transcript"),
    COMMAND("Command"),
    REPLY("Reply"),
    WEATHER("Weather"),
    PHOTO("Photo"),
    VIDEO("Video"),
    STATUS("Status"),
}

internal data class ConversationEntry(
    val id: Long,
    val time: Long,
    val direction: Direction,
    val type: EntryType,
    val text: String,
    val media: File? = null,
)

internal enum class VoiceCommand(val label: String) {
    PHOTO("Take a picture"),
    START_VIDEO("Start recording"),
    STOP_VIDEO("Stop recording"),
    WEATHER("What’s the weather?"),
    STOP_LISTENING("Stop listening");

    companion object {
        private val separators = Regex("[^a-z0-9]+")

        fun fromTranscript(text: String): VoiceCommand? =
            when (text.lowercase(Locale.ROOT).replace(separators, " ").trim()) {
                "take a picture", "take a photo", "snap a picture", "take a picture add to app",
                "take a picture and add to app", "take a picture and add it to the app" -> PHOTO
                "start recording", "start video", "start recording video", "record a video" -> START_VIDEO
                "stop recording", "stop video", "stop recording video", "end recording" -> STOP_VIDEO
                "weather", "current weather", "what s the weather", "whats the weather",
                "what is the weather", "how s the weather", "hows the weather",
                "what s the weather like", "whats the weather like", "what is the weather like",
                "what s the weather right now", "whats the weather right now", "what is the weather right now",
                "what s the weather today", "whats the weather today", "what is the weather today" -> WEATHER
                "stop listening", "end hands free mode" -> STOP_LISTENING
                else -> null
            }
    }
}

internal class ConversationStore(context: Context) : SQLiteOpenHelper(
    context, "glasses_conversation.db", null, 1,
) {
    private val io = Dispatchers.IO.limitedParallelism(1)
    private val mediaDirectory = File(context.filesDir, "conversation-media")
    private val entries = MutableStateFlow<List<ConversationEntry>>(emptyList())
    val timeline = entries.asStateFlow()

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE conversation (
                id INTEGER PRIMARY KEY,
                time INTEGER NOT NULL,
                direction TEXT NOT NULL,
                type TEXT NOT NULL,
                message TEXT NOT NULL,
                media TEXT
            )""",
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    suspend fun load() = withContext(io) {
        entries.value = readableDatabase.query(
            "conversation", arrayOf("id", "time", "direction", "type", "message", "media"),
            null, null, null, null, "id",
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add(
                        ConversationEntry(
                            cursor.getLong(0), cursor.getLong(1),
                            Direction.valueOf(cursor.getString(2)),
                            EntryType.valueOf(cursor.getString(3)),
                            cursor.getString(4),
                            cursor.getString(5)?.let { File(mediaDirectory, it) },
                        ),
                    )
                }
            }
        }
    }

    suspend fun append(direction: Direction, type: EntryType, text: String, media: File? = null) {
        withContext(io) {
            val time = System.currentTimeMillis()
            val id = writableDatabase.insertOrThrow("conversation", null, ContentValues().apply {
                put("time", time)
                put("direction", direction.name)
                put("type", type.name)
                put("message", text)
                put("media", media?.name)
            })
            entries.value += ConversationEntry(id, time, direction, type, text, media)
        }
    }

    fun newMedia(extension: String): File {
        check(mediaDirectory.isDirectory || mediaDirectory.mkdirs()) {
            "Unable to create the media folder."
        }
        return File(mediaDirectory, "${UUID.randomUUID()}.$extension")
    }
}
