package com.escrow.platform.common.web;

import jakarta.servlet.RequestDispatcher;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 容器级错误出口的契约测试（队列 10）。
 *
 * <p>不启容器：{@code /error} 的转发是 Servlet 容器的行为，{@code MockMvc} 走的是
 * {@code DispatcherServlet} 内部，转发不到这里。所以直接构造带错误属性的请求，
 * 断言控制器的返回。</p>
 *
 * <p>停 Redis 的真实行为另有容器实测，见 PR 描述；这里锁的是「响应形状由契约决定，
 * 不由 {@code Accept} 决定」这一条。</p>
 *
 * @since 队列 10
 */
class ApiErrorControllerTest {

    private final ApiErrorController controller = new ApiErrorController();

    @Test
    void dependencyFailureShouldMapTo503Json() {
        MockHttpServletRequest request = requestWith(
                new DataAccessResourceFailureException("Redis command timed out"), 500);

        var response = controller.handle(request);

        assertThat(response.getStatusCode().value()).isEqualTo(503);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().code()).isEqualTo("DEPENDENCY_UNAVAILABLE");
    }

    @Test
    void dependencyFailureShouldIgnoreAcceptHeader() {
        MockHttpServletRequest request = requestWith(
                new DataAccessResourceFailureException("Redis command timed out"), 500);
        // 浏览器与 curl 默认都可能带这个头。旧路径（BasicErrorController）就是被它
        // 分派到 HTML 白页的，所以这条断言必须存在，否则改动会被无意中退回去。
        request.addHeader("Accept", MediaType.TEXT_HTML_VALUE);

        var response = controller.handle(request);

        assertThat(response.getStatusCode().value()).isEqualTo(503);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().code()).isEqualTo("DEPENDENCY_UNAVAILABLE");
    }

    @Test
    void notFoundShouldStay404() {
        var response = controller.handle(requestWith(null, 404));

        assertThat(response.getStatusCode().value()).isEqualTo(404);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().code()).isEqualTo("RESOURCE_NOT_FOUND");
    }

    @Test
    void otherClientErrorShouldKeepStatusAndNotBecome500() {
        var response = controller.handle(requestWith(null, 405));

        assertThat(response.getStatusCode().value()).isEqualTo(405);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().code()).isEqualTo("VALIDATION_FAILED");
    }

    @Test
    void unknownFailureShouldBe500WithGenericMessage() {
        var response = controller.handle(requestWith(new IllegalStateException("boom"), 500));

        assertThat(response.getStatusCode().value()).isEqualTo(500);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().code()).isEqualTo("INTERNAL_ERROR");
        assertThat(response.getBody().message()).doesNotContain("boom");
    }

    @Test
    void traceIdShouldComeFromRequestAttributeWhenMdcIsGone() {
        // 错误分发时 TraceIdFilter 已经清空 MDC，只剩请求属性。实测停 Redis 就是这个场景：
        // 响应头有 X-Trace-Id，body 里却是 ""。这条锁住「两处必须一致」。
        MockHttpServletRequest request = requestWith(
                new DataAccessResourceFailureException("Redis command timed out"), 500);
        request.setAttribute(TraceIdFilter.TRACE_ID_REQUEST_ATTR, "ff47ac9b37bd448c871632f3e3bf0532");

        var response = controller.handle(request);

        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().traceId()).isEqualTo("ff47ac9b37bd448c871632f3e3bf0532");
        // 补进 MDC 的值必须自己收回，否则线程池复用会把链路号串到下一个请求
        assertThat(org.slf4j.MDC.get(TraceIdFilter.TRACE_ID_MDC_KEY)).isNull();
    }

    @Test
    void traceIdShouldStayEmptyWhenNeitherMdcNorAttributePresent() {
        // 没有属性时不能凭空造一个：编出来的链路号在日志里 grep 不到，比空串更误导。
        var response = controller.handle(requestWith(null, 404));

        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().traceId()).isEmpty();
    }

    private static MockHttpServletRequest requestWith(Throwable exception, int status) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute(RequestDispatcher.ERROR_STATUS_CODE, status);
        if (exception != null) {
            request.setAttribute(RequestDispatcher.ERROR_EXCEPTION, exception);
        }
        return request;
    }
}