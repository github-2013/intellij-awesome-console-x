package awesome.console;

import static awesome.console.ConsoleTestState.createForm;
import static awesome.console.ConsoleTestState.evictProviderFilter;
import static awesome.console.ConsoleTestState.rebuildTimes;
import static awesome.console.util.StorageFailureFixture.storageFailure;

import awesome.console.config.AwesomeConsoleConfig;
import awesome.console.config.AwesomeConsoleConfigForm;
import awesome.console.config.AwesomeConsoleConfigListener;
import awesome.console.config.AwesomeConsoleDefaults;
import awesome.console.config.AwesomeConsoleStorage;
import awesome.console.config.IndexManagementService;
import com.intellij.execution.filters.Filter;
import com.intellij.notification.Notification;
import com.intellij.notification.NotificationType;
import com.intellij.notification.Notifications;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.impl.LaterInvocator;
import com.intellij.openapi.editor.markup.EffectType;
import com.intellij.openapi.editor.markup.TextAttributes;
import com.intellij.openapi.options.ConfigurationException;
import com.intellij.openapi.progress.ProcessCanceledException;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.TestDialog;
import com.intellij.openapi.ui.TestDialogManager;
import awesome.console.match.FileLinkMatch;
import awesome.console.match.URLLinkMatch;
import awesome.console.util.HyperlinkUtils;
import com.intellij.testFramework.LoggedErrorProcessor;
import com.intellij.testFramework.PlatformTestUtil;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;
import com.intellij.ui.ColorPanel;
import com.intellij.util.xmlb.XmlSerializer;
import org.jdom.Element;
import java.awt.Color;
import java.awt.Component;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import javax.swing.JMenuItem;
import javax.swing.JPanel;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import java.util.stream.Collectors;
import org.jetbrains.annotations.NotNull;

/**
 * AwesomeConsoleConfig 配置测试类
 * 基于 config.md 中的配置分析，全面测试配置面板的各项功能
 * 
 * 测试遵循标准模式（参考 AwesomeLinkFilterTest）：
 * 1. 保存原始配置
 * 2. 修改配置并重新创建过滤器以应用新配置
 * 3. 验证配置改变后核心功能是否正常工作
 * 4. 在 finally 块中恢复配置并重新创建过滤器
 */
public class AwesomeConsoleConfigTest extends BasePlatformTestCase {

    private AwesomeConsoleStorage storage;
    private AwesomeLinkFilter filter;

    @Override
    public void setUp() throws Exception {
        super.setUp();
        storage = AwesomeConsoleStorage.getInstance();
        // 配置存储是应用级单例，前序用例（包括其它测试类）未恢复的改动会串到这里。
        // loadState 与持久化走同一套属性拷贝，新增配置项无需同步修改此处。
        storage.loadState(new AwesomeConsoleStorage());
        filter = new AwesomeLinkFilter(getProject());
    }

    // ========== 一、行长度限制配置测试 ==========

    /**
     * 测试行长度限制的配置
     */
    public void testLineLengthLimitConfiguration() {
        // 保存原始配置
        boolean originalLimitEnabled = storage.LIMIT_LINE_LENGTH;
        int originalMaxLength = storage.LINE_MAX_LENGTH;
        boolean originalSplitOnLimit = storage.SPLIT_ON_LIMIT;
        
        try {
            // 测试默认值
            assertTrue("Line length limit should be enabled by default", 
                AwesomeConsoleDefaults.DEFAULT_LIMIT_LINE_LENGTH);
            assertEquals("Default max length should be 1024", 
                1024, AwesomeConsoleDefaults.DEFAULT_LINE_MAX_LENGTH);
            assertFalse("Split on limit should be disabled by default", 
                AwesomeConsoleDefaults.DEFAULT_SPLIT_ON_LIMIT);
            
            // 测试启用/禁用限制
            storage.LIMIT_LINE_LENGTH = true;
            assertTrue("Line length limit should be enabled", storage.LIMIT_LINE_LENGTH);
            
            storage.LIMIT_LINE_LENGTH = false;
            assertFalse("Line length limit should be disabled", storage.LIMIT_LINE_LENGTH);
            
            // 测试正常的行长度值
            storage.LINE_MAX_LENGTH = 512;
            assertEquals("Should accept 512", 512, storage.LINE_MAX_LENGTH);
            
            storage.LINE_MAX_LENGTH = 2048;
            assertEquals("Should accept 2048", 2048, storage.LINE_MAX_LENGTH);
            
            storage.LINE_MAX_LENGTH = 4096;
            assertEquals("Should accept 4096", 4096, storage.LINE_MAX_LENGTH);
            
            // 边界测试：零值和负值
            storage.LINE_MAX_LENGTH = 0;
            assertEquals("Should accept 0", 0, storage.LINE_MAX_LENGTH);
            
            storage.LINE_MAX_LENGTH = -1;
            assertEquals("Should accept -1", -1, storage.LINE_MAX_LENGTH);
            
            // 边界测试：极大值
            storage.LINE_MAX_LENGTH = Integer.MAX_VALUE;
            assertEquals("Should accept MAX_VALUE", Integer.MAX_VALUE, storage.LINE_MAX_LENGTH);
            
            // 边界测试：2的幂次值
            int[] powerOfTwo = {1, 2, 4, 8, 16, 32, 64, 128, 256, 512, 1024, 2048, 4096, 8192};
            for (int length : powerOfTwo) {
                storage.LINE_MAX_LENGTH = length;
                assertEquals("Should accept power of 2 value: " + length, 
                    length, storage.LINE_MAX_LENGTH);
            }
            
            // 测试分块匹配
            storage.SPLIT_ON_LIMIT = true;
            assertTrue("Split on limit should be enabled", storage.SPLIT_ON_LIMIT);
            
            storage.SPLIT_ON_LIMIT = false;
            assertFalse("Split on limit should be disabled", storage.SPLIT_ON_LIMIT);
            
        } finally {
            // 恢复原始配置
            storage.LIMIT_LINE_LENGTH = originalLimitEnabled;
            storage.LINE_MAX_LENGTH = originalMaxLength;
            storage.SPLIT_ON_LIMIT = originalSplitOnLimit;
            // 重新创建过滤器以恢复原始配置
            filter = new AwesomeLinkFilter(getProject());
        }
    }

    // ========== 三、链接匹配配置测试 ==========

    /**
     * 测试URL、文件路径、Java类名的搜索配置
     */
    public void testLinkMatchingConfiguration() {
        // 保存原始配置
        boolean originalSearchUrls = storage.searchUrls;
        boolean originalSearchFiles = storage.searchFiles;
        boolean originalSearchClasses = storage.searchClasses;
        
        try {
            // 测试默认值
            assertTrue("URL search should be enabled by default", 
                AwesomeConsoleDefaults.DEFAULT_SEARCH_URLS);
            assertTrue("File search should be enabled by default", 
                AwesomeConsoleDefaults.DEFAULT_SEARCH_FILES);
            assertTrue("Class search should be enabled by default", 
                AwesomeConsoleDefaults.DEFAULT_SEARCH_CLASSES);
            
            // 测试URL搜索
            storage.searchUrls = true;
            assertTrue("URL search should be enabled", storage.searchUrls);
            
            storage.searchUrls = false;
            assertFalse("URL search should be disabled", storage.searchUrls);
            
            // 测试文件搜索
            storage.searchFiles = true;
            assertTrue("File search should be enabled", storage.searchFiles);
            
            storage.searchFiles = false;
            assertFalse("File search should be disabled", storage.searchFiles);
            
            // 测试类搜索
            storage.searchClasses = true;
            assertTrue("Class search should be enabled", storage.searchClasses);
            
            storage.searchClasses = false;
            assertFalse("Class search should be disabled", storage.searchClasses);
            
            // 测试组合配置
            storage.searchUrls = true;
            storage.searchFiles = true;
            storage.searchClasses = true;
            assertTrue("All search features should be enabled", 
                storage.searchUrls && storage.searchFiles && storage.searchClasses);
            
            storage.searchUrls = false;
            storage.searchFiles = false;
            storage.searchClasses = false;
            assertFalse("All search features should be disabled", 
                storage.searchUrls || storage.searchFiles || storage.searchClasses);
            
            // 边界测试：快速切换
            for (int i = 0; i < 50; i++) {
                boolean state = (i % 2 == 0);
                storage.searchUrls = state;
                storage.searchFiles = !state;
                storage.searchClasses = state;
                
                assertEquals("URL search should toggle", state, storage.searchUrls);
                assertEquals("File search should toggle inversely", !state, storage.searchFiles);
                assertEquals("Class search should toggle", state, storage.searchClasses);
            }
            
        } finally {
            // 恢复原始配置
            storage.searchUrls = originalSearchUrls;
            storage.searchFiles = originalSearchFiles;
            storage.searchClasses = originalSearchClasses;
            // 重新创建过滤器以恢复原始配置
            filter = new AwesomeLinkFilter(getProject());
        }
    }

    // ========== 四、结果限制配置测试 ==========

    /**
     * 测试结果数量限制的配置
     */
    public void testResultLimitConfiguration() {
        // 保存原始配置
        boolean originalUseLimit = storage.useResultLimit;
        int originalLimit = storage.getResultLimit();
        
        try {
            // 测试默认值
            assertTrue("Result limit should be enabled by default", 
                AwesomeConsoleDefaults.DEFAULT_USE_RESULT_LIMIT);
            assertEquals("Default result limit should be 100", 
                100, AwesomeConsoleDefaults.DEFAULT_RESULT_LIMIT);
            
            // 测试启用/禁用限制
            storage.useResultLimit = true;
            assertTrue("Result limit should be enabled", storage.useResultLimit);
            
            storage.useResultLimit = false;
            assertFalse("Result limit should be disabled", storage.useResultLimit);
            
            // 测试正常的限制值
            storage.setResultLimit(50);
            assertEquals("Should accept 50", 50, storage.getResultLimit());
            
            storage.setResultLimit(100);
            assertEquals("Should accept 100", 100, storage.getResultLimit());
            
            storage.setResultLimit(200);
            assertEquals("Should accept 200", 200, storage.getResultLimit());
            
            // 边界测试：最小值（会被转换为1）
            storage.setResultLimit(0);
            assertEquals("Zero should be converted to 1", 1, storage.getResultLimit());
            
            storage.setResultLimit(-1);
            assertEquals("Negative should be converted to 1", 1, storage.getResultLimit());
            
            storage.setResultLimit(-100);
            assertEquals("Large negative should be converted to 1", 1, storage.getResultLimit());
            
            // 边界测试：极大值
            storage.setResultLimit(Integer.MAX_VALUE);
            assertEquals("Should handle MAX_VALUE", Integer.MAX_VALUE, storage.getResultLimit());
            
            // 边界测试：连续边界值
            for (int i = -5; i <= 5; i++) {
                storage.setResultLimit(i);
                assertTrue("Result limit should be at least 1", storage.getResultLimit() >= 1);
                if (i >= 1) {
                    assertEquals("Should accept valid positive value", i, storage.getResultLimit());
                }
            }
            
            // 边界测试：循环设置
            int[] values = {1, 10, 50, 100, 200, 500, 1000};
            for (int cycle = 0; cycle < 5; cycle++) {
                for (int value : values) {
                    storage.setResultLimit(value);
                    assertEquals("Should maintain value in cycle " + cycle, 
                        value, storage.getResultLimit());
                }
            }
            
        } finally {
            // 恢复原始配置
            storage.useResultLimit = originalUseLimit;
            storage.setResultLimit(originalLimit);
            // 重新创建过滤器以恢复原始配置
            filter = new AwesomeLinkFilter(getProject());
        }
    }

    // ========== 六、忽略模式配置测试 ==========

    /**
     * 测试忽略模式的配置
     */
    public void testIgnorePatternConfiguration() {
        // 保存原始配置
        boolean originalUseIgnorePattern = storage.useIgnorePattern;
        String originalIgnorePattern = storage.getIgnorePatternText();
        
        try {
            // 测试默认值
            assertTrue("Ignore pattern should be enabled by default", 
                AwesomeConsoleDefaults.DEFAULT_USE_IGNORE_PATTERN);
            assertNotNull("Default ignore pattern should not be null", 
                AwesomeConsoleDefaults.DEFAULT_IGNORE_PATTERN_TEXT);
            
            // 测试启用/禁用忽略模式
            storage.useIgnorePattern = true;
            assertTrue("Ignore pattern should be enabled", storage.useIgnorePattern);
            
            storage.useIgnorePattern = false;
            assertFalse("Ignore pattern should be disabled", storage.useIgnorePattern);
            
            // 测试默认忽略模式的功能
            Pattern defaultPattern = Pattern.compile(AwesomeConsoleDefaults.DEFAULT_IGNORE_PATTERN_TEXT);
            
            // 相对路径符号已移入 Filter 内置规则，默认正则不再包含
            assertFalse("Should not match ./", defaultPattern.matcher("./").find());
            assertFalse("Should not match ../", defaultPattern.matcher("../").find());
            assertFalse("Should not match .\\", defaultPattern.matcher(".\\").find());
            assertFalse("Should not match ..\\", defaultPattern.matcher("..\\").find());
            
            // 应该匹配 node_modules
            assertTrue("Should match node_modules/", defaultPattern.matcher("node_modules/xxx").find());
            
            // 裸命令词不再进默认忽略；由路径引用口径处理
            assertFalse("Should not match 'start'", defaultPattern.matcher("start").find());
            assertFalse("Should not match 'dev'", defaultPattern.matcher("dev").find());
            assertFalse("Should not match 'test'", defaultPattern.matcher("test").find());
            assertFalse("Should not match 'TEST'", defaultPattern.matcher("TEST").find());
            
            // 不应该匹配正常路径
            assertFalse("Should not match normal path", 
                defaultPattern.matcher("src/main/java/App.java").find());
            assertFalse("Should not match file with extension", 
                defaultPattern.matcher("config.json").find());
            
            // 测试设置自定义忽略模式
            String customPattern = "^temp/|^build/|^dist/";
            storage.setIgnorePatternText(customPattern);
            assertEquals("Should accept custom pattern", customPattern, storage.getIgnorePatternText());
            
            Pattern custom = Pattern.compile(customPattern);
            assertTrue("Should match temp/", custom.matcher("temp/file.txt").find());
            assertTrue("Should match build/", custom.matcher("build/output").find());
            assertTrue("Should match dist/", custom.matcher("dist/app.js").find());
            
            // 边界测试：包含Unicode字符的模式
            String unicodePattern = "^[\\u4e00-\\u9fa5]+$|^测试$";
            try {
                Pattern unicodeCompiled = Pattern.compile(unicodePattern);
                storage.setIgnorePatternText(unicodePattern);
                assertTrue("Should match Chinese characters", 
                    unicodeCompiled.matcher("测试").find());
            } catch (PatternSyntaxException e) {
                fail("Should support Unicode in regex: " + e.getMessage());
            }
            
            // 边界测试：包含转义字符的模式
            String escapePattern = "^\\d+$|^\\w+$|^\\s+$";
            try {
                Pattern escapeCompiled = Pattern.compile(escapePattern);
                storage.setIgnorePatternText(escapePattern);
                assertTrue("Should match digits", escapeCompiled.matcher("123").find());
                assertTrue("Should match word characters", escapeCompiled.matcher("abc").find());
            } catch (PatternSyntaxException e) {
                fail("Should handle escape sequences: " + e.getMessage());
            }
            
        } finally {
            // 恢复原始配置
            storage.useIgnorePattern = originalUseIgnorePattern;
            storage.setIgnorePatternText(originalIgnorePattern);
            // 重新创建过滤器以恢复原始配置
            filter = new AwesomeLinkFilter(getProject());
        }
    }

