package com.nuvio.tv.livetv.sync

import android.content.Context
import android.os.Build
import com.nuvio.tv.BuildConfig
import com.nuvio.tv.core.auth.AuthManager
import com.nuvio.tv.domain.model.AuthState
import com.nuvio.tv.domain.model.ServerConfiguration
import com.nuvio.tv.livetv.data.ForkHttp
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.jan.supabase.auth.Auth
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/** The existing Home IPTV account setup, using the same revisions as IPTV TV and Web. */
@Singleton
class HomeSetupStore internal constructor(
    private val endpoint: HttpUrl?,
    private val publishableKey: String,
    private val http: OkHttpClient,
    authState: StateFlow<AuthState>,
    private val session: () -> Session?,
    private val device: String,
    private val deviceId: () -> String
) : SetupStore {

    @Inject constructor(
        @ApplicationContext context: Context,
        configuration: ServerConfiguration,
        authManager: AuthManager,
        auth: Auth
    ) : this(
        endpoint(BuildConfig.APPLICATION_ID, configuration),
        configuration.publishableKey,
        ForkHttp.builder().followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false).callTimeout(45, TimeUnit.SECONDS).build(),
        authManager.authState,
        {
            auth.currentSessionOrNull()?.let { current ->
                current.user?.let { Session(it.id, it.email, current.accessToken) }
            }
        },
        Build.MODEL ?: "Launcher",
        {
            val prefs = context.getSharedPreferences("home_setup_sync", Context.MODE_PRIVATE)
            prefs.getString("device_id", null) ?: UUID.randomUUID().toString().also {
                prefs.edit().putString("device_id", it).apply()
            }
        }
    )

    internal data class Session(val owner: String, val email: String?, val token: String)

    val origin: String? get() = endpoint?.let { "${it.scheme}://${it.host}:${it.port}" }
    private val stateFlow = MutableStateFlow(DriveSyncState(available = endpoint != null && publishableKey.isNotBlank()))
    private val accountFlow = MutableStateFlow<DriveAccount?>(null)
    override val state = stateFlow.asStateFlow()
    override val account = accountFlow.asStateFlow()
    override var onNewSignIn: ((DriveAccount) -> Unit)? = null

    init {
        if (state.value.available) {
            CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                authState.collect { auth ->
                    val active = auth as? AuthState.FullAccount
                    val next = active?.let { DriveAccount(it.userId, it.email) }
                    if (next != null && next.id != accountFlow.value?.id) onNewSignIn?.invoke(next)
                    accountFlow.value = next
                    stateFlow.value = stateFlow.value.copy(connected = active != null, email = active?.email)
                }
            }
        }
    }

    override fun beginSignIn() = Unit
    override fun cancelSignIn() = Unit
    override fun disconnect() = Unit
    override suspend fun earlierCopy(): JSONObject? = null
    override suspend fun deleteCopy() {
        throw UnsupportedOperationException("Home account-wide delete is disabled")
    }

    internal fun isOwner(owner: String) = session()?.let { it.owner == owner && it.token.isNotBlank() } == true

    override suspend fun savedCopy(): DriveCopy? = savedCopyForOwner(requireNotNull(account.value).id) {}

    internal suspend fun savedCopyForOwner(owner: String, checkCurrent: () -> Unit): DriveCopy? {
        val reply = request(owner, "GET", null, checkCurrent)
        if (reply.status == 404) return null
        if (reply.status != 200) throw IOException("Home Setup Sync GET failed (${reply.status})")
        val revision = revision(reply.data?.opt("revision"))
            ?: throw IOException("Home Setup Sync returned an invalid revision")
        return DriveCopy(revision.toString(), reply.data?.optJSONObject("data")
            ?: throw IOException("Home Setup Sync returned an invalid setup"))
    }

    override suspend fun saveCopy(from: String?, data: JSONObject): DriveSave =
        saveCopyForOwner(requireNotNull(account.value).id, from, data) {}

    internal suspend fun saveCopyForOwner(
        owner: String,
        from: String?,
        data: JSONObject,
        checkCurrent: () -> Unit
    ): DriveSave {
        val base = (from ?: "0").toIntOrNull()?.takeIf { it in 0 until Int.MAX_VALUE }
            ?: throw IOException("Invalid Home IPTV setup revision")
        val bytes = JSONObject().put("baseRevision", base).put("device", device.take(100))
            .put("deviceId", deviceId()).put("data", data).toString().toByteArray()
        if (bytes.size > 5 * 1024 * 1024) return DriveSave.TOO_BIG
        val reply = request(owner, "PUT", bytes.toRequestBody(JSON_TYPE), checkCurrent)
        return when (reply.status) {
            200 -> {
                if (revision(reply.data?.opt("revision")) != base + 1) {
                    throw IOException("Home Setup Sync returned an invalid save revision")
                }
                DriveSave.SAVED
            }
            409 -> DriveSave.CONFLICT
            413 -> DriveSave.TOO_BIG
            else -> throw IOException("Home Setup Sync PUT failed (${reply.status})")
        }
    }

    private suspend fun request(owner: String, method: String, body: RequestBody?, checkCurrent: () -> Unit): Reply {
        val url = endpoint ?: throw IOException("Home Setup Sync is unavailable")
        suspend fun send() = withContext(Dispatchers.IO) {
            checkCurrent()
            val token = session()?.takeIf { it.owner == owner && it.token.isNotBlank() }?.token
                ?: throw IOException("Home account changed during Setup Sync")
            val request = Request.Builder().url(url).header("Authorization", "Bearer $token")
                .header("apikey", publishableKey).method(method, body).build()
            http.newCall(request).execute().use { response ->
                val source = response.body?.source() ?: return@withContext Reply(response.code, null)
                if (source.request(MAX_RESPONSE_BYTES + 1)) throw IOException("Home setup response exceeded limit")
                Reply(response.code, runCatching { JSONObject(source.readUtf8()) }.getOrNull())
            }
        }
        val initial = session()?.takeIf { it.owner == owner }
            ?: throw IOException("Home account changed during Setup Sync")
        val first = send()
        checkCurrent()
        val current = session()
        // The existing Supabase client manages refresh. Never initiate an account mutation
        // from the IPTV transport when a token expires mid-round.
        val reply = if (first.status == 401 && current?.owner == owner && current.token != initial.token) {
            send()
        } else first
        checkCurrent()
        if (!isOwner(owner)) throw IOException("Home account changed during Setup Sync")
        return reply
    }

    private data class Reply(val status: Int, val data: JSONObject?)

    companion object {
        private const val MAX_RESPONSE_BYTES = 8L * 1024 * 1024
        private val JSON_TYPE = "application/json; charset=utf-8".toMediaType()

        internal fun isHomeBuild(applicationId: String) = applicationId.startsWith("bid.shahus.nuviohome.")

        internal fun endpoint(applicationId: String, config: ServerConfiguration): HttpUrl? {
            if (!isHomeBuild(applicationId) || config.isCustom) return null
            val base = config.backendUrl.trim().toHttpUrlOrNull()?.takeIf {
                it.isHttps && it.host != "api.nuvio.tv" && it.encodedPath == "/" && it.query == null &&
                    it.fragment == null && it.username.isEmpty() && it.password.isEmpty()
            } ?: return null
            return base.newBuilder().encodedPath("/functions/v1/iptv-setup-sync/v1/setup").build()
        }

        private fun revision(value: Any?): Int? = (value as? Number)?.let {
            it.toInt().takeIf { parsed -> parsed > 0 && it.toDouble() == parsed.toDouble() }
        }
    }
}
