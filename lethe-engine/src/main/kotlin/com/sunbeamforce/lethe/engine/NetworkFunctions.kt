// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.*
import java.math.BigInteger

/** Operators and functions of `inet`, `cidr`, `macaddr` and `macaddr8`. */
internal object NetworkFunctions {
    private fun isNet(t: PgType) = t === Inet || t === Cidr
    private fun isMac(t: PgType) = t === MacAddr || t === MacAddr8

    private fun noFn(name: String, args: List<Bound>): Nothing =
        throw PgException(SqlState.UNDEFINED_FUNCTION, "function $name(${args.joinToString(", ") { TypeSupport.display(it.type) }}) does not exist")

    private fun prefixEquals(a: PgInet, b: PgInet, bits: Int) = NetOps.compareBits(a.addr, b.addr, bits) == 0

    private fun toBig(a: ByteArray) = BigInteger(1, a)
    private fun fromBig(v: BigInteger, size: Int): ByteArray? {
        if (v.signum() < 0 || v.bitLength() > size * 8) return null
        val raw = v.toByteArray(); val out = ByteArray(size)
        val n = minOf(raw.size, size); System.arraycopy(raw, raw.size - n, out, size - n, n)
        return out
    }

    private fun outOfRange(): Nothing = throw PgException(SqlState.NUMERIC_VALUE_OUT_OF_RANGE, "result is out of range")

    private fun bitwise(op: String, x: PgInet, y: PgInet): PgInet {
        if (x.addr.size != y.addr.size) throw PgException("22023", "cannot ${if (op == "&") "AND" else "OR"} inet values of different sizes")
        return PgInet(ByteArray(x.addr.size) { (if (op == "&") x.addr[it].toInt() and y.addr[it].toInt() else x.addr[it].toInt() or y.addr[it].toInt()).toByte() }, maxOf(x.bits, y.bits))
    }

