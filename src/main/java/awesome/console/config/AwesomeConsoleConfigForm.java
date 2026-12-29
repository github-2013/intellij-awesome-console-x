package awesome.console.config;

import awesome.console.AwesomeLinkFilter;
import awesome.console.util.ExceptionHandling;
import awesome.console.util.HyperlinkUtils;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.ModalityState;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.project.ProjectManager;
import com.intellij.openapi.ui.Messages;
import com.intellij.ui.ColorPanel;
import com.intellij.ui.Gray;
import com.intellij.ui.JBColor;

import java.awt.*;
import java.util.*;
import java.util.stream.Stream;
import javax.swing.*;
import javax.swing.text.JTextComponent;
import java.awt.event.ActionListener;
import java.awt.event.KeyEvent;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

@SuppressWarnings("SameParameterValue")
public class AwesomeConsoleConfigForm implements AwesomeConsoleDefaults {
    private static final Logger logger = Logger.getInstance(AwesomeConsoleConfigForm.class);

    public JPanel mainPanel;
    public JCheckBox limitLineMatchingByCheckBox;
    public JSpinner maxLengthSpinner;
    public JCheckBox matchLinesLongerThanCheckBox;
    public JCheckBox searchForURLsCheckBox;
    public JCheckBox searchForFilesCheckBox;
    public JCheckBox searchForClassesCheckBox;
    public JCheckBox resolvePackageRootsCheckBox;
	public JCheckBox limitResultCheckBox;
	public JSpinner limitResultSpinner;
	public JCheckBox ignorePatternCheckBox;
    public JTextField ignorePatternTextField;
    public JCheckBox fixChooseTargetFileCheckBox;
    public JCheckBox fileTypesCheckBox;
    public JTextField fileTypesTextField;
    public JCheckBox resolveSymlinkCheckBox;
    public JCheckBox preserveAnsiColorsCheckBox;
    public JCheckBox showNotificationsCheckBox;
    public JCheckBox underlineOnlyCheckBox;
    public JLabel hyperlinkColorLabel;
    public JRadioButton hyperlinkColorSchemeRadioButton;
    public JRadioButton hyperlinkColorCustomRadioButton;
    public ColorPanel hyperlinkColorChooser;
    public JLabel hyperlinkColorHintLabel;
    // 跟随配色方案时色板显示方案颜色，用户上次选的自定义色暂存在这里
    private Color customHyperlinkColor = DEFAULT_HYPERLINK_COLOR;
    // 色板当前显示的是否为自定义色（而非配色方案颜色）
    private boolean isChooserShowingCustomColor;

    // 索引管理相关字段
    public JLabel indexStatusLabel;
    public JProgressBar indexProgressBar;
    public JLabel indexProgressLegendLabel;
    public JButton rebuildIndexButton;
    public JButton clearIndexButton;

    private Map<JCheckBox, Set<JComponent>> bindMap;
    private Map<JComponent, Set<JCheckBox>> bindMap2;

    // 索引管理服务
    private final IndexManagementService indexManagementService;
    // 自定义双色进度条UI
    private DualColorProgressBarUI dualColorProgressBarUI;
    // 表单是否已销毁，用于忽略过期的异步状态刷新
    private volatile boolean disposed;
    // 只有 EDT 切换代次。后台查询、进度回调和下一批重建通知都必须带回原代次。
    private final AtomicLong indexUiGeneration = new AtomicLong();
    private Consumer<AwesomeLinkFilter.ReloadProgress> buildingProgressListener;
    private Project buildingProgressProject;
    private CompletableFuture<Void> operationFinished;
    private CompletableFuture<Void> nextReload;
    private boolean manualOperationInProgress;

    private static final String ACTION_BUILDING = "Building file index";
    private static final String ACTION_REBUILDING = "Rebuilding index";

    public AwesomeConsoleConfigForm() {
        this(new IndexManagementService());
    }

    public AwesomeConsoleConfigForm(@NotNull IndexManagementService indexManagementService) {
        this.indexManagementService = indexManagementService;
    }

    private void createUIComponents() {
        bindMap = new HashMap<>();
        bindMap2 = new HashMap<>();
        setupLineLimit();
        setupSplitLineIntoChunk();
        setupMatchURLs();
        setupMatchFiles();
        setupIgnorePattern();
        setupFixChooseTargetFileCheckBox();
        setupFileTypes();
        setupResolveSymlink();
        setupPreserveAnsiColors();
        setupShowNotifications();
        setupUnderlineOnly();
        setupHyperlinkColor();
        setupIndexManagement();
    }

    private void setupRestore(@NotNull JComponent component, ActionListener listener) {
        final JPopupMenu popup = new JPopupMenu("Defaults");
        final JMenuItem item = popup.add("Restore defaults");
        item.setMnemonic(KeyEvent.VK_R);
        item.addActionListener(listener);
        component.setComponentPopupMenu(popup);
    }

    private void setupRestoreCheckBox(@NotNull JCheckBox checkBox, boolean defaultSelected) {
        setupRestore(checkBox, e -> setupCheckBox(checkBox, defaultSelected));
    }

    private void setupRestoreText(@NotNull JTextComponent textComponent, String defaultText) {
        setupRestore(textComponent, e -> textComponent.setText(defaultText));
    }

    private void bindCheckBoxAndComponents(@NotNull JCheckBox checkBox, @NotNull JComponent... components) {
        if (components.length > 0) {
            Stream.of(components).forEach(it -> bind(checkBox, it));
        }
    }

