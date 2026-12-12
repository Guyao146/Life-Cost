package com.lifecost.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.viewmodel.compose.viewModel
import com.lifecost.app.data.AppDatabase
import com.lifecost.app.data.Repository
import com.lifecost.app.data.TokenStore
import com.lifecost.app.net.ApiFactory
import com.lifecost.app.net.AuthRequest
import com.lifecost.app.notify.ReminderSettings
import com.lifecost.app.sync.SyncRetryWorker
import com.lifecost.app.ui.LifeCostTheme
import com.lifecost.app.ui.LoginScreen
import com.lifecost.app.ui.MainScreen
import com.lifecost.app.ui.MainViewModel

class MainActivity : ComponentActivity() {

    private val tokenStore by lazy { TokenStore(applicationContext) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge() // 边到边：适配小米 14 Ultra 的 2K 全面屏与手势条

        setContent {
            LifeCostTheme {
                var owner by remember { mutableLongStateOf(tokenStore.userId) }
                val api = ApiFactory.service
                if (owner > 0) {
                    val vm = viewModel<MainViewModel>(key = "ledger-$owner") {
                        val db = AppDatabase.get(applicationContext, tokenStore.databaseName(owner))
                        val context = applicationContext
                        MainViewModel(Repository(api, db, tokenStore, owner) { SyncRetryWorker.schedule(context, it) }, tokenStore)
                    }
                    DisposableEffect(vm) {
                        val observer = LifecycleEventObserver { _, event ->
                            if (event == Lifecycle.Event.ON_RESUME) {
                                vm.backgroundSync()
                                ReminderSettings.heal(applicationContext)
                            }
                        }
                        lifecycle.addObserver(observer)
                        onDispose { lifecycle.removeObserver(observer) }
                    }
                    MainScreen(vm = vm, onLogout = { owner = 0 })
                } else {
                    var registrationOpen by remember { mutableStateOf(false) }
                    LaunchedEffect(Unit) {
                        registrationOpen = runCatching { api.status().data?.registrationOpen }.getOrNull() == true
                    }
                    LoginScreen(
                        registrationOpen = registrationOpen,
                        onLogin = { email, password, register ->
                            runCatching {
                                val request = AuthRequest(email, password)
                                val response = if (register) api.register(request) else api.login(request)
                                tokenStore.save(response.data ?: error(response.msg))
                            }
                        },
                        onLoggedIn = { owner = tokenStore.userId },
                    )
                }
            }
        }
    }
}
