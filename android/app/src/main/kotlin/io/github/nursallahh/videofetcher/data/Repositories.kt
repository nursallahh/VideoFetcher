package io.github.nursallahh.videofetcher.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import io.github.nursallahh.videofetcher.core.store.AppSettings
import io.github.nursallahh.videofetcher.core.store.BrowserStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

/** Küçük JSON dosyalarını atomik yazar (önce .tmp, sonra yeniden adlandırma). */
internal object AtomicFiles {
    fun read(f: File): String? = runCatching { if (f.isFile) f.readText() else null }.getOrNull()
    fun write(f: File, text: String) {
        f.parentFile?.mkdirs()
        val tmp = File(f.path + ".tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
    }
}

/** F7/F8/B3 ayarları: `filesDir/settings.json`. */
class SettingsRepository(context: Context) {
    private val file = File(context.filesDir, "settings.json")
    private val _settings = MutableStateFlow(AppSettings.decode(AtomicFiles.read(file)))
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    @Synchronized fun update(f: (AppSettings) -> AppSettings) {
        val n = f(_settings.value)
        _settings.value = n
        runCatching { AtomicFiles.write(file, n.encode()) }
    }
}

/** F10: sekmeler, yer imleri, geçmiş: `filesDir/browser.json`. */
class BrowserRepository(context: Context) {
    private val file = File(context.filesDir, "browser.json")
    val store: BrowserStore = BrowserStore.decode(AtomicFiles.read(file))
    private val _version = MutableStateFlow(0)
    /** UI'nin yeniden çizilmesi için: her değişiklikte artar. */
    val version: StateFlow<Int> = _version.asStateFlow()

    fun <T> edit(f: BrowserStore.() -> T): T {
        val r = store.f()
        runCatching { AtomicFiles.write(file, store.encode()) }
        _version.value++
        return r
    }
}

data class NetworkState(val connected: Boolean, val unmetered: Boolean)

/** F3 ve "Yalnızca Wi-Fi": bağlantı ve ölçülmeyen ağ (Wi-Fi/Ethernet) durumunu izler. */
class NetworkMonitor(context: Context) {
    private val cm = context.getSystemService(ConnectivityManager::class.java)
    private val _state = MutableStateFlow(current())
    val state: StateFlow<NetworkState> = _state.asStateFlow()

    private fun current(): NetworkState {
        val caps = cm.activeNetwork?.let { cm.getNetworkCapabilities(it) } ?: return NetworkState(false, false)
        val connected = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        val unmetered = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        return NetworkState(connected, unmetered)
    }

    fun start() {
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { _state.value = current() }
            override fun onLost(network: Network) { _state.value = current() }
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) { _state.value = current() }
        }
        runCatching { cm.registerNetworkCallback(NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(), cb) }
    }
}