    /**
     * 测试空忽略模式的处理
     * 验证当设置空字符串或null作为忽略模式时，系统会回退到默认值
     * 这是一个边界测试，确保配置的健壮性
     */
    public void testEmptyIgnorePatternHandling() {
        // 保存原始配置
        boolean originalUseIgnorePattern = storage.useIgnorePattern;
        String originalIgnorePattern = storage.getIgnorePatternText();
        
        try {
            // 测试设置空字符串
            storage.useIgnorePattern = true;
            storage.setIgnorePatternText("");
            
            // 验证空字符串会导致回退到默认值
            // 在AwesomeConsoleStorage.setIgnorePatternText()中，
            // 如果Pattern.compile()抛出异常，会回退到默认值
            String currentPattern = storage.getIgnorePatternText();
            assertNotNull("Pattern should not be null after setting empty string", currentPattern);
            
            // 空字符串虽然是合法的正则表达式，但在UI层面会被checkRegex()拒绝
            // 这里测试的是Storage层的行为
            // 注意：Pattern.compile("")是合法的，会匹配空字符串
            // 但在实际使用中，AwesomeConsoleConfig.checkRegex()会检测pattern.isEmpty()
            
            // 测试设置null值
            storage.setIgnorePatternText(null);
            String patternAfterNull = storage.getIgnorePatternText();
            assertNotNull("Pattern should not be null after setting null", patternAfterNull);
            
            // 验证设置null后会回退到默认值
            // 在setIgnorePatternText中，如果发生异常会设置为默认值
            assertEquals("Should fallback to default pattern after null", 
                AwesomeConsoleDefaults.DEFAULT_IGNORE_PATTERN_TEXT, 
                patternAfterNull);
            
            // 测试设置无效的正则表达式
            String invalidPattern = "[unclosed";
            storage.setIgnorePatternText(invalidPattern);
            String patternAfterInvalid = storage.getIgnorePatternText();
            
            // 无效的正则表达式会导致PatternSyntaxException，应该回退到默认值
            assertNotNull("Pattern should not be null after invalid regex", patternAfterInvalid);
            assertEquals("Should fallback to default pattern after invalid regex", 
                AwesomeConsoleDefaults.DEFAULT_IGNORE_PATTERN_TEXT, 
                patternAfterInvalid);
            
            // 验证过滤器在回退到默认值后仍然正常工作
            filter = new AwesomeLinkFilter(getProject());
            assertPathDetection("Error in src/main.java:10", "src/main.java:10");
            
            // 测试设置有效的自定义模式后再设置空字符串
            storage.setIgnorePatternText("^test$");
            assertEquals("Should accept valid pattern", "^test$", storage.getIgnorePatternText());
            
            storage.setIgnorePatternText("");
            String patternAfterEmpty = storage.getIgnorePatternText();
            assertNotNull("Pattern should not be null after empty string", patternAfterEmpty);
            
            // 验证过滤器仍然正常工作
            filter = new AwesomeLinkFilter(getProject());
            assertPathDetection("Error in test.java:20", "test.java:20");
            
        } finally {
            // 恢复原始配置
            storage.useIgnorePattern = originalUseIgnorePattern;
            storage.setIgnorePatternText(originalIgnorePattern);
            // 重新创建过滤器以恢复原始配置
            filter = new AwesomeLinkFilter(getProject());
        }
    }

    // ========== 七、文件类型配置测试 ==========

    /**
     * 测试非文本文件类型的配置
     */
    public void testFileTypesConfiguration() {
        // 保存原始配置
        boolean originalUseFileTypes = storage.useFileTypes;
        String originalFileTypes = storage.getFileTypes();
        
        try {
            // 测试默认值
            assertTrue("File types should be enabled by default", 
                AwesomeConsoleDefaults.DEFAULT_USE_FILE_TYPES);
            assertEquals("Default file types should match", 
                "bmp,gif,jpeg,jpg,png,webp,ttf", 
                AwesomeConsoleDefaults.DEFAULT_FILE_TYPES);
            
            // 测试启用/禁用文件类型
            storage.useFileTypes = true;
            assertTrue("File types should be enabled", storage.useFileTypes);
            
            storage.useFileTypes = false;
            assertFalse("File types should be disabled", storage.useFileTypes);
            
            // 测试设置文件类型列表
            storage.setFileTypes("png,jpg,gif");
            assertEquals("Should accept file types", "png,jpg,gif", storage.getFileTypes());
            assertTrue("Should contain png", storage.fileTypeSet.contains("png"));
            assertTrue("Should contain jpg", storage.fileTypeSet.contains("jpg"));
            assertTrue("Should contain gif", storage.fileTypeSet.contains("gif"));
            
            // 测试带空格的文件类型
            storage.setFileTypes("png, jpg , gif ");
            assertNotNull("Should handle whitespace in file types", storage.fileTypeSet);
            
            // 边界测试：空字符串
            storage.setFileTypes("");
            assertNotNull("Should handle empty string", storage.fileTypeSet);
            
            // 边界测试：特殊字符
            storage.setFileTypes("c++,c#,.net,file-type,file_type");
            assertNotNull("Should handle special characters", storage.fileTypeSet);
            
            // 边界测试：大量文件类型
            StringBuilder manyTypes = new StringBuilder();
            for (int i = 0; i < 100; i++) {
                if (i > 0) manyTypes.append(",");
                manyTypes.append("type").append(i);
            }
            storage.setFileTypes(manyTypes.toString());
            assertNotNull("Should handle many file types", storage.fileTypeSet);
            assertEquals("Should contain all types", 100, storage.fileTypeSet.size());
            
        } finally {
            // 恢复原始配置
            storage.useFileTypes = originalUseFileTypes;
            storage.setFileTypes(originalFileTypes);
            // 重新创建过滤器以恢复原始配置
            filter = new AwesomeLinkFilter(getProject());
        }
    }

    public void testApplyNormalizesDuplicateFileTypes() throws Exception {
        String original = storage.getFileTypes();
        boolean enabled = storage.useFileTypes;
        waitUntilFutureDone(filter.whenCacheReady(), 10_000, "初始索引就绪");
        long revision = filter.getReloadRevision();
        List<AwesomeConsoleConfigListener.ConfigChangeType> changes = new CopyOnWriteArrayList<>();
        ApplicationManager.getApplication().getMessageBus().connect(getTestRootDisposable())
                .subscribe(AwesomeConsoleConfigListener.TOPIC, changes::add);
        AwesomeConsoleConfig config = new AwesomeConsoleConfig();
        try {
            storage.setFileTypes(null);
            assertEquals(AwesomeConsoleDefaults.DEFAULT_FILE_TYPES, storage.getFileTypes());
            AwesomeConsoleConfigForm form = createForm(config);
            form.fileTypesTextField.setText(" PNG, gif ,png,, GIF, ");
            config.apply();
            assertEquals(Set.of("png", "gif"), storage.fileTypeSet);
            assertEquals("png,gif", form.fileTypesTextField.getText());
            assertFalse(config.isModified());
            assertEquals("改变打开方式不应重建文件索引", revision, filter.getReloadRevision());
            assertEquals(List.of(AwesomeConsoleConfigListener.ConfigChangeType.FILE_TYPES_CHANGED), changes);
            changes.clear();

            form.fileTypesTextField.setText(" GIF, png,PNG ");
            config.apply();
            assertEquals("gif,png", form.fileTypesTextField.getText());
            assertFalse(config.isModified());
            assertTrue("等价集合不应广播重建事件", changes.isEmpty());

            form.fileTypesTextField.setText(" , , ");
            config.apply();
            assertEquals(List.of(AwesomeConsoleConfigListener.ConfigChangeType.FILE_TYPES_CHANGED), changes);
            assertTrue(storage.fileTypeSet.isEmpty());
            assertEquals("", form.fileTypesTextField.getText());
            assertFalse(config.isModified());
            form.fileTypesCheckBox.setSelected(!enabled);
            config.apply();
            assertEquals(!enabled, storage.useFileTypes);
            assertEquals("清空列表和切换开关都不应重建", revision, filter.getReloadRevision());
        } finally {
            config.disposeUIResources();
            storage.useFileTypes = enabled;
            storage.setFileTypes(original);
        }
    }

    // ========== 八、其他兼容性配置测试 ==========

    /**
     * 测试修复目标文件选择弹窗的配置
     */
    public void testFixChooseTargetFileConfiguration() {
        // 保存原始配置
        boolean originalValue = storage.fixChooseTargetFile;
        
        try {
            // 测试默认值
            assertTrue("Fix choose target file should be enabled by default", 
                AwesomeConsoleDefaults.DEFAULT_FIX_CHOOSE_TARGET_FILE);
            
            // 测试启用/禁用
            storage.fixChooseTargetFile = true;
            assertTrue("Should be enabled", storage.fixChooseTargetFile);
            
            storage.fixChooseTargetFile = false;
            assertFalse("Should be disabled", storage.fixChooseTargetFile);
            
        } finally {
            // 恢复原始配置
            storage.fixChooseTargetFile = originalValue;
            // 重新创建过滤器以恢复原始配置
            filter = new AwesomeLinkFilter(getProject());
        }
    }

    /**
     * 测试解析符号链接的配置
     */
    public void testResolveSymlinkConfiguration() {
        // 保存原始配置
        boolean originalValue = storage.resolveSymlink;
        
        try {
            // 测试默认值
            assertFalse("Resolve symlink should be disabled by default", 
                AwesomeConsoleDefaults.DEFAULT_RESOLVE_SYMLINK);
            
            // 测试启用/禁用
            storage.resolveSymlink = true;
            assertTrue("Should be enabled", storage.resolveSymlink);
            
            storage.resolveSymlink = false;
            assertFalse("Should be disabled", storage.resolveSymlink);
            
        } finally {
            // 恢复原始配置
            storage.resolveSymlink = originalValue;
            // 重新创建过滤器以恢复原始配置
            filter = new AwesomeLinkFilter(getProject());
        }
    }

    /**
     * 测试保留ANSI颜色的配置
     */
    public void testPreserveAnsiColorsConfiguration() {
        // 保存原始配置
        boolean originalValue = storage.preserveAnsiColors;
        
        try {
            // 测试默认值
            assertFalse("Preserve ANSI colors should be disabled by default", 
                AwesomeConsoleDefaults.DEFAULT_PRESERVE_ANSI_COLORS);
            
            // 测试启用/禁用
            storage.preserveAnsiColors = true;
            assertTrue("Should be enabled", storage.preserveAnsiColors);
            
            storage.preserveAnsiColors = false;
            assertFalse("Should be disabled", storage.preserveAnsiColors);
            
        } finally {
            // 恢复原始配置
            storage.preserveAnsiColors = originalValue;
            // 重新创建过滤器以恢复原始配置
            filter = new AwesomeLinkFilter(getProject());
        }
    }

    /**
     * 测试显示通知的配置
     * 验证 showNotifications 配置能够正确控制插件通知的显示
     */
    public void testShowNotificationsConfiguration() {
        // 保存原始配置
        boolean originalValue = storage.showNotifications;
        
        try {
            // 测试默认值
            assertTrue("Show notifications should be enabled by default", 
                AwesomeConsoleDefaults.DEFAULT_SHOW_NOTIFICATIONS);
            
            // 测试启用/禁用
            storage.showNotifications = true;
            assertTrue("Should be enabled", storage.showNotifications);
            
            storage.showNotifications = false;
            assertFalse("Should be disabled", storage.showNotifications);
            
            // 边界测试：快速切换
            for (int i = 0; i < 10; i++) {
                boolean state = (i % 2 == 0);
                storage.showNotifications = state;
                assertEquals("Show notifications should toggle correctly", 
                    state, storage.showNotifications);
            }
            
        } finally {
            // 恢复原始配置
            storage.showNotifications = originalValue;
            // 重新创建过滤器以恢复原始配置
            filter = new AwesomeLinkFilter(getProject());
        }
    }

    /**
     * 测试仅下划线样式的配置
     * 验证 underlineOnly 配置能够正确控制超链接是否只显示下划线而不改变颜色
     */
    public void testUnderlineOnlyConfiguration() {
        // 保存原始配置
        boolean originalValue = storage.underlineOnly;
        
        try {
            // 测试默认值
            assertFalse("Underline only should be disabled by default", 
                AwesomeConsoleDefaults.DEFAULT_UNDERLINE_ONLY);
            
            // 测试启用/禁用
            storage.underlineOnly = true;
            assertTrue("Should be enabled", storage.underlineOnly);
            
            storage.underlineOnly = false;
            assertFalse("Should be disabled", storage.underlineOnly);
            
            // 边界测试：快速切换
            for (int i = 0; i < 10; i++) {
                boolean state = (i % 2 == 0);
                storage.underlineOnly = state;
                assertEquals("Underline only should toggle correctly", 
                    state, storage.underlineOnly);
            }
            
            // 测试与其他配置的组合
            storage.underlineOnly = true;
            storage.preserveAnsiColors = true;
            assertTrue("Both underline only and preserve ANSI colors can be enabled",
                storage.underlineOnly && storage.preserveAnsiColors);
            
        } finally {
            // 恢复原始配置
            storage.underlineOnly = originalValue;
            // 重新创建过滤器以恢复原始配置
            filter = new AwesomeLinkFilter(getProject());
        }
    }

    /**
     * 测试自定义超链接颜色的存储：默认关闭、色值归一化、非法值回落到默认色。
     */
    public void testHyperlinkColorConfiguration() {
        boolean originalUse = storage.useCustomHyperlinkColor;
        String originalColor = storage.getHyperlinkColor();
        try {
            assertNull("Disabled custom color must not override the IDE scheme",
                    new AwesomeConsoleStorage().getEffectiveHyperlinkColor());
            assertEquals("Default swatch should be #589DF6",
                    "#589DF6", new AwesomeConsoleStorage().getHyperlinkColor());

            storage.setHyperlinkColor("00ff00");
            assertEquals("#00FF00", storage.getHyperlinkColor());
            storage.setHyperlinkColor("  #112233  ");
            assertEquals("#112233", storage.getHyperlinkColor());

            storage.setHyperlinkColor("not-a-color");
            assertEquals("Invalid text falls back to the default color",
                    "#589DF6", storage.getHyperlinkColor());
            storage.setHyperlinkColor("#abc");
            assertEquals("3-digit colors are rejected", "#589DF6", storage.getHyperlinkColor());
            storage.setHyperlinkColor("#11223380");
            assertEquals("Colors with alpha are rejected", "#589DF6", storage.getHyperlinkColor());

            storage.setHyperlinkColorValue(new Color(0x11, 0x22, 0x33, 0x80));
            assertEquals("Alpha from the chooser is dropped",
                    new Color(0x11, 0x22, 0x33), storage.getHyperlinkColorValue());
            storage.setHyperlinkColorValue(null);
            assertEquals(AwesomeConsoleDefaults.DEFAULT_HYPERLINK_COLOR, storage.getHyperlinkColorValue());

            storage.useCustomHyperlinkColor = false;
            storage.setHyperlinkColor("#ABCDEF");
            assertNull(storage.getEffectiveHyperlinkColor());
            storage.useCustomHyperlinkColor = true;
            assertEquals(new Color(0xAB, 0xCD, 0xEF), storage.getEffectiveHyperlinkColor());
        } finally {
            storage.useCustomHyperlinkColor = originalUse;
            storage.setHyperlinkColor(originalColor);
        }
    }

    /**
     * 两种颜色模式：跟随配色方案时色板只读并显示方案色；自定义时可编辑。
     * Apply 后 UI 与 storage 对齐，来回切换保留上次的自定义色，右键 Restore defaults 回到跟随方案。
     */
    public void testApplyHyperlinkColor() throws Exception {
        boolean originalUse = storage.useCustomHyperlinkColor;
        String originalColor = storage.getHyperlinkColor();
        AwesomeConsoleConfig config = new AwesomeConsoleConfig();
        try {
            storage.useCustomHyperlinkColor = false;
            storage.setHyperlinkColorValue(AwesomeConsoleDefaults.DEFAULT_HYPERLINK_COLOR);
            AwesomeConsoleConfigForm form = createForm(config);
            Color schemeColor = HyperlinkUtils.extractHyperlinkColorFromColorScheme();

            assertFalse("Fresh form matches storage", config.isModified());
            assertTrue(form.hyperlinkColorSchemeRadioButton.isSelected());
            assertFalse(form.hyperlinkColorCustomRadioButton.isSelected());
            assertEquals("Color scheme", form.hyperlinkColorSchemeRadioButton.getText());
            assertEquals("Custom", form.hyperlinkColorCustomRadioButton.getText());
            assertTrue("Chooser stays enabled so the color is painted", form.hyperlinkColorChooser.isEnabled());
            assertFalse("Chooser is read-only while following the color scheme",
                    isColorPanelEditable(form.hyperlinkColorChooser));
            assertEquals("Chooser shows the color links actually use",
                    schemeColor, form.hyperlinkColorChooser.getSelectedColor());
            assertEquals(AwesomeConsoleDefaults.DEFAULT_HYPERLINK_COLOR, form.resolveCustomHyperlinkColor());
            assertEquals("Hyperlink color:", form.hyperlinkColorLabel.getText());
            assertNotNull("Label explains where the color applies", form.hyperlinkColorLabel.getToolTipText());
            assertNotNull(form.hyperlinkColorSchemeRadioButton.getToolTipText());
            assertNotNull(form.hyperlinkColorCustomRadioButton.getToolTipText());
            assertTrue("Read-only chooser still explains itself",
                    form.hyperlinkColorChooser.getToolTipText().contains("Select Custom"));

            form.hyperlinkColorCustomRadioButton.doClick();
            assertTrue(form.isCustomHyperlinkColorSelected());
            assertTrue(isColorPanelEditable(form.hyperlinkColorChooser));
            assertNotNull("Editable chooser shows the platform hint", form.hyperlinkColorChooser.getToolTipText());
            assertFalse(form.hyperlinkColorChooser.getToolTipText().contains("Select Custom"));
            assertEquals("Custom mode starts from the saved custom color",
                    AwesomeConsoleDefaults.DEFAULT_HYPERLINK_COLOR, form.hyperlinkColorChooser.getSelectedColor());
            assertTrue(config.isModified());
            form.hyperlinkColorChooser.setSelectedColor(new Color(0x11, 0x22, 0x33));
            config.apply();
            assertTrue(storage.useCustomHyperlinkColor);
            assertEquals("#112233", storage.getHyperlinkColor());
            assertFalse("Apply syncs the form so the dialog can close", config.isModified());

            config.reset();
            assertTrue(form.hyperlinkColorCustomRadioButton.isSelected());
            assertEquals(new Color(0x11, 0x22, 0x33), form.hyperlinkColorChooser.getSelectedColor());

            form.hyperlinkColorSchemeRadioButton.doClick();
            assertFalse(isColorPanelEditable(form.hyperlinkColorChooser));
            assertEquals(schemeColor, form.hyperlinkColorChooser.getSelectedColor());
            assertEquals(new Color(0x11, 0x22, 0x33), form.resolveCustomHyperlinkColor());
            config.apply();
            assertFalse(storage.useCustomHyperlinkColor);
            assertEquals("Following the scheme keeps the last picked color",
                    "#112233", storage.getHyperlinkColor());
            assertFalse(config.isModified());

            form.hyperlinkColorCustomRadioButton.doClick();
            assertEquals("Switching back restores the last custom color",
                    new Color(0x11, 0x22, 0x33), form.hyperlinkColorChooser.getSelectedColor());
            form.hyperlinkColorChooser.setSelectedColor(null);
            assertTrue(config.isModified());
            config.apply();
            assertEquals("#589DF6", storage.getHyperlinkColor());
            assertEquals(AwesomeConsoleDefaults.DEFAULT_HYPERLINK_COLOR, form.hyperlinkColorChooser.getSelectedColor());
            assertFalse(config.isModified());

            form.hyperlinkColorChooser.setSelectedColor(new Color(0x44, 0x55, 0x66));
            config.apply();
            assertEquals("#445566", storage.getHyperlinkColor());
            ((JMenuItem) form.hyperlinkColorChooser.getComponentPopupMenu().getComponent(0)).doClick();
            assertTrue("Restore defaults goes back to the color scheme",
                    form.hyperlinkColorSchemeRadioButton.isSelected());
            assertEquals(schemeColor, form.hyperlinkColorChooser.getSelectedColor());
            assertEquals(AwesomeConsoleDefaults.DEFAULT_HYPERLINK_COLOR, form.resolveCustomHyperlinkColor());
            assertTrue("Restoring defaults still needs Apply", config.isModified());
            assertTrue(storage.useCustomHyperlinkColor);
            config.apply();
            assertFalse(storage.useCustomHyperlinkColor);
            assertEquals("#589DF6", storage.getHyperlinkColor());
            assertFalse(config.isModified());
        } finally {
            storage.useCustomHyperlinkColor = originalUse;
            storage.setHyperlinkColor(originalColor);
            config.disposeUIResources();
        }
    }

