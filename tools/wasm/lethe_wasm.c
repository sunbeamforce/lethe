/* SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Sunbeamforce Limited */
/* Thin C wrapper around libpg_query for the WebAssembly build (tools/wasm/build-wasm.sh). Not part of libpg_query.
 * Both entry points return a malloc'ed UTF-8 JSON text that the host releases with lethe_free: the parse tree on success, or
 * {"lethe_error":{"message":..,"cursorpos":N,"lineno":N,"context":..,"funcname":..,"filename":..}} on a syntax error. */
#include "pg_query.h"
#include <stdlib.h>
#include <string.h>
#include <stdio.h>

static char *json_escape(const char *s) {
    size_t n = strlen(s); char *out = malloc(n * 6 + 3); char *p = out; *p++ = '"';
    for (size_t i = 0; i < n; i++) {
        unsigned char c = (unsigned char) s[i];
        if (c == '"' || c == '\\') { *p++ = '\\'; *p++ = c; }
        else if (c == '\n') { *p++ = '\\'; *p++ = 'n'; }
        else if (c < 0x20) { p += sprintf(p, "\\u%04x", c); }
        else *p++ = c;
    }
    *p++ = '"'; *p = 0; return out;
}

static char *error_json(const PgQueryError *e) {
    char *m = json_escape(e->message ? e->message : ""), *c = json_escape(e->context ? e->context : ""),
         *f = json_escape(e->funcname ? e->funcname : ""), *fi = json_escape(e->filename ? e->filename : "");
    char *out = malloc(strlen(m) + strlen(c) + strlen(f) + strlen(fi) + 200);
    sprintf(out, "{\"lethe_error\":{\"message\":%s,\"cursorpos\":%d,\"lineno\":%d,\"context\":%s,\"funcname\":%s,\"filename\":%s}}", m, e->cursorpos, e->lineno, c, f, fi);
    free(m); free(c); free(f); free(fi);
    return out;
}

char *lethe_parse(const char *sql) {
    PgQueryParseResult r = pg_query_parse(sql);
    char *out = r.error ? error_json(r.error) : strdup(r.parse_tree);
    pg_query_free_parse_result(r);
    return out;
}

char *lethe_parse_plpgsql(const char *sql) {
    PgQueryPlpgsqlParseResult r = pg_query_parse_plpgsql(sql);
    char *out = r.error ? error_json(r.error) : strdup(r.plpgsql_funcs);
    pg_query_free_plpgsql_parse_result(r);
    return out;
}

void lethe_free(char *p) { free(p); }
