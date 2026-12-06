package com.lifecost.app.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lifecost.app.data.AccountEntity
import com.lifecost.app.data.AppDatabase
import com.lifecost.app.data.CategoryEntity
import com.lifecost.app.data.ItemCategoryEntity
import com.lifecost.app.data.ItemWithInfo
import com.lifecost.app.data.Repository
import com.lifecost.app.data.SummaryRow
import com.lifecost.app.data.TokenStore
import com.lifecost.app.data.TxWithInfo
import com.lifecost.app.net.ApiFactory
import com.lifecost.app.sync.SyncEngine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

class MainViewModel(
    private val repo: Repository,
    private val tokenStore: TokenStore,
) : ViewModel() {

    val loggedIn: Boolean get() = tokenStore.isLoggedIn

    // ---- 全局状态 ----
    val syncLabel = MutableStateFlow(if (tokenStore.isLoggedIn) "离线" else "")
    val pendingCount = MutableStateFlow(0)
    val toast = MutableStateFlow<String?>(null)

    // ---- 账单筛选 ----
    val filterMonth = MutableStateFlow(currentMonth())
    val filterAccount = MutableStateFlow(0)
    val filterType = MutableStateFlow<String?>(null)

    private val txFlow = combine(filterMonth, filterAccount, filterType) { month, acct, type ->
        Triple(month, acct, type)
    }.flatMapLatest { (month, acct, type) ->
        repo.observeTransactions(
            start = "$month-01", end = monthEnd(month),
            accountId = acct, categoryId = 0, type = type,
        )
    }

    val transactions: StateFlow<List<TxWithInfo>> = txFlow.stateIn(viewModelScope, SharingStarted.WhileSubscribed(3000), emptyList())

    val accounts: StateFlow<List<AccountEntity>> =
        combine(repo.observeAccounts(), pendingCount) { list, _ -> list }
            .flatMapLatest { accountsWithBalance }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(3000), emptyList())

    // 账户列表 + 本地流水实时计算的余额（离线也准确）
    private val accountsWithBalance: kotlinx.coroutines.flow.Flow<List<AccountEntity>> =
        kotlinx.coroutines.flow.channelFlow {
            repo.observeAccounts().collect { _ ->
                send(repo.accountsWithLocalBalance())
            }
        }

    val categories: StateFlow<List<CategoryEntity>> =
        repo.observeCategories().stateIn(viewModelScope, SharingStarted.WhileSubscribed(3000), emptyList())

    // ---- 库存 ----
    val itemCategories: StateFlow<List<ItemCategoryEntity>> =
        repo.observeItemCategories().stateIn(viewModelScope, SharingStarted.WhileSubscribed(3000), emptyList())

    val items: StateFlow<List<ItemWithInfo>> =
        repo.observeItems().stateIn(viewModelScope, SharingStarted.WhileSubscribed(3000), emptyList())

    val invAlerts = MutableStateFlow<Repository.InventoryAlerts>(Repository.InventoryAlerts(0, emptyList(), emptyList(), emptyList()))
    val inventoryMsg = MutableStateFlow("")

    init {
        if (loggedIn) refreshAll()
        // 库存提醒：从 Flow 中实时计算（每 10 秒刷新一次，低成本）
        viewModelScope.launch {
            while (true) {
                invAlerts.value = repo.inventoryAlerts()
                kotlinx.coroutines.delay(10000)
            }
        }
    }

    val billSummary = MutableStateFlow(SummaryRow(0.0, 0.0, 0))
    val statsSummary = MutableStateFlow(SummaryRow(0.0, 0.0, 0))
    val catStats = MutableStateFlow<List<com.lifecost.app.data.CategoryStatRow>>(emptyList())
    val statMonth = MutableStateFlow(currentMonth())

    init {
        if (loggedIn) refreshAll()
        viewModelScope.launch {
            transactions.collect { list ->
                billSummary.value = SummaryRow(
                    income = round2(list.filter { it.type == "income" }.sumOf { it.amount }),
                    expense = round2(list.filter { it.type == "expense" }.sumOf { it.amount }),
                    count = list.size,
                )
            }
        }
        viewModelScope.launch {
            statMonth.collect { month -> monthSummaryForStats(month) }
        }
    }

    private suspend fun monthSummaryForStats(month: String) {
        statsSummary.value = repo.monthSummary("$month-01", monthEnd(month))
        catStats.value = repo.byCategory("expense", "$month-01", monthEnd(month))
    }

    fun refreshAll() {
        viewModelScope.launch {
            syncLabel.value = "同步中…"
            when (val r = repo.fullSync()) {
                is SyncEngine.SyncResult.Success -> syncLabel.value = "已同步 ${timeNow()}"
                is SyncEngine.SyncResult.Failure -> syncLabel.value = "离线（${r.message.take(18)}…）"
            }
            updatePending()
        }
    }

    /** 轻量增量同步：进前台/记账后触发 */
    fun backgroundSync() {
        if (!tokenStore.isLoggedIn) return
        viewModelScope.launch {
            when (val r = repo.incrementalSync()) {
                is SyncEngine.SyncResult.Success -> syncLabel.value = "已同步 ${timeNow()}"
                is SyncEngine.SyncResult.Failure -> syncLabel.value = "离线"
            }
            updatePending()
        }
    }

    private suspend fun updatePending() {
        pendingCount.value = repo.pendingCount()
    }

    fun addTransaction(accountId: Int, categoryId: Int, type: String, amount: Double, description: String, date: String) {
        viewModelScope.launch {
            repo.addTransaction(accountId, categoryId, type, amount, description, date)
            pendingCount.value += 1
            backgroundSync()
        }
    }

    fun deleteTransaction(localId: Long) {
        viewModelScope.launch {
            repo.deleteTransaction(localId)
            pendingCount.value += 1
            backgroundSync()
        }
    }

    fun addAccount(name: String, type: String, initial: Double) {
        viewModelScope.launch {
            repo.addAccount(name, type, initial)
            pendingCount.value += 1
            backgroundSync()
        }
    }

    fun addCategory(name: String, type: String, color: String, onResult: (Boolean) -> Unit) {
        viewModelScope.launch {
            val ok = repo.addCategory(name, type, color)
            if (ok) { pendingCount.value += 1; backgroundSync() }
            onResult(ok)
        }
    }

    // ---- 库存操作 ----
    fun addItemCategory(name: String, icon: String, color: String, onResult: (Boolean) -> Unit) {
        viewModelScope.launch {
            val ok = repo.addItemCategory(name, icon, color)
            if (ok) { pendingCount.value += 1; backgroundSync() }
            onResult(ok)
        }
    }

    fun addItem(
        categoryId: Int, name: String, quantity: Double, unit: String,
        location: String, expireDate: String?, threshold: Double, note: String,
    ) {
        viewModelScope.launch {
            if (categoryId <= 0 || name.isBlank()) { inventoryMsg.value = "请填写物品名和分类"; return@launch }
            if (quantity < 0) { inventoryMsg.value = "数量不能为负"; return@launch }
            repo.addItem(categoryId, name, quantity, unit, location, expireDate, threshold, note)
            pendingCount.value += 1
            backgroundSync()
        }
    }

    fun deleteItem(localId: Long) {
        viewModelScope.launch {
            repo.deleteItem(localId)
            pendingCount.value += 1
            backgroundSync()
        }
    }

    fun checkItem(localId: Long, quantity: Double, date: String) {
        viewModelScope.launch {
            if (quantity < 0) { inventoryMsg.value = "数量不能为负"; return@launch }
            repo.checkItem(localId, quantity, date)
            pendingCount.value += 1
            backgroundSync()
        }
    }

    suspend fun doLogin(server: String, email: String, password: String, register: Boolean): Result<Unit> {
        val r = if (register) repo.register(server, email, password) else repo.login(server, email, password)
        r.fold({
            ApiFactoryHolder.update(server, tokenStore)
            refreshAll()
        }, {})
        return r
    }

    fun logout() {
        repo.logout()
    }

    // ---- 工具 ----
    private fun round2(n: Double) = Math.round(n * 100.0) / 100.0

    companion object {
        fun currentMonth(): String {
            val c = Calendar.getInstance()
            return String.format(Locale.US, "%04d-%02d", c.get(Calendar.YEAR), c.get(Calendar.MONTH) + 1)
        }

        fun monthEnd(month: String): String {
            val (y, m) = month.split("-").map { it.toInt() }
            val day = Calendar.getInstance().apply { set(y, m - 1, 1) }.getActualMaximum(Calendar.DAY_OF_MONTH)
            return String.format(Locale.US, "%04d-%02d-%02d", y, m, day)
        }

        fun timeNow(): String =
            SimpleDateFormat("HH:mm", Locale.getDefault()).format(Calendar.getInstance().time)

        fun today(): String {
            val c = Calendar.getInstance()
            return String.format(Locale.US, "%04d-%02d-%02d", c.get(Calendar.YEAR), c.get(Calendar.MONTH) + 1, c.get(Calendar.DAY_OF_MONTH))
        }
    }
}

/** 全局 API 单例：服务器地址变化时重建 */
object ApiFactoryHolder {
    @Volatile private var service: com.lifecost.app.net.ApiService? = null

    fun get(tokenStore: TokenStore): com.lifecost.app.net.ApiService =
        service ?: synchronized(this) {
            service ?: ApiFactory.create(tokenStore.serverUrl) { tokenStore.token }.also { service = it }
        }

    fun update(serverUrl: String, tokenStore: TokenStore) {
        synchronized(this) {
            tokenStore.serverUrl = serverUrl
            service = ApiFactory.create(serverUrl) { tokenStore.token }
        }
    }
}
