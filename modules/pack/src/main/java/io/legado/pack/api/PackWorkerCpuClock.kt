package io.legado.pack.api

/**
 * 宿主注入的「当前线程 CPU 纳秒」时钟。pack 模块不 import 任何 Android 类型；
 * Android 实现直接转发 android.os.Debug.threadCpuTimeNanos()（不支持时返回 -1）。
 * 返回值必须单调不减（同线程）；不支持/无效时返回负值，manager 视为采样失败。
 */
interface PackWorkerCpuClock {
    fun currentThreadCpuTimeNanos(): Long
}