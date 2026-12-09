// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine.types

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/** An `inet` or `cidr` value: an IPv4 (4 bytes) or IPv6 (16 bytes) address and the length of its network mask. */
internal class PgInet(val addr: ByteArray, val bits: Int) : Comparable<PgInet> {
    public val isV4: Boolean get() = addr.size == 4
    public val maxBits: Int get() = addr.size * 8
    override fun equals(other: Any?) = other is PgInet && bits == other.bits && addr.contentEquals(other.addr)
    override fun hashCode() = addr.contentHashCode() * 31 + bits

    /** The ordering the server uses: family, then the network part of the shorter mask, then the mask length, then the whole address. */
    override fun compareTo(other: PgInet): Int {
        if (isV4 != other.isV4) return if (isV4) -1 else 1
        val n = minOf(bits, other.bits)
        NetOps.compareBits(addr, other.addr, n).let { if (it != 0) return it }
        if (bits != other.bits) return if (bits < other.bits) -1 else 1
        return NetOps.compareBits(addr, other.addr, maxBits)
    }
}

/** A `macaddr` (6 bytes) or `macaddr8` (8 bytes) value. */
internal class PgMac(val bytes: ByteArray) : Comparable<PgMac> {
    override fun equals(other: Any?) = other is PgMac && bytes.contentEquals(other.bytes)
    override fun hashCode() = bytes.contentHashCode()
    override fun compareTo(other: PgMac): Int = java.util.Arrays.compareUnsigned(bytes, other.bytes)
}

internal object NetOps {
    fun compareBits(a: ByteArray, b: ByteArray, bits: Int): Int {
        val full = bits / 8
        for (i in 0 until full) { val c = (a[i].toInt() and 0xff).compareTo(b[i].toInt() and 0xff); if (c != 0) return c }
        val rem = bits % 8
        if (rem != 0) { val mask = (0xff shl (8 - rem)) and 0xff; val c = (a[full].toInt() and mask).compareTo(b[full].toInt() and mask); if (c != 0) return c }
        return 0
    }

    fun maskBytes(size: Int, bits: Int): ByteArray = ByteArray(size) { i -> val rest = bits - i * 8; (if (rest >= 8) 0xff else if (rest <= 0) 0 else (0xff shl (8 - rest)) and 0xff).toByte() }

    /** The address with every bit beyond the mask cleared. */
    fun network(v: PgInet): PgInet { val m = maskBytes(v.addr.size, v.bits); return PgInet(ByteArray(v.addr.size) { (v.addr[it].toInt() and m[it].toInt()).toByte() }, v.bits) }

    fun hasHostBits(v: PgInet): Boolean { val m = maskBytes(v.addr.size, v.bits); return v.addr.indices.any { (v.addr[it].toInt() and m[it].toInt().inv() and 0xff) != 0 } }

    // ---- text ----

    private fun ipv4(s: String): ByteArray? {
        val parts = s.split('.')
        if (parts.size != 4) return null
        val out = ByteArray(4)
        for ((i, p) in parts.withIndex()) { if (p.isEmpty() || p.length > 3 || !p.all { it.isDigit() }) return null; val n = p.toInt(); if (n > 255) return null; out[i] = n.toByte() }
        return out
    }

    private fun ipv6(s: String): ByteArray? {
        var text = s
        var tail: ByteArray? = null
        val lastColon = text.lastIndexOf(':')
        if (lastColon >= 0 && text.indexOf('.') > lastColon) { tail = ipv4(text.substring(lastColon + 1)) ?: return null; text = text.substring(0, lastColon + 1) + "0:0" }
        val dbl = text.indexOf("::")
        if (dbl >= 0 && text.indexOf("::", dbl + 1) >= 0) return null
        fun groups(x: String): List<Int>? { if (x.isEmpty()) return emptyList(); val r = ArrayList<Int>(); for (g in x.split(':')) { if (g.isEmpty() || g.length > 4 || !g.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) return null; r += g.toInt(16) }; return r }
        val words: List<Int> = if (dbl >= 0) {
            val head = groups(text.substring(0, dbl)) ?: return null; val rest = groups(text.substring(dbl + 2)) ?: return null
            if (head.size + rest.size > 7) return null
            head + List(8 - head.size - rest.size) { 0 } + rest
        } else (groups(text) ?: return null).also { if (it.size != 8) return null }
        val out = ByteArray(16)
        for ((i, w) in words.withIndex()) { out[2 * i] = (w shr 8).toByte(); out[2 * i + 1] = w.toByte() }
        if (tail != null) for (i in 0 until 4) out[12 + i] = tail[i]
        return out
    }

