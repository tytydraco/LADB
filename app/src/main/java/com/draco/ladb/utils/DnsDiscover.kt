package com.draco.ladb.utils

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log
import com.draco.ladb.utils.DnsDiscover.Companion.adbPort
import java.net.Inet4Address
import java.net.NetworkInterface
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

private const val TAG = "DNS"

class DnsDiscover private constructor(
    private val context: Context,
    private val nsdManager: NsdManager
) {
    private var started = false
    private var bestExpirationTime: Long? = null
    private var bestServiceName: String? = null
    private var activeListener: NsdManager.DiscoveryListener? = null
    private val scanGeneration = AtomicInteger(0)

    private var pendingServices: MutableList<NsdServiceInfo> = Collections.synchronizedList(ArrayList())

    companion object {
        @Volatile
        private var instance: DnsDiscover? = null
        @Volatile
        var adbPort: Int? = null
        var pendingResolves = AtomicBoolean(false)
        @Volatile
        var aliveTime: Long? = null

        fun getInstance(context: Context, nsdManager: NsdManager): DnsDiscover {
            return instance ?: synchronized(this) {
                instance ?: DnsDiscover(context, nsdManager).also { instance = it }
            }
        }
    }

    /**
     * Start the scan for the best ADB port to connect to. Only needs to be started once.
     */
    @Synchronized
    fun scanAdbPorts() {
        if (started) {
            Log.w(TAG, "Already started")
            return
        }
        startDiscoveryLocked()
    }

    /**
     * Stop any active mDNS discovery, clear cached port state, and start a fresh scan.
     */
    @Synchronized
    fun restartScan() {
        Log.d(TAG, "Restarting mDNS service discovery...")
        stopDiscoveryLocked()
        startDiscoveryLocked()
    }

    private fun stopDiscoveryLocked() {
        activeListener?.let { listener ->
            try {
                nsdManager.stopServiceDiscovery(listener)
            } catch (e: IllegalArgumentException) {
                Log.w(TAG, "Failed to stop service discovery: ${e.message}")
            }
        }
        activeListener = null
        started = false
    }

    private fun startDiscoveryLocked() {
        val generation = scanGeneration.incrementAndGet()
        adbPort = null
        bestExpirationTime = null
        bestServiceName = null
        pendingServices.clear()
        pendingResolves.set(false)
        started = true
        aliveTime = System.currentTimeMillis()

        val listener = createDiscoveryListener(generation)
        activeListener = listener
        nsdManager.discoverServices(
            "_adb-tls-connect._tcp",
            NsdManager.PROTOCOL_DNS_SD,
            listener
        )
    }

    /**
     * Returns the device's local IP address, or null if an error occurred.
     */
    fun getLocalIpAddress(): String? {
        val connectivityManager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = connectivityManager.activeNetwork ?: return null
        val capabilities = connectivityManager.getNetworkCapabilities(network) ?: return null

        // Ensure it's a valid Wi-Fi connection
        if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {

            try {
                val interfaces = NetworkInterface.getNetworkInterfaces()
                while (interfaces.hasMoreElements()) {
                    val networkInterface = interfaces.nextElement()
                    val addresses = networkInterface.inetAddresses

                    while (addresses.hasMoreElements()) {
                        val inetAddress = addresses.nextElement()
                        if (!inetAddress.isLoopbackAddress && inetAddress is Inet4Address) {
                            return inetAddress.hostAddress
                        }
                    }
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }

        return null
    }

    /**
     * Determines if the service is the most recent to broadcast, and if so, sets it as the [adbPort].
     */
    private fun updateIfNewest(serviceInfo: NsdServiceInfo) {
        val port = serviceInfo.port
        val expirationTime = parseExpirationTime(serviceInfo.toString())
        val serviceName = serviceInfo.serviceName

        Log.d("EXPTIME", "$expirationTime")

        fun getHighestNumberedString(strings: List<String>): String {
            return strings.maxByOrNull {
                """\((\d+)\)""".toRegex().find(it)?.groupValues?.get(1)?.toIntOrNull() ?: -1
            } ?: strings.first() // Fallback to first if all are unnumbered
        }

        fun update() {
            adbPort = port
            bestExpirationTime = expirationTime
            bestServiceName = serviceName
            Log.d(TAG, "Updated best match: $adbPort, $bestServiceName, $bestExpirationTime")
        }

        // If nothing set yet, be the first.
        if (adbPort == null) {
            Log.d(TAG, "ADB port not yet set, updating best match...")
            update()
            return
        }

        // If something already set, but we have new expiration time data...
        if (expirationTime != null) {
            // And if best expiration time is not set yet, update.
            if (bestExpirationTime == null) {
                Log.d(TAG, "Expiration time not yet set, updating best match...")
                update()
                return
            }

            // And if expiration time data is better than the best, update.
            if (expirationTime > bestExpirationTime!!) {
                Log.d(TAG, "Expiration time is better, updating best match...")
                update()
                return
            } else {
                // If worse, don't set.
                return
            }
        }

        // If something already set, but we have new service name data, try to see if
        // the service name is newer.
        // Ex. ADB, ADB (2), ADB (3)
        if (serviceName == getHighestNumberedString(listOf(bestServiceName ?: "", serviceName))) {
            Log.d(TAG, "Service name is newer, updating best match...")
            update()
            return
        }
    }

    /**
     * If expiration time is included in the txtRecord, extract it and convert it to epoch time.
     */
    private fun parseExpirationTime(rawString: String): Long? {
        val regex = """expirationTime: (\S+)""".toRegex()
        val expirationTimeStr = regex.find(rawString)?.groupValues?.get(1)

        val dateFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
        dateFormat.timeZone = TimeZone.getTimeZone("UTC")

        return try {
            dateFormat.parse(expirationTimeStr ?: "")?.time
        } catch (_: Exception) {
            null
        }
    }

    /**
     * When a service is resolved, handle it.
     */
    private fun handleResolvedService(serviceInfo: NsdServiceInfo) {
        Log.d(TAG, "Resolve successful: $serviceInfo")
        Log.d(TAG, "Port: ${serviceInfo.port}")

        val ipAddress = getLocalIpAddress()
        Log.d("IP ADDRESS", ipAddress ?: "N/A")

        val discoveredAddress = serviceInfo.host.hostAddress
        if (ipAddress != null && discoveredAddress != ipAddress) {
            Log.d(TAG, "IP does not match device, but not skipping...")
            //return
        }

        if (serviceInfo.port == 0) {
            Log.d(TAG, "Port is zero, skipping...")
            return
        }

        updateIfNewest(serviceInfo)
    }

    /**
     * When service gets discovered, attempt to resolve it.
     */
    private fun resolveService(service: NsdServiceInfo, generation: Int) {
        if (generation != scanGeneration.get()) return

        // Create new listener.
        val resolveListener = object : NsdManager.ResolveListener {
            override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                Log.e(TAG, "Resolve failed: $errorCode: $serviceInfo")
                if (generation != scanGeneration.get()) return

                when (errorCode) {
                    NsdManager.FAILURE_ALREADY_ACTIVE -> {
                        // Re-run the resolve until it resolves.
                        resolveService(serviceInfo, generation)
                    }
                    else -> {
                        pendingServices.removeAll { it.serviceName == serviceInfo.serviceName }
                        if (pendingServices.isEmpty()) {
                            pendingResolves.set(false)
                        }
                    }
                }
            }

            override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                if (generation != scanGeneration.get()) return
                handleResolvedService(serviceInfo)

                // Remove service after it's been resolved.
                pendingServices.removeAll { it.serviceName == serviceInfo.serviceName }

                // If we're all done, let anyone waiting know.
                if (pendingServices.isEmpty()) {
                    pendingResolves.set(false)
                }

                Log.d(TAG, "Service resolved, pending: ${pendingServices.size}")
            }
        }

        // Resolve service with listener.
        nsdManager.resolveService(service, resolveListener)
    }

    private fun createDiscoveryListener(generation: Int) = object : NsdManager.DiscoveryListener {
        override fun onDiscoveryStarted(regType: String) {
            Log.d(TAG, "Service discovery started (gen=$generation)")
        }

        override fun onServiceFound(service: NsdServiceInfo) {
            if (generation != scanGeneration.get()) return
            Log.d(TAG, "Service discovery: $service")
            Log.d(TAG, "Port: ${service.port}")

            pendingServices.add(service)
            pendingResolves.set(true)
            Log.d(TAG, "Service found, pending: ${pendingServices.size}")

            resolveService(service, generation)
        }

        override fun onServiceLost(service: NsdServiceInfo) {
            if (generation != scanGeneration.get()) return
            Log.e(TAG, "Service lost: $service")
            if (service.serviceName == bestServiceName) {
                adbPort = null
                bestExpirationTime = null
                bestServiceName = null
            }
        }

        override fun onDiscoveryStopped(serviceType: String) {
            Log.i(TAG, "Discovery stopped: $serviceType (gen=$generation)")
        }

        override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
            Log.e(TAG, "Discovery failed: Error code:$errorCode (gen=$generation)")
            try {
                nsdManager.stopServiceDiscovery(this)
            } catch (_: IllegalArgumentException) {
            }
        }

        override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
            Log.e(TAG, "Stop discovery failed: Error code:$errorCode (gen=$generation)")
        }
    }

}