package me.cortex.voxy.common.world.service;

import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.thread.Service;
import me.cortex.voxy.common.thread.ServiceManager;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.WorldSection;

import java.util.LinkedHashSet;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

//TODO: add an option for having synced saving, that is when call enqueueSave, that will instead, instantly
// save to the db, this can be useful for just reducing the amount of thread pools in total
// might have some issues with threading if the same section is saved from multiple threads?
public class SectionSavingService {
    private static final int SOFT_MAX_QUEUE_SIZE = 5_000;

    private final Service service;
    // At most 64 MiB of additional voxel arrays retained during a storage outage.
    private static final int MAX_RETAINED_SECTIONS = 256;
    private static final class SaveEntry {
        final WorldEngine engine;
        final WorldSection section;
        int backoffSeconds;

        SaveEntry(WorldEngine engine, WorldSection section) {
            this.engine = engine;
            this.section = section;
        }
    }

    private final LinkedHashSet<SaveEntry> delayed = new LinkedHashSet<>();
    private final AtomicInteger retained = new AtomicInteger();
    private final ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(1, r -> {
        Thread t = new Thread(r, "Voxy save retry timer");
        t.setDaemon(true);
        return t;
    });
    private volatile boolean closing;
    private volatile int delayedCount;
    private final AtomicInteger failedSaves = new AtomicInteger();
    private final ConcurrentLinkedDeque<SaveEntry> saveQueue = new ConcurrentLinkedDeque<>();

    public SectionSavingService(ServiceManager sm) {
        this.service = sm.createServiceNoCleanup(() -> this::processJob, 100, "Section saving service");
    }

    // The timer only wakes the normal service. Keep the same live section (including any
    // edits made while storage is unavailable) and its queue flag until a terminal result.
    private boolean defer(SaveEntry task, Exception failure) {
        synchronized (this.delayed) {
            if (this.closing) return false;
            if (task.backoffSeconds == 0) {
                if (this.retained.get() >= MAX_RETAINED_SECTIONS) return false;
                this.retained.incrementAndGet();
                if (this.retained.get() == 1) {
                    Logger.warn("Deferring failed LOD save for " + task.section.key, failure);
                }
            }
            task.backoffSeconds = Math.min(30, Math.max(1, 2 * task.backoffSeconds));
            task.section.markDirty();
            this.delayed.add(task);
            this.delayedCount = this.delayed.size();
            this.timer.schedule(() -> {
                synchronized (this.delayed) {
                    if (!this.delayed.remove(task)) return;
                    this.saveQueue.add(task);
                    this.service.execute();
                    this.delayedCount = this.delayed.size();
                }
            }, task.backoffSeconds, TimeUnit.SECONDS);
            return true;
        }
    }

    private void processJob() {
        var task = this.saveQueue.pop();
        var section = task.section;
        boolean deferred = false;
        try {
            section.assertNotFree();
            int attempts = task.backoffSeconds == 0 ? 3 : 1;
            for (int attempt = 1; ; attempt++) {
                section.setNotDirty();
                try {
                    task.engine.storage.saveSection(section);
                    return;
                } catch (Exception failure) {
                    if (attempt >= attempts) {
                        deferred = this.defer(task, failure);
                        if (!deferred) {
                            // Do not re-dirty on permanent failure: release would enqueue forever.
                            // An edit that raced the write is already dirty and must stay that way.
                            int count = this.failedSaves.incrementAndGet();
                            if (count == 1 || count % 256 == 0) {
                                Logger.error("LOD save failed for " + section.key +
                                        (this.closing ? " during shutdown" : " (retry capacity reached)") +
                                        ", total failed saves: " + count, failure);
                            }
                        }
                        return;
                    }
                    if (!this.closing) java.util.concurrent.locks.LockSupport.parkNanos(attempt * 2_000_000L);
                }
            }
        } finally {
            if (!deferred) {
                if (task.backoffSeconds != 0) this.retained.decrementAndGet();
                section.exchangeIsInSaveQueue(false);
                section.release();
            }
        }
    }

    public boolean enqueueSave(WorldEngine in, WorldSection section, boolean nonBlocking, boolean sectionAlreadyAcquired) {
        //If its not enqueued for saving then enqueue it
        if (section.exchangeIsInSaveQueue(true)) {
            if (!sectionAlreadyAcquired) {
                section.acquire(); //Acquire the section for use
            }

            //Hard limit the save count to prevent OOM
            if ((!nonBlocking) && this.getTaskCount() > SOFT_MAX_QUEUE_SIZE) {
                //wait a bit
                Thread.yield();
                //If we are still full, process entries in the queue ourselves instead of waiting for the service
                while (this.getTaskCount() > SOFT_MAX_QUEUE_SIZE && this.service.isLive()) {
                    if (!this.service.steal()) {
                        break;
                    }
                    this.processJob();
                }
            }

            this.saveQueue.add(new SaveEntry(in, section));
            if (!this.closing) this.service.execute();
            return true;
        }
        return false;
    }

    public void shutdown() {
        synchronized (this.delayed) {
            this.closing = true;
            this.saveQueue.addAll(this.delayed);
            this.delayed.clear();
            this.delayedCount = 0;
        }
        this.timer.shutdownNow();
        // Stop workers before the final drain. Never wait for a backoff deadline on exit.
        this.service.shutdown();
        //Manually save any remaining entries
        while (!this.saveQueue.isEmpty()) {
            this.processJob();
        }
    }

    public int getTaskCount() {
        return this.service.numJobs() + this.delayedCount;
    }
}