    /** Operators with a network or MAC operand; null when this is not one of them. */
    fun binary(a: Analyzer, op: String, l0: Bound, r0: Bound): Bound? {
        val netL = isNet(l0.type); val netR = isNet(r0.type); val macL = isMac(l0.type); val macR = isMac(r0.type)
        if (!netL && !netR && !macL && !macR) return null
        fun no(): Nothing = throw PgException(SqlState.UNDEFINED_FUNCTION, "operator does not exist: ${TypeSupport.display(l0.type)} $op ${TypeSupport.display(r0.type)}")
        if (macL || macR) {
            if (op != "&" && op != "|") return null
            val t = if (macL) l0.type else r0.type
            val l = if (l0.type === UnknownType || l0.type === t) a.coerce(l0, t) else no(); val r = if (r0.type === UnknownType || r0.type === t) a.coerce(r0, t) else no()
            return BCall(t, listOf(l, r), true, op) { v, _ ->
                val x = (v[0] as PgMac).bytes; val y = (v[1] as PgMac).bytes
                PgMac(ByteArray(x.size) { (if (op == "&") x[it].toInt() and y[it].toInt() else x[it].toInt() or y[it].toInt()).toByte() })
            }
        }
        when (op) {
            "<<", "<<=", ">>", ">>=", "&&", "&", "|" -> {
                val l = if (netL) a.coerce(l0, Inet) else if (l0.type === UnknownType) a.coerce(l0, Inet) else no()
                val r = if (netR) a.coerce(r0, Inet) else if (r0.type === UnknownType) a.coerce(r0, Inet) else no()
                return BCall(if (op == "&" || op == "|") Inet else Bool, listOf(l, r), true, op) { v, _ ->
                    val x = v[0] as PgInet; val y = v[1] as PgInet
                    when (op) {
                        "&", "|" -> bitwise(op, x, y)
                        "&&" -> x.isV4 == y.isV4 && prefixEquals(x, y, minOf(x.bits, y.bits))
                        "<<" -> x.isV4 == y.isV4 && x.bits > y.bits && prefixEquals(x, y, y.bits)
                        "<<=" -> x.isV4 == y.isV4 && x.bits >= y.bits && prefixEquals(x, y, y.bits)
                        ">>" -> x.isV4 == y.isV4 && y.bits > x.bits && prefixEquals(x, y, x.bits)
                        else -> x.isV4 == y.isV4 && y.bits >= x.bits && prefixEquals(x, y, x.bits)
                    }
                }
            }
            "+", "-" -> {
                if (netL && (r0.type === Int2 || r0.type === Int4 || r0.type === Int8 || r0.type === UnknownType) && !(op == "-" && netR)) {
                    val n = a.coerce(r0, Int8)
                    return BCall(Inet, listOf(a.coerce(l0, Inet), n), true, op) { v, _ ->
                        val x = v[0] as PgInet; val delta = BigInteger.valueOf(v[1] as Long)
                        val sum = if (op == "+") toBig(x.addr).add(delta) else toBig(x.addr).subtract(delta)
                        PgInet(fromBig(sum, x.addr.size) ?: outOfRange(), x.bits)
                    }
                }
                if (netR && op == "+" && (l0.type === Int2 || l0.type === Int4 || l0.type === Int8)) {
                    return BCall(Inet, listOf(a.coerce(l0, Int8), a.coerce(r0, Inet)), true, op) { v, _ ->
                        val x = v[1] as PgInet; val sum = toBig(x.addr).add(BigInteger.valueOf(v[0] as Long))
                        PgInet(fromBig(sum, x.addr.size) ?: outOfRange(), x.bits)
                    }
                }
                if (netL && netR && op == "-") {
                    return BCall(Int8, listOf(a.coerce(l0, Inet), a.coerce(r0, Inet)), true, op) { v, _ ->
                        val x = v[0] as PgInet; val y = v[1] as PgInet
                        if (x.addr.size != y.addr.size) throw PgException("22023", "cannot subtract inet values of different sizes")
                        val d = toBig(x.addr).subtract(toBig(y.addr))
                        if (d.bitLength() > 63) outOfRange()
                        d.toLong()
                    }
                }
                no()
            }
        }
        return null
    }

    fun unaryNot(a: Analyzer, x: Bound): Bound? {
        if (isNet(x.type)) return BCall(Inet, listOf(a.coerce(x, Inet)), true, "~") { v, _ -> (v[0] as PgInet).let { PgInet(ByteArray(it.addr.size) { i -> it.addr[i].toInt().inv().toByte() }, it.bits) } }
        if (isMac(x.type)) return BCall(x.type, listOf(x), true, "~") { v, _ -> PgMac((v[0] as PgMac).bytes.let { b -> ByteArray(b.size) { i -> b[i].toInt().inv().toByte() } }) }
        return null
    }

    private fun abbreviate(v: PgInet, cidr: Boolean): String {
        if (!cidr) return NetOps.format(v, false)
        if (!v.isV4) {
            val groups = maxOf(1, (v.bits + 15) / 16)
            return (0 until groups).joinToString(":") { Integer.toHexString(((v.addr[2 * it].toInt() and 0xff) shl 8) or (v.addr[2 * it + 1].toInt() and 0xff)) } + "/" + v.bits
        }
        val octets = maxOf(1, (v.bits + 7) / 8)
        return v.addr.take(octets).joinToString(".") { (it.toInt() and 0xff).toString() } + "/" + v.bits
    }

