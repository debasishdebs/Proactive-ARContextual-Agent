package com.rokid.context.memory.place

import android.content.Context
import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.rokid.context.memory.DbKeyStore
import com.rokid.context.memory.db.DeferredOpenHelperFactory

/** One place in the pack. id is "wd:Q…", "osm:w…" or "user:…". Text only: the summary is at most [PlacePack.SUMMARY_MAX] characters. */
@Entity(tableName = "place", indices = [Index("lat", "lon"), Index("parentId"), Index("seeded", "pinned", "lastUsedDay")])
data class PlaceEntity(
    @PrimaryKey val id: String,
    val parentId: String?,
    val name: String,
    val kind: String,
    val lat: Double,
    val lon: Double,
    val radiusM: Int,
    val summary: String,
    /** "wikipedia:en", "wikidata", "osm" or "user". */
    val source: String,
    val sourceRev: String,
    val fetchedAt: Long,
    val seeded: Boolean,
    val pinned: Boolean,
    /** Days since the epoch when this place last served a card: the LRU key. A fetched place counts as used the day it is fetched; Delete all resets it to 0. */
    val lastUsedDay: Int,
    val bytes: Int,
)

/** What a map dot needs of a place: where it is, what it is and its id (to look the label up on a tap). Public pack data; never a text body. A query result only, not a table. */
data class PlaceDot(val id: String, val lat: Double, val lon: Double, val kind: String)

/** A 5 km cell that was fetched. [status] is [CELL_OK] (all sources answered) or [CELL_PARTIAL] (Overpass did not: re-fetched after a day, not 30). */
@Entity(tableName = "cell")
data class CellEntity(@PrimaryKey val geohash5: String, val fetchedAt: Long, val status: String)

/** A blue download zone that was seeded. [status] is [AREA_DONE], [AREA_PARTIAL] or [AREA_SEEDING]. */
@Entity(tableName = "area")
data class AreaEntity(
    @PrimaryKey val blueZoneId: String,
    val south: Double, val west: Double, val north: Double, val east: Double,
    val seededAt: Long,
    val status: String,
    /** v18 WP11b: the owner's own name for the seed area (a later rename screen sets it); null = none, and nothing shows it yet. Survives a re-seed ([PlacePack.writeArea] carries it over). */
    val name: String? = null,
) {
    val box: GeoBox get() = GeoBox(south, west, north, east)
}

/**
 * C1 (design 2026-11-26-offline-maps): the reference caption of a pack place, written ONLY after the user confirmed reference captioning at seed time (nothing here is automatic). Text and credit only: the image is
 * never stored ([imageUrl] is the public Wikimedia page of the picture, kept for the credit line). No coordinate (the place row has it), no name. [bytes] counts the stored text. The model that wrote [caption] is in
 * `context.db` `model_attribution` kind `PLACE_REF`, refId = [placeId]. Deleted with the place on every path that deletes a place ([PlacesDao.deleteOrphanRefs]).
 */
@Entity(tableName = "place_ref")
data class PlaceRefEntity(
    @PrimaryKey val placeId: String,
    val caption: String,
    val imageUrl: String?,
    val author: String?,
    val licence: String?,
    val capturedAt: Long,
    val bytes: Int,
)

/** The states of a [PlaceImageEntity] row (stored as text). */
object ImageState {
    /** A thumbnail was fetched (it may have been trimmed later, see [PlaceImageEntity.jpeg]). */
    const val OK = "OK"
    /** No free photo exists for this place. */
    const val NONE = "NONE"
    /** Not stored on purpose (kind, mime, licence, size, cap). */
    const val SKIPPED = "SKIPPED"
    /** The fetch failed; [PlaceImageEntity.tries] counts the attempts. */
    const val FAILED = "FAILED"
}

