/* SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 Sunbeamforce Limited */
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

/* Parse [sql]; returns JSON text: the parse tree, or {"lethe_error":{"message":...,"cursorpos":N,...}}; free with lethe_free. */
char *lethe_parse(const char *sql) {
    PgQueryParseResult r = pg_query_parse(sql);
    char *out;
    if (r.error) {
        char *m = json_escape(r.error->message ? r.error->message : ""), *c = json_escape(r.error->context ? r.error->context : ""), *f = json_escape(r.error->funcname ? r.error->funcname : ""), *fi = json_escape(r.error->filename ? r.error->filename : "");
        out = malloc(strlen(m) + strlen(c) + strlen(f) + strlen(fi) + 200);
        sprintf(out, "{\"lethe_error\":{\"message\":%s,\"cursorpos\":%d,\"lineno\":%d,\"context\":%s,\"funcname\":%s,\"filename\":%s}}", m, r.error->cursorpos, r.error->lineno, c, f, fi);
        free(m); free(c); free(f); free(fi);
    } else out = strdup(r.parse_tree);
    pg_query_free_parse_result(r);
    return out;
}
void lethe_free(char *p) { free(p); }
