// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
import com.dylibso.chicory.runtime.*;
import com.dylibso.chicory.wasi.*;
import com.dylibso.chicory.wasm.*;
import com.dylibso.chicory.wasm.types.*;
import java.nio.file.*;
import java.util.List;

public class Spike {
    static class Longjmp extends RuntimeException { Longjmp() { super(null, null, false, false); } }

    public static void main(String[] a) throws Exception {
        long t0 = System.nanoTime();
        WasmModule module = Parser.parse(Path.of(a[0]));
        var wasi = WasiPreview1.builder().build();
        var builder = ImportValues.builder().addFunction(wasi.toHostFunctions());
        var ctr = new Object[1];
        builder.addFunction(new HostFunction("env", "emscripten_notify_memory_growth", FunctionType.of(List.of(ValType.I32), List.of()), (inst, args) -> null));
        builder.addFunction(new HostFunction("env", "_emscripten_throw_longjmp", FunctionType.of(List.of(), List.of()), (inst, args) -> { throw new Longjmp(); }));
        for (int n = 0; n < 4; n++) {
            final int nargs = new int[]{2, 1, 0, 0}[n]; // invoke_iii (2 args after index), invoke_ii (1), invoke_i (0), invoke_v (0)
            String name = new String[]{"invoke_iii", "invoke_ii", "invoke_i", "invoke_v"}[n];
            boolean returns = n < 3;
            List<ValType> params = new java.util.ArrayList<>(); params.add(ValType.I32); for (int i = 0; i < nargs; i++) params.add(ValType.I32);
            builder.addFunction(new HostFunction("env", name, FunctionType.of(params, returns ? List.of(ValType.I32) : List.of()), (inst, args) -> {
                long sp = inst.export("emscripten_stack_get_current").apply()[0];
                try {
                    int funcId = inst.table(0).requiredRef((int) args[0]);
                    long[] rest = java.util.Arrays.copyOfRange(args, 1, args.length);
                    long[] r = inst.getMachine().call(funcId, rest);
                    return returns ? r : null;
                } catch (Longjmp e) {
                    inst.export("_emscripten_stack_restore").apply(sp);
                    inst.export("setThrew").apply(1, 0);
                    return returns ? new long[]{0} : null;
                }
            }));
        }
        var bld = Instance.builder(module).withImportValues(builder.build());
        if (a.length > 1 && a[1].equals("compile")) bld.withMachineFactory(com.dylibso.chicory.compiler.MachineFactoryCompiler::compile);
        Instance inst = bld.build();
        inst.export("_initialize").apply();
        long t1 = System.nanoTime();
        System.out.println("load+init ms: " + (t1 - t0) / 1_000_000);
        var mem = inst.memory();
        var parse = inst.export("lethe_parse"); var malloc = inst.export("malloc"); var free = inst.export("lethe_free"); var rawFree = inst.export("free");
        String[] sqls = {"select 1", "select * from t where a = 1 and b in (1,2,3)", "create table x (id serial primary key, name text not null default 'a')", "selec 1", "insert into t values (1, 'it''s')", "select a from t where"};
        for (String sql : sqls) {
            byte[] b = (sql + "\0").getBytes(java.nio.charset.StandardCharsets.UTF_8);
            int p = (int) malloc.apply(b.length)[0]; mem.write(p, b);
            long r0 = System.nanoTime();
            int out = (int) parse.apply(p)[0];
            long r1 = System.nanoTime();
            String json = mem.readCString(out);
            free.apply(out); rawFree.apply(p);
            System.out.println((r1 - r0) / 1000 + " us | " + sql + " -> " + json.substring(0, Math.min(json.length(), 150)));
        }
        // speed: 2000 parses
        byte[] b = ("select a.id, b.name from a join b on a.id = b.id where a.x > 10 and b.y in (1,2,3) order by 1 limit 5\0").getBytes();
        long s = System.nanoTime();
        for (int i = 0; i < 2000; i++) { int p = (int) malloc.apply(b.length)[0]; mem.write(p, b); int out = (int) parse.apply(p)[0]; free.apply(out); rawFree.apply(p); }
        System.out.println("2000 parses ms: " + (System.nanoTime() - s) / 1_000_000);
    }
}