    /** `inet` / `cidr` input, or null for a syntax error. For `cidr` the classful shorthand (`10`, `192.168.1`) is accepted. */
    fun parse(input: String, cidr: Boolean): PgInet? {
        val s = input
        val slash = s.indexOf('/')
        val addrText = if (slash >= 0) s.substring(0, slash) else s
        val maskText = if (slash >= 0) s.substring(slash + 1) else null
        if (maskText != null && (maskText.isEmpty() || !maskText.all { it.isDigit() } || maskText.length > 3)) return null
        val explicit = maskText?.toInt()
        if (addrText.contains(':')) {
            val a = ipv6(addrText) ?: return null
            if (explicit != null && explicit > 128) return null
            return PgInet(a, explicit ?: 128)
        }
        val full = ipv4(addrText)
        if (full != null) { if (explicit != null && explicit > 32) return null; return PgInet(full, explicit ?: 32) }
        if (!cidr) return null
        val parts = addrText.split('.')
        if (parts.size !in 1..3 || parts.any { it.isEmpty() || it.length > 3 || !it.all { c -> c.isDigit() } || it.toInt() > 255 }) return null
        val a = ByteArray(4); for ((i, p) in parts.withIndex()) a[i] = p.toInt().toByte()
        val first = a[0].toInt() and 0xff
        var bits = explicit ?: when { first >= 240 -> 32; first >= 224 -> 8; first >= 192 -> 24; first >= 128 -> 16; else -> 8 }
        if (explicit == null) { if (bits < parts.size * 8) bits = parts.size * 8; if (bits == 8 && first == 224) bits = 4 } else if (explicit > 32) return null
        return PgInet(a, bits)
    }

    private fun formatV6(a: ByteArray): String {
        val w = IntArray(8) { ((a[2 * it].toInt() and 0xff) shl 8) or (a[2 * it + 1].toInt() and 0xff) }
        var bestBase = -1; var bestLen = 0; var curBase = -1; var curLen = 0
        for (i in 0 until 8) {
            if (w[i] == 0) { if (curBase == -1) { curBase = i; curLen = 1 } else curLen++ } else if (curBase != -1) { if (bestBase == -1 || curLen > bestLen) { bestBase = curBase; bestLen = curLen }; curBase = -1 }
        }
        if (curBase != -1 && (bestBase == -1 || curLen > bestLen)) { bestBase = curBase; bestLen = curLen }
        if (bestBase != -1 && bestLen < 2) bestBase = -1
        val sb = StringBuilder()
        var i = 0
        while (i < 8) {
            if (bestBase != -1 && i >= bestBase && i < bestBase + bestLen) { if (i == bestBase) sb.append(':'); i++; continue }
            if (i != 0) sb.append(':')
            if (i == 6 && bestBase == 0 && (bestLen == 6 || (bestLen == 5 && w[5] == 0xffff))) { sb.append(formatV4(a.copyOfRange(12, 16))); break }
            sb.append(Integer.toHexString(w[i])); i++
        }
        if (bestBase != -1 && bestBase + bestLen == 8) sb.append(':')
        return sb.toString()
    }

    private fun formatV4(a: ByteArray) = a.joinToString(".") { (it.toInt() and 0xff).toString() }

    fun address(v: PgInet): String = if (v.isV4) formatV4(v.addr) else formatV6(v.addr)

    /** The output of the type: `inet` leaves a full-length mask out, `cidr` always shows it. */
    fun format(v: PgInet, cidr: Boolean): String = address(v) + (if (cidr || v.bits != v.maxBits) "/${v.bits}" else "")

    /** `network_show`, what a cast to text gives: the mask is always there. */
    fun show(v: PgInet): String = address(v) + "/" + v.bits

    // ---- binary ----

    fun encode(v: PgInet, cidr: Boolean): ByteArray = ByteArrayOutputStream().also { b -> b.write(if (v.isV4) 2 else 3); b.write(v.bits); b.write(if (cidr) 1 else 0); b.write(v.addr.size); b.write(v.addr) }.toByteArray()

