package rw.corebanking.common;

import org.springframework.http.HttpStatus;

/** A refusal the screens can explain: an HTTP status, a code (translated by the screens) and the field at fault. */
public class ApiException extends RuntimeException {

    private final HttpStatus status;
    private final String code;
    private final String field;

    public ApiException(HttpStatus status, String code, String field) {
        super(code);
        this.status = status;
        this.code = code;
        this.field = field;
    }

    public ApiException(HttpStatus status, String code) {
        this(status, code, null);
    }

    public static ApiException notFound() {
        return new ApiException(HttpStatus.NOT_FOUND, "not_found");
    }

    public static ApiException invalid(String code, String field) {
        return new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, code, field);
    }

    public static ApiException conflict(String code) {
        return new ApiException(HttpStatus.CONFLICT, code);
    }

    public HttpStatus status() {
        return status;
    }

    public String code() {
        return code;
    }

    public String field() {
        return field;
    }
}
