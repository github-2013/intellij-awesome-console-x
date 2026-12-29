package awesome.console.config;

import awesome.console.AwesomeLinkFilter;
import awesome.console.AwesomeLinkFilterProvider;
import awesome.console.util.ExceptionHandling;
import awesome.console.util.Notifier;
import com.intellij.notification.NotificationType;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.application.ModalityState;
import org.jetbrains.annotations.NotNull;

import java.awt.Component;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * 索引管理服务类
 * 负责处理文件索引的重建、清除等业务逻辑
 * UI 更新通过回调接口通知调用方
 */
public class IndexManagementService {
    private static final Logger logger = Logger.getInstance(IndexManagementService.class);

    private static final long REBUILD_INTERVAL_MS = 5000; // 5秒间隔

    // 设置页之间共享互斥和完成信号。Filter 完成后，还要等旧表单的 EDT 回调释放互斥。
    private static final AtomicReference<CompletableFuture<Void>> CURRENT_OPERATION = new AtomicReference<>();

    /**
     * 各项目最近一次<b>成功受理</b>的重建时刻，用于防抖。
     * key 为 {@link Project#getLocationHash()}，不持有 Project 引用以免妨碍回收。
     */
    private static final Map<String, Long> LAST_REBUILD_TIME = new ConcurrentHashMap<>();

    /**
     * 索引操作类型常量
     */
    public static final String OPERATION_REBUILD = "rebuild";
    public static final String OPERATION_CLEAR = "clear";

    /**
     * 索引操作进度回调接口
     */
    public interface ProgressCallback {
        /**
         * 操作开始
         * @param operationType 操作类型（OPERATION_REBUILD 或 OPERATION_CLEAR）
         */
        void onStart(String operationType);

        /**
         * 进度更新（来自正在构建的临时缓存，与自动初始化共用 {@link AwesomeLinkFilter.ReloadProgress}）
         * 清除操作无需实现
         */
        default void onProgress(AwesomeLinkFilter.ReloadProgress progress) {
        }

        /**
         * 操作完成
         * @param operationType 操作类型（OPERATION_REBUILD 或 OPERATION_CLEAR）
         * @param stats 最终统计信息
         * @param duration 耗时（毫秒）
         */
        void onComplete(String operationType, AwesomeLinkFilter.IndexStatistics stats, long duration);

        /**
         * 操作失败
         * @param operationType 操作类型（OPERATION_REBUILD 或 OPERATION_CLEAR）
         * @param error 错误信息
         */
        void onError(String operationType, String error);

        /** Filter 已记录本轮失败，但队列中可能还有重建。区别于尚未开始重建的服务错误。 */
        default void onReloadFailed(String error) {
            onError(OPERATION_REBUILD, error);
        }

        /** 取消不是失败，表单应回到 Filter 保留的最近一次结果。 */
        default void onCancelled(String operationType) {
        }

        /** 超时只结束同步等待，后台任务并未被取消。 */
        default void onTimeout(String operationType, String error) {
            onError(operationType, error);
        }

        /**
         * 操作未被受理（前置检查未通过，没有任何后台任务被启动）。
         * <p>
         * 必须存在这个回调：早退路径若不通知调用方，UI 无从区分
         * "操作已开始"与"操作被拒绝"，只能把按钮永久留在禁用+"Rebuilding..."状态。
         *
         * @param operationType 操作类型
         * @param reason 拒绝原因（已经以通知形式展示给用户）
         */
        default void onRejected(String operationType, String reason) {
        }
    }

    private void reject(Project project, ProgressCallback callback, String type, String reason) {
        showNotification(project, reason, project == null ? NotificationType.ERROR : NotificationType.WARNING);
        ApplicationManager.getApplication().invokeLater(() -> callback.onRejected(type, reason), ModalityState.any());
    }

