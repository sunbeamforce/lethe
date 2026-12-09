// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.spike;

import java.lang.foreign.*;
import java.lang.invoke.MethodHandle;
import java.nio.file.*;
import java.util.*;
import java.util.function.Function;
import java.util.TreeMap;

/**
 * Runs one parser over the statement inventory (lethe-bench/target/statements.tsv) and prints one line per statement:
 * group, file, index, oracleValid, parserAccepted, microseconds, message. Usage: ParserSpike <parser> <tsv> [libpg_query.dylib]
 * parsers: libpg_query, jsqlparser, antlr (added after the grammar is generated).
 */
public class ParserSpike {
    record Verdict(boolean accepted, String message) {}

    static String unescape(String s) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length()) { char n = s.charAt(++i); b.append(n == 'n' ? '\n' : n == 't' ? '\t' : n); } else b.append(c);
        }
        return b.toString();
    }

    static Function<String, Verdict> libpgQuery(String lib) throws Throwable {
        Linker linker = Linker.nativeLinker();
        SymbolLookup sym = SymbolLookup.libraryLookup(Path.of(lib), Arena.global());
        StructLayout result = MemoryLayout.structLayout(ValueLayout.ADDRESS.withName("parse_tree"), ValueLayout.ADDRESS.withName("stderr_buffer"), ValueLayout.ADDRESS.withName("error"));
        MethodHandle parse = linker.downcallHandle(sym.find("pg_query_parse").orElseThrow(), FunctionDescriptor.of(result, ValueLayout.ADDRESS));
        MethodHandle free = linker.downcallHandle(sym.find("pg_query_free_parse_result").orElseThrow(), FunctionDescriptor.ofVoid(result));
        return sql -> {
            try (Arena a = Arena.ofConfined()) {
                MemorySegment in = a.allocateFrom(sql);
                MemorySegment res = (MemorySegment) parse.invoke((SegmentAllocator) a, in);
                MemorySegment err = res.get(ValueLayout.ADDRESS, 16);
                Verdict v;
                if (err.address() == 0) v = new Verdict(true, "");
                else {
                    MemorySegment e = err.reinterpret(40);
                    String msg = e.get(ValueLayout.ADDRESS, 0).reinterpret(Long.MAX_VALUE).getString(0);
                    v = new Verdict(false, msg + " @" + e.get(ValueLayout.JAVA_INT, 28));
                }
                free.invoke(res);
                return v;
            } catch (Throwable t) { throw new RuntimeException(t); }
        };
    }

    /** libpg_query parse tree as JSON (null when the statement is rejected). */
    static Function<String, String> libpgQueryTree(String lib) throws Throwable {
        Linker linker = Linker.nativeLinker();
        SymbolLookup sym = SymbolLookup.libraryLookup(Path.of(lib), Arena.global());
        StructLayout result = MemoryLayout.structLayout(ValueLayout.ADDRESS.withName("parse_tree"), ValueLayout.ADDRESS.withName("stderr_buffer"), ValueLayout.ADDRESS.withName("error"));
        MethodHandle parse = linker.downcallHandle(sym.find("pg_query_parse").orElseThrow(), FunctionDescriptor.of(result, ValueLayout.ADDRESS));
        MethodHandle free = linker.downcallHandle(sym.find("pg_query_free_parse_result").orElseThrow(), FunctionDescriptor.ofVoid(result));
        return sql -> {
            try (Arena a = Arena.ofConfined()) {
                MemorySegment res = (MemorySegment) parse.invoke((SegmentAllocator) a, a.allocateFrom(sql));
                String json = res.get(ValueLayout.ADDRESS, 16).address() != 0 ? null : res.get(ValueLayout.ADDRESS, 0).reinterpret(Long.MAX_VALUE).getString(0);
                free.invoke(res);
                return json;
            } catch (Throwable t) { throw new RuntimeException(t); }
        };
    }

    /** Prints one line per statement: group, file, index, top-level statement kind, then the node kinds, function names and operators it contains. */
    static void nodes(String tsv, String lib) throws Throwable {
        Function<String, String> tree = libpgQueryTree(lib);
        java.util.regex.Pattern kind = java.util.regex.Pattern.compile("\"([A-Z][A-Za-z_]+)\":\\{"), top = java.util.regex.Pattern.compile("\"stmt\":\\{\"([A-Za-z_]+)\""),
            fn = java.util.regex.Pattern.compile("\"funcname\":\\[(?:\\{\"String\":\\{\"sval\":\"[^\"]*\"\\}\\},?)*\\]"), sval = java.util.regex.Pattern.compile("\"sval\":\"([^\"]*)\""),
            aexpr = java.util.regex.Pattern.compile("\"A_Expr\":\\{(?:\"kind\":\"([A-Z_]+)\",)?\"name\":\\[\\{\"String\":\\{\"sval\":\"([^\"]*)\"");
        for (String line : Files.readAllLines(Path.of(tsv))) {
            if (line.isBlank()) continue; String[] r = line.split("\t", 6);
            if (!r[3].equals("1")) continue;
            String json = tree.apply(unescape(r[5])); if (json == null) continue;
            var m = top.matcher(json); String tk = m.find() ? m.group(1) : "?";
            Set<String> kinds = new TreeSet<>(); var km = kind.matcher(json); while (km.find()) kinds.add(km.group(1));
            Set<String> fns = new TreeSet<>(); var fm = fn.matcher(json); while (fm.find()) { var sm = sval.matcher(fm.group()); String last = null; while (sm.find()) last = sm.group(1); if (last != null) fns.add(last); }
            Set<String> ops = new TreeSet<>(); var am = aexpr.matcher(json); while (am.find()) ops.add((am.group(1) == null ? "OP" : am.group(1)) + ":" + am.group(2));
            System.out.println("NODES\t" + r[0] + "\t" + r[1] + "\t" + r[2] + "\t" + tk + "\t" + String.join(",", kinds) + "\t" + String.join(",", fns) + "\t" + String.join(",", ops));
        }
    }

    static Function<String, Verdict> jsqlparser() {
        return sql -> {
            try { net.sf.jsqlparser.parser.CCJSqlParserUtil.parse(sql); return new Verdict(true, ""); }
            catch (Throwable t) { return new Verdict(false, String.valueOf(t.getMessage()).lines().findFirst().orElse(t.toString())); }
        };
    }

    /** File-level stress test: parses each whole .sql file with libpg_query (ground truth) and the ANTLR grammar. Usage: ParserSpike files <dir> <libpg_query.dylib> */
    static void files(String dir, String lib) throws Throwable {
        Function<String, Verdict> pg = libpgQuery(lib), antlr = AntlrAdapter.create();
        List<Path> files; try (var s = Files.list(Path.of(dir))) { files = s.filter(f -> f.toString().endsWith(".sql")).sorted().toList(); }
        int n = 0, pgOk = 0, bothOk = 0, antlrRejectsValid = 0, antlrAcceptsInvalid = 0, bothReject = 0; long pgUs = 0, antlrUs = 0;
        for (Path f : files) {
            String sql = Files.readString(f);
            long t0 = System.nanoTime(); Verdict a = pg.apply(sql); long t1 = System.nanoTime(); Verdict b = antlr.apply(sql); long t2 = System.nanoTime();
            pgUs += (t1 - t0) / 1000; antlrUs += (t2 - t1) / 1000; n++;
            if (a.accepted()) pgOk++;
            String kind = a.accepted() && b.accepted() ? "both-accept" : a.accepted() ? "ANTLR-REJECTS-VALID" : b.accepted() ? "ANTLR-ACCEPTS-INVALID" : "both-reject";
            switch (kind) { case "both-accept" -> bothOk++; case "ANTLR-REJECTS-VALID" -> antlrRejectsValid++; case "ANTLR-ACCEPTS-INVALID" -> antlrAcceptsInvalid++; default -> bothReject++; }
            System.out.println("FILE\t" + f.getFileName() + "\t" + kind + "\t" + (t1 - t0) / 1000 + "us\t" + (t2 - t1) / 1000 + "us\t" + (a.accepted() ? "" : "pg: " + a.message().replace('\n', ' ')) + (b.accepted() ? "" : " | antlr: " + b.message().replace('\n', ' ')));
        }
        System.out.println("SUMMARY files=" + n + " libpg_query accepts " + pgOk + " | both accept " + bothOk + ", ANTLR rejects valid " + antlrRejectsValid + ", ANTLR accepts invalid " + antlrAcceptsInvalid + ", both reject " + bothReject + " | libpg_query total " + pgUs / 1000 + " ms, ANTLR total " + antlrUs / 1000 + " ms");
    }

    /** Splits SQL on top-level semicolons (respects quotes, dollar quoting, comments); psql meta-command lines (leading backslash) are dropped first. */
    static List<String> split(String script) {
        StringBuilder clean = new StringBuilder();
        for (String line : script.split("\n", -1)) if (!line.stripLeading().startsWith("\\")) clean.append(line).append('\n');
        String s = clean.toString(); List<String> out = new ArrayList<>(); StringBuilder cur = new StringBuilder();
        boolean inQ = false; String dollar = null; boolean lineC = false; int blockC = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (lineC) { if (c == '\n') lineC = false; continue; }
            if (blockC > 0) { if (c == '*' && i + 1 < s.length() && s.charAt(i + 1) == '/') { blockC--; i++; } else if (c == '/' && i + 1 < s.length() && s.charAt(i + 1) == '*') { blockC++; i++; } continue; }
            if (dollar != null) { if (s.startsWith(dollar, i)) { cur.append(dollar); i += dollar.length() - 1; dollar = null; } else cur.append(c); continue; }
            if (inQ) { cur.append(c); if (c == '\'') { if (i + 1 < s.length() && s.charAt(i + 1) == '\'') { cur.append('\''); i++; } else inQ = false; } continue; }
            if (c == '\'') { inQ = true; cur.append(c); }
            else if (c == '-' && i + 1 < s.length() && s.charAt(i + 1) == '-') lineC = true;
            else if (c == '/' && i + 1 < s.length() && s.charAt(i + 1) == '*') { blockC = 1; i++; }
            else if (c == '$') { var m = java.util.regex.Pattern.compile("^\\$[A-Za-z_]*\\$").matcher(s.substring(i)); if (m.find()) { dollar = m.group(); cur.append(dollar); i += dollar.length() - 1; } else cur.append(c); }
            else if (c == ';') { String x = cur.toString().trim(); if (!x.isEmpty()) out.add(x); cur.setLength(0); }
            else cur.append(c);
        }
        String x = cur.toString().trim(); if (!x.isEmpty()) out.add(x);
        return out;
    }

    /** Statement-level comparison on files split into statements. Usage: ParserSpike stmts <dir> <libpg_query.dylib> */
    static void stmts(String dir, String lib) throws Throwable {
        Function<String, Verdict> pg = libpgQuery(lib), antlr = AntlrAdapter.create();
        List<Path> files; try (var s = Files.list(Path.of(dir))) { files = s.filter(f -> f.toString().endsWith(".sql")).sorted().toList(); }
        int n = 0, pgOk = 0, bothOk = 0, rejValid = 0, accInvalidSyntax = 0, accInvalidOther = 0, bothRej = 0;
        Map<String, Integer> otherKinds = new TreeMap<>(); List<String> rej = new ArrayList<>(), accSyn = new ArrayList<>();
        for (Path f : files) {
            for (String sql : split(Files.readString(f))) {
                Verdict a = pg.apply(sql), b = antlr.apply(sql); n++;
                if (a.accepted()) { pgOk++; if (b.accepted()) bothOk++; else { rejValid++; if (rej.size() < 25) rej.add(f.getFileName() + ": " + sql.replace('\n', ' ').substring(0, Math.min(90, sql.replace('\n', ' ').length())) + " || " + b.message()); } }
                else if (b.accepted()) { if (a.message().startsWith("syntax error")) { accInvalidSyntax++; if (accSyn.size() < 25) accSyn.add(f.getFileName() + ": " + a.message() + " :: " + sql.replace('\n', ' ').substring(0, Math.min(80, sql.replace('\n', ' ').length()))); } else { accInvalidOther++; String key = a.message().replaceAll(" @.*", "").replaceAll("\"[^\"]*\"", "\"..\""); otherKinds.merge(key.substring(0, Math.min(60, key.length())), 1, Integer::sum); } }
                else bothRej++;
            }
        }
        System.out.println("STMTS total=" + n + " libpg_query accepts " + pgOk + " | both accept " + bothOk + ", ANTLR REJECTS valid " + rejValid + " | Postgres rejects " + (n - pgOk) + ": ANTLR also rejects " + bothRej + ", ANTLR accepts with Postgres SYNTAX error " + accInvalidSyntax + ", ANTLR accepts with other (semantic/parser-action) Postgres error " + accInvalidOther);
        rej.forEach(x -> System.out.println("REJECTED-VALID " + x)); accSyn.forEach(x -> System.out.println("ACCEPTED-SYNTAX-ERROR " + x));
        otherKinds.entrySet().stream().sorted((x, y) -> y.getValue() - x.getValue()).limit(12).forEach(e -> System.out.println("OTHER-KIND " + e.getValue() + " x " + e.getKey()));
    }

    public static void main(String[] args) throws Throwable {
        if (args[0].equals("stmts")) { stmts(args[1], args[2]); return; }
        if (args[0].equals("nodes")) { nodes(args[1], args[2]); return; }
        if (args[0].equals("files")) { files(args[1], args[2]); return; }
        String parser = args[0];
        Function<String, Verdict> p = switch (parser) {
            case "libpg_query" -> libpgQuery(args[2]);
            case "jsqlparser" -> jsqlparser();
            case "antlr" -> AntlrAdapter.create();
            default -> throw new IllegalArgumentException(parser);
        };
        List<String[]> rows = new ArrayList<>();
        for (String line : Files.readAllLines(Path.of(args[1]))) if (!line.isBlank()) rows.add(line.split("\t", 6));
        // warm up on the first 20 statements, then time every statement
        for (int i = 0; i < Math.min(20, rows.size()); i++) p.apply(unescape(rows.get(i)[5]));
        long total = 0;
        for (String[] r : rows) {
            long t = System.nanoTime();
            Verdict v = p.apply(unescape(r[5]));
            long us = (System.nanoTime() - t) / 1000; total += us;
            System.out.println("ROW\t" + String.join("\t", r[0], r[1], r[2], r[3], v.accepted() ? "1" : "0", Long.toString(us), v.message().replace('\n', ' ').replace('\t', ' ')));
        }
        System.out.println("TOTAL\t" + parser + "\t" + rows.size() + " statements\t" + total / 1000 + " ms");
    }
}
