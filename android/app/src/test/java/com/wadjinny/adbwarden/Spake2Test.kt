package com.wadjinny.adbwarden

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import java.math.BigInteger

class Spake2Test {
    private val client = "adb pair client\u0000".toByteArray()
    private val server = "adb pair server\u0000".toByteArray()

    private fun exchange(a: String, b: String): Pair<ByteArray, ByteArray> {
        val alice = Spake2(true, client, server, a.toByteArray())
        val bob = Spake2(false, server, client, b.toByteArray())
        return alice.process(bob.message)!! to bob.process(alice.message)!!
    }

    @Test fun sameCodeGivesSameKey() = repeat(5) {
        val (x, y) = exchange("123456", "123456")
        assertEquals(64, x.size)
        assertArrayEquals(x, y)
    }

    @Test fun wrongCodeGivesAnotherKey() {
        val (x, y) = exchange("123456", "123457")
        assertFalse(x.contentEquals(y))
    }

    /** x coordinates from the comment in BoringSSL's spake25519. */
    @Test fun maskPointsMatchBoringSsl() {
        assertEquals(BigInteger("31406539342727633121250288103050113562375374900226415211311216773867585644232"), Spake2.M.x)
        assertEquals(BigInteger("49918732221787544735331783592030787422991506689877079631459872391322455579424"), Spake2.N.x)
    }

    @Test fun groupOrder() {
        assertArrayEquals(Spake2.encode(Spake2.B), Spake2.encode(Spake2.mul(Spake2.L.add(BigInteger.ONE), Spake2.B)))
    }

    @Test fun rejectsBadMessages() {
        val alice = Spake2(true, client, server, "123456".toByteArray())
        assertNull(alice.process(ByteArray(31)))
        // y = 2 is not on the curve.
        assertNull(alice.process(ByteArray(32).also { it[0] = 2 }))
    }
}
