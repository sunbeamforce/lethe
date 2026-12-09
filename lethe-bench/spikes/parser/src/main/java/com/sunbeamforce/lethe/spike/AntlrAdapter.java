// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.spike;

import com.sunbeamforce.lethe.spike.pg.PostgreSQLLexer;
import com.sunbeamforce.lethe.spike.pg.PostgreSQLParser;
import org.antlr.v4.runtime.*;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/** ANTLR4 PostgreSQL grammar from antlr/grammars-v4 (sql/postgresql, MIT). Accepts a statement when the root rule parses without syntax errors. */
final class AntlrAdapter {
    static Function<String, ParserSpike.Verdict> create() {
        return sql -> {
            List<String> errors = new ArrayList<>();
            BaseErrorListener listener = new BaseErrorListener() {
                @Override public void syntaxError(Recognizer<?, ?> r, Object o, int line, int col, String msg, RecognitionException e) { errors.add(line + ":" + col + " " + msg); }
            };
            PostgreSQLLexer lexer = new PostgreSQLLexer(CharStreams.fromString(sql));
            lexer.removeErrorListeners(); lexer.addErrorListener(listener);
            PostgreSQLParser parser = new PostgreSQLParser(new CommonTokenStream(lexer));
            parser.removeErrorListeners(); parser.addErrorListener(listener);
            parser.root();
            return errors.isEmpty() ? new ParserSpike.Verdict(true, "") : new ParserSpike.Verdict(false, errors.get(0));
        };
    }
}
