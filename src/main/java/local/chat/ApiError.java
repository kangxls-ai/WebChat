package local.chat;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import java.util.Map;

public class ApiError extends RuntimeException {
    final HttpStatus status;
    public ApiError(HttpStatus status, String message) { super(message); this.status = status; }
    static ApiError bad(String m) { return new ApiError(HttpStatus.BAD_REQUEST, m); }
    static ApiError forbidden() { return new ApiError(HttpStatus.FORBIDDEN, "没有访问权限"); }
    static ApiError missing() { return new ApiError(HttpStatus.NOT_FOUND, "记录不存在"); }
}

@RestControllerAdvice
class ErrorHandler {
    @ExceptionHandler(ApiError.class)
    org.springframework.http.ResponseEntity<?> api(ApiError e) {
        return org.springframework.http.ResponseEntity.status(e.status).body(Map.of("error", e.getMessage()));
    }
    @ExceptionHandler(MaxUploadSizeExceededException.class)
    org.springframework.http.ResponseEntity<?> tooLarge() {
        return org.springframework.http.ResponseEntity.status(413).body(Map.of("error", "文件超过上传大小限制"));
    }
    @ExceptionHandler({org.springframework.http.converter.HttpMessageNotReadableException.class,
        org.springframework.web.bind.MissingServletRequestParameterException.class,
        org.springframework.web.method.annotation.MethodArgumentTypeMismatchException.class})
    org.springframework.http.ResponseEntity<?> invalid(Exception e) {
        return org.springframework.http.ResponseEntity.badRequest().body(Map.of("error", "请求参数不正确"));
    }
    @ExceptionHandler(Exception.class)
    org.springframework.http.ResponseEntity<?> unexpected(Exception e) {
        org.slf4j.LoggerFactory.getLogger(ErrorHandler.class).error("请求处理失败", e);
        return org.springframework.http.ResponseEntity.internalServerError().body(Map.of("error", "服务器处理失败，请稍后重试"));
    }
}