    private void bindComponentToCheckBoxes(@NotNull JComponent component, @NotNull JCheckBox... checkBoxes) {
        if (checkBoxes.length > 0) {
            Stream.of(checkBoxes).forEach(it -> bind(it, component));
        }
    }

    private void bind(@NotNull JCheckBox checkBox, @NotNull JComponent component) {
        getBindings(checkBox).add(component);
        getBindings(component).add(checkBox);
    }

    private Set<JComponent> getBindings(@NotNull JCheckBox checkBox) {
        return bindMap.computeIfAbsent(checkBox, __ -> new HashSet<>());
    }

    private Set<JCheckBox> getBindings(@NotNull JComponent component) {
        return bindMap2.computeIfAbsent(component, __ -> new HashSet<>());
    }

    private void onCheckBoxChange(@NotNull JCheckBox checkBox) {
        getBindings(checkBox).forEach(component -> {
            final boolean enabled = getBindings(component).stream().allMatch(JCheckBox::isSelected);
            setComponentEnabled(component, enabled);
        });
    }

    private void setComponentEnabled(@NotNull JComponent component, boolean enabled) {
        component.setEnabled(enabled);
        if (component instanceof JTextComponent) {
            ((JTextComponent) component).setEditable(enabled);
        }
    }

    private void setupCheckBoxAndText(@NotNull JCheckBox checkBox, boolean selected, @NotNull JTextComponent textComponent, String text) {
        setupCheckBox(checkBox, selected);
        textComponent.setText(text);
    }

    private void setupCheckBox(@NotNull JCheckBox checkBox, boolean selected) {
        checkBox.setSelected(selected);
        onCheckBoxChange(checkBox);
    }

    private JCheckBox initCheckBox(boolean defaultSelected) {
        final JCheckBox checkBox = new JCheckBox();
        checkBox.addActionListener(e -> onCheckBoxChange(checkBox));
        setupRestoreCheckBox(checkBox, defaultSelected);
        return checkBox;
    }

    private JTextField initTextField(String defaultText) {
        final JTextField textField = new JTextField();
        setupRestoreText(textField, defaultText);
        return textField;
    }

    private JSpinner initSpinner(int defaultValue) {
        final JSpinner spinner = new JSpinner();
        setupRestore(spinner, e -> spinner.setValue(defaultValue));
        return spinner;
    }

    private void setupLineLimit() {
        limitLineMatchingByCheckBox = new JCheckBox("limitLineMatchingByCheckBox");
        limitLineMatchingByCheckBox.setToolTipText("Limit the maximum length of lines to be matched. Useful for performance optimization with very long lines.");
        limitLineMatchingByCheckBox.addActionListener(e -> {
            final boolean selected = limitLineMatchingByCheckBox.isSelected();
            maxLengthSpinner.setEnabled(selected);
            matchLinesLongerThanCheckBox.setEnabled(selected);
        });

        maxLengthSpinner = initSpinner(DEFAULT_LINE_MAX_LENGTH);
        maxLengthSpinner.setModel(new SpinnerNumberModel(DEFAULT_LINE_MAX_LENGTH, 1, Integer.MAX_VALUE, 10));
        maxLengthSpinner.setToolTipText("Maximum number of characters per line to process. Lines exceeding this limit will be handled based on the 'Match lines longer than the limit' setting.");

        JPopupMenu popup = new JPopupMenu("Defaults");
        maxLengthSpinner.setComponentPopupMenu(popup);

        final JMenuItem itm = popup.add("Restore defaults");
        itm.setMnemonic(KeyEvent.VK_R);
        itm.addActionListener(e -> {
            maxLengthSpinner.setValue(DEFAULT_LINE_MAX_LENGTH);
            maxLengthSpinner.setEnabled(true);
            limitLineMatchingByCheckBox.setSelected(DEFAULT_LIMIT_LINE_LENGTH);
            matchLinesLongerThanCheckBox.setEnabled(true);
        });
    }

    private void setupSplitLineIntoChunk() {
        matchLinesLongerThanCheckBox = new JCheckBox("matchLinesLongerThanCheckBox");
        matchLinesLongerThanCheckBox.setToolTipText("Check this to keep on matching the text of a line longer than the defined limit. Keep in mind: The text will be matched chunk by chunk, so it might miss some links.");
        JPopupMenu popup = new JPopupMenu("Defaults");
        matchLinesLongerThanCheckBox.setComponentPopupMenu(popup);

        final JMenuItem itm = popup.add("Restore defaults");
        itm.setMnemonic(KeyEvent.VK_R);
        itm.addActionListener(e -> matchLinesLongerThanCheckBox.setSelected(DEFAULT_SPLIT_ON_LIMIT));
    }

    private void setupMatchURLs() {
        searchForURLsCheckBox = initCheckBox(DEFAULT_SEARCH_URLS);
        searchForURLsCheckBox.setToolTipText("Uncheck if you do not want URLs parsed from the console.");
    }

