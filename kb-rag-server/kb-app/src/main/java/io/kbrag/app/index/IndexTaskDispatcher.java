package io.kbrag.app.index;

import io.kbrag.app.config.AsyncConfig;
import io.kbrag.common.api.ErrorCode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;

/**
 * 把索引任务交给线程池，并记录本进程正在处理哪些版本。
 *
 * <p>这份登记是续跑扫描判断「任务是否已经没人管」的依据：数据库里处于处理中、本进程又没有登记的，才可能
 * 是上一个进程留下的。只看更新时间会误判，因为大批量重建时排在后面的文档可能几个小时都没有推进。
 *
 * <p>同一篇文档的任务按提交顺序逐个执行，不同文档之间仍然并行。连点两次重建、或上一版还没建完又上传新版，
 * 交错执行会留下两代分片，或让旧版本顶掉新版本。
 *
 * @author owlzhangfq@gmail.com
 */
@Slf4j
@Component
public class IndexTaskDispatcher {

    private final Executor indexExecutor;

    /** 版本 id 到尚未结束的任务数；同一版本可能被重复提交，所以计数而不是只记有无。 */
    private final Map<String, Integer> inFlight = new ConcurrentHashMap<>();

    /** 文档 id 到排在当前任务之后的任务；有键即表示该文档正有任务在执行。读写都持有本映射的锁。 */
    private final Map<String, Queue<QueuedBuild>> waiting = new HashMap<>();

    private volatile boolean stopping;

    public IndexTaskDispatcher(@Qualifier(AsyncConfig.INDEX_EXECUTOR) Executor indexExecutor) {
        this.indexExecutor = indexExecutor;
    }

    /**
     * 提交一个版本的索引任务。
     *
     * @param docId     文档业务 id，同一文档的任务串行执行
     * @param versionId 文档版本业务 id
     * @param build     要执行的索引流程
     */
    public void dispatch(String docId, String versionId, Runnable build) {
        inFlight.merge(versionId, 1, Integer::sum);
        QueuedBuild submitted = new QueuedBuild(versionId, build);
        synchronized (waiting) {
            Queue<QueuedBuild> followers = waiting.get(docId);
            if (followers != null) {
                followers.add(submitted);
                log.info("index task queued behind a running build of the same document, docId={}, versionId={}",
                        docId, versionId);
                return;
            }
            waiting.put(docId, new ArrayDeque<>());
        }
        try {
            indexExecutor.execute(() -> drain(docId, submitted));
        } catch (RuntimeException e) {
            release(versionId);
            abandonFollowers(docId);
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

    /** 在同一个线程里接着执行后来的任务，不占用其他线程等待。 */
    private void drain(String docId, QueuedBuild first) {
        QueuedBuild current = first;
        while (current != null) {
            run(current.versionId(), current.build());
            current = nextOf(docId);
        }
    }

    private QueuedBuild nextOf(String docId) {
        synchronized (waiting) {
            QueuedBuild next = waiting.get(docId).poll();
            if (next == null) {
                waiting.remove(docId);
            }
            return next;
        }
    }

    /** 线程池拒绝时，恰好排在后面的任务也不会再有人执行；它们已落库的状态由续跑扫描接手。 */
    private void abandonFollowers(String docId) {
        Queue<QueuedBuild> followers;
        synchronized (waiting) {
            followers = waiting.remove(docId);
        }
        for (QueuedBuild follower : followers) {
            log.error("index task dropped because the executor refused its document, errorCode={}, docId={}, "
                    + "versionId={}", ErrorCode.INTERNAL_ERROR, docId, follower.versionId());
            release(follower.versionId());
        }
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

    private record QueuedBuild(String versionId, Runnable build) {
    }
}