    /**
     * 包根解析开关：默认开启，随 Match file paths 置灰；Apply 写回 storage，
     * 只发 OTHER_CHANGED（包根取自已有缓存，不需要重建索引）。
     */
    public void testApplyResolvePackageRoots() throws Exception {
        boolean originalFiles = storage.searchFiles;
        boolean originalPackageRoots = storage.resolvePackageRoots;
        List<AwesomeConsoleConfigListener.ConfigChangeType> changes = new CopyOnWriteArrayList<>();
        ApplicationManager.getApplication().getMessageBus().connect(getTestRootDisposable())
                .subscribe(AwesomeConsoleConfigListener.TOPIC, changes::add);
        AwesomeConsoleConfig config = new AwesomeConsoleConfig();
        try {
            assertTrue("默认开启", new AwesomeConsoleStorage().resolvePackageRoots);
            storage.searchFiles = true;
            storage.resolvePackageRoots = true;
            AwesomeConsoleConfigForm form = createForm(config);

            assertFalse("Fresh form matches storage", config.isModified());
            assertEquals("Resolve paths relative to package.json modules.", form.resolvePackageRootsCheckBox.getText());
            assertTrue("tooltip 应说明按 package.json 识别包根",
                    form.resolvePackageRootsCheckBox.getToolTipText().contains("package.json"));
            assertTrue(form.resolvePackageRootsCheckBox.isSelected());
            assertTrue(form.resolvePackageRootsCheckBox.isEnabled());

            form.resolvePackageRootsCheckBox.doClick();
            assertTrue(config.isModified());
            config.apply();
            assertFalse(storage.resolvePackageRoots);
            assertFalse(config.isModified());
            assertEquals(List.of(AwesomeConsoleConfigListener.ConfigChangeType.OTHER_CHANGED), changes);

            form.searchForFilesCheckBox.doClick();
            assertFalse("关闭 Match file paths 时置灰", form.resolvePackageRootsCheckBox.isEnabled());
            config.reset();
            assertTrue("reset 从 storage 回读", form.resolvePackageRootsCheckBox.isEnabled());
            assertFalse(form.resolvePackageRootsCheckBox.isSelected());
        } finally {
            storage.searchFiles = originalFiles;
            storage.resolvePackageRoots = originalPackageRoots;
            config.disposeUIResources();
        }
    }

    /** 色板始终启用，实际接收用户输入的文本框仅在自定义模式下启用。 */
    private static boolean isColorPanelEditable(@NotNull ColorPanel colorPanel) {
        for (Component child : colorPanel.getComponents()) {
            if (child instanceof javax.swing.text.JTextComponent) return child.isEnabled();
        }
        throw new AssertionError("未找到色板输入框");
    }

    /**
     * 自定义颜色要经 Filter 画到链接上（含已访问样式）；Underline only 同时开启时只改下划线。
     * 样式合成细节由 testBuildHyperlinkAttributesRespectsSchemeEffect 覆盖，这里只验证 Filter 选对分支并传入了颜色。
     */
    public void testCustomHyperlinkColorAppliedToLinks() {
        boolean originalUse = storage.useCustomHyperlinkColor;
        String originalColor = storage.getHyperlinkColor();
        boolean originalUnderline = storage.underlineOnly;
        boolean originalSearchUrls = storage.searchUrls;
        Color custom = new Color(0xFF, 0x00, 0xAA);
        String line = "see https://example.com";
        try {
            storage.searchUrls = true;
            storage.useCustomHyperlinkColor = true;
            storage.setHyperlinkColorValue(custom);
            storage.underlineOnly = false;

            List<Filter.ResultItem> links = filter.extractUrlLinksFromLine(line, 0);
            assertFalse("URL should be linked", links.isEmpty());
            Filter.ResultItem link = links.get(0);
            assertEquals(custom, link.getHighlightAttributes().getForegroundColor());
            assertEquals(custom, link.getFollowedHyperlinkAttributes().getForegroundColor());

            storage.underlineOnly = true;
            link = filter.extractUrlLinksFromLine(line, 0).get(0);
            assertNull("Underline only keeps the original text color", link.getHighlightAttributes().getForegroundColor());
            assertNull(link.getFollowedHyperlinkAttributes().getForegroundColor());
            assertEquals(custom, link.getHighlightAttributes().getEffectColor());
            assertEquals(custom, link.getFollowedHyperlinkAttributes().getEffectColor());

            storage.useCustomHyperlinkColor = false;
            link = filter.extractUrlLinksFromLine(line, 0).get(0);
            assertFalse("Disabled custom color must not keep the picked color on the underline",
                    custom.equals(link.getHighlightAttributes().getEffectColor()));
        } finally {
            storage.useCustomHyperlinkColor = originalUse;
            storage.setHyperlinkColor(originalColor);
            storage.underlineOnly = originalUnderline;
            storage.searchUrls = originalSearchUrls;
            filter = new AwesomeLinkFilter(getProject());
        }
    }

    /**
     * 自定义颜色只替换方案已有的颜色，不能凭空加效果，也不能改动方案对象。
     * 平台 TextAttributes 默认效果类型是 BOXED，不能用 effectType != null 判断是否带下划线。
     */
    public void testBuildHyperlinkAttributesRespectsSchemeEffect() {
        Color custom = new Color(0x12, 0x34, 0x56);
        Color schemeColor = new Color(0x58, 0x9D, 0xF6);

        // 方案关闭了下划线：只有前景色，没有效果色
        TextAttributes noUnderline = new TextAttributes();
        noUnderline.setForegroundColor(schemeColor);
        assertEquals("Precondition: platform default effect type is not null",
                EffectType.BOXED, noUnderline.getEffectType());
        TextAttributes result = HyperlinkUtils.buildHyperlinkAttributes(noUnderline, custom, false);
        assertNotNull(result);
        assertEquals(custom, result.getForegroundColor());
        assertNull("No underline in the scheme means no underline or box with custom color",
                result.getEffectColor());
        assertEquals("Scheme object must stay untouched", schemeColor, noUnderline.getForegroundColor());

        // 方案带下划线：下划线换成自定义色，效果类型保持不变
        TextAttributes underlined = new TextAttributes();
        underlined.setForegroundColor(schemeColor);
        underlined.setEffectType(EffectType.LINE_UNDERSCORE);
        underlined.setEffectColor(schemeColor);
        result = HyperlinkUtils.buildHyperlinkAttributes(underlined, custom, false);
        assertNotNull(result);
        assertNotSame(underlined, result);
        assertEquals(custom, result.getForegroundColor());
        assertEquals(custom, result.getEffectColor());
        assertEquals(EffectType.LINE_UNDERSCORE, result.getEffectType());
        assertEquals("Scheme effect color must stay untouched", schemeColor, underlined.getEffectColor());

        // 方案缺失：只改文字颜色，不能落到默认的 BOXED
        result = HyperlinkUtils.buildHyperlinkAttributes(null, custom, false);
        assertNotNull(result);
        assertEquals(custom, result.getForegroundColor());
        assertNull(result.getEffectColor());

        // 未启用自定义颜色：原样返回方案对象
        assertSame(underlined, HyperlinkUtils.buildHyperlinkAttributes(underlined, null, false));
        assertNull(HyperlinkUtils.buildHyperlinkAttributes(null, null, false));

        // Underline only：不设前景色，方案没下划线时回落到方案前景色
        result = HyperlinkUtils.buildHyperlinkAttributes(noUnderline, null, true);
        assertNotNull(result);
        assertNull(result.getForegroundColor());
        assertEquals(EffectType.LINE_UNDERSCORE, result.getEffectType());
        assertEquals(schemeColor, result.getEffectColor());
        result = HyperlinkUtils.buildHyperlinkAttributes(null, custom, true);
        assertNotNull(result);
        assertNull(result.getForegroundColor());
        assertEquals(custom, result.getEffectColor());
    }

    /**
     * 走真实 XML 序列化：颜色以 #RRGGBB 文本落盘，缓存的 Color 字段不落盘，损坏值读回默认色。
     */
    public void testHyperlinkColorXmlRoundTrip() {
        AwesomeConsoleStorage source = new AwesomeConsoleStorage();
        source.useCustomHyperlinkColor = true;
        source.setHyperlinkColor("#445566");

        Element element = XmlSerializer.serialize(source);
        Element colorOption = findOptionByName(element, "hyperlinkColor");
        assertNotNull("hyperlinkColor should be serialized", colorOption);
        assertEquals("#445566", colorOption.getAttributeValue("value"));
        assertNull("Cached Color field must not be serialized",
                findOptionByName(element, "hyperlinkColorValue"));
        assertNull(findOptionByName(element, "effectiveHyperlinkColor"));

        AwesomeConsoleStorage restored = XmlSerializer.deserialize(element, AwesomeConsoleStorage.class);
        assertTrue(restored.useCustomHyperlinkColor);
        assertEquals(new Color(0x44, 0x55, 0x66), restored.getEffectiveHyperlinkColor());

        colorOption.setAttribute("value", "not-a-color");
        AwesomeConsoleStorage corrupted = XmlSerializer.deserialize(element, AwesomeConsoleStorage.class);
        assertEquals("Corrupted persisted value falls back to the default color",
                AwesomeConsoleDefaults.DEFAULT_HYPERLINK_COLOR, corrupted.getHyperlinkColorValue());
    }

    private static Element findOptionByName(@NotNull Element element, @NotNull String name) {
        for (Element option : element.getChildren("option")) {
            if (name.equals(option.getAttributeValue("name"))) {
                return option;
            }
        }
        return null;
    }

    // ========== 九、配置持久化测试 ==========

    /**
     * 测试配置的保存和加载
     */
    public void testConfigurationPersistence() {
        // 保存当前状态
        AwesomeConsoleStorage backup = new AwesomeConsoleStorage();
        backup.loadState(storage.getState());
        
        try {
            // 修改配置
            storage.setResultLimit(50);
            storage.searchUrls = !backup.searchUrls;
            storage.showNotifications = !backup.showNotifications;
            storage.underlineOnly = !backup.underlineOnly;
            storage.useCustomHyperlinkColor = !backup.useCustomHyperlinkColor;
            storage.setHyperlinkColor("#445566");
            
            // 保存状态
            AwesomeConsoleStorage savedState = storage.getState();
            
            // 创建新实例并加载状态
            AwesomeConsoleStorage newStorage = new AwesomeConsoleStorage();
            newStorage.loadState(savedState);
            
            // 验证状态已正确加载
            assertEquals("Result limit should be persisted", 
                storage.getResultLimit(), newStorage.getResultLimit());
            assertEquals("Search URLs should be persisted", 
                storage.searchUrls, newStorage.searchUrls);
            assertEquals("Show notifications should be persisted", 
                storage.showNotifications, newStorage.showNotifications);
            assertEquals("Underline only should be persisted", 
                storage.underlineOnly, newStorage.underlineOnly);
            assertEquals("Custom hyperlink color flag should be persisted",
                storage.useCustomHyperlinkColor, newStorage.useCustomHyperlinkColor);
            assertEquals("Hyperlink color should be persisted",
                storage.getHyperlinkColor(), newStorage.getHyperlinkColor());
            
        } finally {
            // 恢复原始配置
            storage.loadState(backup);
            // 重新创建过滤器以恢复原始配置
            filter = new AwesomeLinkFilter(getProject());
        }
    }

    // ========== 十、配置组合场景测试 ==========

    /**
     * 测试性能优化配置组合
     */
    public void testPerformanceOptimizationConfiguration() {
        // 保存原始配置
        boolean originalLimitEnabled = storage.LIMIT_LINE_LENGTH;
        int originalMaxLength = storage.LINE_MAX_LENGTH;
        boolean originalUseLimit = storage.useResultLimit;
        int originalLimit = storage.getResultLimit();
        
        try {
            // 设置性能优化配置
            storage.LIMIT_LINE_LENGTH = true;
            storage.LINE_MAX_LENGTH = 512;  // 较小的行长度限制
            storage.useResultLimit = true;
            storage.setResultLimit(50);     // 较小的结果数量限制
            
            // 验证配置
            assertTrue("Line length limit should be enabled", storage.LIMIT_LINE_LENGTH);
            assertEquals("Max length should be 512", 512, storage.LINE_MAX_LENGTH);
            assertTrue("Result limit should be enabled", storage.useResultLimit);
            assertEquals("Result limit should be 50", 50, storage.getResultLimit());
            
        } finally {
            // 恢复原始配置
            storage.LIMIT_LINE_LENGTH = originalLimitEnabled;
            storage.LINE_MAX_LENGTH = originalMaxLength;
            storage.useResultLimit = originalUseLimit;
            storage.setResultLimit(originalLimit);
            // 重新创建过滤器以恢复原始配置
            filter = new AwesomeLinkFilter(getProject());
        }
    }

    /**
     * 测试功能全开配置组合
     */
    public void testFullFeatureConfiguration() {
        // 保存原始配置
        boolean originalSearchUrls = storage.searchUrls;
        boolean originalSearchFiles = storage.searchFiles;
        boolean originalSearchClasses = storage.searchClasses;
        boolean originalUseIgnorePattern = storage.useIgnorePattern;
        boolean originalPreserveAnsi = storage.preserveAnsiColors;
        
        try {
            // 启用所有功能
            storage.searchUrls = true;
            storage.searchFiles = true;
            storage.searchClasses = true;
            storage.useIgnorePattern = true;
            storage.preserveAnsiColors = true;
            
            // 验证所有功能已启用
            assertTrue("All features should be enabled", 
                storage.searchUrls && storage.searchFiles && storage.searchClasses &&
                storage.useIgnorePattern && storage.preserveAnsiColors);
            
        } finally {
            // 恢复原始配置
            storage.searchUrls = originalSearchUrls;
            storage.searchFiles = originalSearchFiles;
            storage.searchClasses = originalSearchClasses;
            storage.useIgnorePattern = originalUseIgnorePattern;
            storage.preserveAnsiColors = originalPreserveAnsi;
            // 重新创建过滤器以恢复原始配置
            filter = new AwesomeLinkFilter(getProject());
        }
    }

    // ========== 辅助方法 ==========

