package com.lifecost.app.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

@Dao
interface AccountDao {
    @Query("SELECT * FROM accounts WHERE isDeleted = 0 ORDER BY id")
    fun observeAll(): Flow<List<AccountEntity>>

    @Query("SELECT * FROM accounts")
    suspend fun getAll(): List<AccountEntity>

    @Query("SELECT * FROM accounts WHERE id = :id LIMIT 1")
    suspend fun getById(id: Int): AccountEntity?

    @Upsert
    suspend fun upsertAll(accounts: List<AccountEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(account: AccountEntity)

    @Query("UPDATE accounts SET isDeleted = 1, updatedAt = :ts, pendingSync = 1 WHERE id = :id")
    suspend fun softDelete(id: Int, ts: String)

    @Query("UPDATE accounts SET pendingSync = 0 WHERE pendingSync = 1")
    suspend fun clearPending()

    @Query("SELECT * FROM accounts WHERE pendingSync = 1")
    suspend fun getPending(): List<AccountEntity>
}

@Dao
interface CategoryDao {    @Query("SELECT * FROM categories WHERE isDeleted = 0 ORDER BY type, id")
    fun observeAll(): Flow<List<CategoryEntity>>

    @Query("SELECT * FROM categories")
    suspend fun getAll(): List<CategoryEntity>

    @Query("SELECT * FROM categories WHERE id = :id LIMIT 1")
    suspend fun getById(id: Int): CategoryEntity?

    @Upsert
    suspend fun upsertAll(categories: List<CategoryEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(category: CategoryEntity)

    @Query("UPDATE categories SET isDeleted = 1, updatedAt = :ts, pendingSync = 1 WHERE id = :id")
    suspend fun softDelete(id: Int, ts: String)

    @Query("UPDATE categories SET pendingSync = 0 WHERE pendingSync = 1")
    suspend fun clearPending()

    @Query("SELECT * FROM categories WHERE pendingSync = 1")
    suspend fun getPending(): List<CategoryEntity>
}

/** 账单页行模型：交易 + 分类/账户显示信息 */
data class TxWithInfo(
    val localId: Long,
    val id: Int,
    val syncId: String,
    val accountId: Int,
    val categoryId: Int,
    val type: String,
    val amount: Double,
    val description: String,
    val date: String,
    val createdAt: String,
    val updatedAt: String,
    val isDeleted: Int,
    val pendingSync: Int,
    val categoryName: String?,
    val categoryColor: String?,
    val accountName: String?,
)

@Dao
interface TransactionDao {
    @Query(
        """
        SELECT t.localId, t.id, t.syncId, t.accountId, t.categoryId, t.type, t.amount,
               t.description, t.date, t.createdAt, t.updatedAt, t.isDeleted, t.pendingSync,
               c.name AS categoryName, c.color AS categoryColor, a.name AS accountName
        FROM transactions t
        LEFT JOIN categories c ON c.id = t.categoryId
        LEFT JOIN accounts a ON a.id = t.accountId
        WHERE t.isDeleted = 0 AND (:start IS NULL OR t.date >= :start)
              AND (:end IS NULL OR t.date <= :end)
              AND (:accountId = 0 OR t.accountId = :accountId)
              AND (:categoryId = 0 OR t.categoryId = :categoryId)
              AND (:type IS NULL OR t.type = :type)
        ORDER BY t.date DESC, t.localId DESC
        LIMIT :limit OFFSET :offset
        """
    )
    fun query(
        start: String?, end: String?,
        accountId: Int, categoryId: Int, type: String?,
        limit: Int = 200, offset: Int = 0,
    ): Flow<List<TxWithInfo>>

    @Query("SELECT * FROM transactions WHERE isDeleted = 0")
    suspend fun getAllActive(): List<TransactionEntity>

    @Query("SELECT * FROM transactions WHERE localId = :localId LIMIT 1")
    suspend fun getByLocalId(localId: Long): TransactionEntity?

    @Query("SELECT * FROM transactions WHERE syncId = :syncId LIMIT 1")
    suspend fun getBySyncId(syncId: String): TransactionEntity?

