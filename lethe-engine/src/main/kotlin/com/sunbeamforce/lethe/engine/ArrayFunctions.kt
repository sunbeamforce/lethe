// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.*

/** Array functions and operators that know about dimensions and lower bounds (arrays with several dimensions are [PgArray] values). */
internal object ArrayFunctions {
    private const val MAX_ELEMENTS = 134_217_727

    private fun noFn(name: String, args: List<Bound>): Nothing =
        throw PgException(SqlState.UNDEFINED_FUNCTION, "function $name(${args.joinToString(", ") { TypeSupport.display(it.type) }}) does not exist")

    private fun err(state: String, msg: String): Nothing = throw PgException(state, msg)

    private fun dimsText(v: List<*>): String? {
        val d = ArrayValues.dims(v); val l = ArrayValues.lowers(v)
        if (d.isEmpty()) return null
        return d.indices.joinToString("") { "[${l[it]}:${l[it] + d[it] - 1}]" }
    }

    /** Steps in a row-major array: the number of elements one step of dimension [d] spans. */
    private fun strides(dims: IntArray): IntArray {
        val s = IntArray(dims.size); var acc = 1
        for (k in dims.indices.reversed()) { s[k] = acc; acc *= dims[k] }
        return s
    }

    private fun oneDimensional(v: List<*>, what: String): Unit {
        if (ArrayValues.ndim(v) > 1) err("0A000", "$what multidimensional arrays is not supported")
    }

    // ---- subscripts ----

    /** One subscript of an expression: `[i]` has only [upper]; a slice `[a:b]` may leave either bound out. */
    class SubValue(val lower: Int?, val upper: Int?, val slice: Boolean, val lowerGiven: Boolean, val upperGiven: Boolean)

    fun subscript(v: List<*>?, subs: List<SubValue>): Any? {
        if (v == null) return null
        val slice = subs.any { it.slice }
        for (s in subs) {
            if (!s.slice && s.upper == null) return null
            if (s.slice && ((s.lowerGiven && s.lower == null) || (s.upperGiven && s.upper == null))) return null
        }
        val dims = ArrayValues.dims(v); val lowers = ArrayValues.lowers(v)
        if (dims.isEmpty()) return if (slice) ArrayList<Any?>() else null
        if (!slice) {
            if (subs.size != dims.size) return null
            val st = strides(dims); var pos = 0
            for ((k, s) in subs.withIndex()) { val i = s.upper!! - lowers[k]; if (i < 0 || i >= dims[k]) return null; pos += i * st[k] }
            return v[pos]
        }
        if (subs.size > dims.size) return ArrayList<Any?>()
        val lo = IntArray(dims.size); val hi = IntArray(dims.size)
        for (k in dims.indices) {
            val s = subs.getOrNull(k)
            val l: Int; val h: Int
            if (s == null) { l = lowers[k]; h = lowers[k] + dims[k] - 1 }
            else if (!s.slice) { l = 1; h = s.upper!! }
            else { l = if (s.lowerGiven) s.lower!! else lowers[k]; h = if (s.upperGiven) s.upper!! else lowers[k] + dims[k] - 1 }
            lo[k] = maxOf(l, lowers[k]); hi[k] = minOf(h, lowers[k] + dims[k] - 1)
            if (lo[k] > hi[k]) return ArrayList<Any?>()
        }
        val st = strides(dims)
        val outDims = IntArray(dims.size) { hi[it] - lo[it] + 1 }
        val out = ArrayList<Any?>()
        fun walk(d: Int, base: Int) {
            if (d == dims.size) { out += v[base]; return }
            for (i in lo[d]..hi[d]) walk(d + 1, base + (i - lowers[d]) * st[d])
        }
        walk(0, 0)
        return ArrayValues.make(outDims, IntArray(dims.size) { 1 }, out)
    }

