package rw.corebanking.staff;

import rw.corebanking.common.ApiException;

/** At least 12 characters, at most 128, and not built on the username. */
public final class PasswordPolicy {

    public static final int MIN = 12;

    private PasswordPolicy() {}

    public static void check(String password, String username, String field) {
        if (password == null || password.length() < MIN || password.length() > 128) {
            throw ApiException.invalid("password_too_short", field);
        }
        if (username != null && password.toLowerCase().contains(username.toLowerCase())) {
            throw ApiException.invalid("password_has_username", field);
        }
        if (password.chars().distinct().count() < 5) {
            throw ApiException.invalid("password_too_simple", field);
        }
    }
}
