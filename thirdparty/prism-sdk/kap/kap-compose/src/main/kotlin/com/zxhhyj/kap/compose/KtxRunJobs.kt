package com.zxhhyj.kap.compose

import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job

/** 持有宿主完整 Job 到 finally 完成，而不是仅到 runSurface 返回。 / Retains full host jobs until their finally blocks complete, not merely until runSurface returns. */
internal class KtxRunJobs {
    private val jobs = mutableSetOf<Job>()

    @Synchronized
    fun track(job: Job) {
        if (jobs.add(job)) job.invokeOnCompletion { synchronized(this) { jobs.remove(job) } }
    }

    @Synchronized
    fun isEmpty(): Boolean = jobs.isEmpty()

    @Synchronized
    fun snapshot(): List<Job> = jobs.toList()
}

/** 先取消全部再等待完成，禁止等待调用者自身。 / Cancels all before awaiting full completion and never joins the caller itself. */
internal suspend fun stopAndJoinKtxRuns(jobs: List<Job>, caller: Job? = null): Boolean {
    val owner = caller ?: currentCoroutineContext().job
    if (jobs.any { it === owner }) return false
    jobs.forEach { it.cancel() }
    jobs.forEach { it.join() }
    return true
}
