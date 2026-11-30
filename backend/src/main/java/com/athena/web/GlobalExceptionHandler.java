package com.athena.web;

import jakarta.servlet.http.HttpServletRequest;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.HandlerMethodValidationException;

/**
 * 全局 Web 异常处理器：统一输出 {"detail": ...}，对齐 Athena_v2 api/errors.py 与 main.py。
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(DomainException.class)
    public ResponseEntity<Map<String, Object>> handleDomainException(DomainException ex) {
        Object detail;
        if (ex.getField() != null || ex.getMemberPath() != null) {
            Map<String, String> structured = new LinkedHashMap<>();
            structured.put("code", ex.getCode());
            if (ex.getField() != null) {
                structured.put("field", ex.getField());
            }
            if (ex.getMemberPath() != null) {
                structured.put("member_path", ex.getMemberPath());
            }
            detail = structured;
        } else {
            detail = ex.getCode();
        }
        return ResponseEntity.status(ex.getStatus()).body(Map.of("detail", detail));
    }

    /**
     * 参数校验失败返回 422 且绝不回显原始输入值，防止泄露管理员提交的 API Key 或密码。
     */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<Map<String, Object>> handleMethodArgumentNotValid(
            MethodArgumentNotValidException ex) {
        List<Map<String, Object>> safeErrors = new ArrayList<>();
        for (FieldError fieldError : ex.getBindingResult().getFieldErrors()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("loc", List.of("body", fieldError.getField()));
            item.put(
                    "msg",
                    fieldError.getDefaultMessage() != null
                            ? fieldError.getDefaultMessage()
                            : "validation_error");
            item.put("type", "value_error");
            safeErrors.add(item);
        }
        return ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY)
                .body(Map.of("detail", safeErrors));
    }

    @ExceptionHandler({
        HttpMessageNotReadableException.class,
        MissingServletRequestParameterException.class,
        HandlerMethodValidationException.class
    })
    public ResponseEntity<Map<String, Object>> handleRequestInvalid() {
        return ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY)
                .body(Map.of("detail", "request_invalid"));
    }

    @ExceptionHandler({DataAccessException.class, SQLException.class})
    public ResponseEntity<Map<String, Object>> handleDatabaseUnavailable(
            HttpServletRequest request, Exception ex) throws Exception {
        String path = request.getRequestURI();
        if (path != null && (path.equals("/api/v1") || path.startsWith("/api/v1/"))) {
            log.error("database_unavailable path={}", path, ex);
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("detail", "database_unavailable"));
        }
        throw ex;
    }
}