/**
 * B1 (design 2026-11-27 section 4.2, owner decisions D1-D4): the PUBLIC reference photo of a seeded place, for offline matching only (Layer 1, kind WEB). A 330 px JPEG thumbnail of a free-licence Wikipedia/Commons file, its credit
 * ([author], [licence], [licenceUrl], [filePage] = the public Commons file page) and the vector of that thumbnail in the ACTIVE image space ([space], [dim], [vecVersion]; replaced when the space changes). No visit, no user photo, no name, no
 * coordinate (the place row has those). [bytes] = thumbnail + vector, what the 250 MB cap counts. Deleted with its place on every place delete ([PlacesDao.deleteOrphanImages]); a thumbnail trimmed by the cap keeps its vector ([jpeg] null).
 * ByteArray fields: row identity is [placeId] (the primary key), so equality is by key only.
 */
@Entity(tableName = "place_image")
class PlaceImageEntity(
    @PrimaryKey val placeId: String,
    val status: String,
    val tries: Int,
    val jpeg: ByteArray?,
    val width: Int?,
    val height: Int?,
    val sha1: String?,
    val filePage: String?,
    val author: String?,
    val licence: String?,
    val licenceUrl: String?,
    val space: String?,
    val dim: Int?,
    val vector: ByteArray?,
    val vecVersion: Int?,
    val embeddedAt: Long?,
    val fetchedAt: Long,
    val bytes: Int,
) {
    override fun equals(other: Any?) = other is PlaceImageEntity && other.placeId == placeId
    override fun hashCode() = placeId.hashCode()
}

/** A photo status and how many seeded places have it (a query result, not a table). */
class ImageStatusCount(val status: String, val n: Int)

/** The vector of one place's reference photo, as stored (decode with `VectorCodec`). */
class PlaceImageVector(val placeId: String, val vector: ByteArray, val dim: Int?)

/** What the cap trim looks at: a row that has a thumbnail AND a vector (its thumbnail may go, its vector stays). */
class PlaceImageTrimRow(val placeId: String, val bytes: Int, val vecBytes: Int)

/** The delivery states of a history row (stored as text). Later states (SHOWN, SKIPPED_*) are reserved for a glasses report. */
object CardDelivery {
    const val PENDING = "PENDING"
    const val SENT = "SENT"
    const val NOT_SENT_LINK = "NOT_SENT_LINK"
    const val NOT_SENT_HOST = "NOT_SENT_HOST"
    /** Another message (an answer, a toast, a nudge) had the glasses for the whole life of the card. */
    const val NOT_SENT_BUSY = "NOT_SENT_BUSY"
    const val NOT_SENT_ZONE = "NOT_SENT_ZONE"
    const val NOT_SENT_POSSIBLE = "NOT_SENT_POSSIBLE"
    const val NOT_SENT_LATE = "NOT_SENT_LATE"

    /**
     * Confirmed-only policy (design 2026-11-27 section 5): the row was NOT sent to the glasses because nothing confirmed the place; the token says why. A held row is never a shown card (it must not feed the
     * once-per-place rule or the dedupe seeding). Stored in the same text column, so no schema change.
     */
    /** The checks ran (photo match, online check, offline guess as far as allowed) and nothing confirmed the place. */
    const val HELD_NOT_CONFIRMED = "HELD_NOT_CONFIRMED"
    /** No nearby place has a reference photo and no other check could run. */
    const val HELD_NO_REFERENCE = "HELD_NO_REFERENCE"
    /** The online check was not allowed on this network (Data saver). */
    const val HELD_DATA_SAVER = "HELD_DATA_SAVER"
    /** No network (or "On the phone only") and the offline guess is not available (switched off or its model is not downloaded). */
    const val HELD_OFFLINE_NO_MODEL = "HELD_OFFLINE_NO_MODEL"
    /** "Online only" and there is no network. */
    const val HELD_ONLINE_ONLY_NO_NETWORK = "HELD_ONLINE_ONLY_NO_NETWORK"
    /** The online call failed (provider or network) and no offline guess confirmed the place. */
    const val HELD_CALL_FAILED = "HELD_CALL_FAILED"
    /** Power, heat or policy did not allow the check right now. */
    const val HELD_NOT_ADMITTED = "HELD_NOT_ADMITTED"
    /** The user's battery limit (phone or glasses) or Battery Saver paused the check. Stored in the same text column. */
    const val HELD_LOW_BATTERY = "HELD_LOW_BATTERY"
    /** The phone's own heat status left no room for the check. */
    const val HELD_HEAT = "HELD_HEAT"
    /** The network was not validated when the check was due. */
    const val HELD_NO_NETWORK = "HELD_NO_NETWORK"
    val HELD = setOf(HELD_NOT_CONFIRMED, HELD_NO_REFERENCE, HELD_DATA_SAVER, HELD_OFFLINE_NO_MODEL, HELD_ONLINE_ONLY_NO_NETWORK, HELD_CALL_FAILED, HELD_NOT_ADMITTED, HELD_LOW_BATTERY, HELD_HEAT, HELD_NO_NETWORK)
    fun isHeld(state: String?): Boolean = state != null && state in HELD
}