    /**
     * 只读判断重建防抖是否已过冷却期，<b>不</b>推进时间戳。
     *
     * @return 冷却中返回剩余秒数（&gt;=0），可以重建返回 -1
     */
    private static long remainingRebuildCooldownSeconds(@NotNull String location) {
        Long last = LAST_REBUILD_TIME.get(location);
        if (last == null) {
            return -1;
        }
        long elapsed = System.currentTimeMillis() - last;
        if (elapsed >= REBUILD_INTERVAL_MS) {
            return -1;
        }
        // 向上取整：1–999ms 剩余不得报 “Please wait 0 seconds” 却仍拒绝。
        long remainingMs = REBUILD_INTERVAL_MS - elapsed;
        return (remainingMs + 999) / 1000;
    }

    /**
     * 检查重建间隔（防抖机制），通过检查时推进时间戳。
     * <p>
     * 保留此公开方法以兼容既有调用方；{@link #rebuildIndex} 内部改用
     * {@link #remainingRebuildCooldownSeconds} 做只读判断，仅在操作真正受理后
     * 才推进时间戳，避免"被拒绝"本身不断为冷却期续期。
     *
     * @param project 项目
     * @return 如果可以继续重建返回 true
     */
    public boolean checkRebuildInterval(Project project) {
        if (project == null || project.isDisposed()) {
            return false;
        }
        String location = project.getLocationHash();
        long remaining = remainingRebuildCooldownSeconds(location);
        if (remaining >= 0) {
            showNotification(project,
                    String.format("Please wait %d seconds before rebuilding again.", remaining),
                    NotificationType.WARNING);
            return false;
        }
        LAST_REBUILD_TIME.put(location, System.currentTimeMillis());
        return true;
    }

    public void rebuildIndex(Project project, Component component, ProgressCallback callback) {
        startOperation(project, OPERATION_REBUILD, callback);
    }

    public void clearIndex(Project project, Component component, ProgressCallback callback) {
        startOperation(project, OPERATION_CLEAR, callback);
    }

    private void startOperation(Project project, String type, ProgressCallback callback) {
        if (project == null || project.isDisposed()) {
            reject(project, callback, type, "No project is currently opened.");
            return;
        }
        String location = OPERATION_REBUILD.equals(type) ? project.getLocationHash() : null;
        long remaining = location == null ? -1 : remainingRebuildCooldownSeconds(location);
        if (remaining >= 0) {
            reject(project, callback, type, "Please wait " + remaining + " seconds before rebuilding again.");
            return;
        }
        if (!CURRENT_OPERATION.compareAndSet(null, new CompletableFuture<>())) {
            reject(project, callback, type, "Another index operation is already in progress.");
            return;
        }
        long start = System.currentTimeMillis();
        if (location != null) LAST_REBUILD_TIME.put(location, start);
        ApplicationManager.getApplication().invokeLater(() -> callback.onStart(type), ModalityState.any());
        ApplicationManager.getApplication().executeOnPooledThread(() -> runOperation(project, type, callback, start));
    }

    /** 每次受理只投递一个终态。即使平台取消原样抛出，也要让表单退出忙碌状态。 */
    private void runOperation(Project project, String type, ProgressCallback callback, long start) {
        Runnable completion = () -> callback.onCancelled(type);
        try {
            AwesomeLinkFilter filter = AwesomeLinkFilterProvider.getFilter(project);
            if (filter == null) return; // 项目在受理后关闭
            if (OPERATION_REBUILD.equals(type)) {
                Consumer<AwesomeLinkFilter.ReloadProgress> listener = callback::onProgress;
                try {
                    filter.addReloadProgressListener(listener);
                    filter.manualRebuild();
                } finally {
                    filter.removeReloadProgressListener(listener);
                }
            }
            // 重建报告新索引，清理报告删掉的旧索引。
            AwesomeLinkFilter.IndexStatistics stats = filter.getIndexStatistics();
            if (OPERATION_CLEAR.equals(type)) filter.clearCache();
            long duration = System.currentTimeMillis() - start;
            completion = () -> {
                callback.onComplete(type, stats, duration);
                showNotification(project, successMessage(type, stats, duration), NotificationType.INFORMATION);
            };
        } catch (AwesomeLinkFilter.ReloadTimeoutException e) {
            ExceptionHandling.rethrowIfExceptionMustNotBeLogged(e);
            logger.warn(e.getMessage());
            completion = () -> {
                callback.onTimeout(type, e.getMessage());
                showNotification(project, "Timed out waiting for the file index. The rebuild can still finish in the background.",
                        NotificationType.WARNING);
            };
        } catch (Exception e) {
            ExceptionHandling.rethrowIfExceptionMustNotBeLogged(e);
            if (e instanceof CancellationException || project.isDisposed()) return;
            String message = "Failed to " + type + " index: " + e.getMessage();
            boolean reloadFailed = e instanceof AwesomeLinkFilter.ReloadFailedException;
            if (!reloadFailed) ExceptionHandling.logIndexingFailure(logger, message, e);
            completion = () -> {
                if (reloadFailed) callback.onReloadFailed(e.getMessage());
                else callback.onError(type, e.getMessage());
                showNotification(project, message, NotificationType.ERROR);
            };
        } finally {
            deliverUiThenRelease(completion);
        }
    }

