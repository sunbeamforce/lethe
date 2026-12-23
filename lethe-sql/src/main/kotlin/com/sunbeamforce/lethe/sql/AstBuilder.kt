// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.sql

import com.sunbeamforce.lethe.sql.Statement.*

/** Converts libpg_query's JSON parse tree (as [Json]) into the typed [Statement] tree. Unknown or unimplemented nodes raise [UnsupportedSyntax]. */
internal object AstBuilder {
    /** Parses [sql] (one or more statements). A syntax error is returned as [ParseOutcome.Failure]; unsupported syntax throws [UnsupportedSyntax]. */
    fun parse(sql: String, major: Int = PgQuery.DEFAULT_MAJOR): ParseOutcome<List<Statement>> = when (val r = PgQuery.parse(sql, major)) {
        is ParseOutcome.Failure -> r
        is ParseOutcome.Ok -> ParseOutcome.Ok(r.value["stmts"]!!.items.map { statement(it["stmt"]!!) })
    }

    /** `J` for json (the default) or `B` for jsonb: the type an SQL/JSON constructor `RETURNING`s; other types are refused. */
    private fun jsonReturning(v: Json): String {
        val name = v["output"]?.get("typeName")?.get("names")?.items?.lastOrNull()?.get("String")?.get("sval")?.str ?: return "J"
        return when (name) { "json" -> "J"; "jsonb" -> "B"; "text", "varchar" -> "T"; else -> unsupported("SQL/JSON RETURNING $name", v) }
    }

    /** An argument of an SQL/JSON function; `FORMAT JSON` says its text is JSON already, so it is read as such. */
    private fun jsonValue(n: Json): Expr {
        val v = n["JsonValueExpr"] ?: (if (n["raw_expr"] != null) n else return expr(n))
        val e = expr(v["raw_expr"]!!)
        return if (v["format"]?.get("format_type")?.str == "JS_FORMAT_JSON") Expr.Cast(e, TypeRef("json")) else e
    }

    private fun unsupported(what: String, node: Json? = null): Nothing = throw UnsupportedSyntax(what, node?.let { location(it) })
    private fun location(n: Json): Int? = (n as? Json.Obj)?.fields?.values?.firstOrNull()?.get("location")?.let { (it as? Json.Num)?.int }

    /** The member [key] of a node the parser always writes: a missing one means the parser output is not what this reader knows. */
    private fun Json.need(key: String): Json = this[key] ?: error("the parser's output has no \"$key\"")

    /** The single `{"Kind": {...}}` entry of a node wrapper. */
    private fun kind(n: Json): Pair<String, Json> = (n as Json.Obj).fields.entries.first().let { it.key to it.value }

    private fun statement(n: Json): Statement {
        val (k, v) = kind(n)
        return when (k) {
            "SelectStmt" -> selectStatement(v)
            "CreateStmt" -> createTable(v)
            "DropStmt" -> drop(v)
            "CreatePublicationStmt" -> CreatePublication(
                v.need("pubname").str.orEmpty(), v["for_all_tables"]?.let { it is Json.Bool && it.value } ?: false,
                publicationItems(v["pubobjects"]), publicationOptions(v["options"]),
            )
            "AlterPublicationStmt" -> AlterPublication(
                v.need("pubname").str.orEmpty(),
                if (v["pubobjects"] == null) "OPTIONS" else when (v["action"]?.str) {
                    "AP_DropObjects" -> "DROP"
                    "AP_SetObjects" -> "SET"
                    else -> "ADD"
                },
                publicationItems(v["pubobjects"]), publicationOptions(v["options"]),
            )
            "CreateFdwStmt" -> CreateForeignDataWrapper(
                v.need("fdwname").str.orEmpty(), fdwFunction(v, "handler"), fdwFunction(v, "validator"), foreignOptions(v["options"]),
            )
            "AlterFdwStmt" -> AlterForeignDataWrapper(
                v.need("fdwname").str.orEmpty(), fdwFunction(v, "handler"), fdwFunction(v, "validator"), foreignOptions(v["options"]),
            )
            "CreateForeignServerStmt" -> CreateForeignServer(
                v.need("servername").str.orEmpty(), v["servertype"]?.str, v["version"]?.str, v.need("fdwname").str.orEmpty(),
                v["if_not_exists"]?.let { it is Json.Bool && it.value } ?: false, foreignOptions(v["options"]),
            )
            "AlterForeignServerStmt" -> AlterForeignServer(
                v.need("servername").str.orEmpty(), v["has_version"]?.let { it is Json.Bool && it.value } ?: false, v["version"]?.str,
                foreignOptions(v["options"]),
            )
            "CreateUserMappingStmt" -> CreateUserMapping(
                roleName(v.need("user")), v.need("servername").str.orEmpty(), v["if_not_exists"]?.let { it is Json.Bool && it.value } ?: false,
                foreignOptions(v["options"]),
            )
            "AlterUserMappingStmt" -> AlterUserMapping(roleName(v.need("user")), v.need("servername").str.orEmpty(), foreignOptions(v["options"]))
            "DropUserMappingStmt" -> DropUserMapping(
                roleName(v.need("user")), v.need("servername").str.orEmpty(), v["missing_ok"]?.let { it is Json.Bool && it.value } ?: false,
            )
            "CreateForeignTableStmt" -> createForeignTable(v)
            "CreateStatsStmt" -> createStatistics(v)
            "CreateCastStmt" -> {
                val fn = v["func"]?.let(::functionRef)
                val inout = v["inout"]?.let { it is Json.Bool && it.value } ?: false
                CreateCast(typeRef(v["sourcetype"]!!), typeRef(v["targettype"]!!), fn?.first, fn?.second, if (inout) 'i' else if (fn == null) 'b' else 'f',
                    when (v["context"]?.str) { "COERCION_IMPLICIT" -> 'i'; "COERCION_ASSIGNMENT" -> 'a'; else -> 'e' })
            }
            "AlterStatsStmt" -> {
                val n = strings(v["defnames"]); AlterStatistics(QName(if (n.size == 2) n[0] else null, n.last()), "TARGET", null, v["stxstattarget"]?.let { t -> if (t is Json.Num) t.text.toInt() else t["Integer"]?.let { (it["ival"] as? Json.Num)?.text?.toInt() ?: 0 } } ?: 0, v["missing_ok"]?.let { it is Json.Bool && it.value } ?: false)
            }
            "CreateSeqStmt" -> CreateSequence(qname(v["sequence"]!!), seqOptions(v["options"]), v["if_not_exists"]?.let { it is Json.Bool && it.value } ?: false, persistenceOf(v["sequence"]!!))
            "IndexStmt" -> createIndex(v)
            "AlterSeqStmt" -> alterSequence(v)
            "CreatedbStmt" -> {
                var template: String? = null
                for (o in v["options"]?.items ?: emptyList()) { val d = o["DefElem"]!!; when (d["defname"]!!.str) { "template" -> template = d["arg"]?.get("String")?.get("sval")?.str
                    "encoding", "owner", "lc_collate", "lc_ctype", "locale", "connection_limit", "is_template", "tablespace", "allow_connections", "strategy", "template_database" -> {}
                    else -> unsupported("CREATE DATABASE option ${d["defname"]!!.str}", d) } }
                CreateDatabase(v["dbname"]!!.str!!, template)
            }
            "DropdbStmt" -> DropDatabase(v["dbname"]!!.str!!, v["missing_ok"]?.let { it is Json.Bool && it.value } ?: false, v["options"]?.items?.any { it["DefElem"]!!["defname"]!!.str == "force" } ?: false)
            "TruncateStmt" -> truncate(v)
            "AlterTableStmt" -> alterOwnerOfRelation(v) ?: alterTable(v)
            "AlterOwnerStmt" -> alterOwner(v)
            "ReassignOwnedStmt" -> OwnedBy(v["roles"]!!.items.map(::roleName), roleName(v["newrole"]!!))
            "DropOwnedStmt" -> OwnedBy(v["roles"]!!.items.map(::roleName), null, v["behavior"]?.str == "DROP_CASCADE")
            "RenameStmt" -> rename(v)
            "InsertStmt" -> insert(v)
            "UpdateStmt" -> update(v)
            "DeleteStmt" -> delete(v)
            "MergeStmt" -> merge(v)
            "ExplainStmt" -> Explain(statement(v["query"]!!), (v["options"]?.items ?: emptyList()).associate { o -> val d = o["DefElem"]!!; val arg = d["arg"]; d["defname"]!!.str!!.lowercase() to when { arg == null -> "true"; arg["String"] != null -> arg["String"]!!["sval"]!!.str!!.lowercase(); arg["Integer"] != null -> arg["Integer"]!!["ival"]!!.toString(); arg["Boolean"] != null -> arg["Boolean"]!!["boolval"]?.let { b -> if (b is Json.Bool && b.value) "true" else "false" } ?: "false"; else -> "true" } })
            "TransactionStmt" -> transaction(v)
            "VariableSetStmt" -> setVariable(v)
            "VariableShowStmt" -> ShowVariable(v["name"]!!.str!!)
            "AlterRoleSetStmt" -> AlterSetting("ROLE", v["role"]?.let { r -> if (r["roletype"]?.str == "ROLESPEC_CSTRING") r["rolename"]!!.str else unsupported("ALTER ROLE ${r["roletype"]?.str}", r) }, v["database"]?.str, setVariable(v["setstmt"]!!))
            "AlterDatabaseSetStmt" -> AlterSetting("DATABASE", null, v["dbname"]!!.str, setVariable(v["setstmt"]!!))
            "AlterSystemStmt" -> AlterSetting("SYSTEM", null, null, setVariable(v["setstmt"]!!))
            "CreateDomainStmt" -> {
                if (v["collClause"] != null) unsupported("COLLATE on a domain", v)
                var notNull = false; var default: Expr? = null; val checks = ArrayList<DomainCheckDef>()
                for (c in v["constraints"]?.items ?: emptyList()) {
                    val k = c["Constraint"]!!
                    when (k["contype"]!!.str) {
                        "CONSTR_NOTNULL" -> notNull = true
                        "CONSTR_NULL" -> {}
                        "CONSTR_DEFAULT" -> default = expr(k["raw_expr"]!!)
                        "CONSTR_CHECK" -> checks += DomainCheckDef(k["conname"]?.str, expr(k["raw_expr"]!!))
                        else -> unsupported("domain constraint ${k["contype"]!!.str}", k)
                    }
                }
                val n = strings(v["domainname"])
                CreateDomain(QName(if (n.size == 2) n[0] else null, n.last()), typeRef(v["typeName"]!!), notNull, default, checks)
            }
            "AlterDomainStmt" -> {
                val n = strings(v["typeName"])
                // PostgreSQL 19 writes the subtype as its enum name (AD_AddConstraint), earlier majors as one letter
                val subtype = v["subtype"]!!.str!!.let { sub -> mapOf("AD_AlterDefault" to "T", "AD_DropNotNull" to "N", "AD_SetNotNull" to "O", "AD_AddConstraint" to "C", "AD_DropConstraint" to "X", "AD_ValidateConstraint" to "V")[sub] ?: sub }
                val action: DomainAction = when (subtype) {
                    "T" -> v["def"]?.let { DomainAction.SetDefault(expr(it)) } ?: DomainAction.DropDefault
                    "N" -> DomainAction.DropNotNull
                    "O" -> DomainAction.SetNotNull
                    "C" -> { val k = v["def"]!!["Constraint"]!!; if (k["contype"]!!.str != "CONSTR_CHECK") unsupported("ALTER DOMAIN ADD ${k["contype"]!!.str}", k); DomainAction.AddCheck(DomainCheckDef(k["conname"]?.str, expr(k["raw_expr"]!!))) }
                    "X" -> DomainAction.DropConstraint(v["name"]!!.str!!, v["missing_ok"]?.let { it is Json.Bool && it.value } ?: false)
                    else -> unsupported("ALTER DOMAIN ${v["subtype"]!!.str}", v)
                }
                AlterDomain(QName(if (n.size == 2) n[0] else null, n.last()), action)
            }
            "CreateEnumStmt" -> strings(v["typeName"]).let { n -> CreateEnum(QName(if (n.size == 2) n[0] else null, n.last()), strings(v["vals"])) }
            "CreateRangeStmt" -> {
                val defs = v["params"]?.items?.map { it["DefElem"]!! } ?: emptyList()
                CreateRange(strings(v["typeName"]).let { n -> QName(if (n.size == 2) n[0] else null, n.last()) }, defs.firstOrNull { it["defname"]?.str == "subtype" }?.let { typeRef(it["arg"]!!["TypeName"]!!) }, defs.map { it["defname"]!!.str!! })
            }
            "CompositeTypeStmt" -> CreateComposite(qname(v["typevar"]!!), v["coldeflist"]?.items?.map { c -> val cd = c["ColumnDef"]!!; cd["colname"]!!.str!! to typeRef(cd["typeName"]!!) } ?: emptyList())
            "AlterEnumStmt" -> {
                if (v["oldVal"] != null) strings(v["typeName"]).let { n -> AlterEnum(QName(if (n.size == 2) n[0] else null, n.last()), v["newVal"]!!.str!!, null, false, false, renameFrom = v["oldVal"]!!.str) } else
                strings(v["typeName"]).let { n -> AlterEnum(QName(if (n.size == 2) n[0] else null, n.last()), v["newVal"]!!.str!!, v["newValNeighbor"]?.str, v["newValIsAfter"]?.let { it is Json.Bool && it.value } ?: false, v["skipIfNewValExists"]?.let { it is Json.Bool && it.value } ?: false) }
            }
            "ViewStmt" -> {
                if (v["options"]?.items?.any { it["DefElem"]!!["defname"]!!.str !in setOf("security_barrier", "security_invoker", "check_option") } == true) unsupported("view options", v)
                CreateView(qname(v["view"]!!), strings(v["aliases"]), select(v["query"]!!["SelectStmt"]!!), v["replace"]?.let { it is Json.Bool && it.value } ?: false, when (v["withCheckOption"]?.str) { "LOCAL_CHECK_OPTION" -> "LOCAL"; "CASCADED_CHECK_OPTION" -> "CASCADED"; else -> null }, persistenceOf(v["view"]!!),
                    v["options"]?.items?.firstOrNull { it["DefElem"]!!["defname"]!!.str == "security_invoker" }?.get("DefElem")?.let { d -> val a = d["arg"]; a == null || (a["String"]?.get("sval")?.str ?: a["Boolean"]?.get("boolval")?.let { b -> if (b is Json.Bool && b.value) "true" else "false" } ?: "true").lowercase() in setOf("true", "on", "1", "yes", "t") } ?: false)
            }
            "CreatePolicyStmt" -> CreatePolicy(v["policy_name"]!!.str!!, qname(v["table"]!!), (v["cmd_name"]?.str ?: "all").uppercase(), v["permissive"]?.let { it is Json.Bool && it.value } ?: false, policyRoles(v["roles"]) ?: listOf("\$public"), v["qual"]?.let(::expr), v["with_check"]?.let(::expr))
            "AlterPolicyStmt" -> AlterPolicy(v["policy_name"]!!.str!!, qname(v["table"]!!), policyRoles(v["roles"]), v["qual"]?.let(::expr), v["with_check"]?.let(::expr))
            "CreateTrigStmt" -> {
                if (v["transitionRels"] != null) unsupported("transition tables", v)
                val timing = (v["timing"] as? Json.Num)?.int ?: 0; val ev = (v["events"] as? Json.Num)?.int ?: 0
                val events = listOfNotNull("INSERT".takeIf { ev and 4 != 0 }, "DELETE".takeIf { ev and 8 != 0 }, "UPDATE".takeIf { ev and 16 != 0 }, "TRUNCATE".takeIf { ev and 32 != 0 })
                val fn = strings(v["funcname"])
                CreateTrigger(v["trigname"]!!.str!!, qname(v["relation"]!!), when { timing and 64 != 0 -> "INSTEAD"; timing and 2 != 0 -> "BEFORE"; else -> "AFTER" }, events,
                    v["columns"]?.let { strings(it) }, v["row"]?.let { it is Json.Bool && it.value } ?: false, v["whenClause"]?.let(::expr), QName(if (fn.size == 2) fn[0] else null, fn.last()),
                    v["args"]?.items?.map { it["String"]?.get("sval")?.str ?: it.toString() } ?: emptyList(), v["replace"]?.let { it is Json.Bool && it.value } ?: false,
                    v["isconstraint"]?.let { it is Json.Bool && it.value } ?: false, v["deferrable"]?.let { it is Json.Bool && it.value } ?: false, v["initdeferred"]?.let { it is Json.Bool && it.value } ?: false, v["constrrel"]?.let { qname(it) })
            }
            "CreateExtensionStmt" -> CreateExtension(v["extname"]!!.str!!, v["if_not_exists"]?.let { it is Json.Bool && it.value } ?: false)
            "CreateTableAsStmt" -> {
                val into = v["into"]!!
                val q = v["query"]!!["SelectStmt"] ?: unsupported("CREATE TABLE AS with this query", v)
                val persistence = persistenceOf(into["rel"]!!)
                CreateTableAs(qname(into["rel"]!!), strings(into["colNames"]), select(q), v["if_not_exists"]?.let { it is Json.Bool && it.value } ?: false, v["objtype"]?.str == "OBJECT_MATVIEW", into["skipData"]?.let { it is Json.Bool && it.value } != true, persistence, onCommit = onCommitOf(into["onCommit"]))
            }
            "RefreshMatViewStmt" -> RefreshMatView(qname(v["relation"]!!), v["concurrent"]?.let { it is Json.Bool && it.value } ?: false, v["skipData"]?.let { it is Json.Bool && it.value } != true)
            "CopyStmt" -> {
                var o = CopyOptions()
                fun str(d: Json): String? = d["arg"]?.let { a -> a["String"]?.get("sval")?.str ?: a["Integer"]?.get("ival")?.let { i -> (i as? Json.Num)?.text } ?: a["Boolean"]?.get("boolval")?.let { b -> if (b is Json.Bool && b.value) "true" else "false" } }
                for (x in v["options"]?.items ?: emptyList()) {
                    val d = x["DefElem"]!!; val name = d["defname"]!!.str!!
                    o = when (name) {
                        "format" -> when (str(d)) { "csv" -> o.copy(csv = true); "text" -> o; "binary" -> o.copy(binary = true); else -> unsupported("COPY format ${str(d)}", d) }
                        "delimiter" -> o.copy(delimiter = str(d)); "null" -> o.copy(nullString = str(d)); "header" -> o.copy(header = str(d) ?: "true"); "quote" -> o.copy(quote = str(d)); "escape" -> o.copy(escape = str(d))
                        "force_not_null" -> o.copy(forceNotNull = strings(d["arg"]?.get("List")?.get("items"))); "force_null" -> o.copy(forceNull = strings(d["arg"]?.get("List")?.get("items")))
                        "force_quote" -> o.copy(forceQuote = if (d["arg"]?.get("A_Star") != null) emptyList() else strings(d["arg"]?.get("List")?.get("items")))
                        "encoding" -> o.copy(encoding = str(d)); "freeze" -> o
                        else -> unsupported("COPY option $name", d)
                    }
                }
                if (v["whereClause"] != null) unsupported("COPY ... WHERE", v)
                val q: Statement? = v["query"]?.let { qn -> qn["SelectStmt"]?.let { select(it) } ?: qn["InsertStmt"]?.let(::insert) ?: qn["UpdateStmt"]?.let(::update) ?: qn["DeleteStmt"]?.let(::delete) ?: qn["MergeStmt"]?.let(::merge) }
                val target = when { v["is_program"]?.let { it is Json.Bool && it.value } == true -> "PROGRAM"; v["filename"] != null -> "FILE"; v["is_from"]?.let { it is Json.Bool && it.value } == true -> "STDIN"; else -> "STDOUT" }
                Copy(v["relation"]?.let { qname(it) }, strings(v["attlist"]), q, v["is_from"]?.let { it is Json.Bool && it.value } ?: false, target, o)
            }
            "DeclareCursorStmt" -> {
                val o = (v["options"] as? Json.Num)?.int ?: 0
                if (o and 1 != 0) unsupported("BINARY cursors", v)
                DeclareCursor(v["portalname"]!!.str!!, select(v["query"]!!["SelectStmt"] ?: unsupported("this kind of cursor query", v)), if (o and 2 != 0) true else if (o and 4 != 0) false else null, o and 32 != 0)
            }
            "FetchStmt" -> Fetch(v["portalname"]!!.str!!, when (v["direction"]!!.str) { "FETCH_FORWARD" -> "FORWARD"; "FETCH_BACKWARD" -> "BACKWARD"; "FETCH_ABSOLUTE" -> "ABSOLUTE"; else -> "RELATIVE" },
                ((v["howMany"] as? Json.Num)?.text?.toLong() ?: 0L).takeIf { it != Long.MAX_VALUE }, v["ismove"]?.let { it is Json.Bool && it.value } ?: false)
            "ClosePortalStmt" -> ClosePortal(v["portalname"]?.str)
            "ConstraintsSetStmt" -> SetConstraints(v["constraints"]?.items?.map { qname(it["RangeVar"]!!) }, v["deferred"]?.let { it is Json.Bool && it.value } ?: false)
            "CreateSchemaStmt" -> {
                if (v["schemaElts"] != null) unsupported("CREATE SCHEMA with embedded statements", v)
                CreateSchema(v["schemaname"]?.str ?: roleName(v["authrole"]!!), v["if_not_exists"]?.let { it is Json.Bool && it.value } ?: false, v["authrole"]?.let(::roleName))
            }
            "AlterObjectSchemaStmt" -> if (v["objectType"]!!.str == "OBJECT_TSCONFIGURATION") { val p = strings(v["object"]!!["List"]!!["items"]); AlterTsConfig(QName(if (p.size == 2) p[0] else null, p.last()), "SCHEMA", v["newschema"]!!.str!!, v["missing_ok"]?.let { it is Json.Bool && it.value } ?: false) } else if (v["objectType"]!!.str == "OBJECT_OPERATOR") AlterOperator(operatorRef(v["object"]!!["ObjectWithArgs"]!!), "SCHEMA", v["newschema"]!!.str!!) else if (v["objectType"]!!.str == "OBJECT_COLLATION") { val p = strings(v["object"]!!["List"]!!["items"]); AlterCollation(QName(if (p.size == 2) p[0] else null, p.last()), "SCHEMA", v["newschema"]!!.str, v["missing_ok"]?.let { it is Json.Bool && it.value } ?: false) } else if (v["objectType"]!!.str == "OBJECT_STATISTIC_EXT") { val p = strings(v["object"]!!["List"]!!["items"]); AlterStatistics(QName(if (p.size == 2) p[0] else null, p.last()), "SCHEMA", v["newschema"]!!.str, null, v["missing_ok"]?.let { it is Json.Bool && it.value } ?: false) } else if (v["objectType"]!!.str == "OBJECT_EXTENSION") SetSchema("EXTENSION", QName(null, v["object"]!!["String"]!!["sval"]!!.str!!), v["newschema"]!!.str!!, false) else SetSchema(when (v["objectType"]!!.str) { "OBJECT_TABLE", "OBJECT_FOREIGN_TABLE" -> "TABLE"; "OBJECT_VIEW" -> "VIEW"; "OBJECT_SEQUENCE" -> "SEQUENCE"; else -> unsupported("SET SCHEMA of ${v["objectType"]!!.str}", v) }, qname(v["relation"]!!), v["newschema"]!!.str!!, v["missing_ok"]?.let { it is Json.Bool && it.value } ?: false)
            "CreateRoleStmt" -> CreateRole(v["role"]!!.str!!, roleOptions(v["options"]), when (v["stmt_type"]?.str) { "ROLESTMT_USER" -> "USER"; "ROLESTMT_GROUP" -> "GROUP"; else -> "ROLE" })
            "AlterRoleStmt" -> alterRole(v)
            "AlterFunctionStmt" -> alterFunction(v)
            "DropRoleStmt" -> DropRole(v["roles"]!!.items.map { it["RoleSpec"]!!.let { r -> if (r["roletype"]?.str == "ROLESPEC_CSTRING") r["rolename"]!!.str!! else "\$special" } }, v["missing_ok"]?.let { it is Json.Bool && it.value } ?: false)
            "GrantStmt" -> grant(v)
            "GrantRoleStmt" -> {
                val isGrant = v["is_grant"]?.let { it is Json.Bool && it.value } ?: false
                fun opt(n: String): Boolean? = v["opt"]?.items?.firstOrNull { it["DefElem"]?.get("defname")?.str == n }?.get("DefElem")?.get("arg")?.get("Boolean")?.get("boolval")?.let { it is Json.Bool && it.value }
                GrantRole(isGrant, v["granted_roles"]!!.items.map { it["AccessPriv"]!!["priv_name"]!!.str!! }, v["grantee_roles"]!!.items.map(::roleName), opt("admin"), opt("inherit"), opt("set"), v["behavior"]?.str == "DROP_CASCADE", v["grantor"]?.let(::roleName))
            }
            "AlterDefaultPrivilegesStmt" -> {
                val opts = v["options"]?.items ?: emptyList()
                fun list(n: String) = opts.firstOrNull { it["DefElem"]?.get("defname")?.str == n }?.get("DefElem")?.get("arg")?.get("List")?.get("items")?.items
                AlterDefaultPrivileges(list("roles")?.map(::roleName) ?: emptyList(), list("schemas")?.map { it["String"]!!["sval"]!!.str!! } ?: emptyList(), grant(v["action"]!!))
            }
            "CreateFunctionStmt" -> createFunction(v)
            "DoStmt" -> {
                var body: String? = null; var lang = "plpgsql"
                for (o in v["args"]?.items ?: emptyList()) { val d = o["DefElem"]!!; when (d["defname"]!!.str) { "as" -> body = d["arg"]?.get("String")?.get("sval")?.str; "language" -> lang = d["arg"]?.get("String")?.get("sval")?.str!!.lowercase() } }
                Do(lang, body ?: unsupported("DO without a body", v))
            }
            "CallStmt" -> { val fc = v["funccall"]!!; val names = strings(fc["funcname"]); Call(QName(if (names.size == 2) names[0] else null, names.last()), fc["args"]?.items?.map(::expr) ?: emptyList()) }
            "LockStmt" -> Utility("LOCK", v["relations"]!!.items.map { qname(it["RangeVar"]!!) }, null, (v["mode"] as? Json.Num)?.int ?: 8, v["nowait"]?.let { it is Json.Bool && it.value } ?: false)
            "ReindexStmt" -> Utility("REINDEX " + v["kind"]!!.str!!.removePrefix("REINDEX_OBJECT_"), listOfNotNull(v["relation"]?.let(::qname)), v["name"]?.str)
            "ClusterStmt" -> Utility("CLUSTER", listOfNotNull(v["relation"]?.let(::qname)), v["indexname"]?.str)
            "RepackStmt" -> {          // PostgreSQL 19 parses CLUSTER as one form of REPACK
                if (v["command"]?.str != "REPACK_COMMAND_CLUSTER") unsupported("REPACK", v)
                Utility("CLUSTER", listOfNotNull(v["relation"]?.get("relation")?.let(::qname)), v["indexname"]?.str)
            }
            "CheckPointStmt" -> Utility("CHECKPOINT")
            "CreateTableSpaceStmt" -> Utility("CREATE TABLESPACE", name = v["tablespacename"]!!.str)
            "VacuumStmt" -> Maintenance(v["is_vacuumcmd"]?.let { it is Json.Bool && it.value } ?: false, v["rels"]?.items?.mapNotNull { r -> r["VacuumRelation"]?.get("relation")?.let(::qname) } ?: emptyList())
            "CommentStmt" -> v["object"].let { o -> val fn = o?.get("ObjectWithArgs")?.let(::functionRef); Comment(v["objtype"]!!.str!!, fn?.first?.let { q -> listOfNotNull(q.schema, q.name) } ?: o?.get("List")?.get("items")?.let(::commentNames) ?: o?.get("String")?.get("sval")?.str?.let { listOf(it) } ?: o?.get("TypeName")?.get("names")?.let(::strings) ?: emptyList(), v["comment"]?.str, fn?.second ?: (if (v["objtype"]?.str == "OBJECT_CAST") o?.get("List")?.get("items")?.items?.mapNotNull { it["TypeName"]?.let(::typeRef) } else null)) }
            "DiscardStmt" -> Discard(when (v["target"]!!.str) { "DISCARD_ALL" -> "ALL"; "DISCARD_PLANS" -> "PLANS"; "DISCARD_SEQUENCES" -> "SEQUENCES"; "DISCARD_TEMP" -> "TEMP"; else -> unsupported("DISCARD", v) })
            "DeallocateStmt" -> Deallocate(v["name"]?.str)
            "DefineStmt" -> {
                if (v["kind"]?.str == "OBJECT_TSCONFIGURATION") {
                    val parts = strings(v["defnames"]); val opts = LinkedHashMap<String, String>()
                    for (d in v["definition"]?.items ?: emptyList()) { val e = d["DefElem"]!!; val arg = e["arg"]
                        opts[e["defname"]!!.str!!.lowercase()] = when { arg == null -> "true"; arg["List"] != null -> strings(arg["List"]!!["items"]).joinToString("."); arg["TypeName"] != null -> strings(arg["TypeName"]!!["names"]).joinToString("."); arg["String"] != null -> arg["String"]!!["sval"]!!.str!!; else -> "?" } }
                    return CreateTsConfig(QName(if (parts.size == 2) parts[0] else null, parts.last()), opts)
                }
                if (v["kind"]?.str == "OBJECT_COLLATION") return createCollation(v)
                if (v["kind"]?.str == "OBJECT_OPERATOR") return createOperator(v)
                if (v["kind"]?.str != "OBJECT_AGGREGATE") unsupported(k, v)
                val parts = strings(v["defnames"])
                val args = v["args"]?.items?.firstOrNull()?.get("List")?.get("items")?.items?.map { typeRef(it["FunctionParameter"]!!["argType"]!!) } ?: emptyList()
                val opts = LinkedHashMap<String, String>()
                for (d in v["definition"]?.items ?: emptyList()) {
                    val e = d["DefElem"]!!; val name = e["defname"]!!.str!!.lowercase()
                    val arg = e["arg"]
                    opts[name] = when {
                        arg == null -> "true"
                        arg["TypeName"] != null -> strings(arg["TypeName"]!!["names"]).last() + (if (arg["TypeName"]!!["arrayBounds"] != null) "[]" else "")
                        arg["String"] != null -> arg["String"]!!["sval"]!!.str!!
                        arg["Integer"] != null -> (arg["Integer"]!!["ival"] as? Json.Num)?.text ?: "0"
                        else -> unsupported("aggregate option $name", e)
                    }
                }
                CreateAggregate(QName(if (parts.size == 2) parts[0] else null, parts.last()), args, opts, v["replace"]?.let { it is Json.Bool && it.value } ?: false)
            }
            "PrepareStmt" -> Prepare(v["name"]!!.str!!, v["argtypes"]?.items?.map { typeRef(it["TypeName"]!!) } ?: emptyList(), statement(v["query"]!!))
            "ExecuteStmt" -> ExecutePrepared(v["name"]!!.str!!, v["params"]?.items?.map(::expr) ?: emptyList())
            "ListenStmt" -> Listen(v["conditionname"]!!.str!!)
            "UnlistenStmt" -> Unlisten(v["conditionname"]?.str)
            "NotifyStmt" -> Notify(v["conditionname"]!!.str!!, v["payload"]?.str)
            else -> unsupported(k, v)
        }
    }