    private void setupMatchFiles() {
        searchForFilesCheckBox = initCheckBox(DEFAULT_SEARCH_FILES);
        searchForFilesCheckBox.setToolTipText("Uncheck if you do not want file paths parsed from the console.");
        searchForClassesCheckBox = initCheckBox(DEFAULT_SEARCH_CLASSES);
        searchForClassesCheckBox.setToolTipText("Uncheck if you do not want classes parsed from the console.");
        resolvePackageRootsCheckBox = initCheckBox(DEFAULT_RESOLVE_PACKAGE_ROOTS);
        resolvePackageRootsCheckBox.setToolTipText("Resolve relative paths from every directory that contains a package.json. Paths under the project root take priority, and excluded dirs are skipped. Directories inside node_modules are never treated as package roots, and a package.json excluded by Ignore matches does not count.");

        limitResultCheckBox = initCheckBox(DEFAULT_USE_RESULT_LIMIT);
		limitResultCheckBox.setToolTipText("Limit the maximum number of search results to improve performance when multiple files match.");
		limitResultSpinner = initSpinner(DEFAULT_RESULT_LIMIT);
		limitResultSpinner.setModel(new SpinnerNumberModel(DEFAULT_RESULT_LIMIT, DEFAULT_MIN_RESULT_LIMIT, Integer.MAX_VALUE, 10));
		limitResultSpinner.setToolTipText("Maximum number of matching files to return for each hyperlink. With 1, a reference that matches several files is not linked.");

		bindCheckBoxAndComponents(searchForFilesCheckBox, searchForClassesCheckBox, resolvePackageRootsCheckBox,
				limitResultCheckBox);
		bindComponentToCheckBoxes(limitResultSpinner, searchForFilesCheckBox, limitResultCheckBox);
    }

	public void initMatchFiles(boolean enableFiles, boolean enableClasses, boolean enablePackageRoots) {
		setupCheckBox(searchForFilesCheckBox, enableFiles);
		setupCheckBox(searchForClassesCheckBox, enableClasses);
		setupCheckBox(resolvePackageRootsCheckBox, enablePackageRoots);
	}

    public void initLimitResult(boolean enabled, int value) {
        setupCheckBox(limitResultCheckBox, enabled);
        limitResultSpinner.setValue(value);
    }

    private void setupIgnorePattern() {
        ignorePatternCheckBox = initCheckBox(DEFAULT_USE_IGNORE_PATTERN);
        ignorePatternCheckBox.setToolTipText("Use regex pattern to ignore specific file paths or URLs from being matched.");
        ignorePatternTextField = initTextField(DEFAULT_IGNORE_PATTERN_TEXT);
        ignorePatternTextField.setToolTipText("Regular expression pattern. Matches will be excluded from hyperlinks. Example: ^(node_modules|build|dist)/");
        bindCheckBoxAndComponents(ignorePatternCheckBox, ignorePatternTextField);
    }

    public void initIgnorePattern(boolean useIgnorePattern, String text) {
        setupCheckBoxAndText(ignorePatternCheckBox, useIgnorePattern, ignorePatternTextField, text);
    }

    private void setupFixChooseTargetFileCheckBox() {
        fixChooseTargetFileCheckBox = initCheckBox(DEFAULT_FIX_CHOOSE_TARGET_FILE);
        fixChooseTargetFileCheckBox.setToolTipText("Uncheck if this fix is not compatible with your newer version of IDE.");
    }

    private void setupFileTypes() {
        fileTypesCheckBox = initCheckBox(DEFAULT_USE_FILE_TYPES);
        fileTypesCheckBox.setToolTipText("Fix some files still open in external programs, uncheck if you don't need it.");
        fileTypesTextField = initTextField(DEFAULT_FILE_TYPES);
        fileTypesTextField.setToolTipText("Comma-separated list of file extensions that should be treated as non-text files. Example: png,jpg,gif,pdf");
        bindCheckBoxAndComponents(fileTypesCheckBox, fileTypesTextField);
    }

    public void initFileTypes(boolean enabled, String text) {
        setupCheckBoxAndText(fileTypesCheckBox, enabled, fileTypesTextField, text);
    }

    private void setupResolveSymlink() {
        resolveSymlinkCheckBox = initCheckBox(DEFAULT_RESOLVE_SYMLINK);
        resolveSymlinkCheckBox.setToolTipText("Check this to resolve symlinks. (experimental)");
    }

    private void setupPreserveAnsiColors() {
        preserveAnsiColorsCheckBox = initCheckBox(DEFAULT_PRESERVE_ANSI_COLORS);
        preserveAnsiColorsCheckBox.setToolTipText("Preserve ANSI color codes and formatting in console output. Useful for modern shell prompts (oh-my-posh, starship).");
    }

    private void setupShowNotifications() {
        showNotificationsCheckBox = initCheckBox(DEFAULT_SHOW_NOTIFICATIONS);
        showNotificationsCheckBox.setToolTipText("Uncheck to disable all plugin notifications.");
    }

    private void setupUnderlineOnly() {
        underlineOnlyCheckBox = initCheckBox(DEFAULT_UNDERLINE_ONLY);
        underlineOnlyCheckBox.setToolTipText("When enabled, hyperlinks will only show underline without changing text color.");
    }