    private String successMessage(String type, AwesomeLinkFilter.IndexStatistics stats, long duration) {
        if (OPERATION_CLEAR.equals(type)) {
            return String.format("Cleared %d files (%d filenames, %d basenames) in %s. Click Rebuild to index the project again.",
                    stats.getTotalCachedFiles(), stats.getFileCacheSize(), stats.getFileBaseCacheSize(), formatDuration(duration));
        }
        String message = "File index rebuilt successfully! " + stats.getTotalCachedFiles() + " files indexed";
        return stats.hasIgnoreStatistics()
                ? message + String.format(" (Matched: %d, Ignored: %d)", stats.getMatchedFiles(), stats.getIgnoredFiles())
                : message;
    }

    /**
     * 获取索引统计信息
     * @param project 项目
     * @return 索引统计信息，如果获取失败返回 null
     */
    public AwesomeLinkFilter.IndexStatistics getIndexStatistics(Project project) {
        AwesomeLinkFilter filter = filterForIndexing(project);
        if (filter == null) {
            return null;
        }
        try {
            return filter.getIndexStatistics();
        } catch (Exception e) {
            ExceptionHandling.rethrowIfExceptionMustNotBeLogged(e);
            ExceptionHandling.logIndexingFailure(logger, "Failed to get index statistics: " + e.getMessage(), e);
        }
        return null;
    }

    public boolean isCacheInitialized(Project project) {
        AwesomeLinkFilter filter = filterForQuery(project);
        return filter != null && filter.isCacheInitialized();
    }

    /** 即使下一批已在 EDT 回写之前结束，也能识别过期的就绪结果。 */
    public long getReloadRevision(Project project) {
        AwesomeLinkFilter filter = filterForQuery(project);
        return filter == null ? 0 : filter.getReloadRevision();
    }

    /**
     * 是否正在进行首次缓存构建
     */
    public boolean isCacheBuilding(Project project) {
        AwesomeLinkFilter filter = filterForQuery(project);
        return filter != null && filter.isCacheBuilding();
    }

    /**
     * 是否已调度或正在执行缓存重建（含首次初始化和后续 rebuild）
     */
    public boolean isReloadScheduledOrRunning(Project project) {
        AwesomeLinkFilter filter = filterForQuery(project);
        return filter != null && filter.isReloadScheduledOrRunning();
    }

    /**
     * 等待当前已调度或正在执行的缓存重建完成。
     * 空闲时返回最近的结果（包括失败），不会额外触发重建。
     */
    public CompletableFuture<Void> whenCacheReady(Project project) {
        // 这里必须允许创建 Filter：设置页要展示的是"索引就绪后的统计"。
        // 若沿用只读查询（不创建），Filter 尚未创建时 future 会立刻完成，
        // UI 就永久停在打开瞬间的全 0 快照上。
        AwesomeLinkFilter filter = filterForIndexing(project);
        if (filter == null) {
            return CompletableFuture.completedFuture(null);
        }
        return filter.whenCacheReady();
    }