    // ---- names and types -------------------------------------------------------------------------------------------------------------

    /** The names in the object of COMMENT ON: strings, and for `CONSTRAINT c ON DOMAIN d` the domain's type name first. */
    private fun commentNames(list: Json): List<String> = list.items.flatMap { it["String"]?.let { n -> listOf(n["sval"]!!.str!!) } ?: strings(it["TypeName"]?.get("names")) }

    private fun strings(list: Json?): List<String> = list?.items?.map { it["String"]!!["sval"]!!.str!! } ?: emptyList()

    private fun qname(rel: Json): QName = QName(rel["schemaname"]?.str, rel["relname"]!!.str!!)

    private fun typeRef(t: Json, allowPercentType: Boolean = false): TypeRef {
        var names = strings(t["names"])
        if (names.size == 2 && names[0] == "pg_catalog") names = listOf(names[1])
        val pct = t["pct_type"]?.let { it is Json.Bool && it.value } == true          // `table.column%TYPE`: the name is kept with a marker and resolved against the catalog
        if (pct && !allowPercentType) unsupported("%TYPE here (it is accepted as the return type of a function)", t)
        if (names.size !in 1..(if (pct) 3 else 2)) unsupported("type ${names.joinToString(".")}", t)
        val mods = t["typmods"]?.items?.map { m -> m["A_Const"]?.let { c -> if (c["ival"] == null) 0 else c["ival"]?.get("ival")?.let { (it as Json.Num).int } ?: (if (c["ival"] is Json.Obj && (c["ival"] as Json.Obj).fields.isEmpty()) 0 else null) } ?: unsupported("type modifier", t) } ?: emptyList()
        return TypeRef(names.joinToString(".").lowercase() + (if (pct) "%type" else ""), mods, t["arrayBounds"] != null)
    }

    // ---- DDL -------------------------------------------------------------------------------------------------------------------------

    /** `HANDLER f` / `NO HANDLER` (the same for VALIDATOR) among the function options of a foreign-data wrapper. */
    private fun fdwFunction(v: Json, which: String): FdwFunction {
        val option = v["func_options"]?.items?.map { it.need("DefElem") }?.firstOrNull { it["defname"]?.str == which }
            ?: return FdwFunction(false, null)
        val names = option["arg"]?.get("List")?.get("items")?.let { strings(it) } ?: return FdwFunction(true, null)
        return FdwFunction(true, QName(if (names.size == 2) names[0] else null, names.last()))
    }

    /** An `OPTIONS (...)` list: names with their text values and, in an ALTER, ADD, SET or DROP. */
    private fun publicationItems(list: Json?): List<PublicationItem> = list?.items.orEmpty().map { item ->
        val spec = item.need("PublicationObjSpec")
        when (spec["pubobjtype"]?.str) {
            "PUBLICATIONOBJ_TABLES_IN_SCHEMA" -> PublicationItem("SCHEMA", null, spec["name"]?.str, true)
            "PUBLICATIONOBJ_TABLES_IN_CUR_SCHEMA" -> PublicationItem("CURRENT_SCHEMA", null, null, true)
            else -> {
                val table = spec.need("pubtable")
                val relation = table.need("relation")
                val columns = table["columns"]?.items?.map { it.need("String").need("sval").str.orEmpty() }
                PublicationItem(
                    "TABLE", qname(relation), null, relation["inh"]?.let { it is Json.Bool && it.value } ?: false,
                    table["whereClause"]?.let { expr(it) }, columns,
                )
            }
        }
    }