const val CELL_OK = "OK"
const val CELL_PARTIAL = "PARTIAL"
const val AREA_DONE = "DONE"
const val AREA_PARTIAL = "PARTIAL"
const val AREA_SEEDING = "SEEDING"

@Dao
interface PlacesDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun putPlaces(rows: List<PlaceEntity>)
    @Query("SELECT * FROM place WHERE id IN (:ids)") suspend fun byIds(ids: List<String>): List<PlaceEntity>
    @Query("SELECT * FROM place WHERE lat BETWEEN :south AND :north AND lon BETWEEN :west AND :east") suspend fun inBox(south: Double, north: Double, west: Double, east: Double): List<PlaceEntity>
    /** Map dots: id, position and kind of the stored places inside a box, never user pins (they have their own marker), at most [limit] (no ordering: the cap keeps the read cheap). */
    @Query("SELECT id, lat, lon, kind FROM place WHERE lat BETWEEN :south AND :north AND lon BETWEEN :west AND :east AND substr(id, 1, 5) <> 'user:' LIMIT :limit") suspend fun dotsIn(south: Double, north: Double, west: Double, east: Double, limit: Int): List<PlaceDot>
    @Query("SELECT * FROM place WHERE parentId IN (:parentIds)") suspend fun childrenOf(parentIds: List<String>): List<PlaceEntity>
    @Query("UPDATE place SET lastUsedDay = :day WHERE id IN (:ids)") suspend fun touch(ids: List<String>, day: Int)
    @Query("UPDATE place SET seeded = 1 WHERE lat BETWEEN :south AND :north AND lon BETWEEN :west AND :east") suspend fun markSeeded(south: Double, north: Double, west: Double, east: Double): Int
    @Query("UPDATE place SET seeded = 0 WHERE seeded = 1 AND substr(id, 1, 5) <> 'user:'") suspend fun clearSeeded(): Int
    @Query("UPDATE place SET pinned = :pinned WHERE id = :id AND substr(id, 1, 5) <> 'user:'") suspend fun setPinned(id: String, pinned: Boolean): Int
    @Query("SELECT * FROM place WHERE substr(id, 1, 5) = 'user:'") suspend fun userPlaces(): List<PlaceEntity>
    @Query("DELETE FROM place WHERE substr(id, 1, 5) = 'user:' AND id NOT IN (:keep)") suspend fun deleteUserExcept(keep: List<String>): Int
    @Query("SELECT COUNT(*) FROM place WHERE pinned = 1") suspend fun pinnedCount(): Int
    @Query("SELECT COUNT(*) FROM place WHERE pinned = 0 AND seeded = 1") suspend fun seededCount(): Int
    @Query("SELECT COUNT(*) FROM place WHERE pinned = 0 AND seeded = 0") suspend fun fetchedCount(): Int
    @Query("SELECT COALESCE(SUM(bytes), 0) FROM place") suspend fun totalBytes(): Long
    @Query("SELECT COUNT(*) FROM place") suspend fun placeCount(): Int
    @Query("SELECT * FROM place WHERE seeded = 0 AND pinned = 0 AND id NOT IN (:keep) ORDER BY lastUsedDay ASC, fetchedAt ASC, id ASC LIMIT :n") suspend fun evictable(n: Int, keep: List<String>): List<PlaceEntity>
    @Query("DELETE FROM place WHERE id IN (:ids)") suspend fun deletePlaces(ids: List<String>): Int
    @Query("DELETE FROM place WHERE seeded = 0 AND pinned = 0") suspend fun deleteFetched(): Int
    @Query("UPDATE place SET lastUsedDay = 0") suspend fun resetRecency(): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun putRefs(rows: List<PlaceRefEntity>)
    @Query("SELECT * FROM place_ref WHERE placeId IN (:ids)") suspend fun refsOf(ids: List<String>): List<PlaceRefEntity>
    @Query("SELECT placeId FROM place_ref") suspend fun refPlaceIds(): List<String>
    @Query("SELECT COUNT(*) FROM place_ref") suspend fun refCount(): Int
    @Query("SELECT COALESCE(SUM(bytes), 0) FROM place_ref") suspend fun refBytes(): Long
    /** Removes the reference captions whose place is gone. Run in the same transaction as every place delete (evict, clear fetched, area removal, pin removal). */
    @Query("DELETE FROM place_ref WHERE placeId NOT IN (SELECT id FROM place)") suspend fun deleteOrphanRefs(): Int
    @Query("DELETE FROM place_ref WHERE placeId IN (:ids)") suspend fun deleteRefs(ids: List<String>): Int

    // ---- B1: reference photos (place_image) ----
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun putImages(rows: List<PlaceImageEntity>)
    @Query("SELECT * FROM place_image WHERE placeId IN (:ids)") suspend fun imagesOf(ids: List<String>): List<PlaceImageEntity>
    @Query("SELECT COUNT(*) FROM place_image") suspend fun imageCount(): Int
    /** Rows that hold a thumbnail or a vector (not the NONE/SKIPPED/FAILED markers). */
    @Query("SELECT COUNT(*) FROM place_image WHERE status = 'OK'") suspend fun imageOkCount(): Int
    @Query("SELECT COALESCE(SUM(bytes), 0) FROM place_image") suspend fun imageBytes(): Long
    /** The matcher's read: the vectors of [space] for these places (a row of another space, or without a vector, is not returned). */
    @Query("SELECT placeId, vector, dim FROM place_image WHERE placeId IN (:ids) AND space = :space AND vector IS NOT NULL") suspend fun vectorsFor(ids: List<String>, space: String): List<PlaceImageVector>
    @Query("UPDATE place_image SET space = :space, dim = :dim, vector = :vector, vecVersion = :version, embeddedAt = :at, bytes = bytes - COALESCE(LENGTH(vector), 0) + :vecBytes WHERE placeId = :id AND status = 'OK'")
    suspend fun markEmbedded(id: String, space: String, dim: Int, vector: ByteArray, version: Int, at: Long, vecBytes: Int): Int
    /** D7c: the text half of the ACTIVE fingerprint changed but the vision half did not, so the stored photo vectors are still valid: they move to [active] (only rows that end with the same vision half). Idempotent. */
    @Query("UPDATE place_image SET space = :active WHERE space IS NOT :active AND vector IS NOT NULL AND space LIKE '%+' || :visionHalf")
    suspend fun rekeyImages(active: String, visionHalf: String): Int
    @Query("SELECT i.status AS status, COUNT(*) AS n FROM place p JOIN place_image i ON i.placeId = p.id WHERE p.seeded = 1 AND substr(p.id, 1, 5) <> 'user:' AND p.lat BETWEEN :south AND :north AND p.lon BETWEEN :west AND :east GROUP BY i.status")
    suspend fun imageStatusIn(south: Double, north: Double, west: Double, east: Double): List<ImageStatusCount>
    /** Photos of the seeded places in a box that already have a vector in [space] (the per-area "matched" count). */
    @Query("SELECT COUNT(*) FROM place p JOIN place_image i ON i.placeId = p.id WHERE p.seeded = 1 AND substr(p.id, 1, 5) <> 'user:' AND p.lat BETWEEN :south AND :north AND p.lon BETWEEN :west AND :east AND i.status = 'OK' AND i.jpeg IS NOT NULL AND i.vector IS NOT NULL AND i.space = :space")
    suspend fun imageMatchedIn(space: String, south: Double, north: Double, west: Double, east: Double): Int
    @Query("SELECT i.status AS status, COUNT(*) AS n FROM place p JOIN place_image i ON i.placeId = p.id WHERE p.seeded = 1 AND substr(p.id, 1, 5) <> 'user:' GROUP BY i.status") suspend fun imageStatusAll(): List<ImageStatusCount>
    @Query("SELECT COUNT(*) FROM place WHERE seeded = 1 AND substr(id, 1, 5) <> 'user:'") suspend fun photoSeededCount(): Int
    @Query("DELETE FROM place_image WHERE placeId IN (:ids)") suspend fun deleteImages(ids: List<String>): Int
    /** Removes the reference photos whose place is gone. Run in the same transaction as every place delete (evict, clear fetched, area removal, pin removal). */
    @Query("DELETE FROM place_image WHERE placeId NOT IN (SELECT id FROM place)") suspend fun deleteOrphanImages(): Int
    /** Oldest first: the rows whose thumbnail can go because their vector stays. */
    @Query("SELECT placeId, bytes, COALESCE(LENGTH(vector), 0) AS vecBytes FROM place_image WHERE jpeg IS NOT NULL AND vector IS NOT NULL ORDER BY fetchedAt ASC, placeId ASC LIMIT :n") suspend fun trimmable(n: Int): List<PlaceImageTrimRow>
    @Query("UPDATE place_image SET jpeg = NULL, bytes = :newBytes WHERE placeId = :id") suspend fun dropThumbnail(id: String, newBytes: Int): Int
    /** Seeded places (never user pins) with no photo row yet, a FAILED row with tries left, or a trimmed thumbnail whose vector is missing or of another space: the fetch worker's queue (B2). */
    @Query("SELECT p.id FROM place p LEFT JOIN place_image i ON i.placeId = p.id WHERE p.seeded = 1 AND substr(p.id, 1, 5) <> 'user:' AND (i.placeId IS NULL OR (i.status = 'FAILED' AND i.tries < :maxTries) OR (i.status = 'OK' AND i.jpeg IS NULL AND (i.vector IS NULL OR i.space IS NOT :space))) ORDER BY p.id LIMIT :n")
    suspend fun needsFetch(space: String, maxTries: Int, n: Int): List<String>
    /** Rows with a thumbnail and no vector of the active [space] yet: the embed worker's queue (B2). */
    @Query("SELECT placeId FROM place_image WHERE status = 'OK' AND jpeg IS NOT NULL AND (vector IS NULL OR space IS NOT :space) ORDER BY fetchedAt ASC, placeId ASC LIMIT :n") suspend fun needsEmbed(space: String, n: Int): List<String>

    @Query("SELECT * FROM cell WHERE geohash5 = :cell") suspend fun cell(cell: String): CellEntity?
    @Query("SELECT * FROM cell") suspend fun cells(): List<CellEntity>
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun putCell(row: CellEntity)
    @Query("DELETE FROM cell WHERE geohash5 IN (:cells)") suspend fun deleteCells(cells: List<String>): Int

    @Query("SELECT * FROM area ORDER BY blueZoneId") suspend fun areas(): List<AreaEntity>
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun putArea(row: AreaEntity)
    @Query("DELETE FROM area WHERE blueZoneId = :id") suspend fun deleteArea(id: String): Int
    /** v18 WP11b: sets (or clears, with null) the name of an existing area; 0 rows = no such area. */
    @Query("UPDATE area SET name = :name WHERE blueZoneId = :id") suspend fun setAreaName(id: String, name: String?): Int
    @Query("SELECT name FROM area WHERE blueZoneId = :id") suspend fun areaName(id: String): String?
}