    /**
     * 超链接颜色：跟随配色方案或自定义。跟随方案时色板只读并显示方案里的实际颜色，
     * 自定义时色板可编辑；两种模式来回切换会保留上次选的自定义色。
     */
    private void setupHyperlinkColor() {
        hyperlinkColorLabel = new JLabel();
        hyperlinkColorLabel.setToolTipText("Color of hyperlinks in the Run/Debug console and the new terminal (the classic terminal ignores link styles).");
        hyperlinkColorSchemeRadioButton = new JRadioButton();
        hyperlinkColorSchemeRadioButton.setToolTipText("Follow the hyperlink color of the current IDE color scheme (Editor | Color Scheme | General | Hyperlinks). The swatch shows that color.");
        hyperlinkColorCustomRadioButton = new JRadioButton();
        hyperlinkColorCustomRadioButton.setToolTipText("Use the color picked in the swatch. With Underline only, this color is used for the underline and the text color stays unchanged.");
        ButtonGroup hyperlinkColorModeGroup = new ButtonGroup();
        hyperlinkColorModeGroup.add(hyperlinkColorSchemeRadioButton);
        hyperlinkColorModeGroup.add(hyperlinkColorCustomRadioButton);
        hyperlinkColorSchemeRadioButton.addActionListener(e -> syncHyperlinkColorChooser());
        hyperlinkColorCustomRadioButton.addActionListener(e -> syncHyperlinkColorChooser());

        hyperlinkColorChooser = new WhiteTextColorPanel();
        // ColorPanel 内部文本框铺满整个组件，需继承父组件的右键菜单才能 Restore defaults
        applyToColorChooserChildren(child -> child.setInheritsPopupMenu(true));
        // 恢复默认只改表单，需 Apply 才写回 storage
        ActionListener restoreDefaults = e -> initHyperlinkColor(DEFAULT_USE_CUSTOM_HYPERLINK_COLOR, DEFAULT_HYPERLINK_COLOR);
        setupRestore(hyperlinkColorSchemeRadioButton, restoreDefaults);
        setupRestore(hyperlinkColorCustomRadioButton, restoreDefaults);
        setupRestore(hyperlinkColorChooser, restoreDefaults);

        hyperlinkColorHintLabel = new JLabel("* Applies to new console output after Apply");
        Font currentFont = hyperlinkColorHintLabel.getFont();
        hyperlinkColorHintLabel.setFont(currentFont.deriveFont(currentFont.getSize() - 2.0f));
        hyperlinkColorHintLabel.setForeground(JBColor.GRAY);

        initHyperlinkColor(DEFAULT_USE_CUSTOM_HYPERLINK_COLOR, DEFAULT_HYPERLINK_COLOR);
    }

    /**
     * 按单选按钮刷新色板：从自定义切到方案时暂存色板上的自定义色，切回时还原。
     */
    private void syncHyperlinkColorChooser() {
        boolean useCustom = hyperlinkColorCustomRadioButton.isSelected();
        if (useCustom != isChooserShowingCustomColor) {
            if (useCustom) {
                hyperlinkColorChooser.setSelectedColor(customHyperlinkColor);
            } else {
                Color pickedColor = hyperlinkColorChooser.getSelectedColor();
                customHyperlinkColor = pickedColor == null ? DEFAULT_HYPERLINK_COLOR : pickedColor;
            }
            isChooserShowingCustomColor = useCustom;
        }
        hyperlinkColorChooser.setEditable(useCustom);
        if (!useCustom) {
            hyperlinkColorChooser.setSelectedColor(HyperlinkUtils.extractHyperlinkColorFromColorScheme());
            // 只读时 setEditable / setSelectedColor 都会清空内部文本框的提示，必须最后设置
            applyToColorChooserChildren(child -> child.setToolTipText(
                    "Hyperlink color of the current color scheme. Select Custom to pick a color."));
        }
    }

    /**
     * ColorPanel 的提示和右键菜单都取自内部文本框，只能逐个设置其子组件。
     *
     * @param action 对每个子组件执行的操作
     */
    private void applyToColorChooserChildren(@NotNull Consumer<JComponent> action) {
        for (Component child : hyperlinkColorChooser.getComponents()) {
            if (child instanceof JComponent component) {
                action.accept(component);
            }
        }
    }

    /**
     * 色板文字固定为白色的 ColorPanel。
     * <p>
     * 平台 ColorPanel 按色板亮度算出一个灰色作为文字色（只读时用 disabledTextColor），
     * 在中等亮度的色板上几乎看不清。父类每次刷新色板都会重算文字色，
     * 所以在所有触发刷新的公开方法之后统一改回白色。
     */
    private static final class WhiteTextColorPanel extends ColorPanel {
        // 色板背景是所选颜色本身，与 IDE 主题无关，文字色不需要随主题切换
        private static final Color SWATCH_TEXT_COLOR = Gray._255;

        @Override
        public void setSelectedColor(@Nullable Color color) {
            super.setSelectedColor(color);
            applyWhiteTextColor();
        }

        @Override
        public void setEditable(boolean editable) {
            super.setEditable(editable);
            applyWhiteTextColor();
        }

        @Override
        public void setEnabled(boolean enabled) {
            super.setEnabled(enabled);
            applyWhiteTextColor();
        }

        private void applyWhiteTextColor() {
            for (Component child : getComponents()) {
                if (child instanceof JTextComponent textComponent) {
                    textComponent.setForeground(SWATCH_TEXT_COLOR);
                    textComponent.setDisabledTextColor(SWATCH_TEXT_COLOR);
                }
            }
        }
    }

    /**
     * 用已保存的配置回填颜色模式和色板。
     *
     * @param useCustom 是否使用自定义颜色
     * @param customColor 已保存的自定义颜色
     */
    public void initHyperlinkColor(boolean useCustom, @NotNull Color customColor) {
        customHyperlinkColor = customColor;
        // 标记色板未显示自定义色，交由 sync 统一写色板，且不会把旧色板值暂存回来
        isChooserShowingCustomColor = false;
        (useCustom ? hyperlinkColorCustomRadioButton : hyperlinkColorSchemeRadioButton).setSelected(true);
        syncHyperlinkColorChooser();
    }