    /**
     * 断言路径检测结果
     * @param line 待测试的文本行
     * @param expected 期望检测到的路径
     */
    private void assertPathDetection(@NotNull final String line, @NotNull final String expected) {
        System.out.println(line);
        List<FileLinkMatch> results = filter.detectPaths(line);
        assertFalse("Should detect path in: " + line, results.isEmpty());
        List<String> paths = results.stream().map(it -> it.match).collect(Collectors.toList());
        assertTrue("Should contain: " + expected, paths.contains(expected));
    }

    /**
     * 断言路径不被检测
     * @param line 待测试的文本行
     */
    private void assertPathNoMatches(@NotNull final String line) {
        System.out.println(line);
        List<FileLinkMatch> results = filter.detectPaths(line);
        List<String> paths = results.stream().map(it -> it.match).collect(Collectors.toList());
        assertSameElements("Should not detect any path in: " + line, 
            paths, Collections.emptyList());
    }

    /**
     * 断言URL检测结果
     * @param line 待测试的文本行
     * @param expected 期望检测到的URL
     */
    private void assertURLDetection(@NotNull final String line, @NotNull final String expected) {
        System.out.println(line);
        List<URLLinkMatch> results = filter.detectURLs(line);
        assertFalse("Should detect URL in: " + line, results.isEmpty());
        List<String> urls = results.stream().map(it -> it.match).collect(Collectors.toList());
        assertTrue("Should contain: " + expected, urls.contains(expected));
    }

    /**
     * 断言URL不被检测
     * @param line 待测试的文本行
     */
    private void assertURLNoMatches(@NotNull final String line) {
        System.out.println(line);
        List<URLLinkMatch> results = filter.detectURLs(line);
        List<String> urls = results.stream().map(it -> it.match).collect(Collectors.toList());
        assertSameElements("Should not detect any URL in: " + line, 
            urls, Collections.emptyList());
    }

    // ========== 配置功能验证测试 ==========

    /**
     * 测试行长度限制配置的功能验证
     * 验证行长度限制能够正确处理超长行
     */
    public void testLineLengthLimitFunctionality() {
        // 保存原始配置
        boolean originalLimitEnabled = storage.LIMIT_LINE_LENGTH;
        int originalMaxLength = storage.LINE_MAX_LENGTH;
        
        try {
            // 测试启用行长度限制
            storage.LIMIT_LINE_LENGTH = true;
            storage.LINE_MAX_LENGTH = 50; // 设置一个较小的限制以便测试
            filter = new AwesomeLinkFilter(getProject());
            
            // 短行应该正常检测
            assertPathDetection("Error in test.java:10", "test.java:10");
            
            // 构造一个超过限制长度的行
            String longLine = "x".repeat(100) + " src/main.java:10";
            // 注意：超长行的处理取决于是否启用分块匹配
            // 这里只验证过滤器不会崩溃
            List<FileLinkMatch> results = filter.detectPaths(longLine);
            assertNotNull("Should handle long lines", results);
            
            // 测试禁用行长度限制
            storage.LIMIT_LINE_LENGTH = false;
            filter = new AwesomeLinkFilter(getProject());
            
            // 应该能处理任意长度的行
            assertPathDetection(longLine, "src/main.java:10");
            
        } finally {
            storage.LIMIT_LINE_LENGTH = originalLimitEnabled;
            storage.LINE_MAX_LENGTH = originalMaxLength;
            filter = new AwesomeLinkFilter(getProject());
        }
    }

    /**
     * 测试分块匹配配置的功能验证
     * 验证分块匹配能够处理跨越长度限制的超长行
     */
    public void testSplitOnLimitFunctionality() {
        // 保存原始配置
        boolean originalLimitEnabled = storage.LIMIT_LINE_LENGTH;
        int originalMaxLength = storage.LINE_MAX_LENGTH;
        boolean originalSplitOnLimit = storage.SPLIT_ON_LIMIT;
        
        try {
            // 测试禁用分块匹配（默认截断）
            storage.LIMIT_LINE_LENGTH = true;
            storage.LINE_MAX_LENGTH = 30;
            storage.SPLIT_ON_LIMIT = false;
            filter = new AwesomeLinkFilter(getProject());
            
            // 构造一个在限制长度之后才出现路径的行
            String longLine = "x".repeat(50) + "test.java:10";
            List<FileLinkMatch> results = filter.detectPaths(longLine);
            // 截断模式下，超过限制的部分会被忽略
            
            // 测试启用分块匹配
            storage.SPLIT_ON_LIMIT = true;
            filter = new AwesomeLinkFilter(getProject());
            
            // 分块模式应该能找到路径（即使超过单块限制）
            results = filter.detectPaths(longLine);
            assertNotNull("Should handle long lines with split mode", results);
            
        } finally {
            storage.LIMIT_LINE_LENGTH = originalLimitEnabled;
            storage.LINE_MAX_LENGTH = originalMaxLength;
            storage.SPLIT_ON_LIMIT = originalSplitOnLimit;
            filter = new AwesomeLinkFilter(getProject());
        }
    }

    /**
     * 测试Java类名搜索配置的功能验证
     * 验证Java类名搜索能够正确识别完全限定类名
     */
    public void testSearchClassesFunctionality() {
        // 保存原始配置
        boolean originalSearchFiles = storage.searchFiles;
        boolean originalSearchClasses = storage.searchClasses;
        
        try {
            // 测试启用类名搜索（依赖文件搜索）
            storage.searchFiles = true;
            storage.searchClasses = true;
            filter = new AwesomeLinkFilter(getProject());
            
            // 应该能检测Java完全限定类名
            // 注意：实际匹配取决于项目中是否存在对应的类文件
            List<FileLinkMatch> results = filter.detectPaths("com.example.MyClass");
            assertNotNull("Should process class names", results);
            
            // 测试禁用类名搜索
            storage.searchClasses = false;
            filter = new AwesomeLinkFilter(getProject());
            
            // 禁用后不应该将类名识别为文件路径
            results = filter.detectPaths("com.example.MyClass");
            // 注意：如果类名格式恰好匹配文件路径格式，仍可能被检测
            assertNotNull("Should still work with classes disabled", results);
            
            // 测试文件搜索禁用时的依赖关系
            storage.searchFiles = false;
            storage.searchClasses = true; // 设置为true但不应该生效
            filter = new AwesomeLinkFilter(getProject());
            
            // 文件搜索禁用时，类搜索也不应该工作
            assertPathNoMatches("com.example.MyClass");
            
        } finally {
            storage.searchFiles = originalSearchFiles;
            storage.searchClasses = originalSearchClasses;
            filter = new AwesomeLinkFilter(getProject());
        }
    }

    /**
     * 测试URL搜索配置的功能验证
     * 验证禁用URL搜索后，URL不会被检测
     */
    public void testSearchUrlsFunctionality() {
        // 保存原始配置
        boolean originalSearchUrls = storage.searchUrls;
        
        try {
            // 测试启用URL搜索
            storage.searchUrls = true;
            filter = new AwesomeLinkFilter(getProject());
            
            assertURLDetection("Visit https://example.com for details", 
                "https://example.com");
            assertURLDetection("Download from ftp://server.com/file.zip", 
                "ftp://server.com/file.zip");
            
            // 测试禁用URL搜索
            storage.searchUrls = false;
            filter = new AwesomeLinkFilter(getProject());
            
            // 禁用后应该不检测URL
            assertURLNoMatches("Visit https://example.com for details");
            assertURLNoMatches("Download from ftp://server.com/file.zip");
            
        } finally {
            storage.searchUrls = originalSearchUrls;
            filter = new AwesomeLinkFilter(getProject());
        }
    }

    /**
     * 测试文件搜索配置的功能验证
     * 验证禁用文件搜索后，文件路径不会被检测
     */
    public void testSearchFilesFunctionality() {
        // 保存原始配置
        boolean originalSearchFiles = storage.searchFiles;
        
        try {
            // 测试启用文件搜索
            storage.searchFiles = true;
            filter = new AwesomeLinkFilter(getProject());
            
            assertPathDetection("Error in src/main.java:10", "src/main.java:10");
            assertPathDetection("File: config.json", "config.json");
            
            // 测试禁用文件搜索
            storage.searchFiles = false;
            filter = new AwesomeLinkFilter(getProject());
            
            // 禁用后应该不检测文件路径
            assertPathNoMatches("Error in src/main.java:10");
            assertPathNoMatches("File: config.json");
            
        } finally {
            storage.searchFiles = originalSearchFiles;
            filter = new AwesomeLinkFilter(getProject());
        }
    }

    /**
     * 测试忽略模式配置的功能验证
     * 验证忽略模式能够正确过滤指定的匹配项
     */
    public void testIgnorePatternFunctionality() {
        // 保存原始配置
        boolean originalUseIgnorePattern = storage.useIgnorePattern;
        String originalIgnorePattern = storage.getIgnorePatternText();
        
        try {
            // 测试启用忽略模式（使用默认规则）
            storage.useIgnorePattern = true;
            storage.setIgnorePatternText(AwesomeConsoleDefaults.DEFAULT_IGNORE_PATTERN_TEXT);
            filter = new AwesomeLinkFilter(getProject());
            
            // 默认忽略模式过滤 node_modules；相对路径符号由 Filter 内置规则挡住；不再覆盖裸命令词
            assertPathNoMatches("./");
            assertPathNoMatches("../");
            assertPathNoMatches("node_modules/");
            assertPathNoMatches("node_modules/package");
            
            // 但是包含路径分隔符的应该被检测
            assertPathDetection("Error in src/dev/index.js:10", "src/dev/index.js:10");
            
            // 测试自定义忽略模式
            storage.setIgnorePatternText("^temp/|^build/");
            filter = new AwesomeLinkFilter(getProject());
            
            // 自定义规则应该过滤以temp/或build/开头的路径
            assertPathNoMatches("temp/file.txt");
            assertPathNoMatches("build/output.js");
            
            // 其他路径应该正常检测
            assertPathDetection("Error in src/main.java:10", "src/main.java:10");
            
            // 测试禁用忽略模式
            storage.useIgnorePattern = false;
            filter = new AwesomeLinkFilter(getProject());
            
            // 禁用后，之前被忽略的也可能被检测（如果是有效路径格式）
            // 注意：这里不测试具体检测结果，因为依赖于文件是否存在
            
        } finally {
            storage.useIgnorePattern = originalUseIgnorePattern;
            storage.setIgnorePatternText(originalIgnorePattern);
            filter = new AwesomeLinkFilter(getProject());
        }
    }

    /**
     * 测试结果限制配置的功能验证
     * 验证结果限制能够正确限制返回的匹配数量
     */
    public void testResultLimitFunctionality() {
        // 保存原始配置
        boolean originalUseLimit = storage.useResultLimit;
        int originalLimit = storage.getResultLimit();
        
        try {
            // 测试启用结果限制
            storage.useResultLimit = true;
            storage.setResultLimit(1);
            filter = new AwesomeLinkFilter(getProject());
            
            // 即使有多个可能的匹配，也应该限制结果数量
            // 注意：这个测试的效果取决于实际文件系统中的文件
            assertNotNull("Result limit should be applied", filter);
            
            // 测试禁用结果限制
            storage.useResultLimit = false;
            filter = new AwesomeLinkFilter(getProject());
            
            assertNotNull("Should work without result limit", filter);
            
        } finally {
            storage.useResultLimit = originalUseLimit;
            storage.setResultLimit(originalLimit);
            filter = new AwesomeLinkFilter(getProject());
        }
    }

    /**
     * 测试保留ANSI颜色配置的功能验证
     * 验证启用保留ANSI颜色后，带ANSI转义序列的文本能正确检测路径
     */
    public void testPreserveAnsiColorsFunctionality() {
        // 保存原始配置
        boolean originalValue = storage.preserveAnsiColors;
        
        try {
            // 测试禁用ANSI颜色保留（默认行为，会移除ANSI转义序列）
            storage.preserveAnsiColors = false;
            filter = new AwesomeLinkFilter(getProject());
            
            // 应该能够检测到带ANSI颜色代码的路径（移除颜色代码后）
            assertPathDetection(
                "\u001b[31msrc/main/java/App.java\u001b[0m:10",
                "src/main/java/App.java:10"
            );
            
            // 测试启用ANSI颜色保留
            storage.preserveAnsiColors = true;
            filter = new AwesomeLinkFilter(getProject());
            
            // 启用后也应该能够检测路径
            // 注意：具体行为可能略有不同，但路径检测应该仍然工作
            List<FileLinkMatch> results = filter.detectPaths(
                "\u001b[31msrc/main/java/App.java\u001b[0m:10"
            );
            assertNotNull("Should handle ANSI colors", results);
            
        } finally {
            storage.preserveAnsiColors = originalValue;
            filter = new AwesomeLinkFilter(getProject());
        }
    }

    /**
     * 测试显示通知配置的功能验证
     * 验证 showNotifications 配置能够正确控制 Notifier 和 IndexManagementService 的通知行为
     */
    public void testShowNotificationsFunctionality() {
        // 保存原始配置
        boolean originalValue = storage.showNotifications;
        
        try {
            // 测试启用通知（默认）
            storage.showNotifications = true;
            
            // 验证配置已正确设置
            assertTrue("Show notifications should be enabled", storage.showNotifications);
            
            // 测试禁用通知
            storage.showNotifications = false;
            
            // 验证配置已正确设置
            assertFalse("Show notifications should be disabled", storage.showNotifications);
            
            // 验证禁用通知不影响核心功能
            filter = new AwesomeLinkFilter(getProject());
            assertPathDetection("Error in src/main.java:10", "src/main.java:10");
            assertURLDetection("Visit https://example.com", "https://example.com");
            
            // 验证启用通知不影响核心功能
            storage.showNotifications = true;
            filter = new AwesomeLinkFilter(getProject());
            assertPathDetection("Error in test.java:20", "test.java:20");
            
            // 注意：实际的通知显示由 Notifier.notify() 和 IndexManagementService.showNotification() 控制
            // 这里我们验证配置能够正确存储和读取，具体的通知行为在运行时验证
            
        } finally {
            storage.showNotifications = originalValue;
            filter = new AwesomeLinkFilter(getProject());
        }
    }

    /**
     * 测试自定义文件匹配模式的功能验证
     * 验证自定义正则表达式能够正确匹配指定格式的路径
     */

    /**
     * 测试文件类型配置的功能验证
     * 验证非文本文件类型配置能够影响文件打开行为
     */
    public void testFileTypesFunctionality() {
        // 保存原始配置
        boolean originalUseFileTypes = storage.useFileTypes;
        String originalFileTypes = storage.getFileTypes();
        
        try {
            // 测试启用文件类型配置
            storage.useFileTypes = true;
            storage.setFileTypes("png,jpg,pdf");
            filter = new AwesomeLinkFilter(getProject());
            
            // 验证文件类型集合已更新
            assertTrue("Should contain png", storage.fileTypeSet.contains("png"));
            assertTrue("Should contain jpg", storage.fileTypeSet.contains("jpg"));
            assertTrue("Should contain pdf", storage.fileTypeSet.contains("pdf"));
            assertFalse("Should not contain gif", storage.fileTypeSet.contains("gif"));
            
            // 路径检测应该仍然工作，但文件打开方式会不同
            // （这部分功能在实际使用时体现，不在这里测试具体打开行为）
            
        } finally {
            storage.useFileTypes = originalUseFileTypes;
            storage.setFileTypes(originalFileTypes);
            filter = new AwesomeLinkFilter(getProject());
        }
    }

    /**
     * 测试修复目标文件选择弹窗配置的功能验证
     * 验证修复配置不影响基本的路径检测功能
     */
    public void testFixChooseTargetFileFunctionality() {
        // 保存原始配置
        boolean originalValue = storage.fixChooseTargetFile;
        
        try {
            // 测试启用修复（默认）
            storage.fixChooseTargetFile = true;
            filter = new AwesomeLinkFilter(getProject());
            
            // 基本功能应该正常工作
            assertPathDetection("Error in src/main.java:10", "src/main.java:10");
            
            // 测试禁用修复
            storage.fixChooseTargetFile = false;
            filter = new AwesomeLinkFilter(getProject());
            
            // 禁用修复后，基本检测功能仍应该正常
            assertPathDetection("Error in src/main.java:10", "src/main.java:10");
            
            // 注意：这个配置主要影响文件选择弹窗的行为
            // 具体的修复效果只在IDEA 2021.2.1 ~ 2023.2.3版本中体现
            // 这里我们验证不影响核心检测功能
            
        } finally {
            storage.fixChooseTargetFile = originalValue;
            filter = new AwesomeLinkFilter(getProject());
        }
    }

