package com.music.bitchord.playback

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log

/** Announces Soloist's local Spotify Connect sign-in endpoint over mDNS. */
internal object SoloistZeroConf {
    private const val TAG = "SoloistZeroConf"
    private const val TYPE = "_spotify-connect._tcp"
    private var registration: NsdManager.RegistrationListener? = null

    @Synchronized
    fun announce(context: Context, port: Int, path: String) {
        val manager = context.getSystemService(NsdManager::class.java) ?: return
        withdraw(context)
        val service = NsdServiceInfo().apply {
            serviceName = "BitChord"
            serviceType = TYPE
            setPort(port)
            setAttribute("CPath", path)
            setAttribute("VERSION", "1.0")
            setAttribute("Stack", "SP")
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {
                Log.i(TAG, "Announced BitChord for Spotify Connect on port $port")
            }
            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                Log.e(TAG, "Spotify Connect announcement failed: $errorCode")
            }
            override fun onServiceUnregistered(info: NsdServiceInfo) = Unit
            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "Spotify Connect announcement could not be withdrawn: $errorCode")
            }
        }
        runCatching { manager.registerService(service, NsdManager.PROTOCOL_DNS_SD, listener) }
            .onSuccess { registration = listener }
            .onFailure { Log.e(TAG, "Could not announce Spotify Connect", it) }
    }

    @Synchronized
    fun withdraw(context: Context) {
        val listener = registration ?: return
        registration = null
        val manager = context.getSystemService(NsdManager::class.java) ?: return
        runCatching { manager.unregisterService(listener) }
    }
}
