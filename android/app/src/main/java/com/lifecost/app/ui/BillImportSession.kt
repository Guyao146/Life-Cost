package com.lifecost.app.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.lifecost.app.billimport.BillFileReader
import com.lifecost.app.billimport.BillParser
import com.lifecost.app.billimport.BillPasswordRequired
import com.lifecost.app.billimport.BillPreview
import com.lifecost.app.billimport.ImportDocument
import com.lifecost.app.billimport.ImportPeriod
import com.lifecost.app.billimport.ImportResult
import com.lifecost.app.billimport.ImportTarget
import com.lifecost.app.billimport.prepare
import com.lifecost.app.data.Repository
import java.io.InputStream
import java.time.LocalDate
import java.time.YearMonth
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 一次导入只属于当前账本。跨屏幕旋转保留预览，不写入 SavedState 或文件。 */
internal class BillImportSession(
    private val scope: CoroutineScope,
    private val repo: Repository,
    private val afterSave: () -> Unit,
) {
    var visible by mutableStateOf(false)
        private set
    var period by mutableStateOf(ImportPeriod(LocalDate.now(), LocalDate.now()))
        private set
    var document by mutableStateOf<ImportDocument?>(null)
        private set
    var preview by mutableStateOf<BillPreview?>(null)
        private set
    var selection by mutableStateOf<Set<String>>(emptySet())
        private set
    var reading by mutableStateOf(false)
        private set
    var saving by mutableStateOf(false)
        private set
    var askPassword by mutableStateOf(false)
        private set
    var result by mutableStateOf<ImportResult?>(null)
        private set
    var error by mutableStateOf("")
        private set
    private var retryFile: (() -> InputStream?)? = null
    private var loadingJob: Job? = null

    fun open(month: YearMonth) {
        if (visible) return
        val today = LocalDate.now()
        period = if (YearMonth.from(today) == month) ImportPeriod(today, today)
            else ImportPeriod(month.atDay(1), month.atEndOfMonth())
        visible = true
    }

    fun clearFile() {
        if (saving) return
        loadingJob?.cancel()
        retryFile = null
        askPassword = false
        reading = false
        document = null
        preview = null
        selection = emptySet()
        error = ""
        result = null
    }

    fun close() {
        if (saving) return
        clearFile()
        visible = false
    }

    fun choose(open: () -> InputStream?) {
        if (reading || saving || !visible) return
        clearFile()
        retryFile = open
        read(null)
    }

    fun unlock(password: CharArray) = read(password)

    private fun read(password: CharArray?) {
        val open = retryFile ?: return
        if (reading || saving) return
        reading = true
        askPassword = false
        error = ""
        load(password) {
            try {
                val file = withContext(Dispatchers.IO) {
                    val input = try { open() } catch (_: Exception) { null }
                    val rows = checkNotNull(input).use { BillFileReader.read(it, password) }
                    BillParser.parse(rows).prepare(repo.owner)
                }
                retryFile = null
                document = file
                updatePreview(file)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: BillPasswordRequired) {
                askPassword = true
                if (password != null) error = "解压密码不正确，请核对后重试"
            } catch (bad: IllegalArgumentException) {
                retryFile = null
                error = bad.message ?: "无法识别这份账单"
            } catch (_: Exception) {
                retryFile = null
                error = "读取失败，请重新选择微信或支付宝导出的账单"
            }
        }
    }

    private fun load(password: CharArray? = null, work: suspend () -> Unit) {
        val job = scope.launch(start = CoroutineStart.LAZY) { work() }
        loadingJob = job
        job.invokeOnCompletion {
            password?.fill('\u0000')
            if (loadingJob == job) {
                loadingJob = null
                reading = false
            }
        }
        job.start()
    }

    fun changePeriod(value: ImportPeriod) {
        if (reading || saving || value == period) return
        period = value
        val file = document ?: return
        error = ""
        preview = null
        reading = true
        load {
            try {
                updatePreview(file)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                error = "无法读取本地账单，请重试"
            }
        }
    }

    private suspend fun updatePreview(file: ImportDocument) {
        val current = repo.billImports.preview(file, period)
        preview = current
        selection = current.safeIds("expense")
    }

    fun toggle(id: String) {
        if (!saving) selection = if (id in selection) selection - id else selection + id
    }

    fun toggleGroup(type: String) {
        if (saving) return
        val ids = preview?.safeIds(type) ?: return
        selection = if (selection.containsAll(ids)) selection - ids else selection + ids
    }

    fun confirm(target: ImportTarget) {
        val current = preview ?: return
        if (reading || saving || selection.isEmpty() || current.period != period) return
        val selected = selection
        saving = true
        error = ""
        scope.launch {
            try {
                val saved = repo.billImports.commit(current, selected, target)
                result = saved
                document = null
                preview = null
                selection = emptySet()
                if (saved.inserted > 0) afterSave()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                error = "未能导入，请检查登录状态、账户和分类后重试"
            } finally {
                saving = false
            }
        }
    }
}
