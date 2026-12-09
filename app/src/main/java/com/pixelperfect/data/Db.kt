package com.pixelperfect.data

import android.content.Context
import androidx.room.*
import kotlinx.coroutines.flow.Flow

object Status { const val QUEUED = "QUEUED"; const val RUNNING = "RUNNING"; const val DONE = "DONE"; const val FAILED = "FAILED"; const val CANCELLED = "CANCELLED" }

@Entity(tableName = "jobs", indices = [Index("key")])
data class JobEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val key: String,
    val createdAt: Long,
    val status: String,
    val optionsJson: String,
)

@Entity(
    tableName = "items",
    foreignKeys = [ForeignKey(JobEntity::class, ["id"], ["jobId"], onDelete = ForeignKey.CASCADE)],
    indices = [Index("jobId")],
)
data class ItemEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val jobId: Long,
    val uri: String,
    val name: String,
    val outBase: String,
    val srcBytes: Long,
    val srcW: Int,
    val srcH: Int,
    val rotation: Int = 0,
    val cropL: Float? = null, val cropT: Float? = null, val cropR: Float? = null, val cropB: Float? = null,
    val status: String = Status.QUEUED,
    val progress: Int = 0,
    val stage: String = "",
    val error: String? = null,
    val outPath: String? = null,
    val outBytes: Long = 0,
    val outW: Int = 0,
    val outH: Int = 0,
    val outMime: String? = null,
    val outFormat: String? = null,
    val quality: Int = 0,
    val ssim: Double = 0.0,
    val minTileSsim: Double = 0.0,
    val qualityPassed: Boolean = true,
    val targetReached: Int = -1, // -1 n/a, 0 no, 1 yes
    val notes: String = "",
    val durationMs: Long = 0,
    val savedUri: String? = null,
    val dateMs: Long = 0,
    /** Unused since the replace-originals feature was removed; kept so the schema stays compatible. */
    val origDeleted: Boolean = false,
    /** MediaStore RELATIVE_PATH of the original (e.g. "DCIM/Camera/"), null if unknown. */
    val srcFolder: String? = null,
    /** True when optimizing would not have made the photo meaningfully smaller: the result is kept in the app but NOT saved to the gallery. */
    val noGain: Boolean = false,
)

data class JobSummary(
    val id: Long, val createdAt: Long, val status: String,
    val total: Int, val done: Int, val failed: Int, val srcBytes: Long, val outBytes: Long,
)

@Dao
interface JobDao {
    @Insert suspend fun insertJob(j: JobEntity): Long
    @Insert suspend fun insertItems(items: List<ItemEntity>)
    @Query("SELECT * FROM jobs WHERE id = :id") suspend fun job(id: Long): JobEntity?
    @Query("SELECT * FROM jobs WHERE id = :id") fun jobFlow(id: Long): Flow<JobEntity?>
    @Query("SELECT * FROM jobs WHERE `key` = :key AND status IN ('QUEUED','RUNNING') LIMIT 1") suspend fun activeByKey(key: String): JobEntity?
    @Query("SELECT * FROM jobs WHERE status IN ('QUEUED','RUNNING')") suspend fun activeJobs(): List<JobEntity>
    @Query("UPDATE jobs SET status = :s WHERE id = :id") suspend fun setJobStatus(id: Long, s: String)
    @Query("DELETE FROM jobs WHERE id = :id") suspend fun deleteJob(id: Long)