    private fun publicationOptions(list: Json?): List<PublicationOption> = list?.items.orEmpty().map { item ->
        val option = item.need("DefElem")
        val arg = option["arg"]
        val integer = arg?.get("Integer")
        val value = arg?.get("String")?.get("sval")?.str ?: integer?.let { (it["ival"] as? Json.Num)?.int?.toString() ?: "0" }
        PublicationOption(option["defname"]?.str.orEmpty(), value)
    }

    private fun foreignOptions(list: Json?): List<ForeignOption> = list?.items.orEmpty().map { item ->
        val option = item.need("DefElem")
        val action = when (option["defaction"]?.str) {
            "DEFELEM_ADD" -> "ADD"
            "DEFELEM_SET" -> "SET"
            "DEFELEM_DROP" -> "DROP"
            else -> null
        }
        ForeignOption(option["defname"]?.str.orEmpty(), option["arg"]?.get("String")?.get("sval")?.str, action)
    }

    private fun createForeignTable(v: Json): CreateTable {
        val base = v.need("base")
        val columnOptions = base["tableElts"]?.items.orEmpty().mapNotNull { element ->
            val column = element["ColumnDef"] ?: return@mapNotNull null
            val options = foreignOptions(column["fdwoptions"])
            if (options.isEmpty()) null else column["colname"]?.str.orEmpty() to options
        }.toMap()
        return createTable(base).copy(
            foreignServer = v.need("servername").str.orEmpty(), foreignOptions = foreignOptions(v["options"]), columnOptions = columnOptions,
        )
    }

    private fun truncate(v: Json): Truncate {
        val relations = v.need("relations").items.map { it.need("RangeVar") }
        val restartIdentity = v["restart_seqs"]?.let { it is Json.Bool && it.value } ?: false
        val only = relations.withIndex().filter { it.value["inh"] == null }.map { it.index }.toSet()
        return Truncate(relations.map(::qname), restartIdentity, v["behavior"]?.str == "DROP_CASCADE", only)
    }

    private fun createTable(v: Json): CreateTable {
        if (v["ofTypename"] != null) unsupported("typed tables", v)
        val inherits = if (v["partbound"] != null) emptyList() else v["inhRelations"]?.items?.map { qname(it.need("RangeVar")) }.orEmpty()
        val partitionBy = v["partspec"]?.let { ps ->
            if (ps["partParams"]!!.items.any { it["PartitionElem"]!!["name"] == null }) unsupported("partition keys that are expressions", ps)
            PartitionSpec(when (ps["strategy"]!!.str) { "PARTITION_STRATEGY_RANGE" -> "RANGE"; "PARTITION_STRATEGY_LIST" -> "LIST"; else -> "HASH" }, ps["partParams"]!!.items.map { it["PartitionElem"]!!["name"]!!.str!! })
        }
        val partitionOf = v["partbound"]?.let { qname(v["inhRelations"]!!.items.single()["RangeVar"]!!) }
        val bound = v["partbound"]?.let(::partitionBound)
        val persistence = persistenceOf(v["relation"]!!)
        val cols = ArrayList<ColumnDef>(); val cons = ArrayList<TableConstraint>(); val likes = ArrayList<TableLike>()
        for (e in v["tableElts"]?.items ?: emptyList()) {
            val (k, c) = kind(e)
            when (k) {
                "TableLikeClause" -> likes += TableLike(qname(c["relation"]!!), (c["options"] as? Json.Num)?.int ?: 0, cols.size)
                "ColumnDef" -> cols += columnDef(c)
                "Constraint" -> cons += tableConstraint(c)
                else -> unsupported("table element $k", c)
            }
        }
        for (nn in cons.filterIsInstance<TableConstraint.NotNull>()) {          // a table-level NOT NULL is the same as one written on the column
            val i = cols.indexOfFirst { it.name == nn.column }.also { if (it < 0) unsupported("NOT NULL on a column the table does not define", v) }
            cols[i] = cols[i].copy(notNull = true, notNullName = nn.name ?: cols[i].notNullName)
        }
        cons.removeAll { it is TableConstraint.NotNull }
        return CreateTable(qname(v["relation"]!!), cols, cons, v["if_not_exists"]?.let { it is Json.Bool && it.value } ?: false, partitionBy, partitionOf, bound, persistence, onCommitOf(v["oncommit"]), likes, inherits)
    }

    private fun partitionBound(b: Json): PartitionBoundSpec = PartitionBoundSpec(when (b["strategy"]?.str) { "r" -> "RANGE"; "l" -> "LIST"; "h" -> "HASH"; else -> null }, b["is_default"]?.let { it is Json.Bool && it.value } ?: false,
        b["lowerdatums"]?.items?.map(::expr) ?: emptyList(), b["upperdatums"]?.items?.map(::expr) ?: emptyList(), b["listdatums"]?.items?.map(::expr) ?: emptyList(),
        (b["modulus"] as? Json.Num)?.int, (b["remainder"] as? Json.Num)?.int ?: if (b["modulus"] != null) 0 else null)

    private fun columnDef(c: Json): ColumnDef {
        var notNull = false; var default: Expr? = null; var pk = false; var unique = false; var identity: Identity? = null; var fk: TableConstraint.ForeignKey? = null; var check: Expr? = null; var generated: Expr? = null
        var pkName: String? = null; var uniqueName: String? = null; var checkName: String? = null; var notNullName: String? = null
        var last = ""; var fkDeferrable = false; var fkDeferred = false; var keyDeferrable = false; var keyDeferred = false
        val colName = c["colname"]!!.str!!
        for (con in c["constraints"]?.items ?: emptyList()) {
            val k = con["Constraint"]!!
            when (k["contype"]!!.str) {
                "CONSTR_NOTNULL" -> { notNull = true; notNullName = k["conname"]?.str; if (flag(k, "is_no_inherit")) unsupported("NOT NULL ... NO INHERIT", k); if (flag(k, "skip_validation")) unsupported("NOT NULL ... NOT VALID", k) }
                "CONSTR_NULL" -> {}
                "CONSTR_DEFAULT" -> default = expr(k["raw_expr"]!!)
                "CONSTR_PRIMARY" -> { pk = true; pkName = k["conname"]?.str; last = "key" }
                "CONSTR_UNIQUE" -> { unique = true; uniqueName = k["conname"]?.str; last = "key" }
                "CONSTR_ATTR_DEFERRABLE", "CONSTR_ATTR_NOT_DEFERRABLE", "CONSTR_ATTR_DEFERRED", "CONSTR_ATTR_IMMEDIATE" -> {
                    val t = k["contype"]!!.str
                    val deferrable = t == "CONSTR_ATTR_DEFERRABLE" || t == "CONSTR_ATTR_DEFERRED"
                    when (last) {
                        "fk" -> { if (t == "CONSTR_ATTR_DEFERRABLE" || t == "CONSTR_ATTR_NOT_DEFERRABLE") fkDeferrable = deferrable else { fkDeferred = t == "CONSTR_ATTR_DEFERRED"; if (fkDeferred) fkDeferrable = true } }
                        "key" -> { if (t == "CONSTR_ATTR_DEFERRABLE" || t == "CONSTR_ATTR_NOT_DEFERRABLE") keyDeferrable = deferrable else { keyDeferred = t == "CONSTR_ATTR_DEFERRED"; if (keyDeferred) keyDeferrable = true } }
                        else -> unsupported("deferral attribute on this column constraint", k)
                    }
                }
                "CONSTR_IDENTITY" -> identity = Identity(if (k["generated_when"]?.str == "a") IdentityKind.ALWAYS else IdentityKind.BY_DEFAULT, seqOptions(k["options"]))
                "CONSTR_FOREIGN" -> { fk = foreignKey(k, listOf(colName)); last = "fk" }
                "CONSTR_CHECK" -> { check = expr(k["raw_expr"]!!); checkName = k["conname"]?.str }
                "CONSTR_GENERATED" -> generated = expr(k["raw_expr"]!!)
                else -> unsupported("column constraint ${k["contype"]!!.str}", k)
            }
        }
        val collation = c["collClause"]?.let { strings(it["collname"]).lastOrNull() }
        return ColumnDef(colName, c["typeName"]?.let { typeRef(it) } ?: TypeRef(""), notNull || pk || identity != null, default, pk, unique, identity, fk?.copy(deferrable = fkDeferrable, initiallyDeferred = fkDeferred), check, generated, keyDeferrable, keyDeferred, pkName, uniqueName, checkName, collation, notNullName)
    }

    private fun tableConstraint(k: Json): TableConstraint = when (k["contype"]!!.str) {
        "CONSTR_PRIMARY" -> TableConstraint.PrimaryKey(strings(k["keys"]), k["conname"]?.str, flag(k, "deferrable"), flag(k, "initdeferred"), k["indexname"]?.str)
        "CONSTR_UNIQUE" -> TableConstraint.Unique(strings(k["keys"]), k["conname"]?.str, flag(k, "deferrable"), flag(k, "initdeferred"), k["indexname"]?.str)
        "CONSTR_FOREIGN" -> foreignKey(k, strings(k["fk_attrs"]))
        "CONSTR_CHECK" -> TableConstraint.Check(expr(k["raw_expr"]!!), k["conname"]?.str)
        "CONSTR_NOTNULL" -> { if (flag(k, "is_no_inherit")) unsupported("NOT NULL ... NO INHERIT", k); if (flag(k, "skip_validation")) unsupported("NOT NULL ... NOT VALID", k); TableConstraint.NotNull(strings(k["keys"]).single(), k["conname"]?.str) }
        "CONSTR_EXCLUSION" -> TableConstraint.Exclusion(k["exclusions"]!!.items.map { ex ->
            val parts = ex["List"]!!["items"]!!.items
            val el = parts[0]["IndexElem"]!!
            ExclusionElem(if (el["expr"] != null) expr(el["expr"]!!) else Expr.ColumnRef(null, el["name"]!!.str!!), strings(parts[1]["List"]!!["items"]).last())
        }, k["access_method"]?.str ?: "btree", k["where_clause"]?.let(::expr), k["conname"]?.str, flag(k, "deferrable") || flag(k, "initdeferred"), flag(k, "initdeferred"))
        else -> unsupported("table constraint ${k["contype"]!!.str}", k)
    }

    private fun flag(k: Json, name: String) = k[name]?.let { it is Json.Bool && it.value } ?: false

    private fun fkAction(s: String?): FkAction = when (s) { "r" -> FkAction.RESTRICT; "c" -> FkAction.CASCADE; "n" -> FkAction.SET_NULL; "d" -> FkAction.SET_DEFAULT; else -> FkAction.NO_ACTION }

    private fun foreignKey(k: Json, columns: List<String>): TableConstraint.ForeignKey {
        if (k["fk_matchtype"]?.str == "f") unsupported("MATCH FULL", k)
        return TableConstraint.ForeignKey(columns, qname(k["pktable"]!!), strings(k["pk_attrs"]), fkAction(k["fk_del_action"]?.str), fkAction(k["fk_upd_action"]?.str), k["conname"]?.str, flag(k, "deferrable") || flag(k, "initdeferred"), flag(k, "initdeferred"))
    }

    private fun seqOptions(list: Json?): SequenceOptions {
        var o = SequenceOptions()
        for (d in list?.items ?: emptyList()) {
            val def = d["DefElem"]!!
            val num = (def["arg"]?.get("Integer")?.get("ival") as? Json.Num)?.long ?: (def["arg"]?.get("Float")?.get("fval")?.str?.toLongOrNull()) ?: if (def["arg"]?.get("Integer") != null) 0L else null     // libpg_query leaves a zero out
            o = when (def["defname"]!!.str) {
                "start" -> o.copy(start = num); "increment" -> o.copy(increment = num); "minvalue" -> o.copy(min = num); "maxvalue" -> o.copy(max = num)
                "cycle" -> o.copy(cycle = (def["arg"]?.get("Boolean")?.get("boolval") as? Json.Bool)?.value ?: false, cycleGiven = true)
                "owned_by" -> o.copy(ownedBy = strings(def["arg"]?.get("List")?.get("items")).let { if (it.size == 1 && it[0].equals("none", true)) emptyList() else it })
                "cache" -> o.copy(cache = num)
                "as" -> o.copy(dataType = when (strings(def["arg"]?.get("TypeName")?.get("names")).lastOrNull()) {
                    "int2", "smallint" -> "smallint"; "int4", "int", "integer" -> "integer"; "int8", "bigint" -> "bigint"
                    else -> throw UnsupportedSyntax("sequence type must be smallint, integer, or bigint", location(def)) })
                else -> unsupported("sequence option ${def["defname"]!!.str}", def)
            }
        }
        return o
    }

    private fun alterSequence(v: Json): AlterSequence {
        var restart: Long? = null; var sawRestart = false
        val others = ArrayList<Json>()
        for (d in v["options"]?.items ?: emptyList()) {
            val def = d["DefElem"]!!
            if (def["defname"]!!.str == "restart") { sawRestart = true; restart = (def["arg"]?.get("Integer")?.get("ival") as? Json.Num)?.long } else others += d
        }
        return AlterSequence(qname(v["sequence"]!!), sawRestart, restart, seqOptions(Json.Arr(others)), v["missing_ok"]?.let { it is Json.Bool && it.value } ?: false)
    }

    private fun createIndex(v: Json): CreateIndex {
        val unique = v["unique"]?.let { it is Json.Bool && it.value } ?: false
        // only btree can enforce uniqueness; for the other methods (hash, gin, gist, brin, spgist) the index is recorded and answers equality lookups
        if (unique && v["accessMethod"]?.str.let { it != null && it != "btree" }) unsupported("unique index method ${v["accessMethod"]!!.str}", v)
        // INCLUDE columns, sort direction, NULLS ordering and operator classes change which queries an index can serve, never what a query answers or what is unique
        val keys = v["indexParams"]!!.items.map { p ->
            val e = p["IndexElem"]!!
            if (e["collation"] != null) unsupported("index collation", e)
            IndexKey(e["name"]?.str, e["expr"]?.let(::expr))
        }
        return CreateIndex(v["idxname"]?.str, qname(v["relation"]!!), keys, v["unique"]?.let { it is Json.Bool && it.value } ?: false, v["if_not_exists"]?.let { it is Json.Bool && it.value } ?: false, v["whereClause"]?.let(::expr))
    }

