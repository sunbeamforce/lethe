# EXPLAIN of joins: queries whose plan differs from PostgreSQL 16 (2026-12-08)

From the generated corpus `planner-shapes-5`: the plan Lethe prints differs in shape or text from the server's for these two-table joins (filtered inputs, constants on a column that is not the join column, and a few cost ties). They are kept here instead of in the gated corpus.

* `select * from ja join jb on ja.id = jb.id where ja.v > 1900`
* `select * from ja join jb on ja.g = jb.w where ja.v > 1900`
* `select * from ja join jb on ja.g = jb.w where ja.id = 7`
* `select * from ja join jc on ja.g = jc.id where ja.id = 7`
* `select * from jb join jc on jb.ref = jc.id where jb.w < 5`
* `select * from jc join ja on jc.tag = ja.g where jc.tag = 1`
* `select * from jc join ja on jc.tag = ja.g where ja.id < 50`
* `select * from jd join ja on jd.a = ja.g where jd.a = 5`
* `select * from jd join ja on jd.a = ja.g where ja.v > 1900`
* `select * from jd join ja on jd.a = ja.g where jd.b < 20`

## Now refused (2026-12-08)

These joins matched the server but cost within 2% of another plan, so EXPLAIN refuses them since M7b stage 1a (a close call between two methods or two orders):

* `select * from ja join jb on ja.id = jb.id where ja.id = 7`
* `select * from ja join jb on ja.id = jb.id where jb.id = 3`
* `select * from jb join jc on jb.w = jc.id where jb.w = 10`
* `select * from jb join jc on jb.w = jc.id where jb.w < 5`
* `select * from jd join jc on jd.a = jc.id where jd.b < 20`

And, because the two orders of a hash join cost within 50% of each other (the formulas are not accurate enough to tell), these also refuse now although the server's plan equalled Lethe's:

* `select * from ja join jb on ja.id = jb.ref where ja.g = 3`
* `select * from ja join jb on ja.g = jb.w`
* `select * from ja, jb where ja.g = jb.w`
* `select count(*) from ja join jb on ja.g = jb.w`
* `select * from ja join jb on ja.g = jb.w where jb.w < 5`
* `select ja.id from ja join jb on ja.g = jb.w`
* `select * from ja join jc on ja.g = jc.id where ja.id < 50`
* `select * from jb join jc on jb.w = jc.id`
* `select * from jb, jc where jb.w = jc.id`
* `select count(*) from jb join jc on jb.w = jc.id`
* `select * from jb join jc on jb.w = jc.id where jc.id < 10`
* `select jb.id from jb join jc on jb.w = jc.id`
* `select * from jd join jb on jd.a = jb.id where jb.ref < 20`
* `select * from ja join jd on ja.id = jd.b`
* `select * from ja, jd where ja.id = jd.b`
* `select count(*) from ja join jd on ja.id = jd.b`
* `select * from ja join jd on ja.id = jd.b where ja.v > 1900`
* `select ja.id from ja join jd on ja.id = jd.b`
* `select * from jd join ja on jd.a = ja.g`
* `select * from jd, ja where jd.a = ja.g`
* `select count(*) from jd join ja on jd.a = ja.g`
* `select jd.a from jd join ja on jd.a = ja.g`

## Refused because two access paths cost within 10% (2026-12-08)

Single-table statements that matched the server before the close-call rule (a scan whose chosen access path has a different one within 10% of its cost is refused):

* `explain (costs off) insert into ya select * from ya where id < 3` (planner-forms)
* `explain (costs off) insert into yb select id, ref, grp from yb where id < 5 returning id` (planner-forms)
* `explain (costs off) select * from only ya where id = 5` (planner-forms)
* `explain (costs off) select * from tc where g <= 46` (planner-shapes-2)
* `explain (costs off) select count(*) from tc where h <= 204` (planner-shapes-2)
* `explain (costs off) select * from td where id = 6246` (planner-shapes-2)
* `explain (costs off) select id from td where id = 3355` (planner-shapes-2)
* `explain (costs off) select * from td where id = 2305` (planner-shapes-2)
* `explain (costs off) select id from te where id = 271` (planner-shapes-2)
* `explain (costs off) select count(*) from te where id < 134` (planner-shapes-2)
* `explain (costs off) select * from tc where g = 5 and h = 7` (planner-shapes-2)
* `explain (costs off) select * from td where id = 100` (planner-shapes-2)
* `explain (costs off) select * from te where id = 7` (planner-shapes-2)
* `explain (costs off) select count(*), sum(id), max(id) from da` (planner-shapes-4)
* `explain (costs off) select g from da group by g having count(*) > 5` (planner-shapes-4)
* `explain (costs off) select sum(id) from da where id < 1000` (planner-shapes-4)
* `explain (costs off) select count(*), sum(id), max(id) from db` (planner-shapes-4)
* `explain (costs off) select k from db group by k having count(*) > 5` (planner-shapes-4)
* `explain (costs off) insert into da select id + 10000, g, v, pad from da where id < 10` (planner-shapes-4)
* `explain (costs off) insert into db select id + 100, k, name from db` (planner-shapes-4)
* `explain (costs off) select * from pb where id = 3` (planner-shapes)
* `explain (costs off) select * from pb where id = 1500` (planner-shapes)
* `explain (costs off) select * from pb where id < 1500` (planner-shapes)
* `explain (costs off) select * from pb where id = 3 and pad = 'x'` (planner-shapes)
* `explain (costs off) select id from pb where id = 2` (planner-shapes)
* `explain (costs off) select * from pc where id = 3` (planner-shapes)
* `explain (costs off) select * from pc where id = 400` (planner-shapes)
* `explain (costs off) select * from pc where id = 3 and pad = 'x'` (planner-shapes)
* `explain (costs off) select id from pc where id = 2` (planner-shapes)
* `explain (costs off) select * from pc where k < 2` (planner-shapes)
* `explain (costs off) select * from pd where a = 3 and b = 33` (planner-shapes)
