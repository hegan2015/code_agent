package com.codeagent.web;

import com.codeagent.error.ErrorCode;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.LinkedHashMap;
import java.util.Map;

/** 错误统一成 {code, message, recoverable}，不吞异常也不裸抛栈给前端。 */
@RestControllerAdvice
public class ApiErrors {

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, Object>> badRequest(IllegalArgumentException e) {
        return build(HttpStatus.BAD_REQUEST, e.getMessage());
    }

    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<Map<String, Object>> conflict(IllegalStateException e) {
        return build(HttpStatus.CONFLICT, e.getMessage());
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, Object>> other(Exception e) {
        return build(HttpStatus.INTERNAL_SERVER_ERROR, e.getClass().getSimpleName() + ": " + e.getMessage());
    }

    private ResponseEntity<Map<String, Object>> build(HttpStatus status, String message) {
        String msg = message == null ? "未知错误" : message;
        String code = "UNCLASSIFIED";
        boolean recoverable = false;
        String text = msg;
        int i = msg.indexOf(':');
        if (i > 0) {
            String head = msg.substring(0, i).trim();
            for (ErrorCode c : ErrorCode.values()) {
                if (c.name().equals(head)) {
                    code = c.name();
                    recoverable = c.recoverable();
                    text = msg.substring(i + 1).trim();
                    break;
                }
            }
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", code);
        body.put("message", text);
        body.put("recoverable", recoverable);
        return ResponseEntity.status(status).body(body);
    }
}