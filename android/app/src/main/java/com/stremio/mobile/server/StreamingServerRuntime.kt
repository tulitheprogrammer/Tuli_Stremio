package com.stremio.mobile.server

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Process-wide handle to the single [ServerSupervisor] instance. The foreground service is
 * the owner; the UI ([MainActivity] / WebView bridge) observes state and logs through here.
 * This avoids binding races during configuration changes and keeps one source of truth.
 */
object StreamingServerRuntime {
    private val _state = MutableStateFlow<ServerSupervisor.State>(ServerSupervisor.State.Stopped)
    val state: StateFlow<ServerSupervisor.State> = _state.asStateFlow()

    private val _logs = MutableStateFlow<List<String>>(emptyList())
    val logs: StateFlow<List<String>> = _logs.asStateFlow()

    @Volatile
    private var supervisor: ServerSupervisor? = null
    private var runtimeScope: CoroutineScope? = null

    @Synchronized
    fun attach(context: Context): ServerSupervisor {
        val existing = supervisor
        if (existing != null) return existing
        val app = context.applicationContext
        val created = ServerSupervisor(app)
        supervisor = created
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        runtimeScope = scope
        scope.launch {
            created.state.collect { _state.value = it }
        }
        scope.launch {
            while (true) {
                _logs.value = created.logs.snapshot()
                delay(1000)
            }
        }
        return created
    }

    @Synchronized
    fun detach() {
        runtimeScope?.cancel()
        runtimeScope = null
        supervisor = null
        _state.value = ServerSupervisor.State.Stopped
    }

    fun supervisorOrNull(): ServerSupervisor? = supervisor

    fun reportStartFailure(t: Throwable) {
        _state.value = ServerSupervisor.State.Failed(
            "could not start foreground service: ${t.javaClass.simpleName}: ${t.message}",
        )
    }

    /** True when the loopback server is ready. */
    val isReady: Boolean
        get() = _state.value is ServerSupervisor.State.Ready
}