    /** Stacks equally shaped arrays into one array with one more dimension (`array_agg` of arrays, `ARRAY[a, b]`, `ARRAY(SELECT array ...)`). */
    fun stack(parts: List<List<Any?>?>, nullMessage: String, shapeMessage: String): List<Any?> {
        if (parts.isEmpty()) return ArrayList()
        if (parts.any { it == null }) err("22004", nullMessage)
        val shape = ArrayValues.dims(parts[0]!!); val lowers = ArrayValues.lowers(parts[0]!!)
        for (p in parts) if (!ArrayValues.dims(p!!).contentEquals(shape)) err("2202E", shapeMessage)
        if (shape.isEmpty()) return ArrayList()
        return ArrayValues.make(intArrayOf(parts.size) + shape, intArrayOf(1) + lowers, parts.flatMap { it!! })
    }

    // ---- concatenation ----

    private fun cat(a: List<Any?>?, b: List<Any?>?): List<Any?>? {
        if (a == null) return b
        if (b == null) return a
        if (a.isEmpty()) return b
        if (b.isEmpty()) return a
        val da = ArrayValues.dims(a); val db = ArrayValues.dims(b); val la = ArrayValues.lowers(a); val lb = ArrayValues.lowers(b)
        val incompatible = { detail: String -> PgException("2202E", "cannot concatenate incompatible arrays").withDetail(detail) }
        return when {
            da.size == db.size -> {
                if (!da.copyOfRange(1, da.size).contentEquals(db.copyOfRange(1, db.size))) throw incompatible("Arrays with differing element dimensions are not compatible for concatenation.")
                ArrayValues.make(intArrayOf(da[0] + db[0]) + da.copyOfRange(1, da.size), la, a + b)
            }
            da.size == db.size + 1 -> {
                if (!da.copyOfRange(1, da.size).contentEquals(db)) throw incompatible("Arrays with differing dimensions are not compatible for concatenation.")
                ArrayValues.make(intArrayOf(da[0] + 1) + da.copyOfRange(1, da.size), la, a + b)
            }
            db.size == da.size + 1 -> {
                if (!db.copyOfRange(1, db.size).contentEquals(da)) throw incompatible("Arrays with differing dimensions are not compatible for concatenation.")
                ArrayValues.make(intArrayOf(db[0] + 1) + db.copyOfRange(1, db.size), lb, a + b)
            }
            else -> throw incompatible("Arrays of ${da.size} and ${db.size} dimensions are not compatible for concatenation.")
        }
    }

    private fun append(a: List<Any?>?, e: Any?): List<Any?> {
        if (a == null || a.isEmpty()) return ArrayList<Any?>().also { it.add(e) }
        if (ArrayValues.ndim(a) > 1) err("22000", "argument must be empty or one-dimensional array")
        return ArrayValues.make(intArrayOf(a.size + 1), ArrayValues.lowers(a), a + listOf(e))
    }

    private fun prepend(e: Any?, a: List<Any?>?): List<Any?> {
        if (a == null || a.isEmpty()) return ArrayList<Any?>().also { it.add(e) }
        if (ArrayValues.ndim(a) > 1) err("22000", "argument must be empty or one-dimensional array")
        return ArrayValues.make(intArrayOf(a.size + 1), ArrayValues.lowers(a), listOf(e) + a)
    }

    // ---- operators ----

