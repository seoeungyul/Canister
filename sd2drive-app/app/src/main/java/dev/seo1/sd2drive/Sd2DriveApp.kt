package dev.seo1.sd2drive

import android.app.Application
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import dev.seo1.sd2drive.data.discovery.NsdDiscovery
import dev.seo1.sd2drive.data.repo.PiRepository
import dev.seo1.sd2drive.data.store.PiStore
import dev.seo1.sd2drive.service.UploadService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** 손으로 만든 의존성 묶음 (작은 앱이라 DI 프레임워크 없이). */
class AppContainer(app: Application) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val store = PiStore(app)
    val repo = PiRepository(store, scope)
    val discovery = NsdDiscovery(app)
}

class Sd2DriveApp : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
        val repo = container.repo
        container.scope.launch { repo.init() }

        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) = repo.setForeground(true)
            override fun onStop(owner: LifecycleOwner) = repo.setForeground(false)
        })

        // 화면에 있을 때 업로드가 시작되면 진행 알림 서비스를 띄운다 (백그라운드로 가도 진행을 보여주도록)
        container.scope.launch {
            repo.live.map { it.uploading }.distinctUntilChanged().collect { uploading ->
                if (uploading && ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) {
                    UploadService.start(this@Sd2DriveApp)
                }
            }
        }
    }
}

val android.content.Context.container: AppContainer
    get() = (applicationContext as Sd2DriveApp).container
