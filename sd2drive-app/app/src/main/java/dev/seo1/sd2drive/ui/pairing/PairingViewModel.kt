package dev.seo1.sd2drive.ui.pairing

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.seo1.sd2drive.data.api.ApiException
import dev.seo1.sd2drive.data.api.HttpBackend
import dev.seo1.sd2drive.data.api.PairInfo
import dev.seo1.sd2drive.data.api.PrivateNetwork
import dev.seo1.sd2drive.data.discovery.FoundPi
import dev.seo1.sd2drive.data.discovery.NsdDiscovery
import dev.seo1.sd2drive.data.repo.PiRepository
import dev.seo1.sd2drive.data.store.PiStore
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class PairError { BAD_QR, NOT_PRIVATE, CONNECTION, TOKEN, OTHER }

data class PairingUi(
    val found: List<FoundPi> = emptyList(),
    val searching: Boolean = false,
    val connecting: Boolean = false,
    val error: PairError? = null,
    val errorDetail: String? = null,
    val done: Boolean = false,
)

class PairingViewModel(
    private val store: PiStore,
    private val repo: PiRepository,
    private val discovery: NsdDiscovery,
) : ViewModel() {
    private val _ui = MutableStateFlow(PairingUi())
    val ui: StateFlow<PairingUi> = _ui.asStateFlow()
    private var searchJob: Job? = null

    fun startSearch() {
        if (searchJob?.isActive == true) return
        _ui.update { it.copy(searching = true) }
        searchJob = viewModelScope.launch {
            try {
                discovery.discover().collect { list -> _ui.update { it.copy(found = list) } }
            } catch (_: Exception) {
            } finally {
                _ui.update { it.copy(searching = false) }
            }
        }
    }

    fun stopSearch() {
        searchJob?.cancel()
    }

    fun clearError() = _ui.update { it.copy(error = null, errorDetail = null) }

    fun fromQr(raw: String) {
        val info = parsePairUri(raw)
        if (info == null) {
            _ui.update { it.copy(error = PairError.BAD_QR) }
            return
        }
        connect(info.name, info.host, info.port, info.token)
    }

    fun connect(name: String?, host: String, port: Int, token: String) {
        val h = host.trim()
        if (!PrivateNetwork.isAllowedHost(h)) {
            _ui.update { it.copy(error = PairError.NOT_PRIVATE) }
            return
        }
        _ui.update { it.copy(connecting = true, error = null, errorDetail = null) }
        viewModelScope.launch {
            val base = if (':' in h && !h.startsWith("[")) "http://[$h]:$port" else "http://$h:$port"
            val b = HttpBackend(base, token.trim())
            try {
                val health = b.health()
                b.status()      // 토큰 확인 (/health 는 인증이 없다)
                store.save(name?.takeIf { it.isNotBlank() } ?: health.hostname.ifBlank { h }, h, port, token.trim())
                repo.setTarget(store.selected())
                _ui.update { it.copy(connecting = false, done = true) }
            } catch (e: ApiException) {
                val err = when {
                    e.isAuth -> PairError.TOKEN
                    e.isConnection -> PairError.CONNECTION
                    else -> PairError.OTHER
                }
                _ui.update { it.copy(connecting = false, error = err, errorDetail = e.message) }
            } finally {
                b.close()
            }
        }
    }

    fun demo(name: String) {
        repo.startDemo(name)
        _ui.update { it.copy(done = true) }
    }

    fun consumeDone() = _ui.update { it.copy(done = false) }

    companion object {
        /** sd2drive://pair?name=&host=&port=&token= (안드로이드 Uri 없이 파싱: 단위 테스트 가능) */
        fun parsePairUri(raw: String): PairInfo? {
            val uri = runCatching { java.net.URI(raw.trim()) }.getOrNull() ?: return null
            if (uri.scheme != "sd2drive" || uri.host != "pair") return null
            val q = (uri.rawQuery ?: return null).split('&').mapNotNull { kv ->
                val i = kv.indexOf('=')
                if (i <= 0) null
                else java.net.URLDecoder.decode(kv.substring(0, i), "UTF-8") to java.net.URLDecoder.decode(kv.substring(i + 1), "UTF-8")
            }.toMap()
            val host = q["host"]?.takeIf { it.isNotBlank() } ?: return null
            val token = q["token"]?.takeIf { it.isNotBlank() } ?: return null
            val port = q["port"]?.toIntOrNull()?.takeIf { it in 1..65535 } ?: 8765
            return PairInfo(q["name"] ?: "", host, port, token)
        }
    }
}
