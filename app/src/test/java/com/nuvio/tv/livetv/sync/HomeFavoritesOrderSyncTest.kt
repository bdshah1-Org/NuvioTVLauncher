package com.nuvio.tv.livetv.sync

import android.content.Context
import android.content.ContextWrapper
import android.content.res.Configuration
import android.content.res.Resources
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import com.nuvio.tv.domain.model.AuthState
import com.nuvio.tv.livetv.data.LiveTvPreferences
import com.nuvio.tv.livetv.data.LiveTvRepository
import com.nuvio.tv.livetv.data.syncString
import com.nuvio.tv.settings.sharing.SharingPolicy
import com.nuvio.vpn.android.VpnBackup
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class HomeFavoritesOrderSyncTest {
    @get:Rule val temporary = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var dsScope: CoroutineScope
    private lateinit var prefs: LiveTvPreferences
    private lateinit var repository: LiveTvRepository
    private val clients = mutableListOf<OkHttpClient>()
    private val cloudScopes = mutableListOf<CoroutineScope>()
    private val authState = MutableStateFlow<AuthState>(AuthState.FullAccount("user-1", "home@example.com"))

    @Before fun setUp() {
        SharingPolicy.install(null) { true }
        mockkObject(HomeSetupStore.Companion)
        every { HomeSetupStore.isHomeBuild(any()) } returns true
        mockkStatic(VpnBackup::class)
        mockkStatic("com.nuvio.tv.livetv.data.LiveTvPreferencesSyncKt")
        every { VpnBackup.sealCache(any<String>()) } answers { firstArg() }
        every { VpnBackup.openCache(any<String>()) } answers { firstArg() }

        val app = RuntimeEnvironment.getApplication()
        val resources = object : Resources(app.assets, app.resources.displayMetrics, app.resources.configuration) {
            override fun getText(id: Int): CharSequence = "status-$id"
        }
        context = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = temporary.root
            override fun getResources(): Resources = resources
            override fun createConfigurationContext(configuration: Configuration): Context = this
        }
        context.getSharedPreferences("livetv_cloud_sync", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("livetv_drive_sync", Context.MODE_PRIVATE).edit().clear().commit()

        dsScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        val rawStore = PreferenceDataStoreFactory.create(
            scope = dsScope,
            produceFile = { File(temporary.root, "live_tv.preferences_pb") }
        )
        prefs = mockk(relaxed = true)
        every { prefs.rawStore } returns rawStore
        every { prefs.sourceMutations } returns Mutex()
        every { prefs.activeProfileReady } returns MutableStateFlow(true)
        coEvery { prefs.removedSourceIds() } returns emptySet()
        coEvery { prefs.forgetRemovedSources(any()) } just Runs
        every { prefs.syncString(any(), any()) } answers { secondArg() }

        repository = mockk(relaxed = true)
    }

    @After fun tearDown() {
        SharingPolicy.install(null) { true }
        unmockkObject(HomeSetupStore.Companion)
        unmockkStatic("com.nuvio.tv.livetv.data.LiveTvPreferencesSyncKt")
        unmockkStatic(VpnBackup::class)
        cloudScopes.forEach { it.cancel() }
        clients.forEach { it.dispatcher.executorService.shutdownNow(); it.connectionPool.evictAll() }
        dsScope.cancel()
    }

    @Test fun `iptv to launcher applies favorites order spot tags and preserves private sources`() = runBlocking {
        val localPlaylists = JSONArray().put(source("priv-1", owner = 1)).put(source("shared-1", owner = 0))
        prefs.rawStore.edit { it[LiveTvPreferences.Keys.playlists] = localPlaylists.toString() }

        val remoteData = JSONObject()
            .put("playlists", strEntry(JSONArray().put(source("shared-1", owner = 0)).toString()))
            .put("epg_sources", strEntry(JSONArray().put(source("epg-1", owner = 0)).toString()))
            .put("favorites", strEntry(JSONArray(listOf("ch1", "ch2")).toString()))
            .put("favorites_p2", strEntry(JSONArray(listOf("ch3")).toString()))
            .put("group_order", strEntry(JSONArray(listOf("cg1", "news")).toString()))
            .put("group_order_p2", strEntry(JSONArray(listOf("sports")).toString()))
            .put("custom_groups", strEntry(JSONArray().put(JSONObject().put("id", "cg1").put("name", "My Group").put("keys", JSONArray(listOf("ch1")))).toString()))
            .put("channel_order", strEntry(JSONObject().put("cg1", JSONArray(listOf("ch1"))).put("news", JSONArray(listOf("ch2"))).toString()))
            .put("channel_copies", strEntry(JSONObject().put("news", JSONArray(listOf("ch9"))).toString()))
            .put("hidden_groups", setEntry("adult"))
            .put("hidden_channels", setEntry("ch_bad"))
            .put("favorite_groups", setEntry("news"))
            .put("own_order_lists", setEntry("shared-1"))
            .put("show_favorites_group", boolEntry(true))
            .put("group_sort", strEntry("CUSTOM"))
            .put("channel_sort", strEntry("CUSTOM"))
            .put("vod_group_order", strEntry(JSONArray(listOf("v1")).toString()))
            .put("vod_hidden_categories", setEntry("v_hide"))
            .put("profile_match_groups", setEntry("1,2"))
            .put("vod_sorts", strEntry("BY_DATE"))
            .put("settings_share_v1_tv_1_p1", JSONObject().put("t", "str").put("v", "{}"))

        val putRequests = mutableListOf<JSONObject>()
        val cloud = newCloud(fakeHomeStore(
            onGet = { 200 to JSONObject().put("revision", 5).put("data", remoteData) },
            onPut = { body -> putRequests += body; 200 to JSONObject().put("revision", 6) }
        ))

        reconcileHome(cloud, "user-1", enable = true)

        assertTrue("Expected no PUT when local only had private source + remote wins", putRequests.isEmpty())
        val stored = prefs.rawStore.data.first()
        assertEquals(listOf("priv-1", "shared-1"), ids(stored[LiveTvPreferences.Keys.playlists]!!))
        assertEquals(JSONArray(listOf("ch1", "ch2")).toString(), stored[stringPreferencesKey("favorites")])
        assertFalse(stored.contains(stringPreferencesKey("favorites_p2")))
        assertEquals(JSONArray(listOf("cg1", "news")).toString(), stored[stringPreferencesKey("group_order")])
        assertFalse(stored.contains(stringPreferencesKey("group_order_p2")))
        assertEquals(setOf("adult"), stored[stringSetPreferencesKey("hidden_groups")])
        assertEquals(setOf("ch_bad"), stored[stringSetPreferencesKey("hidden_channels")])
        assertEquals(setOf("news"), stored[stringSetPreferencesKey("favorite_groups")])
        assertEquals(true, stored[booleanPreferencesKey("show_favorites_group")])
        assertEquals("CUSTOM", stored[stringPreferencesKey("group_sort")])
        assertEquals("CUSTOM", stored[stringPreferencesKey("channel_sort")])

        val customGroups = JSONArray(stored[stringPreferencesKey("custom_groups")]!!)
        assertEquals("ch1\ncopy:cg1", customGroups.getJSONObject(0).getJSONArray("keys").getString(0))
        val channelOrder = JSONObject(stored[stringPreferencesKey("channel_order")]!!)
        assertEquals("ch1\ncopy:cg1", channelOrder.getJSONArray("cg1").getString(0))
        assertEquals("ch2", channelOrder.getJSONArray("news").getString(0))

        verify(atLeast = 1) { repository.reloadAfterSync(any()) }
    }

    @Test fun `launcher to iptv uploads favorites and order with cloud spot tags and preserves remote fields`() = runBlocking {
        prefs.rawStore.edit { p ->
            p[LiveTvPreferences.Keys.playlists] = JSONArray()
                .put(source("shared-1", owner = 0))
                .put(source("priv-1", owner = 1))
                .put(source("stalker-1", owner = 0, stalker = true))
                .toString()
            p[stringPreferencesKey("favorites")] = JSONArray(listOf("ch1", "ch2")).toString()
            p[stringPreferencesKey("favorites_p2")] = JSONArray(listOf("ch3")).toString()
            p[stringPreferencesKey("group_order")] = JSONArray(listOf("cg1", "news")).toString()
            p[stringPreferencesKey("custom_groups")] = JSONArray()
                .put(JSONObject().put("id", "cg1").put("name", "My Group").put("keys", JSONArray(listOf("ch1\ncopy:cg1"))))
                .toString()
            p[stringPreferencesKey("channel_order")] = JSONObject()
                .put("cg1", JSONArray(listOf("ch1\ncopy:cg1")))
                .toString()
            p[booleanPreferencesKey("show_favorites_group")] = true
        }

        val remoteData = JSONObject()
            .put("playlists", strEntry(JSONArray().put(source("shared-1", owner = 0)).put(source("remote-priv", owner = 2)).toString()))
            .put("favorites_p2", strEntry("[\"remote-p2\"]"))
            .put("group_order_all", strEntry("[\"remote-all\"]"))
            .put("hidden_groups", JSONObject().put("t", "future").put("v", JSONObject().put("keep", true)))
            .put("vod_sorts", strEntry("KEEP_ME"))
            .put("settings_share_v1_tv_1_p1", strEntry("{\"keep\":true}"))

        val putRequests = mutableListOf<JSONObject>()
        val cloud = newCloud(fakeHomeStore(
            onGet = { 200 to JSONObject().put("revision", 3).put("data", remoteData) },
            onPut = { body -> putRequests += body; 200 to JSONObject().put("revision", 4) }
        ))

        reconcileHome(cloud, "user-1", enable = true)

        assertEquals(1, putRequests.size)
        val put = putRequests.single()
        assertEquals(3, put.getInt("baseRevision"))
        val data = put.getJSONObject("data")
        assertEquals(listOf("shared-1", "remote-priv"), ids(data.getJSONObject("playlists").getString("v")))
        assertEquals("KEEP_ME", data.getJSONObject("vod_sorts").getString("v"))
        assertEquals("{\"keep\":true}", data.getJSONObject("settings_share_v1_tv_1_p1").getString("v"))
        assertEquals(JSONArray(listOf("ch1", "ch2")).toString(), data.getJSONObject("favorites").getString("v"))
        for (key in listOf("favorites_p2", "group_order_all", "hidden_groups")) {
            assertEquals(remoteData.getJSONObject(key).toString(), data.getJSONObject(key).toString())
        }
        assertEquals("[\"ch3\"]", prefs.rawStore.data.first()[stringPreferencesKey("favorites_p2")])
        assertEquals(JSONArray(listOf("cg1", "news")).toString(), data.getJSONObject("group_order").getString("v"))
        assertEquals(true, data.getJSONObject("show_favorites_group").getBoolean("v"))

        val uploadedGroups = JSONArray(data.getJSONObject("custom_groups").getString("v"))
        assertEquals("ch1", uploadedGroups.getJSONObject(0).getJSONArray("keys").getString(0))
        val uploadedOrder = JSONObject(data.getJSONObject("channel_order").getString("v"))
        assertEquals("ch1", uploadedOrder.getJSONArray("cg1").getString(0))
    }

    @Test fun `existing source-only base does not delete cloud preferences or clobber remote order`() = runBlocking {
        val sourceOnlyBase = JSONObject()
            .put("playlists", strEntry(JSONArray().put(source("shared-1", owner = 0)).toString()))
            .put("epg_sources", strEntry(JSONArray().toString()))
        File(temporary.root, "livetv_home_base.json").writeText(sourceOnlyBase.toString())

        val homeStore = fakeHomeStore(
            onGet = {
                200 to JSONObject().put("revision", 2).put("data", JSONObject()
                    .put("playlists", strEntry(JSONArray().put(source("shared-1", owner = 0)).toString()))
                    .put("favorites", strEntry(JSONArray(listOf("ch_remote")).toString()))
                    .put("group_order", strEntry(JSONArray(listOf("g_remote", "g_shared")).toString()))
                    .put("channel_order", strEntry(JSONObject().put("g_remote", JSONArray(listOf("ch_remote"))).toString()))
                    .put("show_favorites_group", boolEntry(true)))
            },
            onPut = { body -> 200 to JSONObject().put("revision", body.getInt("baseRevision") + 1) }
        )
        context.getSharedPreferences("livetv_cloud_sync", Context.MODE_PRIVATE).edit()
            .putString("base_user", "user-1")
            .putString("home_base_origin", homeStore.origin)
            .commit()

        prefs.rawStore.edit { p ->
            p[LiveTvPreferences.Keys.playlists] = JSONArray().put(source("shared-1", owner = 0)).toString()
            p[stringPreferencesKey("favorites")] = JSONArray(listOf("ch_local")).toString()
            p[stringPreferencesKey("group_order")] = JSONArray(listOf("g_local")).toString()
        }

        val cloud = newCloud(homeStore)
        reconcileHome(cloud, "user-1", enable = true)

        val stored = prefs.rawStore.data.first()
        assertEquals(JSONArray(listOf("ch_remote", "ch_local")).toString(), stored[stringPreferencesKey("favorites")])
        assertEquals(JSONArray(listOf("g_remote", "g_shared")).toString(), stored[stringPreferencesKey("group_order")])
        assertEquals(JSONObject().put("g_remote", JSONArray(listOf("ch_remote"))).toString(), stored[stringPreferencesKey("channel_order")])
        assertEquals(true, stored[booleanPreferencesKey("show_favorites_group")])
    }

    @Test fun `409 conflict retries with refetch and 3-way merges favorites and order`() = runBlocking {
        val homeStore = fakeHomeStore(
            onGet = { attempt ->
                if (attempt == 1) {
                    200 to JSONObject().put("revision", 1).put("data", JSONObject()
                        .put("playlists", strEntry(JSONArray().put(source("shared-1", owner = 0)).toString()))
                        .put("favorites", strEntry(JSONArray(listOf("ch1")).toString()))
                        .put("group_order", strEntry(JSONArray(listOf("g1", "g2")).toString())))
                } else {
                    200 to JSONObject().put("revision", 2).put("data", JSONObject()
                        .put("playlists", strEntry(JSONArray().put(source("shared-1", owner = 0)).toString()))
                        .put("favorites", strEntry(JSONArray(listOf("ch1", "ch3")).toString()))
                        .put("group_order", strEntry(JSONArray(listOf("g2", "g1")).toString())))
                }
            },
            onPut = { body ->
                if (body.getInt("baseRevision") == 1) 409 to JSONObject()
                else 200 to JSONObject().put("revision", 3)
            }
        )
        val base = JSONObject()
            .put("playlists", strEntry(JSONArray().put(source("shared-1", owner = 0)).toString()))
            .put("favorites", strEntry(JSONArray(listOf("ch1")).toString()))
            .put("group_order", strEntry(JSONArray(listOf("g1", "g2")).toString()))
        File(temporary.root, "livetv_home_base.json").writeText(base.toString())
        context.getSharedPreferences("livetv_cloud_sync", Context.MODE_PRIVATE).edit()
            .putString("base_user", "user-1")
            .putString("home_base_origin", homeStore.origin)
            .commit()

        prefs.rawStore.edit { p ->
            p[LiveTvPreferences.Keys.playlists] = JSONArray().put(source("shared-1", owner = 0)).toString()
            p[stringPreferencesKey("favorites")] = JSONArray(listOf("ch1", "ch2")).toString()
            p[stringPreferencesKey("group_order")] = JSONArray(listOf("g1", "g2")).toString()
        }

        val cloud = newCloud(homeStore)
        reconcileHome(cloud, "user-1", enable = true)

        val stored = prefs.rawStore.data.first()
        assertEquals(JSONArray(listOf("ch1", "ch3", "ch2")).toString(), stored[stringPreferencesKey("favorites")])
        assertEquals(JSONArray(listOf("g2", "g1")).toString(), stored[stringPreferencesKey("group_order")])
    }

    @Test fun `mid-round local favorite removal survives the accepted PUT and retry`() = runBlocking {
        val putBodies = mutableListOf<JSONObject>()
        var revision = 1
        var saved = JSONObject()
            .put("playlists", strEntry(JSONArray().put(source("shared-1", owner = 0)).toString()))
            .put("favorites", strEntry("[\"ch_remote\"]"))
        val homeStore = fakeHomeStore(
            onGet = { 200 to JSONObject().put("revision", revision).put("data", saved) },
            onPut = { body ->
                putBodies += body
                saved = body.getJSONObject("data")
                if (putBodies.size == 1) {
                    runBlocking {
                        prefs.rawStore.edit { p ->
                            p[stringPreferencesKey("favorites")] = "[\"ch_mid_round\"]"
                        }
                    }
                }
                200 to JSONObject().put("revision", ++revision)
            }
        )

        prefs.rawStore.edit { p ->
            p[LiveTvPreferences.Keys.playlists] = JSONArray().put(source("shared-1", owner = 0)).toString()
            p[stringPreferencesKey("favorites")] = JSONArray(listOf("ch_initial")).toString()
        }

        val cloud = newCloud(homeStore)
        reconcileHome(cloud, "user-1", enable = true)

        assertEquals(listOf(1, 2), putBodies.map { it.getInt("baseRevision") })
        assertEquals("[\"ch_remote\",\"ch_mid_round\"]", saved.getJSONObject("favorites").getString("v"))
        assertEquals("[\"ch_remote\",\"ch_mid_round\"]", prefs.rawStore.data.first()[stringPreferencesKey("favorites")])
    }

    // ---------------------------------------------------------------- helpers

    private suspend fun newCloud(homeStore: HomeSetupStore): LiveTvCloudSync {
        withTimeout(5_000) { homeStore.account.first { it?.id == "user-1" } }
        val drive = LiveTvDriveSync(context, prefs, repository)
        cloudScopes += LiveTvDriveSync::class.java.getDeclaredField("scope").apply { isAccessible = true }.get(drive) as CoroutineScope
        val cloud = LiveTvCloudSync(context, prefs, drive, null, homeStore, repository)
        cloudScopes += LiveTvCloudSync::class.java.getDeclaredField("scope").apply { isAccessible = true }.get(cloud) as CoroutineScope
        return cloud
    }

    private fun fakeHomeStore(
        onGet: (Int) -> Pair<Int, JSONObject>,
        onPut: (JSONObject) -> Pair<Int, JSONObject>
    ): HomeSetupStore {
        val gets = AtomicInteger(0)
        val http = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
            val req = chain.request()
            val (code, json) = if (req.method == "GET") {
                onGet(gets.incrementAndGet())
            } else {
                val buf = Buffer()
                req.body!!.writeTo(buf)
                onPut(JSONObject(buf.readUtf8()))
            }
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("OK")
                .body(json.toString().toResponseBody("application/json".toMediaType()))
                .build()
        }).build().also { clients += it }

        return HomeSetupStore(
            endpoint = "https://home.example.com/functions/v1/iptv-setup-sync/v1/setup".toHttpUrl(),
            publishableKey = "pk-test",
            http = http,
            authState = authState,
            session = { HomeSetupStore.Session("user-1", "home@example.com", "tok-1") },
            device = "FireTV",
            deviceId = { "dev-1" }
        )
    }

    private suspend fun reconcileHome(cloud: LiveTvCloudSync, uid: String, enable: Boolean = false, useSaved: Boolean = false): String {
        return cloud.reconcileHome(uid, enable, useSaved)
    }

    private fun strEntry(v: String) = JSONObject().put("t", "str").put("v", v)
    private fun setEntry(vararg items: String) = JSONObject().put("t", "s").put("v", JSONArray(items.toList()))
    private fun boolEntry(v: Boolean) = JSONObject().put("t", "b").put("v", v)

    private fun source(id: String, owner: Int = 0, stalker: Boolean = false) = JSONObject()
        .put("id", id)
        .put("name", id)
        .put("owner", owner)
        .apply { if (stalker) put("sourceType", "stalker") }

    private fun ids(raw: String): List<String> {
        val arr = JSONArray(raw)
        return (0 until arr.length()).map { arr.getJSONObject(it).getString("id") }
    }
}
