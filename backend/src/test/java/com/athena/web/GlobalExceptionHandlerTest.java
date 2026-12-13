package com.athena.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.lang.reflect.Method;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.validation.BeanPropertyBindingResult;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;

class GlobalExceptionHandlerTest {

        private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

        @SuppressWarnings("unused")
        private static void dummyEndpoint(Object req) {
        }

        @Test
        void handleDomainException_formatsPlainAndStructuredDetails() {
                ResponseEntity<Map<String, Object>> plain = handler
                                .handleDomainException(new DomainException(HttpStatus.NOT_FOUND, "not_found"));
                assertThat(plain.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
                assertThat(plain.getBody()).containsEntry("detail", "not_found");

                ResponseEntity<Map<String, Object>> structured = handler.handleDomainException(
                                new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "bad_zip", "file", "SKILL.md"));
                assertThat(structured.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                @SuppressWarnings("unchecked")
                Map<String, String> detail = (Map<String, String>) structured.getBody().get("detail");
                assertThat(detail).containsEntry("code", "bad_zip")
                                .containsEntry("field", "file")
                                .containsEntry("member_path", "SKILL.md");
        }

        @Test
        void handleMethodArgumentNotValid_andRequestInvalid() throws Exception {
                BeanPropertyBindingResult bindingResult = new BeanPropertyBindingResult(new Object(), "req");
                bindingResult.addError(
                                new FieldError(
                                                "req",
                                                "apiKey",
                                                "sk-secret-value",
                                                false,
                                                null,
                                                null,
                                                "must not be blank"));
                Method method = GlobalExceptionHandlerTest.class.getDeclaredMethod("dummyEndpoint", Object.class);
                MethodArgumentNotValidException ex = new MethodArgumentNotValidException(new MethodParameter(method, 0),
                                bindingResult);

                ResponseEntity<Map<String, Object>> res = handler.handleMethodArgumentNotValid(ex);
                assertThat(res.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> details = (List<Map<String, Object>>) res.getBody().get("detail");
                assertThat(details).hasSize(1);
                assertThat(details.get(0))
                                .containsEntry("loc", List.of("body", "apiKey"))
                                .containsEntry("msg", "must not be blank")
                                .containsEntry("type", "value_error")
                                .doesNotContainValue("sk-secret-value");

                ResponseEntity<Map<String, Object>> invalid = handler.handleRequestInvalid();
                assertThat(invalid.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                assertThat(invalid.getBody()).containsEntry("detail", "request_invalid");
        }

        @Test
        void handleDatabaseUnavailable_returns503ForApiAndRethrowsForNonApi() throws Exception {
                MockHttpServletRequest apiReq = new MockHttpServletRequest("GET", "/api/v1/sessions");
                ResponseEntity<Map<String, Object>> res = handler.handleDatabaseUnavailable(apiReq,
                                new SQLException("conn refused"));
                assertThat(res.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
                assertThat(res.getBody()).containsEntry("detail", "database_unavailable");

                MockHttpServletRequest nonApiReq = new MockHttpServletRequest("GET", "/health");
                assertThatThrownBy(() -> handler.handleDatabaseUnavailable(nonApiReq, new SQLException("boom")))
                                .isInstanceOf(SQLException.class);
        }
}