    fun decode(bytes: ByteArray): PgInet { val b = ByteBuffer.wrap(bytes); b.get(); val bits = b.get().toInt() and 0xff; b.get(); val n = b.get().toInt() and 0xff; val a = ByteArray(n); b.get(a); return PgInet(a, bits) }

    // ---- mac addresses ----

    fun parseMac(input: String, eight: Boolean): ByteArray? {
        val s = input.trim()
        val hex = Regex("^[0-9a-fA-F]+$")
        val digits: String = when {
            Regex("^([0-9a-fA-F]{2})([:\\-][0-9a-fA-F]{2}){5}$").matches(s) || (eight && Regex("^([0-9a-fA-F]{2})([:\\-][0-9a-fA-F]{2}){7}$").matches(s)) -> s.replace(":", "").replace("-", "")
            Regex("^[0-9a-fA-F]{6}[:\\-][0-9a-fA-F]{6}$").matches(s) -> s.replace(":", "").replace("-", "")
            eight && Regex("^[0-9a-fA-F]{8}[:\\-][0-9a-fA-F]{8}$").matches(s) -> s.replace(":", "").replace("-", "")
            Regex("^[0-9a-fA-F]{4}\\.[0-9a-fA-F]{4}\\.[0-9a-fA-F]{4}$").matches(s) -> s.replace(".", "")
            eight && Regex("^[0-9a-fA-F]{4}\\.[0-9a-fA-F]{4}\\.[0-9a-fA-F]{4}\\.[0-9a-fA-F]{4}$").matches(s) -> s.replace(".", "")
            (s.length == 12 || (eight && s.length == 16)) && hex.matches(s) -> s
            else -> return null
        }
        val raw = ByteArray(digits.length / 2) { digits.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
        if (eight && raw.size == 6) return byteArrayOf(raw[0], raw[1], raw[2], 0xff.toByte(), 0xfe.toByte(), raw[3], raw[4], raw[5])
        return raw
    }

    fun formatMac(b: ByteArray) = b.joinToString(":") { "%02x".format(it.toInt() and 0xff) }
}

private fun badNet(type: String, input: String) = PgException(SqlState.INVALID_TEXT_REPRESENTATION, "invalid input syntax for type $type: \"$input\"")

internal object Inet : PgType(869, "inet", -1) {
    override fun parse(input: String, session: Session): Any = NetOps.parse(input, false) ?: throw badNet("inet", input)
    override fun format(value: Any, session: Session): String = NetOps.format(value as PgInet, false)
    override fun encode(value: Any): ByteArray = NetOps.encode(value as PgInet, false)
    override fun decode(bytes: ByteArray): Any = NetOps.decode(bytes)
}

internal object Cidr : PgType(650, "cidr", -1) {
    override fun parse(input: String, session: Session): Any {
        val v = NetOps.parse(input, true) ?: throw badNet("cidr", input)
        if (NetOps.hasHostBits(v)) throw PgException(SqlState.INVALID_TEXT_REPRESENTATION, "invalid cidr value: \"$input\"").withDetail("Value has bits set to right of mask.")
        return v
    }
    override fun format(value: Any, session: Session): String = NetOps.format(value as PgInet, true)
    override fun encode(value: Any): ByteArray = NetOps.encode(value as PgInet, true)
    override fun decode(bytes: ByteArray): Any = NetOps.decode(bytes)
}

internal object MacAddr : PgType(829, "macaddr", 6) {
    override fun parse(input: String, session: Session): Any = PgMac(NetOps.parseMac(input, false) ?: throw badNet("macaddr", input))
    override fun format(value: Any, session: Session): String = NetOps.formatMac((value as PgMac).bytes)
    override fun encode(value: Any): ByteArray = (value as PgMac).bytes
    override fun decode(bytes: ByteArray): Any = PgMac(bytes)
}

internal object MacAddr8 : PgType(774, "macaddr8", 8) {
    override fun parse(input: String, session: Session): Any = PgMac(NetOps.parseMac(input, true) ?: throw badNet("macaddr8", input))
    override fun format(value: Any, session: Session): String = NetOps.formatMac((value as PgMac).bytes)
    override fun encode(value: Any): ByteArray = (value as PgMac).bytes
    override fun decode(bytes: ByteArray): Any = PgMac(bytes)
}
