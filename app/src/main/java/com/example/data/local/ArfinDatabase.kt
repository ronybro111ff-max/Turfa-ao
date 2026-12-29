package com.example.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        ConversationEntity::class,
        MessageEntity::class,
        MemoryFactEntity::class,
        MacroEntity::class,
        MacroHistoryEntity::class,
        AgentTaskEntity::class,
        GeneratedImageEntity::class,
        VoiceProfileEntity::class,
        ClonedVoiceEntity::class,
        SmartDeviceEntity::class,
        PcDeviceEntity::class,
        ReminderTaskEntity::class,
        ErrorLogEntity::class,
        JournalEntryEntity::class,
        SavedPhotoEntity::class,
        SpeakerSampleEntity::class
    ],
    version = 4,
    exportSchema = false
)
abstract class ArfinDatabase : RoomDatabase() {
    abstract fun conversationDao(): ConversationDao
    abstract fun memoryDao(): MemoryDao
    abstract fun macroDao(): MacroDao
    abstract fun agentTaskDao(): AgentTaskDao
    abstract fun generatedImageDao(): GeneratedImageDao
    abstract fun voiceProfileDao(): VoiceProfileDao
    abstract fun clonedVoiceDao(): ClonedVoiceDao
    abstract fun smartDeviceDao(): SmartDeviceDao
    abstract fun pcDeviceDao(): PcDeviceDao
    abstract fun productivityDao(): ProductivityDao
    abstract fun errorLogDao(): ErrorLogDao
    abstract fun journalDao(): JournalDao
    abstract fun savedPhotoDao(): SavedPhotoDao
    abstract fun speakerSampleDao(): SpeakerSampleDao

    companion object {
        @Volatile
        private var INSTANCE: ArfinDatabase? = null

        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `cloned_voices` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `name` TEXT NOT NULL,
                        `sampleFilePath` TEXT NOT NULL,
                        `remoteVoiceId` TEXT NOT NULL,
                        `engineType` TEXT NOT NULL,
                        `estimatedPitchHz` REAL NOT NULL,
                        `pitchMultiplier` REAL NOT NULL,
                        `rateMultiplier` REAL NOT NULL,
                        `recommendedGeminiVoice` TEXT NOT NULL,
                        `durationSec` REAL NOT NULL,
                        `isActive` INTEGER NOT NULL,
                        `createdAt` INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
            }
        }

        private val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `journal_entries` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `mood` TEXT NOT NULL,
                        `title` TEXT NOT NULL,
                        `content` TEXT NOT NULL,
                        `aiReflection` TEXT NOT NULL,
                        `createdAt` INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `saved_photos` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `filePath` TEXT NOT NULL,
                        `label` TEXT NOT NULL,
                        `aiAnalysis` TEXT NOT NULL,
                        `createdAt` INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
            }
        }

        private val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `voice_profiles` ADD COLUMN `role` TEXT NOT NULL DEFAULT 'OWNER'")
                db.execSQL("ALTER TABLE `voice_profiles` ADD COLUMN `embeddingCsv` TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE `voice_profiles` ADD COLUMN `sampleCount` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `voice_profiles` ADD COLUMN `verifyThreshold` REAL NOT NULL DEFAULT 0.78")
                db.execSQL("ALTER TABLE `voice_profiles` ADD COLUMN `lastVerifiedAt` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `voice_profiles` ADD COLUMN `lastConfidence` REAL NOT NULL DEFAULT 0.0")
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `speaker_samples` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `profileId` INTEGER NOT NULL,
                        `label` TEXT NOT NULL,
                        `filePath` TEXT NOT NULL,
                        `durationSec` REAL NOT NULL,
                        `pitchHz` REAL NOT NULL,
                        `energyDb` REAL NOT NULL,
                        `qualityScore` INTEGER NOT NULL,
                        `embeddingCsv` TEXT NOT NULL,
                        `createdAt` INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
            }
        }

        fun getInstance(context: Context): ArfinDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    ArfinDatabase::class.java,
                    "arfin_ai_local.db"
                )
                    .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4)
                    .build()
                    .also { INSTANCE = it }
            }
        }
    }
}