    /**
     * @return 是否选中了自定义颜色
     */
    public boolean isCustomHyperlinkColorSelected() {
        return hyperlinkColorCustomRadioButton.isSelected();
    }

    /**
     * 解析表单里的自定义颜色：自定义模式取色板，跟随方案时取暂存值。
     *
     * @return 自定义颜色，色板被清空时为 null
     */
    @Nullable
    public Color resolveCustomHyperlinkColor() {
        return isChooserShowingCustomColor ? hyperlinkColorChooser.getSelectedColor() : customHyperlinkColor;
    }

    /**
     * 设置索引管理组件
     */
    private void setupIndexManagement() {
        indexStatusLabel = new JLabel("Index Status: Not initialized");
        indexStatusLabel.setForeground(JBColor.GRAY);
        indexStatusLabel.setToolTipText("Displays the current state of the file index including total files, filename cache size, and basename cache size.");

        indexProgressBar = new JProgressBar(0, 100);
        indexProgressBar.setStringPainted(false);
        indexProgressBar.setIndeterminate(false);
        indexProgressBar.setVisible(true);
        indexProgressBar.setValue(0);

        indexProgressLegendLabel = new JLabel("0%");
        indexProgressLegendLabel.setForeground(JBColor.GRAY);
        indexProgressLegendLabel.setToolTipText("Matched and ignored file counts as a share of scanned files.");

        // 应用自定义双色进度条UI
        dualColorProgressBarUI = new DualColorProgressBarUI();
        indexProgressBar.setUI(dualColorProgressBarUI);

        rebuildIndexButton = new JButton("Rebuild");
        rebuildIndexButton.setToolTipText("Rebuild the file index by scanning all project files. This may take a while for large projects.");
        rebuildIndexButton.addActionListener(e -> rebuildIndex());

        clearIndexButton = new JButton("Clear");
        clearIndexButton.setToolTipText("Clear the file index and discard pending updates.");
        clearIndexButton.addActionListener(e -> clearIndex());
    }

    /**
     * 获取当前活动项目
     */
    private Project getCurrentProject() {
        for (Project project : ProjectManager.getInstance().getOpenProjects()) {
            if (!project.isDisposed()) return project;
        }
        return null;
    }

    /**
     * 更新索引状态显示
     * <p>
     * 文件缓存在后台异步构建。打开设置页时若直接读取，会在首次构建完成前
     * 得到全 0 统计。构建未完成时先显示 Building，并通过实时进度监听更新进度条，
     * 再在 {@link IndexManagementService#whenCacheReady(Project)} 完成后刷新最终统计。
     */
    public void updateIndexStatus() {
        // 本页手动操作由服务回调收尾，Apply 等刷新不能抢先覆盖它的结果。
        if (disposed || manualOperationInProgress) {
            return;
        }
        Project project = getCurrentProject();
        if (project == null) {
            nextIndexUiGeneration();
            indexStatusLabel.setText("Index Status: No project opened");
            indexStatusLabel.setToolTipText(null);
            indexStatusLabel.setForeground(JBColor.GRAY);
            updateProgressBarFromStats(null);
            restoreIndexButtonsIdle();
            rebuildIndexButton.setEnabled(false);
            clearIndexButton.setEnabled(false);
            return;
        }
        refreshIndexStatusFromService(project);
    }

    private long nextIndexUiGeneration() {
        long generation = indexUiGeneration.incrementAndGet();
        if (nextReload != null) {
            nextReload.cancel(false);
            nextReload = null;
        }
        if (buildingProgressListener != null) {
            indexManagementService.removeReloadProgressListener(buildingProgressProject, buildingProgressListener);
            buildingProgressListener = null;
            buildingProgressProject = null;
        }
        return generation;
    }

    private void postIndexUi(long generation, Runnable update) {
        ApplicationManager.getApplication().invokeLater(() -> {
            if (!disposed && generation == indexUiGeneration.get()) {
                update.run();
            }
        }, ModalityState.any());
    }

    private void refreshIndexStatusFromService(Project project) {
        refreshIndexStatusFromService(project, true);
    }

