package awesome.console.util;

import static awesome.console.util.StorageFailureFixture.STORAGE;
import static awesome.console.util.StorageFailureFixture.STORAGE_OPEN;

import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.progress.ProcessCanceledException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.NoSuchFileException;
import java.util.ArrayList;
import java.util.List;
import org.junit.Assert;
import org.junit.Test;

/**
 * 平台 VFS 持久化存储故障判定的单元测试。
 * <p>
 * 判定要求同一个 IO 异常自身的栈帧命中平台内存映射存储。
 * 跨异常组合（外层带平台栈 + 内层无关 IO）必须判 false，否则会把插件真缺陷降级吞掉。
 */
public class ExceptionHandlingTest {
    private static final StackTraceElement LOCK_START = frame(STORAGE + "$RegionAllocationAtomicityLock", "start");
    private static final StackTraceElement FILTER = frame("awesome.console.AwesomeLinkFilter", "applyFilter");

    private static StackTraceElement frame(String className, String methodName) {
        return new StackTraceElement(className, methodName, "Source.java", 1);
    }

    private static void setFrames(Throwable error, StackTraceElement... frames) {
        error.setStackTrace(frames);
    }

    /** 上报堆栈的真实形态（包名对齐 2024.2 实测值） */
    private static StackTraceElement[] reportedPlatformFrames() {
        return new StackTraceElement[]{
            frame("com.intellij.platform.ijent.community.impl.nio.telemetry.TracingFileSystemProvider",
                    "newByteChannel"),
            STORAGE_OPEN,
            frame("com.intellij.openapi.vfs.newvfs.persistent.AttributesStorageOverBlobStorage", "write"),
            frame("com.intellij.openapi.vfs.newvfs.persistent.PersistentFSImpl", "listAll"),
            frame("com.intellij.openapi.vfs.newvfs.persistent.FSRecordsImpl", "update"),
            frame("com.intellij.openapi.vfs.newvfs.impl.VirtualDirectoryImpl", "loadAllChildren"),
            frame("awesome.console.AwesomeLinkFilter", "runReloadFileCache"),
        };
    }

    /**
     * 上报堆栈的真实形态：平台写 .lock 文件失败被包成 UncheckedIOException 抛给遍历调用方。
     */
    @Test
    public void testDetectsPlatformStorageFailureOnReportedStack() {
        NoSuchFileException cause = new NoSuchFileException(".lock");
        setFrames(cause, LOCK_START,
                frame("com.intellij.openapi.vfs.newvfs.persistent.PersistentFSImpl", "listAll"));

        UncheckedIOException error = new UncheckedIOException(new IOException(
                "Parent dir[/caches] is not exist/was removed -- can't create .lock-file", cause));
        setFrames(error, reportedPlatformFrames());

        Assert.assertTrue(ExceptionHandling.checkPlatformStorageFailure(error));
    }

    /**
     * 平台存储帧只出现在 cause 上时同样要识别。
     */
    @Test
    public void testDetectsPlatformStorageFailureInCauseChain() {
        NoSuchFileException cause = new NoSuchFileException(".lock");
        setFrames(cause, LOCK_START);

        RuntimeException error = new RuntimeException("wrapper", cause);
        setFrames(error, frame("awesome.console.AwesomeLinkFilter", "runScheduledReload"));

        Assert.assertTrue(ExceptionHandling.checkPlatformStorageFailure(error));
    }

    /** 读取项目文件也经过 PersistentFSImpl，不得仅凭这层包装把权限错误降级。 */
    @Test
    public void testProjectFileAccessDeniedThroughVfsRemainsError() {
        AccessDeniedException cause = new AccessDeniedException("/project/src/Test.java");
        setFrames(cause,
                frame("com.intellij.openapi.vfs.impl.local.LocalFileSystemBase", "getInputStream"),
                frame("com.intellij.openapi.vfs.newvfs.persistent.PersistentFSImpl", "getInputStream"));
        UncheckedIOException failure = new UncheckedIOException(cause);
        setFrames(failure, frame("com.intellij.openapi.vfs.newvfs.persistent.PersistentFSImpl", "listAll"));
        RecordingLogger logger = new RecordingLogger();
        ExceptionHandling.logIndexingFailure(logger, "read failed", failure);
        Assert.assertEquals(List.of("ERROR"), logger.levels);
    }

    @Test
    public void testSimilarStorageClassNameIsNotEnough() {
        IOException error = new IOException("read failed");
        setFrames(error, frame(STORAGE + "Helper", "read"));
        Assert.assertFalse(ExceptionHandling.checkPlatformStorageFailure(error));
    }

    /**
     * 插件自己的磁盘查找 IO：栈上没有持久化存储帧，不能降级。
     */
    @Test
    public void testIgnoresPluginDiskSearchIoFailure() {
        IOException error = new IOException("Access denied");
        setFrames(error,
                frame("awesome.console.AwesomeLinkFilter", "processTruncatedPathOnDisk"),
                frame("java.nio.file.Files", "readAttributes"));

        Assert.assertFalse(ExceptionHandling.checkPlatformStorageFailure(error));
    }