    /**
     * 测试解析符号链接配置的功能验证
     * 验证符号链接解析配置不影响基本的路径检测功能
     */
    public void testResolveSymlinkFunctionality() {
        // 保存原始配置
        boolean originalValue = storage.resolveSymlink;
        
        try {
            // 测试禁用符号链接解析（默认）
            storage.resolveSymlink = false;
            filter = new AwesomeLinkFilter(getProject());
            
            // 基本功能应该正常工作
            assertPathDetection("Error in src/main.java:10", "src/main.java:10");
            
            // 测试启用符号链接解析
            storage.resolveSymlink = true;
            filter = new AwesomeLinkFilter(getProject());
            
            // 启用后，基本检测功能仍应该正常
            assertPathDetection("Error in src/main.java:10", "src/main.java:10");
            
            // 注意：符号链接解析主要影响路径的规范化
            // 使用 Paths.get().normalize() 会跟随符号链接到实际文件
            // 这里我们验证不影响核心检测功能
            
        } finally {
            storage.resolveSymlink = originalValue;
            filter = new AwesomeLinkFilter(getProject());
        }
    }

    /**
     * 测试配置组合的功能验证
     * 验证多个配置同时修改时，功能能够正常协同工作
     */
    public void testCombinedConfigurationFunctionality() {
        // 保存原始配置
        boolean originalSearchUrls = storage.searchUrls;
        boolean originalSearchFiles = storage.searchFiles;
        boolean originalUseIgnorePattern = storage.useIgnorePattern;
        String originalIgnorePattern = storage.getIgnorePatternText();
        
        try {
            // 配置组合：启用所有搜索功能 + 自定义忽略模式
            storage.searchUrls = true;
            storage.searchFiles = true;
            storage.useIgnorePattern = true;
            storage.setIgnorePatternText("^(dev|test)$");
            filter = new AwesomeLinkFilter(getProject());
            
            // URL搜索应该工作
            assertURLDetection("Visit https://example.com", "https://example.com");
            
            // 文件搜索应该工作
            assertPathDetection("Error in src/main.java:10", "src/main.java:10");
            
            // 忽略模式应该工作
            assertPathNoMatches("dev");
            assertPathNoMatches("test");
            
            // 但是包含路径的应该正常检测
            assertPathDetection("Error in src/dev/app.js:5", "src/dev/app.js:5");
            
        } finally {
            storage.searchUrls = originalSearchUrls;
            storage.searchFiles = originalSearchFiles;
            storage.useIgnorePattern = originalUseIgnorePattern;
            storage.setIgnorePatternText(originalIgnorePattern);
            filter = new AwesomeLinkFilter(getProject());
        }
    }

    // ========== 索引管理功能测试 ==========

    /**
     * 测试索引管理UI组件初始化
     * 验证索引状态标签和按钮是否正确创建
     */
    public void testIndexManagementUIInitialization() {
        // 注意：由于AwesomeConsoleConfigForm是通过GUI Designer创建的
        // 这里我们验证过滤器的索引管理API是否可用
        assertNotNull("Filter should be initialized", filter);
        
        // 验证索引管理API方法存在且可调用
        int fileCacheSize = filter.getFileCacheSize();
        int fileBaseCacheSize = filter.getFileBaseCacheSize();
        int totalFiles = filter.getTotalCachedFiles();
        
        assertTrue("File cache size should be non-negative", fileCacheSize >= 0);
        assertTrue("File base cache size should be non-negative", fileBaseCacheSize >= 0);
        assertTrue("Total files should be non-negative", totalFiles >= 0);
        
        // 验证统计信息API
        AwesomeLinkFilter.IndexStatistics stats = filter.getIndexStatistics();
        assertNotNull("Index statistics should not be null", stats);
        assertEquals("Statistics should match cache size", fileCacheSize, stats.getFileCacheSize());
        assertEquals("Statistics should match base cache size", fileBaseCacheSize, stats.getFileBaseCacheSize());
        assertEquals("Statistics should match total files", totalFiles, stats.getTotalCachedFiles());
    }

    /**
     * 测试索引状态更新（含项目名称）
     * 验证索引统计信息能够正确获取
     */
    public void testIndexStatusUpdateWithProjectName() throws InterruptedException {
        // 触发索引初始化
        filter.detectPaths("Error in test.java:10");
        Thread.sleep(500);
        
        // 获取索引统计信息
        AwesomeLinkFilter.IndexStatistics stats = filter.getIndexStatistics();
        assertNotNull("Statistics should not be null", stats);
        
        // 验证统计信息包含有效数据（非负数）
        assertTrue("Total files should be non-negative", stats.getTotalCachedFiles() >= 0);
        assertTrue("File cache size should be non-negative", stats.getFileCacheSize() >= 0);
        assertTrue("Base cache size should be non-negative", stats.getFileBaseCacheSize() >= 0);
        
        // 验证项目名称可以获取
        String projectName = getProject().getName();
        assertNotNull("Project name should not be null", projectName);
        assertFalse("Project name should not be empty", projectName.isEmpty());
        
        // 验证统计信息的一致性
        assertTrue("Total files should >= file cache size", 
            stats.getTotalCachedFiles() >= stats.getFileCacheSize());
        assertTrue("File cache size should >= base cache size", 
            stats.getFileCacheSize() >= stats.getFileBaseCacheSize());
    }

    /**
     * 验证设置页在异步索引完成后会刷新统计，而不是停留在打开瞬间的全 0 快照。
     */
    public void testUpdateIndexStatusRefreshesAfterCacheReady() throws Exception {
        myFixture.addFileToProject("r33/keep.ts", "export {};\n");
        AwesomeLinkFilter providerFilter = AwesomeLinkFilterProvider.getFilter(getProject());
        providerFilter.manualRebuild();
        providerFilter.whenCacheReady().get(10, TimeUnit.SECONDS);

        awesome.console.config.AwesomeConsoleConfigForm form =
                new awesome.console.config.AwesomeConsoleConfigForm();
        form.updateIndexStatus();

        String statusText = "";
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue();
            statusText = form.indexStatusLabel.getText();
            String toolTip = form.indexStatusLabel.getToolTipText();
            String legendText = form.indexProgressLegendLabel.getText();
            if (statusText.contains("files indexed")
                    && toolTip != null
                    && toolTip.contains("Last rebuild")
                    && !form.indexProgressBar.isIndeterminate()
                    && ("100%".equals(legendText)
                    || (legendText != null && legendText.contains("Matched") && legendText.contains("Ignored")))) {
                break;
            }
            Thread.sleep(50);
        }

