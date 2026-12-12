package mx.aparta.shared;

import jakarta.validation.ConstraintViolationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

@RestControllerAdvice
public class ApiErrors {
    private static final Logger LOG = LoggerFactory.getLogger(ApiErrors.class);

    public record Body(String message, String correlationId) {}

    @ExceptionHandler(ApiProblem.class)
    ResponseEntity<Body> problem(ApiProblem failure) {
        return response(failure.status(), failure.getMessage());
    }

    @ExceptionHandler({MethodArgumentNotValidException.class, HttpMessageNotReadableException.class,
            MethodArgumentTypeMismatchException.class, MissingRequestHeaderException.class,
            ConstraintViolationException.class})
    ResponseEntity<Body> invalid() {
        return response(HttpStatus.BAD_REQUEST, "Revisa los datos de la solicitud.");
    }

    @ExceptionHandler(DataAccessException.class)
    ResponseEntity<Body> database(DataAccessException failure) {
        LOG.error("event=database_error correlation_id={} type={}", RequestGuard.correlation(),
                failure.getClass().getSimpleName());
        return response(HttpStatus.SERVICE_UNAVAILABLE, "No fue posible completar la operación. Intenta más tarde.");
    }

    private ResponseEntity<Body> response(HttpStatus status, String message) {
        return ResponseEntity.status(status).body(new Body(message, RequestGuard.correlation().toString()));
    }
}
