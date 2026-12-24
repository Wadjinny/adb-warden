package com.wadjinny.adbwarden

import android.annotation.SuppressLint
import android.net.ssl.SSLSockets
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.annotation.RequiresApi
import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.math.BigInteger
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPublicKey
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager

/**
 * Minimal adb client for this phone's own adbd. On purpose it can do very little:
 * - it only connects to 127.0.0.1, over the wireless-debugging TLS port;
 * - it only sends the fixed [Command]s, there is no way to pass another one;
 * - its key lives in the Android Keystore and cannot be read out, not even by this app;
 * - it never answers the older AUTH challenge of plain adb (port 5555): another app could sit on that port and pass
 *   the challenge on to adbd to log in with this key. A TLS 1.3 client signature is bound to its own connection.
 */
@RequiresApi(Build.VERSION_CODES.S)
object LocalAdb {
    const val TCP_PORT = 5555

    enum class Command(val service: String) {
        /** adbd restarts and also listens on [TCP_PORT] until the phone restarts. */
        OPEN_TCP("tcpip:$TCP_PORT"),
        CLOSE_TCP("usb:"),
        /** What AdbLock.GRANT_COMMAND does from a computer. */
        GRANT_LOCK("shell:pm grant com.wadjinny.adbwarden android.permission.WRITE_SECURE_SETTINGS"),
    }

    class NotPaired(cause: Throwable? = null) : IOException("Android no longer trusts ADB Warden for wireless debugging", cause)

    private const val ALIAS = "local-adb"
    private const val TIMEOUT_MS = 10_000

    // ------------------------------------------------------------------- key

