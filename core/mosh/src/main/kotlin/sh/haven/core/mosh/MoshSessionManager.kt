package sh.haven.core.mosh

import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import sh.haven.mosh.network.UdpSocketProvider
import java.io.Closeable
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "MoshSessionManager"

/**
 * Manages active Mosh sessions across the app.
 * Parallel to ReticulumSessionManager: simple connect/disconnect lifecycle,
 * no reconnect logic — the transport itself survives network outages of
 * any length (it keeps re-syncing against the same key/port and rebinds
 * its socket for IP roaming), so a DISCONNECTED status here always means
 * the session is genuinely over (shell exited or fatal transport error).
 *
 * Uses pure Kotlin MoshTransport — no native binary or PTY needed.
 */
@Singleton
class MoshSessionManager @Inject constructor(
    @ApplicationContext private val context: android.content.Context,
) {

    /**
     * Invoked with the profile id when a session ends *unexpectedly* — the
     * transport declared it dead while the device had a network (#421), or hit
     * a fatal local error. A clean server shutdown (the shell exited) never
     * fires this. The feature layer wires it to a single silent reconnect
     * attempt; there is deliberately no retry loop, so a reconnect that itself
     * fails leaves the session in ERROR rather than spinning.
     *
     * hd9.3: [deathCause] is the transport's own record of the path that fired
     * ("probe-dead", "skip-storm", …) or null when the cause is unknown. It is
     * passed straight through so the death banner never has to guess from a
     * log tail that may be empty (INC-2026-11-15).
     */
    var onSessionDied: ((profileId: String, sessionId: String, deathCause: String?) -> Unit)? = null

    /**
     * Invoked when a session's mosh port is resolved at connect time. The
     * feature layer records it for orphan cleanup at the next connect
     * (Dez's idea, 2026-11-05): only a stored-but-not-live port is a
     * cleanup candidate, so live/parallel/waiting sessions are never
     * touched by construction.
     */
    var onSessionPortResolved: ((profileId: String, port: Int, sessionKey: String) -> Unit)? = null

    /**
     * Whether the device currently has a network that is validated for internet
     * access. Used to gate the transport's #421 dead-session escalation, so a
     * genuinely offline phone still resumes its session on return (the #92
     * regression) and only an online-but-silent session is given up on.
     */
    internal fun hasNetwork(): Boolean = try {
        val cm = context.getSystemService(android.net.ConnectivityManager::class.java)
        val caps = cm?.activeNetwork?.let { cm.getNetworkCapabilities(it) }
        caps != null &&
            caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    } catch (e: Exception) {
        // Treat an unreadable connectivity state as "offline" so we fall back to
        // the conservative never-give-up behaviour rather than killing a session.
        Log.w(TAG, "Could not read connectivity state: ${e.message}")
        false
    }

    data class SessionState(
        val sessionId: String,
        val profileId: String,
        val label: String,
        val status: Status,
        val serverIp: String = "",
        val moshPort: Int = 0,
        val moshKey: String = "",
        val moshSession: MoshSession? = null,
        /** Shell command to run after mosh connects (e.g. session manager attach). */
        val initialCommand: String? = null,
        /** SSH client kept alive from bootstrap for SFTP access (opaque Closeable). */
        val sshClient: Closeable? = null,
        /** Buffer for capturing transport logs when verbose logging is enabled. */
        val verboseBuffer: ConcurrentLinkedQueue<String>? = null,
        /**
         * UDP socket factory resolved at connect time. When non-null, the
         * transport routes packets through it instead of a raw
         * [java.net.DatagramSocket] — used for Mosh-over-tunnel sessions
         * per #164. null = direct UDP (pre-#164 behaviour).
         */
        val socketProvider: UdpSocketProvider? = null,
    ) {
        enum class Status { CONNECTING, CONNECTED, DISCONNECTED, ERROR }
    }

    private val _sessions = MutableStateFlow<Map<String, SessionState>>(emptyMap())
    val sessions: StateFlow<Map<String, SessionState>> = _sessions.asStateFlow()

    /**
     * Probe verdicts per session, fed by the connection layer's out-of-band
     * liveness probe and read by the transport through the [MoshSession]
     * callback. `true` = verified gone, `false` = alive, absent/null =
     * unknown — the transport keeps waiting on anything but a verified `true`.
     */
    private val serverSessionVerdicts = java.util.concurrent.ConcurrentHashMap<String, Boolean?>()

    /**
     * Feed an out-of-band liveness verdict for [sessionId] into its transport.
     * No-op for unknown sessions or sessions whose transport has ended.
     */
    fun updateServerSessionVerdict(sessionId: String, verdict: Boolean?) {
        val session = _sessions.value[sessionId] ?: return
        if (session.status != SessionState.Status.CONNECTED) return
        // ConcurrentHashMap не принимает null-значений (put(null-значение) → NPE);
        // семантика «вердикта нет» = отсутствие записи (см. док. к полю выше).
        // Инцидент 02.11.2026: вотчер звал updateServerSessionVerdict(id, null)
        // на первой же эмиссии stallSeconds → NPE → приложение падало на каждом
        // нажатии «подключиться» (6 data_app_crash в dropbox телефона).
        if (verdict == null) {
            serverSessionVerdicts.remove(sessionId)
        } else {
            serverSessionVerdicts[sessionId] = verdict
        }
    }

    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "mosh-session-io").apply { isDaemon = true }
    }

    val activeSessions: List<SessionState>
        get() = _sessions.value.values.filter {
            it.status == SessionState.Status.CONNECTED ||
                it.status == SessionState.Status.CONNECTING
        }

    /**
     * Register a new session. Returns the generated sessionId.
     */
    fun registerSession(profileId: String, label: String): String {
        val sessionId = UUID.randomUUID().toString()
        _sessions.update { map ->
            map + (sessionId to SessionState(
                sessionId = sessionId,
                profileId = profileId,
                label = label,
                status = SessionState.Status.CONNECTING,
            ))
        }
        return sessionId
    }

    /**
     * Connect a registered session using the pure Kotlin mosh transport.
     * Stores connection parameters; the actual transport starts when
     * [createTerminalSession] is called.
     */
    fun connectSession(
        sessionId: String,
        serverIp: String,
        moshPort: Int,
        moshKey: String,
        cols: Int,
        rows: Int,
        sshClient: Closeable? = null,
        verboseBuffer: ConcurrentLinkedQueue<String>? = null,
        socketProvider: UdpSocketProvider? = null,
    ) {
        _sessions.value[sessionId]
            ?: throw IllegalStateException("Session $sessionId not found")

        Log.d(
            TAG,
            "Connecting mosh session: $serverIp:$moshPort " +
                "(ssh kept alive: ${sshClient != null}, " +
                "tunneled: ${socketProvider != null})",
        )

        _sessions.update { map ->
            val existing = map[sessionId] ?: return@update map
            map + (sessionId to existing.copy(
                status = SessionState.Status.CONNECTED,
                serverIp = serverIp,
                moshPort = moshPort,
                moshKey = moshKey,
                sshClient = sshClient,
                verboseBuffer = verboseBuffer,
                socketProvider = socketProvider,
            ))
        }

        val profileId = _sessions.value[sessionId]?.profileId
        if (profileId != null && moshPort > 0) {
            onSessionPortResolved?.invoke(profileId, moshPort, moshKey)
        }
    }

    /**
     * Get the SSH client for a connected mosh profile (for SFTP access).
     * Returns the opaque Closeable — caller must cast to SshClient.
     */
    fun getSshClientForProfile(profileId: String): Closeable? {
        return _sessions.value.values
            .filter { it.profileId == profileId && it.status == SessionState.Status.CONNECTED }
            .firstOrNull { it.sshClient != null }
            ?.sshClient
    }

    /**
     * Create a [MoshSession] for a connected session.
     * The transport starts immediately and terminal output flows via [onDataReceived].
     */
    fun createTerminalSession(
        sessionId: String,
        onDataReceived: (ByteArray, Int, Int) -> Unit,
    ): MoshSession? {
        val session = _sessions.value[sessionId] ?: return null
        if (session.status != SessionState.Status.CONNECTED) return null
        if (session.moshSession != null) return null
        if (session.serverIp.isEmpty()) return null

        val moshSession = MoshSession(
            sessionId = sessionId,
            profileId = session.profileId,
            label = session.label,
            serverIp = session.serverIp,
            moshPort = session.moshPort,
            moshKey = session.moshKey,
            onDataReceived = onDataReceived,
            onDisconnected = { cleanExit ->
                // The transport rides out network silence — it retries with the
                // same (port, key) until connectivity returns and SSP re-syncs,
                // so an outage of any length does not reach this callback. It
                // fires when the server announced shutdown (shell exited,
                // clean=true), when the transport hit a fatal local error, or
                // when it declared the session dead after a verified
                // server-side probe (#421 — both clean=false).
                Log.d(TAG, "Mosh session $sessionId disconnected — " +
                    "clean=$cleanExit, server=${session.serverIp}:${session.moshPort}")
                serverSessionVerdicts.remove(sessionId)
                // A clean exit means the user's shell ended — remove the
                // session and close its bootstrap SSH client so it doesn't
                // linger open; reconnecting would resurrect a session they
                // deliberately closed. Only unexpected endings get a reconnect.
                if (cleanExit) {
                    removeSession(sessionId)
                } else {
                    // hd9.3: capture the transport's own death cause BEFORE the
                    // session (and its transport) is torn down — removeSession
                    // closes it. Read from the live session record, not from the
                    // captured `session` snapshot, because the record is what
                    // holds the MoshSession whose transport died.
                    val deathCause = _sessions.value[sessionId]?.moshSession?.deathCause
                    updateStatus(sessionId, SessionState.Status.DISCONNECTED)
                    onSessionDied?.invoke(session.profileId, sessionId, deathCause)
                }
            },
            verboseBuffer = session.verboseBuffer,
            socketProvider = session.socketProvider
                ?: UdpSocketProvider { sh.haven.mosh.network.AndroidUdpAdapter() },
            serverSessionDead = { serverSessionVerdicts[sessionId] },
        )

        _sessions.update { map ->
            val existing = map[sessionId] ?: return@update map
            map + (sessionId to existing.copy(moshSession = moshSession))
        }

        return moshSession
    }

    fun isReadyForTerminal(sessionId: String): Boolean {
        val session = _sessions.value[sessionId] ?: return false
        return session.status == SessionState.Status.CONNECTED &&
            session.moshSession == null &&
            session.serverIp.isNotEmpty()
    }

    /**
     * Detach a terminal session without killing the mosh transport.
     */
    fun detachTerminalSession(sessionId: String) {
        val session = _sessions.value[sessionId] ?: return
        session.moshSession?.detach()
        _sessions.update { map ->
            val existing = map[sessionId] ?: return@update map
            map + (sessionId to existing.copy(moshSession = null))
        }
    }

    fun setInitialCommand(sessionId: String, command: String) {
        _sessions.update { map ->
            val existing = map[sessionId] ?: return@update map
            map + (sessionId to existing.copy(initialCommand = command))
        }
    }

    fun updateStatus(sessionId: String, status: SessionState.Status) {
        _sessions.update { map ->
            val existing = map[sessionId] ?: return@update map
            map + (sessionId to existing.copy(status = status))
        }
    }

    fun removeSession(sessionId: String) {
        val session = _sessions.value[sessionId] ?: return
        _sessions.update { it - sessionId }
        serverSessionVerdicts.remove(sessionId)
        ioExecutor.execute {
            try {
                session.sshClient?.close()
                session.moshSession?.close()
            } catch (e: Exception) {
                Log.e(TAG, "tearDown failed for $sessionId", e)
            }
        }
    }

    /**
     * Send [text] as UTF-8 to the mosh session's input. Throws when no
     * session exists or its transport is gone — matches the
     * SshSessionManager/LocalSessionManager sendInput contract so the
     * agent input dispatcher can chain transports (#366).
     */
    fun sendInput(sessionId: String, text: String) {
        val session = _sessions.value[sessionId]
            ?: throw IllegalStateException("No mosh session: $sessionId")
        val mosh = session.moshSession
            ?: throw IllegalStateException("Mosh session $sessionId has no live transport")
        mosh.sendInput(text.toByteArray(Charsets.UTF_8))
    }

    fun removeAllSessionsForProfile(profileId: String) {
        val toRemove = _sessions.value.values.filter { it.profileId == profileId }
        _sessions.update { map -> map.filterValues { it.profileId != profileId } }
        ioExecutor.execute {
            toRemove.forEach { session ->
                try {
                    session.sshClient?.close()
                    session.moshSession?.close()
                } catch (e: Exception) {
                    Log.e(TAG, "tearDown failed for ${session.sessionId}", e)
                }
            }
        }
    }

    /**
     * Graceful close of a mosh session at tab-close time (Dez 2026-11-06).
     *
     * Closing a tab used to tear the transport down silently, leaving the
     * server-side mosh-server waiting for a client that will never return —
     * an orphan that lingered until the profile's next connect (or for
     * weeks, if the profile was not reopened). Orphans must not be born in
     * the first place.
     *
     * Two stages:
     *  1. EOF (0x04) into the transport input — the remote foreground
     *     (shell / agent CLI) sees Ctrl-D and exits cleanly; mosh-server
     *     announces shutdown and dies on its own. We wait up to [eofGraceMs]
     *     for the clean end (the session leaves the map via the clean-exit
     *     path).
     *  2. Guarantee: whatever ignored the EOF (vim, a hung process) is
     *     killed by port over [exec] (the caller wires it to the session's
     *     bootstrap SSH client). The port belongs to the session being
     *     closed — ownership is ours by construction, no probe needed. If
     *     stage 1 already ended the session, the kill finds nothing.
     *
     * The caller must remove the session afterwards (removeSession /
     * removeAllSessionsForProfile), which closes the SSH client and the
     * transport.
     */
    suspend fun gracefulClose(
        sessionId: String,
        exec: suspend (command: String, timeoutMs: Long?) -> MoshServerSessionProbe.ProbeExecResult,
        eofGraceMs: Long = 1_500L,
    ) {
        val session = _sessions.value[sessionId] ?: return
        // Stage 1: EOF — clean path.
        runCatching { session.moshSession?.sendInput(byteArrayOf(0x04)) }
        val deadline = System.currentTimeMillis() + eofGraceMs
        while (System.currentTimeMillis() < deadline && _sessions.value.containsKey(sessionId)) {
            delay(100)
        }
        if (!_sessions.value.containsKey(sessionId)) return // clean exit won
        // Stage 2: guarantee kill by port.
        val port = _sessions.value[sessionId]?.moshPort ?: return
        if (port > 0) {
            runCatching { exec(MoshOrphanCleaner.killCommand(port), MoshServerSessionProbe.DEFAULT_TIMEOUT_MS) }
        }
    }

    fun disconnectAll() {
        val snapshot = _sessions.value.values.toList()
        _sessions.update { emptyMap() }
        ioExecutor.execute {
            snapshot.forEach { session ->
                try {
                    session.sshClient?.close()
                    session.moshSession?.close()
                } catch (e: Exception) {
                    Log.e(TAG, "tearDown failed for ${session.sessionId}", e)
                }
            }
        }
    }

    fun getSessionsForProfile(profileId: String): List<SessionState> =
        _sessions.value.values.filter { it.profileId == profileId }

    fun isProfileConnected(profileId: String): Boolean =
        _sessions.value.values.any {
            it.profileId == profileId && it.status == SessionState.Status.CONNECTED
        }

    fun getProfileStatus(profileId: String): SessionState.Status? {
        val statuses = _sessions.value.values
            .filter { it.profileId == profileId }
            .map { it.status }
        if (statuses.isEmpty()) return null
        return when {
            SessionState.Status.CONNECTED in statuses -> SessionState.Status.CONNECTED
            SessionState.Status.CONNECTING in statuses -> SessionState.Status.CONNECTING
            SessionState.Status.ERROR in statuses -> SessionState.Status.ERROR
            else -> SessionState.Status.DISCONNECTED
        }
    }
}
