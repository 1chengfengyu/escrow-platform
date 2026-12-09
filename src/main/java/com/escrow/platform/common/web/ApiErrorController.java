package com.escrow.platform.common.web;

import com.escrow.platform.common.error.ErrorCode;
import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.boot.web.servlet.error.ErrorController;
import org.springframework.dao.DataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 容器级错误出口（队列 10）。
 *
 * <p>{@link GlobalExceptionHandler} 是 {@code @RestControllerAdvice}，只覆盖
 * {@code DispatcherServlet} 内的异常。过滤器链上抛出的异常走不到它，落到容器 ErrorPage，
 * 由 Boot 的 {@code BasicErrorController} 接管——那个控制器按 {@code Accept} 分派，
 * 请求头是 {@code *}{@code /*}（curl 默认）时返回 HTML 白页。于是同一个依赖故障
 * 出现两种响应形状：登录 503 JSON、带会话请求 500 HTML。</p>
 *
 * <p>这里无条件返回 {@link ApiResponse}：不读 {@code Accept}，也没有 HTML 分支。
 * 响应形状由契约决定，不由客户端碰巧发来的请求头决定。</p>
 *
 * @since 队列 10
 */
@Slf4j
@RestController
public class ApiErrorController implements ErrorController {

    @RequestMapping("${server.error.path:/error}")
    public ResponseEntity<ApiResponse<Void>> handle(HttpServletRequest request) {
        String traceId = traceIdOf(request);
        if (traceId != null) {
            // 错误分发时 TraceIdFilter 已经走完了 finally、MDC 被清空，见 traceIdOf 的注释。
            MDC.put(TraceIdFilter.TRACE_ID_MDC_KEY, traceId);
        }
        try {
            return render(request);
        } finally {
            if (traceId != null) {
                // 补进去的这一条要自己收回，否则线程池复用线程会把链路号串到下一个请求。
                MDC.remove(TraceIdFilter.TRACE_ID_MDC_KEY);
            }
        }
    }

    private static ResponseEntity<ApiResponse<Void>> render(HttpServletRequest request) {
        Throwable exception = exceptionOf(request);
        int status = statusOf(request);

        if (exception instanceof DataAccessException) {
            // 与 GlobalExceptionHandler 的依赖不可用判据保持同一条：同一个异常类型，
            // 同一个错误码。两处判据分叉的话，下次只改一处就会出现两个答案。
            log.error("容器级依赖不可用 status={}", status, exception);
            return fail(ErrorCode.DEPENDENCY_UNAVAILABLE);
        }
        if (status == 404) {
            return fail(ErrorCode.RESOURCE_NOT_FOUND);
        }
        if (status >= 400 && status < 500) {
            // 容器层的其余 4xx（405、413 等）：保留状态码，码值归到参数不合法，
            // 不能兜成 500——那会触发客户端按 5xx 自动重试（docs/decisions.md #31 第 2 条）。
            return ResponseEntity.status(status).body(ApiResponse.fail(ErrorCode.VALIDATION_FAILED));
        }
        log.error("容器级未预期错误 status={}", status, exception);
        return fail(ErrorCode.INTERNAL_ERROR);
    }

    private static ResponseEntity<ApiResponse<Void>> fail(ErrorCode errorCode) {
        return ResponseEntity.status(errorCode.getHttpStatus())
                .body(ApiResponse.fail(errorCode, errorCode.getDefaultMessage()));
    }

    private static Throwable exceptionOf(HttpServletRequest request) {
        Object value = request.getAttribute(RequestDispatcher.ERROR_EXCEPTION);
        return value instanceof Throwable throwable ? throwable : null;
    }

    private static int statusOf(HttpServletRequest request) {
        Object value = request.getAttribute(RequestDispatcher.ERROR_STATUS_CODE);
        return value instanceof Integer code ? code : 500;
    }

    /**
     * 从请求属性取链路号。
     *
     * <p>{@code ApiResponse.fail} 取的是 MDC。走容器错误分发时 MDC 已经空了——
     * {@link TraceIdFilter} 是 {@link org.springframework.web.filter.OncePerRequestFilter}，
     * 默认不在 ERROR 分发上执行，且它自己的 {@code finally} 已经把 MDC 清掉。
     * 实测停 Redis 时响应头有 {@code X-Trace-Id}、body 里却是 {@code ""}，
     * 同一个响应给出两个互相对不上的答案。这里把属性值补回去。</p>
     */
    private static String traceIdOf(HttpServletRequest request) {
        Object value = request.getAttribute(TraceIdFilter.TRACE_ID_REQUEST_ATTR);
        return value instanceof String traceId && !traceId.isBlank() ? traceId : null;
    }
}
