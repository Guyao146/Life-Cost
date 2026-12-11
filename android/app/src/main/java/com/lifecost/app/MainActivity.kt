package com.lifecost.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.lifecost.app.data.AppDatabase
import com.lifecost.app.data.Repository
import com.lifecost.app.data.TokenStore
import com.lifecost.app.ui.ApiFactoryHolder
import com.lifecost.app.ui.LifeCostTheme
import com.lifecost.app.ui.LoginScreen
import com.lifecost.app.ui.MainScreen
import com.lifecost.app.ui.MainViewModel

class MainActivity : ComponentActivity() {

    private val tokenStore by lazy { TokenStore(this) }

    private val vm: MainViewModel by viewModels {
        object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                val api = ApiFactoryHolder.get(tokenStore)
                val repo = Repository(api, AppDatabase.get(applicationContext), tokenStore)
                return MainViewModel(repo, tokenStore) as T
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge() // 边到边：适配小米 14 Ultra 的 2K 全面屏与手势条

        setContent {
            LifeCostTheme {
                var loggedIn by remember { mutableStateOf(tokenStore.isLoggedIn) }

                // 回到前台时轻量增量同步 + 提醒任务自愈重排（对抗后台冻结）
                LaunchedEffect(Unit) {
                    androidx.lifecycle.LifecycleEventObserver { _, event ->
                        if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME && loggedIn) {
                            vm.backgroundSync()
                            com.lifecost.app.notify.ReminderSettings.heal(applicationContext)
                        }
                    }.let { lifecycle.addObserver(it) }
                }

                if (loggedIn) {
                    MainScreen(vm = vm, onLogout = { loggedIn = false })
                } else {
                    LoginScreen(
                        initialServer = tokenStore.serverUrl,
                        onLogin = { server, email, password, register ->
                            vm.doLogin(server, email, password, register)
                        },
                        onLoggedIn = { loggedIn = true },
                    )
                }
            }
        }
    }
}
