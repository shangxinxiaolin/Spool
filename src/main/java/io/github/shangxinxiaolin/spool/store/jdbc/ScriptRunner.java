package io.github.shangxinxiaolin.spool.store.jdbc;

import io.github.shangxinxiaolin.spool.store.error.StoreException;

import java.util.ArrayList;
import java.util.List;

/**
 * Runs a migration script statement by statement. A JDBC {@code Statement} executes only the
 * first statement of a multi-statement string and leaves the rest to {@code getMoreResults}, whose
 * behaviour differs between drivers; a migration must not depend on that. The script is split at
 * the semicolons that end a statement, never inside a comment, a string or a quoted name.
 *
 * <p>Scripts hold plain DDL and data statements. A function or trigger body, which contains
 * semicolons of its own, is not supported.
 */
final class ScriptRunner {

    private ScriptRunner() {
    }

    /** Runs every statement of {@code script}, in order, inside the transaction. */
    static void run(JdbcTx tx, String script) {
        for (String statement : split(script)) {
            tx.execute(statement);
        }
    }

    /** Splits a script into its statements, without comments or surrounding whitespace. */
    static List<String> split(String script) {
        List<String> statements = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        int length = script.length();
        int i = 0;
        while (i < length) {
            char c = script.charAt(i);
            if (c == '\'' || c == '"' || c == '`') {
                int end = quoted(script, i, c);
                current.append(script, i, end);
                i = end;
            } else if (c == '-' && i + 1 < length && script.charAt(i + 1) == '-') {
                int end = script.indexOf('\n', i);
                i = end < 0 ? length : end + 1;
            } else if (c == '/' && i + 1 < length && script.charAt(i + 1) == '*') {
                int end = script.indexOf("*/", i + 2);
                if (end < 0) {
                    throw new StoreException("migration script has an unterminated comment");
                }
                i = end + 2;
            } else if (c == ';') {
                add(statements, current);
                current.setLength(0);
                i++;
            } else {
                current.append(c);
                i++;
            }
        }
        add(statements, current);
        return statements;
    }

    /** The index just past the string or quoted name that starts with {@code quote} at {@code start}. */
    private static int quoted(String script, int start, char quote) {
        int i = start + 1;
        while (i < script.length()) {
            if (script.charAt(i) != quote) {
                i++;
            } else if (i + 1 < script.length() && script.charAt(i + 1) == quote) {
                i += 2; // a doubled quote stands for the quote itself
            } else {
                return i + 1;
            }
        }
        throw new StoreException("migration script has an unterminated string or quoted name");
    }

    private static void add(List<String> statements, StringBuilder statement) {
        String sql = statement.toString().strip();
        if (!sql.isEmpty()) {
            statements.add(sql);
        }
    }
}