    private fun alterTable(v: Json): AlterTable {
        val matview = v["objtype"]?.str in setOf("OBJECT_MATVIEW", "OBJECT_VIEW") &&
            v.need("cmds").items.all { it.need("AlterTableCmd")["subtype"]?.str == "AT_ReplicaIdentity" }
        if (!matview && v["objtype"]?.str != "OBJECT_TABLE" && v["objtype"]?.str != "OBJECT_FOREIGN_TABLE") {
            unsupported("ALTER ${v["objtype"]?.str}", v)
        }
        val cmds = v["cmds"]!!.items.map { c ->
            val cmd = c["AlterTableCmd"]!!
            val missing = cmd["missing_ok"]?.let { it is Json.Bool && it.value } ?: false
            when (cmd["subtype"]!!.str) {
                "AT_AddColumn" -> AlterCommand.AddColumn(columnDef(cmd["def"]!!["ColumnDef"]!!), missing)
                "AT_DropColumn" -> AlterCommand.DropColumn(cmd["name"]!!.str!!, missing, cmd["behavior"]?.str == "DROP_CASCADE")
                "AT_AttachPartition" -> { val pc = cmd["def"]!!["PartitionCmd"]!!; AlterCommand.AttachPartition(qname(pc["name"]!!), partitionBound(pc["bound"]!!)) }
                "AT_DetachPartition" -> { val pc = cmd["def"]!!["PartitionCmd"]!!; if (pc["concurrent"]?.let { it is Json.Bool && it.value } == true) unsupported("DETACH PARTITION CONCURRENTLY", pc); AlterCommand.DetachPartition(qname(pc["name"]!!)) }
                "AT_AddConstraint" -> AlterCommand.AddConstraint(tableConstraint(cmd["def"]!!["Constraint"]!!))
                "AT_DropConstraint" -> AlterCommand.DropConstraint(cmd["name"]!!.str!!, missing)
                "AT_DropCluster", "AT_SetStatistics", "AT_SetStorage", "AT_SetCompression", "AT_SetRelOptions", "AT_ResetRelOptions", "AT_SetOptions", "AT_ResetOptions" -> AlterCommand.Ignored(cmd["subtype"]!!.str!!)
                "AT_EnableTrig", "AT_EnableAlwaysTrig", "AT_EnableReplicaTrig" -> AlterCommand.TriggerState(cmd["name"]!!.str, true)
                "AT_DisableTrig" -> AlterCommand.TriggerState(cmd["name"]!!.str, false)
                "AT_EnableTrigAll", "AT_EnableTrigUser" -> AlterCommand.TriggerState(null, true)
                "AT_DisableTrigAll", "AT_DisableTrigUser" -> AlterCommand.TriggerState(null, false)
                "AT_ClusterOn" -> AlterCommand.ClusterOn(cmd["name"]!!.str!!)
                "AT_ReplicaIdentity" -> {
                    val identity = cmd.need("def").need("ReplicaIdentityStmt")
                    AlterCommand.ReplicaIdentity(identity.need("identity_type").str.orEmpty().single(), identity["name"]?.str)
                }
                "AT_EnableRowSecurity" -> AlterCommand.RowSecurity("ENABLE")
                "AT_DisableRowSecurity" -> AlterCommand.RowSecurity("DISABLE")
                "AT_ForceRowSecurity" -> AlterCommand.RowSecurity("FORCE")
                "AT_NoForceRowSecurity" -> AlterCommand.RowSecurity("NO_FORCE")
                "AT_SetLogged" -> AlterCommand.SetLogged(true)
                "AT_SetUnLogged" -> AlterCommand.SetLogged(false)
                "AT_SetNotNull" -> AlterCommand.SetNotNull(cmd["name"]!!.str!!)
                "AT_AddIdentity" -> { val k = cmd["def"]!!["Constraint"]!!; AlterCommand.AddIdentity(cmd["name"]!!.str!!, if (k["generated_when"]?.str == "a") IdentityKind.ALWAYS else IdentityKind.BY_DEFAULT, seqOptions(k["options"])) }
                "AT_SetIdentity" -> {
                    var kind: IdentityKind? = null; var restart = false; var restartWith: Long? = null
                    val rest = ArrayList<Json>()
                    for (d in cmd["def"]?.get("List")?.get("items")?.items ?: emptyList()) {
                        val de = d["DefElem"]!!
                        when (de["defname"]!!.str) {
                            "generated" -> kind = if ((de["arg"]?.get("Integer")?.get("ival") as? Json.Num)?.int == 'a'.code) IdentityKind.ALWAYS else IdentityKind.BY_DEFAULT
                            "restart" -> { restart = true; restartWith = (de["arg"]?.get("Integer")?.get("ival") as? Json.Num)?.long ?: if (de["arg"]?.get("Integer") != null) 0L else de["arg"]?.get("Float")?.get("fval")?.str?.toLongOrNull() }
                            "sequence_name" -> throw InvalidSyntax("invalid sequence option SEQUENCE NAME")
                            else -> rest += d
                        }
                    }
                    AlterCommand.SetIdentity(cmd["name"]!!.str!!, kind, seqOptions(Json.Arr(rest)), restart, restartWith)
                }
                "AT_DropIdentity" -> AlterCommand.DropIdentity(cmd["name"]!!.str!!, missing)
                "AT_DropNotNull" -> AlterCommand.DropNotNull(cmd["name"]!!.str!!)
                "AT_AlterColumnType" -> { val cd = cmd["def"]!!["ColumnDef"]!!; AlterCommand.AlterType(cmd["name"]!!.str!!, typeRef(cd["typeName"]!!), cd["raw_default"]?.let(::expr), cd["collClause"]?.let { strings(it["collname"]).lastOrNull() }) }
                "AT_GenericOptions" -> AlterCommand.ForeignOptions(foreignOptions(cmd.need("def").get("List")?.get("items")))
                "AT_AlterColumnGenericOptions" ->
                    AlterCommand.ColumnForeignOptions(cmd.need("name").str.orEmpty(), foreignOptions(cmd.need("def").get("List")?.get("items")))
                "AT_AddInherit" -> AlterCommand.Inherit(qname(cmd.need("def").need("RangeVar")))
                "AT_DropInherit" -> AlterCommand.NoInherit(qname(cmd.need("def").need("RangeVar")))
                "AT_ColumnDefault" -> AlterCommand.SetDefault(cmd["name"]!!.str!!, cmd["def"]?.let(::expr))
                else -> unsupported("ALTER TABLE ${cmd["subtype"]!!.str}", cmd)
            }
        }
        return AlterTable(qname(v["relation"]!!), cmds, v["missing_ok"]?.let { it is Json.Bool && it.value } ?: false, v.need("relation")["inh"] == null,
            v["objtype"]?.str == "OBJECT_FOREIGN_TABLE")
    }

    private fun rename(v: Json): Statement {
        if (v["renameType"]?.str == "OBJECT_SCHEMA") return RenameSchema(v["subname"]!!.str!!, v["newname"]!!.str!!)
        if (v["renameType"]?.str == "OBJECT_TSCONFIGURATION") { val p = strings(v["object"]!!["List"]!!["items"]); return AlterTsConfig(QName(if (p.size == 2) p[0] else null, p.last()), "RENAME", v["newname"]!!.str!!, v["missing_ok"]?.let { it is Json.Bool && it.value } ?: false) }
        if (v["renameType"]?.str == "OBJECT_COLLATION") { val p = strings(v["object"]!!["List"]!!["items"]); return AlterCollation(QName(if (p.size == 2) p[0] else null, p.last()), "RENAME", v["newname"]!!.str, v["missing_ok"]?.let { it is Json.Bool && it.value } ?: false) }
        if (v["renameType"]?.str == "OBJECT_STATISTIC_EXT") { val p = strings(v["object"]!!["List"]!!["items"]); return AlterStatistics(QName(if (p.size == 2) p[0] else null, p.last()), "RENAME", v["newname"]!!.str, null, v["missing_ok"]?.let { it is Json.Bool && it.value } ?: false) }
        if (v["renameType"]?.str == "OBJECT_ROLE") return RenameRole(v["subname"]!!.str!!, v["newname"]!!.str!!)
        if (v["renameType"]?.str == "OBJECT_FUNCTION" || v["renameType"]?.str == "OBJECT_PROCEDURE") { val (n, a, _) = functionRef(v["object"]!!["ObjectWithArgs"]!!); return RenameFunction(v["renameType"]!!.str == "OBJECT_PROCEDURE", n, a, v["newname"]!!.str!!) }
        val missing0 = v["missing_ok"]?.let { it is Json.Bool && it.value } ?: false
        if (v["renameType"]?.str == "OBJECT_PUBLICATION") {
            return RenameAny("PUBLICATION", QName(null, v.need("object").need("String").need("sval").str.orEmpty()), v.need("newname").str.orEmpty(), missing0)
        }
        if (v["renameType"]?.str == "OBJECT_FDW" || v["renameType"]?.str == "OBJECT_FOREIGN_SERVER") {
            val kind = if (v["renameType"]?.str == "OBJECT_FDW") "FOREIGN DATA WRAPPER" else "SERVER"
            return RenameAny(kind, QName(null, v.need("object").need("String").need("sval").str.orEmpty()), v.need("newname").str.orEmpty(), missing0)
        }
        if ((v["renameType"]?.str == "OBJECT_SEQUENCE" || v["renameType"]?.str == "OBJECT_INDEX") && v["relation"] != null)
            return RenameRelation(v["renameType"]!!.str == "OBJECT_SEQUENCE", qname(v["relation"]!!), v["newname"]!!.str!!, missing0)
        if (v["renameType"]?.str == "OBJECT_POLICY") return RenamePolicy(qname(v["relation"]!!), v["subname"]!!.str!!, v["newname"]!!.str!!)
        val table = qname(v["relation"] ?: unsupported("RENAME of ${v["renameType"]?.str}", v))
        return when (v["renameType"]!!.str) {
            "OBJECT_TABLE", "OBJECT_FOREIGN_TABLE" -> RenameAny("TABLE", table, v["newname"]!!.str!!, missing0)
            "OBJECT_VIEW" -> RenameAny("VIEW", table, v["newname"]!!.str!!, missing0)
            "OBJECT_MATVIEW" -> RenameAny("MATERIALIZED VIEW", table, v["newname"]!!.str!!, missing0)
            "OBJECT_TABCONSTRAINT" -> AlterTable(table, listOf(AlterCommand.RenameConstraint(v["subname"]!!.str!!, v["newname"]!!.str!!)), missing0)
            "OBJECT_COLUMN" -> AlterTable(table, listOf(AlterCommand.RenameColumn(v["subname"]!!.str!!, v["newname"]!!.str!!)), v["missing_ok"]?.let { it is Json.Bool && it.value } ?: false)
            else -> unsupported("RENAME of ${v["renameType"]!!.str}", v)
        }
    }

    private fun createFunction(v: Json): CreateFunction {
        val procedure = v["is_procedure"]?.let { it is Json.Bool && it.value } ?: false
        var body: String? = null; var language = "sql"; var strict = false; var volatility = "volatile"; var securityDefiner = false; val config = ArrayList<FnConfig>()
        for (o in v["options"]?.items ?: emptyList()) {
            val d = o["DefElem"]!!
            when (d["defname"]!!.str) {
                "as" -> body = d["arg"]?.get("List")?.get("items")?.items?.firstOrNull()?.get("String")?.get("sval")?.str
                "language" -> language = d["arg"]?.get("String")?.get("sval")?.str!!.lowercase()
                "strict" -> strict = d["arg"]?.get("Boolean")?.get("boolval")?.let { it is Json.Bool && it.value } ?: false
                "volatility" -> volatility = d["arg"]?.get("String")?.get("sval")?.str ?: "volatile"
                "security" -> securityDefiner = d["arg"]?.get("Boolean")?.get("boolval")?.let { it is Json.Bool && it.value } ?: false
                "set" -> config += fnConfig(d["arg"]!!["VariableSetStmt"]!!)
                "window", "leakproof", "cost", "rows", "parallel", "support", "transform" -> {}
                else -> unsupported("function option ${d["defname"]!!.str}", d)
            }
        }
        val atomic: List<Statement>? = v["sql_body"]?.let { sb ->
            sb["ReturnStmt"]?.let { listOf<Statement>(Select(listOf(SelectItem.Item(expr(it["returnval"]!!), null)), emptyList(), null, emptyList(), null, null)) }
                ?: sb["List"]?.get("items")?.items?.flatMap { inner -> (inner["List"]?.get("items")?.items ?: emptyList()).map(::statement) }
        }
        if (body == null && atomic == null) unsupported("a function body that is a link symbol", v)
        val params = ArrayList<FunctionParam>()
        for (p in v["parameters"]?.items ?: emptyList()) {
            val fp = p["FunctionParameter"]!!
            params += FunctionParam(fp["name"]?.str, typeRef(fp["argType"]!!), (fp["mode"]?.str ?: "FUNC_PARAM_IN").removePrefix("FUNC_PARAM_").let { if (it == "DEFAULT") "IN" else it }, fp["defexpr"]?.let(::expr))
        }
        val rt = v["returnType"]
        val names = names(rt)
        return CreateFunction(QName(if (strings(v["funcname"]).size == 2) strings(v["funcname"])[0] else null, strings(v["funcname"]).last()), params, rt?.let { typeRef(it, allowPercentType = true) }, rt?.get("setof")?.let { it is Json.Bool && it.value } ?: false,
            language, body ?: "", v["replace"]?.let { it is Json.Bool && it.value } ?: false, procedure, strict, volatility, atomic, securityDefiner, config)
    }

    private fun grant(v: Json): Grant {
        val bool = { k: String -> v[k]?.let { it is Json.Bool && it.value } ?: false }
        if (v["objtype"]?.str == "OBJECT_LARGEOBJECT") unsupported("GRANT and REVOKE on large objects", v)          // large objects exist, but their access privileges are not modelled yet
        val kind = when (val t = v["objtype"]?.str) { "OBJECT_TABLE" -> "TABLE"; "OBJECT_SEQUENCE" -> "SEQUENCE"; "OBJECT_FUNCTION" -> "FUNCTION"; "OBJECT_PROCEDURE" -> "PROCEDURE"; "OBJECT_ROUTINE" -> "ROUTINE"; "OBJECT_SCHEMA" -> "SCHEMA"
            "OBJECT_DATABASE" -> "DATABASE"; "OBJECT_TYPE" -> "TYPE"; "OBJECT_DOMAIN" -> "DOMAIN"; "OBJECT_LANGUAGE" -> "LANGUAGE"; "OBJECT_PARAMETER_ACL" -> "PARAMETER"; else -> t?.removePrefix("OBJECT_") ?: "TABLE" }
        val all = v["targtype"]?.str == "ACL_TARGET_ALL_IN_SCHEMA"
        val objects: List<GrantObject> = if (v["targtype"]?.str == "ACL_TARGET_DEFAULTS") emptyList() else (v["objects"]?.items ?: emptyList()).map { o ->
            when {
                all || o["String"] != null -> GrantObject(QName(null, o["String"]!!["sval"]!!.str!!))
                o["RangeVar"] != null -> GrantObject(qname(o["RangeVar"]!!))
                o["ObjectWithArgs"] != null -> { val w = o["ObjectWithArgs"]!!; val parts = strings(w["objname"]); GrantObject(QName(if (parts.size == 2) parts[0] else null, parts.last()), if (w["args_unspecified"]?.let { it is Json.Bool && it.value } == true) null else (w["objargs"]?.items?.map { typeRef(it["TypeName"] ?: it) } ?: emptyList())) }
                else -> { val parts = strings(o["List"]!!["items"]); GrantObject(QName(if (parts.size == 2) parts[0] else null, parts.last())) }
            }
        }
        val privs = v["privileges"]?.items?.map { p -> val a = p["AccessPriv"]!!; PrivSpec(a["priv_name"]?.str ?: "all", a["cols"]?.items?.map { it["String"]!!["sval"]!!.str!! }) }
        return Grant(bool("is_grant"), kind, all, objects, privs, v["grantees"]!!.items.map(::roleName), bool("grant_option"), v["behavior"]?.str == "DROP_CASCADE", v["grantor"]?.let(::roleName))
    }

    /** A role as written in a statement: its name, or `$current_user` / `$session_user` for the keywords. */
    private fun roleName(j: Json): String = (j["RoleSpec"] ?: j).let { r -> when (r["roletype"]?.str) { "ROLESPEC_CURRENT_USER", "ROLESPEC_CURRENT_ROLE" -> "\$current_user"; "ROLESPEC_SESSION_USER" -> "\$session_user"; "ROLESPEC_PUBLIC" -> "public"; else -> r["rolename"]!!.str!! } }

    /** `ALTER TABLE|VIEW|SEQUENCE ... OWNER TO` (a statement of its own: the only command it has). */
    private fun alterOwnerOfRelation(v: Json): Statement? {
        val cmds = v["cmds"]?.items ?: return null
        val cmd = cmds.singleOrNull()?.get("AlterTableCmd") ?: return null
        if (cmd["subtype"]?.str != "AT_ChangeOwner") return null
        val kind = when (v["objtype"]?.str) { "OBJECT_TABLE", "OBJECT_FOREIGN_TABLE" -> "TABLE"; "OBJECT_VIEW" -> "VIEW"; "OBJECT_MATVIEW" -> "MATVIEW"; "OBJECT_SEQUENCE" -> "SEQUENCE"; "OBJECT_INDEX" -> "INDEX"; else -> return null }
        return AlterOwner(kind, qname(v["relation"]!!), roleName(cmd["newowner"]!!), null, v["missing_ok"]?.let { it is Json.Bool && it.value } ?: false)
    }

    private fun alterOwner(v: Json): Statement {
        val owner = roleName(v["newowner"]!!)
        val obj = v["object"]
        return when (val t = v["objectType"]?.str) {
            "OBJECT_TSCONFIGURATION" -> { val p = strings(obj!!["List"]!!["items"]); AlterTsConfig(QName(if (p.size == 2) p[0] else null, p.last()), "OWNER", owner, false) }
            "OBJECT_OPERATOR" -> AlterOperator(operatorRef(obj!!["ObjectWithArgs"]!!), "OWNER", owner)
            "OBJECT_COLLATION" -> { val p = strings(obj!!["List"]!!["items"]); AlterCollation(QName(if (p.size == 2) p[0] else null, p.last()), "OWNER", owner, false) }
            "OBJECT_STATISTIC_EXT" -> { val p = strings(obj!!["List"]!!["items"]); AlterStatistics(QName(if (p.size == 2) p[0] else null, p.last()), "OWNER", owner, null, false) }
            "OBJECT_SCHEMA" -> AlterOwner("SCHEMA", QName(null, obj!!["String"]!!["sval"]!!.str!!), owner, null, false)
            "OBJECT_FUNCTION", "OBJECT_PROCEDURE" -> {
                val w = obj!!["ObjectWithArgs"]!!; val parts = strings(w["objname"])
                val args: List<TypeRef>? = if (w["args_unspecified"]?.let { it is Json.Bool && it.value } == true) null else (w["objargs"]?.items?.map { typeRef(it["TypeName"] ?: it) } ?: emptyList())
                AlterOwner(if (t == "OBJECT_PROCEDURE") "PROCEDURE" else "FUNCTION", QName(if (parts.size == 2) parts[0] else null, parts.last()), owner, args, false)
            }
            "OBJECT_TYPE", "OBJECT_DOMAIN" -> {
                val parts = strings((obj!!["List"] ?: obj["TypeName"]!!.let { Json.Obj(mapOf("items" to it["names"]!!)) })["items"])
                AlterOwner(if (t == "OBJECT_DOMAIN") "DOMAIN" else "TYPE", QName(if (parts.size == 2) parts[0] else null, parts.last()), owner, null, false)
            }
            "OBJECT_DATABASE", "OBJECT_EXTENSION" -> Privileges("ALTER OWNER", listOf(owner), emptyList())
            "OBJECT_PUBLICATION" -> {
                val name = v.need("object").need("String").need("sval").str.orEmpty()
                AlterOwner("PUBLICATION", QName(null, name), owner, null, false)
            }
            "OBJECT_FDW", "OBJECT_FOREIGN_SERVER" -> {
                val name = v.need("object").need("String").need("sval").str.orEmpty()
                AlterOwner(if (t == "OBJECT_FDW") "WRAPPER" else "SERVER", QName(null, name), owner, null, false)
            }
            else -> unsupported("ALTER ${t} OWNER TO", v)
        }
    }

    private fun fnConfig(v: Json): FnConfig = when (v["kind"]?.str) {
        "VAR_SET_VALUE" -> FnConfig(v["name"]!!.str!!, (setVariable(v) as SetVariable).values.joinToString(", "))
        "VAR_SET_CURRENT" -> FnConfig(v["name"]!!.str!!, null, true)
        "VAR_RESET" -> FnConfig(v["name"]!!.str!!, null)
        else -> unsupported("function SET ${v["kind"]?.str}", v)
    }

