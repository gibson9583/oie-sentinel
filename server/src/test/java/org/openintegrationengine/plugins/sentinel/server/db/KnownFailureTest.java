/*
 * OIE Sentinel — channel monitoring & alerting plugin.
 * Published under the terms of the Mozilla Public License 2.0.
 */
package org.openintegrationengine.plugins.sentinel.server.db;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

import org.junit.jupiter.api.Test;

/** What a known-failure marker lets through, and what it still fails. */
class KnownFailureTest {

    /** The rows the paging check expects, in order. */
    private static final List<Integer> EXPECTED = List.of(0, 1, 2, 3, 4);
    /**
     * #77 itself, as SQL Server returned it for the matrix's fixture (pages of two, read up to the first
     * short page): each page repeats the cursor's row, and row 4, stored exactly at the upper bound, is
     * missing. The db-matrix run on f763cb4 printed these sizes, 2, 2, 2, 1.
     */
    private static final List<List<Integer>> ISSUE_77 = List.of(List.of(0, 1), List.of(1, 2), List.of(2, 3),
            List.of(3));

    @Test
    void theIssuesFailureOnItsDatabaseIsANoteAndTheScenarioGoesOn() throws Exception {
        String out = captured(() -> KnownFailure.SQL_SERVER_PAGING.check("sqlserver", "paging",
                () -> {
                    throw new AssertionError("timestamp page bound ==> expected: <[2, 2, 1]> but was: <[2, 2, 2, 1]>");
                },
                () -> KnownFailure.isIssue77(ISSUE_77, EXPECTED, 2)));
        assertTrue(out.startsWith("NOTE: sqlserver paging failed as known (gibson9583/oie-sentinel#77"), out);

        out = captured(() -> KnownFailure.ORACLE_TIMESTAMP.check("oracle", "live state", () -> {
            throw new RepositoryException(new ClassCastException(
                    "class oracle.sql.TIMESTAMP cannot be cast to class java.sql.Timestamp"));
        }));
        assertTrue(out.startsWith("NOTE: oracle live state failed as known (gibson9583/oie-sentinel#76"), out);
    }

    @Test
    void aPassOnTheMarkedDatabaseSaysTheMarkerCanGo() throws Exception {
        String out = captured(() -> KnownFailure.SQL_SERVER_PAGING.check("sqlserver", "paging", () -> { }));
        assertTrue(out.startsWith("PASS: sqlserver paging. NOTE: gibson9583/oie-sentinel#77 no longer breaks it"), out);
        assertTrue(out.contains("so this marker can go"), out);
    }

    /**
     * The review's case: an empty first page was reported as the repeated
     * cursor row before any cursor existed. Only the pages SQL Server was
     * measured to return are the known failure.
     */
    @Test
    void theSqlServerPagingMarkerCoversOnlySqlServersOwnPages() {
        assertThrows(AssertionError.class, () -> KnownFailure.SQL_SERVER_PAGING.check("sqlserver", "paging",
                () -> { throw new AssertionError("timestamp page bound ==> expected: <2> but was: <0>"); }));
        for (List<List<Integer>> pages : List.of(
                List.<List<Integer>>of(List.of()),
                List.of(List.of(0, 1), List.of(3, 4)),
                // The reviewer's three: a repeat plus a skipped row, a repeat after a wrong first page, and a
                // repeat plus another duplicate further on.
                List.of(List.of(0, 1), List.of(1, 3), List.of(3, 4)),
                List.of(List.of(1, 2), List.of(2, 3)),
                List.of(List.of(0, 1), List.of(1, 2), List.of(2, 1)),
                // Round 5's reviewer: a repeat and then the rows stop, so the tail is missing.
                List.of(List.of(0, 1), List.of(1)),
                List.of(List.of(0, 1), List.of(1, 2), List.of(2)),
                // A short page before the end, and the pages read only up to a full page.
                List.of(List.of(0, 1), List.of(1), List.of(2, 3), List.of(3, 4), List.of(4)),
                List.of(List.of(0, 1), List.of(1, 2), List.of(2, 3)),
                // A repeat and an extra row at the end.
                List.of(List.of(0, 1), List.of(1, 2), List.of(2, 3), List.of(3, 4), List.of(4, 5), List.of(5)),
                // Round 6's reviewer: a partial repeat, a skipped row and an empty page.
                List.of(List.of(0, 1), List.of(1, 2), List.of(3, 4), List.<Integer>of()),
                // The cursor repeated with the upper bound kept, which round 6 modelled and SQL Server never
                // returned: the same comparison that repeats the cursor drops the row at the bound.
                List.of(List.of(0, 1), List.of(1, 2), List.of(2, 3), List.of(3, 4), List.of(4)),
                // The row at the bound dropped without the repeat.
                List.of(List.of(0, 1), List.of(2, 3), List.<Integer>of()),
                // #77's pages read past the first short page.
                List.of(List.of(0, 1), List.of(1, 2), List.of(2, 3), List.of(3), List.of(3)))) {
            assertFalse(KnownFailure.isIssue77(pages, EXPECTED, 2), pages.toString());
            assertThrows(AssertionError.class, () -> KnownFailure.SQL_SERVER_PAGING.check("sqlserver", "paging",
                    () -> { throw new AssertionError("wrong pages"); },
                    () -> KnownFailure.isIssue77(pages, EXPECTED, 2)), pages.toString());
        }
        assertTrue(KnownFailure.isIssue77(ISSUE_77, EXPECTED, 2), "#77 itself");
        assertFalse(KnownFailure.isIssue77(List.of(List.of(0, 1), List.of(2, 3), List.of(4)), EXPECTED, 2),
                "the right pages are not the issue's failure");
        assertEquals(List.of(List.of(0, 1), List.of(1, 2), List.of(2)),
                KnownFailure.issue77Pages(List.of(0, 1, 2, 3), 2), "a last full page ending one before the bound");
    }

    @Test
    void anyOtherFailureOrDatabaseFailsAsUsual() {
        assertThrows(AssertionError.class, () -> KnownFailure.SQL_SERVER_PAGING.check("derby", "paging",
                () -> { throw new AssertionError("a real failure"); }));
        assertThrows(IllegalStateException.class, () -> KnownFailure.SQL_SERVER_PAGING.check("sqlserver", "paging",
                () -> { throw new IllegalStateException("not the issue's failure"); }));
        assertThrows(ClassCastException.class, () -> KnownFailure.ORACLE_TIMESTAMP.check("oracle", "live state",
                () -> { throw new ClassCastException("some other cast"); }));
        assertThrows(RepositoryException.class, () -> KnownFailure.ORACLE_TIMESTAMP.check("postgres", "live state",
                () -> { throw new RepositoryException(new ClassCastException("oracle.sql.TIMESTAMP")); }));
    }

    private static String captured(KnownFailure.Check check) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        PrintStream original = System.out;
        System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
        try {
            assertDoesNotThrow(check::run);
        } finally {
            System.setOut(original);
        }
        return out.toString(StandardCharsets.UTF_8);
    }
}
