package com.example

import android.app.Application
import com.example.data.cloud.XiaomiCloudApi
import com.example.data.cloud.XiaomiQrAuthClient
import com.example.data.vault.TinkVaultStore
import com.example.ui.pip.OverlayPipController
import com.example.updater.AppUpdater

class MiCameraApp : Application() {
    lateinit var vaultStore: TinkVaultStore
        private set
    lateinit var qrAuthClient: XiaomiQrAuthClient
        private set
    lateinit var cloudApi: XiaomiCloudApi
        private set
    lateinit var appUpdater: AppUpdater
        private set
    lateinit var overlayPipController: OverlayPipController
        private set

    override fun onCreate() {
        super.onCreate()
        vaultStore = TinkVaultStore(this)
        qrAuthClient = XiaomiQrAuthClient()
        cloudApi = XiaomiCloudApi()
        appUpdater = AppUpdater(this)
        overlayPipController = OverlayPipController(this)
        // Clean up any stale cached APK downloads on startup.
        appUpdater.pruneCache()
    }
}
