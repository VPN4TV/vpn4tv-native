/*******************************************************************************
 *                                                                             *
 *  Copyright (C) 2019 by Max Lv <max.c.lv@gmail.com>                          *
 *  Copyright (C) 2019 by Mygod Studio <contact-shadowsocks-android@mygod.be>  *
 *                                                                             *
 *  This program is free software: you can redistribute it and/or modify       *
 *  it under the terms of the GNU General Public License as published by       *
 *  the Free Software Foundation, either version 3 of the License, or          *
 *  (at your option) any later version.                                        *
 *                                                                             *
 *  This program is distributed in the hope that it will be useful,            *
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of             *
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the              *
 *  GNU General Public License for more details.                               *
 *                                                                             *
 *  You should have received a copy of the GNU General Public License          *
 *  along with this program. If not, see <http://www.gnu.org/licenses/>.       *
 *                                                                             *
 *******************************************************************************/

package com.vpn4tv.app.bg

import android.annotation.TargetApi
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import com.vpn4tv.app.Application
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.ObsoleteCoroutinesApi
import kotlinx.coroutines.channels.actor
import kotlinx.coroutines.runBlocking

object DefaultNetworkListener {
    private sealed class NetworkMessage {
        class Start(val key: Any, val listener: (Network?) -> Unit) : NetworkMessage()

        class Get : NetworkMessage() {
            val response = CompletableDeferred<Network>()
        }

        class Stop(val key: Any) : NetworkMessage()

        class Put(val network: Network) : NetworkMessage()

        class Update(val network: Network) : NetworkMessage()

        class Lost(val network: Network) : NetworkMessage()
    }

    @OptIn(DelicateCoroutinesApi::class, ObsoleteCoroutinesApi::class)
    private val networkActor =
        GlobalScope.actor<NetworkMessage>(Dispatchers.Unconfined) {
            val listeners = mutableMapOf<Any, (Network?) -> Unit>()
            var network: Network? = null
            val pendingRequests = arrayListOf<NetworkMessage.Get>()
            for (message in channel) {
                when (message) {
                    is NetworkMessage.Start -> {
                        if (listeners.isEmpty()) register()
                        listeners[message.key] = message.listener
                        if (network != null) message.listener(network)
                    }

                    is NetworkMessage.Get -> {
                        check(listeners.isNotEmpty()) { "Getting network without any listeners is not supported" }
                        if (network == null) {
                            pendingRequests += message
                        } else {
                            message.response.complete(
                                network,
                            )
                        }
                    }

                    is NetworkMessage.Stop ->
                        if (listeners.isNotEmpty() &&
                            // was not empty
                            listeners.remove(message.key) != null &&
                            listeners.isEmpty()
                        ) {
                            network = null
                            unregister()
                        }

                    is NetworkMessage.Put -> {
                        network = message.network
                        pendingRequests.forEach { it.response.complete(message.network) }
                        pendingRequests.clear()
                        listeners.values.forEach { it(network) }
                    }

                    is NetworkMessage.Update ->
                        if (network == message.network) {
                            listeners.values.forEach {
                                it(
                                    network,
                                )
                            }
                        }

                    is NetworkMessage.Lost ->
                        if (network == message.network) {
                            network = null
                            listeners.values.forEach { it(null) }
                        }
                }
            }
        }

    suspend fun start(key: Any, listener: (Network?) -> Unit) = networkActor.send(
        NetworkMessage.Start(
            key,
            listener,
        ),
    )

    suspend fun get(): Network = if (fallback) {
        @TargetApi(23)
        Application.connectivity.activeNetwork
            ?: error("missing default network") // failed to listen, return current if available
    } else {
        NetworkMessage.Get().run {
            networkActor.send(this)
            response.await()
        }
    }

    suspend fun stop(key: Any) = networkActor.send(NetworkMessage.Stop(key))

