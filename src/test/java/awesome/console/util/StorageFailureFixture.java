package awesome.console.util;

import java.io.IOException;
import java.io.UncheckedIOException;

/** 用平台实际的存储栈帧模拟故障，不依赖生产代码的判定常量。 */
public final class StorageFailureFixture {
    static final String STORAGE = "com.intellij.platform.util.io.storages.mmapped.MMappedFileStorage";
    static final StackTraceElement STORAGE_OPEN = new StackTraceElement(STORAGE, "open", "MMappedFileStorage.java", 1);

    private StorageFailureFixture() {}

    public static UncheckedIOException storageFailure(String message) {
        UncheckedIOException failure = new UncheckedIOException(new IOException(message));
        failure.setStackTrace(new StackTraceElement[]{STORAGE_OPEN});
        return failure;
    }
}