    private void refreshIndexStatusFromService(Project project, boolean showProgress) {
        long generation = nextIndexUiGeneration();
        // 查询可能在返回 Future 前就被平台取消，禁用按钮时必须已经有独立的恢复路径。
        if (indexManagementService.isOperationInProgress()) waitForOtherOperation();
        ApplicationManager.getApplication().executeOnPooledThread(() -> {
            try {
                // 查询前记录批次，才能识别取得旧结果后、EDT 回写前已经完成的新一批。
                long revision = indexManagementService.getReloadRevision(project);
                CompletableFuture<Void> ready = indexManagementService.whenCacheReady(project);
                if (showProgress && (!ready.isDone() || revision != indexManagementService.getReloadRevision(project))) {
                    String action = indexManagementService.isCacheBuilding(project) ? ACTION_BUILDING : ACTION_REBUILDING;
                    postIndexUi(generation, () -> {
                        showIndexingStartUI(project.getName(), action);
                        if (ready.isDone()) return;
                        buildingProgressProject = project;
                        buildingProgressListener = createProgressListener(project, action, generation);
                        indexManagementService.addReloadProgressListener(project, buildingProgressListener);
                    });
                }
                // 即使完成 Future 的是 EDT，也只能在后台遍历缓存统计文件数。
                ready.whenCompleteAsync((ignored, error) -> {
                    if (disposed || generation != indexUiGeneration.get()) return;
                    if (error instanceof Exception exception) {
                        ExceptionHandling.rethrowIfExceptionMustNotBeLogged(exception);
                    }
                    try {
                        boolean readStats = error == null && revision == indexManagementService.getReloadRevision(project);
                        AwesomeLinkFilter.IndexStatistics stats = readStats ? indexManagementService.getIndexStatistics(project) : null;
                        postIndexUi(generation, () -> {
                            if (project.isDisposed() || error instanceof CancellationException
                                    || revision != indexManagementService.getReloadRevision(project)
                                    || indexManagementService.isReloadScheduledOrRunning(project)) {
                                // 取消不改变 Filter 保存的终态，过期的成功和失败也不能直接回显。
                                updateIndexStatus();
                            } else {
                                finishIndexStatus(project, revision, stats, error);
                            }
                        });
                    } catch (Exception e) {
                        ExceptionHandling.rethrowIfExceptionMustNotBeLogged(e);
                        reportStatusQueryFailure(project, generation, e);
                    }
                }, ApplicationManager.getApplication()::executeOnPooledThread);
            } catch (Exception e) {
                ExceptionHandling.rethrowIfExceptionMustNotBeLogged(e);
                reportStatusQueryFailure(project, generation, e);
            }
        });
    }

    private void reportStatusQueryFailure(Project project, long generation, Exception e) {
        ExceptionHandling.logIndexingFailure(logger, "Failed to update index status: " + e.getMessage(), e);
        postIndexUi(generation, () -> finishIndexStatus(project, indexManagementService.getReloadRevision(project), null, e));
    }

    /** 互斥在 EDT 释放。跨查询只等这一次，释放后立即换代，防止旧统计覆盖新查询。 */
    private void waitForOtherOperation() {
        applyIndexButtonsBusy();
        if (operationFinished != null) return;
        operationFinished = indexManagementService.whenOperationFinished();
        operationFinished.thenRun(() -> {
            operationFinished = null;
            updateIndexStatus();
        });
    }

    private void watchNextReload(Project project, long revision) {
        long generation = indexUiGeneration.get();
        nextReload = indexManagementService.whenNextReload(project, revision);
        nextReload.thenRun(() -> postIndexUi(generation, this::updateIndexStatus));
    }

    private void finishIndexStatus(Project project, long revision, AwesomeLinkFilter.IndexStatistics stats, Throwable error) {
        nextIndexUiGeneration();
        if (error != null) {
            showIndexErrorUI(project, error.getMessage());
        } else if (stats != null) {
            updateIndexStatusUI(project.getName(), stats);
        } else {
            indexStatusLabel.setText("Index Status: Service not available");
            indexStatusLabel.setForeground(JBColor.RED);
            rebuildIndexButton.setEnabled(false);
            clearIndexButton.setEnabled(false);
        }
        if (indexManagementService.isOperationInProgress()) {
            waitForOtherOperation();
        } else if (stats != null || error != null) {
            watchNextReload(project, revision);
            restoreIndexButtonsIdle();
        }
    }

    private void restoreIndexButtonsIdle() {
        if (rebuildIndexButton != null) {
            rebuildIndexButton.setEnabled(true);
            rebuildIndexButton.setText("Rebuild");
        }
        if (clearIndexButton != null) {
            clearIndexButton.setEnabled(true);
            clearIndexButton.setText("Clear");
        }
    }

    private void applyIndexButtonsBusy() {
        if (rebuildIndexButton != null) {
            rebuildIndexButton.setEnabled(false);
            rebuildIndexButton.setText("Rebuilding...");
        }
        if (clearIndexButton != null) {
            clearIndexButton.setEnabled(false);
        }
    }

    /**
     * 自动初始化与手动 Rebuild 共用的开始态
     */
    private void showIndexingStartUI(String projectName, String action) {
        String text = String.format("Index Status [%s]: %s...", projectName, action);
        indexStatusLabel.setText(text);
        indexStatusLabel.setToolTipText(text);
        indexStatusLabel.setForeground(new JBColor(new Color(33, 150, 243), new Color(100, 181, 246)));
        indexProgressBar.setIndeterminate(true);
        indexProgressBar.setValue(0);
        setProgressLegend("Indexing...");
        if (dualColorProgressBarUI != null) {
            dualColorProgressBarUI.updatePercentages(0, 0);
        }
        applyIndexButtonsBusy();
    }

    /** 每个监听器独立合并高频进度，已注销监听的在途回调不能写入新一轮。 */
    private Consumer<AwesomeLinkFilter.ReloadProgress> createProgressListener(Project project, String action, long generation) {
        AtomicReference<AwesomeLinkFilter.ReloadProgress> pending = new AtomicReference<>();
        return progress -> {
            if (pending.getAndSet(progress) == null) {
                postIndexUi(generation, () -> applyIndexingProgressUI(project.getName(), action, pending.getAndSet(null)));
            }
        };
    }