    private fun functionRef(w: Json): Triple<QName, List<TypeRef>?, Boolean> {
        val parts = strings(w["objname"])
        val args: List<TypeRef>? = if (w["args_unspecified"]?.let { it is Json.Bool && it.value } == true) null else (w["objargs"]?.items?.map { typeRef(it["TypeName"] ?: it) } ?: emptyList())
        return Triple(QName(if (parts.size == 2) parts[0] else null, parts.last()), args, false)
    }

    private fun alterFunction(v: Json): Statement {
        val (name, args, _) = functionRef(v["func"]!!)
        var security: Boolean? = null; var volatility: String? = null; var strict: Boolean? = null; val config = ArrayList<FnConfig>(); var resetAll = false
        for (a in v["actions"]?.items ?: emptyList()) {
            val d = a["DefElem"]!!
            when (d["defname"]!!.str) {
                "security" -> security = d["arg"]?.get("Boolean")?.get("boolval")?.let { it is Json.Bool && it.value } ?: false
                "volatility" -> volatility = d["arg"]?.get("String")?.get("sval")?.str
                "strict" -> strict = d["arg"]?.get("Boolean")?.get("boolval")?.let { it is Json.Bool && it.value } ?: false
                "set" -> { val s = d["arg"]!!["VariableSetStmt"]!!; if (s["kind"]?.str == "VAR_RESET_ALL") resetAll = true else config += fnConfig(s) }
                "leakproof", "cost", "rows", "parallel", "support" -> {}
                else -> unsupported("ALTER FUNCTION option ${d["defname"]!!.str}", d)
            }
        }
        return AlterFunction(v["objtype"]?.str == "OBJECT_PROCEDURE", name, args, security, volatility, strict, config, resetAll)
    }

    private fun names(t: Json?): List<String> = t?.get("names")?.let(::strings) ?: emptyList()

    private fun operatorRef(w: Json): OperatorRef {
        val parts = strings(w["objname"]); val args = w["objargs"]?.items ?: emptyList()
        return OperatorRef(QName(if (parts.size == 2) parts[0] else null, parts.last()), args.getOrNull(0)?.get("TypeName")?.let(::typeRef), args.getOrNull(1)?.get("TypeName")?.let(::typeRef))
    }

    private fun createOperator(v: Json): Statement {
        val parts = strings(v["defnames"]); val opts = LinkedHashMap<String, String>()
        for (d in v["definition"]?.items ?: emptyList()) {
            val e = d["DefElem"]!!; val name = e["defname"]!!.str!!.lowercase(); val arg = e["arg"]
            opts[name] = when {
                arg == null -> "true"
                arg["TypeName"] != null -> strings(arg["TypeName"]!!["names"]).joinToString(".") + (if (arg["TypeName"]!!["arrayBounds"] != null) "[]" else "")
                arg["String"] != null -> arg["String"]!!["sval"]!!.str!!
                arg["List"] != null -> strings(arg["List"]!!["items"]).joinToString(".")
                arg["Boolean"] != null -> if ((arg["Boolean"]!!["boolval"] as? Json.Bool)?.value == true) "true" else "false"
                arg["Integer"] != null -> (arg["Integer"]!!["ival"] as? Json.Num)?.text ?: "0"
                else -> "?"
            }
        }
        return CreateOperator(QName(if (parts.size == 2) parts[0] else null, parts.last()), opts)
    }

    private fun createCollation(v: Json): Statement {
        val parts = strings(v["defnames"]); val opts = LinkedHashMap<String, String>(); var from: QName? = null
        for (d in v["definition"]?.items ?: emptyList()) {
            val e = d["DefElem"]!!; val name = e["defname"]!!.str!!.lowercase(); val arg = e["arg"]
            if (name == "from") { val p = strings(arg!!["List"]!!["items"]); from = QName(if (p.size == 2) p[0] else null, p.last()); continue }
            if (opts.containsKey(name)) opts["\u0000duplicate"] = name          // `conflicting or redundant options`
            opts[name] = when {
                arg == null -> "true"
                arg["TypeName"] != null -> strings(arg["TypeName"]!!["names"]).last()
                arg["String"] != null -> arg["String"]!!["sval"]!!.str!!
                arg["Boolean"] != null -> if ((arg["Boolean"]!!["boolval"] as? Json.Bool)?.value == true) "true" else "false"
                arg["Integer"] != null -> (arg["Integer"]!!["ival"] as? Json.Num)?.text ?: "0"
                else -> unsupported("collation option $name", e)
            }
        }
        return CreateCollation(QName(if (parts.size == 2) parts[0] else null, parts.last()), opts, from, v["if_not_exists"]?.let { it is Json.Bool && it.value } ?: false)
    }

    private fun createStatistics(v: Json): Statement {
        val n = v["defnames"]?.let { strings(it) } ?: emptyList()
        val items = v["exprs"]!!.items.map { e -> val el = e["StatsElem"]!!; StatsItem(el["name"]?.str, el["expr"]?.let(::expr)) }
        val rel = v["relations"]!!.items.single()["RangeVar"] ?: unsupported("CREATE STATISTICS from a join", v)
        return CreateStatistics(if (n.isEmpty()) null else QName(if (n.size == 2) n[0] else null, n.last()), v["stat_types"]?.let { strings(it) } ?: emptyList(), items,
            QName(rel["schemaname"]?.str, rel["relname"]!!.str!!), v["if_not_exists"]?.let { it is Json.Bool && it.value } ?: false)
    }

    private fun drop(v: Json): Statement {
        val cascade = v["behavior"]?.str == "DROP_CASCADE"
        val foreignKind = when (v["removeType"]?.str) {
            "OBJECT_FDW" -> "WRAPPER"
            "OBJECT_FOREIGN_SERVER" -> "SERVER"
            else -> null
        }
        if (v["removeType"]?.str == "OBJECT_PUBLICATION") {
            val names = v.need("objects").items.map { it.need("String").need("sval").str.orEmpty() }
            return DropPublication(names, v["missing_ok"]?.let { it is Json.Bool && it.value } ?: false, cascade)
        }
        if (foreignKind != null) {
            val names = v.need("objects").items.map { it.need("String").need("sval").str.orEmpty() }
            return DropForeign(foreignKind, names, v["missing_ok"]?.let { it is Json.Bool && it.value } ?: false, cascade)
        }
        if (v["removeType"]!!.str == "OBJECT_TSCONFIGURATION") return DropTsConfig(v["objects"]!!.items.map { o -> val p = strings(o["List"]!!["items"]); QName(if (p.size == 2) p[0] else null, p.last()) }, v["missing_ok"]?.let { it is Json.Bool && it.value } ?: false, cascade)
        if (v["removeType"]!!.str == "OBJECT_CAST") { val items = v["objects"]!!.items.single()["List"]!!["items"]!!.items; return DropCast(typeRef(items[0]["TypeName"]!!), typeRef(items[1]["TypeName"]!!), v["missing_ok"]?.let { it is Json.Bool && it.value } ?: false) }
        if (v["removeType"]!!.str == "OBJECT_OPERATOR") return DropOperator(v["objects"]!!.items.map { operatorRef(it["ObjectWithArgs"]!!) }, v["missing_ok"]?.let { it is Json.Bool && it.value } ?: false, cascade)
        if (v["removeType"]!!.str == "OBJECT_COLLATION") return DropCollation(v["objects"]!!.items.map { o -> val p = strings(o["List"]!!["items"]); QName(if (p.size == 2) p[0] else null, p.last()) }, v["missing_ok"]?.let { it is Json.Bool && it.value } ?: false, cascade)
        if (v["removeType"]!!.str == "OBJECT_STATISTIC_EXT") return DropStatistics(v["objects"]!!.items.map { o -> val p = strings(o["List"]!!["items"]); QName(if (p.size == 2) p[0] else null, p.last()) }, v["missing_ok"]?.let { it is Json.Bool && it.value } ?: false, cascade)
        if (v["removeType"]!!.str !in setOf("OBJECT_TABLE", "OBJECT_FOREIGN_TABLE", "OBJECT_SEQUENCE", "OBJECT_INDEX", "OBJECT_VIEW", "OBJECT_TYPE", "OBJECT_DOMAIN", "OBJECT_FUNCTION", "OBJECT_PROCEDURE", "OBJECT_AGGREGATE", "OBJECT_TRIGGER", "OBJECT_POLICY", "OBJECT_MATVIEW", "OBJECT_EXTENSION", "OBJECT_SCHEMA")) unsupported("DROP ${v["removeType"]!!.str}", v)
        if (v["removeType"]!!.str == "OBJECT_TRIGGER") {
            if (cascade) unsupported("DROP TRIGGER ... CASCADE", v)
            val parts = strings(v["objects"]!!.items.single()["List"]!!["items"])          // [schema.]table.trigger
            return DropTrigger(parts.last(), QName(if (parts.size == 3) parts[0] else null, parts[parts.size - 2]), v["missing_ok"]?.let { it is Json.Bool && it.value } ?: false)
        }
        if (v["removeType"]!!.str == "OBJECT_AGGREGATE") {
            val targets = v["objects"]!!.items.map { o ->
                val w = o["ObjectWithArgs"]!!; val parts = strings(w["objname"])
                QName(if (parts.size == 2) parts[0] else null, parts.last()) to (w["objargs"]?.items?.map { typeRef(it["TypeName"] ?: it) } ?: emptyList())
            }
            return DropAggregate(targets, v["missing_ok"]?.let { it is Json.Bool && it.value } ?: false, cascade)
        }
        if (v["removeType"]!!.str == "OBJECT_FUNCTION" || v["removeType"]!!.str == "OBJECT_PROCEDURE") {
            val targets = v["objects"]!!.items.map { o ->
                val w = o["ObjectWithArgs"]!!; val parts = strings(w["objname"])
                val argTypes: List<TypeRef>? = if (w["args_unspecified"]?.let { it is Json.Bool && it.value } == true) null else (w["objargs"]?.items?.map { typeRef(it["TypeName"] ?: it) } ?: emptyList())
                QName(if (parts.size == 2) parts[0] else null, parts.last()) to argTypes
            }
            return DropFunction(targets, v["missing_ok"]?.let { it is Json.Bool && it.value } ?: false, v["removeType"]!!.str == "OBJECT_PROCEDURE", cascade)
        }
        if (v["removeType"]!!.str == "OBJECT_SCHEMA")
            return DropSchema(v["objects"]!!.items.map { it["String"]!!["sval"]!!.str!! }, v["missing_ok"]?.let { it is Json.Bool && it.value } ?: false, cascade)
        if (v["removeType"]!!.str == "OBJECT_POLICY") {
            val parts = strings((v["objects"]!!.items.single()["List"])!!["items"])
            return DropPolicy(parts.last(), QName(if (parts.size == 3) parts[0] else null, parts[parts.size - 2]), v["missing_ok"]?.let { it is Json.Bool && it.value } ?: false)
        }
        if (v["removeType"]!!.str == "OBJECT_EXTENSION")
            return DropExtension(v["objects"]!!.items.map { it["String"]!!["sval"]!!.str!! }, v["missing_ok"]?.let { it is Json.Bool && it.value } ?: false, cascade)
        val names = v["objects"]!!.items.map { o -> val parts = strings((o["List"] ?: o["TypeName"]!!.let { Json.Obj(mapOf("items" to it["names"]!!)) })["items"]); QName(if (parts.size == 2) parts[0] else null, parts.last()) }
        val ifExists = v["missing_ok"]?.let { it is Json.Bool && it.value } ?: false
        return when (v["removeType"]!!.str) {
            "OBJECT_TABLE" -> DropTable(names, ifExists, cascade)
            "OBJECT_FOREIGN_TABLE" -> DropTable(names, ifExists, cascade, foreign = true)
            "OBJECT_SEQUENCE" -> DropSequence(names, ifExists, cascade)
            "OBJECT_INDEX" -> DropIndex(names, ifExists)
            "OBJECT_VIEW" -> DropView(names, ifExists, cascade)
            "OBJECT_MATVIEW" -> DropView(names, ifExists, cascade, materialized = true)
            "OBJECT_TYPE" -> DropType(names, ifExists, cascade)
            "OBJECT_DOMAIN" -> DropType(names, ifExists, cascade, domain = true)
            else -> unsupported("DROP ${v["removeType"]!!.str}", v)
        }
    }

    // ---- DML -------------------------------------------------------------------------------------------------------------------------

    private fun resTargets(list: Json?): List<SelectItem> = list?.items?.map { rt ->
        val t = rt["ResTarget"]!!
        val v = t["val"]!!
        val cr = v["ColumnRef"]
        val fields = cr?.get("fields")?.items
        if (fields != null && fields.last()["A_Star"] != null) SelectItem.Star(if (fields.size > 1) fields[0]["String"]!!["sval"]!!.str else null)
        else SelectItem.Item(expr(v), t["name"]?.str)
    } ?: emptyList()

    private fun tableRef(rangeVar: Json): TableRef {
        return TableRef(qname(rangeVar), rangeVar["alias"]?.get("aliasname")?.str, only = rangeVar["inh"] == null)
    }

    /** The roles of a policy: names, or `$public`, `$current_user`, `$session_user`; null when none were written. */
    private fun policyRoles(list: Json?): List<String>? = list?.items?.map { r ->
        val spec = r["RoleSpec"]!!
        when (spec["roletype"]?.str) { "ROLESPEC_PUBLIC" -> "\$public"; "ROLESPEC_CURRENT_USER", "ROLESPEC_CURRENT_ROLE" -> "\$current_user"; "ROLESPEC_SESSION_USER" -> "\$session_user"; else -> spec["rolename"]!!.str!! }
    }

    /** The attributes of CREATE | ALTER ROLE (SUPERUSER, NOLOGIN, BYPASSRLS ...). */
    private fun roleOptions(list: Json?): RoleOptions {
        var o = RoleOptions()
        val seen = HashSet<String>()
        fun specs(d: Json): List<String> = d["arg"]?.get("List")?.get("items")?.items?.map(::roleName) ?: emptyList()
        for (item in list?.items ?: emptyList()) {
            val d = item["DefElem"] ?: continue
            val name = d["defname"]?.str ?: continue
            if (!seen.add(if (name == "rolemembers" || name == "adminmembers" || name == "addroleto") "$name#${seen.size}" else name)) throw InvalidSyntax("conflicting or redundant options")
            val on = ((d["arg"]?.get("Integer")?.get("ival")) as? Json.Num)?.int?.let { it != 0 } ?: (d["arg"]?.get("Boolean")?.get("boolval")?.let { it is Json.Bool && it.value } ?: false)
            o = when (name) {
                "superuser" -> o.copy(superuser = on); "createdb" -> o.copy(createDb = on); "createrole" -> o.copy(createRole = on); "inherit" -> o.copy(inherit = on)
                "canlogin" -> o.copy(login = on); "isreplication" -> o.copy(replication = on); "bypassrls" -> o.copy(bypassRls = on)
                "password" -> o.copy(password = d["arg"]?.get("String")?.get("sval")?.str, passwordWritten = true)
                "validUntil" -> o.copy(validUntil = d["arg"]?.get("String")?.get("sval")?.str)
                "connectionlimit" -> o.copy(connectionLimit = ((d["arg"]?.get("Integer")?.get("ival")) as? Json.Num)?.int)
                "addroleto" -> o.copy(inRoles = o.inRoles + specs(d)); "rolemembers" -> o.copy(members = o.members + specs(d)); "adminmembers" -> o.copy(admins = o.admins + specs(d))
                else -> o
            }
        }
        return o
    }

    private fun alterRole(v: Json): Statement {
        val spec = v["role"]; val name = spec?.let { roleName(it) } ?: return Privileges("ALTER ROLE", emptyList(), emptyList())
        val o = roleOptions(v["options"])
        val action = (v["action"] as? Json.Num)?.int ?: 1
        if (o.members.isNotEmpty() && o == RoleOptions(members = o.members)) return AlterRole(name, o, if (action < 0) -1 else 1)
        return if (o == RoleOptions()) Privileges("ALTER ROLE", listOf(name), emptyList()) else AlterRole(name, o, 0)
    }

    private fun onCommitOf(j: Json?): String? = when (j?.str) { "ONCOMMIT_PRESERVE_ROWS" -> "PRESERVE"; "ONCOMMIT_DELETE_ROWS" -> "DELETE"; "ONCOMMIT_DROP" -> "DROP"; else -> null }

    private fun persistenceOf(rel: Json): Char = rel["relpersistence"]?.str?.firstOrNull() ?: 'p'

    /** A top-level SELECT; with an INTO clause (on the first SELECT of a set operation) it creates a table from the rows, as CREATE TABLE AS does. */
    private fun selectStatement(v: Json): Statement {
        val into = findInto(v) ?: return select(v)
        val persistence = persistenceOf(into["rel"]!!)
        return CreateTableAs(qname(into["rel"]!!), strings(into["colNames"]), select(withoutInto(v)), false, false, true, persistence, selectInto = true, onCommit = onCommitOf(into["onCommit"]))
    }

    private fun findInto(v: Json): Json? = v["intoClause"] ?: if (v["op"]?.str.let { it != null && it != "SETOP_NONE" }) v["larg"]?.let(::findInto) else null