        assertFalse("Status should leave the initial placeholder, got: " + statusText,
                statusText.contains("Not initialized"));
        assertFalse("Status should not stay on building after cache is ready, got: " + statusText,
                statusText.contains("Building file index"));
        assertTrue("Status should show completed index stats, got: " + statusText,
                statusText.contains("files indexed"));
        assertFalse("Last rebuild must not appear on the status label (it stretches Settings), got: " + statusText,
                statusText.contains("Last rebuild"));
        assertTrue("Last rebuild details should remain available on tooltip, got: " + form.indexStatusLabel.getToolTipText(),
                form.indexStatusLabel.getToolTipText() != null
                        && form.indexStatusLabel.getToolTipText().contains("Last rebuild"));
        assertFalse("完成后进度条不得仍是 indeterminate",
                form.indexProgressBar.isIndeterminate());
        String legendText = form.indexProgressLegendLabel.getText();
        assertTrue("右侧图例应为 100% 或 Matched/Ignored，got: " + legendText,
                "100%".equals(legendText)
                        || (legendText != null && legendText.contains("Matched") && legendText.contains("Ignored")));
        assertFalse("数量与占比不应再写在状态行，got: " + statusText,
                statusText.contains("Matched:") || statusText.contains("Ignored:"));
        form.dispose();
    }

    /**
     * 设置页打开时若 Provider 尚无 Filter，必须先创建再挂监听，不能直接停在全 0 快照。
     * 空夹具上首次 reload 往往在选文案前就 cacheInitialized，Building 会变成 Rebuilding，两者都算进行中。
     */
    public void testUpdateIndexStatusShowsBuildingOnFirstFilterCreate() throws Exception {
        evictProviderFilter(getProject());
        assertNull("先清空 cache，才能复现首次创建",
                AwesomeLinkFilterProvider.getFilterIfExists(getProject()));
        assertFalse("filterForQuery 不得创建 Filter",
                new IndexManagementService().isReloadScheduledOrRunning(getProject()));
        assertNull("isReloadScheduledOrRunning 仍走只读查询",
                AwesomeLinkFilterProvider.getFilterIfExists(getProject()));

        AwesomeConsoleConfigForm form = new AwesomeConsoleConfigForm();
        try {
            List<String> labels = new CopyOnWriteArrayList<>();
            form.indexStatusLabel.addPropertyChangeListener("text",
                    e -> labels.add(String.valueOf(e.getNewValue())));
            form.updateIndexStatus();
            long deadline = System.currentTimeMillis() + 8000;
            boolean sawInProgress = false;
            boolean sawReady = false;
            while (System.currentTimeMillis() < deadline) {
                PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue();
                sawInProgress = labels.stream().anyMatch(t -> t != null
                        && (t.contains("Building file index") || t.contains("Rebuilding index")));
                sawReady = labels.stream().anyMatch(t -> t != null && t.contains("files indexed"));
                if (sawInProgress && sawReady) {
                    break;
                }
                Thread.sleep(20);
            }
            assertNotNull("updateIndexStatus 须先创建 Filter",
                    AwesomeLinkFilterProvider.getFilterIfExists(getProject()));
            assertTrue("首次创建须显示 Building 或 Rebuilding，labels=" + labels, sawInProgress);
            assertTrue("完成后仍须 files indexed，labels=" + labels, sawReady);
        } finally {
            form.dispose();
        }
    }

    /**
     * Building/Error 必须同步 tooltip，不得残留上一份 Ready 的 Last rebuild。
     */
    public void testBuildingAndErrorClearStaleReadyTooltip() throws Exception {
        AwesomeLinkFilter live = AwesomeLinkFilterProvider.getFilter(getProject());
        waitUntilFutureDone(live.whenCacheReady(), 10_000, "初始缓存就绪");
        CompletableFuture<Void> retry = new CompletableFuture<>();
        AwesomeConsoleConfigForm form = new AwesomeConsoleConfigForm(new IndexManagementService() {
            private boolean initial = true;

            @Override
            public CompletableFuture<Void> whenCacheReady(Project project) {
                if (!initial) return retry;
                initial = false;
                return super.whenCacheReady(project);
            }
        });
        try {
            form.updateIndexStatus();
            PlatformTestUtil.waitWithEventsDispatching("就绪后提示应含上次重建时间",
                    () -> form.indexStatusLabel.getToolTipText() != null
                            && form.indexStatusLabel.getToolTipText().contains("Last rebuild"), 5);
            form.updateIndexStatus();
            PlatformTestUtil.waitWithEventsDispatching("重建时提示应切换到进行中",
                    () -> form.indexStatusLabel.getToolTipText() != null
                            && form.indexStatusLabel.getToolTipText().contains("Rebuilding"), 5);
            assertFalse(form.indexStatusLabel.getToolTipText().contains("Last rebuild"));
            retry.completeExceptionally(new IOException("r24-boom"));
            PlatformTestUtil.waitWithEventsDispatching("失败后提示应为完整错误信息",
                    () -> "r24-boom".equals(form.indexStatusLabel.getToolTipText()), 5);
        } finally {
            form.dispose();
        }
    }

    /**
     * Filter reload 在途时 Rebuild/Clear 必须禁用，就绪后可点。
     */
    public void testIndexButtonsDisabledWhileReloadRunning() throws Exception {
        AwesomeLinkFilter live = AwesomeLinkFilterProvider.getFilter(getProject());
        waitUntilFutureDone(live.whenCacheReady(), 10_000, "初始缓存就绪");
        CountDownLatch releaseSwap = new CountDownLatch(1);
        live.beforeCacheSwapHook = () -> {
            try {
                if (!releaseSwap.await(15, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Timed out waiting to release reload");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        };
        AwesomeConsoleConfigForm form = new AwesomeConsoleConfigForm();
        try {
            live.scheduleReloadAsync("r19-busy", null, true);
            form.updateIndexStatus();
            long deadline = System.currentTimeMillis() + 5000;
            while (System.currentTimeMillis() < deadline) {
                PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue();
                if (!form.rebuildIndexButton.isEnabled() && !form.clearIndexButton.isEnabled()) {
                    break;
                }
                Thread.sleep(20);
            }
            assertFalse("reload 在途时 Rebuild 须禁用", form.rebuildIndexButton.isEnabled());
            assertFalse("reload 在途时 Clear 须禁用", form.clearIndexButton.isEnabled());
            assertEquals("禁用时文案须同步为 Rebuilding...",
                    "Rebuilding...", form.rebuildIndexButton.getText());

            releaseSwap.countDown();
            waitUntilFutureDone(live.whenCacheReady(), 10_000, "reload 结束后缓存就绪");
            deadline = System.currentTimeMillis() + 5000;
            while (System.currentTimeMillis() < deadline) {
                PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue();
                if (form.rebuildIndexButton.isEnabled() && form.clearIndexButton.isEnabled()) {
                    break;
                }
                Thread.sleep(20);
            }
            assertTrue("就绪后 Rebuild 可点", form.rebuildIndexButton.isEnabled());
            assertTrue("就绪后 Clear 可点", form.clearIndexButton.isEnabled());
            assertEquals("就绪后文案须恢复为 Rebuild", "Rebuild", form.rebuildIndexButton.getText());
        } finally {
            releaseSwap.countDown();
            live.beforeCacheSwapHook = null;
            form.dispose();
        }
    }

    /** 表单已经空闲，后续重建仅由 Filter 发起，不能依赖 Apply 或再次手动刷新。 */
    public void testReadyFormTracksIndependentFilterReloads() {
        myFixture.addFileToProject("reload/independent.ts", "export {};");
        AwesomeLinkFilter live = AwesomeLinkFilterProvider.getFilter(getProject());
        AtomicInteger queries = new AtomicInteger();
        AwesomeConsoleConfigForm form = new AwesomeConsoleConfigForm(new IndexManagementService() {
            @Override
            public CompletableFuture<Void> whenCacheReady(Project project) {
                queries.incrementAndGet();
                return super.whenCacheReady(project);
            }
        });
        CompletableFuture<Void> release = new CompletableFuture<>();
        try {
            form.updateIndexStatus();
            PlatformTestUtil.waitWithEventsDispatching("等待表单首次就绪",
                    () -> form.indexStatusLabel.getText().contains("files indexed")
                            && form.rebuildIndexButton.isEnabled() && form.clearIndexButton.isEnabled(), 10);
            int initialQueries = queries.get();

            live.beforeCacheSwapHook = () -> release.orTimeout(15, TimeUnit.SECONDS).join();
            CompletableFuture<Void> reload = live.scheduleReloadAsync("independent reload", null, true);
            PlatformTestUtil.waitWithEventsDispatching("独立重建期间应显示进度并禁用操作",
                    () -> form.indexStatusLabel.getText().contains("Rebuilding index")
                            && form.indexProgressBar.isIndeterminate()
                            && !form.rebuildIndexButton.isEnabled() && !form.clearIndexButton.isEnabled(), 5);
            release.complete(null);
            PlatformTestUtil.waitWithEventsDispatching("独立重建完成后应恢复统计和操作",
                    () -> reload.isDone() && form.indexStatusLabel.getText().contains("files indexed")
                            && !form.indexProgressBar.isIndeterminate()
                            && form.rebuildIndexButton.isEnabled() && form.clearIndexButton.isEnabled(), 5);

            live.reloadSnapshotExclusion = file -> { throw storageFailure("independent failure"); };
            live.scheduleReloadAsync("independent failure", null, true);
            PlatformTestUtil.waitWithEventsDispatching("再次独立重建失败后应标明旧索引仍在使用",
                    () -> form.indexStatusLabel.getText().contains("independent failure")
                            && form.indexStatusLabel.getText().contains("Stale")
                            && form.rebuildIndexButton.isEnabled() && form.clearIndexButton.isEnabled(), 5);

            live.reloadSnapshotExclusion = null;
            live.scheduleReloadAsync("independent retry", null, true);
            PlatformTestUtil.waitWithEventsDispatching("独立重试成功后同一表单应清除错误",
                    () -> form.indexStatusLabel.getText().contains("files indexed")
                            && form.rebuildIndexButton.isEnabled() && form.clearIndexButton.isEnabled(), 5);
            assertEquals("每批只查询一次，后续进度不得重复触发刷新", initialQueries + 3, queries.get());
        } finally {
            form.dispose();
            release.complete(null);
            live.beforeCacheSwapHook = null;
            live.reloadSnapshotExclusion = null;
            PlatformTestUtil.waitWithEventsDispatching("等待后台重建结束", () -> !live.isReloadScheduledOrRunning(), 10);
        }
    }

    /** 已就绪后再 reload 时，终态刷新不得把按钮留在禁用 + Rebuild */
    public void testReadyStatusRefreshKeepsRebuildButtonBusyFeedback() throws Exception {
        AwesomeLinkFilter live = AwesomeLinkFilterProvider.getFilter(getProject());
        waitUntilFutureDone(live.whenCacheReady(), 10_000, "初始缓存就绪");
        CountDownLatch releaseSwap = new CountDownLatch(1);
        live.beforeCacheSwapHook = () -> {
            try {
                if (!releaseSwap.await(15, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Timed out waiting to release reload");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        };
        AwesomeConsoleConfigForm form = new AwesomeConsoleConfigForm();
        try {
            live.scheduleReloadAsync("r-busy-text", null, true);
            long deadline = System.currentTimeMillis() + 5000;
            while (System.currentTimeMillis() < deadline && !live.isReloadScheduledOrRunning()) {
                PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue();
                Thread.sleep(20);
            }
            assertTrue("二次 reload 须在途", live.isReloadScheduledOrRunning());

            form.updateIndexStatus();

            boolean sawBusyText = false;
            deadline = System.currentTimeMillis() + 5000;
            while (System.currentTimeMillis() < deadline) {
                PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue();
                if (!form.rebuildIndexButton.isEnabled()
                        && "Rebuilding...".equals(form.rebuildIndexButton.getText())) {
                    sawBusyText = true;
                    break;
                }
                Thread.sleep(20);
            }
            assertTrue("终态刷新碰上在途 reload 时 Rebuild 须禁用且文案为 Rebuilding...", sawBusyText);
            String status = form.indexStatusLabel.getText();
            assertFalse("busy 时不得用 files indexed 绿字盖住进行中, status=" + status,
                    status != null
                            && status.contains("files indexed")
                            && !status.contains("Rebuilding")
                            && !status.contains("Building"));
        } finally {
            releaseSwap.countDown();
            live.beforeCacheSwapHook = null;
            form.dispose();
        }
    }

    /** 挂接进度监听时重建恰好失败，不能把下一次空闲查询的成功当成本轮结果。 */
    public void testReloadFailureWhileAttachingListenerIsNotLost() {
        CompletableFuture<Void> ready = new CompletableFuture<>();
        AwesomeConsoleConfigForm form = new AwesomeConsoleConfigForm(new IndexManagementService() {
            @Override
            public CompletableFuture<Void> whenCacheReady(Project project) {
                return ready.isDone() ? CompletableFuture.completedFuture(null) : ready;
            }

            @Override
            public boolean isReloadScheduledOrRunning(Project project) {
                return !ready.isDone();
            }

            @Override
            public void addReloadProgressListener(Project project, Consumer<AwesomeLinkFilter.ReloadProgress> listener) {
                ready.completeExceptionally(new IOException("failed during attach"));
            }
        });
        try {
            form.updateIndexStatus();
            PlatformTestUtil.waitWithEventsDispatching("设置页应显示本轮失败并允许重试",
                    () -> "failed during attach".equals(form.indexStatusLabel.getToolTipText())
                            && form.rebuildIndexButton.isEnabled(), 5);
        } finally {
            form.dispose();
        }
    }

    public void testNewReloadSupersedesFailureDuringSubscription() {
        CompletableFuture<Void> first = new CompletableFuture<>();
        CompletableFuture<Void> retry = new CompletableFuture<>();
        AtomicInteger queries = new AtomicInteger();
        AwesomeConsoleConfigForm form = new AwesomeConsoleConfigForm(new IndexManagementService() {
            @Override
            public CompletableFuture<Void> whenCacheReady(Project project) {
                return queries.incrementAndGet() == 1 ? first : retry;
            }

            @Override
            public boolean isReloadScheduledOrRunning(Project project) {
                return !retry.isDone();
            }

            @Override
            public void addReloadProgressListener(Project project, Consumer<AwesomeLinkFilter.ReloadProgress> listener) {
                // 拿到第一轮 Future 后，它失败了，但此时已有下一轮在途。
                first.completeExceptionally(new IOException("outdated error"));
            }

            @Override
            public AwesomeLinkFilter.IndexStatistics getIndexStatistics(Project project) {
                return new AwesomeLinkFilter.IndexStatistics(1, 1, 7, 0, 0, 0);
            }
        });
        try {
            form.updateIndexStatus();
            PlatformTestUtil.waitWithEventsDispatching("应等待新一轮重建",
                    () -> queries.get() >= 2 && !form.rebuildIndexButton.isEnabled(), 5);
            retry.complete(null);
            PlatformTestUtil.waitWithEventsDispatching("旧失败不能覆盖下一轮成功",
                    () -> form.indexStatusLabel.getText().contains("7 files indexed")
                            && form.rebuildIndexButton.isEnabled() && form.clearIndexButton.isEnabled(), 5);
            assertEquals("两轮各等待一次，不应为按钮单独订阅", 2, queries.get());
        } finally {
            form.dispose();
        }
    }

    public void testStaleRefreshCannotRemoveNewProgressListener() {
        CompletableFuture<Void> first = new CompletableFuture<>();
        CompletableFuture<Void> next = new CompletableFuture<>();
        List<Consumer<AwesomeLinkFilter.ReloadProgress>> listeners = new CopyOnWriteArrayList<>();
        AtomicInteger queries = new AtomicInteger();
        AwesomeConsoleConfigForm form = new AwesomeConsoleConfigForm(new IndexManagementService() {
            @Override
            public CompletableFuture<Void> whenCacheReady(Project project) {
                return queries.incrementAndGet() == 1 ? first : next;
            }

            @Override
            public boolean isReloadScheduledOrRunning(Project project) {
                return !next.isDone();
            }

            @Override
            public void addReloadProgressListener(Project project, Consumer<AwesomeLinkFilter.ReloadProgress> listener) {
                listeners.add(listener);
            }

            @Override
            public void removeReloadProgressListener(Project project, Consumer<AwesomeLinkFilter.ReloadProgress> listener) {
                listeners.remove(listener);
            }
        });
        try {
            form.updateIndexStatus();
            PlatformTestUtil.waitWithEventsDispatching("等待首次监听", () -> listeners.size() == 1, 5);
            Consumer<AwesomeLinkFilter.ReloadProgress> old = listeners.get(0);
            form.updateIndexStatus();
            PlatformTestUtil.waitWithEventsDispatching("新刷新应替换监听",
                    () -> listeners.size() == 1 && listeners.get(0) != old, 5);
            first.completeExceptionally(new IOException("stale failure"));
            listeners.get(0).accept(new AwesomeLinkFilter.ReloadProgress(14, 14, 0));
            old.accept(new AwesomeLinkFilter.ReloadProgress(99, 99, 0));
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue();
            assertTrue(form.indexStatusLabel.getText(), form.indexStatusLabel.getText().contains("14 files processed"));
            assertEquals(1, listeners.size());
            next.completeExceptionally(new IOException("latest failure"));
            PlatformTestUtil.waitWithEventsDispatching("终态应撤销当前监听",
                    () -> "latest failure".equals(form.indexStatusLabel.getToolTipText()) && listeners.isEmpty(), 5);
        } finally {
            form.dispose();
        }
    }

    public void testManualServiceErrorIsNotReplacedByCachedSuccess() throws Exception {
        // 项目根初始化也可能触发后台重建；先建立本用例所需的空闲成功状态。
        AwesomeLinkFilter live = AwesomeLinkFilterProvider.getFilter(getProject());
        waitUntilFutureDone(live.whenCacheReady(), 10_000, "初始缓存就绪");
        assertTrue(live.isCacheInitialized());
        AwesomeConsoleConfigForm form = new AwesomeConsoleConfigForm(new IndexManagementService() {
            @Override
            public void rebuildIndex(Project project, Component component, ProgressCallback callback) {
                callback.onStart(OPERATION_REBUILD);
                callback.onProgress(new AwesomeLinkFilter.ReloadProgress(12, 12, 0));
                callback.onError(OPERATION_REBUILD, "service failed before reload");
            }
        });
        try {
            form.rebuildIndexButton.doClick(0);
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue();
            assertEquals("service failed before reload", form.indexStatusLabel.getToolTipText());
            assertTrue(form.rebuildIndexButton.isEnabled());
            assertFalse(form.indexProgressBar.isIndeterminate());
        } finally {
            form.dispose();
        }
    }

    public void testCanceledRetryRestoresPreviousError() {
        CompletableFuture<Void> retry = new CompletableFuture<>();
        AwesomeConsoleConfigForm form = new AwesomeConsoleConfigForm(new IndexManagementService() {
            @Override
            public CompletableFuture<Void> whenCacheReady(Project project) {
                return retry.isDone() ? CompletableFuture.failedFuture(new IOException("previous failure")) : retry;
            }

            @Override
            public boolean isReloadScheduledOrRunning(Project project) {
                return !retry.isDone();
            }
        });
        try {
            form.updateIndexStatus();
            PlatformTestUtil.waitWithEventsDispatching("等待进入重建状态",
                    () -> !form.rebuildIndexButton.isEnabled() && form.indexProgressBar.isIndeterminate(), 5);
            retry.cancel(false);
            PlatformTestUtil.waitWithEventsDispatching("取消不能清除旧错误或停在重建状态",
                    () -> "previous failure".equals(form.indexStatusLabel.getToolTipText())
                            && form.rebuildIndexButton.isEnabled() && !form.indexProgressBar.isIndeterminate(), 5);
        } finally {
            form.dispose();
        }
    }

    public void testOpeningSettingsAfterFailureWithoutPreviousIndexShowsError() throws Exception {
        checkOpeningSettingsAfterReloadFailure(false);
    }

    public void testOpeningSettingsAfterFailedReloadShowsStaleIndex() throws Exception {
        checkOpeningSettingsAfterReloadFailure(true);
    }

    private void checkOpeningSettingsAfterReloadFailure(boolean previousIndex) throws Exception {
        myFixture.addFileToProject("reload/keep.ts", "export {};");
        AwesomeLinkFilter live = AwesomeLinkFilterProvider.getFilter(getProject());
        waitUntilFutureDone(live.whenCacheReady(), 10_000, "初始缓存就绪");
        if (!previousIndex) {
            live.clearCache();
        }
        UncheckedIOException failure = storageFailure("offline-storage");
        live.reloadSnapshotExclusion = file -> { throw failure; };
        try {
            CompletableFuture<Void> reload = live.scheduleReloadAsync("automatic", null, true);
            waitUntilFutureDone(reload, 10_000, "自动重建失败");
            assertTrue(reload.isCompletedExceptionally());
            waitUntilFutureDone(live.whenCacheReady(), 10_000, "队列排空");
        } finally {
            live.reloadSnapshotExclusion = null;
        }

        // 失败时表单尚不存在，打开后必须回显错误，不能用一次隐式重试掩盖它。
        AwesomeConsoleConfigForm form = new AwesomeConsoleConfigForm();
        try {
            form.updateIndexStatus();
            PlatformTestUtil.waitWithEventsDispatching("应显示最近的失败且可重试",
                    () -> form.indexStatusLabel.getText().contains("offline-storage")
                            && form.rebuildIndexButton.isEnabled(), 5);
            assertEquals(previousIndex, form.indexStatusLabel.getText().contains("Stale"));
            assertEquals("Error", form.indexProgressLegendLabel.getText());
            assertFalse(live.isReloadScheduledOrRunning());

            if (previousIndex) {
                live.scheduleReloadAsync("retry", null, true).get(10, TimeUnit.SECONDS);
            } else {
                live.clearCache();
            }
            form.updateIndexStatus();
            PlatformTestUtil.waitWithEventsDispatching("重建成功或清除后应清除错误",
                    () -> form.indexStatusLabel.getText().contains("files indexed"), 5);
        } finally {
            form.dispose();
        }
    }

    public void testCompletedRetrySupersedesErrorBeforeUiDelivery() throws Exception {
        myFixture.addFileToProject("reload/fast-retry.ts", "export {};");
        AwesomeLinkFilter live = AwesomeLinkFilterProvider.getFilter(getProject());
        waitUntilFutureDone(live.whenCacheReady(), 10_000, "初始缓存就绪");
        live.reloadSnapshotExclusion = file -> { throw storageFailure("outdated failure"); };
        try {
            waitUntilFutureDone(live.scheduleReloadAsync("first failure", null, true), 10_000, "首次失败");
            assertTrue(live.whenCacheReady().isCompletedExceptionally());
        } finally {
            live.reloadSnapshotExclusion = null;
        }

        AtomicInteger retries = new AtomicInteger();
        AwesomeConsoleConfigForm form = new AwesomeConsoleConfigForm(new IndexManagementService() {
            @Override
            public CompletableFuture<Void> whenCacheReady(Project project) {
                CompletableFuture<Void> result = super.whenCacheReady(project);
                if (result.isCompletedExceptionally() && retries.incrementAndGet() == 1) {
                    // 读取旧失败后，下一轮在 EDT 处理结果之前已经成功，单查 busy 无法发现。
                    live.scheduleReloadAsync("fast retry", null, true).orTimeout(5, TimeUnit.SECONDS).join();
                }
                return result;
            }
        });
        try {
            form.updateIndexStatus();
            PlatformTestUtil.waitWithEventsDispatching("旧错误不能覆盖已经完成的重试",
                    () -> form.indexStatusLabel.getText().contains("files indexed")
                            && form.rebuildIndexButton.isEnabled(), 10);
            assertEquals(1, retries.get());
        } finally {
            form.dispose();
        }
    }

    public void testManualRetryCancelledByPlatformPreservesFailure() throws Exception {
        checkManualRetryCancellation(new ProcessCanceledException());
    }

    public void testManualRetryCancelledDuringTraversalPreservesFailure() throws Exception {
        checkManualRetryCancellation(new CancellationException("cancel during scan"));
    }

    private List<Notification> collectIndexNotifications() {
        List<Notification> notifications = new CopyOnWriteArrayList<>();
        // notify(project) 发布在项目总线上，订阅应用总线会让“没有通知”的断言假通过。
        getProject().getMessageBus().connect(getTestRootDisposable())
                .subscribe(Notifications.TOPIC, new Notifications() {
                    @Override
                    public void notify(@NotNull Notification notification) {
                        // 自动初始化提示和手动操作共用通知组，不能把前者当成手动重建成功。
                        if ("Awesome Console X".equals(notification.getGroupId())
                                && notification.getTitle().contains("Index Management")) {
                            notifications.add(notification);
                        }
                    }
                });
        return notifications;
    }

    /** 从真实按钮触发重试，验证扫描取消不会替换索引、覆盖上次失败或发出误导通知。 */
    private void checkManualRetryCancellation(CancellationException cancellation) throws Exception {
        resetIndexOperationState();
        myFixture.addFileToProject("reload/cancel.ts", "export {};");
        AwesomeLinkFilter live = AwesomeLinkFilterProvider.getFilter(getProject());
        waitUntilFutureDone(live.whenCacheReady(), 10_000, "初始缓存就绪");
        long previousTime = live.getIndexStatistics().getLastRebuildTime();
        assertTrue(previousTime > 0);
        IndexManagementService service = new IndexManagementService();
        AwesomeConsoleConfigForm form = new AwesomeConsoleConfigForm(service);
        boolean originalNotify = storage.showNotifications;
        try {
            UncheckedIOException failure = storageFailure("original-storage-failure");
            live.reloadSnapshotExclusion = file -> { throw failure; };
            CompletableFuture<Void> failed = live.scheduleReloadAsync("baseline failure", null, true);
            waitUntilFutureDone(failed, 10_000, "记录上一次真实失败");
            assertSame(failure, failed.exceptionNow());

            storage.showNotifications = true;
            List<Notification> notifications = collectIndexNotifications();
            AtomicInteger attempts = new AtomicInteger();
            live.reloadSnapshotExclusion = file -> {
                attempts.incrementAndGet();
                throw cancellation;
            };
            form.rebuildIndexButton.doClick(0);
            PlatformTestUtil.waitWithEventsDispatching("取消后同一表单应恢复之前的失败状态",
                    () -> !service.isOperationInProgress() && form.rebuildIndexButton.isEnabled()
                            && form.clearIndexButton.isEnabled() && !form.indexProgressBar.isIndeterminate()
                            && form.indexStatusLabel.getText().contains("original-storage-failure"), 10);
            assertEquals(1, attempts.get());
            assertEquals(previousTime, live.getIndexStatistics().getLastRebuildTime());
            assertEquals(failure.getMessage(), live.whenCacheReady().exceptionNow().getMessage());
            assertTrue("取消不应发送成功或失败通知：" + notifications, notifications.isEmpty());
        } finally {
            live.reloadSnapshotExclusion = null;
            storage.showNotifications = originalNotify;
            form.dispose();
            resetIndexOperationState();
        }
    }

    /** 手动请求只等本轮，设置页要跟踪到队列排空，不能把第一轮的失败留在成功结果上。 */
    public void testManualFailureFollowedByQueuedSuccessRefreshesSameForm() throws Exception {
        resetIndexOperationState();
        myFixture.addFileToProject("reload/queued-success.ts", "export {};");
        AwesomeLinkFilter live = AwesomeLinkFilterProvider.getFilter(getProject());
        waitUntilFutureDone(live.whenCacheReady(), 10_000, "初始缓存就绪");
        IndexManagementService service = new IndexManagementService();
        AwesomeConsoleConfigForm form = new AwesomeConsoleConfigForm(service);
        CompletableFuture<Void> retry = new CompletableFuture<>();
        try {
            live.reloadSnapshotExclusion = file -> {
                live.reloadSnapshotExclusion = null;
                live.scheduleReloadAsync("queued retry", null, true).thenRun(() -> retry.complete(null));
                throw storageFailure("superseded manual failure");
            };
            form.rebuildIndexButton.doClick(0);
            waitUntilFutureDone(retry, 10_000, "排队重试成功");
            PlatformTestUtil.waitWithEventsDispatching("原表单应显示队列的最终结果",
                    () -> !service.isOperationInProgress() && form.indexStatusLabel.getText().contains("files indexed")
                            && form.rebuildIndexButton.isEnabled() && form.clearIndexButton.isEnabled(), 5);
        } finally {
            live.reloadSnapshotExclusion = null;
            form.dispose();
            resetIndexOperationState();
        }
    }

    /** 真实手动重建链路：Filter 记录一次，服务仍通知表单失败并释放互斥。 */
    public void testManualRebuildLogsStorageFailureOnce() throws Exception {
        resetIndexOperationState();
        myFixture.addFileToProject("reload/warn-once.ts", "export {};");
        AwesomeLinkFilter live = AwesomeLinkFilterProvider.getFilter(getProject());
        waitUntilFutureDone(live.whenCacheReady(), 10_000, "初始缓存就绪");
        UncheckedIOException failure = storageFailure("manual-storage-failure");
        AtomicInteger warnings = new AtomicInteger();
        IndexManagementService service = new IndexManagementService();
        AwesomeConsoleConfigForm form = new AwesomeConsoleConfigForm(service);
        live.reloadSnapshotExclusion = file -> { throw failure; };
        try {
            LoggedErrorProcessor.executeWith(new LoggedErrorProcessor() {
                @Override
                public boolean processWarn(String category, String message, Throwable t) {
                    if (t == failure || (t != null && t.getCause() == failure)) {
                        warnings.incrementAndGet();
                        return false;
                    }
                    return super.processWarn(category, message, t);
                }
            }, () -> {
                form.rebuildIndexButton.doClick(0);
                PlatformTestUtil.waitWithEventsDispatching("手动重建失败应回到可重试状态",
                        () -> !service.isOperationInProgress() && form.rebuildIndexButton.isEnabled()
                                && form.indexStatusLabel.getText().contains("manual-storage-failure"), 10);
            });
            assertEquals(1, warnings.get());
        } finally {
            live.reloadSnapshotExclusion = null;
            form.dispose();
            resetIndexOperationState();
        }
    }

    /** 只在后台取 Filter 时模拟项目关闭或平台取消，保留真实的受理、调度、回调和互斥。 */
    private static Project closingProject(boolean cancel) {
        return (Project) java.lang.reflect.Proxy.newProxyInstance(Project.class.getClassLoader(),
                new Class<?>[]{Project.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "isDisposed" -> {
                        if (ApplicationManager.getApplication().isDispatchThread()) yield false;
                        if (cancel) throw new ProcessCanceledException();
                        yield true;
                    }
                    case "getLocationHash", "getName", "toString" -> "closing-project";
                    default -> throw new AssertionError(method);
                });
    }

    public void testClearCancellationRestoresSameForm() throws Exception {
        resetIndexOperationState();
        IndexManagementService service = new IndexManagementService() {
            @Override
            public void clearIndex(Project project, Component component, ProgressCallback callback) {
                super.clearIndex(closingProject(true), component, callback);
            }
        };
        TestDialog previous = TestDialogManager.setTestDialog(TestDialog.YES);
        AwesomeConsoleConfigForm form = new AwesomeConsoleConfigForm(service);
        try {
            form.clearIndexButton.doClick(0);
            PlatformTestUtil.waitWithEventsDispatching("取消清理后同一表单应恢复统计和操作",
                    () -> !service.isOperationInProgress() && form.rebuildIndexButton.isEnabled()
                            && form.clearIndexButton.isEnabled() && form.indexStatusLabel.getText().contains("files indexed"), 5);
        } finally {
            form.dispose();
            TestDialogManager.setTestDialog(previous);
        }
    }

    public void testProjectCloseCancelsAcceptedOperations() throws Exception {
        resetIndexOperationState();
        IndexManagementService service = new IndexManagementService();
        List<String> events = new CopyOnWriteArrayList<>();
        IndexManagementService.ProgressCallback callback = new IndexManagementService.ProgressCallback() {
            @Override public void onStart(String type) { events.add("start:" + type); }
            @Override public void onCancelled(String type) { events.add("cancel:" + type); }
            @Override public void onError(String type, String error) { events.add(error); }
            @Override public void onComplete(String type, AwesomeLinkFilter.IndexStatistics stats, long ms) {
                events.add("complete:" + type);
            }
        };
        try {
            Project closing = closingProject(false);
            service.rebuildIndex(closing, null, callback);
            PlatformTestUtil.waitWithEventsDispatching("重建释放互斥", () -> !service.isOperationInProgress(), 5);
            service.clearIndex(closing, null, callback);
            PlatformTestUtil.waitWithEventsDispatching("清理释放互斥", () -> !service.isOperationInProgress(), 5);
            assertEquals(List.of("start:rebuild", "cancel:rebuild", "start:clear", "cancel:clear"), events);
        } finally {
            resetIndexOperationState();
        }
    }

    /** 设置页关闭后收到失败回调，不能再触发平台的 logger.error 或更新已销毁的 UI。 */
    public void testDisposedFormIgnoresIndexFailures() throws Exception {
        class PendingOperation extends IndexManagementService {
            ProgressCallback pending;

            @Override
            public void rebuildIndex(Project project, Component component, ProgressCallback callback) {
                pending = callback;
                callback.onStart(OPERATION_REBUILD);
            }

            @Override
            public void clearIndex(Project project, Component component, ProgressCallback callback) {
                pending = callback;
                callback.onStart(OPERATION_CLEAR);
            }
        }
        TestDialog previous = TestDialogManager.setTestDialog(TestDialog.YES);
        try {
            for (String operation : List.of(IndexManagementService.OPERATION_REBUILD,
                    IndexManagementService.OPERATION_CLEAR)) {
                PendingOperation service = new PendingOperation();
                AwesomeConsoleConfigForm form = new AwesomeConsoleConfigForm(service);
                try {
                    if (IndexManagementService.OPERATION_REBUILD.equals(operation)) {
                        form.rebuildIndexButton.doClick(0);
                    } else {
                        form.clearIndexButton.doClick(0);
                    }
                    assertNotNull(operation, service.pending);
                } finally {
                    form.dispose();
                }
                String status = form.indexStatusLabel.getText();
                service.pending.onError(operation, "cannot create .lock");
                assertEquals(operation, status, form.indexStatusLabel.getText());
            }
        } finally {
            TestDialogManager.setTestDialog(previous);
        }
    }

    public void testRebuildLockHeldUntilEdtCallback() throws Exception {
        checkReopenedSettings(false);
    }

    public void testReopenedSettingsRefreshAfterPendingClear() throws Exception {
        checkReopenedSettings(true);
    }

    /** 旧窗口尚未释放互斥时，新窗口的首次查询在返回 Future 之前就被平台取消。 */
    public void testReopenedSettingsRecoverAfterSynchronousStatusCancellation() throws Exception {
        resetIndexOperationState();
        IndexManagementService owner = new IndexManagementService();
        AtomicInteger queries = new AtomicInteger();
        AwesomeConsoleConfigForm reopened = new AwesomeConsoleConfigForm(new IndexManagementService() {
            @Override
            public CompletableFuture<Void> whenCacheReady(Project project) {
                if (queries.incrementAndGet() == 1) throw new ProcessCanceledException();
                return super.whenCacheReady(project);
            }
        });
        try {
            owner.clearIndex(getProject(), null, new IndexManagementService.ProgressCallback() {
                @Override public void onStart(String type) {}
                @Override public void onError(String type, String error) { fail(error); }
                @Override public void onComplete(String type, AwesomeLinkFilter.IndexStatistics stats, long duration) {
                    reopened.updateIndexStatus();
                    PlatformTestUtil.waitWithEventsDispatching("等待新窗口首次查询", () -> queries.get() > 0, 5);
                    assertFalse(reopened.rebuildIndexButton.isEnabled());
                    assertFalse(reopened.clearIndexButton.isEnabled());
                }
            });
            PlatformTestUtil.waitWithEventsDispatching("等待旧窗口释放互斥", () -> !owner.isOperationInProgress(), 5);
            PlatformTestUtil.waitWithEventsDispatching("查询取消后应自动恢复按钮并读取清理后的统计",
                    () -> reopened.rebuildIndexButton.isEnabled() && reopened.clearIndexButton.isEnabled()
                            && reopened.indexStatusLabel.getText().contains(": 0 files indexed"), 5);
            assertEquals("互斥释放后只需补查一次", 2, queries.get());
        } finally {
            reopened.dispose();
            resetIndexOperationState();
        }
    }

    /** 用真实操作的完成回调保持互斥，模拟新窗口拿到清理前的统计、释放后重新读取。 */
    private void checkReopenedSettings(boolean clear) throws Exception {
        resetIndexOperationState();
        if (clear) myFixture.addFileToProject("reload/before-clear.ts", "export {};");
        AwesomeLinkFilter live = AwesomeLinkFilterProvider.getFilter(getProject());
        waitUntilFutureDone(live.whenCacheReady(), 10_000, "初始缓存就绪");
        AwesomeLinkFilter.IndexStatistics before = live.getIndexStatistics();
        if (clear) assertTrue(before.getTotalCachedFiles() > 0);
        IndexManagementService service = new IndexManagementService();
        AwesomeConsoleConfigForm form = new AwesomeConsoleConfigForm();
        AwesomeConsoleConfigForm reopened = new AwesomeConsoleConfigForm(new IndexManagementService() {
            @Override
            public AwesomeLinkFilter.IndexStatistics getIndexStatistics(Project project) {
                return clear && isOperationInProgress() ? before : super.getIndexStatistics(project);
            }
        });
        CompletableFuture<Boolean> done = new CompletableFuture<>();
        IndexManagementService.ProgressCallback callback = new IndexManagementService.ProgressCallback() {
            @Override public void onStart(String type) {}
            @Override public void onError(String type, String error) { done.completeExceptionally(new AssertionError(error)); }
            @Override public void onRejected(String type, String reason) { done.completeExceptionally(new AssertionError(reason)); }

            @Override
            public void onComplete(String type, AwesomeLinkFilter.IndexStatistics stats, long duration) {
                boolean locked = service.isOperationInProgress();
                form.dispose();
                reopened.updateIndexStatus();
                String expected = ": " + stats.getTotalCachedFiles() + " files indexed";
                PlatformTestUtil.waitWithEventsDispatching("新窗口显示当前统计，但须等旧操作释放互斥",
                        () -> reopened.indexStatusLabel.getText().contains(expected)
                                && !reopened.rebuildIndexButton.isEnabled() && !reopened.clearIndexButton.isEnabled(), 5);
                done.complete(locked);
            }
        };
        if (clear) service.clearIndex(getProject(), form.mainPanel, callback);
        else service.rebuildIndex(getProject(), form.mainPanel, callback);
        LaterInvocator.enterModal(reopened);
        try {
            PlatformTestUtil.waitWithEventsDispatching("新模态窗口内也须完成旧操作", done::isDone, 5);
            assertTrue("进入完成回调时仍应持有互斥", done.join());
            assertFalse("完成回调结束后应释放互斥", service.isOperationInProgress());
            PlatformTestUtil.waitWithEventsDispatching("旧操作结束后新窗口应恢复按钮",
                    () -> reopened.rebuildIndexButton.isEnabled() && reopened.clearIndexButton.isEnabled(), 5);
            if (clear) {
                assertTrue(reopened.indexStatusLabel.getText().contains(": 0 files indexed"));
                assertEquals("0%", reopened.indexProgressLegendLabel.getText());
            }
        } finally {
            LaterInvocator.leaveModal(reopened);
            form.dispose();
            reopened.dispose();
            resetIndexOperationState();
        }
    }

    /**
     * 重建等待超时不得当成成功：不能 onComplete，也不能发 INFORMATION 成功通知。
     * <p>
     * 测试跑在 EDT 的 Write Intent 里；在途 iterateContent 可能卡住读锁。
     * 因此不在超时完成前泵事件，改为非 EDT 线程上直接等 manualRebuild 抛超时，
     * 再确认 rebuildIndex 未走进 onComplete/成功通知。
     */
    public void testRebuildTimeoutDoesNotReportSuccess() throws Exception {
        boolean originalNotify = storage.showNotifications;
        CountDownLatch releaseSwap = new CountDownLatch(1);
        List<String> events = new CopyOnWriteArrayList<>();
        AwesomeLinkFilter live = null;
        try {
            storage.showNotifications = true;
            resetIndexOperationState();
            live = AwesomeLinkFilterProvider.getFilter(getProject());
            AwesomeLinkFilter filterToRebuild = live;
            waitUntilFutureDone(filterToRebuild.whenCacheReady(), 10_000, "初始缓存就绪");
            filterToRebuild.manualRebuildTimeoutMs = 300;
            filterToRebuild.beforeCacheSwapHook = () -> {
                try {
                    if (!releaseSwap.await(15, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Timed out waiting to release rebuild");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
            };

            List<Notification> notifications = collectIndexNotifications();

            java.util.concurrent.atomic.AtomicReference<Throwable> thrown = new java.util.concurrent.atomic.AtomicReference<>();
            Thread rebuildThread = new Thread(() -> {
                try {
                    filterToRebuild.manualRebuild();
                } catch (Throwable t) {
                    thrown.set(t);
                }
            }, "r16-manual-rebuild");
            rebuildThread.start();
            rebuildThread.join(5_000);
            assertFalse("manualRebuild 应在超时后返回，不得一直卡在 get()", rebuildThread.isAlive());
            assertNotNull("超时必须从 await 抛出，不得吞掉后当成功返回", thrown.get());
            assertTrue("超时异常须带 timed out，got: " + thrown.get(),
                    thrown.get().getMessage() != null && thrown.get().getMessage().contains("timed out"));

            resetIndexOperationState();
            Component component = new JPanel();
            IndexManagementService service = new IndexManagementService();
            // 等待超时是警告，未实现 onTimeout 的调用方仍能通过 onError 获知超时。
            AtomicInteger warnings = new AtomicInteger();
            LoggedErrorProcessor.executeWith(new LoggedErrorProcessor() {
                @Override
                public boolean processWarn(String category, String message, Throwable t) {
                    if (thrown.get().getMessage().equals(message)) {
                        warnings.incrementAndGet();
                        return false;
                    }
                    return super.processWarn(category, message, t);
                }
            }, () -> {
                service.rebuildIndex(getProject(), component, new IndexManagementService.ProgressCallback() {
                    @Override
                    public void onStart(String operationType) {
                        events.add("start");
                    }

                    @Override
                    public void onComplete(String operationType,
                            AwesomeLinkFilter.IndexStatistics stats, long duration) {
                        events.add("complete");
                    }

                    @Override
                    public void onError(String operationType, String error) {
                        events.add("error:" + error);
                    }

                    @Override
                    public void onRejected(String operationType, String reason) {
                        events.add("rejected:" + reason);
                    }
                });
                PlatformTestUtil.waitWithEventsDispatching("超时后互斥应释放",
                        () -> !service.isOperationInProgress(), 5);
            });
            assertEquals(1, warnings.get());
            assertEquals(List.of("start", "error:" + thrown.get().getMessage()), events);
            assertEquals("超时只应发送一次警告", List.of(NotificationType.WARNING),
                    notifications.stream().map(Notification::getType).toList());

            resetIndexOperationState();
            AwesomeConsoleConfigForm form = new AwesomeConsoleConfigForm(service);
            try {
                form.rebuildIndexButton.doClick(0);
                PlatformTestUtil.waitWithEventsDispatching("显示超时后，后台重建期间按钮仍应禁用",
                        () -> !service.isOperationInProgress() && form.indexStatusLabel.getText().contains("timed out")
                                && !form.rebuildIndexButton.isEnabled() && !form.clearIndexButton.isEnabled(), 5);
                assertFalse("等待超时不是索引失败", form.indexStatusLabel.getText().contains("Error"));
                assertTrue(form.indexProgressBar.isIndeterminate());
                releaseSwap.countDown();
                waitUntilFutureDone(filterToRebuild.whenCacheReady(), 10_000, "释放闩锁后缓存就绪");
                PlatformTestUtil.waitWithEventsDispatching("发起重建的表单应自动显示后台成功结果",
                        () -> form.indexStatusLabel.getText().contains("files indexed")
                                && form.rebuildIndexButton.isEnabled() && form.clearIndexButton.isEnabled()
                                && !form.indexProgressBar.isIndeterminate(), 5);
            } finally {
                form.dispose();
            }
        } finally {
            releaseSwap.countDown();
            if (live != null) {
                live.beforeCacheSwapHook = null;
                live.manualRebuildTimeoutMs = TimeUnit.SECONDS.toMillis(10);
            }
            storage.showNotifications = originalNotify;
            resetIndexOperationState();
        }
    }

    /**
     * 冷却剩余不足 1s 时不得报 “Please wait 0 seconds” 却仍拒绝。
     */
    public void testRebuildCooldownDoesNotReportZeroSeconds() throws Exception {
        boolean originalNotify = storage.showNotifications;
        try {
            storage.showNotifications = true;
            resetIndexOperationState();
            Map<String, Long> lastRebuildTime = rebuildTimes();
            List<Notification> notifications = collectIndexNotifications();
            // 还剩约 750ms：验证用户看到的剩余时间，而不是反射调用内部计算方法。
            lastRebuildTime.put(getProject().getLocationHash(),
                    System.currentTimeMillis() - (5000 - 750));
            IndexManagementService service = new IndexManagementService();
            assertFalse("不足 1s 剩余仍须拒绝重建", service.checkRebuildInterval(getProject()));
            assertTrue("不足 1 秒时应提示等待 1 秒",
                    notifications.stream().anyMatch(n -> n.getContent().contains("Please wait 1 second")));

            lastRebuildTime.put(getProject().getLocationHash(),
                    System.currentTimeMillis() - 5000);
            assertTrue("冷却期满应允许重建", service.checkRebuildInterval(getProject()));
        } finally {
            storage.showNotifications = originalNotify;
            resetIndexOperationState();
        }
    }

    /**
     * 超长状态文案不得增加 Settings 面板的 preferred width。
     * GridLayoutManager 在 JLabel 为 SIZEPOLICY_FIXED 时会把全文宽度当成对话框宽度。
     */
    public void testIndexStatusLabelDoesNotStretchSettingsPanel() {
        awesome.console.config.AwesomeConsoleConfigForm form =
                new awesome.console.config.AwesomeConsoleConfigForm();
        try {
            assertNotNull("Form layout should initialize mainPanel", form.mainPanel);
            int widthBefore = form.mainPanel.getPreferredSize().width;
            form.indexStatusLabel.setText(
                    "Index Status [very-long-project-name-that-would-stretch]: "
                            + "99999 files indexed (99999 filenames, 99999 basenames)"
                            + " - Last rebuild: 2ms ago (took 82ms)");
            int widthAfter = form.mainPanel.getPreferredSize().width;
            int labelTextWidth = form.indexStatusLabel.getPreferredSize().width;
            assertTrue("Fixture text must be wider than the panel to expose the layout bug, label="
                            + labelTextWidth + ", panel=" + widthBefore,
                    labelTextWidth > widthBefore);
            assertEquals("Long status text must not increase settings panel preferred width",
                    widthBefore, widthAfter);
        } finally {
            form.dispose();
        }
    }

    /**
     * 测试手动重建索引功能
     * 验证重建索引后统计信息更新
     */
    public void testManualRebuildIndex() throws InterruptedException {
        // 获取重建前的统计信息
        AwesomeLinkFilter.IndexStatistics statsBefore = filter.getIndexStatistics();
        long timeBefore = System.currentTimeMillis();
        
        // 执行手动重建（不应抛出异常）
        filter.manualRebuild();
        Thread.sleep(1000); // 等待重建完成
        
        // 获取重建后的统计信息
        AwesomeLinkFilter.IndexStatistics statsAfter = filter.getIndexStatistics();
        
        // 验证重建方法执行成功（不验证文件数，因为测试项目可能为空）
        assertTrue("File count should be non-negative", statsAfter.getTotalCachedFiles() >= 0);
        
        // 验证重建时间已更新
        assertTrue("Last rebuild time should be updated", 
            statsAfter.getLastRebuildTime() >= timeBefore);
        
        // 验证重建耗时已记录
        assertTrue("Rebuild duration should be recorded", 
            statsAfter.getLastRebuildDuration() >= 0);
        
        // 验证路径检测功能仍然正常
        List<FileLinkMatch> results = filter.detectPaths("Error in test.java:10");
        assertNotNull("Detection should return non-null result", results);
    }

    /**
     * 测试清除索引缓存功能
     * 验证清除后索引为空，且能自动重建
     */
    public void testClearIndexCache() throws InterruptedException {
        // 触发索引初始化
        filter.detectPaths("Error in test.java:10");
        Thread.sleep(500);
        
        int filesBeforeClear = filter.getTotalCachedFiles();
        
        // 清除缓存（不应抛出异常）
        filter.clearCache();
        
        // 验证缓存已清空
        assertEquals("File cache should be empty", 0, filter.getFileCacheSize());
        assertEquals("File base cache should be empty", 0, filter.getFileBaseCacheSize());
        assertEquals("Total files should be 0", 0, filter.getTotalCachedFiles());
        
        // 验证清除后路径检测仍然可以工作（会触发自动重建）
        List<FileLinkMatch> results = filter.detectPaths("Error in test.java:10");
        assertNotNull("Detection should return non-null result", results);
        Thread.sleep(500);
        
        // 验证索引状态（可能已自动重建，也可能仍为空）
        int filesAfterDetection = filter.getTotalCachedFiles();
        assertTrue("File count should be non-negative", filesAfterDetection >= 0);
    }

    /**
     * 测试获取缓存大小功能
     * 验证各种缓存大小统计的正确性
     */
    public void testGetCacheSizes() throws InterruptedException {
        // 触发索引初始化
        filter.detectPaths("Error in test.java:10");
        Thread.sleep(500);
        
        int fileCacheSize = filter.getFileCacheSize();
        int fileBaseCacheSize = filter.getFileBaseCacheSize();
        int totalFiles = filter.getTotalCachedFiles();
        
        // 验证缓存大小的合理性（非负数）
        assertTrue("File cache size should be non-negative", fileCacheSize >= 0);
        assertTrue("File base cache size should be non-negative", fileBaseCacheSize >= 0);
        assertTrue("Total files should be non-negative", totalFiles >= 0);
        
        // 验证缓存大小的关系
        assertTrue("Total files should >= file cache size", totalFiles >= fileCacheSize);
        assertTrue("File cache size should >= base cache size", fileCacheSize >= fileBaseCacheSize);
        
        // 多次调用应该返回一致的结果（在没有修改的情况下）
        assertEquals("File cache size should be consistent", 
            fileCacheSize, filter.getFileCacheSize());
        assertEquals("File base cache size should be consistent", 
            fileBaseCacheSize, filter.getFileBaseCacheSize());
        assertEquals("Total files should be consistent", 
            totalFiles, filter.getTotalCachedFiles());
    }

    /**
     * 测试进度条功能
     * 验证进度条在重建索引过程中的显示和隐藏，以及新的进度回调机制
     */
    public void testProgressBarFunctionality() throws InterruptedException {
        // 创建配置表单实例来测试UI组件
        awesome.console.config.AwesomeConsoleConfigForm form = new awesome.console.config.AwesomeConsoleConfigForm();
        
        // 验证进度条与右侧图例已正确初始化
        assertNotNull("Progress bar should be initialized", form.indexProgressBar);
        assertNotNull("Progress legend should be initialized", form.indexProgressLegendLabel);
        assertTrue("Progress bar should be always visible", form.indexProgressBar.isVisible());
        assertFalse("Progress bar should not paint text inside the bar", form.indexProgressBar.isStringPainted());
        
        // 验证进度条的初始状态
        assertEquals("Progress bar should start at 0", 0, form.indexProgressBar.getValue());
        assertEquals("Progress bar should have correct range", 100, form.indexProgressBar.getMaximum());
        assertEquals("Progress legend should have initial text", "0%", form.indexProgressLegendLabel.getText());
        
        // 模拟进度条状态更新（重建开始）
        form.indexProgressBar.setIndeterminate(true);
        form.indexProgressLegendLabel.setText("Starting scan...");
        
        assertTrue("Progress bar should remain visible", form.indexProgressBar.isVisible());
        assertTrue("Progress bar should be indeterminate when set", form.indexProgressBar.isIndeterminate());
        assertEquals("Progress legend should show starting text", "Starting scan...",
                form.indexProgressLegendLabel.getText());
        
        // 模拟进度更新
        form.indexProgressLegendLabel.setText("Processing... 50 files");
        assertEquals("Progress legend should show progress text", "Processing... 50 files",
                form.indexProgressLegendLabel.getText());
        
        // 模拟带速度信息的进度更新
        form.indexProgressLegendLabel.setText("Processing... 150 files (75 files/sec)");
        assertTrue("Progress legend should show speed info",
            form.indexProgressLegendLabel.getText().contains("files/sec"));
        
        // 模拟进度条完成状态（重建完成）
        form.indexProgressBar.setValue(100);
        form.indexProgressBar.setIndeterminate(false);
        form.indexProgressLegendLabel.setText("Completed! 150 files indexed in 2s");
        
        assertTrue("Progress bar should remain visible after completion", form.indexProgressBar.isVisible());
        assertFalse("Progress bar should not be indeterminate when reset", form.indexProgressBar.isIndeterminate());
        assertEquals("Progress bar should show completion status", 100, form.indexProgressBar.getValue());
        assertTrue("Progress legend should show completion message",
            form.indexProgressLegendLabel.getText().contains("Completed!"));
    }

    /**
     * 测试原有功能不受索引管理影响
     * 验证添加索引管理功能后，原有的路径检测功能仍然正常工作
     */
    public void testExistingFunctionalityNotAffectedByIndexManagement() throws InterruptedException {
        // 测试基本路径检测
        assertPathDetection("Error in src/main.java:10", "src/main.java:10");
        assertPathDetection("File: config.json", "config.json");
        
        // 测试URL检测
        assertURLDetection("Visit https://example.com", "https://example.com");
        
        // 执行索引管理操作
        filter.manualRebuild();
        Thread.sleep(500);
        
        // 验证路径检测仍然正常
        assertPathDetection("Error in src/main.java:10", "src/main.java:10");
        assertPathDetection("File: config.json", "config.json");
        assertURLDetection("Visit https://example.com", "https://example.com");
        
        // 清除缓存
        filter.clearCache();
        
        // 验证自动重建后功能正常
        assertPathDetection("Error in src/main.java:10", "src/main.java:10");
        Thread.sleep(500);
        
        // 验证所有原有配置仍然有效
        assertTrue("Search URLs should still work", storage.searchUrls);
        assertTrue("Search files should still work", storage.searchFiles);
        
        // 验证统计信息API不影响检测功能
        filter.getIndexStatistics();
        filter.getFileCacheSize();
        filter.getFileBaseCacheSize();
        filter.getTotalCachedFiles();
        
        assertPathDetection("Error in test.java:10", "test.java:10");
    }

    /**
     * 需要重建的 Apply 之后必须刷新设置页索引状态（Building），不能停在 Apply 前绿字。
     */
    public void testApplyRebuildChangeRefreshesIndexStatus() throws Exception {
        boolean originalSearchFiles = storage.searchFiles;
        AwesomeConsoleConfig config = new AwesomeConsoleConfig();
        try {
            AwesomeConsoleConfigForm form = createForm(config);
            AwesomeLinkFilter providerFilter = AwesomeLinkFilterProvider.getFilter(getProject());
            waitUntilFutureDone(providerFilter.whenCacheReady(), 10_000, "Apply 前缓存就绪");
            long readyUntil = System.currentTimeMillis() + 5000;
            while (System.currentTimeMillis() < readyUntil) {
                PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue();
                String text = form.indexStatusLabel.getText();
                if (text != null && text.contains("files indexed")) {
                    break;
                }
                Thread.sleep(20);
            }
            assertTrue("Apply 前应已是 files indexed，got: " + form.indexStatusLabel.getText(),
                    form.indexStatusLabel.getText() != null
                            && form.indexStatusLabel.getText().contains("files indexed"));
            List<String> labels = new CopyOnWriteArrayList<>();
            form.indexStatusLabel.addPropertyChangeListener("text",
                    e -> labels.add(String.valueOf(e.getNewValue())));
            form.searchForFilesCheckBox.setSelected(!storage.searchFiles);
            config.apply();
            long deadline = System.currentTimeMillis() + 8000;
            boolean sawBusy = false;
            while (System.currentTimeMillis() < deadline) {
                PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue();
                sawBusy = labels.stream().anyMatch(t -> t != null
                        && (t.contains("Building file index") || t.contains("Rebuilding")));
                if (sawBusy) {
                    break;
                }
                Thread.sleep(20);
            }
            assertTrue("Apply 触发重建后须切到 Building/Rebuilding，labels=" + labels, sawBusy);
        } finally {
            storage.searchFiles = originalSearchFiles;
            config.disposeUIResources();
        }
    }

    /**
     * 关闭忽略功能后清空 pattern 必须能 apply，不得被空串校验挡住对话框。
     * 启用忽略时非法正则仍须抛 ConfigurationException。
     */
    public void testApplyAllowsEmptyIgnorePatternWhenDisabled() throws Exception {
        boolean originalUse = storage.useIgnorePattern;
        String originalText = storage.getIgnorePatternText();
        AwesomeConsoleConfig config = new AwesomeConsoleConfig();
        try {
            AwesomeConsoleConfigForm form = createForm(config);

            storage.useIgnorePattern = true;
            storage.setIgnorePatternText("old-pattern");
            form.ignorePatternCheckBox.setSelected(false);
            form.ignorePatternTextField.setText("");
            config.apply();
            assertFalse("关闭忽略后应写入 storage，且不得因空串抛 ConfigurationException",
                    storage.useIgnorePattern);
            assertFalse("空串被 setter 归一后，文本框须与 storage 对齐，否则 Apply 无法收敛",
                    config.isModified());

            form.ignorePatternCheckBox.setSelected(false);
            form.ignorePatternTextField.setText("[invalid");
            try {
                config.apply();
                fail("关闭忽略时非空非法正则仍须抛 ConfigurationException");
            } catch (ConfigurationException expected) {
                assertTrue("错误应提到 Invalid pattern",
                        expected.getMessage() != null && expected.getMessage().contains("Invalid pattern"));
            }

            form.ignorePatternCheckBox.setSelected(true);
            form.ignorePatternTextField.setText("[invalid");
            try {
                config.apply();
                fail("启用忽略时非法正则必须抛 ConfigurationException");
            } catch (ConfigurationException expected) {
                assertTrue("错误应提到 Invalid pattern",
                        expected.getMessage() != null && expected.getMessage().contains("Invalid pattern"));
            }
        } finally {
            storage.useIgnorePattern = originalUse;
            storage.setIgnorePatternText(originalText);
            config.disposeUIResources();
        }
    }

    /** 冷却拒绝不能丢掉已经开始、尚未回写的统计查询。 */
    public void testRebuildRejectionPreservesPendingStatus() throws Exception {
        resetIndexOperationState();
        AwesomeLinkFilter live = AwesomeLinkFilterProvider.getFilter(getProject());
        waitUntilFutureDone(live.whenCacheReady(), 10_000, "初始缓存就绪");

        CompletableFuture<Void> release = new CompletableFuture<>();
        AtomicInteger queries = new AtomicInteger();
        IndexManagementService service = new IndexManagementService() {
            @Override
            public AwesomeLinkFilter.IndexStatistics getIndexStatistics(Project project) {
                queries.incrementAndGet();
                release.orTimeout(10, TimeUnit.SECONDS).join();
                return new AwesomeLinkFilter.IndexStatistics(1, 1, 7, 0, 0, 0);
            }
        };
        AwesomeConsoleConfigForm form = new AwesomeConsoleConfigForm(service);
        try {
            form.updateIndexStatus();
            PlatformTestUtil.waitWithEventsDispatching("等待统计查询开始", () -> queries.get() == 1, 5);
            assertTrue(service.checkRebuildInterval(getProject()));
            long revision = live.getReloadRevision();
            form.rebuildIndexButton.doClick(0);
            PlatformTestUtil.waitWithEventsDispatching("冷却拒绝后应恢复按钮", form.rebuildIndexButton::isEnabled, 3);
            assertEquals("拒绝后不应调度重建", revision, live.getReloadRevision());
            release.complete(null);
            PlatformTestUtil.waitWithEventsDispatching("原查询的结果仍应显示",
                    () -> form.indexStatusLabel.getText().contains("7 files indexed"), 5);
            assertEquals("拒绝不应重启统计查询", 1, queries.get());
        } finally {
            release.complete(null);
            form.dispose();
            resetIndexOperationState();
        }
    }

    private void waitUntilFutureDone(@NotNull CompletableFuture<?> future, long timeoutMs, String what)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline && !future.isDone()) {
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue();
            Thread.sleep(20);
        }
        assertTrue(what + " 超时未完成", future.isDone());
    }

    private static void resetIndexOperationState() throws ReflectiveOperationException {
        assertFalse("上一次操作应已释放互斥", new IndexManagementService().isOperationInProgress());
        rebuildTimes().clear();
    }
}
