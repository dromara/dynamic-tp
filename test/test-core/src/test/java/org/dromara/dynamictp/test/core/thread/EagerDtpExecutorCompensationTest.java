/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.dromara.dynamictp.test.core.thread;

import org.awaitility.Awaitility;
import org.dromara.dynamictp.core.executor.eager.EagerDtpExecutor;
import org.dromara.dynamictp.core.executor.eager.TaskQueue;
import org.dromara.dynamictp.core.support.task.runnable.DtpRunnable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression test for EagerDtpExecutor compensation enqueue.
 */
class EagerDtpExecutorCompensationTest {

    private EagerDtpExecutor executor;

    @AfterEach
    void tearDown() {
        if (executor != null) {
            executor.shutdownNow();
        }
    }

    @Test
    void shouldPreserveDtpRunnableWhenCompensatingRejectedTask() throws Exception {
        RejectOnceTaskQueue queue = new RejectOnceTaskQueue(16);
        RecordingEagerDtpExecutor eagerExecutor = new RecordingEagerDtpExecutor(queue);
        executor = eagerExecutor;
        queue.setExecutor(eagerExecutor);

        AtomicBoolean taskWrapperExecuted = new AtomicBoolean(false);
        eagerExecutor.setTaskWrappers(Collections.singletonList(
                runnable -> () -> {
                    taskWrapperExecuted.set(true);
                    runnable.run();
                }));

        CountDownLatch blockerStarted = new CountDownLatch(1);
        CountDownLatch releaseBlocker = new CountDownLatch(1);
        eagerExecutor.execute(() -> {
            blockerStarted.countDown();
            try {
                releaseBlocker.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        assertTrue(blockerStarted.await(5, TimeUnit.SECONDS), "worker thread should be occupied");

        eagerExecutor.clearObservedTask();
        queue.rejectNextOffer();
        CompletableFuture<String> future = CompletableFuture.supplyAsync(() -> "executed", eagerExecutor);
        releaseBlocker.countDown();

        assertEquals("executed", future.get(5, TimeUnit.SECONDS), "compensated task should complete");
        Runnable observedTask = eagerExecutor.getObservedTask();
        assertNotNull(observedTask, "worker should observe the compensated task");
        assertTrue(observedTask instanceof DtpRunnable,
                "compensated task should keep DtpRunnable wrapper, but was " + observedTask.getClass().getName());
        assertTrue(taskWrapperExecuted.get(), "compensated task should execute the configured task wrapper");

        Awaitility.await().atMost(5, TimeUnit.SECONDS)
                .untilAsserted(() -> assertEquals(0, eagerExecutor.getSubmittedTaskCount()));
    }

    @Test
    void shouldRollbackSubmittedTaskCountWhenCompensationFails() throws Exception {
        RejectAndFailForceTaskQueue queue = new RejectAndFailForceTaskQueue(16);
        EagerDtpExecutor eagerExecutor = new EagerDtpExecutor(1, 1, 60, TimeUnit.SECONDS, queue);
        executor = eagerExecutor;
        queue.setExecutor(eagerExecutor);

        CountDownLatch warmUpTask = new CountDownLatch(1);
        eagerExecutor.execute(warmUpTask::countDown);
        assertTrue(warmUpTask.await(5, TimeUnit.SECONDS), "worker thread should be started");

        queue.rejectNextOffer();
        assertThrows(RejectedExecutionException.class, () -> eagerExecutor.execute(() -> { }));

        Awaitility.await().atMost(5, TimeUnit.SECONDS)
                .untilAsserted(() -> assertEquals(0, eagerExecutor.getSubmittedTaskCount()));
    }

    private static class RejectOnceTaskQueue extends TaskQueue {

        private final AtomicBoolean rejectNextOffer = new AtomicBoolean(false);

        RejectOnceTaskQueue(int queueCapacity) {
            super(queueCapacity);
        }

        @Override
        public boolean offer(Runnable runnable) {
            if (rejectNextOffer.compareAndSet(true, false)) {
                return false;
            }
            return super.offer(runnable);
        }

        void rejectNextOffer() {
            rejectNextOffer.set(true);
        }
    }

    private static class RejectAndFailForceTaskQueue extends TaskQueue {

        private final AtomicBoolean rejectNextOffer = new AtomicBoolean(false);

        RejectAndFailForceTaskQueue(int queueCapacity) {
            super(queueCapacity);
        }

        @Override
        public boolean offer(Runnable runnable) {
            if (rejectNextOffer.compareAndSet(true, false)) {
                return false;
            }
            return super.offer(runnable);
        }

        @Override
        public boolean force(Runnable runnable, long timeout, TimeUnit unit) {
            throw new RejectedExecutionException("Executor is shutdown.");
        }

        void rejectNextOffer() {
            rejectNextOffer.set(true);
        }
    }

    private static class RecordingEagerDtpExecutor extends EagerDtpExecutor {

        private final AtomicReference<Runnable> observedTask = new AtomicReference<>();

        RecordingEagerDtpExecutor(BlockingQueue<Runnable> workQueue) {
            super(1, 1, 60, TimeUnit.SECONDS, workQueue);
        }

        @Override
        protected void beforeExecute(Thread t, Runnable r) {
            observedTask.set(r);
            super.beforeExecute(t, r);
        }

        Runnable getObservedTask() {
            return observedTask.get();
        }

        void clearObservedTask() {
            observedTask.set(null);
        }
    }
}
