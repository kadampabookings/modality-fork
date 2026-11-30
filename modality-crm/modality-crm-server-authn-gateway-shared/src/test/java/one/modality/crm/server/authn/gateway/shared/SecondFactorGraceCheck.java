package one.modality.crm.server.authn.gateway.shared;

import java.time.LocalDate;

/**
 * The grace period under {@code required} (David, 2026-11-30): each account's deadline is the later of the set-up-by
 * date and its creation day plus the grace days; before it the back office opens as usual, from it an account without an
 * approved device gets the setup screen only.
 *
 * <p>No test framework; main() exits non-zero on failure, like the checks next door.
 */
public class SecondFactorGraceCheck {

    static int pass = 0, fail = 0;

    static void check(String what, boolean ok) {
        if (ok) { pass++; System.out.println("  ok   " + what); }
        else { fail++; System.out.println("  FAIL " + what); }
    }

    public static void main(String[] args) {
        System.out.println("SecondFactorGraceCheck");
        LocalDate today = LocalDate.now();
        LocalDate in10 = today.plusDays(10), ago10 = today.minusDays(10);

        SecondFactorPolicy grace = SecondFactorPolicy.of("required", in10, 14);
        check("required with a date is in force from the deploy", grace.isRequiredConfigured());
        check("...and forces first-device approval during the grace period", grace.isFactorApprovalRequired());
        check("an old account (no creation date) has the set-up-by date", in10.equals(grace.deadlineFor(null)));
        check("...and is not in setup yet", !grace.isSetupFirstFor(null));
        check("an account created long ago has the set-up-by date", in10.equals(grace.deadlineFor(today.minusYears(1))));

        SecondFactorPolicy passed = SecondFactorPolicy.of("required", ago10, 14);
        check("after the date, an old account is in setup", passed.isSetupFirstFor(null));
        check("...the policy says the date has arrived", passed.isRequiredNow());
        LocalDate newStaff = today.minusDays(3);
        check("a login created 3 days ago has its own 14 days", newStaff.plusDays(14).equals(passed.deadlineFor(newStaff)));
        check("...so it is not in setup yet", !passed.isSetupFirstFor(newStaff));
        check("a login created 14 days ago is in setup today", passed.isSetupFirstFor(today.minusDays(14)));
        check("a login created 13 days ago is not", !passed.isSetupFirstFor(today.minusDays(13)));

        SecondFactorPolicy noGrace = SecondFactorPolicy.of("required", ago10, 0);
        check("with no grace days, a brand-new login is in setup at once", noGrace.isSetupFirstFor(today));
        check("deadline on the set-up-by date itself counts as arrived", SecondFactorPolicy.of("required", today, 0).isSetupFirstFor(null));

        SecondFactorPolicy optional = SecondFactorPolicy.of("optional", ago10, 14);
        check("optional has no deadline", optional.deadlineFor(null) == null && !optional.isSetupFirstFor(null));
        check("...and no grace days", optional.getGraceDays() == 0 && !optional.isRequiredConfigured());
        SecondFactorPolicy noDate = SecondFactorPolicy.of("required", null, 14);
        check("required without a date is not in force", !noDate.isRequiredConfigured() && noDate.deadlineFor(null) == null);

        check("grace days parse", SecondFactorPolicy.parseGraceDays(" 14 ") == 14);
        check("unset grace days are 0", SecondFactorPolicy.parseGraceDays(null) == 0);
        check("negative grace days are 0", SecondFactorPolicy.parseGraceDays("-3") == 0);
        check("over a year is 0", SecondFactorPolicy.parseGraceDays("400") == 0);
        check("not a number is 0", SecondFactorPolicy.parseGraceDays("two weeks") == 0);
        System.out.println(pass + " passed, " + fail + " failed");
        if (fail > 0)
            System.exit(1);
    }
}