    /**
     * 用正在构建的临时缓存进度更新状态文本和进度条（自动加载与手动 Rebuild 共用）
     */
    private void applyIndexingProgressUI(String projectName, String action, AwesomeLinkFilter.ReloadProgress progress) {
        int processed = progress.getProcessedCount();
        indexProgressBar.setIndeterminate(true);

        String statusText = String.format("Index Status [%s]: %s... %d files processed",
                projectName, action, processed);
        indexStatusLabel.setText(statusText);
        indexStatusLabel.setToolTipText(statusText);
        indexStatusLabel.setForeground(new JBColor(new Color(33, 150, 243), new Color(100, 181, 246)));

        if (processed <= 0) {
            setProgressLegend("Indexing...");
        } else if (progress.getIgnoredCount() > 0) {
            setProgressLegend(String.format("Matched %d / Ignored %d",
                    progress.getIndexedCount(), progress.getIgnoredCount()));
        } else {
            setProgressLegend(processed + " files");
        }
        if (dualColorProgressBarUI != null) {
            dualColorProgressBarUI.updatePercentages(0, 0);
        }
    }

    /**
     * 失败是一等状态：红字 + 完整 message。上一份缓存仍可用时旁注 Stale，禁止绿 Ready。
     */
    private void showIndexErrorUI(Project project, String error) {
        String message = (error == null || error.isBlank()) ? "unknown error" : error;
        boolean stale = project != null && indexManagementService.isCacheInitialized(project);
        String text = "Index Status: Error - " + message;
        if (stale) {
            text += " (Stale, still using previous index)";
        }
        indexStatusLabel.setText(text);
        indexStatusLabel.setToolTipText(message);
        indexStatusLabel.setForeground(JBColor.RED);
        indexProgressBar.setIndeterminate(false);
        indexProgressBar.setValue(0);
        setProgressLegend("Error");
        if (dualColorProgressBarUI != null) {
            dualColorProgressBarUI.updatePercentages(0, 0);
        }
    }

    /**
     * Last rebuild 等诊断信息放到 tooltip，避免单行 JLabel 把 Settings 对话框撑宽。
     */
    private String buildIndexStatusToolTip(String statusText, AwesomeLinkFilter.IndexStatistics stats) {
        if (stats.getLastRebuildTime() <= 0) {
            return statusText;
        }
        StringBuilder tooltip = new StringBuilder(statusText);
        long elapsed = System.currentTimeMillis() - stats.getLastRebuildTime();
        tooltip.append(String.format(" - Last rebuild: %s ago", indexManagementService.formatDuration(elapsed)));
        if (stats.getLastRebuildDuration() > 0) {
            tooltip.append(String.format(" (took %s)", indexManagementService.formatDuration(stats.getLastRebuildDuration())));
        }
        return tooltip.toString();
    }

    /**
     * 更新索引状态 UI
     */
    private void updateIndexStatusUI(String projectName, AwesomeLinkFilter.IndexStatistics stats) {
        StringBuilder sb = new StringBuilder();
        sb.append(String.format("Index Status [%s]: %d files indexed (%d filenames, %d basenames)",
                projectName, stats.getTotalCachedFiles(), stats.getFileCacheSize(), stats.getFileBaseCacheSize()));

        String statusText = sb.toString();
        indexStatusLabel.setText(statusText);
        indexStatusLabel.setToolTipText(buildIndexStatusToolTip(statusText, stats));
        indexStatusLabel.setForeground(new JBColor(new Color(76, 175, 80), new Color(129, 199, 132)));

        // 更新进度条
        updateProgressBarFromStats(stats);
    }

    /**
     * 重建索引
     */
    private void rebuildIndex() {
        Project project = getCurrentProject();
        if (project == null) {
            return;
        }

        applyIndexButtonsBusy();
        indexManagementService.rebuildIndex(project, mainPanel, new IndexOperationCallback(project));
    }

    /**
     * 清除索引
     */
    private void clearIndex() {
        Project project = getCurrentProject();
        if (project == null) {
            return;
        }

        // 使用 IntelliJ Messages（DialogWrapper）而非 JOptionPane：
        // JOptionPane 走 JVM 默认 Locale 与原生窗口装饰，按钮语言/标题栏主题不会跟随 IDE
        int result = Messages.showYesNoDialog(
                mainPanel,
                "Clear the file index and discard pending updates?\nClick Rebuild afterwards to index the project again.",
                "Confirm Clear",
                Messages.getWarningIcon());
        if (result != Messages.YES) {
            return;
        }

        rebuildIndexButton.setEnabled(false);
        clearIndexButton.setEnabled(false);
        indexManagementService.clearIndex(project, mainPanel, new IndexOperationCallback(project));
    }

    private final class IndexOperationCallback implements IndexManagementService.ProgressCallback {
        private final Project project;
        private long generation = indexUiGeneration.get();
        private volatile Consumer<AwesomeLinkFilter.ReloadProgress> progressListener;

        private IndexOperationCallback(Project project) {
            this.project = project;
        }

        @Override
        public void onStart(String operationType) {
            if (disposed) return;
            // 只有受理后才切换代次，拒绝不能让在途查询失效。
            generation = nextIndexUiGeneration();
            manualOperationInProgress = true;
            if (IndexManagementService.OPERATION_CLEAR.equals(operationType)) {
                rebuildIndexButton.setEnabled(false);
                clearIndexButton.setEnabled(false);
                clearIndexButton.setText("Clearing...");
                indexStatusLabel.setText(String.format("Clearing index [%s]...", project.getName()));
                indexStatusLabel.setForeground(new JBColor(new Color(244, 67, 54), new Color(239, 83, 80)));
            } else {
                showIndexingStartUI(project.getName(), ACTION_REBUILDING);
                progressListener = createProgressListener(project, ACTION_REBUILDING, generation);
            }
        }

