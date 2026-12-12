package mx.aparta.shared;

import org.springframework.http.HttpStatus;

public final class ApiProblem extends RuntimeException {
    private final HttpStatus status;

    public ApiProblem(HttpStatus status, String message) {
        super(message);
        this.status = status;
    }

    public HttpStatus status() {
        return status;
    }

    public static ApiProblem missing() {
        return new ApiProblem(HttpStatus.NOT_FOUND, "Recurso no disponible.");
    }

    public static ApiProblem invalid(String message) {
        return new ApiProblem(HttpStatus.UNPROCESSABLE_ENTITY, message);
    }

    public static ApiProblem conflict(String message) {
        return new ApiProblem(HttpStatus.CONFLICT, message);
    }

    public static ApiProblem unavailable() {
        return new ApiProblem(HttpStatus.SERVICE_UNAVAILABLE, "El servicio de cobro no está disponible.");
    }
}
