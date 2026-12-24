package io.github.Nyameph.nyaentworks.common.tool;

/**
 * 销毁外部命令进程及其子进程。
 * <p>venv 里的 {@code python.exe} 是启动器，会再拉起真正的解释器；
 * ShanaEncoder 也会再起编码子进程。只 {@code destroyForcibly()} 父进程的话，
 * 子进程会留下来继续下载 / 压缩 —— 任务显示已中断，后台还在干活。
 */
public final class ProcessTree {

    private ProcessTree() {
    }

    public static void destroyForcibly(Process process) {
        if (process == null) {
            return;
        }
        try {
            process.toHandle().descendants().forEach(ProcessHandle::destroyForcibly);
        } catch (Exception ignored) {
            // 进程可能已经退出；父进程仍按原路销毁
        }
        process.destroyForcibly();
    }
}