    /** `@>`, `<@`, `&&` and `||` where an operand is an array; null when the operator is not one of these or no operand is an array. */
    fun binary(a: Analyzer, op: String, l0: Bound, r0: Bound): Bound? {
        if (op != "@>" && op != "<@" && op != "&&" && op != "||") return null
        if (l0.type !is ArrayType && r0.type !is ArrayType) return null
        fun no(): Nothing = throw PgException(SqlState.UNDEFINED_FUNCTION, "operator does not exist: ${TypeSupport.display(l0.type)} $op ${TypeSupport.display(r0.type)}")
        if (op == "||") {
            val lt = l0.type as? ArrayType; val rt = r0.type as? ArrayType
            if (lt != null && rt != null) {
                val common = TypeSupport.commonType(lt.element, rt.element) ?: no()
                val t = ArrayType(common)
                return BCall(t, listOf(a.coerce(l0, t), a.coerce(r0, t)), false, op) { v, _ -> @Suppress("UNCHECKED_CAST") cat(v[0] as List<Any?>?, v[1] as List<Any?>?) }
            }
            if (lt != null) {
                if (r0.type === UnknownType) return BCall(lt, listOf(l0, a.coerce(r0, lt)), false, op) { v, _ -> @Suppress("UNCHECKED_CAST") cat(v[0] as List<Any?>?, v[1] as List<Any?>?) }
                val common = TypeSupport.commonType(lt.element, r0.type) ?: no()
                val t = ArrayType(common)
                return BCall(t, listOf(a.coerce(l0, t), a.coerce(r0, common)), false, op) { v, _ -> @Suppress("UNCHECKED_CAST") append(v[0] as List<Any?>?, v[1]) }
            }
            rt!!
            if (l0.type === UnknownType) return BCall(rt, listOf(a.coerce(l0, rt), r0), false, op) { v, _ -> @Suppress("UNCHECKED_CAST") cat(v[0] as List<Any?>?, v[1] as List<Any?>?) }
            val common = TypeSupport.commonType(rt.element, l0.type) ?: no()
            val t = ArrayType(common)
            return BCall(t, listOf(a.coerce(l0, common), a.coerce(r0, t)), false, op) { v, _ -> @Suppress("UNCHECKED_CAST") prepend(v[0], v[1] as List<Any?>?) }
        }
        // containment and overlap need arrays on both sides; an untyped literal takes the other side's type
        val lt = (if (l0.type === UnknownType) null else l0.type as? ArrayType) ; val rt = (if (r0.type === UnknownType) null else r0.type as? ArrayType)
        val target: ArrayType = when {
            lt != null && rt != null -> if (lt.element.oid == rt.element.oid && lt.element::class == rt.element::class) lt else no()
            lt != null && r0.type === UnknownType -> lt
            rt != null && l0.type === UnknownType -> rt
            else -> no()
        }
        val l = a.coerce(l0, target); val r = a.coerce(r0, target)
        fun contains(x: List<*>, y: List<*>): Boolean = y.all { e -> e != null && x.any { it != null && TypeSupport.compare(it, e) == 0 } }
        return BCall(Bool, listOf(l, r), true, op) { v, _ ->
            val x = v[0] as List<*>; val y = v[1] as List<*>
            when (op) {
                "@>" -> contains(x, y)
                "<@" -> contains(y, x)
                else -> x.any { e -> e != null && y.any { it != null && TypeSupport.compare(it, e) == 0 } }
            }
        }
    }

    // ---- functions ----

