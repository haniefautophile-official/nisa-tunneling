package com.v2ray.ang.service

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import com.v2ray.ang.helper.MessageHelper
import com.v2ray.ang.util.TunnelLog
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import android.annotation.SuppressLint
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Network
import android.net.ProxyInfo
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.StrictMode
import com.v2ray.ang.AppConfig
import com.v2ray.ang.AppConfig.LOOPBACK
import com.v2ray.ang.BuildConfig
import com.v2ray.ang.contracts.ServiceControl
import com.v2ray.ang.contracts.Tun2SocksControl
import com.v2ray.ang.core.CoreServiceManager
import com.v2ray.ang.handler.AppLocaleManager
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.NotificationManager
import com.v2ray.ang.handler.SettingsManager
import com.v2ray.ang.root.RootLanSharing
import com.v2ray.ang.util.LogUtil
import com.v2ray.ang.util.NisaForwardManager
import com.v2ray.ang.util.SlowDnsManager
import com.v2ray.ang.util.SshManager
import com.v2ray.ang.util.Utils
import java.lang.ref.SoftReference
import java.util.concurrent.atomic.AtomicBoolean

@SuppressLint("VpnServicePolicy")
class CoreVpnService : VpnService(), ServiceControl {
    // NISA_START_LATAR: persiapan SlowDNS berjalan di thread latar supaya perintah stop selalu bisa diterima
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var connecting = false