    private fun withoutInto(v: Json): Json {
        v as Json.Obj
        return Json.Obj(if (v.fields.containsKey("intoClause")) v.fields - "intoClause" else v.fields + ("larg" to withoutInto(v.fields["larg"]!!))).also { it.sql = v.sql }
    }

    private fun select(v: Json): Select {
        if (v["intoClause"] != null) throw InvalidSyntax("SELECT ... INTO is not allowed here")
        val core = selectCore(v)
        val w = v["withClause"] ?: return core
        val (ctes, recursive) = withClause(w)
        return core.copy(with = ctes, withRecursive = recursive)
    }


    /**
     * `WITH RECURSIVE t AS (base UNION [ALL] step) SEARCH ... CYCLE ...` as the rewriter of PostgreSQL 14 and later does it: the CTE gets the search sequence column, then
     * the cycle mark and path columns (after its own columns); the step reads only rows not yet marked as a cycle and computes the new columns from the previous row.
     */
    private fun searchCycle(d: Json, cte: Cte): Cte {
        val name = cte.name
        val so = cte.query.setOp?.takeIf { it.op == SetOperator.UNION } ?: unsupported("SEARCH or CYCLE on a CTE that is not UNION of a base and a recursive step", d)
        val base = so.left; val step = so.right
        fun plain(s: Select) = s.setOp == null && s.values == null && s.items.all { it is SelectItem.Item }
        if (!plain(base) || !plain(step)) unsupported("SEARCH or CYCLE on a CTE whose terms are not plain SELECTs", d)
        val cols = cte.columnNames.ifEmpty { base.items.map { i -> val it = i as SelectItem.Item; it.alias ?: (it.expr as? Expr.ColumnRef)?.name ?: unsupported("SEARCH or CYCLE on a CTE whose columns are unnamed", d) } }
        val stepItems = step.items.map { (it as SelectItem.Item).expr }
        val baseItems = base.items.map { (it as SelectItem.Item).expr }
        if (stepItems.size != cols.size || baseItems.size != cols.size) unsupported("SEARCH or CYCLE with a column count mismatch", d)
        fun pick(names: List<String>, from: List<Expr>, what: String) = names.map { n -> from[cols.indexOf(n).also { if (it < 0) throw SemanticError("42601", "$what column \"$n\" not in WITH query column list", location(d)) }] }
        val prev = step.from.firstNotNullOfOrNull { f -> findRef(f, name) } ?: name
        fun prevCol(c: String): Expr = Expr.ColumnRef(prev, c)
        val tru = Expr.Const(Expr.Const.Kind.BOOLEAN, "true"); val fls = Expr.Const(Expr.Const.Kind.BOOLEAN, "false")
        val baseExtra = ArrayList<Pair<Expr, String>>(); val stepExtra = ArrayList<Pair<Expr, String>>()
        val sc = d["search_clause"]; val cc = d["cycle_clause"]
        var filter: Expr? = null
        if (sc != null) {
            val sCols = strings(sc["search_col_list"]); val seq = sc["search_seq_column"]!!.str!!
            val breadth = (sc["search_breadth_first"] as? Json.Bool)?.value == true
            if (breadth) {
                baseExtra += Expr.RowCtor(listOf(Expr.Cast(Expr.Const(Expr.Const.Kind.INTEGER, "0"), TypeRef("int8"))) + pick(sCols, baseItems, "search"), true) to seq
                stepExtra += Expr.RowCtor(listOf(Expr.Binary("+", Expr.FieldSelect(prevCol(seq), "f1"), Expr.Const(Expr.Const.Kind.INTEGER, "1"))) + pick(sCols, stepItems, "search"), true) to seq
            } else {
                baseExtra += Expr.ArrayLiteral(listOf(Expr.RowCtor(pick(sCols, baseItems, "search"), true))) to seq
                stepExtra += Expr.Binary("||", prevCol(seq), Expr.RowCtor(pick(sCols, stepItems, "search"), true)) to seq
            }
        }
        if (cc != null) {
            val cCols = strings(cc["cycle_col_list"]); val mark = cc["cycle_mark_column"]!!.str!!; val path = cc["cycle_path_column"]!!.str!!
            val markValue = cc["cycle_mark_value"]?.let(::expr) ?: tru; val markDefault = cc["cycle_mark_default"]?.let(::expr) ?: fls
            baseExtra += markDefault to mark
            stepExtra += Expr.Case(null, listOf(Expr.AnyAll("=", Expr.RowCtor(pick(cCols, stepItems, "cycle"), true), prevCol(path), false) to markValue), markDefault) to mark
            baseExtra += Expr.ArrayLiteral(listOf(Expr.RowCtor(pick(cCols, baseItems, "cycle"), true))) to path
            stepExtra += Expr.Binary("||", prevCol(path), Expr.RowCtor(pick(cCols, stepItems, "cycle"), true)) to path
            filter = Expr.Binary("<>", Expr.ColumnRef(null, mark), markValue)
        }
        val newStepFrom = step.from.map { replaceRef(it, name, filter) }
        val newBase = base.copy(items = base.items + baseExtra.map { SelectItem.Item(it.first, it.second) })
        val newStep = step.copy(items = step.items + stepExtra.map { SelectItem.Item(it.first, it.second) }, from = newStepFrom)
        val newCols = cols + baseExtra.map { it.second }
        return cte.copy(columnNames = newCols, query = cte.query.copy(setOp = so.copy(left = newBase, right = newStep)))
    }

    /** The name the recursive reference to [cte] goes by in [f] (its alias, or the CTE name), null when [f] does not mention it. */
    private fun findRef(f: FromItem, cte: String): String? = when (f) {
        is TableRef -> if (f.name.schema == null && f.name.name == cte) (f.alias ?: cte) else null
        is Join -> findRef(f.left, cte) ?: findRef(f.right, cte)
        else -> null
    }

    /** The recursive reference becomes `(SELECT * FROM cte WHERE <not a cycle>)` under the same name, so rows that closed a cycle are not expanded again. */
    private fun replaceRef(f: FromItem, cte: String, filter: Expr?): FromItem = when (f) {
        is TableRef -> if (filter != null && f.name.schema == null && f.name.name == cte) SubSelect(Select(listOf(SelectItem.Star(null)), listOf(TableRef(f.name, null)), filter, emptyList(), null, null), f.alias ?: cte, emptyList()) else f
        is Join -> f.copy(left = replaceRef(f.left, cte, filter), right = replaceRef(f.right, cte, filter))
        else -> f
    }

    private fun withClause(w: Json): Pair<List<Cte>, Boolean> {
        val ctes = w["ctes"]!!.items.map { c ->
            val d = c["CommonTableExpr"]!!
            val cq = d["ctequery"]!!
            val q = cq["SelectStmt"]
            if (q != null) Cte(d["ctename"]!!.str!!, strings(d["aliascolnames"]), select(q)).let { cte -> if (d["search_clause"] != null || d["cycle_clause"] != null) searchCycle(d, cte) else cte }
            else {
                val m: Statement = cq["InsertStmt"]?.let(::insert) ?: cq["UpdateStmt"]?.let(::update) ?: cq["DeleteStmt"]?.let(::delete) ?: cq["MergeStmt"]?.let(::merge) ?: unsupported("this kind of statement in WITH", d)
                Cte(d["ctename"]!!.str!!, strings(d["aliascolnames"]), Select(emptyList(), emptyList(), null, emptyList(), null, null), m)
            }
        }
        return ctes to (w["recursive"]?.let { it is Json.Bool && it.value } ?: false)
    }

    /** The `WINDOW name AS (...)` definitions of the SELECT being built, for `OVER name`. */
    private var namedWindows: Map<String, Expr.WindowSpec> = emptyMap()

    private fun sortItems(list: Json?): List<OrderBy> = list?.items?.map { s ->
        val sb = s["SortBy"]!!
        if (sb["useOp"] != null) unsupported("ORDER BY ... USING", sb)
        OrderBy(expr(sb["node"]!!), sb["sortby_dir"]?.str == "SORTBY_DESC", when (sb["sortby_nulls"]?.str) { "SORTBY_NULLS_FIRST" -> true; "SORTBY_NULLS_LAST" -> false; else -> null })
    } ?: emptyList()

    /** A `WindowDef` (an `OVER (...)` clause or a WINDOW definition), copying from the window it names if it starts with one. */
    private fun windowDef(o: Json): Expr.WindowSpec {
        val base = o["refname"]?.str?.let { namedWindows[it] ?: throw SemanticError("42704", "window \"$it\" does not exist", location(o)) }
        val opts = (o["frameOptions"] as? Json.Num)?.int ?: 1058
        val frame = if (opts and 0x1 != 0) {
            val mode = when { opts and 0x2 != 0 -> Expr.FrameMode.RANGE; opts and 0x4 != 0 -> Expr.FrameMode.ROWS; else -> Expr.FrameMode.GROUPS }
            val between = opts and 0x10 != 0
            val start = when { opts and 0x20 != 0 -> Expr.FrameBound(Expr.FrameBound.Kind.UNBOUNDED_PRECEDING); opts and 0x200 != 0 -> Expr.FrameBound(Expr.FrameBound.Kind.CURRENT_ROW)
                opts and 0x800 != 0 -> Expr.FrameBound(Expr.FrameBound.Kind.PRECEDING, expr(o["startOffset"]!!)); opts and 0x2000 != 0 -> Expr.FrameBound(Expr.FrameBound.Kind.FOLLOWING, expr(o["startOffset"]!!))
                else -> unsupported("frame start", o) }
            val end = if (!between) Expr.FrameBound(Expr.FrameBound.Kind.CURRENT_ROW) else when { opts and 0x100 != 0 -> Expr.FrameBound(Expr.FrameBound.Kind.UNBOUNDED_FOLLOWING); opts and 0x400 != 0 -> Expr.FrameBound(Expr.FrameBound.Kind.CURRENT_ROW)
                opts and 0x1000 != 0 -> Expr.FrameBound(Expr.FrameBound.Kind.PRECEDING, expr(o["endOffset"]!!)); opts and 0x4000 != 0 -> Expr.FrameBound(Expr.FrameBound.Kind.FOLLOWING, expr(o["endOffset"]!!))
                else -> unsupported("frame end", o) }
            Expr.Frame(mode, start, end, when { opts and 0x8000 != 0 -> Expr.FrameExclude.CURRENT_ROW; opts and 0x10000 != 0 -> Expr.FrameExclude.GROUP; opts and 0x20000 != 0 -> Expr.FrameExclude.TIES; else -> Expr.FrameExclude.NO_OTHERS })
        } else null
        val partition = o["partitionClause"]?.items?.map(::expr)
        val order = o["orderClause"]?.let { sortItems(it) }
        return Expr.WindowSpec(partition ?: base?.partitionBy ?: emptyList(), order ?: base?.orderBy ?: emptyList(), frame ?: base?.frame)
    }

    private fun selectCore(v: Json): Select {
        val savedWindows = namedWindows
        try {
            val defs = LinkedHashMap<String, Expr.WindowSpec>()
            namedWindows = defs
            v["windowClause"]?.items?.forEach { w -> val d = w["WindowDef"]!!; defs[d["name"]!!.str!!] = windowDef(d) }
            return selectCore0(v)
        } finally { namedWindows = savedWindows }
    }

    private fun selectCore0(v: Json): Select {
        if (v["op"]?.str != "SETOP_NONE") {
            val op = when (v["op"]!!.str) { "SETOP_UNION" -> SetOperator.UNION; "SETOP_INTERSECT" -> SetOperator.INTERSECT; else -> SetOperator.EXCEPT }
            if (v["lockingClause"] != null) unsupported("locking on a set operation", v)
            val order = v["sortClause"]?.items?.map { s -> val sb = s["SortBy"]!!; OrderBy(expr(sb["node"]!!), sb["sortby_dir"]?.str == "SORTBY_DESC", when (sb["sortby_nulls"]?.str) { "SORTBY_NULLS_FIRST" -> true; "SORTBY_NULLS_LAST" -> false; else -> null }) } ?: emptyList()
            return Select(emptyList(), emptyList(), null, order, v["limitCount"]?.let(::expr), v["limitOffset"]?.let(::expr),
                setOp = SetOp(op, v["all"]?.let { it is Json.Bool && it.value } ?: false, select(v["larg"]!!), select(v["rarg"]!!)),
                withTies = v["limitOption"]?.str == "LIMIT_OPTION_WITH_TIES")
        }
        val values = v["valuesLists"]
        if (values != null) return Select(emptyList(), emptyList(), null, emptyList(), null, null, values = values.items.map { l -> l["List"]!!["items"]!!.items.map(::expr) })
        val onExprs = v["distinctClause"]?.items?.filter { it is Json.Obj && it.fields.isNotEmpty() }?.map(::expr) ?: emptyList()
        val distinct = v["distinctClause"] != null && onExprs.isEmpty()
        val withTies = v["limitOption"]?.str == "LIMIT_OPTION_WITH_TIES"
        val from = foldLateral(v["fromClause"]?.items?.map(::fromItem) ?: emptyList())
        val order = v["sortClause"]?.items?.map { s ->
            val sb = s["SortBy"]!!
            if (sb["useOp"] != null) unsupported("ORDER BY ... USING", sb)
            OrderBy(expr(sb["node"]!!), sb["sortby_dir"]?.str == "SORTBY_DESC", when (sb["sortby_nulls"]?.str) { "SORTBY_NULLS_FIRST" -> true; "SORTBY_NULLS_LAST" -> false; else -> null })
        } ?: emptyList()
        return Select(resTargets(v["targetList"]), from, v["whereClause"]?.let(::expr), order, v["limitCount"]?.let(::expr), v["limitOffset"]?.let(::expr),
            distinct, v["groupClause"]?.items?.map(::expr) ?: emptyList(), v["havingClause"]?.let(::expr),
            locking = v["lockingClause"]?.items?.map { lc ->
                val c = lc["LockingClause"]!!
                LockClause(when (c["strength"]!!.str) { "LCS_FORKEYSHARE" -> LockStrength.KEY_SHARE; "LCS_FORSHARE" -> LockStrength.SHARE; "LCS_FORNOKEYUPDATE" -> LockStrength.NO_KEY_UPDATE; else -> LockStrength.UPDATE },
                    c["lockedRels"]?.items?.map { it["RangeVar"]!!["relname"]!!.str!! } ?: emptyList(), when (c["waitPolicy"]?.str) { "LockWaitError" -> LockWait.NOWAIT; "LockWaitSkip" -> LockWait.SKIP_LOCKED; else -> LockWait.WAIT })
            } ?: emptyList(), distinctOn = onExprs, withTies = withTies)
    }

    /** `FROM a, LATERAL (...) x` (and a table function reading columns of an earlier item) is a join whose right side sees the left: written as one, so the planner needs one rule. */
    private fun foldLateral(items: List<FromItem>): List<FromItem> {
        val out = ArrayList<FromItem>()
        for (item in items) {
            val lateral = item is XmlTableRef || item is JsonTableRef || (item is SubSelect && item.lateral) || (item is FunctionRef && (item.lateral || (listOf(item.call) + item.rowsFrom).any { c -> c.args.any { it.toString().contains("ColumnRef(") } }))
            if (lateral && out.isNotEmpty()) { val left = out.reduce { x, y -> Join(JoinType.CROSS, x, y, null, emptyList()) }; out.clear(); out += Join(JoinType.CROSS, left, item, null, emptyList()) }
            else out += item
        }
        return out
    }

