/*
 * OIE Sentinel — channel monitoring & alerting plugin.
 * Published under the terms of the Mozilla Public License 2.0.
 */
package org.openintegrationengine.plugins.sentinel.server.db;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

/**
 * A matrix check that a filed upstream issue breaks on one database. On that
 * database a failure matching the issue's signature prints a NOTE naming the
 * issue and lets the scenario go on; a pass prints PASS and a NOTE that the
 * marker can go. Any other failure, and every other database, fails as usual.
 * The marker covers only the check the issue breaks, so the rest stays strict.
 * A marker can also need the check's own evidence that the failure is the
 * issue's: the SQL Server paging marker counts an assertion failure only when
 * the pages are exactly the ones SQL Server was measured to return, so an
 * empty first page, or any other wrong result, fails normally.
 */
final class KnownFailure {

    /** One check that may throw. */
    interface Check {
        void run() throws Exception;
    }

    private final String vendor;
    private final String issue;
    private final String breaks;
    private final Predicate<Throwable> signature;
    private final boolean needsEvidence;

    /**
     * @param vendor    the database the issue affects
     * @param issue     the issue, as {@code owner/repo#N}
     * @param breaks    what the issue breaks there, in a few words
     * @param signature whether a failure is the one the issue describes
     */
    KnownFailure(String vendor, String issue, String breaks, Predicate<Throwable> signature) {
        this(vendor, issue, breaks, signature, false);
    }

    /** @param needsEvidence whether a failure counts only with the check's evidence; see the class comment */
    private KnownFailure(String vendor, String issue, String breaks, Predicate<Throwable> signature,
            boolean needsEvidence) {
        this.vendor = vendor;
        this.issue = issue;
        this.breaks = breaks;
        this.signature = signature;
        this.needsEvidence = needsEvidence;
    }

    /**
     * gibson9583/oie-sentinel#77: SQL Server's DATETIME compared with a bound sent as datetime2 repeats the
     * paging cursor's row and drops the row stored exactly at the upper bound.
     */
    static final KnownFailure SQL_SERVER_PAGING = new KnownFailure("sqlserver", "gibson9583/oie-sentinel#77",
            "timestamp paging repeats the cursor's row and drops the row at the upper bound",
            failure -> failure instanceof AssertionError, true);

    /** gibson9583/oie-sentinel#76: the Oracle driver's oracle.sql.TIMESTAMP is cast to java.sql.Timestamp. */
    static final KnownFailure ORACLE_TIMESTAMP = new KnownFailure("oracle", "gibson9583/oie-sentinel#76",
            "repository reads of a timestamp", KnownFailure::isOracleTimestampCast);

    /** Runs the check; see the class comment for what a failure does on the marked database. */
    void check(String database, String label, Check check) throws Exception {
        check(database, label, check, null);
    }

    /**
     * @param seen whether what the check saw is the issue's failure; a marker
     *             that needs evidence fails as usual without it
     */
    void check(String database, String label, Check check, BooleanSupplier seen) throws Exception {
        if (!vendor.equals(database)) {
            check.run();
            return;
        }
        try {
            check.run();
        } catch (Exception | AssertionError failure) {
            if (!signature.test(failure) || (needsEvidence && (seen == null || !seen.getAsBoolean()))) {
                throw failure;
            }
            System.out.println("NOTE: " + database + " " + label + " failed as known (" + issue + ": " + breaks
                    + "): " + failure);
            return;
        }
        System.out.println("PASS: " + database + " " + label + ". NOTE: " + issue + " no longer breaks it ("
                + breaks + "), so this marker can go.");
    }

    /**
     * Whether pages read with a cursor, up to the first short page, are
     * exactly the ones {@link #issue77Pages} says SQL Server returns.
     */
    static boolean isIssue77(List<? extends List<?>> pages, List<?> expected, int limit) {
        return pages.equals(issue77Pages(expected, limit));
    }

    /**
     * The pages SQL Server returns under #77, as measured on SQL Server 2022
     * at compatibility level 160 with mssql-jdbc. Each stored DATETIME is a
     * fraction of a millisecond later than the same time read back and bound
     * as datetime2, so the row stored exactly at the upper bound is never
     * returned, and every page after the first starts with the cursor's row
     * again. Pages of {@code limit} rows, read up to the first short page: for
     * rows 0 to 4 in pages of 2, {@code [0, 1] [1, 2] [2, 3] [3]}.
     *
     * @param expected every row the reads should return, in order; the last is
     *                 stored exactly at the upper bound
     * @param limit    the page size asked for, at least 2
     */
    static List<List<Object>> issue77Pages(List<?> expected, int limit) {
        if (limit < 2 || expected.isEmpty()) {
            throw new IllegalArgumentException("pages of at least 2 rows, at least one row");
        }
        List<?> returned = expected.subList(0, expected.size() - 1);
        List<List<Object>> pages = new ArrayList<>();
        for (int start = 0; ; start += limit - 1) {
            List<Object> page = new ArrayList<>(returned.subList(Math.min(start, returned.size()),
                    Math.min(start + limit, returned.size())));
            pages.add(page);
            if (page.size() < limit) {
                return pages;
            }
        }
    }

    private static boolean isOracleTimestampCast(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof ClassCastException && String.valueOf(cause.getMessage()).contains("oracle.sql.TIMESTAMP")) {
                return true;
            }
        }
        return false;
    }
}
