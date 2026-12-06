package io.enterprisemcp.admin;

import io.enterprisemcp.domain.Problem;
import io.enterprisemcp.security.RequestGuard;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatusCode;
import org.springframework.transaction.TransactionException;
import org.springframework.http.ProblemDetail;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

@RestControllerAdvice
public class ApiErrors {
    @ExceptionHandler
    public ProblemDetail known(Problem problem, HttpServletResponse response) {
        var detail = ProblemDetail.forStatusAndDetail(HttpStatusCode.valueOf(problem.status()), problem.getMessage());
        detail.setTitle(problem.code());
        detail.setProperty("code", problem.code());
        detail.setProperty("requestId", response.getHeader(RequestGuard.REQUEST_ID));
        return detail;
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentTypeMismatchException.class,
            MethodArgumentNotValidException.class, MissingServletRequestParameterException.class})
    public ProblemDetail malformed(HttpServletResponse response) {
        return known(new Problem(400, "INVALID_REQUEST", "The request does not match the API contract."), response);
    }

    @ExceptionHandler
    public ProblemDetail duplicate(DuplicateKeyException failure, HttpServletResponse response) {
        return known(Problem.conflict("An object with this identifier already exists."), response);
    }

    @ExceptionHandler({DataAccessException.class, TransactionException.class})
    public ProblemDetail storage(HttpServletResponse response) {
        return known(new Problem(503, "STORE_UNAVAILABLE", "The runtime store is unavailable."), response);
    }
}
