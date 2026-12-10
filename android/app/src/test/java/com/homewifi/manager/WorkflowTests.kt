package com.homewifi.manager

import java.io.IOException
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.After
import org.junit.Before
import retrofit2.HttpException
import retrofit2.Response
import okhttp3.ResponseBody.Companion.toResponseBody

private class TestConfig : ConnectionSettings {
    override var url = "https://test.invalid/"
    override var token = "x".repeat(32)
    override var theme = "system"
    override var notifications = false
    override var cursor = -1L
    override var dynamicColors = false
    override fun save(address: String, token: String) { this.url = address; this.token = token }
    override fun clear() { token = "" }
}
private class MemoryDao : DeviceDao {
    val rows = MutableStateFlow<List<CachedDevice>>(emptyList())
    override fun observe() = rows
    override suspend fun clear() { rows.value = emptyList() }
    override suspend fun insert(devices: List<CachedDevice>) { rows.value = devices }
}
private class TestApi : WifiApi {
    var connectionStatus = ConnectionHealth(state = "healthy", stale = false)
    var domainExceptions = DomainExceptions()
    var lastChange: AccessChange? = null
    override suspend fun connection() = connectionStatus
    override suspend fun checkConnection() = connectionStatus
    override suspend fun speedTest(body: RouterRelease) = SpeedTestResult(state = "running")
    override suspend fun protection(body: ProtectionChange) = AdGuardStatus(configured = true, online = true, protection_enabled = body.enabled)
    override suspend fun refreshFilters(body: RouterRelease) = FilterRefresh(updated = 1)
    override suspend fun exceptions() = domainExceptions
    override suspend fun exception(body: DomainException): DomainExceptions {
        domainExceptions = DomainExceptions(if(body.allowed) domainExceptions.domains + body.domain else domainExceptions.domains - body.domain)
        return domainExceptions
    }
    var paused = false
    var syncCalls = 0
    override suspend fun releaseRouterAccess(body: RouterRelease): RouterAccessStatus { paused = true; return RouterAccessStatus(router_access_paused = true, router_logout_verified = true) }
    override suspend fun resumeRouterAccess(): RouterAccessStatus { paused = false; return RouterAccessStatus() }
    override suspend fun adguard() = AdGuardStatus()
    var pairingCode = "K7QM2XPA"
    var lastPairCode: String? = null
    override suspend fun pair(body: PairRequest): PairResponse {
        lastPairCode = body.code
        if (body.code != pairingCode) throw HttpException(Response.error<Any>(401, "".toResponseBody()))
        return PairResponse("p".repeat(40))
    }
    var radioState = RadioSettings(standard = "11n", channel = 11, writes_enabled = true)
    var lastRadioChange: RadioChange? = null
    override suspend fun radio() = radioState
    override suspend fun radio(change: RadioChange): RadioSettings { lastRadioChange = change; radioState = radioState.copy(standard = change.standard ?: radioState.standard, channel = change.channel ?: radioState.channel, bandwidth = change.bandwidth ?: radioState.bandwidth); return radioState }
    var devices = listOf(Device("02:00:00:00:00:02", hostname = "Example", online = true))
    var failure: Exception? = null
    var accessCalls = 0
    override suspend fun dashboard(): Dashboard { failure?.let { throw it }; return Dashboard(router_online = true, total = devices.size, connected = devices.size, stale = false) }
    override suspend fun devices() = devices
    override suspend fun settings() = Preferences(writes_enabled = !paused, router_access_paused = paused, router_logout_verified = paused)
    override suspend fun settings(settings: Preferences) = settings
    override suspend fun sync(): Dashboard { syncCalls++; return dashboard() }
    override suspend fun events(mac: String?, before: Long?, after: Long?, limit: Int) = emptyList<Event>()
    override suspend fun schedules(mac: String?) = emptyList<Schedule>()
    override suspend fun schedule(draft: ScheduleDraft): Schedule = error("Not used")
    override suspend fun cancel(id: Int) = mapOf("cancelled" to true)
    override suspend fun patch(mac: String, patch: DevicePatch): Device { devices = devices.map { if(it.mac == mac) it.copy(alias = patch.alias ?: it.alias) else it }; return devices.first { it.mac == mac } }
    override suspend fun access(mac: String, change: AccessChange): Device {
        failure?.let { throw it }
        lastChange = change
        accessCalls++
        devices = devices.map { if(it.mac == mac) it.copy(blocked = change.blocked) else it }
        return devices.first { it.mac == mac }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class WorkflowTests {
    private val dispatcher = StandardTestDispatcher()
    @Before fun setup() { Dispatchers.setMain(dispatcher) }
    @After fun teardown() { Dispatchers.resetMain() }

    @Test fun repositoryPersistsRealResponsesAndKeepsCacheOnFailure() = runTest(dispatcher) {
        val api = TestApi(); val dao = MemoryDao(); val repo = Repository(object : ApiSource { override fun create() = api }, dao)
        repo.load()
        assertEquals("Example", repo.decode(dao.rows.value).single().name)
        api.failure = IOException("offline")
        runCatching { repo.load() }
        assertEquals(1, dao.rows.value.size)
        repo.clearCache()
        assertTrue(dao.rows.value.isEmpty())
    }

    @Test fun viewModelLoadsAndVerifiesManagementBeforeShowingSuccess() = runTest(dispatcher) {
        val api = TestApi(); val dao = MemoryDao(); val repo = Repository(object : ApiSource { override fun create() = api }, dao)
        val vm = WifiViewModel(repo, TestConfig())
        runCurrent()
        assertFalse(vm.state.value.loading)
        assertEquals(1, vm.state.value.devices.size)
        vm.access(vm.state.value.devices.single()); runCurrent()
        assertEquals(1, api.accessCalls)
        assertTrue(vm.state.value.devices.single().blocked)
        assertEquals("Router restriction state verified", vm.state.value.message)
        api.failure = HttpException(Response.error<Any>(502, "".toResponseBody()))
        vm.access(vm.state.value.devices.single()); runCurrent()
        assertNull(vm.state.value.message)
        assertTrue(vm.state.value.error!!.contains("verify"))
        vm.viewModelScope.cancel()
    }

    @Test fun releasingRouterAccessSurvivesRefreshAndResumesExplicitly() = runTest(dispatcher) {
        val api = TestApi(); val repo = Repository(object : ApiSource { override fun create() = api }, MemoryDao())
        val vm = WifiViewModel(repo, TestConfig()); runCurrent()
        vm.routerAccess(true); runCurrent()
        assertTrue(vm.state.value.settings.router_access_paused)
        assertTrue(vm.state.value.settings.router_logout_verified)
        assertFalse(vm.state.value.settings.writes_enabled)
        assertEquals("Server logged out. Router access released.", vm.state.value.message)
        vm.refresh(true); runCurrent()
        assertEquals(0, api.syncCalls)
        assertTrue(vm.state.value.settings.router_access_paused)
        vm.routerAccess(false); runCurrent()
        assertFalse(vm.state.value.settings.router_access_paused)
        assertTrue(vm.state.value.settings.writes_enabled)
        assertEquals("Router access resumed", vm.state.value.message)
        vm.viewModelScope.cancel()
    }

    @Test fun timedBlockAndServerControlsSendExpectedRequests() = runTest(dispatcher) {
        val api = TestApi(); val repo = Repository(object : ApiSource { override fun create() = api }, MemoryDao())
        val vm = WifiViewModel(repo, TestConfig()); runCurrent()
        vm.access(vm.state.value.devices.single(), 15); runCurrent()
        assertEquals(15, api.lastChange!!.minutes)
        assertTrue(api.lastChange!!.confirmed)
        vm.connection(); runCurrent()
        assertEquals("healthy", vm.state.value.connection.state)
        vm.speedTest(); runCurrent()
        assertEquals("running", vm.state.value.connection.speed_test.state)
        vm.exception("example.com", true); runCurrent()
        assertEquals(listOf("example.com"), vm.state.value.exceptions)
        vm.exception("example.com", false); runCurrent()
        assertTrue(vm.state.value.exceptions.isEmpty())
        vm.refreshFilters(); runCurrent()
        assertEquals("Filter refresh complete · 1 lists updated", vm.state.value.message)
        vm.viewModelScope.cancel()
    }

    @Test fun pairingSavesTheTokenFromTheServer() = runTest(dispatcher) {
        val api = TestApi(); val config = TestConfig().apply { token = "" }
        val repo = Repository(object : ApiSource { override fun create() = api }, MemoryDao())
        val vm = WifiViewModel(repo, config); runCurrent()
        vm.pair("https://home.example.ts.net:8443", "zzzz-zzzz"); runCurrent()
        assertTrue(vm.state.value.error!!.contains("wrong, expired or already used"))
        assertEquals("", config.token)
        vm.pair("http://home.example", "k7qm-2xpa"); runCurrent()
        assertEquals("Enter an HTTPS backend address", vm.state.value.error)
        vm.pair("https://home.example.ts.net:8443", "k7qm-2xpa"); runCurrent()
        assertEquals("K7QM2XPA", api.lastPairCode)
        assertEquals("p".repeat(40), config.token)
        assertEquals("https://home.example.ts.net:8443/", config.url)
        assertEquals("Paired with your server", vm.state.value.message)
        vm.viewModelScope.cancel()
    }

    @Test fun wifiRadioChangeIsConfirmedAndShownFromRouterReply() = runTest(dispatcher) {
        val api = TestApi(); val repo = Repository(object : ApiSource { override fun create() = api }, MemoryDao())
        val vm = WifiViewModel(repo, TestConfig()); runCurrent()
        vm.loadRadio(); runCurrent()
        assertEquals("11n", vm.state.value.radio!!.standard)
        vm.setRadio("11bgn", 6); runCurrent()
        assertTrue(api.lastRadioChange!!.confirmed)
        assertEquals("11bgn", vm.state.value.radio!!.standard)
        assertEquals(6, vm.state.value.radio!!.channel)
        assertEquals(null, api.lastRadioChange!!.bandwidth)
        vm.setRadio(null, null, "40"); runCurrent()
        assertEquals("40", api.lastRadioChange!!.bandwidth)
        assertEquals("40", vm.state.value.radio!!.bandwidth)
        vm.viewModelScope.cancel()
    }

    @Test fun authenticationFailureAndOfflineCacheAreVisible() = runTest(dispatcher) {
        val api = TestApi(); val dao = MemoryDao(); val repo = Repository(object : ApiSource { override fun create() = api }, dao)
        repo.load()
        api.failure = HttpException(Response.error<Any>(401, "".toResponseBody()))
        val vm = WifiViewModel(repo, TestConfig()); runCurrent()
        assertFalse(vm.state.value.authenticated)
        assertTrue(vm.state.value.cached)
        assertEquals(1, vm.state.value.devices.size)
        assertTrue(vm.state.value.error!!.contains("token"))
        vm.viewModelScope.cancel()
    }
}
