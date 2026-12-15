package com.example.policychat;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.UUID;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

@RestController
@RequestMapping("/api")
final class ChatController {
    record ChatRequest(UUID conversationId, @NotBlank @Size(max = 4000) String message) {}
    private final ChatService chats;
    private final UsageLedger ledger;

    ChatController(ChatService chats, UsageLedger ledger) {
        this.chats = chats;
        this.ledger = ledger;
    }

    @PostMapping(path = "/chat", consumes = MediaType.APPLICATION_JSON_VALUE)
    ChatService.Reply chat(@Valid @RequestBody ChatRequest request, HttpServletRequest http) {
        return chats.ask(http.getRemoteAddr(), request.conversationId(), request.message());
    }

    @PostMapping(path = "/conversations", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    ChatService.History create(HttpServletRequest request) {
        return chats.create(request.getRemoteAddr());
    }

    @GetMapping("/conversations/{id}")
    ChatService.History history(@PathVariable UUID id, HttpServletRequest request) {
        return chats.history(request.getRemoteAddr(), id);
    }

    @DeleteMapping("/conversations/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void clear(@PathVariable UUID id, HttpServletRequest request) {
        chats.clear(request.getRemoteAddr(), id);
    }

    @GetMapping("/usage")
    UsageLedger.Report usage(HttpServletRequest request) {
        return ledger.report(request.getRemoteAddr());
    }
}

@RestControllerAdvice
final class ApiErrors {
    record ErrorBody(String code, String message) {}

    @ExceptionHandler(ApiFailure.class)
    ResponseEntity<ErrorBody> failure(ApiFailure failure) {
        var response = ResponseEntity.status(failure.status);
        if (failure.retryAfter > 0) {
            response.header(HttpHeaders.RETRY_AFTER, Long.toString(failure.retryAfter));
        }
        return response.body(new ErrorBody(failure.code, failure.getMessage()));
    }

    @ExceptionHandler({MethodArgumentNotValidException.class, HttpMessageNotReadableException.class,
            MethodArgumentTypeMismatchException.class})
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    ErrorBody invalid() {
        return new ErrorBody("invalid_request", "Provide a valid conversation ID and a question of 1 to 4000 characters where required.");
    }
}
