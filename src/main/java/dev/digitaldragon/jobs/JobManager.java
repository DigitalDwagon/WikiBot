package dev.digitaldragon.jobs;

import dev.digitaldragon.WikiBot;
import dev.digitaldragon.jobs.events.JobFailureEvent;
import dev.digitaldragon.jobs.events.JobQueuedEvent;
import dev.digitaldragon.jobs.queues.Queue;
import io.sentry.Sentry;
import io.sentry.protocol.SentryId;
import lombok.Getter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;

public class JobManager {
    private static final Logger logger = LoggerFactory.getLogger(JobManager.class);

    private static final int MAX_CONCURRENCY = 30;
    private static final ExecutorService executorService = Executors.newFixedThreadPool(MAX_CONCURRENCY);
    private static final Object lock = new Object();
    private static final Map<String, Job> jobs = new HashMap<>();
    private static final List<String> pendingJobs = new ArrayList<>();
    private static final List<String> runningJobs = new ArrayList<>();
    @Getter
    private static final Map<String, Integer> queueConcurrency = new HashMap<>();
    @Getter
    private static final Map<String, Integer> queuePriority = new HashMap<>();

    /**
     * @return The current max concurrency (across all queues) of the wikibot instance.
     */
    public static int getMaxConcurrency() {
        return MAX_CONCURRENCY;
    }

    /**
     * Submits a job for execution.
     *
     * @param job the job to be submitted
     */
    public static void submit(Job job) {
        synchronized (lock) {
            job.setQueueTime(Instant.now());
            jobs.put(job.getId(), job);
            WikiBot.getBus().post(new JobQueuedEvent(job));
            pendingJobs.add(job.getId());
            launchJobs();
        }
    }

    /**
     * Aborts the execution of a job with the given id.
     *
     * @param id the id of the job to be aborted
     * @return {@code true} if the job was successfully aborted, {@code false} otherwise
     */
    public static boolean abort(String id) {
        synchronized (lock) {
            Job job = jobs.get(id);
            if (job != null && (job.isRunning() || job.getStatus() == JobStatus.QUEUED)) {
                return job.abort();
            }
        }

        return false;
    }

    /**
     * Retrieves the job with the given id.
     *
     * @param id the id of the job to retrieve
     * @return the job with the given id, or {@code null} if no such job exists
     */
    public static Job get(String id) {
        synchronized (lock) {
            return jobs.get(id);
        }
    }

    /**
     * Retrieves a list of running jobs.
     *
     * @return a list of running jobs, or an empty list if no running jobs exist
     */
    public static List<Job> getRunningJobs() {
        synchronized (lock) {
            return jobs.values().stream().filter(Job::isRunning).collect(Collectors.toList());
        }
    }

    /**
     * Retrieves a list of queued jobs.
     *
     * @return a list of queued jobs, or an empty list if no queued jobs exist
     */
    public static List<Job> getQueuedJobs() {
        synchronized (lock) {
            return jobs.values().stream().filter(job -> job.getStatus() == JobStatus.QUEUED).collect(Collectors.toList());
        }
    }

    public static List<Job> getJobs() {
        synchronized (lock) {
            return new ArrayList<>(jobs.values());
        }
    }

    public static void launchJobs() {
        synchronized (lock) {
            if (pendingJobs.isEmpty() || runningJobs.size() >= MAX_CONCURRENCY) return;

            List<String> jobsToLaunch = new ArrayList<>(pendingJobs);
            jobsToLaunch.sort(Comparator
                    .comparingInt((String jobId) -> {
                        Queue queue = WikiBot.getQueueManager().getQueue(get(jobId).getMeta().getQueue());
                        if (queue != null) return queue.getPriority();
                        return 0;
                    })
                    .reversed()
                    .thenComparing(jobId -> get(jobId).getQueueTime(),
                            Comparator.nullsLast(Comparator.naturalOrder())));

            for (String jobId : jobsToLaunch) {
                Queue queue = WikiBot.getQueueManager().getQueue(get(jobId).getMeta().getQueue());
                if (queue == null) continue;
                if (getRunningJobsInQueue(queue.getName()) >= queue.getConcurrency()) continue;
                if (runningJobs.size() >= MAX_CONCURRENCY) break;

                startJob(jobId);
            }
        }
    }

    private static void startJob(String jobId) {
        pendingJobs.remove(jobId);
        runningJobs.add(jobId);

        Job job = get(jobId);
        executorService.submit(() -> {
            try {
                job.run();
            } catch (Exception exception) {
                SentryId eventId = Sentry.captureException(exception, scope -> scope.setTag("jobId", job.getId()));
                logger.error("Error: Job exception bubbled up to the executing thread in JobManager! (ref {})", eventId, exception);
                job.setStatus(JobStatus.FAILED);
                WikiBot.getBus().post(new JobFailureEvent(job));
            } finally {
                synchronized (lock) {
                    runningJobs.remove(jobId);
                    if (job.getStatus() == JobStatus.RUNNING) {
                        job.setStatus(JobStatus.FAILED);
                    }
                    launchJobs();
                }
            }
        });
    }

    public static int getRunningJobsInQueue(String queue) {
        synchronized (lock) {
            queue = queue.toLowerCase();
            int running = 0;
            for (String jobId : runningJobs) {
                Job job = jobs.get(jobId);
                if (job != null && job.getMeta().getQueue().equals(queue)) running++;
            }
            return running;
        }
    }

    public static void submitJobDbOnly(Job job) {
        synchronized (lock) {
            jobs.put(job.getId(), job);
        }
    }

    public static void clearDb(String jobId) {
        synchronized (lock) {
            jobs.remove(jobId);
        }
    }

}
