package io.kbrag.app.index;

import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IndexTaskDispatcherTest {

    private static final String DOC_ID = "doc_1";
    private static final String VERSION_ID = "dv_1";

    private final Deque<Runnable> queue = new ArrayDeque<>();
    private final IndexTaskDispatcher dispatcher = new IndexTaskDispatcher(queue::add);

    @Test
    void shouldReportAVersionAsInFlightUntilEverySubmissionFinished() {
        List<Boolean> inFlightWhileRunning = new ArrayList<>();
        dispatcher.dispatch(DOC_ID, VERSION_ID, () -> {
            throw new IllegalStateException("build crashed");
        });
        dispatcher.dispatch(DOC_ID, VERSION_ID,
                () -> inFlightWhileRunning.add(dispatcher.isInFlight(VERSION_ID)));
        // 还在排队也算：否则大批量重建时排在后面的文档会被当成中断。
        assertTrue(dispatcher.isInFlight(VERSION_ID));

        queue.poll().run();

        assertEquals(List.of(true), inFlightWhileRunning);
        assertFalse(dispatcher.isInFlight(VERSION_ID));
    }

    @Test
    void shouldRunBuildsOfOneDocumentOneAtATimeInSubmissionOrder() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            IndexTaskDispatcher concurrent = new IndexTaskDispatcher(pool);
            CountDownLatch firstStarted = new CountDownLatch(1);
            CountDownLatch releaseFirst = new CountDownLatch(1);
            CountDownLatch otherDocumentDone = new CountDownLatch(1);
            CountDownLatch allDone = new CountDownLatch(2);
            List<String> events = Collections.synchronizedList(new ArrayList<>());
            concurrent.dispatch(DOC_ID, VERSION_ID, () -> {
                events.add("first start");
                firstStarted.countDown();
                await(releaseFirst);
                events.add("first end");
                allDone.countDown();
            });
            await(firstStarted);
            concurrent.dispatch(DOC_ID, "dv_2", () -> {
                events.add("second");
                allDone.countDown();
            });

            // 别的文档不受牵连，它能跑完也证明线程池里有空闲线程，第二个任务不是因为没线程才没开始。
            concurrent.dispatch("doc_2", "dv_3", otherDocumentDone::countDown);
            await(otherDocumentDone);
            assertEquals(List.of("first start"), events);

            releaseFirst.countDown();
            await(allDone);
            assertEquals(List.of("first start", "first end", "second"), events);
        } finally {
            pool.shutdownNow();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(5, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    @Test
    void shouldNotStartQueuedBuildsOnceTheProcessIsStopping() {
        AtomicInteger started = new AtomicInteger();
        dispatcher.dispatch(DOC_ID, VERSION_ID, started::incrementAndGet);

        dispatcher.stop();
        queue.poll().run();

        assertEquals(0, started.get());
    }

    @Test
    void shouldForgetAVersionTheExecutorRefused() {
        IndexTaskDispatcher refusing = new IndexTaskDispatcher(task -> {
            throw new RejectedExecutionException("shut down");
        });

        assertThrows(RejectedExecutionException.class, () -> refusing.dispatch(DOC_ID, VERSION_ID, () -> { }));

        assertFalse(refusing.isInFlight(VERSION_ID));
    }
}
