package com.nexusai.apis.session;

import com.nexusai.application.agent.sidequestion.SideQuestionService;
import com.nexusai.application.agent.tool.AbortController;
import com.nexusai.infra.exception.BadGatewayException;
import com.nexusai.infra.exception.ValidationException;
import com.nexusai.model.session.dto.SideQuestionCancelRequest;
import com.nexusai.model.session.dto.SideQuestionRequest;
import com.nexusai.model.session.dto.SideQuestionResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.async.DeferredResult;

import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 旁问（/btw）REST 端点：
 * <ul>
 *   <li>{@code POST /api/v1/sessions/{sessionId}/btw} → 200 {@link SideQuestionResponse}</li>
 *   <li>{@code POST /api/v1/sessions/{sessionId}/btw/cancel} → 204（客户端关闭面板时即时中止在途 LLM 请求）</li>
 * </ul>
 *
 * <p>使用独立守护线程池 + Spring MVC {@link DeferredResult}：不占用 Tomcat NIO 线程，
 * 不与主会话抢 {@code chatExecutor} 或起轮权；超时、客户端断连或显式 {@code /btw/cancel}
 * 均会触发 {@link AbortController#abort(String)} 中断在途模型调用。
 */
@RestController
@RequestMapping("/api/v1/sessions/{sessionId}")
public class SideQuestionController {

    private static final Logger log = LoggerFactory.getLogger(SideQuestionController.class);

    /** 单次旁问兜底超时（毫秒）。 */
    static final long BTW_TIMEOUT_MS = 120_000L;

    private static final AtomicInteger THREAD_SEQ = new AtomicInteger(1);

    private final SideQuestionService sideQuestionService;
    private final ExecutorService executor;

    @Autowired
    public SideQuestionController(SideQuestionService sideQuestionService) {
        this(sideQuestionService, Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "side-question-" + THREAD_SEQ.getAndIncrement());
            t.setDaemon(true);
            return t;
        }));
    }

    /** 包级/测试构造器：允许注入自定义 Executor 以便同步/受控单测。 */
    public SideQuestionController(SideQuestionService sideQuestionService, ExecutorService executor) {
        this.sideQuestionService = sideQuestionService;
        this.executor = executor;
    }

    /**
     * 发起一次旁问（基于发起时的当前会话有效历史、禁工具、单轮、不写主会话）。
     */
    @PostMapping("/btw")
    public DeferredResult<ResponseEntity<SideQuestionResponse>> ask(
            @PathVariable String sessionId,
            @RequestBody(required = false) SideQuestionRequest req) {
        if (req == null || req.question() == null || req.question().isBlank()) {
            throw new ValidationException("旁问内容不能为空");
        }
        String requestId = (req.requestId() != null && !req.requestId().isBlank())
            ? req.requestId().trim()
            : "btw-" + UUID.randomUUID().toString().substring(0, 8);

        DeferredResult<ResponseEntity<SideQuestionResponse>> deferred = new DeferredResult<>(BTW_TIMEOUT_MS);
        AbortController abort = new AbortController();

        deferred.onTimeout(() -> {
            abort.abort("btw-timeout");
            sideQuestionService.unregisterActive(requestId);
            log.warn("[SideQuestionController] 旁问超时({}ms): session={} requestId={}",
                BTW_TIMEOUT_MS, sessionId, requestId);
            deferred.setErrorResult(new BadGatewayException("旁问请求超时，请重试"));
        });
        deferred.onError(ex -> {
            abort.abort("client-disconnected");
            sideQuestionService.unregisterActive(requestId);
            log.info("[SideQuestionController] 旁问连接异常/断开，已中止: session={} requestId={} err={}",
                sessionId, requestId, ex != null ? ex.toString() : "unknown");
        });
        deferred.onCompletion(() -> sideQuestionService.unregisterActive(requestId));

        Future<?> worker = executor.submit(() -> {
            try {
                SideQuestionResponse resp = sideQuestionService.ask(sessionId, req.question(), abort);
                if (!deferred.isSetOrExpired()) {
                    deferred.setResult(ResponseEntity.ok(resp));
                }
            } catch (SideQuestionService.SideQuestionCancelledException cancelled) {
                if (!deferred.isSetOrExpired()) {
                    deferred.setResult(ResponseEntity.status(499).build());
                }
            } catch (Throwable ex) {
                if (!deferred.isSetOrExpired()) {
                    deferred.setErrorResult(ex);
                }
            } finally {
                sideQuestionService.unregisterActive(requestId);
            }
        });

        sideQuestionService.registerActive(requestId, sessionId, abort, worker);
        return deferred;
    }

    /**
     * 取消在途旁问（前端关闭面板 / 按 Esc / 点击「取消并关闭」时触发）。
     */
    @PostMapping("/btw/cancel")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void cancel(
            @PathVariable String sessionId,
            @RequestBody(required = false) SideQuestionCancelRequest req) {
        String requestId = req != null ? req.requestId() : null;
        int cancelled = sideQuestionService.cancel(sessionId, requestId);
        if (log.isDebugEnabled()) {
            log.debug("[SideQuestionController] POST /btw/cancel: session={} requestId={} cancelled={}",
                sessionId, requestId, cancelled);
        }
    }
}