    fun call(a: Analyzer, name: String, args: List<Bound>): Bound? {
        fun arity(vararg n: Int) { if (args.size !in n) noFn(name, args) }
        fun netArg(i: Int): Bound = if (isNet(args[i].type) || args[i].type === UnknownType) a.coerce(args[i], Inet) else noFn(name, args)
        return when (name) {
            "abbrev" -> { arity(1); val cidr = args[0].type === Cidr; BCall(Text, listOf(netArg(0)), true, name) { v, _ -> abbreviate(v[0] as PgInet, cidr) } }
            "broadcast" -> { arity(1); BCall(Inet, listOf(netArg(0)), true, name) { v, _ -> val x = v[0] as PgInet; val m = NetOps.maskBytes(x.addr.size, x.bits); PgInet(ByteArray(x.addr.size) { (x.addr[it].toInt() or m[it].toInt().inv()).toByte() }, x.bits) } }
            "family" -> { arity(1); BCall(Int4, listOf(netArg(0)), true, name) { v, _ -> if ((v[0] as PgInet).isV4) 4 else 6 } }
            "host" -> { arity(1); BCall(Text, listOf(netArg(0)), true, name) { v, _ -> NetOps.address(v[0] as PgInet) } }
            "text" -> if (args.size == 1 && (isNet(args[0].type) || args[0].type === UnknownType)) BCall(Text, listOf(netArg(0)), true, name) { v, _ -> NetOps.show(v[0] as PgInet) } else null
            "hostmask" -> { arity(1); BCall(Inet, listOf(netArg(0)), true, name) { v, _ -> val x = v[0] as PgInet; val m = NetOps.maskBytes(x.addr.size, x.bits); PgInet(ByteArray(x.addr.size) { m[it].toInt().inv().toByte() }, x.maxBits) } }
            "netmask" -> { arity(1); BCall(Inet, listOf(netArg(0)), true, name) { v, _ -> val x = v[0] as PgInet; PgInet(NetOps.maskBytes(x.addr.size, x.bits), x.maxBits) } }
            "masklen" -> { arity(1); BCall(Int4, listOf(netArg(0)), true, name) { v, _ -> (v[0] as PgInet).bits } }
            "network" -> { arity(1); BCall(Cidr, listOf(netArg(0)), true, name) { v, _ -> NetOps.network(v[0] as PgInet) } }
            "set_masklen" -> { arity(2); val cidr = args[0].type === Cidr
                BCall(if (cidr) Cidr else Inet, listOf(netArg(0), a.coerce(args[1], Int4)), true, name) { v, _ ->
                    val x = v[0] as PgInet; val n = v[1] as Int
                    val bits = if (n == -1) x.maxBits else n
                    if (bits < 0 || bits > x.maxBits) throw PgException("22023", "invalid mask length: $n")
                    PgInet(x.addr, bits).let { if (cidr) NetOps.network(it) else it }
                } }
            "inet_same_family" -> { arity(2); BCall(Bool, listOf(netArg(0), netArg(1)), true, name) { v, _ -> (v[0] as PgInet).isV4 == (v[1] as PgInet).isV4 } }
            "inet_merge" -> { arity(2); BCall(Cidr, listOf(netArg(0), netArg(1)), true, name) { v, _ ->
                val x = v[0] as PgInet; val y = v[1] as PgInet
                if (x.isV4 != y.isV4) throw PgException("22023", "cannot merge addresses from different families")
                var bits = minOf(x.bits, y.bits)
                while (bits > 0 && NetOps.compareBits(x.addr, y.addr, bits) != 0) bits--
                NetOps.network(PgInet(x.addr, bits))
            } }
            "trunc" -> if (args.size == 1 && isMac(args[0].type)) BCall(args[0].type, listOf(args[0]), true, name) { v, _ -> PgMac((v[0] as PgMac).bytes.let { b -> ByteArray(b.size) { i -> if (i < 3) b[i] else 0 } }) } else null
            "macaddr8_set7bit" -> { arity(1); BCall(MacAddr8, listOf(a.coerce(args[0], MacAddr8)), true, name) { v, _ -> PgMac((v[0] as PgMac).bytes.copyOf().also { it[0] = (it[0].toInt() or 2).toByte() }) } }
            // a type name used as a function with one argument is a cast
            "inet", "cidr", "macaddr", "macaddr8" -> { arity(1); a.castExplicit(args[0], when (name) { "inet" -> Inet; "cidr" -> Cidr; "macaddr" -> MacAddr; else -> MacAddr8 }) }
            else -> null
        }
    }
}
