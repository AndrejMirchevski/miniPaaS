package dev.minipaas.backend.web;

import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

import dev.minipaas.backend.app.AppAlreadyExistsException;
import dev.minipaas.backend.app.AppBusyException;
import dev.minipaas.backend.app.AppNotFoundException;
import dev.minipaas.backend.app.InvalidAppException;
import dev.minipaas.backend.build.BuildNotCancellableException;
import dev.minipaas.backend.build.BuildNotFoundException;
import dev.minipaas.backend.k8s.KubernetesUnreachableException;
import dev.minipaas.backend.k8s.NoPodException;
import dev.minipaas.backend.k8s.PodLogUnavailableException;

/**
 * Maps errors to RFC 9457 problem responses ({@code application/problem+json}).
 * Validation errors carry an {@code errors} object: field → message.
 */
@RestControllerAdvice
public class ApiExceptionHandler extends ResponseEntityExceptionHandler {

    @Override
    protected ResponseEntity<Object> handleMethodArgumentNotValid(MethodArgumentNotValidException ex,
            HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        Map<String, String> errors = new LinkedHashMap<>();
        ex.getBindingResult().getFieldErrors()
                .forEach(e -> errors.putIfAbsent(e.getField(), e.getDefaultMessage()));
        return handleExceptionInternal(ex, validationProblem(errors), headers, status, request);
    }

    @ExceptionHandler(InvalidAppException.class)
    public ProblemDetail invalidApp(InvalidAppException ex) {
        return validationProblem(ex.errors());
    }

    @ExceptionHandler(InvalidParameterException.class)
    public ProblemDetail invalidParameter(InvalidParameterException ex) {
        return validationProblem(Map.of(ex.parameter(), ex.getMessage()));
    }

    @ExceptionHandler({ AppNotFoundException.class, BuildNotFoundException.class, NoPodException.class })
    public ProblemDetail notFound(RuntimeException ex) {
        return problem(HttpStatus.NOT_FOUND, "Not found", ex.getMessage());
    }

    @ExceptionHandler({ AppAlreadyExistsException.class, AppBusyException.class, BuildNotCancellableException.class,
            PodLogUnavailableException.class })
    public ProblemDetail conflict(RuntimeException ex) {
        return problem(HttpStatus.CONFLICT, "Conflict", ex.getMessage());
    }

    @ExceptionHandler(KubernetesUnreachableException.class)
    public ProblemDetail kubernetesUnreachable(KubernetesUnreachableException ex) {
        return problem(HttpStatus.SERVICE_UNAVAILABLE, "Kubernetes unavailable",
                ex.getMessage() + " (is k3s running? systemctl status k3s)");
    }

    private static ProblemDetail validationProblem(Map<String, String> errors) {
        ProblemDetail pd = problem(HttpStatus.BAD_REQUEST, "Validation failed", "Invalid request content");
        pd.setProperty("errors", errors);
        return pd;
    }

    private static ProblemDetail problem(HttpStatus status, String title, String detail) {
        ProblemDetail pd = ProblemDetail.forStatusAndDetail(status, detail);
        pd.setTitle(title);
        return pd;
    }
}