    private fun fromItem(f: Json): FromItem {
        val (k, r) = kind(f)
        return when (k) {
            "RangeVar" -> tableRef(r)
            "RangeTableSample" -> {
                val rel = tableRef(r["relation"]!!["RangeVar"]!!)
                val method = strings(r["method"]).last().lowercase()
                if (r["args"]?.items?.size != 1) throw SemanticError("42601", "tablesample method $method requires one argument", location(r))
                TableRef(rel.name, rel.alias, TableSample(method, expr(r["args"]!!.items[0]), r["repeatable"]?.let(::expr)), rel.only)
            }
            "JsonTable" -> {
                fun code(b: Json?): Char = when (b?.get("btype")?.str) { null -> 'X'; "JSON_BEHAVIOR_ERROR" -> 'E'; "JSON_BEHAVIOR_NULL" -> 'N'; "JSON_BEHAVIOR_TRUE" -> 'T'; "JSON_BEHAVIOR_FALSE" -> 'F'
                    "JSON_BEHAVIOR_UNKNOWN" -> 'U'; "JSON_BEHAVIOR_EMPTY_ARRAY", "JSON_BEHAVIOR_EMPTY" -> 'A'; "JSON_BEHAVIOR_EMPTY_OBJECT" -> 'O'; "JSON_BEHAVIOR_DEFAULT" -> 'D'; else -> unsupported("JSON behavior", b) }
                fun columns(list: List<Json>): List<JsonTableColumn> = list.map { c0 ->
                    val c = c0["JsonTableColumn"]!!
                    when (c["coltype"]?.str) {
                        "JTC_FOR_ORDINALITY" -> JsonTableColumn.Ordinality(c["name"]!!.str!!)
                        "JTC_NESTED" -> JsonTableColumn.Nested(expr(c["pathspec"]!!["string"]!!), columns(c["columns"]?.items ?: emptyList()))
                        else -> {
                            val kind = when (c["coltype"]?.str) { "JTC_EXISTS" -> 'E'; "JTC_FORMATTED" -> 'Q'; else -> 'V' }
                            JsonTableColumn.Value(c["name"]!!.str!!, typeRef(c["typeName"]!!), c["pathspec"]?.get("string")?.let(::expr), kind, code(c["on_empty"]), code(c["on_error"]),
                                c["on_empty"]?.get("expr")?.let(::expr), c["on_error"]?.get("expr")?.let(::expr),
                                when (c["wrapper"]?.str) { "JSW_CONDITIONAL" -> 'C'; "JSW_UNCONDITIONAL" -> 'U'; else -> 'N' }, if (c["quotes"]?.str == "JS_QUOTES_OMIT") 'O' else 'K')
                        }
                    }
                }
                JsonTableRef(jsonValue(r["context_item"]!!), expr(r["pathspec"]!!["string"]!!), r["passing"]?.items?.map { p -> val a = p["JsonArgument"]!!; a["name"]!!.str!! to jsonValue(a["val"]!!) } ?: emptyList(),
                    columns(r["columns"]?.items ?: emptyList()), if (r["on_error"]?.get("btype")?.str == "JSON_BEHAVIOR_ERROR") 'E' else 'A',
                    r["alias"]?.get("aliasname")?.str, r["alias"]?.get("colnames")?.items?.map { it["String"]!!["sval"]!!.str!! } ?: emptyList())
            }
            "RangeTableFunc" -> XmlTableRef(
                expr(r["rowexpr"]!!), expr(r["docexpr"]!!),
                r["namespaces"]?.items?.map { n -> val t = n["ResTarget"]!!; t["name"]?.str to expr(t["val"]!!) } ?: emptyList(),
                r["columns"]!!.items.map { c ->
                    val k = c["RangeTableFuncCol"]!!
                    val ordinality = k["for_ordinality"]?.let { it is Json.Bool && it.value } ?: false
                    XmlTableColumn(k["colname"]!!.str!!, k["typeName"]?.let(::typeRef), ordinality, k["colexpr"]?.let(::expr), k["coldefexpr"]?.let(::expr), k["is_not_null"]?.let { it is Json.Bool && it.value } ?: false)
                },
                r["alias"]?.get("aliasname")?.str, strings(r["alias"]?.get("colnames")))
            "RangeSubselect" -> {
                SubSelect(select(r["subquery"]!!["SelectStmt"]!!), r["alias"]?.get("aliasname")?.str, strings(r["alias"]?.get("colnames")), r["lateral"]?.let { it is Json.Bool && it.value } ?: false)
            }
            "RangeFunction" -> {
                val columnDefs = r["coldeflist"]?.items?.map { c -> val cd = c["ColumnDef"]!!; cd["colname"]!!.str!! to typeRef(cd["typeName"]!!) } ?: emptyList()
                val ordinality = r["ordinality"]?.let { it is Json.Bool && it.value } == true
                val rowsFrom = r["is_rowsfrom"]?.let { it is Json.Bool && it.value } == true
                val calls = r["functions"]!!.items.map { f1 ->
                    f1["List"]!!["items"]!!.items.getOrNull(1)?.let { cd -> if (cd is Json.Obj && cd.fields.isNotEmpty()) unsupported("column definition list of a table function", r) }
                    expr(f1["List"]!!["items"]!![0]!!) as? Expr.Call ?: unsupported("table function expression", r)
                }
                FunctionRef(calls[0], r["alias"]?.get("aliasname")?.str, strings(r["alias"]?.get("colnames")), r["lateral"]?.let { it is Json.Bool && it.value } ?: false, ordinality, if (rowsFrom) calls else emptyList(), columnDefs)
            }
            "JoinExpr" -> {
                if (r["isNatural"]?.let { it is Json.Bool && it.value } == true) unsupported("NATURAL JOIN", r)
                if (r["alias"] != null) unsupported("aliased join", r)
                val type = when (r["jointype"]!!.str) { "JOIN_INNER" -> if (r["quals"] == null && r["usingClause"] == null) JoinType.CROSS else JoinType.INNER; "JOIN_LEFT" -> JoinType.LEFT; "JOIN_RIGHT" -> JoinType.RIGHT; "JOIN_FULL" -> JoinType.FULL; else -> unsupported("join type ${r["jointype"]!!.str}", r) }
                Join(type, fromItem(r["larg"]!!), fromItem(r["rarg"]!!), r["quals"]?.let(::expr), strings(r["usingClause"]))
            }
            else -> unsupported("FROM item $k", r)
        }
    }

    /** The RETURNING list of INSERT, UPDATE, DELETE and MERGE: `returningList` up to PostgreSQL 17, `returningClause` from 18 (which also carries OLD/NEW aliases, not supported yet). */
    private fun returning(v: Json): Json? {
        v["returningList"]?.let { return it }
        val clause = v["returningClause"] ?: return null
        return clause["exprs"]
    }

    /** The names `RETURNING WITH (OLD AS o, NEW AS n)` gives the row before and after the change (PostgreSQL 18 and later); null when the clause has no such options. */
    private fun returningNames(v: Json): Pair<String?, String?>? {
        val opts = v["returningClause"]?.get("options")?.items ?: return null
        var old: String? = null; var new: String? = null
        for (o in opts) { val r = o["ReturningOption"] ?: continue
            when (r["option"]?.str) { "RETURNING_OPTION_OLD" -> old = r["value"]!!.str!!; "RETURNING_OPTION_NEW" -> new = r["value"]!!.str!! } }
        return old to new
    }

    private fun insert(v: Json): Insert {
        val (wc, wr) = v["withClause"]?.let(::withClause) ?: (emptyList<Cte>() to false)
        if (v["override"]?.str != null && v["override"]!!.str != "OVERRIDING_NOT_SET") unsupported("OVERRIDING", v)
        val cols = v["cols"]?.items?.map { it["ResTarget"]!!["name"]!!.str!! }
        val sel = v["selectStmt"]?.get("SelectStmt")
        val (rows, query) = when {
            sel == null -> null to null
            sel["valuesLists"] != null -> sel["valuesLists"]!!.items.map { l -> l["List"]!!["items"]!!.items.map(::expr) } to null
            else -> null to select(sel)
        }
        val oc = v["onConflictClause"]?.let { c ->
            val target = c["infer"]?.let { inf -> if (inf["conname"] != null || inf["whereClause"] != null) unsupported("ON CONFLICT target form", c); inf["indexElems"]!!.items.map { it["IndexElem"]!!["name"]?.str ?: unsupported("ON CONFLICT expression target", c) } }
            if (c["action"]!!.str == "ONCONFLICT_NOTHING") OnConflict(target, true, emptyList(), null)
            else OnConflict(target, false, c["targetList"]!!.items.map { rt -> val r = rt["ResTarget"]!!; Assignment(r["name"]!!.str!!, expr(r["val"]!!)) }, c["whereClause"]?.let(::expr))
        }
        return Insert(qname(v["relation"]!!), cols, rows, query, resTargets(returning(v)), oc, wc, wr, returningNames(v))
    }

    private fun update(v: Json): Update {
        val (wc, wr) = v["withClause"]?.let(::withClause) ?: (emptyList<Cte>() to false)
        val set = v["targetList"]!!.items.map { t ->
            val rt = t["ResTarget"]!!
            val path = rt["indirection"]?.items?.map { ind ->
                when {
                    ind["String"] != null -> PathStep.Field(ind["String"]!!["sval"]!!.str!!)
                    ind["A_Indices"] != null -> { val ix = ind["A_Indices"]!!; if (ix["is_slice"]?.let { it is Json.Bool && it.value } == true || ix["uidx"] == null) unsupported("array slice assignment", rt); PathStep.Index(expr(ix["uidx"]!!)) }
                    else -> unsupported("assignment target", rt)
                }
            } ?: emptyList()
            Assignment(rt["name"]!!.str!!, expr(rt["val"]!!), path)
        }
        return Update(tableRef(v["relation"]!!), set, v["whereClause"]?.let(::expr), resTargets(returning(v)), v["fromClause"]?.items?.map(::fromItem) ?: emptyList(), wc, wr, returningNames(v))
    }

    private fun merge(v: Json): Merge {
        val (wc, wr) = v["withClause"]?.let(::withClause) ?: (emptyList<Cte>() to false)
        val clauses = v["mergeWhenClauses"]!!.items.map { c0 ->
            val c = c0["MergeWhenClause"]!!
            // 16 prints `"matched": true`; 17 prints `"matchKind"` with a third kind, WHEN NOT MATCHED BY SOURCE, that is not built yet
            val kind = c["matchKind"]?.str
            if (kind == "MERGE_WHEN_NOT_MATCHED_BY_SOURCE") unsupported("MERGE ... WHEN NOT MATCHED BY SOURCE", c)
            val matched = if (kind != null) kind == "MERGE_WHEN_MATCHED" else c["matched"]?.let { it is Json.Bool && it.value } ?: false
            val cond = c["condition"]?.let(::expr)
            when (c["commandType"]!!.str) {
                "CMD_UPDATE" -> MergeClause(matched, cond, "UPDATE", set = c["targetList"]!!.items.map { t -> val rt = t["ResTarget"]!!; Assignment(rt["name"]!!.str!!, expr(rt["val"]!!)) })
                "CMD_DELETE" -> MergeClause(matched, cond, "DELETE")
                "CMD_NOTHING" -> MergeClause(matched, cond, "NOTHING")
                "CMD_INSERT" -> {
                    val ov = c["override"]?.str?.takeIf { it != "OVERRIDING_NOT_SET" }
                    MergeClause(matched, cond, "INSERT", columns = c["targetList"]?.items?.map { it["ResTarget"]!!["name"]!!.str!! }, values = c["values"]?.items?.map(::expr), overriding = ov)
                }
                else -> unsupported("MERGE action", c)
            }
        }
        return Merge(tableRef(v["relation"]!!), fromItem(v["sourceRelation"]!!), expr(v["joinCondition"]!!), clauses, wc, wr, resTargets(returning(v)), returningNames(v))
    }

    private fun delete(v: Json): Delete {
        val (wc, wr) = v["withClause"]?.let(::withClause) ?: (emptyList<Cte>() to false)
        return Delete(tableRef(v["relation"]!!), v["whereClause"]?.let(::expr), resTargets(returning(v)), v["usingClause"]?.items?.map(::fromItem) ?: emptyList(), wc, wr, returningNames(v))
    }

    private fun transaction(v: Json): Statement = when (v["kind"]!!.str) {
        "TRANS_STMT_BEGIN", "TRANS_STMT_START" -> txModes(v["options"]).let { (iso, ro) -> Transaction(Transaction.Kind.BEGIN, null, iso, ro, (v["options"]?.items ?: emptyList()).firstOrNull { it["DefElem"]!!["defname"]!!.str == "transaction_deferrable" }?.let { (it["DefElem"]!!["arg"]?.get("A_Const")?.get("ival")?.get("ival") as? Json.Num)?.int == 1 }) }
        "TRANS_STMT_COMMIT" -> Transaction(Transaction.Kind.COMMIT)
        "TRANS_STMT_ROLLBACK" -> Transaction(Transaction.Kind.ROLLBACK)
        "TRANS_STMT_SAVEPOINT" -> Transaction(Transaction.Kind.SAVEPOINT, v["savepoint_name"]!!.str)
        "TRANS_STMT_RELEASE" -> Transaction(Transaction.Kind.RELEASE, v["savepoint_name"]!!.str)
        "TRANS_STMT_ROLLBACK_TO" -> Transaction(Transaction.Kind.ROLLBACK_TO, v["savepoint_name"]!!.str)
        "TRANS_STMT_PREPARE" -> Transaction(Transaction.Kind.PREPARE, v["gid"]!!.str)
        "TRANS_STMT_COMMIT_PREPARED" -> Transaction(Transaction.Kind.COMMIT_PREPARED, v["gid"]!!.str)
        "TRANS_STMT_ROLLBACK_PREPARED" -> Transaction(Transaction.Kind.ROLLBACK_PREPARED, v["gid"]!!.str)
        else -> unsupported("transaction statement ${v["kind"]!!.str}", v)
    }

    /** The isolation level text and read-only flag out of a list of `transaction_isolation` / `transaction_read_only` / `transaction_deferrable` options. */
    private fun txModes(options: Json?): Pair<String?, Boolean?> {
        var iso: String? = null; var ro: Boolean? = null
        for (o in options?.items ?: emptyList()) {
            val d = o["DefElem"]!!; val c = d["arg"]?.get("A_Const") ?: continue
            when (d["defname"]!!.str) {
                "transaction_isolation" -> iso = c["sval"]?.get("sval")?.str
                "transaction_read_only" -> ro = (c["ival"]?.get("ival") as? Json.Num)?.int == 1
                "transaction_deferrable" -> {}
            }
        }
        return iso to ro
    }

    private fun setVariable(v: Json): Statement {
        if (v["kind"]!!.str == "VAR_SET_MULTI") {
            val name = v["name"]!!.str
            if (name == "TRANSACTION" || name == "SESSION CHARACTERISTICS") { val (iso, ro) = txModes(v["args"]); return SetTransaction(iso, ro, name != "TRANSACTION") }
            unsupported("SET $name", v)
        }
        when (v["kind"]!!.str) {
            "VAR_RESET" -> return ResetVariable(v["name"]!!.str)
            "VAR_RESET_ALL" -> return ResetVariable(null)
            "VAR_SET_DEFAULT" -> return ResetVariable(v["name"]!!.str)
            "VAR_SET_VALUE" -> {}
            else -> unsupported("SET kind ${v["kind"]!!.str}", v)
        }
        val values = v["args"]!!.items.map { a ->
            val c = a["A_Const"] ?: unsupported("SET with a non-constant value", v)
            c["sval"]?.get("sval")?.str ?: c["ival"]?.let { (it["ival"] as? Json.Num)?.text ?: "0" } ?: c["fval"]?.get("fval")?.str ?: unsupported("SET value", v)
        }
        return SetVariable(v["name"]!!.str!!, values, v["is_local"]?.let { it is Json.Bool && it.value } ?: false)
    }

    // ---- expressions -----------------------------------------------------------------------------------------------------------------

