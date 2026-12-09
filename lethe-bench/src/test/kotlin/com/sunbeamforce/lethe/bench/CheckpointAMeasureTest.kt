// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.bench

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import java.sql.Connection
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.random.Random

/**
 * Review checkpoint A measurements (`-Dlethe.bench=1`): a 100,000-row table (load, key lookup, scan filter, aggregate, update), a job queue with
 * `FOR UPDATE SKIP LOCKED`, and 1/4/16 concurrent connections on a mixed workload. Prints RESULT lines; indicative single-machine numbers.
 */
@EnabledIfSystemProperty(named = "lethe.bench", matches = ".+")
class CheckpointAMeasureTest {
    private fun ms(f: () -> Unit): Double { val t = System.nanoTime(); f(); return (System.nanoTime() - t) / 1e6 }

    private fun scalar(c: Connection, sql: String) = c.createStatement().use { st -> st.executeQuery(sql).use { it.next(); it.getString(1) } }

    @Test fun measure() {
        for (id in listOf("lethe", "h2-pg-mode")) {
            val cand = Candidates.byId(id); cand.start()
            cand.createDatabase().use { db ->
                db.connect().use { c ->
                    c.autoCommit = false
                    c.createStatement().use { it.execute("create table m (id int primary key, grp int not null, v varchar(40))") }
                    val load = ms {
                        c.prepareStatement("insert into m values (?, ?, ?)").use { ps ->
                            for (i in 1..100_000) { ps.setInt(1, i); ps.setInt(2, i % 100); ps.setString(3, "value-$i"); ps.addBatch(); if (i % 1000 == 0) ps.executeBatch() }
                        }
                        c.commit()
                    }
                    println("RESULT size $id | load 100k rows | ${"%.0f".format(load)} ms")
                    c.autoCommit = true
                    val rnd = Random(7)
                    c.prepareStatement("select v from m where id = ?").use { ps ->
                        repeat(50) { ps.setInt(1, rnd.nextInt(1, 100_001)); ps.executeQuery().use { it.next() } }            // warm up
                        val times = DoubleArray(300) { ms { ps.setInt(1, rnd.nextInt(1, 100_001)); ps.executeQuery().use { it.next() } } }.sorted()
                        println("RESULT size $id | pk lookup | median ${"%.3f".format(times[150])} ms, p95 ${"%.3f".format(times[285])} ms")
                    }
                    println("RESULT size $id | filter count(*) where grp = 7 (x10) | ${"%.1f".format(ms { repeat(10) { scalar(c, "select count(*) from m where grp = 7") } } / 10)} ms each")
                    println("RESULT size $id | group by grp (x5) | ${"%.1f".format(ms { repeat(5) { c.createStatement().use { st -> st.executeQuery("select grp, count(*), sum(id) from m group by grp").use { while (it.next()) {} } } } } / 5)} ms each")
                    println("RESULT size $id | order by v limit 10 (x5) | ${"%.1f".format(ms { repeat(5) { c.createStatement().use { st -> st.executeQuery("select id from m order by v desc limit 10").use { while (it.next()) {} } } } } / 5)} ms each")
                    c.prepareStatement("update m set v = ? where id = ?").use { ps ->
                        println("RESULT size $id | update by pk (x200) | ${"%.2f".format(ms { repeat(200) { ps.setString(1, "u$it"); ps.setInt(2, rnd.nextInt(1, 100_001)); ps.executeUpdate() } } / 200)} ms each")
                    }
                    println("RESULT size $id | create index on grp | ${"%.0f".format(ms { c.createStatement().use { it.execute("create index m_grp on m (grp)") } })} ms")
                    println("RESULT size $id | indexed filter count(*) where grp = 7 (x10, 1,000 rows each) | ${"%.2f".format(ms { repeat(10) { scalar(c, "select count(*) from m where grp = 7") } } / 10)} ms each")
                    println("RESULT size $id | indexed lookup grp in (3, 7, 11) (x10) | ${"%.2f".format(ms { repeat(10) { scalar(c, "select count(*) from m where grp in (3, 7, 11)") } } / 10)} ms each")
                    println("RESULT size $id | join through the index: where a.id = 5 | ${"%.2f".format(ms { repeat(10) { scalar(c, "select count(*) from m a join m b on b.grp = a.grp where a.id = 5") } } / 10)} ms each")
                    println("RESULT size $id | self join on pk, 2,000 rows | ${"%.1f".format(ms { scalar(c, "select count(*) from m a join m b on a.id = b.id where a.id <= 2000") })} ms")
                    // job queue
                    c.createStatement().use { it.execute("create table q (id int primary key, state int not null)") }
                    c.prepareStatement("insert into q values (?, 0)").use { ps -> for (i in 1..20_000) { ps.setInt(1, i); ps.addBatch() }; ps.executeBatch() }
                    c.autoCommit = false
                    val claimed = ms {
                        repeat(300) {
                            val job = c.createStatement().use { st -> st.executeQuery("select id from q where state = 0 order by id limit 1 for update skip locked").use { rs -> rs.next(); rs.getInt(1) } }
                            c.prepareStatement("update q set state = 1 where id = ?").use { ps -> ps.setInt(1, job); ps.executeUpdate() }
                            c.commit()
                        }
                    }
                    println("RESULT size $id | job queue claim+complete (x300, 20k rows) | ${"%.2f".format(claimed / 300)} ms each")
                    c.autoCommit = true
                }
                // concurrency: mixed workload on 10k rows
                db.connect().use { c -> c.createStatement().use { st -> st.execute("create table w (id int primary key, n int not null)") }; c.prepareStatement("insert into w values (?, 0)").use { ps -> for (i in 1..10_000) { ps.setInt(1, i); ps.addBatch() }; ps.executeBatch() } }
                for (threads in listOf(1, 4, 16)) {
                    val errors = AtomicInteger(); val opsDone = AtomicInteger(); val perThread = 1500
                    val t0 = System.nanoTime()
                    val ts = (1..threads).map { tid ->
                        thread {
                            try {
                                db.connect().use { c ->
                                    val r = Random(tid); val sel = c.prepareStatement("select n from w where id = ?"); val upd = c.prepareStatement("update w set n = n + 1 where id = ?")
                                    repeat(perThread) { i ->
                                        try {
                                            val key = r.nextInt(1, 10_001)
                                            if (i % 3 == 0) { upd.setInt(1, key); upd.executeUpdate() } else { sel.setInt(1, key); sel.executeQuery().use { it.next() } }
                                            opsDone.incrementAndGet()
                                        } catch (e: Exception) { errors.incrementAndGet() }
                                    }
                                }
                            } catch (e: Exception) { errors.incrementAndGet() }
                        }
                    }
                    ts.forEach { it.join() }
                    val secs = (System.nanoTime() - t0) / 1e9
                    println("RESULT concurrency $id | $threads connections | ${"%.0f".format(opsDone.get() / secs)} ops/s, errors ${errors.get()}")
                }
            }
            cand.close()
        }
    }
}
