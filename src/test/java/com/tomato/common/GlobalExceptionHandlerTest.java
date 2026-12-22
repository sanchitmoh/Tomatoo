package com.tomato.common;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class GlobalExceptionHandlerTest {

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

    @Test
    void mapsTomatoExceptionToUniformErrorEnvelope() {
        var ex = new TomatoException(
                ErrorCode.ILLEGAL_TRANSITION,
                "READY cannot move to ACCEPTED",
                Map.of("from", "READY", "to", "ACCEPTED")
        );

        ResponseEntity<ErrorResponse> response = handler.handleTomato(ex);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().error().code()).isEqualTo("ILLEGAL_TRANSITION");
        assertThat(response.getBody().error().message()).isEqualTo("READY cannot move to ACCEPTED");
        assertThat(response.getBody().error().details()).containsEntry("from", "READY");
    }

    @Test
    void unexpectedExceptionNeverLeaksMessage() {
        ResponseEntity<ErrorResponse> response = handler.handleUnexpected(new RuntimeException("secret-db-password-leak"));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().error().code()).isEqualTo("INTERNAL_ERROR");
        assertThat(response.getBody().error().message()).doesNotContain("secret-db-password-leak");
    }
}
