package com.miller.controltv

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import io.github.muntashirakon.adb.AdbPairingRequiredException
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.Certificate
import java.util.Date
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Keys that identify this phone to the TV's ADB (Wireless debugging). */
private class AdbKeys(context: Context) : AbsAdbConnectionManager() {
    private val password = "controltv-adb".toCharArray()
    private val file = File(context.filesDir, "adb.p12")
    private val key: PrivateKey
    private val cert: Certificate

    init {
        setApi(30)
        setTimeout(10, TimeUnit.SECONDS)
        var ks: KeyStore? = null
        if (file.exists()) {
            try {
                val k = KeyStore.getInstance("PKCS12")
                file.inputStream().use { k.load(it, password) }
                if (k.containsAlias("adb")) ks = k
            } catch (_: Exception) {
            }
        }
        if (ks == null) {
            val kpg = KeyPairGenerator.getInstance("RSA")
            kpg.initialize(2048, SecureRandom())
            val kp = kpg.generateKeyPair()
            val name = X500Name("CN=ControlTV")
            val now = System.currentTimeMillis()
            val builder = JcaX509v3CertificateBuilder(
                name, BigInteger.valueOf(now), Date(now - 86_400_000L),
                Date(now + 20L * 365 * 86_400_000L), name, kp.public
            )
            val signer = JcaContentSignerBuilder("SHA256withRSA").build(kp.private)
            val c = JcaX509CertificateConverter().getCertificate(builder.build(signer))
            val k = KeyStore.getInstance("PKCS12")
            k.load(null, null)
            k.setKeyEntry("adb", kp.private, password, arrayOf(c))
            file.outputStream().use { k.store(it, password) }
            ks = k
        }
        key = ks!!.getKey("adb", password) as PrivateKey
        cert = ks.getCertificate("adb")
    }

    override fun getPrivateKey(): PrivateKey = key
    override fun getCertificate(): Certificate = cert
    override fun getDeviceName(): String = "ControlTV"
}

class AdbNotPairedException : Exception("Falta emparejar el modo avanzado")

/**
 * ADB over Wireless debugging. Every method blocks: call them from a background thread.
 */
class TvAdb(private val context: Context) {

    private val keys by lazy { AdbKeys(context) }
    @Volatile private var connectedHost: String? = null

    val isConnected: Boolean get() = connectedHost != null && keys.isConnected

    /** Finds the port of an ADB mDNS service ("adb-tls-pairing" or "adb-tls-connect") on [host]. */
    fun findPort(type: String, host: String, timeoutMs: Long): Int? {
        val nsd = context.getSystemService(Context.NSD_SERVICE) as NsdManager
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val lock = wifi.createMulticastLock("controltv-adb")
        lock.setReferenceCounted(false)
        lock.acquire()
        val found = AtomicInteger(-1)
        val latch = CountDownLatch(1)
        val pending = ArrayDeque<NsdServiceInfo>()
        var resolving = false

        fun resolveNext() {
            val next: NsdServiceInfo
            synchronized(pending) {
                if (resolving || pending.isEmpty()) return
                resolving = true
                next = pending.removeFirst()
            }
            val done = {
                synchronized(pending) { resolving = false }
                resolveNext()
            }
            try {
                @Suppress("DEPRECATION")
                nsd.resolveService(next, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) = done()
                    override fun onServiceResolved(info: NsdServiceInfo) {
                        @Suppress("DEPRECATION")
                        val h = info.host?.hostAddress
                        if (h == host && info.port > 0) {
                            found.set(info.port)
                            latch.countDown()
                        }
                        done()
                    }
                })
            } catch (_: Exception) {
                done()
            }
        }

        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) { latch.countDown() }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onServiceLost(info: NsdServiceInfo) {}
            override fun onServiceFound(info: NsdServiceInfo) {
                synchronized(pending) { pending.addLast(info) }
                resolveNext()
            }
        }
        try {
            nsd.discoverServices("_$type._tcp", NsdManager.PROTOCOL_DNS_SD, listener)
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        } finally {
            try { nsd.stopServiceDiscovery(listener) } catch (_: Exception) {}
            try { lock.release() } catch (_: Exception) {}
        }
        return found.get().takeIf { it > 0 }
    }

    /** Pairs with the code shown on the TV (Wireless debugging → Pair device with pairing code). */
    fun pair(host: String, port: Int, code: String) {
        keys.pair(host, port, code.trim())
    }

    /** Connects to the TV, discovering the current port first (it changes when debugging restarts). */
    fun connect(host: String, lastPort: Int): Int {
        if (isConnected && connectedHost == host) return lastPort
        disconnect()
        val port = findPort("adb-tls-connect", host, 3000) ?: lastPort
        if (port <= 0) throw IllegalStateException("No encontré la depuración inalámbrica del TV. ¿Está activada?")
        try {
            keys.connect(host, port)
        } catch (e: AdbPairingRequiredException) {
            throw AdbNotPairedException()
        }
        if (!keys.isConnected) throw IllegalStateException("El TV no aceptó la conexión")
        connectedHost = host
        return port
    }

    fun disconnect() {
        connectedHost = null
        try { keys.disconnect() } catch (_: Exception) {}
    }

    private fun readAll(destination: String): ByteArray {
        val stream = keys.openStream(destination)
        val out = ByteArrayOutputStream()
        stream.openInputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = try { input.read(buf) } catch (_: Exception) { -1 }
                if (n < 0) break
                out.write(buf, 0, n)
            }
        }
        try { stream.close() } catch (_: Exception) {}
        return out.toByteArray()
    }

    fun shell(command: String): String = String(readAll("shell:$command"), Charsets.UTF_8).trim()

    /** A screenshot of the TV, scaled down for the phone. */
    fun screenshot(): Bitmap? {
        val png = readAll("exec:screencap -p")
        if (png.isEmpty()) return null
        val opts = BitmapFactory.Options()
        opts.inSampleSize = 2
        return BitmapFactory.decodeByteArray(png, 0, png.size, opts)
    }

    // ---- actions

    fun bluetoothOn(): Boolean? = when (shell("settings get global bluetooth_on")) {
        "1" -> true
        "0" -> false
        else -> null
    }

    fun setBluetooth(on: Boolean) {
        val word = if (on) "enable" else "disable"
        shell("cmd bluetooth_manager $word 2>/dev/null || svc bluetooth $word")
    }

    /** Opens any installed app by package name, even ones not from the Play Store. */
    fun launch(pkg: String): Boolean {
        val out = shell("monkey -p $pkg -c android.intent.category.LEANBACK_LAUNCHER 1 2>&1")
        if (!out.contains("No activities found") && !out.contains("aborted")) return true
        val out2 = shell("monkey -p $pkg -c android.intent.category.LAUNCHER 1 2>&1")
        return !out2.contains("No activities found") && !out2.contains("aborted")
    }

    /** Closes apps running in the background on the TV. */
    fun freeMemory() {
        shell("am kill-all")
    }
}