        @Override
        public void onRejected(String operationType, String reason) {
            if (disposed || generation != indexUiGeneration.get() || manualOperationInProgress) return;
            if (project.isDisposed() || indexManagementService.isOperationInProgress()
                    || indexManagementService.isReloadScheduledOrRunning(project)) {
                updateIndexStatus();
            } else {
                restoreIndexButtonsIdle();
            }
        }

        @Override
        public void onProgress(AwesomeLinkFilter.ReloadProgress progress) {
            Consumer<AwesomeLinkFilter.ReloadProgress> listener = progressListener;
            if (listener != null) listener.accept(progress);
        }

        private boolean finishOperation() {
            if (disposed || generation != indexUiGeneration.get()) return false;
            manualOperationInProgress = false;
            progressListener = null;
            nextIndexUiGeneration();
            return true;
        }

        @Override
        public void onComplete(String operationType, AwesomeLinkFilter.IndexStatistics stats, long duration) {
            // Clear 回传的是清理前统计，重建结束后也可能已有下一轮。
            refreshAfterOperation();
        }

        @Override
        public void onCancelled(String operationType) {
            refreshAfterOperation();
        }

        @Override
        public void onReloadFailed(String error) {
            // Filter 保留失败，若后续重试已经成功则以最新结果为准。
            refreshAfterOperation();
        }

        private void refreshAfterOperation() {
            if (finishOperation()) {
                // 服务在回调返回后才释放互斥，下一次 EDT 事件再查询。
                postIndexUi(indexUiGeneration.get(), AwesomeConsoleConfigForm.this::updateIndexStatus);
            }
        }

        @Override
        public void onTimeout(String operationType, String error) {
            if (!finishOperation()) return;
            indexStatusLabel.setText("Index Status: " + error + ". Rebuilding in background...");
            indexStatusLabel.setToolTipText(indexStatusLabel.getText());
            setProgressLegend("Rebuilding...");
            // 超时只结束同步等待。保留超时提示，直到后台重建结束，再读取实际终态。
            postIndexUi(indexUiGeneration.get(), () -> refreshIndexStatusFromService(project, false));
        }

        @Override
        public void onError(String operationType, String error) {
            if (!finishOperation()) return;
            // 普通服务错误可能发生在重建之前，不能用已有缓存的成功状态覆盖它。
            showIndexErrorUI(project, error);
            watchNextReload(project, indexManagementService.getReloadRevision(project));
            if (!indexManagementService.isReloadScheduledOrRunning(project)) {
                restoreIndexButtonsIdle();
            } else {
                // 另有重建在途，只等它结束再恢复按钮；不能把它的结果当成本次操作的结果。
                long current = indexUiGeneration.get();
                indexManagementService.whenCacheReady(project).whenComplete((ignored, failure) ->
                        postIndexUi(current, AwesomeConsoleConfigForm.this::restoreIndexButtonsIdle));
            }
        }
    }

    /**
     * 根据索引统计信息更新进度条与右侧图例。条只表示构成比；数量和占比写在图例上。
     */
    private void updateProgressBarFromStats(AwesomeLinkFilter.IndexStatistics stats) {
        indexProgressBar.setIndeterminate(false);
        if (stats == null) {
            indexProgressBar.setValue(0);
            setProgressLegend("0%");
            if (dualColorProgressBarUI != null) {
                dualColorProgressBarUI.updatePercentages(0, 0);
            }
            return;
        }

        int scannedFiles = stats.getScannedFiles();
        if (scannedFiles == 0) {
            indexProgressBar.setValue(0);
            setProgressLegend("0%");
            if (dualColorProgressBarUI != null) {
                dualColorProgressBarUI.updatePercentages(0, 0);
            }
        } else {
            indexProgressBar.setValue(100);

            if (stats.hasIgnoreStatistics()) {
                int matchedPercentage = stats.getMatchedPercentage();
                int ignoredPercentage = stats.getIgnoredPercentage();
                setProgressLegend(String.format("Matched %d (%d%%) / Ignored %d (%d%%)",
                        stats.getMatchedFiles(), matchedPercentage,
                        stats.getIgnoredFiles(), ignoredPercentage));
                if (dualColorProgressBarUI != null) {
                    dualColorProgressBarUI.updatePercentages(matchedPercentage, ignoredPercentage);
                }
            } else {
                setProgressLegend("100%");
                if (dualColorProgressBarUI != null) {
                    dualColorProgressBarUI.updatePercentages(100, 0);
                }
            }
        }
    }

    private void setProgressLegend(String text) {
        if (indexProgressLegendLabel != null) {
            indexProgressLegendLabel.setText(text);
        }
    }


    /**
     * 清理资源（由 AwesomeConsoleConfig.disposeUIResources() 调用）
     * <p>
     * 摘除本表单的订阅并作废已投递的回调，不中断后台索引操作。
     */
    public void dispose() {
        disposed = true;
        // 仅取消本表单的副本，不影响其他窗口的操作和完成信号。
        if (operationFinished != null) operationFinished.cancel(false);
        nextIndexUiGeneration();
    }
}