    fun call(a: Analyzer, name: String, args: List<Bound>): Bound? {
        fun arr(i: Int): ArrayType = args[i].type as? ArrayType ?: noFn(name, args)
        fun int(i: Int) = a.coerce(args[i], Int4)
        fun arity(vararg n: Int) { if (args.size !in n) noFn(name, args) }
        @Suppress("UNCHECKED_CAST") fun list(x: Any?): List<Any?>? = x as List<Any?>?
        return when (name) {
            "array_dims" -> { arity(1); arr(0); BCall(Text, listOf(args[0]), true, name) { v, _ -> dimsText(v[0] as List<*>) } }
            "array_ndims" -> { arity(1); arr(0); BCall(Int4, listOf(args[0]), true, name) { v, _ -> ArrayValues.ndim(v[0] as List<*>).takeIf { it > 0 } } }
            "array_length", "array_upper", "array_lower" -> { arity(2); arr(0); BCall(Int4, listOf(args[0], int(1)), true, name) { v, _ ->
                val l = v[0] as List<*>; val d = ArrayValues.dims(l); val lo = ArrayValues.lowers(l); val k = (v[1] as Int) - 1
                if (k < 0 || k >= d.size) null else when (name) { "array_length" -> d[k]; "array_upper" -> lo[k] + d[k] - 1; else -> lo[k] }
            } }
            "array_fill" -> { arity(2, 3)
                val dt = args[1].type as? ArrayType; if (dt == null || (dt.element !== Int4 && dt.element !== Int2 && dt.element !== Int8)) noFn(name, args)
                val vt = if (args[0].type === UnknownType) Text else args[0].type
                val bound = listOf(a.coerce(args[0], vt), a.coerce(args[1], ArrayType(Int4))) + (if (args.size == 3) listOf(a.coerce(args[2], ArrayType(Int4))) else emptyList())
                BCall(ArrayType(vt), bound, false, name) { v, _ ->
                    val dimsArg = list(v[1]) ?: err("22004", "dimension array or low bound array cannot be null")
                    if (ArrayValues.ndim(dimsArg) > 1) err("2202E", "wrong number of array subscripts")
                    if (dimsArg.any { it == null }) err("22004", "dimension values cannot be null")
                    val dims = dimsArg.map { it as Int }.toIntArray()
                    val lowers = if (v.size == 3) {
                        val lo = list(v[2]) ?: err("22004", "dimension array or low bound array cannot be null")
                        if (lo.any { it == null }) err("22004", "dimension values cannot be null")
                        if (lo.size != dims.size) err("2202E", "wrong number of array subscripts").also { }
                        lo.map { it as Int }.toIntArray()
                    } else IntArray(dims.size) { 1 }
                    if (dims.isEmpty()) return@BCall ArrayList<Any?>()
                    var total = 1L
                    for (d in dims) { if (d < 0) err("54000", "array size exceeds the maximum allowed ($MAX_ELEMENTS)"); total *= d; if (total > MAX_ELEMENTS) err("54000", "array size exceeds the maximum allowed ($MAX_ELEMENTS)") }
                    ArrayValues.make(dims, lowers, List(total.toInt()) { v[0] })
                } }
            "trim_array" -> { arity(2); arr(0); BCall(args[0].type, listOf(args[0], int(1)), true, name) { v, _ ->
                val l = v[0] as List<*>; val d = ArrayValues.dims(l); val n = v[1] as Int
                val first = d.firstOrNull() ?: 0
                if (n < 0 || n > first) err("2202E", "number of elements to trim must be between 0 and $first")
                if (d.isEmpty()) return@BCall l
                val keep = (first - n) * (l.size / first)
                ArrayValues.make(intArrayOf(first - n) + d.copyOfRange(1, d.size), ArrayValues.lowers(l), l.subList(0, keep).toList())
            } }
            "array_sort" -> { if (PostgresVersion.default.major < 18) noFn(name, args); arity(1, 3); arr(0)
                BCall(args[0].type, listOf(args[0]) + (if (args.size >= 2) listOf(a.coerce(args[1], Bool)) else emptyList()) + (if (args.size == 3) listOf(a.coerce(args[2], Bool)) else emptyList()), false, name) { v, _ ->
                    val l = list(v[0]) ?: return@BCall null
                    val descending = (v.getOrNull(1) as Boolean?) ?: false
                    val nullsFirst = (v.getOrNull(2) as Boolean?) ?: descending          // nulls sort as the largest values unless asked otherwise
                    if (l.isEmpty()) return@BCall l
                    val elements = Comparator<Any?> { x, y -> when { x == null && y == null -> 0; x == null -> if (nullsFirst) -1 else 1; y == null -> if (nullsFirst) 1 else -1
                        else -> TypeSupport.compare(x, y, args[0].collation).let { if (descending) -it else it } } }
                    val dims = ArrayValues.dims(l)
                    if (dims.size <= 1) ArrayValues.make(dims, ArrayValues.lowers(l), l.sortedWith(elements))
                    else ArrayValues.make(dims, ArrayValues.lowers(l), l.chunked(l.size / dims[0]).sortedWith { x, y -> var r = 0; for (i in x.indices) { r = elements.compare(x[i], y[i]); if (r != 0) break }; r }.flatten())          // a multidimensional array sorts its first dimension
                } }
            "array_position", "array_positions" -> { arity(2, 3); val t = arr(0); if (name == "array_positions" && args.size == 3) noFn(name, args)
                val bound = listOf(args[0], a.coerce(args[1], t.element)) + (if (args.size == 3) listOf(int(2)) else emptyList())
                BCall(if (name == "array_position") Int4 else ArrayType(Int4), bound, false, name) { v, _ ->
                    val l = list(v[0]) ?: return@BCall null
                    if (ArrayValues.ndim(l) > 1) err("0A000", "searching for elements in multidimensional arrays is not supported")
                    val lo = if (l.isEmpty()) 1 else ArrayValues.lowers(l)[0]
                    val hits = ArrayList<Any?>()
                    var start = lo
                    if (v.size == 3) { start = (v[2] as Int?) ?: err("22004", "initial position must not be null") }
                    for (i in l.indices) {
                        val pos = lo + i
                        if (pos < start) continue
                        val e = l[i]
                        val same = if (v[1] == null) e == null else e != null && TypeSupport.compare(e, v[1]!!) == 0
                        if (same) { if (name == "array_position") return@BCall pos; hits += pos }
                    }
                    if (name == "array_position") null else hits
                } }
            "array_replace" -> { arity(3); val t = arr(0)
                BCall(args[0].type, listOf(args[0], a.coerce(args[1], t.element), a.coerce(args[2], t.element)), false, name) { v, _ ->
                    val l = list(v[0]) ?: return@BCall null
                    ArrayValues.map(l) { e -> val same = if (v[1] == null) e == null else e != null && TypeSupport.compare(e, v[1]!!) == 0; if (same) v[2] else e }
                } }
            "array_remove" -> { arity(2); val t = arr(0)
                BCall(args[0].type, listOf(args[0], a.coerce(args[1], t.element)), false, name) { v, _ ->
                    val l = list(v[0]) ?: return@BCall null
                    oneDimensional(l, "removing elements from")
                    val kept = l.filter { e -> !(if (v[1] == null) e == null else e != null && TypeSupport.compare(e, v[1]!!) == 0) }
                    ArrayValues.make(intArrayOf(kept.size), intArrayOf(1), kept)
                } }
            "array_cat" -> { arity(2)
                val lt = args[0].type as? ArrayType; val rt = args[1].type as? ArrayType
                val t = when { lt != null && rt != null -> ArrayType(TypeSupport.commonType(lt.element, rt.element) ?: noFn(name, args)); lt != null && args[1].type === UnknownType -> lt; rt != null && args[0].type === UnknownType -> rt; else -> noFn(name, args) }
                BCall(t, listOf(a.coerce(args[0], t), a.coerce(args[1], t)), false, name) { v, _ -> cat(list(v[0]), list(v[1])) } }
            "array_append" -> { arity(2)
                if (args[0].type === UnknownType) { val et = if (args[1].type === UnknownType) Text else args[1].type; val t = ArrayType(et); return BCall(t, listOf(a.coerce(args[0], t), a.coerce(args[1], et)), false, name) { v, _ -> append(list(v[0]), v[1]) } }
                val t = arr(0)
                BCall(t, listOf(args[0], a.coerce(args[1], t.element)), false, name) { v, _ -> append(list(v[0]), v[1]) } }
            "array_prepend" -> { arity(2)
                if (args[1].type === UnknownType) { val et = if (args[0].type === UnknownType) Text else args[0].type; val t = ArrayType(et); return BCall(t, listOf(a.coerce(args[0], et), a.coerce(args[1], t)), false, name) { v, _ -> prepend(v[0], list(v[1])) } }
                val t = arr(1)
                BCall(t, listOf(a.coerce(args[0], t.element), args[1]), false, name) { v, _ -> prepend(v[0], list(v[1])) } }
            "cardinality" -> { arity(1); arr(0); BCall(Int4, listOf(args[0]), true, name) { v, _ -> (v[0] as List<*>).size } }
            "width_bucket" -> if (args.size == 2 && args[1].type is ArrayType) {
                val et = (args[1].type as ArrayType).element
                val numeric = args[0].type is NumericType || et is NumericType
                val t: PgType = if (numeric) NumericType.UNCONSTRAINED else Float8
                BCall(Int4, listOf(a.coerce(args[0], t), a.coerce(args[1], ArrayType(t))), true, name) { v, _ ->
                    val th = v[1] as List<*>
                    if (ArrayValues.ndim(th) > 1) err("2202E", "thresholds must be one-dimensional array")
                    if (th.any { it == null }) err("22004", "thresholds array must not contain NULLs")
                    th.count { TypeSupport.compare(it!!, v[0]!!) <= 0 }
                }
            } else null
            else -> null
        }
    }
}
