package io.kbrag.app.index;

import io.kbrag.app.config.AsyncConfig;
import io.kbrag.common.api.ErrorCode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;

/**
 * 把索引任务交给线程池，并记录本进程正在处理哪些版本。
 *
 * <p>这份登记是续跑扫描判断「任务是否已经没人管」的依据：数据库里处于处理中、本进程又没有登记的，才可能
 * 是上一个进程留下的。只看更新时间会误判，因为大批量重建时排在后面的文档可能几个小时都没有推进。
 *
 * @author owlzhangfq@gmail.com
 */
@Slf4j
@Component
public class IndexTaskDispatcher {

    private final Executor indexExecutor;

    /** 版本 id 到尚未结束的任务数；同一版本可能被重复提交，所以计数而不是只记有无。 */
    private final Map<String, Integer> inFlight = new ConcurrentHashMap<>();

    private volatile boolean stopping;

    public IndexTaskDispatcher(@Qualifier(AsyncConfig.INDEX_EXECUTOR) Executor indexExecutor) {
        this.indexExecutor = indexExecutor;
    }

    /**
     * 提交一个版本的索引任务。
     *
     * @param versionId 文档版本业务 id
     * @param build     要执行的索引流程
     */
    public void dispatch(String versionId, Runnable build) {
        inFlight.merge(versionId, 1, Integer::sum);
        try {
            indexExecutor.execute(() -> run(versionId, build));
        } catch (RuntimeException e) {
            release(versionId);
            throw e;
        }
    }

    /**
     * 判断某个版本是否正由本进程排队或处理。
     *
     * @param versionId 文档版本业务 id
     * @return 排队中或处理中返回 {@code true}
     */
    public boolean isInFlight(String versionId) {
        return inFlight.containsKey(versionId);
    }

    /** 停机后不再开始新的文档：排队中的任务原样留给下次启动续跑，把收尾时间让给已经开始的。 */
    @EventListener(ContextClosedEvent.class)
    public void stop() {
        stopping = true;
    }

    private void run(String versionId, Runnable build) {
        try {
            if (stopping) {
                log.info("index task left for recovery because the process is stopping, versionId={}", versionId);
                return;
            }
            build.run();
        } catch (Exception e) {
            log.error("index task crashed, errorCode={}, versionId={}", ErrorCode.INTERNAL_ERROR, versionId, e);
        } finally {
            release(versionId);
        }
    }

    private void release(String versionId) {
        inFlight.computeIfPresent(versionId, (key, count) -> count > 1 ? count - 1 : null);
    }
}
