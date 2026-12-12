package com.lifecost.app.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        AccountEntity::class,
        CategoryEntity::class,
        TransactionEntity::class,
        ItemCategoryEntity::class,
        ItemEntity::class,
        ItemCheckEntity::class,
    ],
    version = 2,
    exportSchema = false,
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun accountDao(): AccountDao
    abstract fun categoryDao(): CategoryDao
    abstract fun transactionDao(): TransactionDao
    abstract fun itemCategoryDao(): ItemCategoryDao
    abstract fun itemDao(): ItemDao
    abstract fun itemCheckDao(): ItemCheckDao

    companion object {
        private val instances = mutableMapOf<String, AppDatabase>()

        // v1 → v2：新增物品分类、物品、盘点记录三张表
        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `item_categories` ("
                        + "id INTEGER PRIMARY KEY NOT NULL, "
                        + "name TEXT NOT NULL, icon TEXT NOT NULL, color TEXT NOT NULL, "
                        + "isDeleted INTEGER NOT NULL DEFAULT 0, createdAt TEXT NOT NULL, "
                        + "updatedAt TEXT NOT NULL, syncId TEXT NOT NULL, pendingSync INTEGER NOT NULL DEFAULT 0)"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `items` ("
                        + "localId INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, "
                        + "userId INTEGER NOT NULL DEFAULT 1, id INTEGER NOT NULL DEFAULT 0, "
                        + "syncId TEXT NOT NULL, categoryId INTEGER NOT NULL, name TEXT NOT NULL, "
                        + "quantity REAL NOT NULL DEFAULT 1, unit TEXT NOT NULL, "
                        + "location TEXT NOT NULL, expireDate TEXT, threshold REAL NOT NULL DEFAULT 0, "
                        + "note TEXT NOT NULL, isDeleted INTEGER NOT NULL DEFAULT 0, "
                        + "createdAt TEXT NOT NULL, updatedAt TEXT NOT NULL, pendingSync INTEGER NOT NULL DEFAULT 0)"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `item_checks` ("
                        + "localId INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, "
                        + "userId INTEGER NOT NULL DEFAULT 1, syncId TEXT NOT NULL, itemId INTEGER NOT NULL, "
                        + "date TEXT NOT NULL, quantity REAL NOT NULL, note TEXT NOT NULL, "
                        + "createdAt TEXT NOT NULL, pendingSync INTEGER NOT NULL DEFAULT 0)"
                )
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_item_categories_syncId ON item_categories(syncId)")
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_items_syncId ON items(syncId)")
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_item_checks_syncId ON item_checks(syncId)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_items_userId ON items(userId)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_item_checks_itemId ON item_checks(itemId)")
            }
        }

        fun get(context: Context, name: String): AppDatabase = synchronized(this) {
            instances.getOrPut(name) {
                Room.databaseBuilder(context.applicationContext, AppDatabase::class.java, name)
                    .addMigrations(MIGRATION_1_2).build()
            }
        }
    }
}
