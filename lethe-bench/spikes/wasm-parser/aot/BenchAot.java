// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
import com.dylibso.chicory.runtime.*;
import com.dylibso.chicory.wasi.*;
import com.dylibso.chicory.wasm.*;
import com.dylibso.chicory.wasm.types.*;
import java.nio.file.*;
import java.util.*;

public class BenchAot {
    static class Longjmp extends RuntimeException { Longjmp() { super(null, null, false, false); } }
    static String unq(String s) { // decode a JSON string literal
        StringBuilder b = new StringBuilder(); for (int i = 1; i < s.length() - 1; i++) { char c = s.charAt(i); if (c != '\\') { b.append(c); continue; } char d = s.charAt(++i);
            switch (d) { case 'n': b.append('\n'); break; case 'r': b.append('\r'); break; case 't': b.append('\t'); break; case 'u': b.append((char) Integer.parseInt(s.substring(i + 1, i + 5), 16)); i += 4; break; default: b.append(d); } }
        return b.toString(); }
    public static void main(String[] a) throws Exception {
        boolean compile = a.length > 1 && a[1].equals("compile");
        long tl = System.nanoTime(); WasmModule module = lethe.gen.Parser16.load(); System.out.println("load ms: " + (System.nanoTime() - tl) / 1_000_000);
        var wasi = WasiPreview1.builder().build();
        var builder = ImportValues.builder().addFunction(wasi.toHostFunctions());
        builder.addFunction(new HostFunction("env", "emscripten_notify_memory_growth", FunctionType.of(List.of(ValType.I32), List.of()), (inst, args) -> null));
        builder.addFunction(new HostFunction("env", "_emscripten_throw_longjmp", FunctionType.of(List.of(), List.of()), (inst, args) -> { throw new Longjmp(); }));
        for (var imp : module.importSection().stream().toList()) {
            if (!(imp instanceof FunctionImport fi) || !fi.name().startsWith("invoke_")) continue;
            String sig = fi.name().substring(7); final boolean returns = sig.charAt(0) != 'v';
            var ft = module.typeSection().getType(fi.typeIndex());
            builder.addFunction(new HostFunction("env", fi.name(), ft, (inst, args) -> {
                long sp = inst.export("emscripten_stack_get_current").apply()[0];
                try { int f = inst.table(0).requiredRef((int) args[0]); long[] r = inst.getMachine().call(f, Arrays.copyOfRange(args, 1, args.length)); return returns ? r : null; }
                catch (Longjmp e) { inst.export("_emscripten_stack_restore").apply(sp); inst.export("setThrew").apply(1, 0); return returns ? new long[]{0} : null; } }));
        }
        long t0 = System.nanoTime();
        var bld = Instance.builder(module).withImportValues(builder.build());
        bld.withMachineFactory(lethe.gen.Parser16::create);
        Instance inst = bld.build(); inst.export("_initialize").apply();
        System.out.println("instantiate ms: " + (System.nanoTime() - t0) / 1_000_000);
        var mem = inst.memory(); var parse = inst.export("lethe_parse"); var malloc = inst.export("malloc"); var free = inst.export("lethe_free"); var rawFree = inst.export("free");
        List<String> sqls = new ArrayList<>(); for (String l : java.nio.file.Files.readAllLines(Path.of("/tmp/wasmspike/uniq.jsonl"))) sqls.add(unq(l));
        List<String> nat = new ArrayList<>(); for (String l : java.nio.file.Files.readAllLines(Path.of("/tmp/wasmspike/native.jsonl"))) nat.add(unq(l));
        int limit = a.length > 2 ? Integer.parseInt(a[2]) : sqls.size();
        int same = 0, diff = 0, errSame = 0; long total = 0; List<String> diffs = new ArrayList<>();
        StringBuilder dump = System.getenv("DUMP") != null ? new StringBuilder() : null;
        for (int round = 0; round < 2; round++) { same = 0; diff = 0; errSame = 0; long s0 = System.nanoTime();
            for (int i = 0; i < limit; i++) {
                byte[] b = (sqls.get(i) + "\0").getBytes(java.nio.charset.StandardCharsets.UTF_8);
                int p = (int) malloc.apply(b.length)[0]; mem.write(p, b);
                int out = (int) parse.apply(p)[0]; String json = mem.readCString(out); free.apply(out); rawFree.apply(p);
                String expect = nat.get(i); if (dump != null && round == 1) dump.append(json).append("\n");
                if (expect.startsWith("{\"lethe_error\"")) { if (json.startsWith("{\"lethe_error\"") && json.substring(0, Math.min(json.length(), 200)).contains(expect.substring(expect.indexOf("\"message\":"), expect.indexOf(",\"cursorpos\"")))) errSame++; else { diff++; if (diffs.size() < 3) diffs.add(sqls.get(i) + "\n  native=" + expect + "\n  wasm=" + json); } }
                else if (json.equals(expect)) same++; else { diff++; if (diffs.size() < 3) diffs.add(sqls.get(i).substring(0, Math.min(200, sqls.get(i).length())) + "\n  differs at " + firstDiff(json, expect)); }
            }
            long ms = (System.nanoTime() - s0) / 1_000_000;
            System.out.println("round " + round + ": " + limit + " statements, " + ms + " ms (" + (ms * 1000 / limit) + " us each); identical trees " + same + ", identical errors " + errSame + ", different " + diff);
        }
        diffs.forEach(System.out::println);
        if (dump != null) java.nio.file.Files.writeString(Path.of(System.getenv("DUMP")), dump);
    }
    static String firstDiff(String x, String y) { int i = 0; while (i < x.length() && i < y.length() && x.charAt(i) == y.charAt(i)) i++; return i + ": wasm '" + x.substring(i, Math.min(x.length(), i + 60)) + "' native '" + y.substring(i, Math.min(y.length(), i + 60)) + "'"; }
}
