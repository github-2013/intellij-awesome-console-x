package awesome.console.util;

import com.intellij.openapi.diagnostic.ControlFlowException;
import com.intellij.openapi.diagnostic.Logger;
import java.io.IOException;
import java.io.UncheckedIOException;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * Exception handling utilities for IntelliJ plugin development.
 * Handles control-flow exceptions that must never be logged.
 */
public class ExceptionHandling {

    // 只认平台的内存映射存储及其内部类。普通项目文件读写也会经过 PersistentFSImpl。
    private static final String MMAPPED_STORAGE =
            "com.intellij.platform.util.io.storages.mmapped.MMappedFileStorage";

    /** 有界遍历，异常链过长或成环时也能终止。 */
    private static final int MAX_CAUSE_DEPTH = 32;

    /**
     * Rethrows control-flow exceptions that must not be logged.
     * <p>
     * Control-flow exceptions (e.g., CannotReadException) are used by IntelliJ to signal
     * cancellation and should never be logged. This method ensures they are rethrown
     * immediately without being suppressed. See [com.intellij.openapi.diagnostic.Logger#ensureNotControlFlow]
     *
     * @param e the exception to check and potentially rethrow
     */
    public static void rethrowIfExceptionMustNotBeLogged(Exception e) {
        if (e instanceof ControlFlowException) {
            com.intellij.util.ExceptionUtil.rethrow(e);
        }
    }

    /**
     * 只检查 IO 异常自身的栈，不能把外层包装的存储帧与内层无关的 IO 失败拼在一起。
     */
    public static boolean checkPlatformStorageFailure(@Nullable Throwable error) {
        for (int depth = 0; error != null && depth < MAX_CAUSE_DEPTH; depth++) {
            if ((error instanceof IOException || error instanceof UncheckedIOException)
                    && containsStorageFrame(error)) {
                return true;
            }
            error = error.getCause();
        }
        return false;
    }

    /** 调用方先传播取消信号。仅将平台内存映射存储的 IO 故障降为警告。 */
    public static void logIndexingFailure(@NotNull Logger logger, @NotNull String message, @NotNull Throwable error) {
        if (checkPlatformStorageFailure(error)) {
            logger.warn(message, error);
        } else {
            logger.error(message, error);
        }
    }

    private static boolean containsStorageFrame(Throwable error) {
        for (StackTraceElement frame : error.getStackTrace()) {
            String className = frame.getClassName();
            if (className.equals(MMAPPED_STORAGE) || className.startsWith(MMAPPED_STORAGE + "$")) {
                return true;
            }
        }
        return false;
    }
}
