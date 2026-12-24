package com.wadjinny.adbwarden

import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * SPAKE2 over edwards25519 exactly as BoringSSL does it (crypto/curve25519/spake25519), which is what adbd uses to
 * check a wireless-debugging pairing code. Not constant time: it only runs once per code, over loopback, and a code
 * is worthless after that attempt.
 */
class Spake2(private val alice: Boolean, private val myName: ByteArray, private val theirName: ByteArray, password: ByteArray, rng: SecureRandom = SecureRandom()) {
    private val passwordHash = sha512(password)
    private val passwordScalar: BigInteger
    private val privateKey: BigInteger
    /** Message for the other side. */
    val message: ByteArray

    init {
        // A multiple of eight clears the cofactor.
        privateKey = fromLe(ByteArray(64).also { rng.nextBytes(it) }).mod(L).shiftLeft(3)
        // BoringSSL adds multiples of the group order until the low three bits are zero.
        var w = fromLe(passwordHash).mod(L)
        for (bit in 0..2) if (w.testBit(bit)) w = w.add(L.shiftLeft(bit))
        passwordScalar = w
        message = encode(add(mul(privateKey, B), mul(passwordScalar, if (alice) M else N)))
    }

    /** The 64-byte shared key, or null if [theirs] is not a valid point. A wrong password gives a different key. */
    fun process(theirs: ByteArray): ByteArray? {
        if (theirs.size != 32) return null
        val q = decode(theirs) ?: return null
        val shared = encode(mul(privateKey, add(q, negate(mul(passwordScalar, if (alice) N else M)))))
        val out = ByteArrayOutputStream()
        fun put(b: ByteArray) {
            out.write(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(b.size.toLong()).array())
            out.write(b)
        }
        if (alice) { put(myName); put(theirName); put(message); put(theirs) } else { put(theirName); put(myName); put(theirs); put(message) }
        put(shared)
        put(passwordHash)
        return sha512(out.toByteArray())
    }

    /** Extended coordinates: x = X/Z, y = Y/Z, T = XY/Z. */
    internal class Point(val x: BigInteger, val y: BigInteger, val z: BigInteger, val t: BigInteger)

    internal companion object {
        private val ONE = BigInteger.ONE
        private val TWO = BigInteger.valueOf(2)
        val P: BigInteger = ONE.shiftLeft(255).subtract(BigInteger.valueOf(19))
        /** Order of the prime-order subgroup. */
        val L: BigInteger = ONE.shiftLeft(252).add(BigInteger("27742317777372353535851937790883648493"))
        private val D = BigInteger.valueOf(-121665).multiply(BigInteger.valueOf(121666).modInverse(P)).mod(P)
        private val SQRT_M1 = TWO.modPow(P.subtract(ONE).shiftRight(2), P)
        private val IDENTITY = Point(BigInteger.ZERO, ONE, ONE, BigInteger.ZERO)
        val B = decode(hex("5866666666666666666666666666666666666666666666666666666666666666"))!!
        val M = decode(hex("5ada7e4bf6ddd9adb6626d32131c6b5c51a1e347a3478f53cfcf441b88eed12e"))!!
        val N = decode(hex("10e3df0ae37d8e7a99b5fe74b44672103dbddcbd06af680d71329a11693bc778"))!!

        fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        fun sha512(b: ByteArray): ByteArray = MessageDigest.getInstance("SHA-512").digest(b)
        fun fromLe(b: ByteArray) = BigInteger(1, b.reversedArray())

        fun add(p: Point, q: Point): Point {
            val a = p.y.subtract(p.x).multiply(q.y.subtract(q.x)).mod(P)
            val b = p.y.add(p.x).multiply(q.y.add(q.x)).mod(P)
            val c = TWO.multiply(D).multiply(p.t).mod(P).multiply(q.t).mod(P)
            val d = TWO.multiply(p.z).multiply(q.z).mod(P)
            val e = b.subtract(a)
            val f = d.subtract(c)
            val g = d.add(c)
            val h = b.add(a)
            return Point(e.multiply(f).mod(P), g.multiply(h).mod(P), f.multiply(g).mod(P), e.multiply(h).mod(P))
        }

        fun negate(p: Point) = Point(p.x.negate().mod(P), p.y, p.z, p.t.negate().mod(P))

        fun mul(k: BigInteger, p: Point): Point {
            var r = IDENTITY
            for (i in k.bitLength() - 1 downTo 0) {
                r = add(r, r)
                if (k.testBit(i)) r = add(r, p)
            }
            return r
        }

        fun encode(p: Point): ByteArray {
            val zi = p.z.modInverse(P)
            val x = p.x.multiply(zi).mod(P)
            var y = p.y.multiply(zi).mod(P)
            if (x.testBit(0)) y = y.setBit(255)
            val be = y.toByteArray()
            return ByteArray(32) { i -> be.getOrElse(be.size - 1 - i) { 0 } }
        }

        fun decode(b: ByteArray): Point? {
            val v = fromLe(b)
            val y = v.clearBit(255).mod(P)
            val y2 = y.multiply(y).mod(P)
            val x2 = y2.subtract(ONE).multiply(D.multiply(y2).add(ONE).modInverse(P)).mod(P)
            var x = x2.modPow(P.add(BigInteger.valueOf(3)).shiftRight(3), P)
            if (x.multiply(x).mod(P) != x2) x = x.multiply(SQRT_M1).mod(P)
            if (x.multiply(x).mod(P) != x2) return null
            if (x.testBit(0) != v.testBit(255)) x = x.negate().mod(P)
            return Point(x, y, ONE, x.multiply(y).mod(P))
        }
    }
}