    private fun keyStore() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    @Synchronized
    private fun key(): Pair<PrivateKey, X509Certificate> {
        val ks = keyStore()
        if (!ks.containsAlias(ALIAS)) {
            KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, "AndroidKeyStore").apply {
                initialize(
                    // Android's TLS pads the signature itself (RSA-PSS) and asks the Keystore for the bare RSA operation,
                    // which counts as an unpadded, non-randomized decryption.
                    KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_DECRYPT)
                        .setKeySize(2048)
                        .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .setRandomizedEncryptionRequired(false)
                        .build()
                )
            }.generateKeyPair()
        }
        return ks.getKey(ALIAS, null) as PrivateKey to ks.getCertificate(ALIAS) as X509Certificate
    }

    fun deleteKey() { runCatching { keyStore().deleteEntry(ALIAS) } }

    /** adb's own public key format (android_pubkey), as found in ~/.android/adbkey.pub. */
    internal fun encodePublicKey(k: RSAPublicKey): ByteArray {
        val word = BigInteger.ONE.shiftLeft(32)
        val n = k.modulus
        val b = ByteBuffer.allocate(4 + 4 + 256 + 256 + 4).order(ByteOrder.LITTLE_ENDIAN)
        fun le(v: BigInteger): ByteArray { val be = v.toByteArray(); return ByteArray(256) { i -> be.getOrElse(be.size - 1 - i) { 0 } } }
        b.putInt(64)
        b.putInt(word.subtract(n.modInverse(word)).toInt())
        b.put(le(n))
        b.put(le(BigInteger.ONE.shiftLeft(4096).mod(n)))
        b.putInt(k.publicExponent.toInt())
        return b.array()
    }

    // ------------------------------------------------------------------- tls

    private fun tls(port: Int, raw: Socket): SSLSocket {
        val (priv, cert) = key()
        val km = object : X509ExtendedKeyManager() {
            override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?) = ALIAS
            override fun chooseEngineClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, engine: SSLEngine?) = ALIAS
            override fun getCertificateChain(alias: String?) = arrayOf(cert)
            override fun getPrivateKey(alias: String?) = priv
            override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?) = arrayOf(ALIAS)
            override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null
            override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?): String? = null
        }
        // adbd uses a throwaway self-signed certificate, so there is nothing to check. This is safe because the socket
        // never leaves the phone and nothing secret is sent: an impostor would only learn a fixed command.
        @SuppressLint("CustomX509TrustManager")
        val tm = object : X509TrustManager {
            @SuppressLint("TrustAllX509TrustManager")
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            @SuppressLint("TrustAllX509TrustManager")
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val ctx = SSLContext.getInstance("TLSv1.3").apply { init(arrayOf(km), arrayOf(tm), null) }
        return (ctx.socketFactory.createSocket(raw, "127.0.0.1", port, true) as SSLSocket).apply {
            enabledProtocols = arrayOf("TLSv1.3")
            startHandshake()
        }
    }

    private fun open(port: Int) = Socket().apply {
        soTimeout = TIMEOUT_MS
        tcpNoDelay = true
        connect(InetSocketAddress(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), port), TIMEOUT_MS)
    }

    // --------------------------------------------------------------- pairing

    /** Register this app's key with adbd, using the code from "Pair device with pairing code". */
    fun pair(port: Int, code: String) {
        require(code.length == 6 && code.all { it.isDigit() })
        val pub = key().second.publicKey as RSAPublicKey
        open(port).use { raw ->
            tls(port, raw).use { s ->
                val material = SSLSockets.exportKeyingMaterial(s, "adb-label\u0000", null, 64)
                    ?: throw IOException("TLS key export is not available")
                val spake = Spake2(true, "adb pair client\u0000".toByteArray(), "adb pair server\u0000".toByteArray(), code.toByteArray() + material)
                val input = DataInputStream(s.inputStream)
                writePacket(s.outputStream, 0, spake.message)
                val shared = spake.process(readPacket(input, 0)) ?: throw IOException("Bad answer from adbd")
                val aes = SecretKeySpec(hkdf(shared, "adb pairing_auth aes-128-gcm key".toByteArray(), 16), "AES")
                // The name Android lists under "Paired devices", which it cuts at the first space.
                val info = ByteArray(8192)
                (Base64.encodeToString(encodePublicKey(pub), Base64.NO_WRAP) + " ADB-Warden@this-phone\u0000").toByteArray().copyInto(info, 1)
                writePacket(s.outputStream, 1, gcm(Cipher.ENCRYPT_MODE, aes, info))
                // adbd hangs up here when the code was wrong; decrypting its answer proves that it knew the code too.
                val answer = try { readPacket(input, 1) } catch (e: IOException) { throw IOException("Wrong pairing code", e) }
                try { gcm(Cipher.DECRYPT_MODE, aes, answer) } catch (e: java.security.GeneralSecurityException) { throw IOException("Wrong pairing code", e) }
            }
        }
    }

    /** Each direction sends one message, so the nonce (a counter) is always zero; the key is new for every pairing. */
    private fun gcm(mode: Int, key: SecretKeySpec, data: ByteArray): ByteArray =
        Cipher.getInstance("AES/GCM/NoPadding").run { init(mode, key, GCMParameterSpec(128, ByteArray(12))); doFinal(data) }

    internal fun hkdf(ikm: ByteArray, info: ByteArray, len: Int): ByteArray {
        fun mac(k: ByteArray, d: ByteArray) = Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(k, "HmacSHA256")); doFinal(d) }
        return mac(mac(ByteArray(32), ikm), info + 1).copyOf(len)
    }

    private fun writePacket(out: OutputStream, type: Int, body: ByteArray) {
        out.write(ByteBuffer.allocate(6 + body.size).put(1).put(type.toByte()).putInt(body.size).put(body).array())
        out.flush()
    }

    private fun readPacket(input: DataInputStream, type: Int): ByteArray {
        val version = input.readUnsignedByte()
        val t = input.readUnsignedByte()
        val len = input.readInt()
        if (version != 1 || t != type || len !in 1..16384) throw IOException("Unexpected answer from adbd")
        return ByteArray(len).also { input.readFully(it) }
    }

    // -------------------------------------------------------------- commands

    private const val CNXN = 0x4e584e43
    private const val STLS = 0x534c5453
    private const val OPEN = 0x4e45504f
    private const val OKAY = 0x59414b4f
    private const val WRTE = 0x45545257
    private const val CLSE = 0x45534c43
    private const val VERSION = 0x01000001
    private const val MAX_DATA = 4096

    private class Packet(val cmd: Int, val arg0: Int, val data: ByteArray)

    private fun send(out: OutputStream, cmd: Int, arg0: Int, arg1: Int, data: ByteArray = ByteArray(0)) {
        val b = ByteBuffer.allocate(24 + data.size).order(ByteOrder.LITTLE_ENDIAN)
        b.putInt(cmd).putInt(arg0).putInt(arg1).putInt(data.size).putInt(data.sumOf { it.toInt() and 0xff }).putInt(cmd.inv()).put(data)
        out.write(b.array())
        out.flush()
    }

    private fun receive(input: DataInputStream): Packet {
        val h = ByteArray(24).also { input.readFully(it) }
        val b = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN)
        val cmd = b.getInt(0)
        val len = b.getInt(12)
        if (b.getInt(20) != cmd.inv() || len !in 0..(1 shl 20)) throw IOException("Unexpected answer from adbd")
        return Packet(cmd, b.getInt(4), ByteArray(len).also { input.readFully(it) })
    }

    /**
     * Log in on the wireless-debugging [port] and run [command]; null only logs in, which keeps the pairing from
     * expiring. Returns the command's output. Throws [NotPaired] when adbd does not accept the key.
     */
    fun run(port: Int, command: Command?): String {
        open(port).use { raw ->
            send(raw.outputStream, CNXN, VERSION, MAX_DATA, "host::\u0000".toByteArray())
            if (receive(DataInputStream(raw.inputStream)).cmd != STLS) throw IOException("adbd did not offer TLS")
            send(raw.outputStream, STLS, 0x01000000, 0)
            return tls(port, raw).use { s ->
                val input = DataInputStream(s.inputStream)
                // TLS 1.3 reports a refused client certificate on the first read, not in the handshake.
                // A connection that merely drops (adbd restarting) says nothing about the pairing.
                val hello = try { receive(input) } catch (e: SSLException) { throw NotPaired(e) }
                if (hello.cmd != CNXN) throw NotPaired()
                if (command == null) "" else exec(input, s.outputStream, command)
            }
        }
    }

    private fun exec(input: DataInputStream, out: OutputStream, command: Command): String {
        val text = StringBuilder()
        send(out, OPEN, 1, 0, (command.service + "\u0000").toByteArray())
        var accepted = false
        while (true) {
            // tcpip: and usb: restart adbd, which may cut the connection before it closes the stream.
            val p = try { receive(input) } catch (e: IOException) { if (accepted) return text.toString() else throw e }
            when (p.cmd) {
                OKAY -> accepted = true
                WRTE -> { text.append(String(p.data)); send(out, OKAY, 1, p.arg0) }
                CLSE -> { if (!accepted) throw IOException("adbd refused the command"); return text.toString() }
            }
        }
    }
}
