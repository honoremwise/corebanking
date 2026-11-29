package rw.corebanking.customer;

import java.time.LocalDate;
import java.util.Locale;
import rw.corebanking.common.ApiException;

/** Checks on identity documents and phone numbers, as Rwandan banks see them. */
final class Kyc {

    private Kyc() {}

    static String idType(String value, String field) {
        String t = value == null ? "" : value.trim().toUpperCase(Locale.ROOT);
        if (!t.equals("NATIONAL_ID") && !t.equals("PASSPORT") && !t.equals("REFUGEE_ID")) {
            throw ApiException.invalid("invalid_id_type", field);
        }
        return t;
    }

    /**
     * The document number, cleaned up. A Rwandan national ID has 16 digits, and digits 2 to 5 are the holder's year
     * of birth (checked when the date of birth is known). Passports and refugee IDs: 5 to 20 letters and digits.
     */
    static String idNumber(String type, String value, LocalDate dateOfBirth, String field) {
        String n = value == null ? "" : value.replaceAll("[\\s-]", "").toUpperCase(Locale.ROOT);
        if (n.isEmpty()) {
            throw ApiException.invalid("required", field);
        }
        if (type.equals("NATIONAL_ID")) {
            if (!n.matches("\\d{16}")) {
                throw ApiException.invalid("invalid_national_id", field);
            }
            if (dateOfBirth != null && !n.substring(1, 5).equals(String.valueOf(dateOfBirth.getYear()))) {
                throw ApiException.invalid("national_id_birth_year", field);
            }
        } else if (!n.matches("[A-Z0-9]{5,20}")) {
            throw ApiException.invalid("invalid_document_number", field);
        }
        return n;
    }

    /** "0788 123 456", "250788123456" or "+250788123456" -> "+250788123456"; other countries in +... form. */
    static String phone(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String p = value.replaceAll("[\\s().-]", "");
        if (p.matches("07[2389]\\d{7}")) {
            return "+250" + p.substring(1);
        }
        if (p.matches("\\+?2507[2389]\\d{7}")) {
            return "+" + p.replace("+", "");
        }
        if (p.matches("\\+[1-9]\\d{7,14}") && !p.startsWith("+250")) {
            return p;
        }
        throw ApiException.invalid("invalid_phone", "phone");
    }
}