    /** Menerima perintah selama "Menghubungkan", sebelum penerima milik CoreServiceManager terpasang. */
    private val connectingReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (!connecting) return
            when (intent?.getIntExtra("key", 0)) {
                AppConfig.MSG_REGISTER_CLIENT ->
                    MessageHelper.sendMsg2UI(this@CoreVpnService, AppConfig.MSG_STATE_CONNECTING, "")
                AppConfig.MSG_STATE_STOP -> stopAllService()
                AppConfig.MSG_STATE_RESTART -> { // profil diganti saat masih menghubungkan
                    if (isOrderedBroadcast) resultCode = Activity.RESULT_OK
                    beginConnect()
                }
            }
        }
    }
    private lateinit var mInterface: ParcelFileDescriptor
    private var isRunning = false
    private var tun2SocksService: Tun2SocksControl? = null
    private val isStartingLock = AtomicBoolean(false)

    override fun onCreate() {
        super.onCreate()
        LogUtil.i(AppConfig.TAG, "StartCore-VPN: Service created")
        val policy = StrictMode.ThreadPolicy.Builder().permitAll().build()
        StrictMode.setThreadPolicy(policy)
        CoreServiceManager.serviceControl = SoftReference(this)
        ContextCompat.registerReceiver(
            this, connectingReceiver, IntentFilter(AppConfig.BROADCAST_ACTION_SERVICE), Utils.receiverFlags()
        )
    }

    override fun onRevoke() {
        LogUtil.w(AppConfig.TAG, "StartCore-VPN: Permission revoked")
        stopAllService()
    }

    override fun onDestroy() {
        super.onDestroy()
        LogUtil.i(AppConfig.TAG, "StartCore-VPN: Service destroyed")
        cancelConnect()
        try { unregisterReceiver(connectingReceiver) } catch (_: Exception) { }
        try {
            SshManager.stop()
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "StartCore-VPN: Failed to stop SSH", e)
        }
        try {
            SlowDnsManager.stop()
            LogUtil.i(AppConfig.TAG, "StartCore-VPN: SlowDNS stopped")
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "StartCore-VPN: Failed to stop SlowDNS", e)
        }
        try {
            NisaForwardManager.stop()
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "StartCore-VPN: Failed to stop payload/TLS forwarder", e)
        }

        if (isRunning) {
            try {
                if (::mInterface.isInitialized) {
                    mInterface.close()
                    LogUtil.i(AppConfig.TAG, "StartCore-VPN: VPN interface closed in onDestroy")
                }
            } catch (e: Exception) {
                LogUtil.e(AppConfig.TAG, "StartCore-VPN: Failed to close interface in onDestroy", e)
            }
        }
        unlockStart()
        NotificationManager.cancelNotification()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        NotificationManager.ensureForeground()
        val isSystemVpnStart = intent == null || intent.action == SERVICE_INTERFACE
        if (isSystemVpnStart) unlockStart()
        if (!tryLockStart()) {
            LogUtil.w(AppConfig.TAG, "StartCore-VPN: Start already in progress")
            if (connecting) MessageHelper.sendMsg2UI(this, AppConfig.MSG_STATE_CONNECTING, "")
            return START_NOT_STICKY
        }
        LogUtil.i(AppConfig.TAG, "StartCore-VPN: Service command received, systemVpnStart=$isSystemVpnStart")
        if (!setupVpnService()) {
            unlockStart()
            stopSelf()
            return START_NOT_STICKY
        }
        beginConnect()
        return START_STICKY
    }

    private fun beginConnect() {
        val gen = startGen.incrementAndGet()
        connecting = true
        TunnelLog.init(this)
        MessageHelper.sendMsg2UI(this, AppConfig.MSG_STATE_CONNECTING, "")
        startExecutor.execute {
            if (gen != startGen.get()) return@execute
            CoreServiceManager.awaitStopped(5_000L)
            startSlowDnsIfNeeded()
            if (gen != startGen.get()) {
                // Dibatalkan saat persiapan: matikan dnstt yang terlanjur jalan
                SlowDnsManager.stop()
                return@execute
            }
            mainHandler.post {
                if (gen != startGen.get()) return@post
                connecting = false
                startForwardIfNeeded()
                startSshIfNeeded()
                startService()
            }
        }
    }

    private fun cancelConnect() {
        startGen.incrementAndGet()
        connecting = false
    }

    override fun getService(): Service = this

    override fun startService() {
        if (!::mInterface.isInitialized) {
            LogUtil.e(AppConfig.TAG, "StartCore-VPN: Interface not initialized")
            return
        }
        if (!CoreServiceManager.startCoreLoop(mInterface)) {
            LogUtil.e(AppConfig.TAG, "StartCore-VPN: Failed to start core loop")
            stopAllService()
            return
        }
        RootLanSharing.startClientSharing(this)
    }

    override fun stopService() { stopAllService(true) }
    override fun vpnProtect(socket: Int): Boolean = protect(socket)
    override fun setUnderlyingNetworks(networks: Array<Network>?): Boolean = super<VpnService>.setUnderlyingNetworks(networks)
    override fun attachBaseContext(newBase: Context?) {
        val context = newBase?.let(AppLocaleManager::localizedContext)
        super.attachBaseContext(context)
    }

    private fun setupVpnService(): Boolean {
        val prepare = prepare(this)
        if (prepare != null) {
            LogUtil.e(AppConfig.TAG, "StartCore-VPN: Permission not granted")
            return false
        }
        if (configureVpnService() != true) {
            LogUtil.e(AppConfig.TAG, "StartCore-VPN: Configuration failed")
            return false
        }
        runTun2socks()
        return true
    }

    private fun configureVpnService(): Boolean {
        val builder = Builder()
        configureNetworkSettings(builder)
        configurePerAppProxy(builder)
        try {
            if (::mInterface.isInitialized) mInterface.close()
        } catch (e: Exception) {
            LogUtil.w(AppConfig.TAG, "Failed to close old interface", e)
        }
        configurePlatformFeatures(builder)
        try {
            mInterface = builder.establish()!!
            isRunning = true
            return true
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to establish VPN interface", e)
            stopAllService()
        }
        return false
    }

    private fun configureNetworkSettings(builder: Builder) {
        val vpnConfig = SettingsManager.getCurrentVpnInterfaceAddressConfig()
        val bypassLan = SettingsManager.routingRulesetsBypassLan()
        builder.setMtu(SettingsManager.getVpnMtu())
        builder.addAddress(vpnConfig.ipv4Client, 30)
        if (bypassLan) {
            AppConfig.ROUTED_IP_LIST.forEach {
                val addr = it.split('/')
                builder.addRoute(addr[0], addr[1].toInt())
            }
        } else builder.addRoute("0.0.0.0", 0)

        if (MmkvManager.decodeSettingsBool(AppConfig.PREF_IPV6_ENABLED) == true) {
            builder.addAddress(vpnConfig.ipv6Client, 126)
            if (bypassLan) {
                builder.addRoute("2000::", 3)
                builder.addRoute("fc00::", 18)
            } else builder.addRoute("::", 0)
        }
        SettingsManager.getVpnDnsServers().forEach {
            if (Utils.isPureIpAddress(it)) builder.addDnsServer(it)
        }
    }

    private fun configurePlatformFeatures(builder: Builder) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setMetered(false)
            if (MmkvManager.decodeSettingsBool(AppConfig.PREF_APPEND_HTTP_PROXY)) {
                builder.setHttpProxy(ProxyInfo.buildDirectProxy(LOOPBACK, SettingsManager.getHttpPort()))
            }
        }
    }

    private fun configurePerAppProxy(builder: Builder) {
        val selfPackageName = BuildConfig.APPLICATION_ID
        if (MmkvManager.decodeSettingsBool(AppConfig.PREF_PER_APP_PROXY) == false) {
            builder.addDisallowedApplication(selfPackageName)
            return
        }
        val apps = MmkvManager.decodeSettingsStringSet(AppConfig.PREF_PER_APP_PROXY_SET)
        if (apps.isNullOrEmpty()) {
            builder.addDisallowedApplication(selfPackageName)
            return
        }
        val bypassApps = MmkvManager.decodeSettingsBool(AppConfig.PREF_BYPASS_APPS)
        if (bypassApps) apps.add(selfPackageName) else apps.remove(selfPackageName)
        apps.forEach {
            try {
                if (bypassApps) builder.addDisallowedApplication(it)
                else builder.addAllowedApplication(it)
            } catch (e: PackageManager.NameNotFoundException) {
                LogUtil.e(AppConfig.TAG, "StartCore-VPN: Failed to configure app", e)
            }
        }
    }

    private fun runTun2socks() {
        if (SettingsManager.isUsingHevTun()) {
            tun2SocksService = TProxyService(
                context = applicationContext,
                vpnInterface = mInterface,
                isRunningProvider = { isRunning },
                restartCallback = { runTun2socks() }
            )
        } else tun2SocksService = null
        tun2SocksService?.startTun2Socks()
    }

    private fun stopAllService(isForced: Boolean = true) {
        cancelConnect()
        unlockStart()
        isRunning = false
        tun2SocksService?.stopTun2Socks()
        tun2SocksService = null
        RootLanSharing.stopClientSharing(this)
        CoreServiceManager.stopCoreLoop()
        if (isForced) {
            stopSelf()
            try {
                Thread.sleep(100)
            } catch (e: InterruptedException) {
                LogUtil.w(AppConfig.TAG, "StartCore-VPN: Sleep interrupted", e)
            }
            try {
                if (::mInterface.isInitialized) {
                    mInterface.close()
                    LogUtil.i(AppConfig.TAG, "StartCore-VPN: VPN interface closed")
                }
            } catch (e: Exception) {
                LogUtil.e(AppConfig.TAG, "StartCore-VPN: Failed to close interface", e)
            }
        }
    }

    fun tryLockStart(): Boolean {
        LogUtil.w(AppConfig.TAG, "StartCore-VPN: tryLockStart: ${isStartingLock.get()}")
        return isStartingLock.compareAndSet(false, true)
    }

    fun unlockStart() {
        isStartingLock.set(false)
        LogUtil.w(AppConfig.TAG, "StartCore-VPN: unlockStart")
    }

    private companion object {
        // Satu thread bersama: start yang berurutan tidak saling menimpa
        val startExecutor: ExecutorService = Executors.newSingleThreadExecutor()
        val startGen = AtomicInteger()
    }

    private fun startSshIfNeeded() {
        try {
            val id = MmkvManager.getSelectServer()
            if (id.isNullOrEmpty()) return
            val profile = MmkvManager.decodeServerConfig(id) ?: return
            if (profile.configType == com.v2ray.ang.enums.EConfigType.SSH) {
                LogUtil.i(AppConfig.TAG, "StartCore-VPN: Starting SSH helper for ${profile.server}")
                SshManager.start(this, profile)
            }
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "StartCore-VPN: Error in startSshIfNeeded", e)
        }
    }

    /** NISA_FWD_V1: profil VLESS/VMess/Trojan dengan Payload atau TLS menjalankan penerus lokal di depan Xray. */
    private fun startForwardIfNeeded() {
        try {
            val id = MmkvManager.getSelectServer()
            val profile = if (id.isNullOrEmpty()) null else MmkvManager.decodeServerConfig(id)
            if (profile != null && NisaForwardManager.needed(profile)) {
                LogUtil.i(AppConfig.TAG, "StartCore-VPN: Starting payload/TLS forwarder, type=${profile.configType}")
                NisaForwardManager.start(this, profile)
            } else {
                // Profil ini tidak memakainya: pastikan penerus sisa profil sebelumnya tidak masih jalan.
                NisaForwardManager.stop()
            }
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "StartCore-VPN: Error in startForwardIfNeeded", e)
        }
    }

    private fun startSlowDnsIfNeeded() {
        try {
            val currentProfileId = MmkvManager.getSelectServer()
            if (currentProfileId.isNullOrEmpty()) return
            val currentProfile = MmkvManager.decodeServerConfig(currentProfileId)
            if (currentProfile != null && currentProfile.slowDnsEnabled) {
                LogUtil.i(AppConfig.TAG, "StartCore-VPN: Starting SlowDNS for domain ${currentProfile.slowDnsDomain}")
                SlowDnsManager.start(
                    context = this,
                    domain = currentProfile.slowDnsDomain.orEmpty(),
                    pubkey = currentProfile.slowDnsPubkey.orEmpty(),
                    doh = currentProfile.slowDnsDoh.orEmpty(),
                    recordType = currentProfile.slowDnsType.orEmpty()
                )
            } else {
                // Profil ini tidak memakai SlowDNS (misalnya VMess/Trojan biasa): pastikan dnstt
                // sisa profil sebelumnya tidak masih jalan.
                SlowDnsManager.stop()
            }
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "StartCore-VPN: Error in startSlowDnsIfNeeded", e)
        }
    }
}