    private fun expr(n: Json): Expr {
        val (k, v) = kind(n)
        return when (k) {
            "A_Const" -> const(v)
            "ParamRef" -> Expr.Param((v["number"] as Json.Num).int)
            "ColumnRef" -> {
                val f = v["fields"]!!.items
                if (f.any { it["A_Star"] != null }) {
                    if (f.size == 2 && f[0]["String"] != null && f[1]["A_Star"] != null) return Expr.WholeRow(f[0]["String"]!!["sval"]!!.str!!)
                    unsupported("* outside a select list", v)
                }
                val parts = f.map { it["String"]!!["sval"]!!.str!! }
                when (parts.size) { 1 -> Expr.ColumnRef(null, parts[0]); 2 -> Expr.ColumnRef(parts[0], parts[1]); 3 -> Expr.ColumnRef(parts[1], parts[2]); 4 -> Expr.ColumnRef(parts[2], parts[3]); else -> unsupported("qualified column ${parts.joinToString(".")}", v) }
            }
            "TypeCast" -> Expr.Cast(expr(v["arg"]!!), typeRef(v["typeName"]!!))
            "BoolExpr" -> {
                val args = v["args"]!!.items.map(::expr)
                when (v["boolop"]!!.str) { "AND_EXPR" -> Expr.And(args); "OR_EXPR" -> Expr.Or(args); else -> Expr.Not(args[0]) }
            }
            "NullTest" -> Expr.IsNull(expr(v["arg"]!!), v["nulltesttype"]!!.str == "IS_NOT_NULL")
            "A_Expr" -> aExpr(v)
            "NamedArgExpr" -> Expr.NamedArg(v["name"]!!.str!!, expr(v["arg"]!!))
            "FuncCall" -> {
                val over = v["over"]?.let { o -> if (o["name"] != null && o["partitionClause"] == null && o["orderClause"] == null && o["refname"] == null) (namedWindows[o["name"]!!.str!!] ?: throw SemanticError("42704", "window \"${o["name"]!!.str}\" does not exist", location(o))) else windowDef(o) }
                val names = strings(v["funcname"])
                val name = if (names.size == 2 && names[0] == "pg_catalog") QName(null, names[1]) else QName(if (names.size == 2) names[0] else null, names.last())
                Expr.Call(name, v["args"]?.items?.map(::expr) ?: emptyList(), v["agg_star"]?.let { it is Json.Bool && it.value } ?: false, v["agg_distinct"]?.let { it is Json.Bool && it.value } ?: false, over,
                    v["agg_filter"]?.let(::expr),
                    v["agg_order"]?.items?.map { s -> val sb = s["SortBy"]!!; if (sb["useOp"] != null) unsupported("ORDER BY ... USING", sb); OrderBy(expr(sb["node"]!!), sb["sortby_dir"]?.str == "SORTBY_DESC", when (sb["sortby_nulls"]?.str) { "SORTBY_NULLS_FIRST" -> true; "SORTBY_NULLS_LAST" -> false; else -> null }) } ?: emptyList(), v["agg_within_group"]?.let { it is Json.Bool && it.value } ?: false, v["func_variadic"]?.let { it is Json.Bool && it.value } ?: false)
            }
            "CoalesceExpr" -> Expr.Coalesce(v["args"]!!.items.map(::expr))
            "SetToDefault" -> Expr.Default
            "A_Indirection" -> {
                val ind = v["indirection"]!!.items
                if (ind.all { it["A_Indices"] != null }) {
                    val subs = ind.map { i ->
                        val ix = i["A_Indices"]!!
                        val slice = ix["is_slice"]?.let { it is Json.Bool && it.value } == true
                        if (!slice && ix["uidx"] == null) unsupported("array subscript", v)
                        Expr.Subscript.Sub(ix["lidx"]?.let(::expr), ix["uidx"]?.let(::expr), slice)
                    }
                    return Expr.Subscript(expr(v["arg"]!!), subs)
                }
                var cur = expr(v["arg"]!!)
                var i = 0
                while (i < ind.size) {
                    val item = ind[i]
                    when {
                        item["A_Indices"] != null -> {
                            val subs = ArrayList<Expr.Subscript.Sub>()
                            while (i < ind.size && ind[i]["A_Indices"] != null) {
                                val ix = ind[i]["A_Indices"]!!
                                val slice = ix["is_slice"]?.let { it is Json.Bool && it.value } == true
                                if (!slice && ix["uidx"] == null) unsupported("array subscript", v)
                                subs += Expr.Subscript.Sub(ix["lidx"]?.let(::expr), ix["uidx"]?.let(::expr), slice); i++
                            }
                            cur = Expr.Subscript(cur, subs)
                            continue
                        }
                        item["String"] != null -> cur = Expr.FieldSelect(cur, item["String"]!!["sval"]!!.str!!)
                        item["A_Star"] != null -> { if (i != ind.size - 1) unsupported("field access after .*", v); cur = Expr.FieldStar(cur) }
                        else -> unsupported("field access", v)
                    }
                    i++
                }
                cur
            }
            "GroupingSet" -> Expr.GroupingSets(when (v["kind"]?.str) { "GROUPING_SET_ROLLUP" -> "ROLLUP"; "GROUPING_SET_CUBE" -> "CUBE"; "GROUPING_SET_SETS" -> "SETS"; else -> "EMPTY" }, v["content"]?.items?.map(::expr) ?: emptyList())
            "GroupingFunc" -> Expr.GroupingFn(v["args"]?.items?.map(::expr) ?: emptyList())
            "CollateClause" -> Expr.Collate(expr(v["arg"]!!), strings(v["collname"]).let { p -> if (p.size == 2 && p[0] != "pg_catalog") p[0] + "." + p[1] else p.last() })
            "RowExpr" -> Expr.RowCtor(v["args"]?.items?.map(::expr) ?: emptyList(), v["row_format"]?.str == "COERCE_EXPLICIT_CALL")
            "A_ArrayExpr" -> Expr.ArrayLiteral(v["elements"]?.items?.map(::expr) ?: emptyList())
            "BooleanTest" -> {
                val (value, neg) = when (v["booltesttype"]!!.str) { "IS_TRUE" -> true to false; "IS_NOT_TRUE" -> true to true; "IS_FALSE" -> false to false; "IS_NOT_FALSE" -> false to true; "IS_UNKNOWN" -> null to false; else -> null to true }
                Expr.BoolTest(expr(v["arg"]!!), value, neg)
            }
            "XmlExpr" -> xmlExpr(v)
            "XmlSerialize" -> Expr.Cast(Expr.Call(QName(null, "xmlserialize"), listOf(Expr.Const(Expr.Const.Kind.STRING, if (v["xmloption"]!!.str == "XMLOPTION_DOCUMENT") "document" else "content"), expr(v["expr"]!!))), typeRef(v["typeName"]!!))
            "MinMaxExpr" -> Expr.Call(QName(null, if (v["op"]!!.str == "IS_GREATEST") "greatest" else "least"), v["args"]!!.items.map(::expr))
            "CaseExpr" -> Expr.Case(v["arg"]?.let(::expr), v["args"]!!.items.map { w -> val cw = w["CaseWhen"]!!; expr(cw["expr"]!!) to expr(cw["result"]!!) }, v["defresult"]?.let(::expr))
            "SubLink" -> {
                val q = select(v["subselect"]!!["SelectStmt"]!!)
                when (v["subLinkType"]!!.str) {
                    "EXPR_SUBLINK" -> Expr.SubQuery(Expr.SubQuery.Kind.SCALAR, q)
                    "EXISTS_SUBLINK" -> Expr.SubQuery(Expr.SubQuery.Kind.EXISTS, q)
                    "ANY_SUBLINK" -> Expr.SubQuery(Expr.SubQuery.Kind.ANY, q, expr(v["testexpr"]!!), strings(v["operName"]).lastOrNull() ?: "=")
                    "ARRAY_SUBLINK" -> Expr.SubQuery(Expr.SubQuery.Kind.ARRAY, q)
                    "ALL_SUBLINK" -> Expr.SubQuery(Expr.SubQuery.Kind.ALL, q, expr(v["testexpr"]!!), strings(v["operName"]).lastOrNull() ?: "=")
                    else -> unsupported("subquery form ${v["subLinkType"]!!.str}", v)
                }
            }
            "JsonArrayConstructor" -> {
                val absent = v["absent_on_null"]?.let { it is Json.Bool && it.value } ?: false
                Expr.Call(QName(null, "lethe_json_array_${if (absent) "A" else "N"}_${jsonReturning(v)}"), v["exprs"]?.items?.map(::jsonValue) ?: emptyList())
            }
            "JsonObjectConstructor" -> {
                val absent = v["absent_on_null"]?.let { it is Json.Bool && it.value } ?: false
                val unique = v["unique"]?.let { it is Json.Bool && it.value } ?: false
                Expr.Call(QName(null, "lethe_json_object_${if (absent) "A" else "N"}_${jsonReturning(v)}_${if (unique) "U" else "D"}"),
                    v["exprs"]?.items?.flatMap { kv -> val k = kv["JsonKeyValue"]!!; listOf(expr(k["key"]!!), jsonValue(k["value"]!!)) } ?: emptyList())
            }
            "JsonArrayAgg", "JsonObjectAgg" -> {
                val c = v["constructor"]!!
                if (c["over"] != null) unsupported("a JSON aggregate used as a window function", v)
                val isArray = k == "JsonArrayAgg"
                val absent = v["absent_on_null"]?.let { it is Json.Bool && it.value } ?: false
                if (!isArray && v["unique"]?.let { it is Json.Bool && it.value } == true) unsupported("JSON_OBJECTAGG ... WITH UNIQUE KEYS", v)
                val jsonb = jsonReturning(c) == "B"
                val arg = v["arg"]!!
                val value = if (isArray) jsonValue(arg) else jsonValue(arg["value"]!!)
                val filters = listOfNotNull(c["agg_filter"]?.let(::expr), if (absent) Expr.IsNull(value, true) else null)
                Expr.Call(QName(null, if (isArray) (if (jsonb) "jsonb_agg" else "json_agg") else (if (jsonb) "jsonb_object_agg" else "json_object_agg")),
                    if (isArray) listOf(value) else listOf(expr(arg["key"]!!), value),
                    filter = if (filters.size > 1) Expr.And(filters) else filters.firstOrNull(),
                    aggOrder = c["agg_order"]?.items?.map { s -> val sb = s["SortBy"]!!; OrderBy(expr(sb["node"]!!), sb["sortby_dir"]?.str == "SORTBY_DESC", when (sb["sortby_nulls"]?.str) { "SORTBY_NULLS_FIRST" -> true; "SORTBY_NULLS_LAST" -> false; else -> null }) } ?: emptyList())
            }
            "JsonIsPredicate" -> {
                val unique = v["unique_keys"]?.let { it is Json.Bool && it.value } == true
                if (v["format"]?.get("format_type")?.str.let { it != null && it != "JS_FORMAT_DEFAULT" && it != "JS_FORMAT_JSON" }) unsupported("IS JSON with an encoding", v)
                Expr.Call(QName(null, "lethe_is_json_" + (v["item_type"]?.str ?: "JS_TYPE_ANY").removePrefix("JS_TYPE_") + (if (unique) "_U" else "")), listOf(expr(v["expr"]!!)))
            }
            "JsonFuncExpr" -> {
                val op = (v["op"]?.str ?: "").removePrefix("JSON_").removeSuffix("_OP")
                if (op != "EXISTS" && op != "VALUE" && op != "QUERY") unsupported("SQL/JSON function $op", v)
                fun code(b: Json?): String = when (b?.get("btype")?.str) { null -> "X"; "JSON_BEHAVIOR_ERROR" -> "E"; "JSON_BEHAVIOR_NULL" -> "N"; "JSON_BEHAVIOR_TRUE" -> "T"; "JSON_BEHAVIOR_FALSE" -> "F"
                    "JSON_BEHAVIOR_UNKNOWN" -> "U"; "JSON_BEHAVIOR_EMPTY_ARRAY", "JSON_BEHAVIOR_EMPTY" -> "A"; "JSON_BEHAVIOR_EMPTY_OBJECT" -> "O"; "JSON_BEHAVIOR_DEFAULT" -> "D"; else -> unsupported("JSON behavior ${b["btype"]?.str}", b) }
                val onEmpty = v["on_empty"]; val onError = v["on_error"]
                val wrapper = when (v["wrapper"]?.str) { "JSW_CONDITIONAL" -> "C"; "JSW_UNCONDITIONAL" -> "U"; else -> "N" }
                val quotes = if (v["quotes"]?.str == "JS_QUOTES_OMIT") "O" else "K"
                val returning = v["output"]?.get("typeName")?.let { typeRef(it) }
                val nullOf = { Expr.Const(Expr.Const.Kind.NULL, null) }
                val args = ArrayList<Expr>()
                args += jsonValue(v["context_item"]!!)
                args += expr(v["pathspec"]!!)
                args += if (returning != null) Expr.Cast(nullOf(), returning) else nullOf()
                args += onEmpty?.get("expr")?.let(::expr) ?: nullOf()
                args += onError?.get("expr")?.let(::expr) ?: nullOf()
                for (p in v["passing"]?.items ?: emptyList()) { val a = p["JsonArgument"]!!; args += Expr.Const(Expr.Const.Kind.STRING, a["name"]!!.str); args += jsonValue(a["val"]!!) }
                Expr.Call(QName(null, "lethe_jf_${op}_${code(onEmpty)}_${code(onError)}_${wrapper}_${quotes}"), args)
            }
            "JsonScalarExpr" -> Expr.Call(QName(null, "lethe_json_scalar"), listOf(expr(v["expr"]!!)))
            "JsonParseExpr" -> {
                val unique = v["unique_keys"]?.let { it is Json.Bool && it.value } == true
                Expr.Call(QName(null, if (unique) "lethe_json_parse_U" else "lethe_json_parse"), listOf(jsonValue(v["expr"]!!)))
            }
            "JsonSerializeExpr" -> Expr.Call(QName(null, "lethe_json_serialize"), listOf(jsonValue(v["expr"]!!)))
            "MergeSupportFunc" -> Expr.Call(QName(null, "merge_action"), emptyList())          // 17 and later parse merge_action() as a node of its own
            "SQLValueFunction" -> Expr.Call(QName(null, when (val op = v["op"]!!.str) {
                "SVFOP_CURRENT_DATE" -> "current_date"; "SVFOP_CURRENT_TIME", "SVFOP_CURRENT_TIME_N" -> "current_time"
                "SVFOP_CURRENT_TIMESTAMP", "SVFOP_CURRENT_TIMESTAMP_N" -> "now"; "SVFOP_LOCALTIME", "SVFOP_LOCALTIME_N" -> "localtime"
                "SVFOP_LOCALTIMESTAMP", "SVFOP_LOCALTIMESTAMP_N" -> "localtimestamp"
                "SVFOP_CURRENT_ROLE", "SVFOP_CURRENT_USER", "SVFOP_USER" -> "current_user"; "SVFOP_SESSION_USER" -> "session_user"
                "SVFOP_CURRENT_CATALOG" -> "current_database"; "SVFOP_CURRENT_SCHEMA" -> "current_schema"
                else -> unsupported("function $op", v)
            }), emptyList())
            else -> unsupported("expression $k", v)
        }
    }

    /** The SQL/XML constructs become calls to internal functions: `xmlelement(name, attribute count, attribute name/value pairs..., content...)`, `xmlforest(name, value, ...)` and so on. */
    private fun xmlExpr(v: Json): Expr {
        fun str(s: String) = Expr.Const(Expr.Const.Kind.STRING, s)
        fun call(name: String, args: List<Expr>) = Expr.Call(QName(null, name), args)
        val args = v["args"]?.items?.map(::expr) ?: emptyList()
        val named = v["named_args"]?.items?.map { n -> val r = n["ResTarget"]!!; val e = expr(r["val"]!!); (r["name"]?.str ?: (e as? Expr.ColumnRef)?.name ?: "?column?") to e } ?: emptyList()
        return when (v["op"]!!.str) {
            "IS_XMLCONCAT" -> call("xmlconcat", args)
            "IS_XMLELEMENT" -> call("xmlelement", listOf(str(v["name"]!!.str!!), Expr.Const(Expr.Const.Kind.INTEGER, named.size.toString())) + named.flatMap { listOf(str(it.first), it.second) } + args)
            "IS_XMLFOREST" -> call("xmlforest", named.flatMap { listOf(str(it.first), it.second) })
            "IS_XMLPARSE" -> call("xmlparse", listOf(str(if (v["xmloption"]!!.str == "XMLOPTION_DOCUMENT") "document" else "content"), args[0]))
            "IS_XMLPI" -> call("xmlpi", listOf(str(v["name"]!!.str!!)) + args)
            "IS_XMLROOT" -> call("xmlroot", args)
            "IS_DOCUMENT" -> call("xml_is_document", args)
            else -> unsupported("XML expression ${v["op"]!!.str}", v)
        }
    }

    private fun const(v: Json): Expr.Const = when {
        v["isnull"] != null -> Expr.Const(Expr.Const.Kind.NULL, null)
        v["ival"] != null -> Expr.Const(Expr.Const.Kind.INTEGER, (v["ival"]!!["ival"] as? Json.Num)?.text ?: "0")
        v["fval"] != null -> Expr.Const(Expr.Const.Kind.NUMERIC, v["fval"]!!["fval"]!!.str)
        v["sval"] != null -> Expr.Const(Expr.Const.Kind.STRING, v["sval"]!!["sval"]!!.str)
        v["bsval"] != null -> Expr.Const(Expr.Const.Kind.BITSTRING, v["bsval"]!!["bsval"]!!.str)
        v["boolval"] != null -> Expr.Const(Expr.Const.Kind.BOOLEAN, if ((v["boolval"]!!["boolval"] as? Json.Bool)?.value == true) "true" else "false")
        else -> unsupported("constant kind", v)
    }

    private fun aExpr(v: Json): Expr {
        val opParts = strings(v["name"])
        val opName = opParts.lastOrNull()?.let { if (opParts.size == 2) "\u0001" + opParts[0] + "\u0001" + it else it }
        return when (v["kind"]!!.str) {
            "AEXPR_OP" -> if (v["lexpr"] == null) Expr.Unary(opName!!, expr(v["rexpr"]!!)) else Expr.Binary(opName!!, expr(v["lexpr"]!!), expr(v["rexpr"]!!))
            "AEXPR_DISTINCT" -> Expr.Distinct(expr(v["lexpr"]!!), expr(v["rexpr"]!!), false)
            "AEXPR_NOT_DISTINCT" -> Expr.Distinct(expr(v["lexpr"]!!), expr(v["rexpr"]!!), true)
            "AEXPR_OP_ANY", "AEXPR_OP_ALL" -> Expr.AnyAll(opName!!, expr(v["lexpr"]!!), expr(v["rexpr"]!!), v["kind"]!!.str == "AEXPR_OP_ALL")
            "AEXPR_BETWEEN", "AEXPR_NOT_BETWEEN", "AEXPR_BETWEEN_SYM", "AEXPR_NOT_BETWEEN_SYM" -> {
                // x BETWEEN lo AND hi is x >= lo AND x <= hi; NOT BETWEEN is the opposite; SYMMETRIC accepts the bounds in either order
                val x = expr(v["lexpr"]!!); val bounds = v["rexpr"]!!["List"]!!["items"]!!.items.map(::expr)
                val (lo, hi) = bounds[0] to bounds[1]
                val within = Expr.And(listOf(Expr.Binary(">=", x, lo), Expr.Binary("<=", x, hi)))
                val kind = v["kind"]!!.str!!
                val between = if (kind.endsWith("_SYM")) Expr.Or(listOf(within, Expr.And(listOf(Expr.Binary(">=", x, hi), Expr.Binary("<=", x, lo))))) else within
                // NOT BETWEEN is x < lo OR x > hi, which is how PostgreSQL writes it back too
                if (kind == "AEXPR_NOT_BETWEEN") Expr.Or(listOf(Expr.Binary("<", x, lo), Expr.Binary(">", x, hi)))
                else if (kind.startsWith("AEXPR_NOT_")) Expr.Not(between) else between
            }
            "AEXPR_SIMILAR" -> {
                val r = v["rexpr"]!!["FuncCall"]; val args = r?.get("args")?.items?.map(::expr) ?: listOf(expr(v["rexpr"]!!))
                val call = Expr.Call(QName(null, "similar_to"), listOf(expr(v["lexpr"]!!)) + args.take(2))
                if (opName == "!~") Expr.Not(call) else call
            }
            "AEXPR_NULLIF" -> Expr.Call(QName(null, "nullif"), listOf(expr(v["lexpr"]!!), expr(v["rexpr"]!!)))
            "AEXPR_IN" -> Expr.In(expr(v["lexpr"]!!), v["rexpr"]!!["List"]!!["items"]!!.items.map(::expr), opName == "<>")
            "AEXPR_LIKE", "AEXPR_ILIKE" -> Expr.Like(expr(v["lexpr"]!!), expr(v["rexpr"]!!), v["kind"]!!.str == "AEXPR_ILIKE", opName == "!~~" || opName == "!~~*")
            else -> unsupported("operator form ${v["kind"]!!.str}", v)
        }
    }
}