    @Upsert
    suspend fun upsertAll(list: List<TransactionEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(tx: TransactionEntity): Long

    @Query("UPDATE transactions SET isDeleted = 1, updatedAt = :ts, pendingSync = 1 WHERE localId = :localId")
    suspend fun softDelete(localId: Long, ts: String)

    @Query("SELECT * FROM transactions WHERE pendingSync = 1")
    suspend fun getPending(): List<TransactionEntity>

    @Query("UPDATE transactions SET pendingSync = 0 WHERE pendingSync = 1")
    suspend fun clearPending()

    /** 月度统计 */
    @Query(
        """
        SELECT
          COALESCE(SUM(CASE WHEN type = 'income' THEN amount END), 0) AS income,
          COALESCE(SUM(CASE WHEN type = 'expense' THEN amount END), 0) AS expense,
          COUNT(*) AS count
        FROM transactions
        WHERE isDeleted = 0 AND date >= :start AND date <= :end
        """
    )
    suspend fun monthSummary(start: String, end: String): SummaryRow

    @Query(
        """
        SELECT t.categoryId AS categoryId, c.name AS name, c.color AS color,
               SUM(t.amount) AS total, COUNT(*) AS count
        FROM transactions t LEFT JOIN categories c ON c.id = t.categoryId
        WHERE t.isDeleted = 0 AND t.type = :type AND t.date >= :start AND t.date <= :end
        GROUP BY t.categoryId ORDER BY total DESC
        """
    )
    suspend fun byCategory(type: String, start: String, end: String): List<CategoryStatRow>
}

data class SummaryRow(val income: Double, val expense: Double, val count: Int)
data class CategoryStatRow(val categoryId: Int, val name: String?, val color: String?, val total: Double, val count: Int)

// ==================== 物品分类 ====================
@Dao
interface ItemCategoryDao {
    @Query("SELECT * FROM item_categories WHERE isDeleted = 0 ORDER BY id")
    fun observeAll(): Flow<List<ItemCategoryEntity>>

    @Query("SELECT * FROM item_categories")
    suspend fun getAll(): List<ItemCategoryEntity>

    @Upsert
    suspend fun upsertAll(list: List<ItemCategoryEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(category: ItemCategoryEntity)

    @Query("UPDATE item_categories SET isDeleted = 1, updatedAt = :ts, pendingSync = 1 WHERE id = :id")
    suspend fun softDelete(id: Int, ts: String)

    @Query("UPDATE item_categories SET pendingSync = 0 WHERE pendingSync = 1")
    suspend fun clearPending()

    @Query("SELECT * FROM item_categories WHERE pendingSync = 1")
    suspend fun getPending(): List<ItemCategoryEntity>
}

// ==================== 物品 ====================
/** 物品列表行模型：物品 + 分类信息 */
data class ItemWithInfo(
    val localId: Long, val id: Int, val syncId: String,
    val categoryId: Int, val name: String, val quantity: Double,
    val unit: String, val location: String, val expireDate: String?,
    val threshold: Double, val note: String, val createdAt: String,
    val updatedAt: String, val isDeleted: Int, val pendingSync: Int,
    val categoryName: String?, val categoryIcon: String?, val categoryColor: String?,
)

@Dao
interface ItemDao {
    @Query(
        """
        SELECT i.localId, i.id, i.syncId, i.categoryId, i.name, i.quantity, i.unit,
               i.location, i.expireDate, i.threshold, i.note, i.createdAt, i.updatedAt,
               i.isDeleted, i.pendingSync,
               c.name AS categoryName, c.icon AS categoryIcon, c.color AS categoryColor
        FROM items i
        LEFT JOIN item_categories c ON c.id = i.categoryId
        WHERE i.isDeleted = 0
        ORDER BY i.expireDate IS NULL, i.name
        """
    )
    fun observeAll(): Flow<List<ItemWithInfo>>

    @Query("SELECT * FROM items WHERE isDeleted = 0")
    suspend fun getAllActive(): List<ItemEntity>

    @Query("SELECT * FROM items WHERE syncId = :syncId LIMIT 1")
    suspend fun getBySyncId(syncId: String): ItemEntity?

    @Query("SELECT * FROM items WHERE localId = :localId LIMIT 1")
    suspend fun getByLocalId(localId: Long): ItemEntity?

    @Upsert
    suspend fun upsertAll(list: List<ItemEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(item: ItemEntity): Long

    @Query("UPDATE items SET isDeleted = 1, updatedAt = :ts, pendingSync = 1 WHERE localId = :localId")
    suspend fun softDelete(localId: Long, ts: String)

    @Query("SELECT * FROM items WHERE pendingSync = 1")
    suspend fun getPending(): List<ItemEntity>

    @Query("UPDATE items SET pendingSync = 0 WHERE pendingSync = 1")
    suspend fun clearPending()

    /** 库存统计：全部物品 */
    @Query("SELECT * FROM items WHERE isDeleted = 0")
    suspend fun allActive(): List<ItemEntity>
}

// ==================== 盘点记录 ====================
@Dao
interface ItemCheckDao {
    @Query("SELECT * FROM item_checks WHERE itemId = :itemId ORDER BY date DESC, localId DESC LIMIT 50")
    suspend fun getByItem(itemId: Int): List<ItemCheckEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(check: ItemCheckEntity)

    @Query("SELECT * FROM item_checks WHERE pendingSync = 1")
    suspend fun getPending(): List<ItemCheckEntity>

    @Query("UPDATE item_checks SET pendingSync = 0 WHERE pendingSync = 1")
    suspend fun clearPending()
}