    @Query("SELECT * FROM items WHERE jobId = :jobId ORDER BY id") fun itemsFlow(jobId: Long): Flow<List<ItemEntity>>
    @Query("SELECT * FROM items WHERE jobId = :jobId ORDER BY id") suspend fun items(jobId: Long): List<ItemEntity>
    @Query("SELECT * FROM items WHERE id = :id") suspend fun item(id: Long): ItemEntity?
    @Query("SELECT * FROM items WHERE id = :id") fun itemFlow(id: Long): Flow<ItemEntity?>
    @Query("SELECT * FROM items WHERE jobId = :jobId AND status = 'QUEUED' ORDER BY id") suspend fun queued(jobId: Long): List<ItemEntity>
    @Update suspend fun updateItem(i: ItemEntity)
    @Query("UPDATE items SET status = :s, progress = :p, stage = :stage, error = NULL WHERE id = :id")
    suspend fun setItemState(id: Long, s: String, p: Int, stage: String)
    @Query("UPDATE items SET progress = :p, stage = :stage WHERE id = :id AND status = 'RUNNING'")
    suspend fun setProgress(id: Long, p: Int, stage: String)
    @Query("UPDATE items SET status = 'QUEUED', progress = 0, stage = '' WHERE jobId = :jobId AND status = 'RUNNING'")
    suspend fun resetRunning(jobId: Long)
    @Query("UPDATE items SET status = 'QUEUED', progress = 0, stage = '', error = NULL WHERE jobId = :jobId AND status = 'FAILED'")
    suspend fun requeueFailed(jobId: Long)
    @Query("UPDATE items SET status = 'CANCELLED', stage = 'Cancelled' WHERE jobId = :jobId AND status IN ('QUEUED','RUNNING')")
    suspend fun cancelPending(jobId: Long)
    @Query("UPDATE items SET savedUri = :uri WHERE id = :id") suspend fun setSaved(id: Long, uri: String)
    @Query("UPDATE items SET savedUri = NULL WHERE id = :id") suspend fun clearSaved(id: Long)
    @Query("UPDATE items SET noGain = :v WHERE id = :id") suspend fun setNoGain(id: Long, v: Boolean)
    @Query("UPDATE items SET notes = :notes WHERE id = :id") suspend fun setNotes(id: Long, notes: String)
    /** Unused (replace-originals feature removed); kept for schema compatibility. */
    @Query("UPDATE items SET origDeleted = 1 WHERE id IN (:ids)") suspend fun setDeleted(ids: List<Long>)

    /** Finished (not QUEUED/RUNNING) jobs created before [cutoff]: due for purge. */
    @Query("SELECT id FROM jobs WHERE createdAt < :cutoff AND status NOT IN ('QUEUED','RUNNING')")
    suspend fun expiredJobIds(cutoff: Long): List<Long>
    @Query("SELECT id FROM jobs") suspend fun allJobIds(): List<Long>

    /** Gallery URIs of every copy this app saved (camera watcher: never re-process our own output). */
    @Query("SELECT savedUri FROM items WHERE savedUri IS NOT NULL") suspend fun allSavedUris(): List<String>
    /** Source URIs of every item still in the DB (camera watcher: skip photos the user already optimized). */
    @Query("SELECT uri FROM items") suspend fun allSourceUris(): List<String>

    @Query(
        """SELECT j.id AS id, j.createdAt AS createdAt, j.status AS status,
           (SELECT COUNT(*) FROM items i WHERE i.jobId = j.id) AS total,
           (SELECT COUNT(*) FROM items i WHERE i.jobId = j.id AND i.status = 'DONE') AS done,
           (SELECT COUNT(*) FROM items i WHERE i.jobId = j.id AND i.status = 'FAILED') AS failed,
           (SELECT COALESCE(SUM(srcBytes),0) FROM items i WHERE i.jobId = j.id AND i.status = 'DONE') AS srcBytes,
           (SELECT COALESCE(SUM(outBytes),0) FROM items i WHERE i.jobId = j.id AND i.status = 'DONE') AS outBytes
           FROM jobs j WHERE j.createdAt >= :since ORDER BY j.id DESC LIMIT 20"""
    )
    fun recent(since: Long): Flow<List<JobSummary>>
}

@Database(entities = [JobEntity::class, ItemEntity::class], version = 4, exportSchema = false)
abstract class AppDb : RoomDatabase() {
    abstract fun dao(): JobDao
    companion object {
        fun create(ctx: Context) = Room.databaseBuilder(ctx, AppDb::class.java, "pixelperfect.db").addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4).build()

        private val MIGRATION_1_2 = object : androidx.room.migration.Migration(1, 2) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE items ADD COLUMN dateMs INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE items ADD COLUMN origDeleted INTEGER NOT NULL DEFAULT 0")
            }
        }

        private val MIGRATION_3_4 = object : androidx.room.migration.Migration(3, 4) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE items ADD COLUMN noGain INTEGER NOT NULL DEFAULT 0")
            }
        }

        private val MIGRATION_2_3 = object : androidx.room.migration.Migration(2, 3) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE items ADD COLUMN srcFolder TEXT")
            }
        }
    }
}
