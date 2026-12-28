package com.example.myapplication.agent.privilege

import com.example.myapplication.agent.ShellPolicy

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible

/**
 * 本进程权限的兜底后端：未 root、未安装 Shizuku 时唯一可用的一条路。
 *
 * [exec] 只为单测留缝：假实现记录收到的 argv 与时限，就能验证"工具层的时间真的下沉到了
 * 真正 exec 的那一行"，不必真起子进程。
 */
class DirectShell(
    private val exec: (List<String>, Long) -> ShellResult = ProcessExec::exec,
) : PrivilegedShell {

    override suspend fun run(command: String, timeoutMs: Long): ShellResult = runInterruptible(Dispatchers.IO) {
        exec(listOf("sh", "-c", command), timeoutMs)
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS = ShellPolicy.DEFAULT_TIMEOUT_MS
    }
}