    /** 空闲页只等下一批的首次进度。触发或取消时都从原 Filter 摘除，避免残留订阅。 */
    CompletableFuture<Void> whenNextReload(Project project, long revision) {
        AwesomeLinkFilter filter = filterForQuery(project);
        CompletableFuture<Void> started = new CompletableFuture<>();
        if (filter == null) {
            started.cancel(false);
            return started;
        }
        Consumer<AwesomeLinkFilter.ReloadProgress> listener = progress -> {
            if (filter.getReloadRevision() != revision) started.complete(null);
        };
        filter.addReloadProgressListener(listener);
        started.whenComplete((ignored, error) -> filter.removeReloadProgressListener(listener));
        // 极短的重建可能在表单校验批次后、挂接监听前就已结束，没有进度可回放。
        if (filter.getReloadRevision() != revision) started.complete(null);
        return started;
    }

    /**
     * 订阅缓存重建实时进度（重建已开始后也能挂接）
     */
    public void addReloadProgressListener(Project project, Consumer<AwesomeLinkFilter.ReloadProgress> listener) {
        if (listener == null) {
            return;
        }
        AwesomeLinkFilter filter = filterForQuery(project);
        if (filter != null) {
            filter.addReloadProgressListener(listener);
        }
    }

    /**
     * 取消订阅缓存重建进度
     */
    public void removeReloadProgressListener(Project project, Consumer<AwesomeLinkFilter.ReloadProgress> listener) {
        if (listener == null) {
            return;
        }
        AwesomeLinkFilter filter = filterForQuery(project);
        if (filter != null) {
            filter.removeReloadProgressListener(listener);
        }
    }

    /**
     * 获取用于<b>只读状态查询</b>的 Filter，不存在时返回 null 且不创建。
     * <p>
     * 只做 {@code cache.get}（{@link AwesomeLinkFilterProvider#getFilterIfExists}），
     * 不会走 computeIfAbsent，也不会在已 dispose 的项目上创建 Filter。
     *
     * @param project 项目，可为 null
     * @return 已存在的 Filter 或 null
     */
    private static AwesomeLinkFilter filterForQuery(Project project) {
        if (project == null || project.isDisposed()) {
            return null;
        }
        return AwesomeLinkFilterProvider.getFilterIfExists(project);
    }

    /**
     * 获取用于<b>需要索引真实就绪</b>场景的 Filter，必要时创建。
     * <p>
     * 与 {@link #filterForQuery} 的区别在于允许创建：展示索引统计、等待索引完成
     * 这类需求本身就要求索引存在。仅对已 dispose 的项目短路，避免
     * {@code AlreadyDisposedException} 传播到 EDT。
     *
     * @param project 项目，可为 null
     * @return Filter 或 null
     */
    private static AwesomeLinkFilter filterForIndexing(Project project) {
        if (project == null || project.isDisposed()) {
            return null;
        }
        try {
            return AwesomeLinkFilterProvider.getFilter(project);
        } catch (Exception e) {
            ExceptionHandling.rethrowIfExceptionMustNotBeLogged(e);
            logger.warn("Failed to obtain AwesomeLinkFilter: " + e.getMessage(), e);
            return null;
        }
    }

    /**
     * 检查操作是否正在进行
     */
    public boolean isOperationInProgress() {
        return CURRENT_OPERATION.get() != null;
    }

    CompletableFuture<Void> whenOperationFinished() {
        CompletableFuture<Void> current = CURRENT_OPERATION.get();
        return current == null ? CompletableFuture.completedFuture(null) : current.copy();
    }

    /**
     * 格式化时间间隔
     */
    public String formatDuration(long millis) {
        if (millis < 1000) {
            return millis + "ms";
        } else if (millis < 60000) {
            return (millis / 1000) + "s";
        } else if (millis < 3600000) {
            return (millis / 60000) + "m";
        } else {
            return (millis / 3600000) + "h";
        }
    }

    /**
     * 开始和结束回调只更新 UI，均不绑定旧窗口的模态状态。
     * 否则新设置窗口会阻塞旧回调，直至新窗口关闭才释放互斥。
     */
    private void deliverUiThenRelease(Runnable uiWork) {
        ApplicationManager.getApplication().invokeLater(() -> {
            try {
                uiWork.run();
            } finally {
                CURRENT_OPERATION.getAndSet(null).complete(null);
            }
        }, ModalityState.any());
    }

    private void showNotification(Project project, String content, NotificationType type) {
        if (project != null && project.isDisposed()) return;
        Notifier.notify(project, "Index Management", content, type);
    }
}