/**
 * The place pack's own database (spec 2026-11-16 §B3): `places.db`, Room v4 (v3 -> v4 adds `place_image`, [MIGRATION_PLACES_3_4]; v1 -> v2 added `place_card_log`, [MIGRATION_PLACES_1_2]; v2 -> v3 drops it again, [MIGRATION_PLACES_2_3]: the card history lives in `context.db` v18), separate from the main `context.db`. Encrypted with SQLCipher under the SAME key as the
 * main database ([DbKeyStore]). It holds public place text only, never a position or a visit; it is excluded from backup and transfer (BackupRulesTest) and is never part of a settings export.
 */
@Database(entities = [PlaceEntity::class, CellEntity::class, AreaEntity::class, PlaceRefEntity::class, PlaceImageEntity::class], version = 4, exportSchema = true)
abstract class PlacesDatabase : RoomDatabase() {
    abstract fun dao(): PlacesDao

    companion object {
        const val NAME = "places.db"

        /** v1 -> v2: ADDITIVE only (one table and two indexes). No pack row, cell or area is touched; no destructive fallback exists. The SQL equals the exported 2.json. */
        val MIGRATION_PLACES_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS `place_card_log` (`id` TEXT NOT NULL, `at` INTEGER NOT NULL, `placeId` TEXT NOT NULL, `title` TEXT NOT NULL, `kind` TEXT NOT NULL, `members` TEXT, `frameId` TEXT, `confPct` INTEGER, `cardId` TEXT, `delivery` TEXT NOT NULL, `photoGone` INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(`id`))")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_place_card_log_at` ON `place_card_log` (`at`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_place_card_log_frameId` ON `place_card_log` (`frameId`)")
            }
        }

        /**
         * v2 -> v3 (v18 WP3, WP11b): the card history moved to context.db, so the table (and its two indexes) go; and `area` gains the nullable `name` (the owner's name for a seed area, no default, every existing area gets NULL); and the table `place_ref` is created (C1: reference captions, empty on every phone). v3 is unshipped, so both go into this one migration.
         * The pack rows, cells and areas are otherwise not touched; no destructive fallback exists. A v1 file chains 1 -> 2 -> 3. The SQL equals the exported 3.json. places.db is SQLCipher: this runs encrypted only on a device or emulator.
         */
        val MIGRATION_PLACES_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("DROP TABLE IF EXISTS `place_card_log`")
                db.execSQL("ALTER TABLE `area` ADD COLUMN `name` TEXT")
                db.execSQL("CREATE TABLE IF NOT EXISTS `place_ref` (`placeId` TEXT NOT NULL, `caption` TEXT NOT NULL, `imageUrl` TEXT, `author` TEXT, `licence` TEXT, `capturedAt` INTEGER NOT NULL, `bytes` INTEGER NOT NULL, PRIMARY KEY(`placeId`))")
            }
        }

        /**
         * v3 -> v4 (B1, layered place confirmation): ONE additive table `place_image` (reference photos of seeded places, empty on every phone until the fetch phase B2 runs). CREATE TABLE IF NOT EXISTS: idempotent, no data rewrite, no existing table or index touched, no destructive fallback. The SQL equals the exported 4.json.
         * Runs on the INSTALLED SQLCipher file at first open of this build; the encrypted path is rehearsed on the emulator only.
         */
        val MIGRATION_PLACES_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS `place_image` (`placeId` TEXT NOT NULL, `status` TEXT NOT NULL, `tries` INTEGER NOT NULL, `jpeg` BLOB, `width` INTEGER, `height` INTEGER, `sha1` TEXT, `filePage` TEXT, `author` TEXT, `licence` TEXT, `licenceUrl` TEXT, `space` TEXT, `dim` INTEGER, `vector` BLOB, `vecVersion` INTEGER, `embeddedAt` INTEGER, `fetchedAt` INTEGER NOT NULL, `bytes` INTEGER NOT NULL, PRIMARY KEY(`placeId`))")
            }
        }

        /** The app's pack database: opened lazily, encrypted, never on Main (the Keystore is read at first open). */
        fun build(context: Context, passphrase: () -> ByteArray = { DbKeyStore.passphrase(context) }): PlacesDatabase =
            Room.databaseBuilder(context.applicationContext, PlacesDatabase::class.java, NAME)
                .openHelperFactory(DeferredOpenHelperFactory({ true }, passphrase))
                .addMigrations(MIGRATION_PLACES_1_2, MIGRATION_PLACES_2_3, MIGRATION_PLACES_3_4)
                .build()

        fun inMemory(context: Context): PlacesDatabase =
            Room.inMemoryDatabaseBuilder(context.applicationContext, PlacesDatabase::class.java).allowMainThreadQueries().build()
    }
}
