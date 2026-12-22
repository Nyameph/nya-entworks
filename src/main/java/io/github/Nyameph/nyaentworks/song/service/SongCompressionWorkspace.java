package io.github.Nyameph.nyaentworks.song.service;

import java.nio.file.Path;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/** Shared lock and directory rule for the {@code 歌曲待压缩} workspace. */
final class SongCompressionWorkspace {

    private static final ReentrantLock LOCK = new ReentrantLock(true);

    private SongCompressionWorkspace() {
    }

    static Path directory(Path stagingDir) {
        return stagingDir.resolveSibling("歌曲待压缩").toAbsolutePath().normalize();
    }

    /**
     * Telegram 下载与手动添加歌曲使用不同的任务队列，但共用同一个待压缩目录。
     * 这个进程内公平锁保证两边不会同时改写同一批中间文件。
     */
    static <T> T locked(Supplier<T> body) {
        LOCK.lock();
        try {
            return body.get();
        } finally {
            LOCK.unlock();
        }
    }
}
