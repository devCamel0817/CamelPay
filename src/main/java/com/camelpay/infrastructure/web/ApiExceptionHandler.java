package com.camelpay.infrastructure.web;

import com.camelpay.error.BusinessRuleException;
import com.camelpay.error.CamelPayException;
import com.camelpay.error.ConflictException;
import com.camelpay.error.NotFoundException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

// HTTP 변환은 이 클래스에서만 한다. 모듈별 예외가 아니라 실패 분류만 안다. (ADR-0007)
@RestControllerAdvice
class ApiExceptionHandler extends ResponseEntityExceptionHandler {
    private static final String INVALID_REQUEST_DETAIL =
            "요청 필드와 형식을 확인하세요. 금액은 양의 정수이고 ID는 UUID여야 합니다.";

    @ExceptionHandler(CamelPayException.class)
    ProblemDetail handleBusinessFailure(CamelPayException exception) {
        // 분류가 추가되면 이 switch가 컴파일되지 않아 매핑 누락을 막는다.
        var status = switch (exception) {
            case NotFoundException ignored -> HttpStatus.NOT_FOUND;
            case ConflictException ignored -> HttpStatus.CONFLICT;
            case BusinessRuleException ignored -> HttpStatus.UNPROCESSABLE_CONTENT;
        };
        var problem = ProblemDetail.forStatusAndDetail(status, exception.getMessage());
        exception.details().forEach(problem::setProperty);
        problem.setProperty("code", exception.code());
        return problem;
    }

    // 원인은 로그에만 남기고 내부 메시지를 응답에 노출하지 않는다.
    @ExceptionHandler(Exception.class)
    ProblemDetail handleUnexpected(Exception exception) {
        logger.error("처리되지 않은 예외", exception);
        var problem = ProblemDetail.forStatusAndDetail(HttpStatus.INTERNAL_SERVER_ERROR, "요청을 처리하지 못했습니다.");
        problem.setProperty("code", "INTERNAL_ERROR");
        return problem;
    }

    // Spring MVC가 만든 오류 응답에도 code를 붙인다. 400은 요청 형식 오류로 통일한다.
    @Override
    protected ResponseEntity<Object> createResponseEntity(Object body, HttpHeaders headers,
                                                          HttpStatusCode statusCode, WebRequest request) {
        if (body instanceof ProblemDetail problem) {
            if (statusCode.value() == HttpStatus.BAD_REQUEST.value()) {
                problem.setDetail(INVALID_REQUEST_DETAIL);
                problem.setProperty("code", "INVALID_REQUEST");
            } else {
                var status = HttpStatus.resolve(statusCode.value());
                problem.setProperty("code", status != null ? status.name() : "HTTP_" + statusCode.value());
            }
        }
        return super.createResponseEntity(body, headers, statusCode, request);
    }
}