    /**
     * 跨异常组合必须判 false：外层带平台栈但自身不是 IO，内层是插件自己的 IO。
     * 这类形态若被判成平台故障，会把插件真缺陷降级吞掉。
     */
    @Test
    public void testIgnoresCrossExceptionCombination() {
        IOException pluginIoFailure = new IOException("plugin disk search failed");
        setFrames(pluginIoFailure,
                frame("awesome.console.AwesomeLinkFilter", "processTruncatedPathOnDisk"),
                frame("java.nio.file.Files", "readAttributes"));

        IllegalStateException error = new IllegalStateException("wrapper", pluginIoFailure);
        setFrames(error, STORAGE_OPEN,
                frame("awesome.console.AwesomeLinkFilter", "runReloadFileCache"));

        Assert.assertFalse(ExceptionHandling.checkPlatformStorageFailure(error));
    }

    /**
     * 只有平台存储帧但自身不是 IO 异常：不是存储故障，仍按插件异常上报。
     */
    @Test
    public void testIgnoresStorageFrameWithoutIoFailure() {
        IllegalStateException error = new IllegalStateException("boom");
        setFrames(error, STORAGE_OPEN);

        Assert.assertFalse(ExceptionHandling.checkPlatformStorageFailure(error));
    }

    /**
     * 只有 IO 异常但没有平台存储帧：插件自身的 IO 错误，不能降级。
     */
    @Test
    public void testIgnoresIoFailureWithoutStorageFrame() {
        IOException error = new IOException("broken pipe");
        setFrames(error, FILTER);

        Assert.assertFalse(ExceptionHandling.checkPlatformStorageFailure(error));
    }

    @Test
    public void testIgnoresNull() {
        Assert.assertFalse(ExceptionHandling.checkPlatformStorageFailure(null));
    }

    private static IOException causeCycle(StackTraceElement secondFrame) {
        IOException first = new IOException("first");
        IOException second = new IOException("second");
        first.initCause(second);
        second.initCause(first);
        setFrames(first, FILTER);
        setFrames(second, secondFrame);
        return first;
    }

    @Test(timeout = 1000)
    public void testSurvivesCauseCycle() {
        Assert.assertFalse(ExceptionHandling.checkPlatformStorageFailure(causeCycle(FILTER)));
    }

    /**
     * cause 成环但环上存在带存储帧的 IO 异常时仍要命中。
     */
    @Test(timeout = 1000)
    public void testDetectsStorageFailureInsideCauseCycle() {
        Assert.assertTrue(ExceptionHandling.checkPlatformStorageFailure(causeCycle(STORAGE_OPEN)));
    }

    /**
     * 控制流异常不能被当成普通异常吞掉。
     */
    @Test
    public void testRethrowsControlFlowException() {
        ProcessCanceledException canceled = new ProcessCanceledException();
        Assert.assertSame(canceled, Assert.assertThrows(ProcessCanceledException.class,
                () -> ExceptionHandling.rethrowIfExceptionMustNotBeLogged(canceled)));
    }

    /**
     * 平台存储故障必须降级为 warn，避免污染 Exception Analyzer 上报。
     */
    @Test
    public void testLogsPlatformStorageFailureAsWarn() {
        RecordingLogger logger = new RecordingLogger();
        UncheckedIOException error = new UncheckedIOException(new IOException("can't create .lock-file"));
        setFrames(error, reportedPlatformFrames());

        ExceptionHandling.logIndexingFailure(logger, "reload failed", error);

        Assert.assertEquals(List.of("WARN"), logger.levels);
    }

    /**
     * 非平台存储故障必须仍按 error 上报。
     */
    @Test
    public void testLogsPluginFailureAsError() {
        RecordingLogger logger = new RecordingLogger();
        IOException error = new IOException("broken pipe");
        setFrames(error, FILTER);

        ExceptionHandling.logIndexingFailure(logger, "reload failed", error);

        Assert.assertEquals(List.of("ERROR"), logger.levels);
    }

    /** 记录日志级别的测试替身，避免依赖测试框架的日志后端 */
    private static final class RecordingLogger extends Logger {
        private final List<String> levels = new ArrayList<>();

        @Override
        public boolean isDebugEnabled() {
            return false;
        }

        @Override
        public void debug(String message, Throwable t) {
            levels.add("DEBUG");
        }

        @Override
        public void info(String message, Throwable t) {
            levels.add("INFO");
        }

        @Override
        public void warn(String message, Throwable t) {
            levels.add("WARN");
        }

        @Override
        public void error(String message, Throwable t, String... details) {
            levels.add("ERROR");
        }

        @Override
        public void error(String message, Throwable t) {
            levels.add("ERROR");
        }
    }
}