    // NB: this runs in ConnectivityThread, and this behavior cannot be changed until API 26
    private object Callback : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = runBlocking {
            networkActor.send(
                NetworkMessage.Put(
                    network,
                ),
            )
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            // it's a good idea to refresh capabilities
            runBlocking { networkActor.send(NetworkMessage.Update(network)) }
        }

        override fun onLost(network: Network) = runBlocking {
            networkActor.send(
                NetworkMessage.Lost(
                    network,
                ),
            )
        }
    }

    private var fallback = false
    private val request =
        NetworkRequest.Builder().apply {
            addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
            if (Build.VERSION.SDK_INT == 23) { // workarounds for OEM bugs
                removeCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                removeCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)
            }
        }.build()

    /**
     * The callbacks' own thread. They tell the core of a change ([DefaultNetworkMonitor]): it waits for the network's
     * interface to appear, up to a second, and the core reads every interface through Java before it answers. On the
     * main thread, where they ran until 5.8.9, that was «not responding» on TVs whose Wi-Fi came and went (crash
     * groups b7a0cd3f30, 4a45d6f5ea, 113081806b, f9dcc0aecd). Android 7 has always called them on a thread of its own.
     */
    private val handler by lazy { Handler(HandlerThread("network-callbacks").apply { start() }.looper) }

    /**
     * Unfortunately registerDefaultNetworkCallback is going to return VPN interface since Android P DP1:
     * https://android.googlesource.com/platform/frameworks/base/+/dda156ab0c5d66ad82bdcf76cda07cbc0a9c8a2e
     *
     * This makes doing a requestNetwork with REQUEST necessary so that we don't get ALL possible networks that
     * satisfies default network capabilities but only THE default network. Unfortunately, we need to have
     * android.permission.CHANGE_NETWORK_STATE to be able to call requestNetwork.
     *
     * Source: https://android.googlesource.com/platform/frameworks/base/+/2df4c7d/services/core/java/com/android/server/ConnectivityService.java#887
     */
    private fun register() {
        // Multi-user Android TVs (Haier MatrixTV DVB, similar firmwares) reject
        // ConnectivityManager calls with SecurityException "Package android
        // does not belong to <uid>" when the app is installed under user 0
        // but runs under user 10+. Fall back to broadcast-based monitoring
        // (fallback = true) so VPN still starts; we just lose default-network
        // change notifications on those devices.
        try {
            when (Build.VERSION.SDK_INT) {
                // REQUEST, not LISTEN, on Android 12+ too since 5.8.0 (58006). A TV
                // (SDMC DV8235, MTS firmware, Android 12) took its cable down within
                // a second of the tun coming up, while nothing asked for the cable
                // network but the system (report TWLDPG); the old v2rayNG-based app
                // held such a request, plus the network as the tunnel's base
                // (VPNService.applyBase), and worked there over the cable.
                in 28..Int.MAX_VALUE ->
                    @TargetApi(28)
                    { // we want REQUEST here instead of LISTEN
                        Application.connectivity.requestNetwork(request, Callback, handler)
                    }

                in 26 until 28 ->
                    @TargetApi(26)
                    {
                        Application.connectivity.registerDefaultNetworkCallback(Callback, handler)
                    }

                in 24 until 26 ->
                    @TargetApi(24)
                    {
                        Application.connectivity.registerDefaultNetworkCallback(Callback)
                    }

                else -> {
                    fallback = false
                    Application.connectivity.requestNetwork(request, Callback)
                }
            }
        } catch (e: SecurityException) {
            android.util.Log.w("DefaultNetworkListener", "ConnectivityManager SecurityException, falling back to broadcasts: ${e.message}")
            fallback = true
        } catch (e: RuntimeException) {
            // Known bug on API 23: https://stackoverflow.com/a/33509180/2245107
            android.util.Log.w("DefaultNetworkListener", "ConnectivityManager RuntimeException, falling back to broadcasts: ${e.message}")
            fallback = true
        }
    }

    private fun unregister() {
        runCatching {
            Application.connectivity.unregisterNetworkCallback(Callback)
        }
    }
}
