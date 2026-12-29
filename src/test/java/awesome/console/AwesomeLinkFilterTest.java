package awesome.console;

import static awesome.console.IntegrationTest.JAVA_HOME;
import static awesome.console.IntegrationTest.TEST_DIR_UNIX;
import static awesome.console.IntegrationTest.TEST_DIR_WINDOWS;
import static awesome.console.IntegrationTest.TEST_DIR_WINDOWS2;
import static awesome.console.IntegrationTest.getFileProtocols;
import static awesome.console.IntegrationTest.getJarFileProtocols;
import static awesome.console.IntegrationTest.parseTemplate;
import static awesome.console.util.StorageFailureFixture.storageFailure;

import awesome.console.config.AwesomeConsoleConfigListener;
import awesome.console.config.AwesomeConsoleDefaults;
import awesome.console.config.AwesomeConsoleStorage;
import awesome.console.match.FileLinkMatch;
import awesome.console.match.URLLinkMatch;
import awesome.console.util.PathListHyperlinkInfo;
import awesome.console.util.SingleFileFileHyperlinkInfo;
import com.intellij.execution.filters.Filter;
import com.intellij.ide.browsers.OpenUrlHyperlinkInfo;
import com.intellij.openapi.application.ReadAction;
import com.intellij.openapi.application.WriteAction;
import com.intellij.openapi.roots.ProjectFileIndex;
import com.intellij.openapi.util.Disposer;
import com.intellij.openapi.vfs.LocalFileSystem;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.openapi.vfs.newvfs.events.VFileCreateEvent;
import com.intellij.psi.PsiFile;
import com.intellij.testFramework.PlatformTestUtil;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;
import com.intellij.util.xmlb.XmlSerializerUtil;
import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.jetbrains.annotations.NotNull;
import org.junit.Assert;

/**
 * AwesomeLinkFilter 测试类
 * 测试文件路径和URL链接的检测功能，包括各种格式的文件路径、行号、列号等
 * 涵盖Unix/Windows路径、相对/绝对路径、JAR文件、URL、特殊字符、ANSI颜色代码等场景
 */
public class AwesomeLinkFilterTest extends BasePlatformTestCase {

	/*
	 * 静态初始化块：在类加载时就设置系统属性，确保在测试框架初始化之前生效
	 * 主要用于解决临时目录路径过长的问题
	 */
	static {
		// 设置系统属性以解决临时目录路径过长的问题
		System.setProperty("java.io.tmpdir", "/tmp");
		System.setProperty("idea.test.cyclic.buffer.size", "1048576");
		// 设置更短的测试名称前缀
		System.setProperty("idea.test.temp.dir.prefix", "test");
	}

	/** 被测试的过滤器实例 */
	private AwesomeLinkFilter filter;

	/**
	 * 测试初始化方法
	 * 在每个测试方法执行前把全部持久化配置恢复为默认值，再创建新的过滤器实例，
	 * 确保用例之间不因配置残留而互相影响
	 */
	@Override
    public void setUp() throws Exception {
		super.setUp();
		
		// 配置存储是应用级单例，前序用例（包括其它测试类）未恢复的改动会串到这里。
		// loadState 与持久化走同一套属性拷贝，新增配置项无需同步修改此处。
		AwesomeConsoleStorage.getInstance().loadState(new AwesomeConsoleStorage());
		
		// 创建过滤器实例
		filter = new AwesomeLinkFilter(getProject());
	}

	public void testSplitLineUsesPositiveLimitAndKeepsFinalCharacter() {
		AwesomeConsoleStorage storage = AwesomeConsoleStorage.getInstance();
		try {
			storage.LIMIT_LINE_LENGTH = true;
			storage.SPLIT_ON_LIMIT = true;
			storage.LINE_MAX_LENGTH = 2;
			assertEquals(List.of("a ", "b ", "c"), filter.splitLine("a b c"));
			String chunk = "x".repeat(AwesomeConsoleDefaults.DEFAULT_LINE_MAX_LENGTH - 1) + " ";
			storage.LINE_MAX_LENGTH = 0;
			assertEquals(List.of(chunk, "y"), filter.splitLine(chunk + "y"));
			storage.LINE_MAX_LENGTH = -1;
			storage.SPLIT_ON_LIMIT = false;
			assertEquals(List.of(chunk), filter.splitLine(chunk + "y"));
		} finally {
			storage.loadState(new AwesomeConsoleStorage());
		}
	}

	public void testUrlAcrossChunksKeepsFullRange() {
		AwesomeConsoleStorage storage = AwesomeConsoleStorage.getInstance();
		try {
			storage.LIMIT_LINE_LENGTH = true;
			storage.SPLIT_ON_LIMIT = true;
			storage.LINE_MAX_LENGTH = "Visit https://example.com/4".length();
			assertSingleUrlHighlight("Visit https://example.com/42", "https://example.com/42");
			// 第二块内的颜色码不能改变整行高亮位置。
			String coloredUrl = "https://example.com/\u001b[32m42";
			assertSingleUrlHighlight(" ".repeat(storage.LINE_MAX_LENGTH) + "\u001b[31m" + coloredUrl + "\u001b[0m", coloredUrl);
			String longUrl = "https://example.com/" + "x".repeat(16384);
			assertSingleUrlHighlight("Visit " + longUrl + ")".repeat(4096) + " now", longUrl);
		} finally {
			storage.loadState(new AwesomeConsoleStorage());
		}
	}

	public void testUrlAtTruncationLimitRequiresRealBoundary() {
		AwesomeConsoleStorage storage = AwesomeConsoleStorage.getInstance();
		String prefix = "Visit https://example.com/4";
		try {
			storage.LIMIT_LINE_LENGTH = true;
			storage.SPLIT_ON_LIMIT = false;
			storage.LINE_MAX_LENGTH = prefix.length();
			// 同一前缀后接空格时 URL 已结束，后接数字时仍是地址的一部分。
			assertSingleUrlHighlight(prefix + " next", "https://example.com/4");
			assertApplyFilterHasNoLinks(prefix + "2");
			assertApplyFilterHasNoLinks(prefix + "\u001b[32m2");
			storage.LINE_MAX_LENGTH = prefix.length() + 3;
			assertApplyFilterHasNoLinks(prefix + "\u001b[32m2");
			assertSingleUrlHighlight("https://a.org/1 https://example.com/42", "https://a.org/1");
			assertSingleUrlHighlight("{\"url\":\"https://a.org/1\",\"more\":true}", "https://a.org/1");
			String quoted = "Visit 'https://example.com/docs'";
			for (int limit : new int[]{quoted.length() - 1, quoted.length()}) {
				storage.LINE_MAX_LENGTH = limit;
				assertSingleUrlHighlight(quoted + ".", "https://example.com/docs");
			}
		} finally {
			storage.loadState(new AwesomeConsoleStorage());
		}
	}

	public void testWebUrlOwnsFileLikeQueryAcrossChunks() throws Exception {
		Path base = Path.of(getProject().getBasePath());
		boolean createBase = Files.notExists(base);
		Path file = Files.createTempFile(Files.createDirectories(base), "query-", ".json");
		AwesomeConsoleStorage storage = AwesomeConsoleStorage.getInstance();
		String name = file.getFileName().toString();
		String url = "https://a.org/?" + name;
		String line = " ".repeat(17) + url;
		try {
			assertSingleHyperlinkEndsWith(filter.extractFileLinksFromLine(name, 0), name);
			assertSingleUrlHighlight(line, url);
			storage.SPLIT_ON_LIMIT = true;
			storage.LINE_MAX_LENGTH = url.length() + 1;
			assertSingleUrlHighlight(line, url);
			storage.setIgnorePatternText("^https://a\\.org/");
			assertApplyFilterHasNoLinks(line);
			storage.searchUrls = false;
			assertApplyFilterHasNoLinks(line);
			assertSingleHyperlinkEndsWith(filter.applyFilter(name, name.length()).getResultItems(), name);
		} finally {
			storage.loadState(new AwesomeConsoleStorage());
			Files.deleteIfExists(file);
			if (createBase) Files.deleteIfExists(base);
		}
	}

	public void testLongUrlIgnoreBudgetDoesNotAffectFollowingLinks() {
		AwesomeConsoleStorage storage = AwesomeConsoleStorage.getInstance();
		try {
			storage.SPLIT_ON_LIMIT = true;
			storage.LINE_MAX_LENGTH = 128;
			String url = "https://a.org/" + "1".repeat(16384);
			storage.setIgnorePatternText(".*localhost");
			// 不依赖机器计时，预算耗尽只放弃当前候选。
			assertSingleUrlHighlight(url + " https://b.org/ok", "https://b.org/ok");
			storage.setIgnorePatternText("localhost");
			assertSingleUrlHighlight(url, url);
			assertApplyFilterHasNoLinks(url + "localhost");
		} finally {
			storage.loadState(new AwesomeConsoleStorage());
		}
	}

	private void assertSingleUrlHighlight(String line, String url) {
		Filter.Result result = filter.applyFilter(line, line.length());
		assertNotNull(result);
		List<Filter.ResultItem> links = result.getResultItems();
		assertEquals(1, links.size());
		assertTrue(links.get(0).getHyperlinkInfo() instanceof OpenUrlHyperlinkInfo);
		assertHyperlinkRange(links.get(0), line, url);
	}

	/**
	 * 测试不带目录的简单文件名
	 */
	public void testFileWithoutDirectory() {
		assertPathDetection("Just a file: test.txt", "test.txt");
	}


	/**
	 * 测试包含特殊字符的文件名（下划线、连字符）
	 */
	public void testFileContainingSpecialCharsWithoutDirectory() {
		assertPathDetection("Another file: _test.txt", "_test.txt");
		assertPathDetection("Another file: test-me.txt", "test-me.txt");
	}


	/**
	 * 测试带行号和列号的简单文件
	 */
	public void testSimpleFileWithLineNumberAndColumn() {
		assertPathDetection("With line: file1.java:5:5", "file1.java:5:5", 5, 5);
	}


	/**
	 * 测试用户主目录中的文件（~开头的路径）
	 */
	public void testFileInHomeDirectory() {
		final String[] files = new String[]{"~", "~/.gradle", "~\\.gradle"};
		String desc = "Just a file in user's home directory: ";

		for (final String file : files) {
			assertSimplePathDetection(desc, file);
		}

		desc = "should not be highlighted: ";
		// `~~~~` is recognized as a path but actually checks if the file exists
		assertSimplePathDetection(desc, "~~~~");
		assertUrlNoMatches(desc, "~~~~");
	}


	/**
	 * 测试文件名中包含多个点的情况
	 */
	public void testFileContainingDotsWithoutDirectory() {
		assertPathDetection("Just a file: t.es.t.txt", "t.es.t.txt");
	}


	/**
	 * 测试句子末尾的独立点号不应该被识别为文件
	 * 注意：点号在某些上下文中是合法的路径（如表示当前目录），所以只测试句子末尾的情况
	 */
	public void testStandaloneDotShouldNotBeDetected() {
		// 测试句子末尾的点号不应该被识别
		List<FileLinkMatch> matches = filter.detectPaths("word.");
		List<String> results = matches.stream().map(it -> it.match).toList();
		// "word"可能被识别为文件名，但点号"."不应该被识别
		assertFalse("Dot at end of sentence should not be detected", results.contains("."));
	}


	/**
	 * 测试句子末尾的点号不应该被识别为文件
	 * 注意：这里测试的是点号本身，而不是句子中的单词
	 * 单词可能是合法的文件名（如没有扩展名的文件），所以不应该被过滤
	 */
	public void testSentenceEndingDotShouldNotBeDetected() {
		// 测试点号本身不应该被识别
		List<FileLinkMatch> matches1 = filter.detectPaths("This is a sentence.");
		List<String> results1 = matches1.stream().map(it -> it.match).toList();
		// 确保点号"."不在结果中
		assertFalse("Dot should not be detected", results1.contains("."));
		
		List<FileLinkMatch> matches2 = filter.detectPaths("Building project.");
		List<String> results2 = matches2.stream().map(it -> it.match).toList();
		assertFalse("Dot should not be detected", results2.contains("."));
		
		List<FileLinkMatch> matches3 = filter.detectPaths("Task completed successfully.");
		List<String> results3 = matches3.stream().map(it -> it.match).toList();
		assertFalse("Dot should not be detected", results3.contains("."));
	}


	/**
	 * 测试省略号不应该被识别为文件
	 * 注意：这里测试的是省略号本身（连续的点号），而不是前面的单词
	 */
	public void testEllipsisShouldNotBeDetected() {
		// 测试省略号本身不应该被识别
		List<FileLinkMatch> matches1 = filter.detectPaths("Building...");
		List<String> results1 = matches1.stream().map(it -> it.match).toList();
		// 确保省略号"..."和".."不在结果中
		assertFalse("Ellipsis should not be detected", results1.contains("..."));
		assertFalse("Ellipsis should not be detected", results1.contains(".."));
		
		List<FileLinkMatch> matches2 = filter.detectPaths("Processing..");
		List<String> results2 = matches2.stream().map(it -> it.match).toList();
		assertFalse("Ellipsis should not be detected", results2.contains(".."));
		
		List<FileLinkMatch> matches3 = filter.detectPaths("Loading data...");
		List<String> results3 = matches3.stream().map(it -> it.match).toList();
		assertFalse("Ellipsis should not be detected", results3.contains("..."));
		assertFalse("Ellipsis should not be detected", results3.contains(".."));
	}


	/**
	 * 测试反斜杠不应该被识别为文件
	 */
	public void testBackslashShouldNotBeDetected() {
		// 测试反斜杠本身不应该被识别
		List<FileLinkMatch> matches1 = filter.detectPaths("remote: Processing pre-receive: push-check: 2 (\\)");
		List<String> results1 = matches1.stream().map(it -> it.match).toList();
		assertFalse("Backslash should not be detected", results1.contains("\\"));
		
		List<FileLinkMatch> matches2 = filter.detectPaths("\\");
		List<String> results2 = matches2.stream().map(it -> it.match).toList();
		assertFalse("Backslash should not be detected", results2.contains("\\"));
		
		List<FileLinkMatch> matches3 = filter.detectPaths(" \\ ");
		List<String> results3 = matches3.stream().map(it -> it.match).toList();
		assertFalse("Backslash should not be detected", results3.contains("\\"));
	}


	/**
	 * 测试Unix风格的相对路径（正斜杠）
	 */
	public void testFileInRelativeDirectoryUnixStyle() {
		assertPathDetection("File in a dir (unix style): subdir/test.txt pewpew", "subdir/test.txt");
	}


	/**
	 * 测试Windows风格的相对路径（反斜杠）
	 */
	public void testFileInRelativeDirectoryWindowsStyle() {
		assertPathDetection("File in a dir (Windows style): subdir\\test.txt pewpew", "subdir\\test.txt");
	}


	/**
	 * 测试Windows风格的绝对路径（带驱动器盘符）
	 */
	public void testFileInAbsoluteDirectoryWindowsStyleWithDriveLetter() {
		assertPathDetection("File in a absolute dir (Windows style): D:\\subdir\\test.txt pewpew", "D:\\subdir\\test.txt");
	}


	/**
	 * 测试混合斜杠的Windows路径（反斜杠和正斜杠混用）
	 */
	public void testFileInAbsoluteDirectoryMixedStyleWithDriveLetter() {
		assertPathDetection("Mixed slashes: D:\\test\\me/test.txt - happens sometimes", "D:\\test\\me/test.txt");
	}


	/**
	 * 测试带行号的相对路径文件
	 */
	public void testFileInRelativeDirectoryWithLineNumber() {
		assertPathDetection("With line: src/test.js:55", "src/test.js:55", 55);
	}


	/**
	 * 测试TypeScript编译器风格的行列号格式（Windows）
	 * 格式：file.ts(row,col)
	 */
	public void testFileInRelativeDirectoryWithWindowsTypeScriptStyleLineAndColumnNumbers() {
		assertPathDetection("From stack trace: src\\api\\service.ts(29,50)", "src\\api\\service.ts(29,50)", 29, 50);
	}


	/**
	 * 测试TypeScript编译器风格的绝对路径（Windows）
	 */
	public void testFileInAbsoluteDirectoryWithWindowsTypeScriptStyleLineAndColumnNumbers() {
		assertPathDetection("From stack trace: D:\\src\\api\\service.ts(29,50)", "D:\\src\\api\\service.ts(29,50)", 29, 50);
	}


	/**
	 * 测试TypeScript编译器风格的混合斜杠路径（Windows）
	 */
	public void testFileInAbsoluteDirectoryWithWindowsTypeScriptStyleLineAndColumnNumbersAndMixedSlashes() {
		assertPathDetection("From stack trace: D:\\src\\api/service.ts(29,50)", "D:\\src\\api/service.ts(29,50)", 29, 50);
	}


	/**
	 * 测试Java文件的Windows绝对路径带行号
	 */
	public void testFileWithJavaExtensionInAbsoluteDirectoryAndLineNumbersWindowsStyle() {
		assertPathDetection("Windows: d:\\my\\file.java:150", "d:\\my\\file.java:150", 150);
	}


	/**
	 * 测试Maven风格的行列号格式
	 * 格式：file.java:[row,col]
	 */
	public void testFileWithJavaExtensionInAbsoluteDirectoryWithLineAndColumnNumbersInMaven() {
		assertPathDetection("/home/me/project/run.java:[245,15]", "/home/me/project/run.java:[245,15]", 245, 15);
	}


	/**
	 * 测试JavaScript异常堆栈中的文件路径
	 */
	public void testFileWithJavaScriptExtensionInAbsoluteDirectoryWithLineNumbers() {
		assertPathDetection("bla-bla /home/me/project/run.js:27 something", "/home/me/project/run.js:27", 27);
	}


	/**
	 * 测试Java异常堆栈跟踪格式
	 * 格式：at (ClassName.java:line)
	 */
	public void testFileWithJavaStyleExceptionClassAndLineNumbers() {
		assertPathDetection("bla-bla at (AwesomeLinkFilter.java:150) something", "AwesomeLinkFilter.java:150", 150);
	}


	/**
	 * 测试Python文件路径格式（带行号和列号）
	 */
	public void testFileWithRelativeDirectoryPythonExtensionAndLineNumberPlusColumn() {
		assertPathDetection("bla-bla at ./foobar/AwesomeConsole.py:1337:42 something", "./foobar/AwesomeConsole.py:1337:42", 1337, 42);
	}


	/**
	 * 测试不带扩展名的文件
	 */
	public void testFileWithoutExtensionInRelativeDirectory() {
		assertPathDetection("No extension: bin/script pewpew", "bin/script");
		assertPathDetection("No extension: testfile", "testfile");
	}

	/**
	 * 形态分类：有分隔符才算显式路径；目录自证与缓存回退是另一套判定。
	 */
	public void testExplicitPathCitationShape() {
		Assert.assertFalse("裸词 app 不是显式路径", AwesomeLinkFilter.isExplicitPathCitation("app"));
		Assert.assertFalse("Dockerfile 不是显式路径", AwesomeLinkFilter.isExplicitPathCitation("Dockerfile"));
		Assert.assertFalse("仅扩展名不是显式路径", AwesomeLinkFilter.isExplicitPathCitation("app.js"));
		Assert.assertTrue("尾斜杠是目录自证", AwesomeLinkFilter.isExplicitPathCitation("app/"));
		Assert.assertTrue("./ 前缀是显式路径", AwesomeLinkFilter.isExplicitPathCitation("./gradlew"));
		Assert.assertTrue("带目录分隔符", AwesomeLinkFilter.isExplicitPathCitation("scripts/app"));
		Assert.assertTrue("app/page.tsx 是显式路径", AwesomeLinkFilter.isExplicitPathCitation("app/page.tsx"));
		Assert.assertTrue("Windows 盘符路径", AwesomeLinkFilter.isExplicitPathCitation("C:/src/app"));
		Assert.assertTrue("Windows 反斜杠", AwesomeLinkFilter.isExplicitPathCitation("src\\app"));

		Assert.assertTrue("目标是文件即放行；拼根由 processExistingFile 负责", AwesomeLinkFilter.allowsResolvedTarget("app", true));
		Assert.assertFalse("裸词不能链到目录", AwesomeLinkFilter.allowsResolvedTarget("app", false));
		Assert.assertTrue("尾斜杠可链目录", AwesomeLinkFilter.allowsResolvedTarget("app/", false));
		Assert.assertTrue("./app 可链目录", AwesomeLinkFilter.allowsResolvedTarget("./app", false));
		Assert.assertFalse("bin/app 是目录时不成链", AwesomeLinkFilter.allowsResolvedTarget("bin/app", false));
		Assert.assertTrue("bin/app 是文件时可链", AwesomeLinkFilter.allowsResolvedTarget("bin/app", true));

		Assert.assertFalse("help 里的 app 不应按文件名搜缓存", AwesomeLinkFilter.shouldSearchFileCache("app"));
		Assert.assertFalse("./app 目标不存在时不应按文件名搜缓存", AwesomeLinkFilter.shouldSearchFileCache("./app"));
		Assert.assertFalse("app/ 目标不存在时不应按文件名搜缓存", AwesomeLinkFilter.shouldSearchFileCache("app/"));
		Assert.assertFalse(".../app 截断后只剩裸名，不应按文件名搜缓存", AwesomeLinkFilter.shouldSearchFileCache(".../app"));
		Assert.assertFalse("Dockerfile 只认项目根上的真实文件", AwesomeLinkFilter.shouldSearchFileCache("Dockerfile"));
		Assert.assertFalse("./gradlew 只认拼到根后的真实文件", AwesomeLinkFilter.shouldSearchFileCache("./gradlew"));
		Assert.assertTrue("带扩展名仍走缓存", AwesomeLinkFilter.shouldSearchFileCache("app.js"));
		Assert.assertTrue("./package.json 仍走缓存", AwesomeLinkFilter.shouldSearchFileCache("./package.json"));
		Assert.assertTrue("显式文件路径走缓存", AwesomeLinkFilter.shouldSearchFileCache("bin/app"));
		Assert.assertTrue("FQCN 走缓存", AwesomeLinkFilter.shouldSearchFileCache("awesome.console.IntegrationTest"));

		List<FileLinkMatch> trailingSlash = filter.detectPaths("app/");
		Assert.assertFalse("app/ 应被识别为路径", trailingSlash.isEmpty());
		Assert.assertTrue(
				"path 组本身含尾斜杠，不是只出现在 match 上",
				AwesomeLinkFilter.isExplicitPathCitation(trailingSlash.get(0).path)
		);
	}

	/**
	 * CLI --help 描述里的 app / tools 即使根上有同名目录，也不应上链；
	 * 真正的路径、Dockerfile、./gradlew 仍应可点。
	 * <p>
	 * 必须在 {@code project.getBasePath()} 下造真实目录：{@code addFileToProject} 只写内存 VFS，
	 * {@code processExistingFile} 的 exists 闸门根本走不到。
	 */
	public void testBareWordDoesNotLinkDirectoryButExplicitPathDoes() throws Exception {
		String basePath = getProject().getBasePath();
		Assert.assertNotNull("Test project base path should exist", basePath);

		Path appDir = Path.of(basePath, "app");
		Path toolsDir = Path.of(basePath, "tools");
		Path page = appDir.resolve("page.tsx");
		Path dockerfile = Path.of(basePath, "Dockerfile");
		Path gradlew = Path.of(basePath, "gradlew");
		try {
			Files.createDirectories(appDir);
			Files.createDirectories(toolsDir);
			Files.writeString(page, "export default function Page() { return null; }\n");
			Files.writeString(dockerfile, "FROM scratch\n");
			Files.writeString(gradlew, "#!/bin/sh\n");
			Assert.assertTrue(
					"help 描述里的 app 不应链到根目录 app/",
					filter.extractFileLinksFromLine(
							"  app-server    [experimental] Run the app server or related tooling", 0
					).isEmpty()
			);
			Assert.assertTrue(
					"help 描述里的 tools 不应链到根目录 tools/",
					filter.extractFileLinksFromLine("  debug         Debugging tools", 0).isEmpty()
			);
			Assert.assertTrue(
					"cd app 无斜杠，接受漏链",
					filter.extractFileLinksFromLine("cd app", 0).isEmpty()
			);

			List<Filter.ResultItem> dirLinks = filter.extractFileLinksFromLine("app/", 0);
			assertSingleHyperlinkEndsWith(dirLinks, "/app");

			List<Filter.ResultItem> dotDirLinks = filter.extractFileLinksFromLine("./app", 0);
			assertSingleHyperlinkEndsWith(dotDirLinks, "/app");

			List<Filter.ResultItem> pageLinks = filter.extractFileLinksFromLine(
					"Error in app/page.tsx:10", 0
			);
			assertSingleHyperlinkEndsWith(pageLinks, "app/page.tsx");

			List<Filter.ResultItem> mixedLinks = filter.extractFileLinksFromLine(
					"Run the app server in app/page.tsx", 0
			);
			Assert.assertEquals("同一行只链真正的路径", 1, mixedLinks.size());
			assertSingleHyperlinkEndsWith(mixedLinks, "app/page.tsx");

			List<Filter.ResultItem> dockerLinks = filter.extractFileLinksFromLine("Build with Dockerfile", 0);
			assertSingleHyperlinkEndsWith(dockerLinks, "Dockerfile");

			List<Filter.ResultItem> gradlewLinks = filter.extractFileLinksFromLine("run ./gradlew test", 0);
			assertSingleHyperlinkEndsWith(gradlewLinks, "gradlew");
		} finally {
			Files.deleteIfExists(page);
			Files.deleteIfExists(dockerfile);
			Files.deleteIfExists(gradlew);
			Files.deleteIfExists(appDir);
			Files.deleteIfExists(toolsDir);
		}
	}

	/**
	 * 控制台里写出 bin/app 且确实是文件才成链；help 里的单词 app 即使仓库有
	 * scripts/app，也只是普通文本，不应被做成超链接。
	 * 本用例根上的 {@code app} 是目录；若改成文件，help 里的 app 按口径会成链。
	 */
	public void testBareWordDoesNotLinkHomonymFileInSubdirectory() throws Exception {
		String basePath = getProject().getBasePath();
		Assert.assertNotNull("Test project base path should exist", basePath);
		Path appDir = Path.of(basePath, "app");
		Files.createDirectories(appDir);
		try {
			myFixture.addFileToProject("scripts/app", "#!/bin/sh\necho ok\n");
			filter.manualRebuild();
			waitForReloadsToQuiesce(500, 5000);

			Assert.assertTrue(
					"help 里的 app 不应链到 scripts/app",
					filter.extractFileLinksFromLine(
							"  app-server    [experimental] Run the app server", 0
					).isEmpty()
			);
			List<Filter.ResultItem> pathLinks = filter.extractFileLinksFromLine("Error in scripts/app", 0);
			assertSingleHyperlinkEndsWith(pathLinks, "scripts/app");
		} finally {
			Files.deleteIfExists(appDir);
		}
	}

	/**
	 * 根上真实存在的无扩展名文件（不必是 Dockerfile）被裸名引用时应成链。
	 * 这是口径，不是白名单例外。
	 */
	public void testBareWordLinksOrdinaryRootFile() throws Exception {
		String basePath = getProject().getBasePath();
		Assert.assertNotNull("Test project base path should exist", basePath);
		Path rootFile = Path.of(basePath, "payloadgen");
		try {
			Files.writeString(rootFile, "#!/bin/sh\necho ok\n");
			List<Filter.ResultItem> links = filter.extractFileLinksFromLine(
					"build finished, see payloadgen for the binary", 0
			);
			assertSingleHyperlinkEndsWith(links, "payloadgen");
		} finally {
			Files.deleteIfExists(rootFile);
		}
	}

	/**
	 * git rename 展开后的新路径若是裸词，即使原文花括号里有斜杠，也不得链到根目录。
	 */
	public void testGitRenameBareNewNameDoesNotLinkDirectory() throws Exception {
		String basePath = getProject().getBasePath();
		Assert.assertNotNull("Test project base path should exist", basePath);
		Path appDir = Path.of(basePath, "app");
		Files.createDirectories(appDir);
		try {
			Assert.assertTrue(
					"{docs/foo => app} 展开后是裸词 app，不应链到根上 app/",
					filter.extractFileLinksFromLine(
							" rename {docs/foo => app} (100%)", 0
					).isEmpty()
			);
		} finally {
			Files.deleteIfExists(appDir);
		}
	}

	/**
	 * 根上没有 app/ 时，./app 和 app/ 不得按文件名退化成 scripts/app。
	 */
	public void testDecoratedBareNameDoesNotFallBackToHomonymFile() throws Exception {
		myFixture.addFileToProject("scripts/app", "#!/bin/sh\necho ok\n");
		filter.manualRebuild();
		waitForReloadsToQuiesce(500, 5000);

		Assert.assertTrue(
				"./app 目标不存在时不应退化成 scripts/app",
				filter.extractFileLinksFromLine("./app", 0).isEmpty()
		);
		Assert.assertTrue(
				"app/ 目标不存在时不应退化成 scripts/app",
				filter.extractFileLinksFromLine("app/", 0).isEmpty()
		);
		List<Filter.ResultItem> pathLinks = filter.extractFileLinksFromLine("Error in scripts/app", 0);
		assertSingleHyperlinkEndsWith(pathLinks, "scripts/app");
	}

	/**
	 * 写出 bin/app 且目标是目录时不成链；目标是文件时成链。
	 */
	public void testExplicitBinAppLinksFileButNotDirectory() throws Exception {
		String basePath = getProject().getBasePath();
		Assert.assertNotNull("Test project base path should exist", basePath);
		Path binDir = Path.of(basePath, "bin");
		Path binApp = binDir.resolve("app");
		try {
			Files.createDirectories(binApp);
			Assert.assertTrue(
					"bin/app 是目录时不成链",
					filter.extractFileLinksFromLine("Error in bin/app", 0).isEmpty()
			);
		} finally {
			Files.deleteIfExists(binApp);
			Files.deleteIfExists(binDir);
		}

		try {
			Files.createDirectories(binDir);
			Files.writeString(binApp, "#!/bin/sh\necho ok\n");
			List<Filter.ResultItem> links = filter.extractFileLinksFromLine("Error in bin/app", 0);
			assertSingleHyperlinkEndsWith(links, "bin/app");
		} finally {
			Files.deleteIfExists(binApp);
			Files.deleteIfExists(binDir);
		}
	}

	/**
	 * 带目录的 scripts/app 是显式路径，即使最后一段叫 app 也应上链。
	 */
	public void testExplicitRelativePathToExtensionlessFileStillLinks() throws Exception {
		myFixture.addFileToProject("scripts/app", "#!/bin/sh\necho ok\n");
		filter.manualRebuild();
		waitForReloadsToQuiesce(500, 5000);
		List<Filter.ResultItem> scriptLinks = filter.extractFileLinksFromLine("Error in scripts/app", 0);
		assertSingleHyperlinkEndsWith(scriptLinks, "scripts/app");
	}


	/**
	 * 测试Unicode字符的文件名（中文）
	 */
	public void test_unicode_path_filename() {
		assertPathDetection("unicode 中.txt yay", "中.txt");
	}


	/**
	 * 测试HTTP协议的URL
	 */
	public void testURLHTTP() {
		assertURLDetection("omfg something: http://xkcd.com/ yay", "http://xkcd.com/");
	}


	/**
	 * 测试HTTP协议的IP地址URL
	 */
	public void testURLHTTPWithIP() {
		assertURLDetection("omfg something: http://8.8.8.8/ yay", "http://8.8.8.8/");
	}


	/**
	 * 测试HTTPS协议的URL
	 */
	public void testURLHTTPS() {
		assertURLDetection("omfg something: https://xkcd.com/ yay", "https://xkcd.com/");
	}


	/**
	 * 测试不带路径的HTTP URL
	 */
	public void testURLHTTPWithoutPath() {
		assertURLDetection("omfg something: http://xkcd.com yay", "http://xkcd.com");
	}


	/**
	 * 测试带端口号的FTP URL
	 */
	public void testURLFTPWithPort() {
		assertURLDetection("omfg something: ftp://8.8.8.8:2424 yay", "ftp://8.8.8.8:2424");
	}


	/**
	 * 测试GIT协议的URL
	 */
	public void testURLGIT() {
		assertURLDetection("omfg something: git://8.8.8.8:2424 yay", "git://8.8.8.8:2424");
	}


	/**
	 * 测试IntelliJ IDEA的URL scheme协议
	 */
	public void testURLIntelliJIDEA() {
		assertURLDetection("Open file: idea://open?file=/path/to/MyClass.java&line=25 here", "idea://open?file=/path/to/MyClass.java&line=25");
		assertURLDetection("Navigate: idea://open?file=/src/main/java/App.java&line=10&column=5", "idea://open?file=/src/main/java/App.java&line=10&column=5");
	}


	/**
	 * 测试PhpStorm的URL scheme协议
	 */
	public void testURLPhpStorm() {
		assertURLDetection("Debug here: phpstorm://open?file=/var/www/index.php&line=130 now", "phpstorm://open?file=/var/www/index.php&line=130");
		assertURLDetection("Error at phpstorm://open?file=/app/src/Controller.php&line=45", "phpstorm://open?file=/app/src/Controller.php&line=45");
	}


	/**
	 * 测试WebStorm的URL scheme协议
	 */
	public void testURLWebStorm() {
		assertURLDetection("Check: webstorm://open?file=/project/src/app.js&line=50 please", "webstorm://open?file=/project/src/app.js&line=50");
		assertURLDetection("TypeScript error: webstorm://open?file=/src/components/Button.tsx&line=15&column=8", "webstorm://open?file=/src/components/Button.tsx&line=15&column=8");
	}


	/**
	 * 测试PyCharm的URL scheme协议
	 */
	public void testURLPyCharm() {
		assertURLDetection("Python error: pycharm://open?file=/home/user/script.py&line=10 check it", "pycharm://open?file=/home/user/script.py&line=10");
		assertURLDetection("Traceback: pycharm://open?file=/app/main.py&line=25&column=12", "pycharm://open?file=/app/main.py&line=25&column=12");
	}


	/**
	 * 测试RubyMine的URL scheme协议
	 */
	public void testURLRubyMine() {
		assertURLDetection("Ruby error: rubymine://open?file=/app/controllers/user.rb&line=15 fix", "rubymine://open?file=/app/controllers/user.rb&line=15");
		assertURLDetection("Check rubymine://open?file=/lib/helper.rb&line=8", "rubymine://open?file=/lib/helper.rb&line=8");
	}


	/**
	 * 测试GoLand的URL scheme协议
	 */
	public void testURLGoLand() {
		assertURLDetection("Go panic: goland://open?file=/src/main.go&line=15 here", "goland://open?file=/src/main.go&line=15");
		assertURLDetection("Error at goland://open?file=/pkg/service/handler.go&line=42&column=20", "goland://open?file=/pkg/service/handler.go&line=42&column=20");
	}


	/**
	 * 测试CLion的URL scheme协议
	 */
	public void testURLCLion() {
		assertURLDetection("C++ error: clion://open?file=/src/main.cpp&line=25 check", "clion://open?file=/src/main.cpp&line=25");
		assertURLDetection("Segfault at clion://open?file=/include/utils.h&line=18", "clion://open?file=/include/utils.h&line=18");
	}


	/**
	 * 测试Rider的URL scheme协议
	 */
	public void testURLRider() {
		assertURLDetection("C# error: rider://open?file=/src/Program.cs&line=12 fix", "rider://open?file=/src/Program.cs&line=12");
		assertURLDetection("Exception: rider://open?file=/Controllers/HomeController.cs&line=35&column=16", "rider://open?file=/Controllers/HomeController.cs&line=35&column=16");
	}


	/**
	 * 测试DataGrip的URL scheme协议
	 */
	public void testURLDataGrip() {
		assertURLDetection("SQL error: datagrip://open?file=/queries/select.sql&line=3 check", "datagrip://open?file=/queries/select.sql&line=3");
		assertURLDetection("Query: datagrip://open?file=/scripts/migration.sql&line=20", "datagrip://open?file=/scripts/migration.sql&line=20");
	}


	/**
	 * 测试AppCode的URL scheme协议
	 */
	public void testURLAppCode() {
		assertURLDetection("Swift error: appcode://open?file=/src/ViewController.swift&line=18 fix", "appcode://open?file=/src/ViewController.swift&line=18");
		assertURLDetection("iOS crash: appcode://open?file=/Models/User.swift&line=42", "appcode://open?file=/Models/User.swift&line=42");
	}


	/**
	 * 测试Fleet的URL scheme协议
	 */
	public void testURLFleet() {
		assertURLDetection("Fleet editor: fleet://open?file=/project/src/index.ts&line=7 here", "fleet://open?file=/project/src/index.ts&line=7");
		assertURLDetection("Open: fleet://open?file=/app/main.kt&line=30", "fleet://open?file=/app/main.kt&line=30");
	}


	/**
	 * 测试JetBrains通用URL scheme协议
	 */
	public void testURLJetBrainsGeneric() {
		assertURLDetection("Navigate: jetbrains://idea/navigate/reference?project=MyProject&fqn=com.example.Class here", "jetbrains://idea/navigate/reference?project=MyProject&fqn=com.example.Class");
		assertURLDetection("Open: jetbrains://pycharm/checkout/git?checkout.repo=https://github.com/user/repo", "jetbrains://pycharm/checkout/git?checkout.repo=https://github.com/user/repo");
	}


	/**
	 * 测试JetBrains IDE URL scheme的Windows路径格式
	 */
	public void testURLJetBrainsIDEWindowsPath() {
		assertURLDetection("Windows: idea://open?file=C:/Users/dev/project/Main.java&line=20 check", "idea://open?file=C:/Users/dev/project/Main.java&line=20");
		assertURLDetection("Error: phpstorm://open?file=C:\\xampp\\htdocs\\app\\index.php&line=50", "phpstorm://open?file=C:\\xampp\\htdocs\\app\\index.php&line=50");
	}


	/**
	 * 测试不带协议的Unix风格文件路径
	 */
	public void testURLFILEWithoutSchemeUnixStyle() {
		assertPathDetection("omfg something: /root/something yay", "/root/something");
	}


	/**
	 * 测试不带协议的Windows风格文件路径
	 */
	public void testURLFILEWithoutSchemeWindowsStyle() {
		assertPathDetection("omfg something: C:\\root\\something.java yay", "C:\\root\\something.java");
		assertURLDetection("omfg something: C:\\root\\something.java yay", "C:\\root\\something.java");
	}


	/**
	 * 测试不带协议的Windows混合斜杠路径
	 */
	public void testURLFILEWithoutSchemeWindowsStyleWithMixedSlashes() {
		assertPathDetection("omfg something: C:\\root/something.java yay", "C:\\root/something.java");
		assertURLDetection("omfg something: C:\\root/something.java yay", "C:\\root/something.java");
	}


	/**
	 * 测试file://协议的URL
	 */
	public void testURLFILE() {
		assertURLDetection("omfg something: file:///home/root yay", "file:///home/root");
		assertFilePathDetection("omfg something: {file:}/home/root yay", "{file:}/home/root");
		assertFilePathDetection("omfg something: {file:}C:/Windows/Temp yay", "{file:}C:/Windows/Temp");
		assertPathDetection(
				"WARNING: Illegal reflective access by com.intellij.util.ReflectionUtil (file:/H:/maven/com/jetbrains/intellij/idea/ideaIC/2021.2.1/ideaIC-2021.2.1/lib/util.jar) to field java.io.DeleteOnExitHook.files",
				"file:/H:/maven/com/jetbrains/intellij/idea/ideaIC/2021.2.1/ideaIC-2021.2.1/lib/util.jar"
		);
		assertPathDetection(
				"WARNING: Illegal reflective access by com.intellij.util.ReflectionUtil (file:/src/test/resources/file1.java) to field java.io.DeleteOnExitHook.files",
				"file:/src/test/resources/file1.java"
		);
	}


	/**
	 * 测试带用户名密码的FTP URL
	 */
	public void testURLFTPWithUsernameAndPath() {
		assertURLDetection("omfg something: ftp://user:password@xkcd.com:1337/some/path yay", "ftp://user:password@xkcd.com:1337/some/path");
	}


	/**
	 * 测试括号内的URL
	 */
	public void testURLInsideBrackets() {
		assertPathDetection("something (C:\\root\\something.java) blabla", "C:\\root\\something.java");
		assertURLDetection("something (C:\\root\\something.java) blabla", "C:\\root\\something.java");
	}


	/**
	 * 测试Windows正斜杠路径
	 */
	public void testWindowsDirectoryBackwardSlashes() {
		assertPathDetection("C:/Windows/Temp/test.tsx:5:3", "C:/Windows/Temp/test.tsx:5:3", 5, 3);
	}


	/**
	 * 测试过长的行列号（应该被忽略）
	 */
	public void testOverlyLongRowAndColumnNumbers() {
		assertPathDetection("test.tsx:123123123123123:12312312312312321", "test.tsx:123123123123123:12312312312312321", 0, 0);
	}


	/**
	 * 测试TypeScript编译器错误消息格式
	 */
	public void testTSCErrorMessages() {
		assertPathDetection("C:/project/node_modules/typescript/lib/lib.webworker.d.ts:1930:6:", "C:/project/node_modules/typescript/lib/lib.webworker.d.ts:1930:6", 1930, 6);
		assertURLDetection("C:/project/node_modules/typescript/lib/lib.webworker.d.ts:1930:6:", "C:/project/node_modules/typescript/lib/lib.webworker.d.ts:1930:6:");
	}


	/**
	 * 测试Python Traceback中带引号的文件路径
	 */
	public void testPythonTracebackWithQuotes() {
		assertPathDetection("File \"/Applications/plugins/python-ce/helpers/pycharm/teamcity/diff_tools.py\", line 38", "\"/Applications/plugins/python-ce/helpers/pycharm/teamcity/diff_tools.py\", line 38", 38);
	}


	/**
	 * 测试AngularJS中@符号的模块路径
	 */
	public void testAngularJSAtModule() {
		assertPathDetection("src/app/@app/app.module.ts:42:5", "src/app/@app/app.module.ts:42:5", 42, 5);
	}


	/**
	 * 测试C#堆栈跟踪格式
	 */
	public void testCsharpStacktrace() {
		assertPathDetection(
				"at Program.<Main>$(String[] args) in H:\\test\\ConsoleApp\\ConsoleApp\\Program.cs:line 4",
				"H:\\test\\ConsoleApp\\ConsoleApp\\Program.cs:line 4",
				4
		);
	}


	/**
	 * 测试Java堆栈跟踪格式
	 */
	public void testJavaStacktrace() {
		assertPathDetection("at Build_gradle.<init>(build.gradle.kts:9)", "build.gradle.kts:9", 9);
		assertPathDetection(
				"at awesome.console.AwesomeLinkFilterTest.testFileWithoutDirectory(AwesomeLinkFilterTest.java:14)",
				"awesome.console.AwesomeLinkFilterTest.testFileWithoutDirectory",
				"AwesomeLinkFilterTest.java:14"
		);
		assertPathDetection(
				"at redis.clients.jedis.util.Pool.getResource(Pool.java:59) ~[jedis-3.0.0.jar:?]",
				"redis.clients.jedis.util.Pool.getResource",
				"Pool.java:59"
		);
	}


	/**
	 * 测试Gradle堆栈跟踪格式
	 */
	public void testGradleStacktrace() {
		assertPathDetection("Gradle build task failed with an exception: Build file 'build.gradle' line: 14", "'build.gradle' line: 14", 14);
	}


	/**
	 * 测试路径末尾的冒号
	 */
	public void testPathColonAtTheEnd() {
		assertPathDetection("colon at the end: resources/file1.java:5:1:", "resources/file1.java:5:1", 5, 1);
		assertSimplePathDetection("colon at the end: %s:", TEST_DIR_WINDOWS + "\\file1.java:5:4", 5, 4);
	}


	/**
	 * 测试行列号之间有可变空格的情况
	 */
	public void testLineNumberAndColumnWithVariableWhitespace() {
		assertPathDetection("With line: file1.java: 5  :   5 ", "file1.java: 5  :   5", 5, 5);
		assertPathDetection("With line: src/test.js:  55   ", "src/test.js:  55", 55);
		assertPathDetection("From stack trace: src\\api\\service.ts( 29  ,   50 )  ", "src\\api\\service.ts( 29  ,   50 )", 29, 50);
		assertPathDetection("/home/me/project/run.java:[ 245  ,   15  ] ", "/home/me/project/run.java:[ 245  ,   15  ]", 245, 15);
		assertPathDetection("bla-bla at (AwesomeLinkFilter.java:  150) something", "AwesomeLinkFilter.java:  150", 150);
		assertPathDetection(
				"at Program.<Main>$(String[] args) in H:\\test\\ConsoleApp\\ConsoleApp\\Program.cs:    line    4    ",
				"H:\\test\\ConsoleApp\\ConsoleApp\\Program.cs:    line    4",
				4
		);
	}


	/**
	 * 测试非法的行列号（应该被忽略）
	 */
	public void testIllegalLineNumberAndColumn() {
		assertPathDetection("Vue2 build: static/css/app.b8050232.css (259 KiB)", "static/css/app.b8050232.css");
	}


	/**
	 * 测试包含点号的路径（.、..、.gitignore等）
	 */
	public void testPathWithDots() {
		assertPathDetection("Path: ./intellij-awesome-console/src ", "./intellij-awesome-console/src");
		assertPathDetection("Path: ../intellij-awesome-console/src ", "../intellij-awesome-console/src");
		assertPathDetection("File: .gitignore ", ".gitignore");
		assertPathDetection("File ./src/test/resources/subdir/./file1.java", "./src/test/resources/subdir/./file1.java");
		assertPathDetection("File ./src/test/resources/subdir/../file1.java", "./src/test/resources/subdir/../file1.java");
	}


	/**
	 * 测试UNC路径（Windows网络路径）
	 */
	public void testUncPath() {
		assertPathDetection("UNC path: \\\\localhost\\c$", "\\\\localhost\\c$");
		assertPathDetection("UNC path: \\\\server\\share\\folder\\myfile.txt", "\\\\server\\share\\folder\\myfile.txt");
		assertPathDetection("UNC path: \\\\123.123.123.123\\share\\folder\\myfile.txt", "\\\\123.123.123.123\\share\\folder\\myfile.txt");
		assertPathDetection("UNC path: file://///localhost/c$", "file://///localhost/c$");
	}


	/**
	 * 测试带引号的路径（处理包含空格的路径）
	 */
	public void testPathWithQuotes() {
		assertPathDetection("Path: src/test/resources/中文 空格.txt ", "空格.txt");
		assertPathDetection("Path: \"C:\\Program Files (x86)\\Windows NT\" ", "\"C:\\Program Files (x86)\\Windows NT\"");
		assertPathDetection("Path: \"src/test/resources/中文 空格.txt\" ", "\"src/test/resources/中文 空格.txt\"");
		assertFilePathDetection("path: \"{file:}src/test/resources/中文 空格.txt\" ", "\"{file:}src/test/resources/中文 空格.txt\"");
		assertPathDetection("Path: \"  src/test/resources/中文 空格.txt  \" ", "\"  src/test/resources/中文 空格.txt  \"");
		assertPathDetection("Path: \"src/test/resources/中文 空格.txt\":5:4 ", "\"src/test/resources/中文 空格.txt\":5:4", 5, 4);
		// TODO maybe row:col is enclosed in quotes?
		// assertPathDetection("Path: \"src/test/resources/中文 空格.txt:5:4\" ", "\"src/test/resources/中文 空格.txt:5:4\"", 5, 4);
		assertPathDetection("Path: \"src/test/resources/subdir/file1.java\" ", "\"src/test/resources/subdir/file1.java\"");
		assertPathDetection("Path: \"src/test/  resources/subdir/file1.java\" ", "\"src/test/  resources/subdir/file1.java\"");
		assertPathDetection("Path: \"src/test/resources/subdir/file1.java \" ", "\"src/test/resources/subdir/file1.java \"");
		assertPathDetection("Path: \"src/test/resources/subdir/ file1.java\" ", "\"src/test/resources/subdir/ file1.java\"");
		assertPathDetection("Path: \"src/test/resources/subdir /file1.java\" ", "\"src/test/resources/subdir /file1.java\"");
	}


	/**
	 * 测试未闭合引号的路径
	 */
	public void testPathWithUnclosedQuotes() {
		Assert.assertTrue(filter.detectPaths("\"src/test/resources/中文 空格.txt").isEmpty());
		assertPathDetection("Path: src/test/resources/中文 空格.txt\"", "src/test/resources/中文", "空格.txt");
		Assert.assertTrue(filter.detectPaths("\"src/test/resources/中文 空格.txt'").isEmpty());
		assertPathDetection("Path: src/test/resources/中文 空格.txt]", "src/test/resources/中文", "空格.txt");
		assertPathDetection("Path: \"src/test/resources/中文 空格.txt\" \"src/test/resources/另一个文件.txt\"",
				"\"src/test/resources/中文 空格.txt\"", "\"src/test/resources/另一个文件.txt\"");
	}


	/**
	 * 测试逗号或分号分隔的多个路径
	 */
	public void testPathSeparatedByCommaOrSemicolon() {
		final String[] paths = new String[]{
				"%s\\file1.java,%s\\file2.java;%s\\file3.java".replace("%s", TEST_DIR_WINDOWS),
				"%s/file1.java,%s/file2.java;%s/file3.java".replace("%s", TEST_DIR_WINDOWS2),
				"%s/file1.java,%s/file2.java;%s/file3.java".replace("%s", TEST_DIR_UNIX),
				"src/test/resources/file1.java,src/test/resources/file1.py;src/test/resources/testfile"
		};
		final String desc = "Comma or semicolon separated paths: ";

		for (final String path : paths) {
			final String[] files = path.split("[,;]");
			assertPathDetection(desc + path, files);
			assertPathDetection(
					String.format(desc + "%s:20:1,%s:20:5;%s:20:10", (Object[]) files),
					files[0] + ":20:1", files[1] + ":20:5", files[2] + ":20:10"
			);
			assertFilePathDetection(desc + "{file:}" + path, "{file:}" + files[0], files[1], files[2]);
			assertFilePathDetection(
					String.format(desc + "{file:}%s,{file:}%s;{file:}%s", (Object[]) files),
					"{file:}" + files[0], "{file:}" + files[1], "{file:}" + files[2]
			);
		}
	}


	/**
	 * 测试被括号、方括号、引号包围的路径
	 */
	public void testPathSurroundedBy() {
		final String[] files = new String[]{
				"file1.java",
				TEST_DIR_WINDOWS + "\\file1.java",
				TEST_DIR_WINDOWS2 + "/file1.java",
				TEST_DIR_UNIX + "/file1.java"
		};
		final String desc = "Path surrounded by: ";

		for (final String pair : new String[]{"()", "[]", "''", "\"\""}) {
			final String start = String.valueOf(pair.charAt(0));
			final String end = String.valueOf(pair.charAt(1));
			final boolean isDoubleQuote = "\"".equals(start);

			for (final String file : files) {
				final String line = start + file + end;
				assertPathDetection(desc + line, isDoubleQuote ? line : file);
			}

			if (isDoubleQuote) {
				assertPathDetection(desc + "\"awesome.console.IntegrationTest\":2", "\"awesome.console.IntegrationTest\":2", 2);
				assertPathDetection(desc + "\"awesome.console.IntegrationTest:10:\"", "\"awesome.console.IntegrationTest:10:\"", 0);
				Assert.assertTrue(filter.detectPaths("\"awesome.console.IntegrationTest:30").isEmpty());
				assertPathDetection(desc + "awesome.console.IntegrationTest:40\"", "awesome.console.IntegrationTest:40", 40);
				assertPathDetection(desc + "\"awesome.console.IntegrationTest:45,awesome.console.IntegrationTest:50\"",
						"\"awesome.console.IntegrationTest:45,awesome.console.IntegrationTest:50\"");
			} else {
				assertPathDetection(desc + start + "awesome.console.IntegrationTest:2" + end, "awesome.console.IntegrationTest:2", 2);
				assertPathDetection(desc + start + "awesome.console.IntegrationTest:10:" + end, "awesome.console.IntegrationTest:10", 10);
				assertPathDetection(desc + start + "awesome.console.IntegrationTest:30", "awesome.console.IntegrationTest:30", 30);
				assertPathDetection(desc + "awesome.console.IntegrationTest:40" + end, "awesome.console.IntegrationTest:40", 40);
				assertPathDetection(
						desc + start + "awesome.console.IntegrationTest:45,awesome.console.IntegrationTest:50" + end,
						"awesome.console.IntegrationTest:45",
						"awesome.console.IntegrationTest:50"
				);
			}

			assertURLDetection(String.format("something %sfile:///tmp%s blabla", start, end), "file:///tmp");
			final String expected = "{file:}/tmp";
			final String line = start + expected + end;
			assertFilePathDetection(desc + line, isDoubleQuote ? line : expected);
		}
	}


	/**
	 * 测试TypeScript编译器输出格式
	 */
	public void testTypeScriptCompiler() {
		assertPathDetection("error TS18003: No inputs were found in config file 'tsconfig.json'.", "tsconfig.json");

		assertPathDetection(
				"file1.ts:5:13 - error TS2475: 'const' enums can only be used in property or index access expressions or the right hand side of an import declaration or export assignment or type query.\n",
				"file1.ts:5:13",
				5, 13
		);
		assertPathDetection("5 console.log(Test);");
		assertUrlNoMatches("", "              ~~~~");
		assertPathDetection("\n\nFound 1 error in file1.ts:5", "file1.ts:5", 5);
	}


	/**
	 * 测试路径边界情况（以点结尾等）
	 */
	public void testPathBoundary() {
		// 独立的 . 和 .. 不应该被识别为有效路径
		assertPathNoMatches("Path: ", ".");
		assertPathNoMatches("Path: ", "..");
		assertPathDetection("Path end with a dot: file1.java.", "file1.java");
		assertPathDetection("Path end with a dot: \"file1.java\".", "\"file1.java\"");
		assertPathDetection("Path end with a dot: src/test/resources/subdir/.", "src/test/resources/subdir/.");
		assertPathDetection("Path end with a dot: src/test/resources/subdir/..", "src/test/resources/subdir/..");
		assertPathDetection("Path end with a dot: src/test/resources/subdir...", "src/test/resources/subdir");

		final String file = TEST_DIR_WINDOWS + "\\file1.java";
		assertSimplePathDetection("╭─[%s]", file + ":19:2", 19, 2);
		assertSimplePathDetection("╭─[%s]", file + ":19", 19);
		assertSimplePathDetection("╭─ %s", file + ":19:10", 19, 10);
		assertSimplePathDetection("--> [%s]", file + ":19:5", 19, 5);
		assertSimplePathDetection("--> %s", file + ":19:3", 19, 3);
	}


	/**
	 * 测试非法字符（控制字符）
	 */
	public void testIllegalChar() {
		assertPathDetection("Illegal char: \u0001file1.java", "file1.java");
		assertPathDetection("Illegal char: \u001ffile1.java", "file1.java");
		assertPathDetection("Illegal char: \u0021file1.java", "!file1.java");
		assertPathDetection("Illegal char: \u007ffile1.java", "file1.java");
	}


	/**
	 * 测试Windows驱动器根目录
	 */
	public void testWindowsDriveRoot() {
		final String desc = "Windows drive root: ";

		assertSimplePathDetection(desc, "C:\\");
		assertSimplePathDetection(desc, "C:/");
		assertSimplePathDetection(desc, "C:\\\\");
		assertSimplePathDetection(desc, "C:\\/");

		// `C:` without a slash is an invalid Windows drive
		assertPathDetection(desc + "C:", "C");
	}


	/**
	 * 测试JAR文件URL格式
	 */
	public void testJarURL() {
		String desc = "File in JDK source: ";
		final String JdkFile = JAVA_HOME + "/lib/src.zip!/java.base/java/";

		assertSimplePathDetection(desc, JdkFile + "lang/Thread.java");

		for (final String protocol : getJarFileProtocols(JAVA_HOME)) {
			assertSimplePathDetection(desc, protocol + JdkFile + "io/File.java");
		}

		desc = "File in Jar: ";
		String file = "gradle/wrapper/gradle-wrapper.jar!/org/gradle/cli/CommandLineOption.class";
		assertSimplePathDetection(desc, file);
		assertSimplePathDetection(desc, file + ":31:26", 31, 26);

		file = "jar:file:/H:/maven/com/jetbrains/intellij/idea/ideaIC/2021.2.1/ideaIC-2021.2.1/lib/slf4j.jar!/org/slf4j/impl/StaticLoggerBinder.class";
		assertPathDetection(String.format("SLF4J: Found binding in [%s]", file), file);

		file = "jar:https://repo1.maven.org/maven2/org/jetbrains/kotlin/kotlin-stdlib-common/1.9.23/kotlin-stdlib-common-1.9.23.jar";
		assertURLDetection("Remote Jar File: " + file, file);


		// 测试 jar:http:// 协议（HTTP Maven 仓库）
		file = "jar:http://repo1.maven.org/maven2/commons-lang/commons-lang/2.6/commons-lang-2.6.jar!/org/apache/commons/lang/StringUtils.class";
		assertURLDetection("HTTP Jar File: " + file, file);

		// 测试 jar:https:// 协议（带内部路径）
		file = "jar:https://repo1.maven.org/maven2/org/apache/commons/commons-lang3/3.12.0/commons-lang3-3.12.0.jar!/org/apache/commons/lang3/StringUtils.class";
		assertURLDetection("HTTPS Jar File with entry: " + file, file);

		// 测试 jar:///path 格式（隐式 file 协议，三斜杠）
		desc = "Implicit file protocol (triple slash): ";
		for (final String path : new String[]{JAVA_HOME + "/lib/src.zip!/java.base/java/io/File.java"}) {
			assertSimplePathDetection(desc, "jar:///" + path);
		}

		// 测试 jar:/path 格式（隐式 file 协议，单斜杠）
		desc = "Implicit file protocol (single slash): ";
		for (final String path : new String[]{JAVA_HOME + "/lib/src.zip!/java.base/java/lang/String.java"}) {
			assertSimplePathDetection(desc, "jar:/" + path);
		}
		// `!/xxx` is an invalid Jar URL, but is a legal path. Check if the file exists.
		desc = "Invalid Jar URL: ";
		assertSimplePathDetection(desc, "gradle/wrapper/!/org/gradle/cli/CommandLineOption.class");
		assertSimplePathDetection(desc, "!/org/gradle/cli/CommandLineOption.class");
	}


	/**
	 * 测试Git控制台输出
	 */
	public void testGit() {
		System.out.println("Git console log: ");
		assertPathDetection("warning: LF will be replaced by CRLF in README.md.", "README.md");
		assertPathDetection(
				"git update-index --cacheinfo 100644,5aaaff66f4b74af2f534be30b00020c93585f9d9,src/main/java/awesome/console/AwesomeLinkFilter.java --",
				"src/main/java/awesome/console/AwesomeLinkFilter.java"
		);
		assertURLDetection(
				"fatal: unable to access 'https://github.com/anthraxx/intellij-awesome-console.git/': schannel: failed to receive handshake, SSL/TLS connection failed",
				"https://github.com/anthraxx/intellij-awesome-console.git/"
		);
		assertPathDetection("rename packages/frontend/core/src/modules/pdf/renderer/{worker.ts => pdf.worker.ts}", "packages/frontend/core/src/modules/pdf/renderer/{worker.ts => pdf.worker.ts}");
        assertPathDetection("rename packages/frontend/core/src/blocksuite/ai/{chat-panel/components => components/ai-chat-chips}/file-chip.ts", "packages/frontend/core/src/blocksuite/ai/{chat-panel/components => components/ai-chat-chips}/file-chip.ts");
		assertPathDetection("rename packages/frontend/admin/src/modules/{config => about}/index.tsx ", "packages/frontend/admin/src/modules/{config => about}/index.tsx");
		assertPathDetection("rename blocksuite/affine/widgets/{widget-slash-menu => slash-menu}/tsconfig.json", "blocksuite/affine/widgets/{widget-slash-menu => slash-menu}/tsconfig.json");
		assertPathDetection("rename app/tbds-manager-web/{jsconfig_bak.json => jsconfig.json}", "app/tbds-manager-web/{jsconfig_bak.json => jsconfig.json}");
		assertPathDetection("rename app/tbds-manager-web/{jsconfig_bak.json => jsconfig.json} (100%)", "app/tbds-manager-web/{jsconfig_bak.json => jsconfig.json}");
		assertPathDetection("rename module/statics/tcff3/src/app/{AppRoot.js => AppRoot.jsx}", "module/statics/tcff3/src/app/{AppRoot.js => AppRoot.jsx}");
		assertPathDetection("rename .../serviceController/{starRocksWork => components}/AppTopo/AppTopo.jsx", ".../serviceController/{starRocksWork => components}/AppTopo/AppTopo.jsx");
		assertPathDetection(
				"rename web/src/components/visualizations/{s06-context-compact.tsx => s08-context-compact.tsx} (77%)",
				"web/src/components/visualizations/{s06-context-compact.tsx => s08-context-compact.tsx}"
		);
		assertPathDetection("rename {old-pkg => new-pkg}/src/index.ts (100%)", "{old-pkg => new-pkg}/src/index.ts");
		assertPathDetection("rename packages/@scope/pkg/{a.ts => b.ts}", "packages/@scope/pkg/{a.ts => b.ts}");

		// git diff --stat / git pull --stat 会从左侧截断长路径
		assertPathDetection(
				" .../src/pages/clusterService/serviceController/roleInstance/Add/ESTags.tsx | 3",
				".../src/pages/clusterService/serviceController/roleInstance/Add/ESTags.tsx"
		);
		assertPathDetection(
				" .../pages/clusterService/serviceController/roleInstance/Add/HostModal.tsx | 2",
				".../pages/clusterService/serviceController/roleInstance/Add/HostModal.tsx"
		);
		assertPathDetection(
				" .../serviceController/roleInstance/Add/__tests__/installedSize.test.ts | 4",
				".../serviceController/roleInstance/Add/__tests__/installedSize.test.ts"
		);
		assertPathDetection(
				" .../pages/clusterService/serviceController/roleInstance/Add/installedSize.ts | 2",
				".../pages/clusterService/serviceController/roleInstance/Add/installedSize.ts"
		);

		// git pull / merge 的 create/delete mode 行：正则应识别路径（与文件是否仍存在无关）
		assertPathDetection(" create mode 100644 e2e/dashboard/package.json", "e2e/dashboard/package.json");
		assertPathDetection(" delete mode 100644 e2e/dashboard/package.json", "e2e/dashboard/package.json");
		assertPathDetection(" delete mode 100644 e2e/dashboard/public/index.html", "e2e/dashboard/public/index.html");
		assertPathDetection(" delete mode 100644 e2e/dashboard/server.js", "e2e/dashboard/server.js");
	}

	/**
	 * git pull 的 delete mode 行：路径已被删除，即使项目中还有同名文件，
	 * 也不应按文件名回退生成超链接（否则 package.json / index.html 可点，
	 * 而唯一的 server.js 不可点）。
	 * <p>
	 * 先放 decoy，并用它的完整相对路径确认 fileCache 已索引；
	 * 纯文件名只认项目根，不得链到 other/ 下的同名文件。
	 */
	public void testGitPullDeleteModeDoesNotLinkUnrelatedSameNamedFile() throws Exception {
		myFixture.addFileToProject("other/package.json", "{}\n");
		myFixture.addFileToProject("other/index.html", "<html></html>\n");
		myFixture.addFileToProject("other/server.js", "console.log('decoy');\n");
		filter.manualRebuild();
		waitForReloadsToQuiesce(500, 5000);

		for (String fileName : new String[]{"package.json", "index.html", "server.js"}) {
			Assert.assertFalse(
					"完整路径 " + fileName + " 应可链（cache canary）",
					filter.extractFileLinksFromLine("Error in other/" + fileName, 0).isEmpty()
			);
			Assert.assertTrue(
					"纯文件名 " + fileName + " 不得链到 other/ 下的同名文件",
					filter.extractFileLinksFromLine("Error in " + fileName, 0).isEmpty()
			);
		}

		Assert.assertTrue(
				"Deleted server.js should not link to an unrelated server.js",
				filter.extractFileLinksFromLine(" delete mode 100644 e2e/dashboard/server.js", 0).isEmpty()
		);
		Assert.assertTrue(
				"Deleted package.json should not link to an unrelated package.json",
				filter.extractFileLinksFromLine(" delete mode 100644 e2e/dashboard/package.json", 0).isEmpty()
		);
		Assert.assertTrue(
				"Deleted index.html should not link to an unrelated index.html",
				filter.extractFileLinksFromLine(" delete mode 100644 e2e/dashboard/public/index.html", 0).isEmpty()
		);
	}

	/**
	 * git delete 仓库根下的纯文件名：不得按文件名回退到子目录同名文件。
	 * <p>
	 * 带目录的 delete mode 已走精确相对路径；根文件没有 {@code /}，
	 * 旧逻辑会退化成 suffix 匹配，于是 {@code delete mode 100644 package.json}
	 * 会点到仍存活的 {@code other/package.json}。
	 */
	public void testGitPullDeleteModeRootFileDoesNotLinkHomonym() throws Exception {
		myFixture.addFileToProject("other/package.json", "{}\n");
		filter.manualRebuild();
		waitForReloadsToQuiesce(500, 5000);

		Assert.assertFalse(
				"完整路径 other/package.json 应可链（cache canary）",
				filter.extractFileLinksFromLine("Error in other/package.json", 0).isEmpty()
		);
		Assert.assertTrue(
				"普通日志 package.json 不得链到 other/package.json",
				filter.extractFileLinksFromLine("Error in package.json", 0).isEmpty()
		);
		Assert.assertTrue(
				"Deleted root package.json should not link to other/package.json",
				filter.extractFileLinksFromLine(" delete mode 100644 package.json", 0).isEmpty()
		);
		Assert.assertTrue(
				"./package.json delete mode 同样不得回退到子目录同名文件",
				filter.extractFileLinksFromLine(" delete mode 100644 ./package.json", 0).isEmpty()
		);
	}

	/**
	 * Git 摘要行里的纯文件名（create / modify / status deleted / rename）
	 * 与 delete mode 同一口径：不得按文件名回退到子目录同名文件。
	 */
	public void testGitSummaryRootFilenameDoesNotLinkHomonym() throws Exception {
		myFixture.addFileToProject("other/package.json", "{}\n");
		filter.manualRebuild();
		waitForReloadsToQuiesce(500, 5000);

		Assert.assertFalse(
				"完整路径 other/package.json 应可链（cache canary）",
				filter.extractFileLinksFromLine("Error in other/package.json", 0).isEmpty()
		);
		Assert.assertTrue(
				"普通日志 package.json 不得链到 other/package.json",
				filter.extractFileLinksFromLine("Error in package.json", 0).isEmpty()
		);
		assertPathDetection(" create mode 100644 package.json", "package.json");
		assertPathDetection("\tnew file:   package.json", "package.json");
		assertPathDetection("\tmodified:   package.json", "package.json");
		assertPathDetection("\tdeleted:    package.json", "package.json");
		assertPathDetection(
				" rename {gone.json => package.json} (100%)",
				"{gone.json => package.json}"
		);
		Assert.assertTrue(
				"create mode 根文件不得链到 other/package.json",
				filter.extractFileLinksFromLine(" create mode 100644 package.json", 0).isEmpty()
		);
		Assert.assertTrue(
				"./package.json create mode 同样不得回退",
				filter.extractFileLinksFromLine(" create mode 100644 ./package.json", 0).isEmpty()
		);
		Assert.assertTrue(
				"new file: 根文件不得链到 other/package.json",
				filter.extractFileLinksFromLine("\tnew file:   package.json", 0).isEmpty()
		);
		Assert.assertTrue(
				"modified: 根文件不得链到 other/package.json",
				filter.extractFileLinksFromLine("\tmodified:   package.json", 0).isEmpty()
		);
		Assert.assertTrue(
				"deleted: 根文件不得链到 other/package.json",
				filter.extractFileLinksFromLine("\tdeleted:    package.json", 0).isEmpty()
		);
		Assert.assertTrue(
				"rename 到根上纯文件名不得链到 other/package.json",
				filter.extractFileLinksFromLine(
						" rename {gone.json => package.json} (100%)", 0
				).isEmpty()
		);
	}

	/**
	 * git status 的 deleted: 带目录路径，与 delete mode 一样不得后缀回退到更长的仍存活文件。
	 */
	public void testGitStatusDeletedPathDoesNotFallBackToLongerLiveSuffix() throws Exception {
		myFixture.addFileToProject("apps/e2e/dashboard/package.json", "{}\n");
		filter.manualRebuild();
		waitForReloadsToQuiesce(500, 5000);

		Assert.assertFalse(
				"更长后缀的存活文件本身必须可链（缓存 canary）",
				filter.extractFileLinksFromLine("Error in apps/e2e/dashboard/package.json", 0).isEmpty()
		);
		Assert.assertTrue(
				"deleted: e2e/dashboard/package.json 不得回退到 apps/e2e/...",
				filter.extractFileLinksFromLine(
						"\tdeleted:    e2e/dashboard/package.json", 0
				).isEmpty()
		);
		Assert.assertTrue(
				"modified: e2e/dashboard/package.json 同样不得后缀回退到 apps/e2e/...",
				filter.extractFileLinksFromLine(
						"\tmodified:   e2e/dashboard/package.json", 0
				).isEmpty()
		);
	}

	/**
	 * {@code delete mode} / {@code deleted:} 只是 Git 文案：精确路径文件仍在则成链。
	 */
	public void testGitDeleteLineLinksWhenExactFileExists() throws Exception {
		myFixture.addFileToProject("i18n/README.md", "# readme\n");
		filter.manualRebuild();
		waitForReloadsToQuiesce(500, 5000);

		Assert.assertFalse(
				"普通日志里的 i18n/README.md 仍应可链（cache canary）",
				filter.extractFileLinksFromLine("Error in i18n/README.md", 0).isEmpty()
		);
		List<Filter.ResultItem> deleteModeLinks = filter.extractFileLinksFromLine(
				" delete mode 100644 i18n/README.md", 0);
		Assert.assertFalse("delete mode 且文件仍在时应成链", deleteModeLinks.isEmpty());
		assertSingleHyperlinkEndsWith(deleteModeLinks, "i18n/README.md");

		List<Filter.ResultItem> deletedLinks = filter.extractFileLinksFromLine(
				"\tdeleted:    i18n/README.md", 0);
		Assert.assertFalse("deleted: 且文件仍在时应成链", deletedLinks.isEmpty());
		assertSingleHyperlinkEndsWith(deletedLinks, "i18n/README.md");

		List<Filter.ResultItem> statLinks = filter.extractFileLinksFromLine(
				" i18n/README.md | 20 -", 0);
		Assert.assertFalse("--stat 仅删除且文件仍在时应成链", statLinks.isEmpty());
		assertSingleHyperlinkEndsWith(statLinks, "i18n/README.md");
	}

	/**
	 * Git 摘要根文件：仓库根上文件还在时，{@code delete mode} 应成链。
	 */
	public void testGitDeleteModeRootFileLinksWhenPresent() throws Exception {
		String basePath = getProject().getBasePath();
		Assert.assertNotNull("测试项目 basePath 应存在", basePath);
		Path rootFile = Path.of(basePath, "package.json");
		Files.createDirectories(rootFile.getParent());
		Files.writeString(rootFile, "{}\n");
		try {
			List<Filter.ResultItem> links = filter.extractFileLinksFromLine(
					" delete mode 100644 package.json", 0);
			Assert.assertFalse("根上 package.json 仍在时 delete mode 应成链", links.isEmpty());
			assertSingleHyperlinkEndsWith(links, "package.json");

			List<Filter.ResultItem> shortLinks = filter.extractFileLinksFromLine(
					" D package.json", 0);
			Assert.assertEquals(1, shortLinks.size());
			assertSingleHyperlinkEndsWith(shortLinks, "package.json");

			myFixture.addFileToProject("other/package.json", "{\"decoy\":true}\n");
			filter.manualRebuild();
			waitForReloadsToQuiesce(500, 5000);
			List<Filter.ResultItem> ordinaryLinks = filter.extractFileLinksFromLine(
					"Error in package.json", 0);
			Assert.assertEquals("普通日志 package.json 只链项目根", 1, ordinaryLinks.size());
			String ordinaryPath = ((SingleFileFileHyperlinkInfo) ordinaryLinks.get(0).getHyperlinkInfo())
					.getFilePath().replace('\\', '/');
			Assert.assertTrue(
					"应链到项目根 package.json，实际: " + ordinaryPath,
					ordinaryPath.endsWith("/package.json") || ordinaryPath.equals("package.json")
			);
			Assert.assertFalse(
					"普通日志不得链到 other/package.json，实际: " + ordinaryPath,
					ordinaryPath.contains("/other/")
			);
		} finally {
			Files.deleteIfExists(rootFile);
		}
	}

	/**
	 * git pull --stat：引用路径不是已知根下的精确相对路径时，
	 * 仅删除和含新增都不得后缀回退到更长的存活文件。
	 */
	public void testGitDiffStatDeletedPathDoesNotLink() throws Exception {
		myFixture.addFileToProject("apps/src/pages/tbds/chat-ui/hooks/useChatLogic.ts", "export {}\n");
		filter.manualRebuild();
		waitForReloadsToQuiesce(500, 5000);

		Assert.assertFalse(
				"更长后缀的存活文件本身必须可链（缓存 canary）",
				filter.extractFileLinksFromLine(
						"Error in apps/src/pages/tbds/chat-ui/hooks/useChatLogic.ts", 0
				).isEmpty()
		);
		Assert.assertTrue(
				"--stat 仅删除不得回退到 apps/src/...",
				filter.extractFileLinksFromLine(
						" src/pages/tbds/chat-ui/hooks/useChatLogic.ts | 372 -", 0
				).isEmpty()
		);
		Assert.assertTrue(
				"含新增的 --stat 同样不得把 src/... 后缀链到 apps/src/...",
				filter.extractFileLinksFromLine(
						" src/pages/tbds/chat-ui/hooks/useChatLogic.ts | 10 +++++", 0
				).isEmpty()
		);
	}

	/**
	 * 段边界诱饵矩阵：后缀匹配必须按路径段对齐，不能用字符级 endsWith。
	 * <p>
	 * 上一版用裸 {@code endsWith} 时，只有当诱饵目录名与目标首段"共享尾字符"才会暴露问题，
	 * 而当时的诱饵 {@code apps/dashboard} 恰好不共享，测试因此假绿。这里穷举
	 * 「诱饵目录名以目标首段为后缀」的各种形态，任何一条命中都说明段边界判定失效。
	 */
	public void testPathSuffixMatchRespectsSegmentBoundary() throws Exception {
		// 诱饵目录名均以目标首段 "e2e" 作为字符后缀，但不是同一个路径段
		myFixture.addFileToProject("apps/my-e2e/dashboard/package.json", "{}\n");
		myFixture.addFileToProject("apps/pre2e/dashboard/package.json", "{}\n");
		myFixture.addFileToProject("apps/x-e2e/dashboard/package.json", "{}\n");
		filter.manualRebuild();
		waitForReloadsToQuiesce(500, 5000);

		// canary：诱饵本身按完整后缀仍必须可点，排除"缓存为空导致假绿"
		Assert.assertFalse(
				"Decoy itself must stay linkable via its own full suffix (cache canary)",
				filter.extractFileLinksFromLine("Error in apps/my-e2e/dashboard/package.json", 0).isEmpty()
		);

		Assert.assertTrue(
				"Suffix e2e/dashboard/package.json must not match apps/my-e2e/... on character boundary",
				filter.extractFileLinksFromLine(" delete mode 100644 e2e/dashboard/package.json", 0).isEmpty()
		);
	}

	/**
	 * 段边界判定的直接单元验证，覆盖整串相等、段对齐、字符对齐但段不对齐三类。
	 */
	public void testEndsWithPathSegments() {
		Assert.assertTrue(AwesomeLinkFilter.endsWithPathSegments(
				"a/b/c.txt", "b/c.txt"));
		Assert.assertTrue("整串相等应成立", AwesomeLinkFilter.endsWithPathSegments(
				"b/c.txt", "b/c.txt"));
		Assert.assertFalse("字符后缀成立但段不对齐时必须拒绝", AwesomeLinkFilter.endsWithPathSegments(
				"apps/my-e2e/dashboard/package.json", "e2e/dashboard/package.json"));
		Assert.assertFalse("单段同理", AwesomeLinkFilter.endsWithPathSegments(
				"src/MyIndex.tsx", "Index.tsx"));
		Assert.assertFalse("空后缀不应匹配", AwesomeLinkFilter.endsWithPathSegments(
				"a/b.txt", ""));
	}

	/**
	 * 精确与否只看候选路径：非截断一律精确，{@code .../} 走后缀。
	 * 行里的 {@code +}、{@code -}、{@code Bin} 不参与。
	 */
	public void testExactRelativeDependsOnlyOnPath() {
		Assert.assertTrue("纯文件名精确",
				filter.shouldRequireExactRelative("package.json"));
		Assert.assertTrue("./ 前缀剥掉后仍是纯文件名",
				filter.shouldRequireExactRelative("./package.json"));
		Assert.assertTrue("带目录精确",
				filter.shouldRequireExactRelative("e2e/dashboard/package.json"));
		Assert.assertTrue("行尾像直方图的纯文件名也精确",
				filter.shouldRequireExactRelative("error"));
		Assert.assertFalse(".../ 截断走后缀",
				filter.shouldRequireExactRelative(".../foo.ts"));
		Assert.assertFalse("多段截断路径走后缀",
				filter.shouldRequireExactRelative(".../visualizations/s08.tsx"));
	}

	/**
	 * 完全限定类名必须真的生成超链接，而不只是被正则切出来。
	 * <p>
	 * 类名候选由包路径精确匹配得出，若再拿点分名去做路径后缀比较必然失败
	 * （点 vs 斜杠、真实文件还带扩展名），链接就会被整体丢弃。既有的
	 * {@code testJavaClass} 只断言 detectPaths，覆盖不到这一层。
	 */
	public void testFullyQualifiedClassNameCreatesHyperlink() throws Exception {
		// 路径必须相对源根：findFilesByClassName 要求 srcRoot + 包路径 == 文件父目录
		myFixture.addFileToProject("com/example/demo/OrderService.java",
				"package com.example.demo;\npublic class OrderService {}\n");
		filter.manualRebuild();
		waitForReloadsToQuiesce(500, 5000);

		List<Filter.ResultItem> links = filter.extractFileLinksFromLine(
				"\tat com.example.demo.OrderService:42", 0);
		Assert.assertFalse("FQCN should produce a hyperlink, not just a regex match", links.isEmpty());
		assertSingleHyperlinkEndsWith(links, "com/example/demo/OrderService.java");
	}

	/**
	 * Log4j2 {@code %C:%L}、Logback {@code %class:%line} 打出的完全限定类名按 source root 成链；
	 * {@code %F:%L} 只有源文件名，不在项目根就不成链。
	 */
	public void testLoggerClassLocationLinksButFileNameOnlyDoesNot() throws Exception {
		myFixture.addFileToProject("com/example/demo/OrderService.java",
				"package com.example.demo;\npublic class OrderService {}\n");
		filter.manualRebuild();
		waitForReloadsToQuiesce(500, 5000);

		assertSingleHyperlinkEndsWith(filter.extractFileLinksFromLine(
				"14:30:45.123 [main] ERROR - Error occurred (com.example.demo.OrderService:42)", 0
		), "com/example/demo/OrderService.java");
		Assert.assertTrue(
				"%F:%L 只有文件名，不得链到 source root 下的同名文件",
				filter.extractFileLinksFromLine(
						"14:30:45.123 [main] ERROR - Error occurred (OrderService.java:42)", 0
				).isEmpty()
		);
	}

	/**
	 * git 单侧为空的 rename 形态（新增/删除目录层级）不得产出重复分隔符。
	 */
	public void testGitRenameCandidatePathsCollapsesEmptySide() {
		Assert.assertEquals(
				List.of("src/lib/foo.js", "src/foo.js"),
				AwesomeLinkFilter.gitRenameCandidatePaths("src/{ => lib}/foo.js")
		);
		Assert.assertEquals(
				List.of("src/foo.js", "src/lib/foo.js"),
				AwesomeLinkFilter.gitRenameCandidatePaths("src/{lib => }/foo.js")
		);
		Assert.assertEquals(
				List.of("lib/foo.js", "foo.js"),
				AwesomeLinkFilter.gitRenameCandidatePaths("{ => lib}/foo.js")
		);
		Assert.assertEquals(
				List.of("foo.js", "lib/foo.js"),
				AwesomeLinkFilter.gitRenameCandidatePaths("{lib => }/foo.js")
		);
	}

	/**
	 * 带目录引用必须相对已知根精确对齐，不能只要求「完整后缀」。
	 * {@code e2e/dashboard/package.json} 仍会以后缀命中 {@code apps/dashboard/package.json}。
	 */
	public void testGitPullDeleteModeDoesNotLinkSameDirectorySuffix() throws Exception {
		myFixture.addFileToProject("apps/dashboard/package.json", "{}\n");
		filter.manualRebuild();
		waitForReloadsToQuiesce(500, 5000);

		Assert.assertFalse(
				"Existing apps/dashboard/package.json should still be linkable (cache canary)",
				filter.extractFileLinksFromLine("Error in apps/dashboard/package.json", 0).isEmpty()
		);
		Assert.assertTrue(
				"Deleted e2e/dashboard/package.json should not link to apps/dashboard/package.json",
				filter.extractFileLinksFromLine(" delete mode 100644 e2e/dashboard/package.json", 0).isEmpty()
		);
		Assert.assertTrue(
				"普通日志同样不得把 e2e/... 后缀链到 apps/dashboard/...",
				filter.extractFileLinksFromLine("Error in e2e/dashboard/package.json", 0).isEmpty()
		);
	}

	/**
	 * git pprint_rename 花括号简写应展开为新路径优先、旧路径回退。
	 */
	public void testGitRenameCandidatePaths() {
		Assert.assertEquals(
				List.of("web/src/components/visualizations/s08-context-compact.tsx",
						"web/src/components/visualizations/s06-context-compact.tsx"),
				AwesomeLinkFilter.gitRenameCandidatePaths(
						"web/src/components/visualizations/{s06-context-compact.tsx => s08-context-compact.tsx}")
		);
		Assert.assertEquals(
				List.of("packages/frontend/core/src/blocksuite/ai/components/ai-chat-chips/file-chip.ts",
						"packages/frontend/core/src/blocksuite/ai/chat-panel/components/file-chip.ts"),
				AwesomeLinkFilter.gitRenameCandidatePaths(
						"packages/frontend/core/src/blocksuite/ai/{chat-panel/components => components/ai-chat-chips}/file-chip.ts")
		);
		Assert.assertEquals(
				List.of("new-pkg/src/index.ts", "old-pkg/src/index.ts"),
				AwesomeLinkFilter.gitRenameCandidatePaths("{old-pkg => new-pkg}/src/index.ts")
		);
		Assert.assertEquals(
				List.of(".../serviceController/components/AppTopo/AppTopo.jsx",
						".../serviceController/starRocksWork/AppTopo/AppTopo.jsx"),
				AwesomeLinkFilter.gitRenameCandidatePaths(
						".../serviceController/{starRocksWork => components}/AppTopo/AppTopo.jsx")
		);
		Assert.assertEquals(
				List.of("e2e/dashboard/server.js"),
				AwesomeLinkFilter.gitRenameCandidatePaths("e2e/dashboard/server.js")
		);
	}

	/**
	 * git pull 的 rename 行：花括号简写不是真实路径，应链到展开后的新文件。
	 */
	public void testGitPullRenameLinksToNewFile() throws Exception {
		myFixture.addFileToProject(
				"web/src/components/visualizations/s08-context-compact.tsx",
				"export const ContextCompact = () => null;\n"
		);
		filter.manualRebuild();
		waitForReloadsToQuiesce(500, 5000);

		String line = " rename web/src/components/visualizations/{s06-context-compact.tsx => s08-context-compact.tsx} (77%)";
		List<Filter.ResultItem> links = filter.extractFileLinksFromLine(line, 0);
		Assert.assertFalse("git rename line should become a hyperlink", links.isEmpty());
		Assert.assertNotNull("Hyperlink info should be present", links.get(0).getHyperlinkInfo());
		Assert.assertTrue(
				"Renamed file should use single-file hyperlink",
				links.get(0).getHyperlinkInfo() instanceof SingleFileFileHyperlinkInfo
		);
		assertSingleHyperlinkEndsWith(links, "web/src/components/visualizations/s08-context-compact.tsx");
	}

	/**
	 * 目录重命名：{oldDir => newDir}/file 应链到新目录下的文件。
	 */
	public void testGitPullRenameDirectoryLinksToNewPath() throws Exception {
		myFixture.addFileToProject(
				"packages/frontend/admin/src/modules/about/index.tsx",
				"export default function About() { return null; }\n"
		);
		filter.manualRebuild();
		waitForReloadsToQuiesce(500, 5000);

		List<Filter.ResultItem> links = filter.extractFileLinksFromLine(
				"rename packages/frontend/admin/src/modules/{config => about}/index.tsx",
				0
		);
		Assert.assertFalse("Directory rename should become a hyperlink", links.isEmpty());
		assertSingleHyperlinkEndsWith(links, "packages/frontend/admin/src/modules/about/index.tsx");
	}

	/**
	 * 新文件不存在、旧文件仍在时，rename 行应回退链到旧路径。
	 */
	public void testGitPullRenameFallsBackToOldFile() throws Exception {
		myFixture.addFileToProject(
				"web/src/components/visualizations/s06-context-compact.tsx",
				"export const Old = () => null;\n"
		);
		filter.manualRebuild();
		waitForReloadsToQuiesce(500, 5000);

		List<Filter.ResultItem> links = filter.extractFileLinksFromLine(
				" rename web/src/components/visualizations/{s06-context-compact.tsx => s08-context-compact.tsx} (77%)",
				0
		);
		Assert.assertFalse("git rename should fall back to the old file", links.isEmpty());
		assertSingleHyperlinkEndsWith(links, "web/src/components/visualizations/s06-context-compact.tsx");
	}

	/**
	 * 新旧文件都在时，rename 行必须链到新路径，而不是碰巧命中的旧文件。
	 */
	public void testGitPullRenamePrefersNewFileWhenBothExist() throws Exception {
		myFixture.addFileToProject(
				"web/src/components/visualizations/s06-context-compact.tsx",
				"export const Old = () => null;\n"
		);
		myFixture.addFileToProject(
				"web/src/components/visualizations/s08-context-compact.tsx",
				"export const ContextCompact = () => null;\n"
		);
		filter.manualRebuild();
		waitForReloadsToQuiesce(500, 5000);

		List<Filter.ResultItem> links = filter.extractFileLinksFromLine(
				" rename web/src/components/visualizations/{s06-context-compact.tsx => s08-context-compact.tsx} (77%)",
				0
		);
		assertSingleHyperlinkEndsWith(links, "web/src/components/visualizations/s08-context-compact.tsx");
	}

	/**
	 * 无花括号 {@code old => new}：左右两侧各自按存在性成链。
	 * 旧名只在子目录时，Git 摘要的纯文件名精确匹配不成链；根上的新文件成链。
	 */
	public void testGitRenameWithoutBracesLinksOnlyExistingNewFile() throws Exception {
		String basePath = getProject().getBasePath();
		Assert.assertNotNull("Test project base path should exist", basePath);
		Path newFile = Path.of(basePath, "eslint.config.js");
		myFixture.addFileToProject("other/eslint.config.mjs", "export default {};\n");
		Files.createDirectories(newFile.getParent());
		Files.writeString(newFile, "export default {};\n");
		try {
			filter.manualRebuild();
			waitForReloadsToQuiesce(500, 5000);

			Assert.assertFalse(
					"完整路径 other/eslint.config.mjs 应可链（cache canary）",
					filter.extractFileLinksFromLine("Error in other/eslint.config.mjs", 0).isEmpty()
			);
			Assert.assertTrue(
					"普通日志 eslint.config.mjs 不得链到 other/ 下的同名文件",
					filter.extractFileLinksFromLine("Error in eslint.config.mjs", 0).isEmpty()
			);

			String summaryLine = " rename eslint.config.mjs => eslint.config.js (88%)";
			List<Filter.ResultItem> summaryLinks = filter.extractFileLinksFromLine(summaryLine, 0);
			Assert.assertEquals(1, summaryLinks.size());
			assertSingleHyperlinkEndsWith(summaryLinks, "eslint.config.js");
			assertHyperlinkRange(summaryLinks.get(0), summaryLine, "eslint.config.js");

			String statLine = " eslint.config.mjs => eslint.config.js | 10 ++--";
			List<Filter.ResultItem> statLinks = filter.extractFileLinksFromLine(statLine, 0);
			Assert.assertEquals(1, statLinks.size());
			assertSingleHyperlinkEndsWith(statLinks, "eslint.config.js");
			assertHyperlinkRange(statLinks.get(0), statLine, "eslint.config.js");
		} finally {
			Files.deleteIfExists(newFile);
		}
	}

	/**
	 * 无花括号 rename 的旧文件仍在引用路径上时，该侧成链；不存在的新文件不成链。
	 */
	public void testGitRenameWithoutBracesLinksExistingOldFile() throws Exception {
		String basePath = getProject().getBasePath();
		Assert.assertNotNull("测试项目 basePath 应存在", basePath);
		Path oldFile = Path.of(basePath, "eslint.config.mjs");
		Files.createDirectories(oldFile.getParent());
		Files.writeString(oldFile, "export default {};\n");
		try {
			filter.manualRebuild();
			waitForReloadsToQuiesce(500, 5000);

			String line = " rename eslint.config.mjs => eslint.config.js (88%)";
			List<Filter.ResultItem> links = filter.extractFileLinksFromLine(line, 0);
			Assert.assertEquals(1, links.size());
			assertSingleHyperlinkEndsWith(links, "eslint.config.mjs");
			assertHyperlinkRange(links.get(0), line, "eslint.config.mjs");
		} finally {
			Files.deleteIfExists(oldFile);
		}
	}

	/**
	 * 编译错误里的函数类型 {@code () => void} 不是 git rename。
	 * 箭头左侧的文件路径对得上就应成链。
	 */
	public void testTypeScriptErrorArrowStillLinksFile() throws Exception {
		myFixture.addFileToProject("src/index.ts", "export {}\n");
		filter.manualRebuild();
		waitForReloadsToQuiesce(500, 5000);

		String line = "src/index.ts:3:5 - error TS2322: Type '() => void' is not assignable to type 'string'.";
		List<Filter.ResultItem> links = filter.extractFileLinksFromLine(line, 0);
		Assert.assertEquals(1, links.size());
		assertSingleHyperlinkEndsWith(links, "src/index.ts");
		int start = line.indexOf("src/index.ts");
		Assert.assertEquals(start, links.get(0).getHighlightStartOffset());
		String highlighted = line.substring(
				links.get(0).getHighlightStartOffset(),
				links.get(0).getHighlightEndOffset()
		);
		Assert.assertTrue(highlighted.startsWith("src/index.ts"));
		Assert.assertFalse(highlighted.contains("=>"));
	}

	/**
	 * 新旧路径都不存在时，即使项目里有同名诱饵文件，也不应按文件名误链。
	 */
	public void testGitPullRenameDoesNotLinkUnrelatedHomonym() throws Exception {
		myFixture.addFileToProject("other/s08-context-compact.tsx", "export const Decoy = () => null;\n");
		filter.manualRebuild();
		waitForReloadsToQuiesce(500, 5000);

		Assert.assertFalse(
				"完整路径 other/s08-context-compact.tsx 应可链（cache canary）",
				filter.extractFileLinksFromLine("Error in other/s08-context-compact.tsx", 0).isEmpty()
		);
		Assert.assertTrue(
				"普通日志纯文件名不得链到 other/ 下的同名文件",
				filter.extractFileLinksFromLine("Error in s08-context-compact.tsx", 0).isEmpty()
		);
		Assert.assertTrue(
				"Rename of a missing path should not link to an unrelated homonym",
				filter.extractFileLinksFromLine(
						" rename web/src/components/visualizations/{s06-context-compact.tsx => s08-context-compact.tsx} (77%)",
						0
				).isEmpty()
		);
	}

	/**
	 * git --stat 截断 + rename 花括号：展开新路径后应仍能按磁盘后缀解析。
	 */
	public void testGitPullRenameTruncatedPathResolvesFromDisk() throws Exception {
		filter.whenCacheReady().get(10, TimeUnit.SECONDS);
		String basePath = getProject().getBasePath();
		Assert.assertNotNull("Test project base path should exist", basePath);

		Path newFile = Path.of(basePath, "web/src/components/visualizations/s08-context-compact.tsx");
		Files.createDirectories(newFile.getParent());
		Files.writeString(newFile, "export const ContextCompact = () => null;\n");
		try {
			List<Filter.ResultItem> links = filter.extractFileLinksFromLine(
					" .../visualizations/{s06-context-compact.tsx => s08-context-compact.tsx}          | 10 +++++++---",
					0
			);
			assertSingleHyperlinkEndsWith(
					links,
					"web/src/components/visualizations/s08-context-compact.tsx"
			);
		} finally {
			Files.deleteIfExists(newFile);
		}
	}

	/**
	 * delete mode 带目录路径不得后缀回退到更长的仍存活文件。
	 */
	public void testDeletedPathDoesNotFallBackToLongerLiveSuffix() throws Exception {
		myFixture.addFileToProject("apps/e2e/dashboard/package.json", "{}\n");
		filter.manualRebuild();
		waitForReloadsToQuiesce(500, 5000);

		Assert.assertFalse(
				"更长后缀的存活文件本身必须可链（缓存 canary）",
				filter.extractFileLinksFromLine("Error in apps/e2e/dashboard/package.json", 0).isEmpty()
		);
		Assert.assertTrue(
				"delete mode e2e/dashboard/package.json 不得回退到 apps/e2e/...",
				filter.extractFileLinksFromLine(
						" delete mode 100644 e2e/dashboard/package.json", 0
				).isEmpty()
		);
		Assert.assertTrue(
				"create mode e2e/dashboard/package.json 同样不得后缀回退到 apps/e2e/...",
				filter.extractFileLinksFromLine(
						" create mode 100644 e2e/dashboard/package.json", 0
				).isEmpty()
		);
	}

	/**
	 * 带目录引用必须相对已知根精确对齐：Git 与普通日志同一准则。
	 * {@code e2e/...} 不得链到 {@code src/e2e/...}；写出完整相对路径才成链。
	 */
	public void testDirectoryCitationRequiresExactRelative() throws Exception {
		myFixture.addFileToProject("src/e2e/dashboard/server.js", "console.log('ok');\n");
		filter.manualRebuild();
		waitForReloadsToQuiesce(500, 5000);

		Assert.assertTrue(
				"普通日志不完整相对路径不得后缀链到 src/e2e/...",
				filter.extractFileLinksFromLine("Error in e2e/dashboard/server.js", 0).isEmpty()
		);
		Assert.assertTrue(
				"create mode 同样不得后缀回退",
				filter.extractFileLinksFromLine(
						" create mode 100644 e2e/dashboard/server.js", 0
				).isEmpty()
		);
		Assert.assertTrue(
				"modified: 同样不得后缀回退",
				filter.extractFileLinksFromLine(
						"\tmodified:   e2e/dashboard/server.js", 0
				).isEmpty()
		);
		Assert.assertTrue(
				"含新增的 --stat 同样不得后缀回退",
				filter.extractFileLinksFromLine(
						" e2e/dashboard/server.js | 10 +++++", 0
				).isEmpty()
		);

		List<Filter.ResultItem> exactLogLinks = filter.extractFileLinksFromLine(
				"Error in src/e2e/dashboard/server.js", 0
		);
		Assert.assertFalse("写出完整相对路径的普通日志应成链", exactLogLinks.isEmpty());
		assertSingleHyperlinkEndsWith(exactLogLinks, "src/e2e/dashboard/server.js");

		List<Filter.ResultItem> exactCreateLinks = filter.extractFileLinksFromLine(
				" create mode 100644 src/e2e/dashboard/server.js", 0
		);
		Assert.assertFalse("写出完整相对路径的 create mode 应成链", exactCreateLinks.isEmpty());
		assertSingleHyperlinkEndsWith(exactCreateLinks, "src/e2e/dashboard/server.js");

		List<Filter.ResultItem> exactStatLinks = filter.extractFileLinksFromLine(
				" src/e2e/dashboard/server.js | 10 +++++", 0
		);
		Assert.assertFalse("写出完整相对路径的 --stat 应成链", exactStatLinks.isEmpty());
		assertSingleHyperlinkEndsWith(exactStatLinks, "src/e2e/dashboard/server.js");
	}

	/**
	 * monorepo 包内运行的 tsc 输出包相对路径：含 package.json 的目录视为已知根。
	 * 无 package.json 的目录、包根下的更短后缀、纯文件名仍不成链。
	 */
	public void testPackageRelativePathResolvesAgainstPackageRoot() throws Exception {
		myFixture.addFileToProject("modules/ui/widgets/package.json", "{}\n");
		myFixture.addFileToProject("modules/ui/widgets/src/panels/header/title-bar.tsx", "export {};\n");
		myFixture.addFileToProject("tools/scripts/src/run-task.ts", "export {};\n");
		filter.manualRebuild();
		waitForReloadsToQuiesce(500, 5000);

		String line = "src/panels/header/title-bar.tsx:10:37 - error TS2307: Cannot find module './x.js'.";
		List<Filter.ResultItem> links = filter.extractFileLinksFromLine(line, 0);
		Assert.assertEquals(1, links.size());
		assertSingleHyperlinkEndsWith(links, "modules/ui/widgets/src/panels/header/title-bar.tsx");
		assertHyperlinkRange(links.get(0), line, "src/panels/header/title-bar.tsx:10:37");

		Assert.assertTrue("无 package.json 的目录不是包根",
				filter.extractFileLinksFromLine("src/run-task.ts:1:1 - error TS1005: ';' expected.", 0).isEmpty());
		Assert.assertTrue("包根下也必须精确对齐，不得后缀回退",
				filter.extractFileLinksFromLine("Error in panels/header/title-bar.tsx:10:37", 0).isEmpty());
		Assert.assertTrue("纯文件名仍只对齐项目根",
				filter.extractFileLinksFromLine("Error in title-bar.tsx:10:37", 0).isEmpty());
	}

	/** 多个包同路径命中给出选择列表，不静默取第一个；node_modules 下的依赖包不是包根。 */
	public void testPackageRootsOfferChooserAndSkipNodeModules() throws Exception {
		myFixture.addFileToProject("packages/web/package.json", "{}\n");
		myFixture.addFileToProject("packages/web/src/lib/format.ts", "export {};\n");
		myFixture.addFileToProject("packages/web/src/lib/util.ts", "export {};\n");
		myFixture.addFileToProject("packages/web/node_modules/dep/package.json", "{}\n");
		myFixture.addFileToProject("packages/web/node_modules/dep/src/lib/util.ts", "export {};\n");
		myFixture.addFileToProject("packages/api/package.json", "{}\n");
		myFixture.addFileToProject("packages/api/src/lib/format.ts", "export {};\n");
		filter.manualRebuild();
		waitForReloadsToQuiesce(500, 5000);

		Assert.assertEquals(2, filter.resolveCachedFilesForPath("src/lib/format.ts").size());
		List<Filter.ResultItem> ambiguous = filter.extractFileLinksFromLine("src/lib/format.ts:3:1 - error TS2304", 0);
		Assert.assertEquals(1, ambiguous.size());
		Assert.assertFalse("多包命中不得静默链到其中一个",
				ambiguous.get(0).getHyperlinkInfo() instanceof SingleFileFileHyperlinkInfo);

		Assert.assertEquals("依赖包文件已进缓存（canary）", 1,
				filter.resolveCachedFilesForPath("packages/web/node_modules/dep/src/lib/util.ts").size());
		assertSingleHyperlinkEndsWith(
				filter.extractFileLinksFromLine("src/lib/util.ts:3:1 - error TS2304", 0),
				"packages/web/src/lib/util.ts");
	}

	/** 项目根上存在的目标优先，包根只在项目根缺失时补位，不把既有单链变成 chooser。 */
	public void testProjectRootTargetWinsOverPackageRoot() throws Exception {
		myFixture.addFileToProject("packages/app/package.json", "{}\n");
		myFixture.addFileToProject("packages/app/pkg-priority/main.ts", "export {};\n");
		Path atRoot = Path.of(getProject().getBasePath(), "pkg-priority/main.ts");
		try {
			Files.createDirectories(atRoot.getParent());
			Files.writeString(atRoot, "export {};\n");
			filter.manualRebuild();
			waitForReloadsToQuiesce(500, 5000);
			assertGenericExactLink("pkg-priority/main.ts:1:1 - error TS1005", "pkg-priority/main.ts:1:1", atRoot);
		} finally {
			deleteDiskFixtureFile(atRoot);
		}
	}

	/** 本机包根候选按当前磁盘重验：双包命中给选择列表，删除后不再成链。 */
	public void testPackageRootDiskCandidatesAreRevalidated() throws Exception {
		Path rootPath = Path.of(getProject().getBasePath(), "pkg-monorepo");
		Path web = rootPath.resolve("packages/web");
		Path api = rootPath.resolve("packages/api");
		Path webOnly = web.resolve("src/app/WebOnly.tsx");
		Path webMain = web.resolve("src/app/Main.tsx");
		Path apiMain = api.resolve("src/app/Main.tsx");
		List<Path> files = List.of(webOnly, webMain, web.resolve("package.json"), apiMain, api.resolve("package.json"));
		for (Path file : files) {
			Files.createDirectories(file.getParent());
			Files.writeString(file, "{}\n");
		}
		VirtualFile root = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(rootPath);
		Assert.assertNotNull(root);
		try {
			WriteAction.runAndWait(() -> com.intellij.testFramework.PsiTestUtil.addContentRoot(getModule(), root));
			for (Path file : files) Assert.assertNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(file));
			filter.manualRebuild();
			waitForReloadsToQuiesce(500, 5000);

			String line = "src/app/WebOnly.tsx:10:37 - error TS2307: Cannot find module './x.js'.";
			assertGenericExactLink(line, "src/app/WebOnly.tsx:10:37", webOnly);

			List<Filter.ResultItem> links = filter.extractFileLinksFromLine("src/app/Main.tsx:1:1 - error TS1005", 0);
			Assert.assertEquals(1, links.size());
			Assert.assertTrue("双包命中必须提供选择列表", links.get(0).getHyperlinkInfo() instanceof PathListHyperlinkInfo);
			Assert.assertEquals(Set.of(webMain.toString(), apiMain.toString()),
					Set.copyOf(((PathListHyperlinkInfo) links.get(0).getHyperlinkInfo()).getAbsolutePaths()));

			Files.delete(webOnly);
			assertApplyFilterHasNoLinks(line);
			assertApplyFilterHasNoLinks(" delete mode 100644 src/app/WebOnly.tsx");
		} finally {
			WriteAction.runAndWait(() -> com.intellij.testFramework.PsiTestUtil.removeContentEntry(getModule(), root));
			for (Path file : files) deleteDiskFixtureFile(file);
		}
	}

	/**
	 * 本机包根 chooser 遵守 result limit：包相对与 ../ 路径都截到上限；关闭限制时全量列出。
	 * 上限为 1 时列不出歧义，多命中不成链；只命中一个包的路径仍是单链。
	 */
	public void testPackageRootChooserHonorsResultLimit() throws Exception {
		Path rootPath = Path.of(getProject().getBasePath(), "pkg-limit-monorepo");
		List<Path> mains = new ArrayList<>();
		List<Path> shared = new ArrayList<>();
		List<Path> files = new ArrayList<>();
		for (String group : List.of("alpha", "beta", "gamma")) {
			Path pkg = rootPath.resolve(group + "/app");
			mains.add(pkg.resolve("src/app/Main.tsx"));
			shared.add(rootPath.resolve(group + "/shared/util.ts"));
			files.add(pkg.resolve("package.json"));
		}
		Path onlyInAlpha = rootPath.resolve("alpha/app/src/app/Only.tsx");
		files.addAll(mains);
		files.addAll(shared);
		files.add(onlyInAlpha);
		for (Path file : files) {
			Files.createDirectories(file.getParent());
			Files.writeString(file, "{}\n");
		}
		VirtualFile root = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(rootPath);
		Assert.assertNotNull(root);
		AwesomeConsoleStorage storage = AwesomeConsoleStorage.getInstance();
		boolean originalUseLimit = storage.useResultLimit;
		int originalLimit = storage.getResultLimit();
		try {
			WriteAction.runAndWait(() -> com.intellij.testFramework.PsiTestUtil.addContentRoot(getModule(), root));
			for (Path file : files) Assert.assertNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(file));
			filter.manualRebuild();
			waitForReloadsToQuiesce(500, 5000);

			String packageRelative = "src/app/Main.tsx:1:1 - error TS1005";
			String parentRelative = "@scope/app:dev: ../shared/util.ts:1:1 - error TS1005";

			String singleHit = "src/app/Only.tsx:1:1 - error TS1005";

			storage.useResultLimit = false;
			Assert.assertEquals(3, assertChooserAndCollectPaths(packageRelative).size());
			Assert.assertEquals(3, assertChooserAndCollectPaths(parentRelative).size());

			storage.useResultLimit = true;
			storage.setResultLimit(2);
			List<String> limited = assertChooserAndCollectPaths(packageRelative);
			Assert.assertEquals(2, limited.size());
			Assert.assertTrue(mains.stream().map(path -> path.toString().replace('\\', '/'))
					.collect(Collectors.toSet()).containsAll(limited));
			Assert.assertEquals(2, assertChooserAndCollectPaths(parentRelative).size());

			storage.setResultLimit(1);
			Assert.assertTrue("上限为 1 时多包命中不得截成 1 项悄悄打开第一个",
					filter.extractFileLinksFromLine(packageRelative, 0).isEmpty());
			Assert.assertTrue(filter.extractFileLinksFromLine(parentRelative, 0).isEmpty());
			assertSingleHyperlinkEndsWith(filter.extractFileLinksFromLine(singleHit, 0),
					"alpha/app/src/app/Only.tsx");
		} finally {
			storage.useResultLimit = originalUseLimit;
			storage.setResultLimit(originalLimit);
			WriteAction.runAndWait(() -> com.intellij.testFramework.PsiTestUtil.removeContentEntry(getModule(), root));
			for (Path file : files) deleteDiskFixtureFile(file);
		}
	}

	/**
	 * 缓存多命中（截断路径按后缀命中两个文件）与精确根同一口径：上限为 1 时不成链，
	 * 不能因候选预先截到 1 个而误当唯一；上限够用时给 chooser。
	 */
	public void testResultLimitOfOneDoesNotLinkFirstOfSeveralCachedFiles() throws Exception {
		myFixture.addFileToProject("limit-a/LimitDup.ts", "export {};\n");
		myFixture.addFileToProject("limit-b/LimitDup.ts", "export {};\n");
		filter.manualRebuild();
		waitForReloadsToQuiesce(500, 5000);
		String line = " .../LimitDup.ts | 2 +-";
		AwesomeConsoleStorage storage = AwesomeConsoleStorage.getInstance();
		boolean originalUseLimit = storage.useResultLimit;
		int originalLimit = storage.getResultLimit();
		try {
			storage.useResultLimit = true;
			storage.setResultLimit(2);
			List<Filter.ResultItem> links = filter.extractFileLinksFromLine(line, 0);
			Assert.assertEquals(1, links.size());
			Assert.assertFalse("多命中必须是 chooser", links.get(0).getHyperlinkInfo() instanceof SingleFileFileHyperlinkInfo);

			storage.setResultLimit(1);
			Assert.assertTrue("上限为 1 时多命中不得悄悄链第一个", filter.extractFileLinksFromLine(line, 0).isEmpty());
		} finally {
			storage.useResultLimit = originalUseLimit;
			storage.setResultLimit(originalLimit);
		}
	}

	/** 断言该行只产生一个 chooser 链接，并返回其中的磁盘路径。 */
	private List<String> assertChooserAndCollectPaths(String line) {
		List<Filter.ResultItem> links = filter.extractFileLinksFromLine(line, 0);
		Assert.assertEquals(1, links.size());
		Assert.assertTrue("多包命中必须是选择列表", links.get(0).getHyperlinkInfo() instanceof PathListHyperlinkInfo);
		return ((PathListHyperlinkInfo) links.get(0).getHyperlinkInfo()).getAbsolutePaths();
	}

	/**
	 * 包内 tsc 打印的 {@code ../} 路径按包根解析：兄弟包落到同一文件时单链，
	 * 不同层级的包落到不同文件时给选择列表；不存在的目标与仅后缀相符的路径不成链。
	 */
	public void testParentRelativePathResolvesFromPackageRoots() throws Exception {
		myFixture.addFileToProject("modules/ui/widgets/package.json", "{}\n");
		myFixture.addFileToProject("modules/ui/widgets/src/inputs/search-box.tsx", "export {};\n");
		myFixture.addFileToProject("modules/ui/gallery/package.json", "{}\n");
		myFixture.addFileToProject("modules/core/schema/package.json", "{}\n");
		myFixture.addFileToProject("modules/core/schema/src/types/field.ts", "export {};\n");
		myFixture.addFileToProject("modules/ui/shared/util.ts", "export {};\n");
		myFixture.addFileToProject("modules/core/shared/util.ts", "export {};\n");
		filter.manualRebuild();
		waitForReloadsToQuiesce(500, 5000);

		String sibling = "@demo/gallery:dev: ../widgets/src/inputs/search-box.tsx:34:7 - error TS2322";
		List<Filter.ResultItem> links = filter.extractFileLinksFromLine(sibling, 0);
		Assert.assertEquals(1, links.size());
		assertSingleHyperlinkEndsWith(links, "modules/ui/widgets/src/inputs/search-box.tsx");
		assertHyperlinkRange(links.get(0), sibling, "../widgets/src/inputs/search-box.tsx:34:7");

		String cousin = "@demo/gallery:dev:   ../../core/schema/src/types/field.ts:43:5";
		links = filter.extractFileLinksFromLine(cousin, 0);
		Assert.assertEquals(1, links.size());
		assertSingleHyperlinkEndsWith(links, "modules/core/schema/src/types/field.ts");
		assertHyperlinkRange(links.get(0), cousin, "../../core/schema/src/types/field.ts:43:5");

		links = filter.extractFileLinksFromLine("../shared/util.ts:1:1 - error TS2304", 0);
		Assert.assertEquals(1, links.size());
		Assert.assertFalse("不同层级的包落到不同文件时不得静默取第一个",
				links.get(0).getHyperlinkInfo() instanceof SingleFileFileHyperlinkInfo);

		Assert.assertTrue("目标不存在时不成链",
				filter.extractFileLinksFromLine("../widgets/src/inputs/missing.tsx:1:1 - error", 0).isEmpty());
		Assert.assertTrue("../ 路径不得按后缀回退",
				filter.extractFileLinksFromLine("../inputs/search-box.tsx:1:1 - error", 0).isEmpty());
	}

	/** 关闭包根解析后包相对与 ../ 路径都不成链；重新开启立即生效，无需重建索引。 */
	public void testPackageRootResolutionCanBeDisabled() throws Exception {
		myFixture.addFileToProject("modules/ui/widgets/package.json", "{}\n");
		myFixture.addFileToProject("modules/ui/widgets/src/inputs/search-box.tsx", "export {};\n");
		myFixture.addFileToProject("modules/ui/gallery/package.json", "{}\n");
		filter.manualRebuild();
		waitForReloadsToQuiesce(500, 5000);

		String packageRelative = "src/inputs/search-box.tsx:3:1 - error TS2304";
		String parentRelative = "@demo/gallery:dev: ../widgets/src/inputs/search-box.tsx:3:1 - error TS2304";
		String target = "modules/ui/widgets/src/inputs/search-box.tsx";
		AwesomeConsoleStorage storage = AwesomeConsoleStorage.getInstance();
		try {
			storage.resolvePackageRoots = false;
			Assert.assertTrue(filter.resolveCachedFilesForPath("src/inputs/search-box.tsx").isEmpty());
			Assert.assertTrue(filter.extractFileLinksFromLine(packageRelative, 0).isEmpty());
			Assert.assertTrue(filter.extractFileLinksFromLine(parentRelative, 0).isEmpty());

			storage.resolvePackageRoots = true;
			assertSingleHyperlinkEndsWith(filter.extractFileLinksFromLine(packageRelative, 0), target);
			assertSingleHyperlinkEndsWith(filter.extractFileLinksFromLine(parentRelative, 0), target);
		} finally {
			storage.resolvePackageRoots = AwesomeConsoleDefaults.DEFAULT_RESOLVE_PACKAGE_ROOTS;
		}
	}

	/**
	 * 包根快照随增量增删失效：新增 package.json 后立即成为包根，删除后立即失效。
	 * 经 processPublished* 入口驱动，并断言期间没有发生全量重建，排除被 swap 救绿。
	 */
	public void testPackageRootSnapshotFollowsIncrementalManifestChanges() throws Exception {
		myFixture.addFileToProject("modules/ui/late/src/inputs/late-box.tsx", "export {};\n");
		filter.manualRebuild();
		waitForReloadsToQuiesce(500, 5000);

		String line = "src/inputs/late-box.tsx:3:1 - error TS2304";
		Assert.assertTrue("尚无 package.json，快照为空且不成链", filter.extractFileLinksFromLine(line, 0).isEmpty());
		long rebuildTime = filter.getIndexStatistics().getLastRebuildTime();

		VirtualFile manifest = myFixture.addFileToProject("modules/ui/late/package.json", "{}\n").getVirtualFile();
		filter.addToLiveFileCache(manifest);
		waitForReloadsToQuiesce(500, 5000);
		assertSingleHyperlinkEndsWith(filter.extractFileLinksFromLine(line, 0),
				"modules/ui/late/src/inputs/late-box.tsx");

		WriteAction.runAndWait(() -> manifest.delete(this));
		filter.processPublishedDeletions(List.of(manifest));
		waitForReloadsToQuiesce(500, 5000);
		Assert.assertTrue("package.json 删除后不得沿用旧快照", filter.extractFileLinksFromLine(line, 0).isEmpty());
		Assert.assertEquals("必须由增量路径失效快照，不能靠全量重建",
				rebuildTime, filter.getIndexStatistics().getLastRebuildTime());
	}

	/**
	 * reload 窗口内的 package.json 增删：删除立即让旧包根失效，不等 swap；
	 * 窗口内新增的包在 swap 后生效，要求 swap 置空窗口内重算的快照。
	 */
	public void testPackageRootSnapshotDuringReloadWindow() throws Exception {
		VirtualFile oldManifest = myFixture.addFileToProject("modules/ui/old/package.json", "{}\n").getVirtualFile();
		myFixture.addFileToProject("modules/ui/old/src/inputs/old-box.tsx", "export {};\n");
		filter.manualRebuild();
		waitForReloadsToQuiesce(500, 5000);
		String oldLine = "src/inputs/old-box.tsx:3:1 - error TS2304";
		String freshLine = "src/inputs/fresh-box.tsx:3:1 - error TS2304";
		assertSingleHyperlinkEndsWith(filter.extractFileLinksFromLine(oldLine, 0),
				"modules/ui/old/src/inputs/old-box.tsx");

		CountDownLatch arrivedAtSwap = new CountDownLatch(1);
		CountDownLatch releaseSwap = new CountDownLatch(1);
		filter.beforeCacheSwapHook = () -> {
			arrivedAtSwap.countDown();
			try {
				if (!releaseSwap.await(10, TimeUnit.SECONDS)) {
					throw new IllegalStateException("Timed out waiting to release cache swap");
				}
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				throw new IllegalStateException(e);
			}
		};
		try {
			CompletableFuture<Void> reload = filter.scheduleReloadAsync("package roots window", null, true);
			Assert.assertTrue("Reload should reach swap hook", arrivedAtSwap.await(10, TimeUnit.SECONDS));

			// 删除单独成一步：之后不能有其他失效点把快照顺带置空
			WriteAction.runAndWait(() -> oldManifest.delete(this));
			filter.processPublishedDeletions(List.of(oldManifest));
			Assert.assertTrue("窗口内删除只记入 delta", filter.isUnabsorbedDelete(oldManifest));
			Assert.assertTrue("reload 窗口内删除 package.json 必须立即失效旧包根",
					filter.extractFileLinksFromLine(oldLine, 0).isEmpty());

			VirtualFile freshManifest = myFixture.addFileToProject("modules/ui/fresh/package.json", "{}\n").getVirtualFile();
			VirtualFile freshSource = myFixture.addFileToProject(
					"modules/ui/fresh/src/inputs/fresh-box.tsx", "export {};\n").getVirtualFile();
			filter.processPublishedAdditions(List.of(freshManifest, freshSource));
			Assert.assertTrue("窗口内新增只记入 delta",
					filter.isUnabsorbedAdd(freshManifest) && filter.isUnabsorbedAdd(freshSource));
			// 窗口内重算快照：此时 fileCache 还没有新包
			Assert.assertTrue(filter.extractFileLinksFromLine(oldLine, 0).isEmpty());
			Assert.assertTrue("swap 前新包尚未进缓存", filter.extractFileLinksFromLine(freshLine, 0).isEmpty());

			releaseSwap.countDown();
			reload.get(10, TimeUnit.SECONDS);
			assertSingleHyperlinkEndsWith(filter.extractFileLinksFromLine(freshLine, 0),
					"modules/ui/fresh/src/inputs/fresh-box.tsx");
		} finally {
			releaseSwap.countDown();
			filter.beforeCacheSwapHook = null;
			waitForReloadsToQuiesce(500, 5000);
		}
	}

	/** 本机 ../ 包相对候选按当前磁盘重验，删除后不再成链，也不经目录 symlink 逃出 content root。 */
	public void testParentRelativeDiskCandidatesAreRevalidated() throws Exception {
		Path rootPath = Path.of(getProject().getBasePath(), "pkg-parent-monorepo");
		Path outside = Path.of(getProject().getBasePath(), "pkg-parent-outside");
		Path api = rootPath.resolve("packages/api/src/Api.ts");
		Path escaped = outside.resolve("Escaped.ts");
		Path link = rootPath.resolve("packages/linked");
		List<Path> files = List.of(api, rootPath.resolve("packages/api/package.json"),
				rootPath.resolve("packages/web/package.json"), escaped);
		for (Path file : files) {
			Files.createDirectories(file.getParent());
			Files.writeString(file, "{}\n");
		}
		Files.createSymbolicLink(link, outside);
		VirtualFile root = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(rootPath);
		Assert.assertNotNull(root);
		try {
			WriteAction.runAndWait(() -> com.intellij.testFramework.PsiTestUtil.addContentRoot(getModule(), root));
			for (Path file : List.of(api, link.resolve("Escaped.ts"))) {
				Assert.assertNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(file));
			}
			filter.manualRebuild();
			waitForReloadsToQuiesce(500, 5000);

			String line = "@scope/web:dev: ../api/src/Api.ts:2:3 - error TS2322";
			assertGenericExactLink(line, "../api/src/Api.ts:2:3", api);
			Assert.assertEquals("symlink 下的文件已进缓存（canary）", 1,
					filter.resolveCachedFilesForPath("packages/linked/Escaped.ts").size());
			assertApplyFilterHasNoLinks("@scope/web:dev: ../linked/Escaped.ts:1:1 - error");

			Files.delete(api);
			assertApplyFilterHasNoLinks(line);
		} finally {
			WriteAction.runAndWait(() -> com.intellij.testFramework.PsiTestUtil.removeContentEntry(getModule(), root));
			Files.deleteIfExists(link);
			for (Path file : files) deleteDiskFixtureFile(file);
		}
	}

	/**
	 * 精确对齐的已知根包含 source root：
	 * {@code com/example/Foo.java} 相对 {@code src/main/java} 成链，更短后缀不成链。
	 */
	public void testDirectoryCitationExactAgainstSourceRoot() throws Exception {
		PsiFile psi = myFixture.addFileToProject(
				"src/main/java/com/example/ExactRootHit.java",
				"package com.example;\npublic class ExactRootHit {}\n"
		);
		VirtualFile sourceRoot = psi.getVirtualFile().getParent().getParent().getParent();
		Assert.assertEquals("java", sourceRoot.getName());
		try {
			WriteAction.runAndWait(() ->
					com.intellij.testFramework.PsiTestUtil.addSourceRoot(getModule(), sourceRoot));
			filter.manualRebuild();
			waitForReloadsToQuiesce(500, 5000);

			List<Filter.ResultItem> exactLinks = filter.extractFileLinksFromLine(
					"Error in com/example/ExactRootHit.java", 0);
			Assert.assertFalse("相对 source root 的精确路径应成链", exactLinks.isEmpty());
			assertSingleHyperlinkEndsWith(exactLinks, "src/main/java/com/example/ExactRootHit.java");

			Assert.assertTrue(
					"更短的后缀 example/ExactRootHit.java 不得成链",
					filter.extractFileLinksFromLine("Error in example/ExactRootHit.java", 0).isEmpty()
			);
		} finally {
			WriteAction.runAndWait(() ->
					com.intellij.testFramework.PsiTestUtil.removeSourceRoot(getModule(), sourceRoot));
		}
	}

	/**
	 * 项目内的绝对路径以字面为准：磁盘上不存在就不成链，
	 * 不得转成相对路径后对齐到 content root 下的同路径文件；存在则照常成链。
	 */
	public void testMissingAbsolutePathInProjectDoesNotAlignToOtherRoot() throws Exception {
		String basePath = getProject().getBasePath();
		Assert.assertNotNull("测试项目 basePath 应存在", basePath);
		myFixture.addFileToProject("abs_probe/app.ts", "export {}\n");
		filter.manualRebuild();
		waitForReloadsToQuiesce(500, 5000);

		Assert.assertFalse(
				"相对路径 abs_probe/app.ts 经 content root 应可链（cache canary）",
				filter.extractFileLinksFromLine("Error in abs_probe/app.ts:3", 0).isEmpty()
		);
		String missingAbsolute = basePath.replace('\\', '/') + "/abs_probe/app.ts";
		Assert.assertTrue(
				"项目根下不存在的绝对路径不得链到 content root 下的同路径文件",
				filter.extractFileLinksFromLine("Error in " + missingAbsolute + ":3", 0).isEmpty()
		);

		Path realFile = Path.of(basePath, "abs_real", "app.ts");
		Files.createDirectories(realFile.getParent());
		Files.writeString(realFile, "export {}\n");
		try {
			assertSingleHyperlinkEndsWith(
					filter.extractFileLinksFromLine(
							"Error in " + realFile.toString().replace('\\', '/') + ":3", 0),
					"abs_real/app.ts"
			);
		} finally {
			deleteCreatedPathTree(realFile, realFile.getParent());
		}
	}

	/**
	 * 项目外、不存在的 Unix 绝对路径（如 Vite 的 {@code /src/main.ts}）仍按项目根下的相对路径解析。
	 */
	public void testMissingExternalUnixAbsolutePathFallsBackToProjectRelative() throws Exception {
		myFixture.addFileToProject("abs_vite/main.ts", "export {}\n");
		filter.manualRebuild();
		waitForReloadsToQuiesce(500, 5000);

		assertSingleHyperlinkEndsWith(
				filter.extractFileLinksFromLine("[vite] Internal server error: /abs_vite/main.ts:10:5", 0),
				"abs_vite/main.ts"
		);
		assertApplyFilterHasNoLinks("INFO loaded \"/abs_vite/main.ts\"");
	}

	/**
	 * Git 在仓库根打出的纯文件名只指项目根上的文件。
	 * content root 在子目录时，同名文件不得被这条摘要链上；相对该 content root 的带目录路径仍成链。
	 */
	public void testGitSummaryFilenameDoesNotMatchContentRootHomonym() throws Exception {
		PsiFile psi = myFixture.addFileToProject("apps/web/content-root-only.json", "{}\n");
		myFixture.addFileToProject("apps/web/e2e/ContentRootHit.ts", "export {}\n");
		VirtualFile contentRoot = psi.getVirtualFile().getParent();
		Assert.assertEquals("web", contentRoot.getName());
		try {
			WriteAction.runAndWait(() ->
					com.intellij.testFramework.PsiTestUtil.addContentRoot(getModule(), contentRoot));
			filter.manualRebuild();
			waitForReloadsToQuiesce(500, 5000);

			Assert.assertFalse(
					"相对 content root 的带目录路径应可链（cache canary）",
					filter.extractFileLinksFromLine("Error in e2e/ContentRootHit.ts", 0).isEmpty()
			);
			Assert.assertTrue(
					"普通日志纯文件名不得链到 content root 下的同名文件",
					filter.extractFileLinksFromLine("Error in content-root-only.json", 0).isEmpty()
			);
			Assert.assertTrue(
					"./ 写法仍是纯文件名，同样不得链到 content root 下的同名文件",
					filter.extractFileLinksFromLine("Error in ./content-root-only.json", 0).isEmpty()
			);
			Assert.assertTrue(
					"delete mode 的 content-root-only.json 不得链到 apps/web/ 下的同名文件",
					filter.extractFileLinksFromLine(
							" delete mode 100644 content-root-only.json", 0
					).isEmpty()
			);
			Assert.assertTrue(
					"git status -s 的纯文件名不得链到 content root 同名文件",
					filter.extractFileLinksFromLine(" D content-root-only.json", 0).isEmpty()
			);
			Assert.assertTrue(
					"git diff --name-status 的纯文件名不得链到 content root 同名文件",
					filter.extractFileLinksFromLine("D\tcontent-root-only.json", 0).isEmpty()
			);
			Assert.assertTrue(
					"mode change 的纯文件名不得链到 content root 同名文件",
					filter.extractFileLinksFromLine(
							" mode change 100644 => 100755 content-root-only.json", 0
					).isEmpty()
			);

			List<Filter.ResultItem> shortDirectoryLinks = filter.extractFileLinksFromLine(
					" D apps/web/content-root-only.json", 0);
			Assert.assertFalse("短格式里带目录的路径应成链", shortDirectoryLinks.isEmpty());
			assertSingleHyperlinkEndsWith(shortDirectoryLinks, "apps/web/content-root-only.json");

			List<Filter.ResultItem> directoryLinks = filter.extractFileLinksFromLine(
					"Error in e2e/ContentRootHit.ts", 0);
			Assert.assertFalse("相对 content root 的带目录路径应成链", directoryLinks.isEmpty());
			assertSingleHyperlinkEndsWith(directoryLinks, "apps/web/e2e/ContentRootHit.ts");
		} finally {
			WriteAction.runAndWait(() ->
					com.intellij.testFramework.PsiTestUtil.removeContentEntry(getModule(), contentRoot));
		}
	}

	/**
	 * 真实 git --stat rename 行（左截断、对齐空格、histogram，无 rename 前缀）。
	 * 新旧文件都在时必须链到新文件。
	 */
	public void testGitDiffStatRenameTruncatedLineLinksToNewFile() throws Exception {
		myFixture.addFileToProject(
				"web/src/components/visualizations/s06-context-compact.tsx",
				"export const Old = () => null;\n"
		);
		myFixture.addFileToProject(
				"web/src/components/visualizations/s08-context-compact.tsx",
				"export const ContextCompact = () => null;\n"
		);
		filter.manualRebuild();
		waitForReloadsToQuiesce(500, 5000);

		List<Filter.ResultItem> links = filter.extractFileLinksFromLine(
				" .../visualizations/{s06-context-compact.tsx => s08-context-compact.tsx}          | 10 +++++++---",
				0
		);
		assertSingleHyperlinkEndsWith(
				links,
				"web/src/components/visualizations/s08-context-compact.tsx"
		);
	}

	/**
	 * 截断路径目标不存在时，即使 cache 里有同名诱饵，也不应回退成文件名链接。
	 */
	public void testGitStatTruncatedMissingPathDoesNotLinkHomonym() throws Exception {
		myFixture.addFileToProject("other/package.json", "{}\n");
		filter.manualRebuild();
		waitForReloadsToQuiesce(500, 5000);

		Assert.assertFalse(
				"完整路径 other/package.json 应可链（cache canary）",
				filter.extractFileLinksFromLine("Error in other/package.json", 0).isEmpty()
		);
		Assert.assertTrue(
				"普通日志 package.json 不得链到 other/package.json",
				filter.extractFileLinksFromLine("Error in package.json", 0).isEmpty()
		);
		Assert.assertTrue(
				"Truncated missing e2e/dashboard/package.json should not link to an unrelated homonym",
				filter.extractFileLinksFromLine(" .../e2e/dashboard/package.json | 2", 0).isEmpty()
		);
	}

	/**
	 * 截断路径同样不能靠剥前缀链到「目录后缀碰巧相同」的活文件。
	 */
	public void testGitStatTruncatedPathDoesNotLinkSameDirectorySuffixHomonym() throws Exception {
		myFixture.addFileToProject("apps/dashboard/package.json", "{}\n");
		filter.manualRebuild();
		waitForReloadsToQuiesce(500, 5000);

		Assert.assertFalse(
				"Existing apps/dashboard/package.json should still be linkable (cache canary)",
				filter.extractFileLinksFromLine("Error in apps/dashboard/package.json", 0).isEmpty()
		);
		Assert.assertTrue(
				"Truncated e2e/dashboard/package.json should not link to apps/dashboard/package.json",
				filter.extractFileLinksFromLine(" .../e2e/dashboard/package.json | 2", 0).isEmpty()
		);
	}

	/**
	 * git --stat 截断路径在 fileCache 未命中时，应能按磁盘后缀解析到真实文件。
	 * 覆盖「第一段目录不在项目根下」（前面还有被截掉的 src/）以及更深层截断
	 *（如 .../serviceController/.../installedSize.test.ts）两种 git --stat 形态。
	 */
	public void testGitDiffStatTruncatedPathResolvesFromDisk() throws Exception {
		filter.whenCacheReady().get(10, TimeUnit.SECONDS);
		String basePath = getProject().getBasePath();
		Assert.assertNotNull("Test project base path should exist", basePath);

		Path sourceFile = Path.of(basePath, "src/pages/clusterService/serviceController/roleInstance/Add/installedSize.ts");
		Path testFile = Path.of(basePath, "src/pages/clusterService/serviceController/roleInstance/Add/__tests__/installedSize.test.ts");
		Path decoyPages = Path.of(basePath, "other/pages");
		Files.createDirectories(testFile.getParent());
		Files.createDirectories(decoyPages);
		Files.writeString(sourceFile, "export const installedSize = 1;\n");
		Files.writeString(testFile, "test('installedSize', () => {});\n");
		try {
			List<Filter.ResultItem> sourceLinks = filter.extractFileLinksFromLine(
					" .../pages/clusterService/serviceController/roleInstance/Add/installedSize.ts | 2",
					0
			);
			assertSingleHyperlinkEndsWith(
					sourceLinks,
					"src/pages/clusterService/serviceController/roleInstance/Add/installedSize.ts"
			);

			List<Filter.ResultItem> testLinks = filter.extractFileLinksFromLine(
					" .../serviceController/roleInstance/Add/__tests__/installedSize.test.ts | 4",
					0
			);
			assertSingleHyperlinkEndsWith(
					testLinks,
					"src/pages/clusterService/serviceController/roleInstance/Add/__tests__/installedSize.test.ts"
			);
		} finally {
			Files.deleteIfExists(sourceFile);
			Files.deleteIfExists(testFile);
		}
	}

	/**
	 * 突发预算拒绝不得 memo 成 TIMED_OUT，否则窗口过期后同一 suffix 无法再 walk。
	 */
	public void testBudgetRejectedSuffixIsNotMemoized() throws Exception {
		filter.whenCacheReady().get(10, TimeUnit.SECONDS);
		filter.forceRejectDiskSearchBudget = true;
		try {
			filter.extractFileLinksFromLine(" .../pages/budget/hit.ts | 2", 0);
			Assert.assertFalse(
					"预算拒绝不可写入 truncatedPathDiskCache",
					filter.isTruncatedPathDiskCached("pages/budget/hit.ts")
			);
		} finally {
			filter.forceRejectDiskSearchBudget = false;
		}

		String basePath = getProject().getBasePath();
		Assert.assertNotNull(basePath);
		Path late = Path.of(basePath, "budget-mod/pages/budget/hit.ts");
		Files.createDirectories(late.getParent());
		Files.writeString(late, "export const hit = 1;\n");
		try {
			List<Filter.ResultItem> links = filter.extractFileLinksFromLine(
					" .../pages/budget/hit.ts | 2", 0);
			Assert.assertFalse("预算拒绝未 memo 时，窗口外应能再 walk 到新文件", links.isEmpty());
		} finally {
			Files.deleteIfExists(late);
		}
	}

	/** 真实 Git 生成的状态、name-status、summary、stat 夹具，验证各操作共用路径解析。 */
	public void testGenericPathsFromActualGitOutput() throws Exception {
		Path base = Path.of(getProject().getBasePath());
		Path modified = base.resolve("src/Modify.ts");
		Path renamed = base.resolve("src/New.ts");
		Path added = base.resolve("src/中文.ts");
		Path homonym = base.resolve("other/src/Old.ts");
		try {
			for (Path file : List.of(modified, renamed, added, homonym)) {
				Files.createDirectories(file.getParent());
				Files.writeString(file, "export {};\n");
			}
			String quoted = "\"src/\\344\\270\\255\\346\\226\\207.ts\"";
			String[] lines = {"M  src/Modify.ts", "R  src/Delete.ts -> src/New.ts", "D  src/Old.ts", "A  " + quoted,
					"M\tsrc/Modify.ts", "R100\tsrc/Delete.ts\tsrc/New.ts", "D\tsrc/Old.ts", "A\t" + quoted,
					" rename src/{Delete.ts => New.ts} (100%)", " delete mode 100644 src/Old.ts", " create mode 100644 " + quoted,
					" src/Modify.ts | 2 +-", " src/{Delete.ts => New.ts} | 0", " src/Old.ts | 1 -", " " + quoted + " | 1 +",
					" 4 files changed, 2 insertions(+), 2 deletions(-)"};
			for (String line : lines) {
				List<Filter.ResultItem> links = filter.extractFileLinksFromLine(line, 0);
				if (line.contains("src/Old.ts") || line.contains("files changed")) {
					Assert.assertTrue("删除文件或统计总计不应成链", links.isEmpty());
				} else if (line.contains("Modify.ts")) {
					assertSingleHyperlinkEndsWith(links, "src/Modify.ts");
				} else if (line.contains("New.ts")) {
					assertSingleHyperlinkEndsWith(links, "src/New.ts");
				} else if (line.contains("\\344")) {
					assertSingleHyperlinkEndsWith(links, "src/中文.ts");
				}
			}
		} finally {
			for (Path file : List.of(modified, renamed, added, homonym)) deleteDiskFixtureFile(file);
		}
	}

	/** 已知 source root 的外部新文件不依赖 VFS，短文件名仍不能猜根。 */
	public void testGenericNewFileResolvesAgainstKnownSourceRoot() throws Exception {
		Path rootPath = Path.of(getProject().getBasePath(), "generic-source/src");
		Files.createDirectories(rootPath);
		VirtualFile root = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(rootPath);
		Assert.assertNotNull(root);
		Path actual = Path.of(root.getPath(), "pkg/New.ts");
		try {
			WriteAction.runAndWait(() -> com.intellij.testFramework.PsiTestUtil.addSourceRoot(getModule(), root));
			filter.manualRebuild();
			waitForReloadsToQuiesce(500, 5000);
			Files.createDirectories(actual.getParent());
			Files.writeString(actual, "actual\n");
			Assert.assertTrue(filter.resolveCachedFilesForPath("pkg/New.ts").isEmpty());
			assertGenericExactLink("INFO loaded pkg/New.ts", "pkg/New.ts", actual);
			assertGenericExactLink(" create mode 100644 pkg/New.ts", "pkg/New.ts", actual);
			assertApplyFilterHasNoLinks("INFO loaded New.ts");
			Files.delete(actual);
			assertApplyFilterHasNoLinks("INFO loaded pkg/New.ts");
		} finally {
			Files.deleteIfExists(actual);
			WriteAction.runAndWait(() -> com.intellij.testFramework.PsiTestUtil.removeSourceRoot(getModule(), root));
		}
	}

	/** 根相对的新文件查找保持 excluded、symlink 与忽略规则边界。 */
	public void testGenericKnownRootDiskFallbackHonorsBoundaries() throws Exception {
		Path rootPath = Path.of(getProject().getBasePath(), "generic-boundary/root");
		Path excludedPath = rootPath.resolve("excluded");
		Path outside = Path.of(getProject().getBasePath(), "generic-boundary/outside");
		Files.createDirectories(excludedPath);
		Files.createDirectories(outside);
		VirtualFile root = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(rootPath);
		VirtualFile excluded = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(excludedPath);
		Assert.assertNotNull(root);
		Assert.assertNotNull(excluded);
		Path hidden = excludedPath.resolve("Hidden.ts");
		Path target = outside.resolve("Escaped.ts");
		Path symlink = rootPath.resolve("linked");
		Path alias = rootPath.resolve("alias");
		Path staleDirectory = rootPath.resolve("stale");
		Path staleFile = staleDirectory.resolve("Escaped.ts");
		Files.createDirectories(staleDirectory);
		Files.writeString(staleFile, "cached\n");
		Assert.assertNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(staleFile));
		try {
			WriteAction.runAndWait(() -> {
				com.intellij.testFramework.PsiTestUtil.addContentRoot(getModule(), root);
				com.intellij.testFramework.PsiTestUtil.addExcludedRoot(getModule(), excluded);
			});
			filter.manualRebuild();
			waitForReloadsToQuiesce(500, 5000);
			Files.writeString(hidden, "excluded\n");
			Files.writeString(target, "outside\n");
			Files.createSymbolicLink(symlink, outside);
			Files.createSymbolicLink(alias, excludedPath);
			Files.delete(staleFile);
			Files.delete(staleDirectory);
			Files.createSymbolicLink(staleDirectory, outside);
			assertApplyFilterHasNoLinks("INFO loaded excluded/Hidden.ts");
			assertApplyFilterHasNoLinks("INFO loaded alias/Hidden.ts");
			assertApplyFilterHasNoLinks("INFO loaded stale/Escaped.ts");
			String throughParent = "../" + Path.of(getProject().getBasePath()).getFileName() + "/stale/Escaped.ts";
			assertApplyFilterHasNoLinks("INFO loaded \"" + throughParent + "\"");
			assertApplyFilterHasNoLinks("INFO loaded \"./" + throughParent + "\"");
			assertApplyFilterHasNoLinks("INFO loaded linked/Escaped.ts");
			assertApplyFilterHasNoLinks("INFO loaded ../outside/Escaped.ts");
		} finally {
			Files.deleteIfExists(symlink);
			Files.deleteIfExists(alias);
			Files.deleteIfExists(staleDirectory);
			Files.deleteIfExists(hidden);
			Files.deleteIfExists(target);
			WriteAction.runAndWait(() -> {
				com.intellij.testFramework.PsiTestUtil.removeExcludedRoot(getModule(), excluded);
				com.intellij.testFramework.PsiTestUtil.removeContentEntry(getModule(), root);
			});
		}
	}

	/** 两个已知根的同路径文件必须提供选择，即使其中一个尚未进入缓存。 */
	public void testGenericExactRootsCombineCachedAndDiskCandidates() throws Exception {
		Path firstPath = Path.of(getProject().getBasePath(), "generic-root-a");
		Path secondPath = Path.of(getProject().getBasePath(), "generic-root-b");
		Path movedPath = firstPath.resolveSibling("generic-root-a-moved");
		Files.createDirectories(firstPath.resolve("e2e"));
		Files.createDirectories(secondPath);
		Path indexedPath = firstPath.resolve("e2e/New.ts");
		Files.writeString(indexedPath, "cached\n");
		VirtualFile first = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(firstPath);
		VirtualFile second = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(secondPath);
		Assert.assertNotNull(first);
		Assert.assertNotNull(second);
		Path disk = Path.of(second.getPath(), "e2e/New.ts");
		AwesomeConsoleStorage storage = AwesomeConsoleStorage.getInstance();
		AwesomeConsoleStorage saved = new AwesomeConsoleStorage();
		XmlSerializerUtil.copyBean(storage, saved);
		try {
			WriteAction.runAndWait(() -> {
				com.intellij.testFramework.PsiTestUtil.addContentRoot(getModule(), first);
				com.intellij.testFramework.PsiTestUtil.addContentRoot(getModule(), second);
			});
			VirtualFile indexed = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(indexedPath);
			Assert.assertNotNull(indexed);
			filter.manualRebuild();
			waitForReloadsToQuiesce(500, 5000);
			Files.createDirectories(disk.getParent());
			Files.writeString(disk, "disk\n");
			Assert.assertEquals(1, filter.resolveCachedFilesForPath("e2e/New.ts").size());
			List<Filter.ResultItem> links = filter.extractFileLinksFromLine("INFO loaded e2e/New.ts", 0);
			Assert.assertEquals(1, links.size());
			Assert.assertTrue(links.get(0).getHyperlinkInfo() instanceof PathListHyperlinkInfo);
			Assert.assertEquals(Set.of(indexed.getPath(), disk.toString()), Set.copyOf(
					((PathListHyperlinkInfo) links.get(0).getHyperlinkInfo()).getAbsolutePaths()));
			storage.useResultLimit = true;
			storage.setResultLimit(1);
			Assert.assertTrue("上限为 1 时两根歧义不得悄悄链第一个",
					filter.extractFileLinksFromLine("INFO loaded e2e/New.ts", 0).isEmpty());
			// 以下单命中断言保持上限为 1：唯一目标不受上限影响
			Files.move(firstPath, movedPath);
			Assert.assertTrue("未刷新 VFS 时仍保留旧根文件身份", indexed.isValid());
			assertGenericExactLink("INFO loaded e2e/New.ts", "e2e/New.ts", disk);
			assertGenericExactLink("INFO loaded \"e2e/New.ts\"", "\"e2e/New.ts\"", disk);
			assertGenericExactLink("Error in /e2e/New.ts:12:3", "/e2e/New.ts:12:3", disk);
			assertApplyFilterHasNoLinks("INFO loaded \"/e2e/New.ts\"");
			Files.delete(disk);
			assertApplyFilterHasNoLinks("INFO loaded e2e/New.ts");
		} finally {
			if (Files.exists(movedPath)) Files.move(movedPath, firstPath);
			Files.deleteIfExists(disk);
			Files.deleteIfExists(indexedPath);
			storage.loadState(saved);
			WriteAction.runAndWait(() -> {
				com.intellij.testFramework.PsiTestUtil.removeContentEntry(getModule(), first);
				com.intellij.testFramework.PsiTestUtil.removeContentEntry(getModule(), second);
			});
		}
	}

	/** 混合内存 VFS 与磁盘新文件时，点击收集仍保持完整候选身份。 */
	public void testGenericMixedRootsPreserveVirtualFileIdentity() throws Exception {
		VirtualFile memory = myFixture.addFileToProject("e2e/Mixed.ts", "memory\n").getVirtualFile();
		Path rootPath = Path.of(getProject().getBasePath(), "generic-mixed-root");
		Files.createDirectories(rootPath);
		VirtualFile root = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(rootPath);
		Assert.assertNotNull(root);
		Path disk = rootPath.resolve("e2e/Mixed.ts");
		try {
			WriteAction.runAndWait(() -> com.intellij.testFramework.PsiTestUtil.addContentRoot(getModule(), root));
			filter.manualRebuild();
			waitForReloadsToQuiesce(500, 5000);
			Files.createDirectories(disk.getParent());
			Files.writeString(disk, "disk\n");
			for (String path : List.of("e2e/Mixed.ts", "\"e2e/Mixed.ts\"")) {
				List<Filter.ResultItem> links = filter.extractFileLinksFromLine("INFO loaded " + path, 0);
				Assert.assertEquals(1, links.size());
				Assert.assertTrue(links.get(0).getHyperlinkInfo() instanceof PathListHyperlinkInfo);
				List<VirtualFile> targets = ((PathListHyperlinkInfo) links.get(0).getHyperlinkInfo()).refreshAndCollectVirtualFiles();
				Assert.assertEquals("点击收集必须保留两种文件系统身份", 2, targets.size());
				Assert.assertTrue("内存文件不能通过 LocalFileSystem 恢复", targets.contains(memory));
				Assert.assertTrue(targets.stream().anyMatch(file -> file.getPath().equals(disk.toString())));
			}
		} finally {
			Files.deleteIfExists(disk);
			WriteAction.runAndWait(() -> com.intellij.testFramework.PsiTestUtil.removeContentEntry(getModule(), root));
		}
	}

	/** 普通路径在块边界不能被切成根目录的同名文件。 */
	public void testGenericUnquotedChunkBoundaryDoesNotInventFile() throws Exception {
		AwesomeConsoleStorage storage = AwesomeConsoleStorage.getInstance();
		AwesomeConsoleStorage saved = new AwesomeConsoleStorage();
		XmlSerializerUtil.copyBean(storage, saved);
		Path decoy = Path.of(getProject().getBasePath(), "victim.ts");
		try {
			storage.LIMIT_LINE_LENGTH = true;
			storage.SPLIT_ON_LIMIT = true;
			storage.LINE_MAX_LENGTH = 1024;
			Files.writeString(decoy, "decoy\n");
			assertApplyFilterHasNoLinks(" ".repeat(1016) + "missing/victim.ts");
			assertGenericExactLink(" ".repeat(1024) + "INFO loaded victim.ts", "victim.ts", decoy);
		} finally {
			Files.deleteIfExists(decoy);
			storage.loadState(saved);
		}
	}

	/** 引号内未知转义不能变成目录；明确 Windows 盘符路径仍保留分隔符。 */
	public void testGenericQuotedEscapesKeepPlatformIdentity() throws Exception {
		Path decoy = Path.of(getProject().getBasePath(), "generic-escape/q.ts");
		try {
			Files.createDirectories(decoy.getParent());
			Files.writeString(decoy, "decoy\n");
			assertApplyFilterHasNoLinks("INFO loaded \"generic-escape/\\q.ts\"");
			assertApplyFilterHasNoLinks("INFO loaded \"generic-escape/\\tq.ts\"");
			assertApplyFilterHasNoLinks("INFO loaded \"generic-escape/\\\\q.ts\"");
			FileLinkMatch windows = filter.detectPaths("\"C:\\repo\\123.ts\"").get(0);
			Assert.assertEquals("C:\\repo\\123.ts", windows.path);
			assertPathDetection("INFO \"C:\\repo\\src\\\" other.ts", "\"C:\\repo\\src\\\"", "other.ts");
			Assert.assertEquals("src/中.ts", AwesomeLinkFilter.decodeQuotedPath("src/\\344\\270\\255.ts", true));
			Assert.assertEquals("src\\item.ts", AwesomeLinkFilter.decodeQuotedPath("src\\item.ts", true));
			Assert.assertEquals("C:\\repo\\123.ts", AwesomeLinkFilter.decodeQuotedPath("C:\\repo\\123.ts", true));
			Assert.assertNull("单个字节转义也不能猜测为数字目录", AwesomeLinkFilter.decodeQuotedPath("report\\040name.ts", true));
			Assert.assertNull(AwesomeLinkFilter.decodeQuotedPath("src\\123.ts", true));
			Assert.assertNull("数字目录与字节转义歧义不能选取一侧", AwesomeLinkFilter.decodeQuotedPath("\\344\\270\\255.ts", true));
		} finally {
			deleteDiskFixtureFile(decoy);
		}
	}

	/** 转义引号的完整上下文不受主机影响，拒绝引用后不能释放内部文件名。 */
	public void testGenericQuotedEscapeDoesNotReleaseInteriorFragments() throws Exception {
		Path decoy = Path.of(getProject().getBasePath(), "victim.ts");
		Path outside = Path.of(getProject().getBasePath(), "outside.ts");
		try {
			Files.writeString(decoy, "decoy\n");
			Files.writeString(outside, "outside\n");
			for (String quoted : List.of("\"src/missing\\\" victim.ts\"", "\"missing\\\" victim.ts\"")) {
				assertApplyFilterHasNoLinks("INFO loaded " + quoted);
				assertGenericExactLink("INFO loaded " + quoted + " outside.ts", "outside.ts", outside);
			}
			assertApplyFilterHasNoLinks("INFO loaded \"src/missing\\\" victim.ts");
			assertPathDetection("INFO \"C:\\repo\\src\\\" outside.ts", "\"C:\\repo\\src\\\"", "outside.ts");
		} finally {
			Files.deleteIfExists(decoy);
			Files.deleteIfExists(outside);
		}
	}

	/** 协议后的 Windows 尾部分隔符不能把结束引号变成转义，后续文件仍独立成链。 */
	public void testGenericQuotedProtocolKeepsFollowingPath() throws Exception {
		AwesomeConsoleStorage storage = AwesomeConsoleStorage.getInstance();
		AwesomeConsoleStorage saved = new AwesomeConsoleStorage();
		XmlSerializerUtil.copyBean(storage, saved);
		Path actual = Path.of(getProject().getBasePath(), "outside.ts");
		try {
			Files.createDirectories(actual.getParent());
			Files.writeString(actual, "outside\n");
			storage.LINE_MAX_LENGTH = 1024;
			storage.SPLIT_ON_LIMIT = true;
			for (boolean limit : new boolean[]{false, true}) {
				storage.LIMIT_LINE_LENGTH = limit;
				for (boolean urls : new boolean[]{false, true}) {
					storage.searchUrls = urls;
					for (String protocol : new String[]{"file:", "file:/", "file://", "file:///", "FILE:", "jar:file:"}) {
						for (String path : new String[]{"C:\\repo\\", "\\\\server\\share\\"}) {
							String line = "INFO \"" + protocol + path + "\" outside.ts:12:3";
							List<FileLinkMatch> matches = filter.detectPaths(line);
							Assert.assertTrue("协议引用不能吞掉后续路径: " + line,
									matches.stream().anyMatch(match -> match.path.equals("outside.ts")
											&& match.linkedRow == 12 && match.linkedCol == 3));
							Filter.Result result = filter.applyFilter(line, line.length() + 137);
							Assert.assertNotNull(result);
							int start = 137 + line.indexOf("outside.ts");
							List<Filter.ResultItem> links = result.getResultItems().stream()
									.filter(item -> item.getHighlightStartOffset() == start
											&& item.getHighlightEndOffset() == 137 + line.length()).toList();
							Assert.assertEquals("独立文件的高亮必须保留: " + line, 1, links.size());
							Assert.assertTrue(links.get(0).getHyperlinkInfo() instanceof SingleFileFileHyperlinkInfo);
							Assert.assertEquals(actual.toString(),
									((SingleFileFileHyperlinkInfo) links.get(0).getHyperlinkInfo()).getFilePath());
						}
					}
				}
			}
		} finally {
			Files.deleteIfExists(actual);
			storage.loadState(saved);
		}
	}

	/** 识别协议后仍需保留相对引用的转义上下文，不能误链内部文件。 */
	public void testGenericQuotedProtocolDoesNotReleaseInteriorFragments() throws Exception {
		AwesomeConsoleStorage storage = AwesomeConsoleStorage.getInstance();
		AwesomeConsoleStorage saved = new AwesomeConsoleStorage();
		XmlSerializerUtil.copyBean(storage, saved);
		Path decoy = Path.of(getProject().getBasePath(), "victim.ts");
		Path outside = Path.of(getProject().getBasePath(), "outside.ts");
		try {
			storage.searchUrls = false;
			Files.createDirectories(outside.getParent());
			Files.writeString(decoy, "decoy\n");
			Files.writeString(outside, "outside\n");
			for (String protocol : new String[]{"file:", "file:/", "jar:file:"}) {
				String quoted = "\"" + protocol + "missing\\\" victim.ts\"";
				assertApplyFilterHasNoLinks("INFO loaded " + quoted);
				assertGenericExactLink("INFO loaded " + quoted + " outside.ts", "outside.ts", outside);
				assertApplyFilterHasNoLinks("INFO loaded \"" + protocol + "missing\\\" victim.ts");
			}
		} finally {
			Files.deleteIfExists(decoy);
			Files.deleteIfExists(outside);
			storage.loadState(saved);
		}
	}

	/** 分块保护仍限制超长普通 token 的正则工作，不能触发深层回溯或链其尾部。 */
	public void testGenericLongLineRetainsBoundedDetection() throws Exception {
		AwesomeConsoleStorage storage = AwesomeConsoleStorage.getInstance();
		AwesomeConsoleStorage saved = new AwesomeConsoleStorage();
		XmlSerializerUtil.copyBean(storage, saved);
		try {
			storage.LIMIT_LINE_LENGTH = true;
			storage.SPLIT_ON_LIMIT = true;
			storage.LINE_MAX_LENGTH = 1024;
			long start = System.nanoTime();
			filter.detectPaths("a".repeat(32768) + ".ts");
			Assert.assertTrue("重复路径段的长 token 不应进入递归正则", filter.detectPaths("a/".repeat(8192) + ".ts").isEmpty());
			assertPathDetection(" x" + " ".repeat(32768) + "Error in src/Main.ts:12:3", "src/Main.ts:12:3", 12, 3);
			Assert.assertTrue("长行检测应保持预算内完成", System.nanoTime() - start < TimeUnit.SECONDS.toNanos(2));
		} finally {
			storage.loadState(saved);
		}
	}

	/** 各类输出的引号与 UTF-8 字节转义都属于同一条完整路径，不能拆成片段。 */
	public void testGenericQuotedPathDecodesWithoutProducerDetection() throws Exception {
		String relative = "generic-quoted/src/中文 name.ts";
		String quoted = "\"generic-quoted/src/\\344\\270\\255\\346\\226\\207 name.ts\"";
		Path actual = Path.of(getProject().getBasePath(), relative);
		Path fragment = Path.of(getProject().getBasePath(), "name.ts");
		try {
			Files.createDirectories(actual.getParent());
			Files.writeString(actual, "actual\n");
			Files.writeString(fragment, "fragment decoy\n");
			for (String prefix : new String[]{"INFO loaded ", " create mode 100644 ", "\tmodified:   ", " M ", "M\t"}) {
				assertGenericExactLink(prefix + quoted, quoted, actual);
			}
			assertGenericExactLink("Error in " + quoted + ":12:3", quoted + ":12:3", actual);
			Files.delete(actual);
			for (String prefix : new String[]{"INFO loaded ", " delete mode 100644 ", "\tdeleted:    ", " D "}) {
				assertApplyFilterHasNoLinks(prefix + quoted);
			}
		} finally {
			deleteDiskFixtureFile(actual);
			Files.deleteIfExists(fragment);
		}
	}

	/** 明确引用的文件保持空白和省略号身份，不能展开 rename 或退回类名与后缀。 */
	public void testGenericQuotedLiteralKeepsFileIdentity() throws Exception {
		myFixture.addFileToProject("pkg/目标.java", "package pkg; public class 目标 {}\n");
		myFixture.addFileToProject("other/src/victim.ts", "suffix decoy\n");
		myFixture.addFileToProject("generic-literal/src/new.ts", "rename decoy\n");
		filter.manualRebuild();
		waitForReloadsToQuiesce(500, 5000);
		assertSingleHyperlinkEndsWith(filter.extractFileLinksFromLine("pkg.目标:12", 0), "pkg/目标.java");
		for (String path : new String[]{"pkg.目标", "pkg.\\347\\233\\256\\346\\240\\207", ".../src/victim.ts",
				"generic-literal/src/{old => new}.ts"}) {
			assertApplyFilterHasNoLinks("INFO loaded \"" + path + "\"");
			assertApplyFilterHasNoLinks(" M \"" + path + "\"");
		}
		Path actual = Path.of(getProject().getBasePath(), "generic-literal/src/ file.ts ");
		Path fragment = Path.of(getProject().getBasePath(), "file.ts");
		try {
			Files.createDirectories(actual.getParent());
			Files.writeString(actual, "actual\n");
			Files.writeString(fragment, "decoy\n");
			String quoted = "\"generic-literal/src/ file.ts \"";
			assertGenericExactLink("INFO loaded " + quoted, quoted, actual);
			Files.delete(actual);
			assertApplyFilterHasNoLinks("INFO loaded " + quoted);
		} finally {
			deleteDiskFixtureFile(actual);
			Files.deleteIfExists(fragment);
		}
	}

	/** 不完整或无效引用不得重新解析其中的文件片段。 */
	public void testGenericInvalidQuotedPathDoesNotLinkFragments() throws Exception {
		Path fragment = Path.of(getProject().getBasePath(), "name.ts");
		myFixture.addFileToProject("generic-invalid/src/344/270.ts", "byte decoy\n");
		filter.manualRebuild();
		waitForReloadsToQuiesce(500, 5000);
		try {
			Files.writeString(fragment, "fragment decoy\n");
			for (String path : new String[]{"\"generic-invalid/src/\\344\\270.ts\"", "\"generic-invalid/src/\\377name.ts\"",
					"\"generic-invalid/src/\\000name.ts\"", "\"generic-invalid/src/missing name.ts", "\"missing name.ts\\\" tail\""}) {
				assertApplyFilterHasNoLinks("INFO loaded " + path);
				assertApplyFilterHasNoLinks("\tdeleted:    " + path);
			}
		} finally {
			Files.deleteIfExists(fragment);
		}
	}

	/** 分块不能把一个完整引用变成多个文件；截断不完整引用时不得链其中诱饵。 */
	public void testGenericQuotedPathAcrossChunksKeepsIdentity() throws Exception {
		AwesomeConsoleStorage storage = AwesomeConsoleStorage.getInstance();
		AwesomeConsoleStorage saved = new AwesomeConsoleStorage();
		XmlSerializerUtil.copyBean(storage, saved);
		String directory = "目".repeat(50);
		String relative = "generic-long/" + directory + "/" + directory + "/name.ts";
		String quoted = "\"generic-long/" + "\\347\\233\\256".repeat(50) + "/" + "\\347\\233\\256".repeat(50) + "/name.ts\"";
		Path actual = Path.of(getProject().getBasePath(), relative);
		Path fragment = Path.of(getProject().getBasePath(), "name.ts");
		try {
			storage.LIMIT_LINE_LENGTH = true;
			storage.LINE_MAX_LENGTH = 1024;
			storage.SPLIT_ON_LIMIT = true;
			Files.createDirectories(actual.getParent());
			Files.writeString(actual, "actual\n");
			Files.writeString(fragment, "decoy\n");
			assertGenericExactLink("INFO loaded " + quoted + ":12:3", quoted + ":12:3", actual);
			assertGenericExactLink(" M " + quoted, quoted, actual);
			storage.SPLIT_ON_LIMIT = false;
			assertApplyFilterHasNoLinks("INFO loaded " + quoted);
			storage.SPLIT_ON_LIMIT = true;
			Files.delete(actual);
			assertApplyFilterHasNoLinks("INFO loaded " + quoted);
		} finally {
			deleteDiskFixtureFile(actual);
			Files.deleteIfExists(fragment);
			storage.loadState(saved);
		}
	}

	private void assertGenericExactLink(String line, String highlighted, Path actual) {
		Filter.Result result = filter.applyFilter(line, line.length());
		Assert.assertNotNull(result);
		List<Filter.ResultItem> links = result.getResultItems();
		Assert.assertEquals("完整文件身份只应生成一个链接: " + line, 1, links.size());
		Assert.assertTrue(links.get(0).getHyperlinkInfo() instanceof SingleFileFileHyperlinkInfo);
		Assert.assertEquals(actual.toAbsolutePath().normalize().toString(),
				((SingleFileFileHyperlinkInfo) links.get(0).getHyperlinkInfo()).getFilePath());
		assertHyperlinkRange(links.get(0), line, highlighted);
	}

	/** 完整路径的解析只取决于当前文件，不受日志来源或操作文案影响。 */
	public void testGenericPathResolutionIgnoresProducerAndOperation() throws Exception {
		String[] paths = {"generic-resolution/src/Main.ts", "generic-resolution-main.ts"};
		String[] formats = {"INFO loaded %s", " create mode 100644 %s", " delete mode 100644 %s",
				"\tnew file:   %s", "\tmodified:   %s", "\tdeleted:    %s", "A  %s", " M %s", " D %s",
				"?? %s", "M\t%s", "D\t%s", " mode change 100644 => 100755 %s", "M       %s"};
		for (String relative : paths) {
			myFixture.addFileToProject("other/" + relative, "decoy\n");
		}
		filter.manualRebuild();
		waitForReloadsToQuiesce(500, 5000);
		for (String relative : paths) {
			Path actual = Path.of(getProject().getBasePath(), relative);
			try {
				assertSingleHyperlinkEndsWith(filter.extractFileLinksFromLine("other/" + relative, 0), "other/" + relative);
				for (String format : formats) assertApplyFilterHasNoLinks(String.format(format, relative));
				Files.createDirectories(actual.getParent());
				Files.writeString(actual, "export {};\n");
				Assert.assertTrue("外部新增文件尚未进入索引", filter.resolveCachedFilesForPath(relative).isEmpty());
				for (String format : formats) {
					String line = String.format(format, relative);
					assertGenericExactLink(line, relative, actual);
				}
				Files.delete(actual);
				for (String format : formats) assertApplyFilterHasNoLinks(String.format(format, relative));
			} finally {
				deleteDiskFixtureFile(actual);
			}
		}
	}

	/** 普通日志与 Git 输出共用负缓存；退避到期后普通日志也能识别外部新文件。 */
	public void testGenericLogRecoversFromSharedNegativeDiskMemo() throws Exception {
		filter.whenCacheReady().get(10, TimeUnit.SECONDS);
		String suffix = "source/generic-retry/Entry.ts";
		String line = "INFO loaded .../" + suffix + ":12:3";
		Path actual = Path.of(getProject().getBasePath(), "generic-module", suffix);
		try {
			Files.createDirectories(actual.getParent());
			Assert.assertTrue(filter.extractFileLinksFromLine(line, 0).isEmpty());
			assertPathDetection(line, ".../" + suffix + ":12:3", 12, 3);
			AwesomeLinkFilter.DiskSearchResult missing = filter.peekTruncatedPathDiskCache(suffix);
			Assert.assertNotNull(missing);
			Assert.assertTrue(missing.complete());
			Files.writeString(actual, "export {};\n");
			Assert.assertTrue(filter.extractFileLinksFromLine(" .../" + suffix + " | 1 +", 0).isEmpty());
			Assert.assertSame("不同来源的输出必须共用同一观测", missing, filter.peekTruncatedPathDiskCache(suffix));
			expireDiskMemoForTest(suffix);
			Assert.assertTrue("恢复前新文件仍未进入索引", filter.resolveCachedFilesForPath(".../" + suffix).isEmpty());
			List<Filter.ResultItem> links = filter.extractFileLinksFromLine(line, 0);
			Assert.assertEquals("唯一磁盘命中只应生成一个链接", 1, links.size());
			assertSingleHyperlinkEndsWith(links, "generic-module/" + suffix);
			assertHyperlinkRange(links.get(0), line, ".../" + suffix + ":12:3");
			assertPathDetection(line, ".../" + suffix + ":12:3", 12, 3);
		} finally {
			deleteDiskFixtureFile(actual);
		}
	}

	/** 与状态输出相似的普通诊断仍应保留行列号、缩进和原始控制台偏移。 */
	public void testGenericDiagnosticsRetainLocationAndOffsets() throws Exception {
		Path actual = Path.of(getProject().getBasePath(), "generic-diagnostics/src/Main.ts");
		String location = "generic-diagnostics/src/Main.ts:12:3";
		try {
			Files.createDirectories(actual.getParent());
			Files.writeString(actual, "export {};\n");
			for (String format : new String[]{"modified:   %s - syntax error\n", "rename failed: %s\n", "  %s | 1 -\n"}) {
				String line = String.format(format, location);
				Filter.Result result = filter.applyFilter(line, line.length() + 137);
				Assert.assertNotNull(result);
				List<Filter.ResultItem> links = result.getResultItems();
				Assert.assertEquals("诊断路径只应生成一个链接", 1, links.size());
				assertSingleHyperlinkEndsWith(links, "generic-diagnostics/src/Main.ts");
				int start = 137 + line.indexOf(location);
				Assert.assertEquals(start, links.get(0).getHighlightStartOffset());
				Assert.assertEquals(start + location.length(), links.get(0).getHighlightEndOffset());
				assertPathDetection(line, location, 12, 3);
			}
		} finally {
			deleteDiskFixtureFile(actual);
		}
	}

	/**
	 * 外部新增文件尚未进入 VFS 时，旧的空结果不能永久遮蔽 git 截断路径。
	 */
	public void testGitPullNewFileRecoversFromNegativeDiskMemo() throws Exception {
		filter.whenCacheReady().get(10, TimeUnit.SECONDS);
		String suffix = "src/pages/tbds-virtual/container/detail/summary/RequestQPSTrend.tsx";
		String relative = "app/tbds-manager-web/" + suffix;
		String stat = " .../" + suffix + " | 272 ++++";
		Path added = Path.of(getProject().getBasePath(), relative);
		try {
			Files.createDirectories(added.getParent());
			Assert.assertTrue(filter.extractFileLinksFromLine(stat, 0).isEmpty());
			AwesomeLinkFilter.DiskSearchResult missing = filter.peekTruncatedPathDiskCache(suffix);
			Assert.assertNotNull("首次查找应保留空结果以防逐行扫盘", missing);
			Assert.assertEquals(AwesomeLinkFilter.DiskSearchStatus.EXHAUSTED, missing.status());
			Files.writeString(added, "export const RequestQPSTrend = () => null;\n");
			Assert.assertTrue("新文件应尚未进入 fileCache", filter.resolveCachedFilesForPath(".../" + suffix).isEmpty());
			assertSingleHyperlinkEndsWith(filter.extractFileLinksFromLine(
					" create mode 100644 " + relative, 0), relative);
			Thread.sleep(1100);
			Assert.assertTrue("重试前仍须走磁盘路径", filter.resolveCachedFilesForPath(".../" + suffix).isEmpty());
			assertSingleHyperlinkEndsWith(filter.extractFileLinksFromLine(stat, 0), relative);
		} finally {
			deleteDiskFixtureFile(added);
		}
	}

	/** 退避期内不重复扫盘；失败到期仍受预算约束，预算恢复后可找到新文件。 */
	public void testFailedDiskMemoRetriesWithinOriginalBudget() throws Exception {
		filter.whenCacheReady().get(10, TimeUnit.SECONDS);
		String suffix = "pages/retry-budget/hit.ts";
		String stat = " .../" + suffix + " | 2";
		Path added = Path.of(getProject().getBasePath(), "retry-budget-module", suffix);
		try {
			Files.createDirectories(added.getParent());
			Files.writeString(added, "export {};\n");
			filter.forceNullDirectoryListing = dir -> dir.getPath().equals(getProject().getBasePath());
			Assert.assertTrue(filter.extractFileLinksFromLine(stat, 0).isEmpty());
			AwesomeLinkFilter.DiskSearchResult failed = filter.peekTruncatedPathDiskCache(suffix);
			Assert.assertNotNull(failed);
			Assert.assertEquals(AwesomeLinkFilter.DiskSearchStatus.WALK_FAILED, failed.status());
			AtomicInteger searches = new AtomicInteger();
			filter.beforeTruncatedPathDiskCachePut = searches::incrementAndGet;
			filter.forceNullDirectoryListing = null;
			for (int i = 0; i < 3; i++) {
				Assert.assertTrue("退避期仍应返回失败结果", filter.extractFileLinksFromLine(stat, 0).isEmpty());
			}
			Assert.assertEquals("退避期内不能每行重新搜索", 0, searches.get());
			expireDiskMemoForTest(suffix);
			AwesomeLinkFilter.DiskSearchResult expired = filter.peekTruncatedPathDiskCache(suffix);
			filter.forceRejectDiskSearchBudget = true;
			Assert.assertTrue(filter.extractFileLinksFromLine(stat, 0).isEmpty());
			Assert.assertSame("预算拒绝不能写回失败并续期", expired, filter.peekTruncatedPathDiskCache(suffix));
			Assert.assertEquals(0, searches.get());
			filter.forceRejectDiskSearchBudget = false;
			Assert.assertTrue("恢复前仍须走磁盘路径", filter.resolveCachedFilesForPath(".../" + suffix).isEmpty());
			assertSingleHyperlinkEndsWith(filter.extractFileLinksFromLine(stat, 0), "retry-budget-module/" + suffix);
			Assert.assertEquals(1, searches.get());
		} finally {
			filter.forceRejectDiskSearchBudget = false;
			filter.forceNullDirectoryListing = null;
			filter.beforeTruncatedPathDiskCachePut = null;
			deleteDiskFixtureFile(added);
		}
	}

	/** 到期重试不能使用漏掉新目录的旧枚举，把两个同后缀文件误判成唯一命中。 */
	public void testExpiredDiskMemoRefreshesDirectoriesBeforeLinking() throws Exception {
		filter.whenCacheReady().get(10, TimeUnit.SECONDS);
		String suffix = "pages/retry-pair/hit.ts";
		String stat = " .../" + suffix + " | 2";
		Path seed = Path.of(getProject().getBasePath(), "retry-old/pages/seed.ts");
		Path first = seed.getParent().resolve("retry-pair/hit.ts");
		Path second = Path.of(getProject().getBasePath(), "retry-new", suffix);
		try {
			Files.createDirectories(seed.getParent());
			Files.writeString(seed, "export {};\n");
			Assert.assertTrue(filter.extractFileLinksFromLine(stat, 0).isEmpty());
			Assert.assertTrue(filter.peekTruncatedPathDiskCache(suffix).complete());
			Files.createDirectories(first.getParent());
			Files.createDirectories(second.getParent());
			Files.writeString(first, "export const a = 1;\n");
			Files.writeString(second, "export const b = 1;\n");
			expireDiskMemoForTest(suffix);
			Assert.assertTrue("两个新文件必须尚未进入缓存", filter.resolveCachedFilesForPath(".../" + suffix).isEmpty());
			List<Filter.ResultItem> links = filter.extractFileLinksFromLine(stat, 0);
			Assert.assertEquals(1, links.size());
			Assert.assertTrue("双命中必须提供选择列表", links.get(0).getHyperlinkInfo() instanceof PathListHyperlinkInfo);
			Assert.assertEquals(Set.of(first.toString(), second.toString()),
					Set.copyOf(((PathListHyperlinkInfo) links.get(0).getHyperlinkInfo()).getAbsolutePaths()));
		} finally {
			deleteDiskFixtureFile(first);
			deleteDiskFixtureFile(seed);
			deleteDiskFixtureFile(second);
		}
	}

	public void testNewSuffixCannotAssumeOldDirectoryListIsComplete() throws Exception {
		filter.whenCacheReady().get(10, TimeUnit.SECONDS);
		Path base = Path.of(getProject().getBasePath());
		Path first = base.resolve("pair-old/shared-pages/item.ts");
		Path second = base.resolve("pair-new/shared-pages/item.ts");
		try {
			Files.createDirectories(first.getParent());
			Files.writeString(first, "one");
			assertTrue(filter.searchProjectDiskForSuffix("shared-pages/seed.ts").complete());
			// IDE 尚未感知外部新增的同名目录，旧目录有命中也不能认定为唯一。
			Files.createDirectories(second.getParent());
			Files.writeString(second, "two");
			List<Filter.ResultItem> links = filter.extractFileLinksFromLine(" .../shared-pages/item.ts | 2", 0);
			assertEquals(1, links.size());
			assertTrue(links.get(0).getHyperlinkInfo() instanceof PathListHyperlinkInfo);
			assertEquals(Set.of(first.toString(), second.toString()),
					Set.copyOf(((PathListHyperlinkInfo) links.get(0).getHyperlinkInfo()).getAbsolutePaths()));
		} finally {
			deleteDiskFixtureFile(first);
			deleteDiskFixtureFile(second);
		}
	}

	/** 清理磁盘夹具的空目录，避免共享项目根下的 app 等名称污染后续测试。 */
	private void deleteDiskFixtureFile(Path file) {
		Path base = Path.of(getProject().getBasePath());
		deleteCreatedPathTree(file, Stream.iterate(file.getParent(), dir -> !dir.equals(base), Path::getParent)
				.toArray(Path[]::new));
	}

	/** 用已观测结果模拟时间经过，不在预算及并发回归中依赖真实等待。 */
	private void expireDiskMemoForTest(String suffix) {
		AwesomeLinkFilter.DiskSearchResult memo = filter.peekTruncatedPathDiskCache(suffix);
		filter.putTruncatedPathDiskCacheForTest(suffix, new AwesomeLinkFilter.DiskSearchResult(
				memo.paths(), memo.status(), System.nanoTime()
				- TimeUnit.MILLISECONDS.toNanos(AwesomeLinkFilter.DISK_SEARCH_RETRY_INTERVAL_MS + 1)));
	}

	/**
	 * 磁盘回退找到多个相同后缀时，不得静默取第一个做成单文件链接。
	 * 文件进 VFS/cache 后走缓存 chooser 也必须不是单链。
	 */
	public void testGitDiffStatTruncatedPathDoesNotSilentLinkFirstDiskHomonym() throws Exception {
		myFixture.addFileToProject("mod-a/pages/foo/installedSize.ts", "export const a = 1;\n");
		myFixture.addFileToProject("mod-b/pages/foo/installedSize.ts", "export const b = 1;\n");
		filter.manualRebuild();
		waitForReloadsToQuiesce(500, 5000);

		List<Filter.ResultItem> links = filter.extractFileLinksFromLine(
				" .../pages/foo/installedSize.ts | 2",
				0
		);
		Assert.assertFalse(
				"Two same-suffix files should still produce a hyperlink",
				links.isEmpty()
		);
		Assert.assertFalse(
				"Multiple hits must not silent-link the first file",
				links.get(0).getHyperlinkInfo() instanceof SingleFileFileHyperlinkInfo
		);
	}

	/**
	 * 只落盘、不进 fileCache 的 git --stat 截断双命中，也不得静默单链。
	 */
	public void testGitDiffStatTruncatedPathDiskOnlyDoesNotSilentLink() throws Exception {
		filter.whenCacheReady().get(10, TimeUnit.SECONDS);
		String basePath = getProject().getBasePath();
		Assert.assertNotNull("测试项目 basePath 应存在", basePath);
		Path moduleA = Path.of(basePath, "r31-a/pages/r31/hit.ts");
		Path moduleB = Path.of(basePath, "r31-b/pages/r31/hit.ts");
		Files.createDirectories(moduleA.getParent());
		Files.createDirectories(moduleB.getParent());
		Files.writeString(moduleA, "export const a = 1;\n");
		Files.writeString(moduleB, "export const b = 1;\n");
		try {
			Assert.assertTrue(
					"本断言要求尚未进 fileCache",
					filter.resolveCachedFilesForPath("pages/r31/hit.ts").isEmpty()
			);
			List<Filter.ResultItem> links = filter.extractFileLinksFromLine(
					" .../pages/r31/hit.ts | 2",
					0
			);
			Assert.assertFalse("仅落盘双命中应能上链", links.isEmpty());
			Assert.assertFalse(
					"不得静默把第 0 条提成单链",
					links.get(0).getHyperlinkInfo() instanceof SingleFileFileHyperlinkInfo
			);
		} finally {
			Files.deleteIfExists(moduleA);
			Files.deleteIfExists(moduleB);
		}
	}

	/**
	 * 仅落盘、尚未进 VFS 的双命中必须建成路径级 chooser，不得因读锁兑 VFS 失败整段放弃。
	 */
	public void testDiskOnlyPairBuildsPathChooserAfterVfsRefresh() throws Exception {
		filter.whenCacheReady().get(10, TimeUnit.SECONDS);
		String basePath = getProject().getBasePath();
		Assert.assertNotNull("Test project base path should exist", basePath);
		Path moduleA = Path.of(basePath, "r03-a/pages/r03/hit.ts");
		Path moduleB = Path.of(basePath, "r03-b/pages/r03/hit.ts");
		Files.createDirectories(moduleA.getParent());
		Files.createDirectories(moduleB.getParent());
		Files.writeString(moduleA, "export const a = 1;\n");
		Files.writeString(moduleB, "export const b = 1;\n");
		try {
			// 与 applyFilter 一样在读锁内解析：此时 findFileByPath 拒绝 refresh。
			// Light 测试的 VFS 可能已看见 nio 文件，故不要求 find 为 null；
			// 修前若读锁兑不出 ≥2 个身份会整段放弃，修后按绝对路径建 chooser。
			List<Filter.ResultItem> links = ReadAction.compute(() ->
					filter.extractFileLinksFromLine(" .../pages/r03/hit.ts | 2", 0)
			);
			Assert.assertFalse("仅落盘双命中应能上链", links.isEmpty());
			Assert.assertFalse(
					"不得静默把第 0 条提成单链",
					links.get(0).getHyperlinkInfo() instanceof SingleFileFileHyperlinkInfo
			);
			Assert.assertTrue(
					links.get(0).getHyperlinkInfo() instanceof PathListHyperlinkInfo
			);
			PathListHyperlinkInfo chooser = (PathListHyperlinkInfo) links.get(0).getHyperlinkInfo();
			Assert.assertEquals(2, chooser.getAbsolutePaths().size());
			List<VirtualFile> refreshed = chooser.refreshAndCollectVirtualFiles();
			Assert.assertEquals("导航时 refresh 后应包含两项", 2, refreshed.size());
		} finally {
			Files.deleteIfExists(moduleA);
			Files.deleteIfExists(moduleB);
		}
	}

	/**
	 * 磁盘搜索触达命中上限时匹配集未闭合：不得写入「唯一」单链，也不得弹残缺 chooser。
	 */
	public void testGitDiffStatTruncatedPathDoesNotLinkWhenDiskSearchHitsCap() throws Exception {
		filter.whenCacheReady().get(10, TimeUnit.SECONDS);
		String basePath = getProject().getBasePath();
		Assert.assertNotNull("Test project base path should exist", basePath);

		List<Path> created = new ArrayList<>();
		int fileCount = AwesomeLinkFilter.DISK_SEARCH_MAX_HITS + 1;
		for (int i = 0; i < fileCount; i++) {
			Path file = Path.of(basePath, "mod-" + i + "/pages/cap/hit.ts");
			Files.createDirectories(file.getParent());
			Files.writeString(file, "export const n = " + i + ";\n");
			created.add(file);
		}
		try {
			AwesomeLinkFilter.DiskSearchResult result = filter.searchProjectDiskForSuffix("pages/cap/hit.ts");
			Assert.assertFalse(
					"Hitting DISK_SEARCH_MAX_HITS means the match set is not closed",
					result.complete()
			);
			Assert.assertFalse("Cap should leave at least one observed hit", result.paths().isEmpty());

			List<Filter.ResultItem> links = filter.extractFileLinksFromLine(
					" .../pages/cap/hit.ts | 2",
					0
			);
			Assert.assertTrue(
					"Incomplete disk search must not create a hyperlink",
					links.isEmpty()
			);
			AwesomeLinkFilter.DiskSearchResult memo = filter.peekTruncatedPathDiskCache("pages/cap/hit.ts");
			Assert.assertNotNull("Capped search should be memoized to avoid walking every line", memo);
			Assert.assertEquals(
					AwesomeLinkFilter.DiskSearchStatus.CAPPED,
					memo.status()
			);
		} finally {
			for (Path file : created) {
				Files.deleteIfExists(file);
			}
		}
	}

	/**
	 * 闭合的双命中磁盘搜索必须报告 complete 且不少于 2 条路径。
	 */
	public void testSearchProjectDiskForSuffixReportsCompletePair() throws Exception {
		filter.whenCacheReady().get(10, TimeUnit.SECONDS);
		String basePath = getProject().getBasePath();
		Assert.assertNotNull("Test project base path should exist", basePath);

		Path moduleA = Path.of(basePath, "mod-a/pages/pair/installedSize.ts");
		Path moduleB = Path.of(basePath, "mod-b/pages/pair/installedSize.ts");
		Files.createDirectories(moduleA.getParent());
		Files.createDirectories(moduleB.getParent());
		Files.writeString(moduleA, "export const a = 1;\n");
		Files.writeString(moduleB, "export const b = 1;\n");
		try {
			AwesomeLinkFilter.DiskSearchResult result =
					filter.searchProjectDiskForSuffix("pages/pair/installedSize.ts");
			Assert.assertTrue("Two nested hits should be a closed search in a tiny fixture", result.complete());
			Assert.assertEquals("Closed pair should report both files", 2, result.paths().size());
		} finally {
			Files.deleteIfExists(moduleA);
			Files.deleteIfExists(moduleB);
		}
	}

	/** 未收到 VFS 事件时，过期的单命中也必须重新检查是否出现了同名文件。 */
	public void testExpiredSingleHitDetectsNewDiskHomonym() throws Exception {
		filter.whenCacheReady().get(10, TimeUnit.SECONDS);
		String suffix = "pages/r01/a.ts";
		String line = " .../" + suffix + " | 2";
		Path first = Path.of(getProject().getBasePath(), "r01-seed", suffix);
		Path late = Path.of(getProject().getBasePath(), "r01-mod", suffix);
		try {
			Files.createDirectories(first.getParent());
			Files.writeString(first, "one");
			assertSingleHyperlinkEndsWith(filter.extractFileLinksFromLine(line, 0), "r01-seed/" + suffix);
			Files.createDirectories(late.getParent());
			Files.writeString(late, "two");
			expireDiskMemoForTest(suffix);
			List<Filter.ResultItem> links = filter.extractFileLinksFromLine(line, 0);
			assertEquals(1, links.size());
			assertTrue(links.get(0).getHyperlinkInfo() instanceof PathListHyperlinkInfo);
		} finally {
			deleteDiskFixtureFile(first);
			deleteDiskFixtureFile(late);
		}
	}

	/**
	 * 无关文件的 VFS 事件不得清空整份磁盘 memo。
	 * <p>
	 * 整表清空会让构建/watch/git 期间 memo 寿命趋近 0，同一批未命中路径在每行输出上
	 * 重复发起磁盘 walk —— 这是最典型的性能退化模式。失效必须按受影响后缀精准进行。
	 */
	public void testUnrelatedVfsChangeKeepsDiskMemo() throws Exception {
		filter.whenCacheReady().get(10, TimeUnit.SECONDS);
		waitForReloadsToQuiesce(500, 5000);

		String basePath = getProject().getBasePath();
		Assert.assertNotNull("Test project base path should exist", basePath);
		Path target = Path.of(basePath, "memo-keep/pages/keep/hit.ts");
		Files.createDirectories(target.getParent());
		Files.writeString(target, "export const keep = 1;\n");
		AtomicInteger swaps = new AtomicInteger();
		filter.beforeCacheSwapHook = swaps::incrementAndGet;
		try {
			Assert.assertFalse(
					"Closed disk search should link",
					filter.extractFileLinksFromLine(" .../pages/keep/hit.ts | 2", 0).isEmpty()
			);
			Assert.assertTrue(
					"Closed disk search should be memoized",
					filter.isTruncatedPathDiskCached("pages/keep/hit.ts")
			);
			AwesomeLinkFilter.DiskSearchResult sentinel = AwesomeLinkFilter.DiskSearchResult.of(
					List.of("/tmp/r42-sentinel"), AwesomeLinkFilter.DiskSearchStatus.EXHAUSTED);
			filter.putTruncatedPathDiskCacheForTest("pages/sentinel/keep.ts", sentinel);
			Assert.assertTrue(filter.isTruncatedPathDiskCached("pages/sentinel/keep.ts"));

			PsiFile unrelatedPsi = myFixture.addFileToProject(
					"memo-unrelated/other/totally-different.txt", "x\n");
			VirtualFile unrelated = unrelatedPsi.getVirtualFile();
			PlatformTestUtil.waitWithEventsDispatching(
					() -> "等待无关 VFS create 进入 after()",
					() -> filter.isUnabsorbedAdd(unrelated),
					10_000
			);
			Assert.assertEquals("无关变更窗口内不得整表换表", 0, swaps.get());
			Assert.assertTrue(
					"未换表时目标条目必须存活",
					filter.isTruncatedPathDiskCached("pages/keep/hit.ts")
			);
			Assert.assertTrue(
					"未换表时哨兵条目必须存活",
					filter.isTruncatedPathDiskCached("pages/sentinel/keep.ts")
			);
		} finally {
			filter.beforeCacheSwapHook = null;
			Files.deleteIfExists(target);
		}
	}

	/**
	 * 影响到该后缀的 VFS 事件必须让对应 memo 条目失效，否则新文件永远不可点。
	 */
	public void testMatchingVfsChangeEvictsDiskMemoEntry() throws Exception {
		filter.whenCacheReady().get(10, TimeUnit.SECONDS);
		waitForReloadsToQuiesce(500, 5000);

		String suffix = "pages/evict/late.ts";
		filter.extractFileLinksFromLine(" .../pages/evict/late.ts | 2", 0);
		Assert.assertTrue(
				"Proven-absent result should be memoized",
				filter.isTruncatedPathDiskCached(suffix)
		);
		AwesomeLinkFilter.DiskSearchResult sentinel = AwesomeLinkFilter.DiskSearchResult.of(
				List.of("/tmp/r42-sentinel-evict"), AwesomeLinkFilter.DiskSearchStatus.EXHAUSTED);
		filter.putTruncatedPathDiskCacheForTest("pages/sentinel/evict.ts", sentinel);
		Assert.assertTrue(filter.isTruncatedPathDiskCached("pages/sentinel/evict.ts"));

		AtomicInteger swaps = new AtomicInteger();
		filter.beforeCacheSwapHook = swaps::incrementAndGet;
		try {
			myFixture.addFileToProject("memo-evict/pages/evict/late.ts", "export const late = 1;\n");
			PlatformTestUtil.waitWithEventsDispatching(
					() -> "等待匹配后缀的 memo 被精准失效",
					() -> !filter.isTruncatedPathDiskCached(suffix),
					10_000
			);
			Assert.assertEquals("精准失效不得整表换表", 0, swaps.get());
			Assert.assertTrue(
					"哨兵条目应在精准失效后存活（区分整表清空）",
					filter.isTruncatedPathDiskCached("pages/sentinel/evict.ts")
			);
		} finally {
			filter.beforeCacheSwapHook = null;
		}
	}

	/**
	 * 无扩展名但真实存在的文件（Dockerfile / Makefile / LICENSE 一类）必须可经磁盘兜底解析。
	 * 以"含点"作为唯一判据会把它们永久排除。
	 */
	public void testExtensionlessFileNameIsScannable() {
		Assert.assertTrue("Dockerfile 应可搜索",
				AwesomeLinkFilter.looksLikeFileNameForDiskSearch("Dockerfile"));
		Assert.assertTrue("Makefile 应可搜索",
				AwesomeLinkFilter.looksLikeFileNameForDiskSearch("Makefile"));
		Assert.assertTrue("LICENSE 应可搜索",
				AwesomeLinkFilter.looksLikeFileNameForDiskSearch("LICENSE"));
		Assert.assertTrue("带扩展名照旧可搜索",
				AwesomeLinkFilter.looksLikeFileNameForDiskSearch("index.tsx"));
		// git --stat 行尾的变更计数仍必须被挡住
		Assert.assertFalse("纯数字变更计数不应触发全盘搜索",
				AwesomeLinkFilter.looksLikeFileNameForDiskSearch("2"));
		Assert.assertFalse("两位数变更计数同理",
				AwesomeLinkFilter.looksLikeFileNameForDiskSearch("14"));
	}

	/**
	 * 纯文件名截断路径无法 walk 子树，空结果不得当成「证明没有」写入负缓存。
	 */
	public void testFilenameOnlyTruncatedPathIsUnscannableAndNotMemoized() throws Exception {
		filter.whenCacheReady().get(10, TimeUnit.SECONDS);
		AwesomeLinkFilter.DiskSearchResult result = filter.searchProjectDiskForSuffix("installedSize.ts");
		Assert.assertEquals(AwesomeLinkFilter.DiskSearchStatus.UNSCANNABLE, result.status());
		filter.extractFileLinksFromLine(" .../installedSize.ts | 2", 0);
		Assert.assertFalse(
				"Unscannable suffix must not be stored as proven-absent",
				filter.isTruncatedPathDiskCached("installedSize.ts")
		);
	}

	/**
	 * 后缀第一段落在 walk 剪枝目录上：不可搜索，不得负缓存。
	 */
	public void testSkipDirFirstSegmentIsUnscannableAndNotMemoized() throws Exception {
		filter.whenCacheReady().get(10, TimeUnit.SECONDS);
		AwesomeLinkFilter.DiskSearchResult result = filter.searchProjectDiskForSuffix("node_modules/pkg/index.ts");
		Assert.assertEquals(AwesomeLinkFilter.DiskSearchStatus.UNSCANNABLE, result.status());
		filter.extractFileLinksFromLine(" .../node_modules/pkg/index.ts | 2", 0);
		Assert.assertFalse(
				"SKIP_DIRS first segment must not be stored as proven-absent",
				filter.isTruncatedPathDiskCached("node_modules/pkg/index.ts")
		);
	}

	/** 没有完整的根快照时不能扫盘，后续重建失败则继续使用最后一份完整快照。 */
	public void testDiskSearchRequiresPublishedRootSnapshot() throws Exception {
		String suffix = "scope-pages/Visible.ts";
		String line = " .../" + suffix + " | 2";
		Path hit = Path.of(getProject().getBasePath(), "scope-module", suffix);
		Files.createDirectories(hit.getParent());
		Files.writeString(hit, "export {};\n");
		CountDownLatch collecting = new CountDownLatch(1);
		CompletableFuture<Void> release = new CompletableFuture<>();
		AtomicInteger failAt = new AtomicInteger(1);
		UncheckedIOException failure = storageFailure("disk search roots");
		AwesomeLinkFilter live = new AwesomeLinkFilter(getProject()) {
			@Override
			List<String> collectRootPaths(Stream<VirtualFile> roots) {
				if (failAt.get() > 0 && failAt.decrementAndGet() == 0) {
					collecting.countDown();
					release.orTimeout(10, TimeUnit.SECONDS).join();
					throw failure;
				}
				return super.collectRootPaths(roots);
			}
		};
		try {
			assertTrue(collecting.await(10, TimeUnit.SECONDS));
			CompletableFuture<Void> initial = live.whenCacheReady();
			assertTrue(live.extractFileLinksFromLine(line, 0).isEmpty());
			assertFalse(live.isTruncatedPathDiskCached(suffix));
			release.complete(null);
			ExecutionException first = Assert.assertThrows(ExecutionException.class,
					() -> initial.get(10, TimeUnit.SECONDS));
			assertSame(failure, first.getCause());
			assertEquals(AwesomeLinkFilter.DiskSearchStatus.UNSCANNABLE, live.searchProjectDiskForSuffix(suffix).status());
			assertTrue(live.extractFileLinksFromLine(line, 0).isEmpty());
			assertFalse(live.isTruncatedPathDiskCached(suffix));

			live.scheduleReloadAsync("publish roots", null, true).get(10, TimeUnit.SECONDS);
			assertTrue(live.searchProjectDiskForSuffix(suffix).canLink());
			// 本轮排除根已读完，但内容根收集失败，不能丢失上一轮可用的查找边界。
			failAt.set(2);
			CompletableFuture<Void> reload = live.scheduleReloadAsync("incomplete content roots", null, true);
			ExecutionException next = Assert.assertThrows(ExecutionException.class,
					() -> reload.get(10, TimeUnit.SECONDS));
			assertSame(failure, next.getCause());
			assertTrue(live.searchProjectDiskForSuffix(suffix).canLink());
			assertSingleHyperlinkEndsWith(live.extractFileLinksFromLine(line, 0), "scope-module/" + suffix);
		} finally {
			release.complete(null);
			Disposer.dispose(live);
			deleteDiskFixtureFile(hit);
		}
	}

	/** 外部内容根移除后立即失效，旧轮换表和新轮失败都不能恢复它。 */
	public void testRemovedContentRootCannotResurfaceAfterFailedDiskSearchReload() throws Exception {
		// 保证移除外部根后，下一轮仍会遍历到文件并触发注入的故障。
		myFixture.addFileToProject("scope-anchor.ts", "export {};\n");
		Path base = Path.of(getProject().getBasePath());
		boolean createBase = Files.notExists(base);
		Files.createDirectories(base);
		String suffix = "removed-pages/Outside.ts";
		String line = " .../" + suffix + " | 2";
		CompletableFuture<Void> atSwap = new CompletableFuture<>();
		CompletableFuture<Void> release = new CompletableFuture<>();
		Path external = Files.createTempDirectory("removed-content");
		Path hit = external.resolve(suffix);
		Path indexed = hit.resolveSibling("IndexedOutside.ts");
		String indexedPath = ".../removed-pages/IndexedOutside.ts";
		try {
			com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess.allowRootAccess(getTestRootDisposable(), external.toString());
			Files.createDirectory(hit.getParent());
			Files.writeString(indexed, "export {};\n");
			assertNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(indexed));
			VirtualFile root = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(external);
			assertNotNull(root);
			CompletableFuture<Void> running;
			CompletableFuture<Void> ready;
			WriteAction.runAndWait(() -> com.intellij.testFramework.PsiTestUtil.addContentRoot(getModule(), root));
			try {
				filter.scheduleReloadAsync("publish external root", null, true).get(10, TimeUnit.SECONDS);
				filter.whenCacheReady().get(10, TimeUnit.SECONDS);
				assertFalse(filter.resolveCachedFilesForPath(indexedPath).isEmpty());
				filter.beforeCacheSwapHook = () -> {
					atSwap.complete(null);
					release.orTimeout(10, TimeUnit.SECONDS).join();
				};
				running = filter.scheduleReloadAsync("snapshot with external root", null, true);
				atSwap.get(10, TimeUnit.SECONDS);
				ready = filter.whenCacheReady();
				// 两轮索引都已采集完毕，再写入第二个文件，确保它只走磁盘回退。
				Files.writeString(hit, "export {};\n");
				assertSingleHyperlinkEndsWith(filter.extractFileLinksFromLine(line, 0), suffix);
				assertTrue(filter.isTruncatedPathDiskCached(suffix));
			} finally {
				WriteAction.runAndWait(() -> com.intellij.testFramework.PsiTestUtil.removeContentEntry(getModule(), root));
			}

			assertTrue("移除后不得复用旧后缀缓存", filter.extractFileLinksFromLine(line, 0).isEmpty());
			assertTrue("重建期间不得搜索旧根", filter.searchProjectDiskForSuffix(suffix).paths().isEmpty());
			assertTrue("重建期间不得链接旧索引候选", filter.resolveCachedFilesForPath(indexedPath).isEmpty());
			UncheckedIOException failure = storageFailure("reload after root removal");
			filter.reloadSnapshotExclusion = file -> { throw failure; };
			// 只由根变更触发新轮；旧轮的请求和就绪等待者都应拿到新轮结果。
			release.complete(null);
			for (CompletableFuture<Void> request : List.of(running, ready)) {
				ExecutionException thrown = Assert.assertThrows(ExecutionException.class,
						() -> request.get(10, TimeUnit.SECONDS));
				assertSame(failure, thrown.getCause());
			}
			assertTrue("旧轮不得重新发布已移除的根", filter.searchProjectDiskForSuffix(suffix).paths().isEmpty());
			assertTrue("旧轮不得重新发布旧索引候选", filter.resolveCachedFilesForPath(indexedPath).isEmpty());
			assertTrue("新轮失败后不得链接旧根", filter.extractFileLinksFromLine(line, 0).isEmpty());
		} finally {
			filter.beforeCacheSwapHook = null;
			filter.reloadSnapshotExclusion = null;
			release.complete(null);
			Files.deleteIfExists(indexed);
			deleteCreatedPathTree(hit, hit.getParent(), external);
			if (createBase) Files.deleteIfExists(base);
		}
	}

	/** 排除目录在拼接的剩余路径内时，直接拼根、遍历和后缀缓存都不能绕过它。 */
	public void testDiskSearchChecksExcludedDescendantsOnAllLookupPaths() throws Exception {
		Path base = Path.of(getProject().getBasePath());
		Path module = base.resolve("disk-scope");
		Path hidden = module.resolve("nested/scope-src/private/Secret.ts");
		Path visible = base.resolve("disk-allowed/scope-src/private/Secret.ts");
		Path alias = hidden.getParent().resolveSibling("alias");
		Files.createDirectories(hidden.getParent());
		VirtualFile root = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(module);
		VirtualFile excluded = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(hidden.getParent());
		assertNotNull(root);
		assertNotNull(excluded);
		WriteAction.runAndWait(() -> {
			com.intellij.testFramework.PsiTestUtil.addContentRoot(getModule(), root);
			com.intellij.testFramework.PsiTestUtil.addExcludedRoot(getModule(), excluded);
		});
		try {
			filter.scheduleReloadAsync("disk exclusions", null, true).get(10, TimeUnit.SECONDS);
			Files.createDirectories(visible.getParent());
			Files.writeString(visible, "visible\n");
			Files.writeString(hidden, "excluded\n");
			Files.createSymbolicLink(alias, hidden.getParent());
			AwesomeLinkFilter.DiskSearchResult direct = filter.searchProjectDiskForSuffix("nested/scope-src/private/Secret.ts");
			assertTrue(direct.complete());
			assertTrue(direct.paths().isEmpty());
			assertTrue(filter.searchProjectDiskForSuffix("nested/scope-src/alias/Secret.ts").paths().isEmpty());
			String suffix = "scope-src/private/Secret.ts";
			AwesomeLinkFilter.DiskSearchResult cold = filter.searchProjectDiskForSuffix(suffix);
			assertTrue(cold.complete());
			assertEquals(List.of(visible.toString()), cold.paths());
			String line = " .../" + suffix + " | 2";
			assertSingleHyperlinkEndsWith(filter.extractFileLinksFromLine(line, 0), "disk-allowed/" + suffix);
			filter.forceNullDirectoryListing = dir -> true;
			assertSingleHyperlinkEndsWith(filter.extractFileLinksFromLine(line, 0), "disk-allowed/" + suffix);
		} finally {
			filter.forceNullDirectoryListing = null;
			Files.deleteIfExists(alias);
			WriteAction.runAndWait(() -> {
				com.intellij.testFramework.PsiTestUtil.removeExcludedRoot(getModule(), excluded);
				com.intellij.testFramework.PsiTestUtil.removeContentEntry(getModule(), root);
			});
			deleteDiskFixtureFile(hidden);
			deleteDiskFixtureFile(visible);
		}
	}

	/** 嵌套内容根先作为子目录被访问，列举失败仍不能把项目根的直接命中视为唯一。 */
	public void testUnreadableNestedContentRootPreventsClosedDiskSearch() throws Exception {
		Path base = Path.of(getProject().getBasePath());
		Path nested = Files.createDirectories(base.resolve("disk-unreadable-root"));
		VirtualFile root = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(nested);
		assertNotNull(root);
		String suffix = "disk-direct/Only.ts";
		Path hit = base.resolve(suffix);
		WriteAction.runAndWait(() -> com.intellij.testFramework.PsiTestUtil.addContentRoot(getModule(), root));
		try {
			filter.scheduleReloadAsync("nested disk root", null, true).get(10, TimeUnit.SECONDS);
			Files.createDirectories(hit.getParent());
			Files.writeString(hit, "export {};\n");
			filter.forceNullDirectoryListing = dir -> dir.toPath().equals(nested);
			AwesomeLinkFilter.DiskSearchResult partial = filter.searchProjectDiskForSuffix(suffix);
			assertEquals(AwesomeLinkFilter.DiskSearchStatus.WALK_FAILED, partial.status());
			assertEquals(List.of(hit.toString()), partial.paths());
			assertFalse(partial.canLink());
			assertTrue(filter.extractFileLinksFromLine(" .../" + suffix + " | 2", 0).isEmpty());
			filter.forceNullDirectoryListing = null;
			assertTrue(filter.searchProjectDiskForSuffix(suffix).canLink());
		} finally {
			filter.forceNullDirectoryListing = null;
			WriteAction.runAndWait(() -> com.intellij.testFramework.PsiTestUtil.removeContentEntry(getModule(), root));
			deleteDiskFixtureFile(hit);
			Files.deleteIfExists(nested);
		}
	}

	/**
	 * IDE exclude root 下的可匹配文件不得被磁盘 walk 命中（不是 SKIP_DIRS 首段）。
	 */
	public void testExcludedRootFileIsNotFoundByDiskSearch() throws Exception {
		String basePath = getProject().getBasePath();
		Assert.assertNotNull("测试项目 basePath 应存在", basePath);
		Path extraRoot = Path.of(basePath, "r32-root");
		Path excludedDir = extraRoot.resolve("excluded");
		Path hit = excludedDir.resolve("pages/r32/only-here.ts");
		Files.createDirectories(hit.getParent());
		Files.writeString(hit, "export const only = 1;\n");
		VirtualFile extraVf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(extraRoot);
		try {
			VirtualFile excludedVf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(excludedDir);
			Assert.assertNotNull("额外 content root 应进入 VFS", extraVf);
			Assert.assertNotNull("exclude 目录应进入 VFS", excludedVf);
			final VirtualFile contentRoot = extraVf;
			WriteAction.runAndWait(() -> {
				com.intellij.testFramework.PsiTestUtil.addContentRoot(getModule(), contentRoot);
				com.intellij.testFramework.PsiTestUtil.addExcludedRoot(getModule(), excludedVf);
			});

			filter.manualRebuild();
			filter.whenCacheReady().get(10, TimeUnit.SECONDS);

			AwesomeLinkFilter.DiskSearchResult result =
					filter.searchProjectDiskForSuffix("pages/r32/only-here.ts");
			Assert.assertTrue(
					"exclude root 下的唯一匹配不得命中，paths=" + result.paths()
							+ " status=" + result.status(),
					result.paths().isEmpty()
			);
		} finally {
			if (extraVf != null) {
				VirtualFile toRemove = extraVf;
				WriteAction.runAndWait(() ->
						com.intellij.testFramework.PsiTestUtil.removeContentEntry(getModule(), toRemove));
			}
			Files.deleteIfExists(hit);
		}
	}

	/**
	 * 非搜索根子目录 listFiles 失败只跳过该子树；已有唯一命中且其余根走完仍可上链。
	 * 搜索根本身列举失败仍保持失败语义。
	 */
	public void testUnreadableSiblingDoesNotPoisonUniqueDiskHit() throws Exception {
		filter.whenCacheReady().get(10, TimeUnit.SECONDS);
		String basePath = getProject().getBasePath();
		Assert.assertNotNull("Test project base path should exist", basePath);
		Path hit = Path.of(basePath, "r10-keep/pages/r10/hit.ts");
		Path poisonNested = Path.of(basePath, "r10-poison/nested");
		Files.createDirectories(hit.getParent());
		Files.createDirectories(poisonNested);
		Files.writeString(hit, "export const hit = 1;\n");
		File rootDir = new File(basePath);
		try {
			filter.forceNullDirectoryListing = dir -> "r10-poison".equals(dir.getName());
			AwesomeLinkFilter.DiskSearchResult sibling =
					filter.searchProjectDiskForSuffix("pages/r10/hit.ts");
			Assert.assertEquals(
					"不可读兄弟子树不得把整次搜索标成 WALK_FAILED",
					AwesomeLinkFilter.DiskSearchStatus.EXHAUSTED,
					sibling.status()
			);
			Assert.assertEquals("应只命中可读子树里的唯一文件", 1, sibling.paths().size());
			Assert.assertTrue("唯一命中应可上链", sibling.canLink());
			Assert.assertTrue(
					sibling.paths().get(0).replace('\\', '/').endsWith("r10-keep/pages/r10/hit.ts")
			);
			Assert.assertFalse(
					"闭合唯一命中应能生成超链接",
					filter.extractFileLinksFromLine(" .../pages/r10/hit.ts | 2", 0).isEmpty()
			);

			filter.forceNullDirectoryListing = dir ->
					dir.getAbsolutePath().equals(rootDir.getAbsolutePath());
			AwesomeLinkFilter.DiskSearchResult rootFail =
					filter.searchProjectDiskForSuffix("pages/r10/root-fail.ts");
			Assert.assertEquals(
					"搜索根本身列举失败仍须是失败语义",
					AwesomeLinkFilter.DiskSearchStatus.WALK_FAILED,
					rootFail.status()
			);
		} finally {
			filter.forceNullDirectoryListing = null;
			Files.deleteIfExists(hit);
		}
	}

	public void testExplicitSymlinkContentRootAllowsDiskFallback() throws Exception {
		Path base = Path.of(getProject().getBasePath());
		Path external = Files.createTempDirectory("linked-content");
		Path link = base.resolve("linked-module");
		Path local = base.resolve("regular-src/Local.ts");
		Path target = external.resolve("linked-src/Target.ts");
		try {
			Files.createSymbolicLink(link, external);
			VirtualFile root = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(link);
			assertNotNull(root);
			WriteAction.runAndWait(() -> com.intellij.testFramework.PsiTestUtil.addContentRoot(getModule(), root));
			try {
				filter.scheduleReloadAsync("linked root", null, true).get(10, TimeUnit.SECONDS);
				Files.createDirectories(local.getParent());
				Files.createDirectories(target.getParent());
				Files.writeString(local, "local");
				Files.writeString(target, "linked");
				assertTrue("显式链接根不应影响普通根", filter.searchProjectDiskForSuffix("regular-src/Local.ts").canLink());
				assertTrue("显式配置的链接根应参与查找", filter.searchProjectDiskForSuffix("linked-src/Target.ts").canLink());
			} finally {
				WriteAction.runAndWait(() -> com.intellij.testFramework.PsiTestUtil.removeContentEntry(getModule(), root));
			}
		} finally {
			Files.deleteIfExists(link);
			deleteDiskFixtureFile(local);
			Files.deleteIfExists(target);
			Files.deleteIfExists(target.getParent());
			Files.deleteIfExists(external);
		}
	}

	/**
	 * 磁盘 walk 不得跟随目录 symlink 走出搜索根。
	 */
	public void testDiskSearchDoesNotFollowDirectorySymlinkOutsideRoots() throws Exception {
		filter.whenCacheReady().get(10, TimeUnit.SECONDS);
		String basePath = getProject().getBasePath();
		Assert.assertNotNull("Test project base path should exist", basePath);
		Path external = Files.createTempDirectory("r09-external");
		Path leak = external.resolve("pages").resolve("leak.ts");
		Files.createDirectories(leak.getParent());
		Files.writeString(leak, "export const leak = 1;\n");
		Path link = Path.of(basePath, "r09-link");
		Files.createDirectories(link.getParent());
		Files.deleteIfExists(link);
		Files.createSymbolicLink(link, external.toAbsolutePath());
		try {
			Assert.assertTrue("直接拼接也不能经目录链接跳到根外",
					filter.searchProjectDiskForSuffix("r09-link/pages/leak.ts").paths().isEmpty());
			AwesomeLinkFilter.DiskSearchResult result =
					filter.searchProjectDiskForSuffix("pages/leak.ts");
			Path externalReal = external.toRealPath();
			for (String path : result.paths()) {
				Path real = Path.of(path).toRealPath();
				Assert.assertFalse(
						"不得命中项目外路径 " + real,
						real.startsWith(externalReal)
				);
				String normalized = path.replace('\\', '/');
				boolean underRoot = false;
				for (File root : filter.collectDiskSearchRoots()) {
					String prefix = root.getAbsolutePath().replace('\\', '/');
					if (normalized.equals(prefix) || normalized.startsWith(prefix + "/")) {
						underRoot = true;
						break;
					}
				}
				Assert.assertTrue(path + " 必须落在 collectDiskSearchRoots 下", underRoot);
			}
			Assert.assertFalse(
					"跟随 symlink 的项目外 leak 不得进入命中",
					result.paths().stream().anyMatch(p -> {
						try {
							return Path.of(p).toRealPath().equals(leak.toRealPath());
						} catch (Exception e) {
							return false;
						}
					})
			);
		} finally {
			Files.deleteIfExists(link);
			Files.deleteIfExists(leak);
			Files.deleteIfExists(leak.getParent());
			Files.deleteIfExists(external);
		}
	}

	/**
	 * Ignore 过滤闭合多命中后只剩 1 个：与 fileCache 不收录 ignore 文件对齐，允许单链。
	 * K 仍按未过滤的 EXHAUSTED_MANY 存储。
	 */
	public void testIgnoreFilterOnExhaustedPairStillSingleLinks() throws Exception {
		filter.whenCacheReady().get(10, TimeUnit.SECONDS);
		String basePath = getProject().getBasePath();
		Assert.assertNotNull("Test project base path should exist", basePath);
		Path keep = Path.of(basePath, "keep/pages/ignore-pair/x.ts");
		Path drop = Path.of(basePath, "drop/pages/ignore-pair/x.ts");
		Files.createDirectories(keep.getParent());
		Files.createDirectories(drop.getParent());
		Files.writeString(keep, "export const keep = 1;\n");
		Files.writeString(drop, "export const drop = 1;\n");
		awesome.console.config.AwesomeConsoleStorage storage = awesome.console.config.AwesomeConsoleStorage.getInstance();
		boolean originalUse = storage.useIgnorePattern;
		String originalPattern = storage.getIgnorePatternText();
		try {
			AwesomeLinkFilter.DiskSearchResult closed = filter.searchProjectDiskForSuffix("pages/ignore-pair/x.ts");
			Assert.assertTrue(closed.complete());
			Assert.assertTrue(closed.paths().size() >= 2);

			storage.useIgnorePattern = true;
			storage.setIgnorePatternText("drop/pages/ignore-pair");
			List<Filter.ResultItem> links = filter.extractFileLinksFromLine(" .../pages/ignore-pair/x.ts | 2", 0);
			assertSingleHyperlinkEndsWith(links, "keep/pages/ignore-pair/x.ts");

			AwesomeLinkFilter.DiskSearchResult memo = filter.peekTruncatedPathDiskCache("pages/ignore-pair/x.ts");
			Assert.assertNotNull(memo);
			Assert.assertTrue("Memo must keep the unfiltered exhausted set", memo.paths().size() >= 2);
		} finally {
			storage.useIgnorePattern = originalUse;
			storage.setIgnorePatternText(originalPattern);
			Files.deleteIfExists(keep);
			Files.deleteIfExists(drop);
		}
	}

	/**
	 * git --stat 截断的 index.tsx：项目里有大量同名文件时，必须按路径后缀唯一命中，
	 * 不能退化成 Choose Target File（按文件名列出全部 index.tsx）。
	 */
	public void testGitDiffStatTruncatedIndexTsxResolvesUniquelyAmongHomonyms() throws Exception {
		String[] decoyDirs = {
				"src/pages/tce/cluster/framework",
				"src/pages/tce/cluster/framework/cluster-detail/basic",
				"src/pages/tce/cluster/framework/cluster-detail",
				"src/pages/tce/cluster",
				"src/pages/tce/components/CvmSelectModule/CvmSelect",
				"src/pages/tce/components/CvmSelectModule",
				"src/pages/tce/components/CvmSelectModule/CvmSelectModal",
				"src/pages/tce/commonCluster",
				"src/pages/tce/standardCluster/create",
				"src/pages/tce/standardCluster/create/components/TMStepper",
				"src/pages/tce/standardCluster/create/containers/nodeDeploy"
		};
		for (String dir : decoyDirs) {
			myFixture.addFileToProject(dir + "/index.tsx", "export default function Decoy() { return null; }\n");
		}
		// 超过默认 resultLimit(100) 的同名诱饵，且先于目标文件写入缓存
		int extraDecoys = awesome.console.config.AwesomeConsoleDefaults.DEFAULT_RESULT_LIMIT;
		for (int i = 0; i < extraDecoys; i++) {
			myFixture.addFileToProject(
					"src/pages/tce/decoy/" + i + "/index.tsx",
					"export default function D" + i + "() { return null; }\n"
			);
		}
		String targetRel = "src/pages/tce/yarn/CapacitySchedulerV2/ResourceQueue/components/EditQueueDrawer/index.tsx";
		myFixture.addFileToProject(targetRel, "export default function EditQueueDrawer() { return null; }\n");
		filter.manualRebuild();
		waitForReloadsToQuiesce(500, 5000);

		String truncated = ".../CapacitySchedulerV2/ResourceQueue/components/EditQueueDrawer/index.tsx";
		List<VirtualFile> resolved = filter.resolveCachedFilesForPath(truncated);
		Assert.assertEquals(
				"Truncated git --stat index.tsx should unique-match, not all homonyms",
				1,
				resolved.size()
		);
		String resolvedPath = resolved.get(0).getPath().replace('\\', '/');
		Assert.assertTrue(
				"Unique match should be EditQueueDrawer/index.tsx, got: " + resolvedPath,
				resolvedPath.endsWith("CapacitySchedulerV2/ResourceQueue/components/EditQueueDrawer/index.tsx")
		);

		List<Filter.ResultItem> links = filter.extractFileLinksFromLine(
				" " + truncated + " | 5 +-",
				0
		);
		assertSingleHyperlinkEndsWith(
				links,
				"CapacitySchedulerV2/ResourceQueue/components/EditQueueDrawer/index.tsx"
		);
	}


	/**
	 * 测试Windows命令行Shell（CMD和PowerShell）
	 */
	public void testWindowsCommandLineShell() {
		// TODO support paths with spaces in the current working directory of Windows CMD and PowerShell

		System.out.println("Windows CMD console:");
		assertPathDetection("C:\\Windows\\Temp>", "C:\\Windows\\Temp");
		assertPathDetection("C:\\Windows\\Temp>echo hello", "C:\\Windows\\Temp");
		// 命令提示符后的独立 .. 是命令参数，不应该被识别为路径
		assertPathDetection("C:\\Windows\\Temp>..", "C:\\Windows\\Temp");
		assertPathDetection("C:\\Windows\\Temp> ..", "C:\\Windows\\Temp");
		assertPathDetection("C:\\Windows\\Temp>./build.gradle", "C:\\Windows\\Temp", "./build.gradle");
		assertPathDetection("C:\\Windows\\Temp>../intellij-awesome-console", "C:\\Windows\\Temp", "../intellij-awesome-console");
		// assertPathDetection("C:\\Program Files (x86)\\Windows NT>powershell", "C:\\Program Files (x86)\\Windows NT");

		System.out.println("Windows PowerShell console:");
		assertPathDetection("PS C:\\Windows\\Temp> ", "C:\\Windows\\Temp");
		assertPathDetection("PS C:\\Windows\\Temp> echo hello", "C:\\Windows\\Temp");
		// 命令提示符后的独立 .. 是命令参数，不应该被识别为路径
		assertPathDetection("PS C:\\Windows\\Temp> ..", "C:\\Windows\\Temp");
		assertPathDetection("PS C:\\Windows\\Temp> ./build.gradle", "C:\\Windows\\Temp", "./build.gradle");
		assertPathDetection("PS C:\\Windows\\Temp> ../intellij-awesome-console", "C:\\Windows\\Temp", "../intellij-awesome-console");
		// assertPathDetection("PS C:\\Program Files (x86)\\Windows NT> echo hello", "C:\\Program Files (x86)\\Windows NT");
	}


	/**
	 * 测试Java类名格式（包括Scala类名）
	 */
	public void testJavaClass() {
		assertSimplePathDetection("regular class name [%s]", "awesome.console.IntegrationTest:40", 40);
		assertSimplePathDetection("scala class name [%s]", "awesome.console.IntegrationTest$:4", 4);

		assertSimplePathDetection("class file: ", "build/classes/java/main/awesome/console/AwesomeLinkFilter.class:85:50", 85, 50);
	}


	/**
	 * 测试Rust模块路径格式
	 */
	public void testRustModulePathWithFile() {
		// Rust module path with file path and line/column numbers
		assertPathDetection(
			"error in game_components::tools::selection: crates/2_game_logic/game_components/src/tools/selection/mod.rs:137:5",
			"crates/2_game_logic/game_components/src/tools/selection/mod.rs:137:5",
			137, 5
		);
		
		// Rust module path with only file path and line number
		assertPathDetection(
			"at game_components::tools::selection: crates/2_game_logic/game_components/src/tools/selection/mod.rs:137",
			"crates/2_game_logic/game_components/src/tools/selection/mod.rs:137",
			137
		);
		
		// Rust module path without line numbers
		assertPathDetection(
			"module game_components::tools::selection found in crates/2_game_logic/game_components/src/tools/selection/mod.rs",
			"crates/2_game_logic/game_components/src/tools/selection/mod.rs"
		);
		
		// Different Rust module patterns
		assertPathDetection(
			"panic at my_crate::utils::helper: src/utils/helper.rs:42:10",
			"src/utils/helper.rs:42:10",
			42, 10
		);
		
		assertPathDetection(
			"thread 'main' panicked at serde_json::from_str: /home/user/.cargo/registry/src/github.com-1ecc6299db9ec823/serde_json-1.0.132/src/de.rs:1234:56",
			"/home/user/.cargo/registry/src/github.com-1ecc6299db9ec823/serde_json-1.0.132/src/de.rs:1234:56",
			1234, 56
		);
		
		// Test specific WARN format from the image
		assertPathDetection(
			"WARN game_components::tools::selection: crates/2_game_logic/game_components/src/tools/selection/mod.rs:137: Co",
			"crates/2_game_logic/game_components/src/tools/selection/mod.rs:137",
			137
		);
		
		// Test WARN format with complete line:column pattern
		assertPathDetection(
			"WARN game_components::tools::selection: crates/2_game_logic/game_components/src/tools/selection/mod.rs:137:15",
			"crates/2_game_logic/game_components/src/tools/selection/mod.rs:137:15",
			137, 15
		);
		
		// Test other common Rust warning patterns
		assertPathDetection(
			"WARNING my_crate::module: src/file.rs:42:10",
			"src/file.rs:42:10",
			42, 10
		);
	}

	/**
	 * 测试带分支信息的终端提示符路径
	 */
	public void testStyledPathWithBranch() {
		System.out.println("Styled terminal path with branch info:");
		
		// Test path from terminal prompt with branch info (like in the image)
		assertPathDetection(
			"~/Work/infra/energy-cloud ⚡ bugfix/mq-forward ±",
			"~/Work/infra/energy-cloud"
		);
		
		// Test similar patterns with different special characters
		assertPathDetection(
			"~/Work/infra/energy-cloud ⚡ main ±",
			"~/Work/infra/energy-cloud"
		);
		
		// Test with absolute path
		assertPathDetection(
			"/home/user/Work/infra/energy-cloud ⚡ bugfix/mq-forward ±",
			"/home/user/Work/infra/energy-cloud"
		);
		
		// Test Windows style path with branch info
		assertPathDetection(
			"C:\\Work\\infra\\energy-cloud ⚡ bugfix/mq-forward ±",
			"C:\\Work\\infra\\energy-cloud"
		);
		
		// Test path with other common terminal prompt symbols
		assertPathDetection(
			"~/Work/infra/energy-cloud (bugfix/mq-forward)",
			"~/Work/infra/energy-cloud"
		);
		
		// Test path with git status symbols
		assertPathDetection(
			"~/Work/infra/energy-cloud [bugfix/mq-forward *]",
			"~/Work/infra/energy-cloud"
		);
	}

	/**
	 * 测试C++编译器错误格式
	 */
	public void testCppCompilerError() {
		System.out.println("C++ compiler error format:");
		
		// Test typical C++ compiler error format with line and column
		assertPathDetection(
			"path/to/project/MyClass.hpp:140:50: error: redeclaration of 'bool MyClass::foobar'",
			"path/to/project/MyClass.hpp:140:50",
			140, 50
		);
		
		// Test with absolute path
		assertPathDetection(
			"/home/user/project/MyClass.hpp:140:50: error: redeclaration of 'bool MyClass::foobar'",
			"/home/user/project/MyClass.hpp:140:50",
			140, 50
		);
		
		// Test Windows style path
		assertPathDetection(
			"C:\\project\\MyClass.hpp:140:50: error: redeclaration of 'bool MyClass::foobar'",
			"C:\\project\\MyClass.hpp:140:50",
			140, 50
		);
		
		// Test with only line number
		assertPathDetection(
			"path/to/project/MyClass.cpp:140: error: expected ';' before '}'",
			"path/to/project/MyClass.cpp:140",
			140
		);
		
		// Test GCC/Clang warning format
		assertPathDetection(
			"src/main.cpp:25:10: warning: unused variable 'x' [-Wunused-variable]",
			"src/main.cpp:25:10",
			25, 10
		);
		
		// Test MSVC error format
		assertPathDetection(
			"C:\\Users\\dev\\project\\main.cpp(42): error C2065: 'undeclared': undeclared identifier",
			"C:\\Users\\dev\\project\\main.cpp(42)",
			42
		);
	}

	/**
	 * 测试带花括号参数的路径（API路径模板）
	 */
	public void testPathWithCurlyBracesParameters() {
		System.out.println("Path with curly braces parameters (API path templates):");
		
		// Test API path template with path parameters
		assertPathDetection(
			"internal_api/paths/endpoint1_{pathParameter1}_{pathParameter2}_create.yaml",
			"internal_api/paths/endpoint1_{pathParameter1}_{pathParameter2}_create.yaml"
		);
		
		// Test with line number
		assertPathDetection(
			"internal_api/paths/endpoint1_{pathParameter1}_{pathParameter2}_create.yaml:10",
			"internal_api/paths/endpoint1_{pathParameter1}_{pathParameter2}_create.yaml:10",
			10
		);
		
		// Test with line and column numbers
		assertPathDetection(
			"internal_api/paths/endpoint1_{pathParameter1}_{pathParameter2}_create.yaml:10:5",
			"internal_api/paths/endpoint1_{pathParameter1}_{pathParameter2}_create.yaml:10:5",
			10, 5
		);
		
		// Test with absolute path
		assertPathDetection(
			"/home/user/project/internal_api/paths/endpoint1_{pathParameter1}_{pathParameter2}_create.yaml",
			"/home/user/project/internal_api/paths/endpoint1_{pathParameter1}_{pathParameter2}_create.yaml"
		);
		
		// Test Windows style absolute path
		assertPathDetection(
			"C:\\project\\internal_api\\paths\\endpoint1_{pathParameter1}_{pathParameter2}_create.yaml",
			"C:\\project\\internal_api\\paths\\endpoint1_{pathParameter1}_{pathParameter2}_create.yaml"
		);
		
		// Test with error message context
		assertPathDetection(
			"Error in file internal_api/paths/endpoint1_{pathParameter1}_{pathParameter2}_create.yaml:25: Invalid syntax",
			"internal_api/paths/endpoint1_{pathParameter1}_{pathParameter2}_create.yaml:25",
			25
		);
		
		// Test similar patterns with different parameter names
		assertPathDetection(
			"api/v1/users_{userId}_posts_{postId}_get.yaml:15:20",
			"api/v1/users_{userId}_posts_{postId}_get.yaml:15:20",
			15, 20
		);
		
		// Test with single parameter
		assertPathDetection(
			"api/endpoints/resource_{id}_update.yaml",
			"api/endpoints/resource_{id}_update.yaml"
		);
	}

	/**
	 * 测试带ANSI颜色代码的Shell提示符（oh-my-posh风格）
	 */
	public void testShellPromptWithAnsiColors() {
		System.out.println("Shell prompt with ANSI color codes and backgrounds (oh-my-posh style):");
		
		// Note: In real terminal output, ANSI escape sequences are typically stripped by the terminal
		// or IDE console before text is processed. These tests simulate the cleaned output.
		// These tests focus on paths that appear in modern shell prompts (oh-my-posh, starship, etc.)
		
		// Test simple directory name in prompt (like oh-my-posh)
		assertPathDetection(
			"jan > oh-my-posh main hello world!",
			"oh-my-posh"
		);
		
		// Test with path containing directory separators
		assertPathDetection(
			"user ~/projects/my-app main $ ls",
			"~/projects/my-app"
		);
		
		// Test with absolute Unix path in standard bash prompt (without user@host to avoid URL pattern)
		assertPathDetection(
			"/home/user/projects/my-app $ ls",
			"/home/user/projects/my-app"
		);
		
		// Test with Windows PowerShell path
		assertPathDetection(
			"PS C:\\Users\\jan\\projects>",
			"C:\\Users\\jan\\projects"
		);
		
		// Test with file path after prompt
		assertPathDetection(
			"~/projects $ cat src/main.java:42",
			"~/projects",
			"src/main.java:42"
		);
		
		// Test with file path with line and column
		assertPathDetection(
			"~/project $ vim src/test.py:15:10",
			"~/project",
			"src/test.py:15:10"
		);
		
		// Test with spaces between prompt elements
		assertPathDetection(
			"jan ~/work/project main $ ls",
			"~/work/project"
		);
		
		// Test with absolute path
		assertPathDetection(
			"user /home/user/projects/awesome-console main $ ls",
			"/home/user/projects/awesome-console"
		);
		
		// Test with error log path
		assertPathDetection(
			"user /var/log/app $ tail error.log:100",
			"/var/log/app",
			"error.log:100"
		);
		
		// Test with directory and command
		assertPathDetection(
			"jan oh-my-posh main $ hello world! in zsh at 13:50:27",
			"oh-my-posh"
		);
		
		// Test with Git branch in parentheses
		assertPathDetection(
			"~/projects/my-app (main)$ ls",
			"~/projects/my-app"
		);
		
		// Test with Git branch in brackets
		assertPathDetection(
			"~/projects/my-app [main]$ ls",
			"~/projects/my-app"
		);
		
		// Test Windows path with branch info
		assertPathDetection(
			"C:\\Work\\infra\\energy-cloud (main)>",
			"C:\\Work\\infra\\energy-cloud"
		);
		
		// Test with multiple paths in one line
		assertPathDetection(
			"~/src/project $ cp file1.txt file2.txt",
			"~/src/project",
			"file1.txt",
			"file2.txt"
		);
		
		// Test with relative path in prompt
		assertPathDetection(
			"./build/output $ ls",
			"./build/output"
		);
	}

	/**
	 * 辅助方法：测试file:协议的文件路径检测
	 * 
	 * 该方法用于测试带有file:协议前缀的文件路径检测功能。
	 * 它会遍历所有可能的file协议格式（如file:、file://、file:///等），
	 * 将模板字符串中的{file:}占位符替换为实际的协议前缀，
	 * 然后调用assertPathDetection方法验证路径是否被正确检测。
	 * 
	 * 使用场景：
	 * - 测试file:///home/user/file.txt格式的路径
	 * - 测试file:/C:/Windows/file.txt格式的路径
	 * - 验证不同file协议格式的兼容性
	 * 
	 * @param line 待测试的文本行，可以包含{file:}占位符
	 * @param expected 期望检测到的路径数组，可以包含{file:}占位符
	 */
	private void assertFilePathDetection(@NotNull final String line, @NotNull final String... expected) {
		// 遍历所有可能的file协议格式（file:, file://, file:///等）
		for (final String protocol : getFileProtocols(line)) {
			// 将期望路径数组中的{file:}占位符替换为实际的协议前缀，并转换为新数组
			// 例如："{file:}/home/user" -> "file:///home/user"
			final String[] expected2 = Stream.of(expected).map(s -> parseTemplate(s, protocol)).toArray(String[]::new);
			// 将测试行中的{file:}占位符替换为实际协议，然后调用基础断言方法验证
			assertPathDetection(parseTemplate(line, protocol), expected2);
		}
	}

	/**
	 * 辅助方法：简单路径检测（不带行列号）
	 * 
	 * 该方法是assertSimplePathDetection的简化版本，用于测试不需要验证行号和列号的路径检测场景。
	 * 它会自动将行号和列号设置为-1（表示不验证），然后调用完整版本的方法。
	 * 
	 * 使用场景：
	 * - 测试简单的文件路径："src/main.java"
	 * - 测试目录路径："C:\\Windows\\Temp"
	 * - 测试不包含行号信息的路径
	 * 
	 * @param desc 描述性文本，可以包含%s占位符用于插入expected值
	 * @param expected 期望检测到的路径字符串
	 */
	private void assertSimplePathDetection(@NotNull final String desc, @NotNull final String expected) {
		// 调用完整版本的方法，将行号和列号都设置为-1（表示不验证行列号）
		assertSimplePathDetection(desc, expected, -1, -1);
	}

	/**
	 * 辅助方法：简单路径检测（带行号）
	 * 
	 * 该方法用于测试带有行号但不带列号的路径检测场景。
	 * 它会自动将列号设置为-1（表示不验证），然后调用完整版本的方法。
	 * 
	 * 使用场景：
	 * - 测试带行号的路径："src/main.java:42"
	 * - 测试编译器错误信息："error in file.cpp:150"
	 * - 验证行号解析功能
	 * 
	 * @param desc 描述性文本，可以包含%s占位符用于插入expected值
	 * @param expected 期望检测到的路径字符串（包含行号）
	 * @param expectedRow 期望解析出的行号
	 */
	private void assertSimplePathDetection(@NotNull final String desc, @NotNull final String expected, final int expectedRow) {
		// 调用完整版本的方法，将列号设置为-1（表示不验证列号）
		assertSimplePathDetection(desc, expected, expectedRow, -1);
	}

	/**
	 * 辅助方法：简单路径检测（带行号和列号）
	 * 
	 * 该方法是assertSimplePathDetection系列的完整版本，用于测试带有行号和列号的路径检测场景。
	 * 它会根据desc是否包含%s占位符来构造完整的测试行，然后调用assertPathDetection方法进行验证。
	 * 
	 * 工作流程：
	 * 1. 如果desc包含%s，则用expected替换%s
	 * 2. 否则，将expected追加到desc后面
	 * 3. 调用assertPathDetection验证路径、行号和列号
	 * 
	 * 使用场景：
	 * - 测试完整的位置信息："src/main.java:42:10"
	 * - 测试IDE错误提示格式："file.ts(29,50)"
	 * - 验证行号和列号的同时解析
	 * 
	 * @param desc 描述性文本，可以包含%s占位符用于插入expected值
	 * @param expected 期望检测到的路径字符串（包含行号和列号）
	 * @param expectedRow 期望解析出的行号，-1表示不验证
	 * @param expectedCol 期望解析出的列号，-1表示不验证
	 */
	private void assertSimplePathDetection(@NotNull final String desc, @NotNull final String expected, final int expectedRow, final int expectedCol) {
		// 构造完整的测试行：如果desc包含%s占位符，则替换；否则直接拼接
		// 例如："Path: %s" + "file.txt" -> "Path: file.txt"
		// 或者："Path: " + "file.txt" -> "Path: file.txt"
		final String line = desc.contains("%s") ? desc.replace("%s", expected) : desc + expected;
		// 调用基础的路径检测断言方法，验证路径、行号和列号
		assertPathDetection(line, expected, expectedRow, expectedCol);
	}

	/**
	 * 辅助方法：断言路径检测无匹配
	 * 
	 * 该方法用于验证给定的文本行不应该被识别为文件路径。
	 * 这在测试忽略模式、过滤规则或边界情况时非常有用。
	 * 
	 * 工作流程：
	 * 1. 遍历所有待测试的文本行
	 * 2. 对每一行调用filter.detectPaths()进行路径检测
	 * 3. 断言检测结果为空列表
	 * 4. 如果检测到任何路径，测试失败
	 * 
	 * 使用场景：
	 * - 测试忽略模式：验证"dev"、"test"等命令参数不被识别为文件
	 * - 测试相对路径符号：验证"./"、"../"被正确忽略
	 * - 测试特殊目录：验证"node_modules/"被正确忽略
	 * - 验证过滤规则的有效性
	 * 
	 * @param desc 描述性文本前缀，用于日志输出
	 * @param lines 待测试的文本行数组，每一行都应该不被识别为路径
	 */
	private void assertPathNoMatches(@NotNull final String desc, @NotNull final String... lines) {
		// 遍历所有待测试的文本行
		for (final String line : lines) {
			// 打印描述信息和测试行，便于调试和查看测试输出
			System.out.println(desc + line);
			// 调用过滤器的detectPaths方法检测路径，然后提取所有匹配的路径字符串
			// 使用Stream API将FileLinkMatch对象列表转换为路径字符串列表
			List<String> results = filter.detectPaths(line).stream().map(it -> it.match).collect(Collectors.toList());
		    // 断言检测结果为空列表，即没有检测到任何路径
		    assertSameElements(results, Collections.emptyList());
		}
	}

	/**
	 * 断言给定的文本中没有检测到 URL 链接
	 * @param desc 描述信息
	 * @param line 待测试的文本行
	 */
	private void assertUrlNoMatches(@NotNull final String desc, @NotNull final String line) {
		System.out.println(desc + line);
List<URLLinkMatch> matches = filter.detectURLs(line);
		List<String> results = matches.stream().map(it -> it.match).toList();
		Assert.assertTrue("Expected no URL matches in: " + line, results.isEmpty());
	}

	/**
	 * 辅助方法：断言URL检测无匹配
	 * 
	 * 该方法用于验证给定的文本行不应该被识别为URL链接。
	 * 与assertPathNoMatches类似，但专门用于URL检测场景。
	 * 
	 * 工作流程：
	 * 1. 遍历所有待测试的文本行
	 * 2. 对每一行调用filter.detectURLs()进行URL检测
	 * 3. 断言检测结果为空列表
	 * 4. 如果检测到任何URL，测试失败
	 * 
	 * 使用场景：
	 * - 测试非URL文本：验证普通文本不被误识别为URL
	 * - 测试边界情况：验证"~~~~"等特殊字符串不被识别为URL
	 * - 验证URL过滤规则的有效性
	 * - 测试忽略模式对URL的影响
	 * 
	 * @param desc 描述性文本前缀，用于日志输出
	 * @param lines 待测试的文本行数组，每一行都应该不被识别为URL
	 */
	private void assertUrlNoMatches(@NotNull final String desc, @NotNull final String... lines) {
		// 遍历所有待测试的文本行
		for (final String line : lines) {
			// 打印描述信息和测试行，便于调试和查看测试输出
			System.out.println(desc + line);
			// 调用过滤器的detectURLs方法检测URL，然后提取所有匹配的URL字符串
			// 使用Stream API将URLLinkMatch对象列表转换为URL字符串列表
			List<String> results = filter.detectURLs(line).stream().map(it -> it.match).collect(Collectors.toList());
		    // 断言检测结果为空列表，即没有检测到任何URL
		    assertSameElements(results, Collections.emptyList());
		}
	}

	/**
	 * 辅助方法：断言路径检测结果
	 * 
	 * 这是路径检测测试的核心方法，用于验证给定文本行中是否能正确检测到期望的文件路径。
	 * 该方法不仅验证路径是否被检测到，还会返回匹配的结果供后续验证（如行号、列号）。
	 * 
	 * 工作流程：
	 * 1. 打印待测试的文本行（用于调试）
	 * 2. 调用filter.detectPaths()检测文本中的所有路径
	 * 3. 断言至少检测到一个路径（结果不为空）
	 * 4. 将期望的路径数组转换为Set集合
	 * 5. 验证检测结果中包含所有期望的路径
	 * 6. 过滤并返回匹配期望路径的FileLinkMatch对象列表
	 * 
	 * 使用场景：
	 * - 测试单个路径检测："Error in src/main.java"
	 * - 测试多个路径检测："Copy file1.txt to file2.txt"
	 * - 作为其他断言方法的基础（如带行号、列号的验证）
	 * - 验证路径检测的准确性和完整性
	 * 
	 * @param line 待测试的文本行，可能包含一个或多个文件路径
	 * @param expected 期望检测到的路径数组，支持多个路径
	 * @return 匹配期望路径的FileLinkMatch列表，可用于后续验证行号、列号等信息
	 */
	private List<FileLinkMatch> assertPathDetection(@NotNull final String line, @NotNull final String... expected) {
		// 打印待测试的文本行，便于调试和查看测试输出
		System.out.println(line);

		// 调用过滤器的detectPaths方法检测文本行中的所有文件路径
		// 注意：这里只检测路径模式，不检查文件是否实际存在
		List<FileLinkMatch> results = filter.detectPaths(line);

// 断言检测结果不为空，即至少检测到一个路径
		// 如果为空，测试失败并显示错误消息
		Assert.assertFalse("No matches in line \"" + line + "\"", results.isEmpty());

		// 将期望的路径数组转换为Set集合，便于后续的包含关系检查
		// 使用Set可以自动去重，并提高查找效率
		Set<String> expectedSet = Stream.of(expected).collect(Collectors.toSet());
		// 断言检测结果中包含所有期望的路径
		// 将FileLinkMatch对象列表转换为路径字符串列表，然后验证是否包含expectedSet中的所有元素
		assertContainsElements(results.stream().map(it -> it.match).collect(Collectors.toList()), expectedSet);

		// 过滤并返回匹配期望路径的FileLinkMatch对象列表
		// 这些对象可用于后续验证行号、列号等详细信息
		return results.stream().filter(i -> expectedSet.contains(i.match)).collect(Collectors.toList());
	}

	/**
	 * 辅助方法：断言路径检测结果（带行号）
	 * 
	 * 该方法是assertPathDetection的重载版本，专门用于验证带有行号的路径检测。
	 * 它会自动将列号设置为-1（表示不验证列号），然后调用完整版本的方法。
	 * 
	 * 使用场景：
	 * - 测试编译器错误："error in file.cpp:150"
	 * - 测试堆栈跟踪："at MyClass.java:42"
	 * - 测试日志输出："Error in script.py:100"
	 * - 验证行号解析的准确性
	 * 
	 * @param line 待测试的文本行
	 * @param expected 期望检测到的路径字符串
	 * @param expectedRow 期望解析出的行号
	 */
	private void assertPathDetection(@NotNull final String line, @NotNull final String expected, final int expectedRow) {
		// 调用完整版本的方法，将列号设置为-1（表示不验证列号）
		assertPathDetection(line, expected, expectedRow, -1);
	}

	/**
	 * 辅助方法：断言路径检测结果（带行号和列号）
	 * 
	 * 该方法是assertPathDetection的完整版本，用于验证路径检测以及行号、列号的解析。
	 * 它首先调用基础的assertPathDetection方法获取匹配结果，然后验证行号和列号是否正确。
	 * 
	 * 工作流程：
	 * 1. 调用assertPathDetection(line, expected)获取匹配的FileLinkMatch对象
	 * 2. 取第一个匹配结果（假设只有一个期望路径）
	 * 3. 如果expectedRow >= 0，验证解析出的行号是否匹配
	 * 4. 如果expectedCol >= 0，验证解析出的列号是否匹配
	 * 5. 如果行号或列号不匹配，测试失败并显示错误信息
	 * 
	 * 使用场景：
	 * - 测试完整位置信息："src/main.java:42:10"
	 * - 测试TypeScript格式："service.ts(29,50)"
	 * - 测试Maven格式："run.java:[245,15]"
	 * - 验证行号和列号解析的准确性
	 * 
	 * 注意：
	 * - expectedRow或expectedCol为-1时表示不验证该值
	 * - 该方法假设只有一个期望路径，如果有多个路径请使用基础版本
	 * 
	 * @param line 待测试的文本行
	 * @param expected 期望检测到的路径字符串
	 * @param expectedRow 期望解析出的行号，-1表示不验证
	 * @param expectedCol 期望解析出的列号，-1表示不验证
	 */
	private void assertPathDetection(@NotNull final String line, @NotNull final String expected, final int expectedRow, final int expectedCol) {
		// 调用基础的assertPathDetection方法获取匹配结果列表，然后取第一个元素
		// 假设只有一个期望路径，所以直接取索引0的元素
		FileLinkMatch info = assertPathDetection(line, expected).get(0);

		// 如果期望行号大于等于0（-1表示不验证），则验证解析出的行号是否匹配
		if (expectedRow >= 0) {
// 断言FileLinkMatch对象中的linkedRow字段与期望行号相等
			// 如果不相等，测试失败并显示错误消息
			Assert.assertEquals("Expected to capture row number", expectedRow, info.linkedRow);
		}

		// 如果期望列号大于等于0（-1表示不验证），则验证解析出的列号是否匹配
		if (expectedCol >= 0) {
// 断言FileLinkMatch对象中的linkedCol字段与期望列号相等
			// 如果不相等，测试失败并显示错误消息
			Assert.assertEquals("Expected to capture column number", expectedCol, info.linkedCol);
		}
	}


	/**
	 * 辅助方法：断言URL检测结果
	 * 
	 * 该方法用于验证给定文本行中是否能正确检测到期望的URL链接。
	 * 与assertPathDetection类似，但专门用于URL检测场景。
	 * 
	 * 工作流程：
	 * 1. 打印待测试的文本行（用于调试）
	 * 2. 调用filter.detectURLs()检测文本中的所有URL
	 * 3. 断言检测结果数量为1（期望只有一个URL）
	 * 4. 获取第一个检测结果
	 * 5. 验证检测到的URL是否与期望的URL完全匹配
	 * 6. 如果不匹配，测试失败并显示详细的错误信息
	 * 
	 * 使用场景：
	 * - 测试HTTP/HTTPS URL："http://example.com"
	 * - 测试FTP URL："ftp://server.com:21"
	 * - 测试file协议："file:///home/user/file.txt"
	 * - 测试Git URL："git://github.com/repo.git"
	 * - 验证URL检测的准确性
	 * 
	 * 注意：
	 * - 该方法假设文本中只有一个URL
	 * - 如果需要测试多个URL，需要多次调用该方法
	 * 
	 * @param line 待测试的文本行，应该包含一个URL
	 * @param expected 期望检测到的URL字符串
	 */
	private void assertURLDetection(final String line, final String expected) {
		// 打印待测试的文本行，便于调试和查看测试输出
		System.out.println(line);

		// 调用过滤器的detectURLs方法检测文本行中的所有URL链接
		// 注意：这里只检测URL模式，不检查URL是否可访问
		List<URLLinkMatch> results = filter.detectURLs(line);

// 断言检测结果数量为1，即期望只检测到一个URL
		// 如果数量不是1（可能是0或多个），测试失败并显示错误消息
		Assert.assertEquals("No matches in line \"" + line + "\"", 1, results.size());
		// 获取检测到的第一个（也是唯一的）URL匹配结果
		URLLinkMatch info = results.get(0);
// 断言检测到的URL字符串与期望的URL完全匹配
		// 如果不匹配，测试失败并显示格式化的错误消息，包含期望值和实际文本
		Assert.assertEquals(String.format("Expected filter to detect \"%s\" link in \"%s\"", expected, line), expected, info.match);
	}

	public void testUrlOffsetsWithAnsiColors() {
		AwesomeConsoleStorage storage = AwesomeConsoleStorage.getInstance();
		boolean preserveColors = storage.preserveAnsiColors;
		boolean searchFiles = storage.searchFiles;
		try {
			storage.searchFiles = false;
			storage.preserveAnsiColors = false;
			String first = "https://example.com/\u001b[32mdocs";
			String second = "https://example.org/help";
			String line = "See (\u001b[31m" + first + "\u001b[0m), " + second;
			List<URLLinkMatch> matches = filter.detectURLs(line);
			assertEquals(List.of("https://example.com/docs", second), matches.stream().map(m -> m.match).toList());

			// 高亮跨过链接内部的转义码，但不包含紧贴两端的颜色码、括号和标点。
			int base = 137;
			Filter.Result result = filter.applyFilter(line, base + line.length());
			assertNotNull(result);
			List<Filter.ResultItem> links = result.getResultItems();
			assertEquals(2, links.size());
			List<String> rawUrls = List.of(first, second);
			for (int i = 0; i < rawUrls.size(); i++) {
				int start = line.indexOf(rawUrls.get(i));
				int end = start + rawUrls.get(i).length();
				assertEquals(start, matches.get(i).start);
				assertEquals(end, matches.get(i).end);
				assertEquals(base + start, links.get(i).getHighlightStartOffset());
				assertEquals(base + end, links.get(i).getHighlightEndOffset());
			}

			// 保留颜色时仍按原文匹配，不能跨过转义码拼接 URL。
			storage.preserveAnsiColors = true;
			assertURLDetection(first, "https://example.com/");
		} finally {
			storage.preserveAnsiColors = preserveColors;
			storage.searchFiles = searchFiles;
		}
	}

	/**
	 * 测试ANSI颜色保留功能禁用时的路径检测
	 * 当禁用ANSI颜色保留时，ANSI转义序列应该被移除后再进行路径识别
	 */
	public void testAnsiColorPreservationDisabled() {
		System.out.println("ANSI color preservation disabled (default):");
		
		// 确保默认禁用ANSI颜色保留
		awesome.console.config.AwesomeConsoleStorage storage = awesome.console.config.AwesomeConsoleStorage.getInstance();
		boolean originalValue = storage.preserveAnsiColors;
		storage.preserveAnsiColors = false;
		
		try {
			// 测试带ANSI转义序列的路径 - 应该被移除后识别
			// ANSI转义序列格式: \u001b[颜色代码m
			String line = "Error in \u001b[31msrc/main.java\u001b[0m:10\u001b[0m";
			assertPathDetection(line, "src/main.java:10");
			FileLinkMatch match = filter.detectPaths(line).getLast();
			assertEquals("src/main.java\u001b[0m:10", line.substring(match.start, match.end));
			
			// 测试带RGB真彩色的路径
			assertPathDetection(
				"\u001b[38;2;255;0;0m/home/user/project/file.txt\u001b[0m:25:10",
				"/home/user/project/file.txt:25:10"
			);
			
			// 测试带256色模式的路径
			assertPathDetection(
				"\u001b[38;5;196mC:\\\\Windows\\\\Temp\\\\test.java\u001b[0m:5",
				"C:\\\\Windows\\\\Temp\\\\test.java:5"
			);
			
			// 测试带粗体和下划线的路径
			assertPathDetection(
				"\u001b[1m\u001b[4m./build/output/result.txt\u001b[0m",
				"./build/output/result.txt"
			);
			
			// 测试Shell提示符中的ANSI序列（避免user@host格式以免被识别为URL）
			assertPathDetection(
				"\u001b[34m~/projects/my-app\u001b[0m $ ls",
				"~/projects/my-app"
			);
			
			// 测试oh-my-posh风格的提示符
			assertPathDetection(
				"\u001b[48;2;41;184;219m\u001b[38;2;255;255;255m jan \u001b[0m\u001b[48;2;255;199;6m\u001b[38;2;41;184;219m\u001b[0m\u001b[48;2;255;199;6m\u001b[38;2;0;0;0m oh-my-posh \u001b[0m",
				"oh-my-posh"
			);
			
			// 测试带ANSI序列的相对路径
			assertPathDetection(
				"\u001b[36m./src/test/resources/file1.java\u001b[0m:42:10",
				"./src/test/resources/file1.java:42:10"
			);
		} finally {
			// 恢复原始值
			storage.preserveAnsiColors = originalValue;
		}
	}
	
	/**
	 * 测试ANSI颜色保留功能启用时的路径检测
	 * 当启用ANSI颜色保留时，ANSI转义序列不会被移除
	 */
	public void testAnsiColorPreservationEnabled() {
		System.out.println("ANSI color preservation enabled:");
		
		// 启用ANSI颜色保留
		awesome.console.config.AwesomeConsoleStorage storage = awesome.console.config.AwesomeConsoleStorage.getInstance();
		boolean originalValue = storage.preserveAnsiColors;
		storage.preserveAnsiColors = true;
		
		try {
			// 当启用ANSI颜色保留时，ANSI转义序列不会被移除
			// 这意味着路径识别会更困难，因为ANSI序列会打断路径
			// 但这是用户的选择 - 他们想保留颜色格式
			
			// 测试不带ANSI序列的路径仍然能正常识别
			assertPathDetection(
				"Error in src/main.java:10",
				"src/main.java:10"
			);
			
			assertPathDetection(
				"/home/user/project/file.txt:25:10",
				"/home/user/project/file.txt:25:10"
			);
			
			assertPathDetection(
				"C:\\\\Windows\\\\Temp\\\\test.java:5",
				"C:\\\\Windows\\\\Temp\\\\test.java:5"
			);
			
			// 测试Shell提示符（不带ANSI序列）
			assertPathDetection(
				"user ~/projects/my-app $ ls",
				"~/projects/my-app"
			);
			
			assertPathDetection(
				"jan oh-my-posh main $ hello world!",
				"oh-my-posh"
			);
			
			// 注意：当preserveAnsiColors=true时，带ANSI序列的路径可能无法识别
			// 因为ANSI转义序列会被当作路径的一部分，导致匹配失败
			// 这是预期行为 - 用户选择保留ANSI颜色就需要接受这个权衡
			
		} finally {
			// 恢复原始值
			storage.preserveAnsiColors = originalValue;
		}
	}
	
	/**
	 * 测试各种ANSI颜色格式
	 * 包括基本颜色、亮色、RGB真彩色、256色模式等
	 */
	public void testAnsiColorVariousFormats() {
		System.out.println("Test various ANSI color formats with preservation disabled:");
		
		awesome.console.config.AwesomeConsoleStorage storage = awesome.console.config.AwesomeConsoleStorage.getInstance();
		boolean originalValue = storage.preserveAnsiColors;
		storage.preserveAnsiColors = false;
		
		try {
			// 测试基本颜色代码 (30-37: 前景色, 40-47: 背景色)
			assertPathDetection(
				"\u001b[31mError:\u001b[0m file.txt:10",
				"file.txt:10"
			);
			
			// 测试亮色代码 (90-97: 亮前景色, 100-107: 亮背景色)
			assertPathDetection(
				"\u001b[91mWarning in\u001b[0m src/test.java:20",
				"src/test.java:20"
			);
			
			// 测试组合样式 (粗体+颜色)
			assertPathDetection(
				"\u001b[1;31mFatal error:\u001b[0m /var/log/app.log:100",
				"/var/log/app.log:100"
			);
			
			// 测试背景色
			assertPathDetection(
				"\u001b[41;37mERROR\u001b[0m in build.gradle:15",
				"build.gradle:15"
			);
			
			// 测试多个ANSI序列
			assertPathDetection(
				"\u001b[32m✓\u001b[0m Test passed: \u001b[36mtest/unit/MyTest.java\u001b[0m:42",
				"test/unit/MyTest.java:42"
			);
			
			// 测试Powerline风格的提示符（使用特殊字符和颜色）
			assertPathDetection(
				"\u001b[48;5;24m\u001b[38;5;15m ~/work/project \u001b[0m\u001b[38;5;24m\u001b[0m",
				"~/work/project"
			);
			
			// 测试终端提示符场景（避免user@host格式）
			assertPathDetection(
				"\u001b[38;2;0;0;255m/home/user/dev\u001b[0m $ cat main.cpp:50",
				"/home/user/dev",
				"main.cpp:50"
			);
			
			// 测试Windows PowerShell风格
			assertPathDetection(
				"\u001b[32mPS\u001b[0m \u001b[33mC:\\\\Users\\\\dev\\\\project\u001b[0m>",
				"C:\\\\Users\\\\dev\\\\project"
			);
			
			// 测试Git输出中的ANSI颜色
			assertPathDetection(
				"\u001b[32mmodified:\u001b[0m   \u001b[31msrc/main/java/App.java\u001b[0m",
				"src/main/java/App.java"
			);
			
			// 测试编译器错误输出
			assertPathDetection(
				"\u001b[1m\u001b[31merror:\u001b[0m \u001b[1mpath/to/file.cpp:140:50:\u001b[0m redeclaration",
				"path/to/file.cpp:140:50"
			);
			
		} finally {
			storage.preserveAnsiColors = originalValue;
		}
	}

	/**
	 * 测试命令行参数过滤功能
	 * 验证常见的命令参数（如 dev、test、build 等）不会被误识别为文件链接
	 * 这是为了解决前端项目中 "npm run dev" 等命令输出时，dev 被误识别为文件的问题
	 */
	public void testCommandArgumentFiltering() {
		System.out.println("Test command argument filtering:");
		
		awesome.console.config.AwesomeConsoleStorage storage = awesome.console.config.AwesomeConsoleStorage.getInstance();
		
		// 确保忽略模式已启用
		boolean originalUseIgnorePattern = storage.useIgnorePattern;
		String originalIgnorePattern = storage.getIgnorePatternText();
		
		try {
			// 启用忽略模式并设置包含命令参数的规则
			storage.useIgnorePattern = true;
			storage.setIgnorePatternText("^(\"?)[.\\\\/]+\\1$|^node_modules/|^(dev|test|build|start|run|serve|watch|prod|production|development|staging|debug|release|install|update|upgrade|init|create|generate|deploy|publish|lint|format|clean)$");
			
			// 重新创建过滤器以应用新配置
			filter = new AwesomeLinkFilter(getProject());
			
			// 测试前端项目常见命令 - 这些单独的命令参数不应该被识别为文件
			assertPathNoMatches("Command: ", "dev");
			assertPathNoMatches("Command: ", "test");
			assertPathNoMatches("Command: ", "build");
			assertPathNoMatches("Command: ", "start");
			assertPathNoMatches("Command: ", "run");
			assertPathNoMatches("Command: ", "serve");
			assertPathNoMatches("Command: ", "watch");
			
			// 测试环境相关命令
			assertPathNoMatches("Command: ", "prod");
			assertPathNoMatches("Command: ", "production");
			assertPathNoMatches("Command: ", "development");
			assertPathNoMatches("Command: ", "staging");
			assertPathNoMatches("Command: ", "debug");
			assertPathNoMatches("Command: ", "release");
			
			// 测试包管理相关命令
			assertPathNoMatches("Command: ", "install");
			assertPathNoMatches("Command: ", "update");
			assertPathNoMatches("Command: ", "upgrade");
			
			// 测试项目初始化相关命令
			assertPathNoMatches("Command: ", "init");
			assertPathNoMatches("Command: ", "create");
			assertPathNoMatches("Command: ", "generate");
			
			// 测试部署相关命令
			assertPathNoMatches("Command: ", "deploy");
			assertPathNoMatches("Command: ", "publish");
			
			// 测试代码质量相关命令
			assertPathNoMatches("Command: ", "lint");
			assertPathNoMatches("Command: ", "format");
			assertPathNoMatches("Command: ", "clean");
			
			// 注意：对于包含多个单词的命令行（如 "npm run dev"），
			// 只有在忽略列表中的单词会被过滤，其他单词（如 "npm"）可能仍然会被识别为潜在的文件名
			// 因此这里不测试完整的命令行，只测试单个命令参数
			
			// 但是，包含路径分隔符、扩展名或行号的路径仍然应该被识别
			assertPathDetection(
				"Error in src/dev/index.js:10",
				"src/dev/index.js:10"
			);
			
			assertPathDetection(
				"Build failed: ./dev.config.js",
				"./dev.config.js"
			);
			
			assertPathDetection(
				"See: /path/to/dev:42",
				"/path/to/dev:42"
			);
			
			assertPathDetection(
				"File: dev.txt",
				"dev.txt"
			);
			
			assertPathDetection(
				"Error in test/unit/MyTest.java:25",
				"test/unit/MyTest.java:25"
			);
			
			assertPathDetection(
				"Build output: build/output/app.js",
				"build/output/app.js"
			);
			
			// 测试带引号的相对路径符号被忽略
			assertPathNoMatches("Path: ", "\"./\"");
			assertPathNoMatches("Path: ", "\"../\"");
			assertPathNoMatches("Path: ", "\"../../\"");
			assertPathNoMatches("Path: ", "\".\"");
			assertPathNoMatches("Path: ", "\"..\"");
			
			// 测试带斜杠的相对路径符号被忽略
			assertPathNoMatches("Path: ", ".../");
			assertPathNoMatches("Path: ", "/..");
			
			// 测试 node_modules 目录仍然被忽略
			assertPathNoMatches("Path: ", "node_modules/");
			assertPathNoMatches("Path: ", "node_modules/package");
			
			// 但是完整的 node_modules 路径应该被识别
			assertPathDetection(
				"Error in ./node_modules/package/index.js:10",
				"./node_modules/package/index.js:10"
			);
		} finally {
			// 恢复原始配置
			storage.useIgnorePattern = originalUseIgnorePattern;
			storage.setIgnorePatternText(originalIgnorePattern);
			// 重新创建过滤器以恢复原始配置
			filter = new AwesomeLinkFilter(getProject());
		}
	}

	/**
	 * 关闭 Ignore 后，默认会挡的 {@code node_modules/} 应重新被 detectPaths 认出；
	 * 相对路径符号由内置规则挡住，关闭后也不能链到项目根或父目录。
	 */
	public void testIgnorePatternDisabled() {
		awesome.console.config.AwesomeConsoleStorage storage = awesome.console.config.AwesomeConsoleStorage.getInstance();
		boolean originalUseIgnorePattern = storage.useIgnorePattern;
		String originalIgnorePattern = storage.getIgnorePatternText();
		try {
			storage.useIgnorePattern = true;
			storage.setIgnorePatternText(awesome.console.config.AwesomeConsoleDefaults.DEFAULT_IGNORE_PATTERN_TEXT);
			filter = new AwesomeLinkFilter(getProject());
			assertPathNoMatches("Path: ", "node_modules/foo.js");
			assertPathNoMatches("Path: ", "./");

			storage.useIgnorePattern = false;
			filter = new AwesomeLinkFilter(getProject());
			assertPathDetection("Error in node_modules/foo.js", "node_modules/foo.js");
			assertPathNoMatches("Path: ", "./");
			assertPathNoMatches("Path: ", "../");
			assertPathNoMatches("Path: ", "\"../\"");
			assertPathNoMatches("Path: ", "..\\..\\");
			assertPathNoMatches("Path: ", "//");
			assertTrue(filter.extractFileLinksFromLine("cd ./ && cd ../ && cd ../../", 0).isEmpty());
			// 只靠 path 命中内置规则：match 带行号或被单引号/括号包围
			assertPathNoMatches("Path: ", "./:10", "'./'", "('../')");

			// 内置规则不得误伤带文件名的相对路径、Windows 分隔符路径与 git 截断路径
			assertPathDetection("Error in ../lib/x.js:10", "../lib/x.js:10");
			assertPathDetection("Error in ..\\lib\\x.js:10", "..\\lib\\x.js:10");
			assertPathDetection("Error in .\\src\\a.java:10", ".\\src\\a.java:10");
			assertPathDetection(" .../components/Foo.tsx | 2", ".../components/Foo.tsx");
		} finally {
			storage.useIgnorePattern = originalUseIgnorePattern;
			storage.setIgnorePatternText(originalIgnorePattern);
			filter = new AwesomeLinkFilter(getProject());
		}
	}

	/**
	 * 测试自定义忽略模式
	 * 验证用户可以自定义忽略规则来适应特定的项目需求
	 */
	public void testCustomIgnorePattern() {
		System.out.println("Test custom ignore pattern:");
		
		awesome.console.config.AwesomeConsoleStorage storage = awesome.console.config.AwesomeConsoleStorage.getInstance();
		
		// 保存原始配置
		boolean originalUseIgnorePattern = storage.useIgnorePattern;
		String originalIgnorePattern = storage.getIgnorePatternText();
		
		try {
			// 设置自定义忽略模式：只忽略 dev 和 test
			storage.useIgnorePattern = true;
			storage.setIgnorePatternText("^(dev|test)$");
			
			// 重新创建过滤器以应用新配置
			filter = new AwesomeLinkFilter(getProject());
			
			// dev 和 test 应该被忽略
			assertPathNoMatches("Command: ", "dev");
			assertPathNoMatches("Command: ", "test");
			
			// 但是 build 不应该被忽略（因为不在自定义规则中）
			// 注意：这里不测试 build 是否被识别，因为这依赖于文件是否存在
			
			// 测试自定义规则：忽略特定前缀
			storage.setIgnorePatternText("^custom-");
			filter = new AwesomeLinkFilter(getProject());
			
			assertPathNoMatches("Command: ", "custom-command");
			assertPathNoMatches("Command: ", "custom-build");
			assertPathNoMatches("Command: ", "custom-test");
			
			// 测试自定义规则：忽略短单词（1-3个字母）
			storage.setIgnorePatternText("^[a-z]{1,3}$");
			filter = new AwesomeLinkFilter(getProject());
			
			assertPathNoMatches("Command: ", "a");
			assertPathNoMatches("Command: ", "ab");
			assertPathNoMatches("Command: ", "abc");
			
			// 但是 4 个字母的单词不应该被忽略
			// （这里不测试是否被识别，因为依赖于文件是否存在）
			
		} finally {
			// 恢复原始配置
			storage.useIgnorePattern = originalUseIgnorePattern;
			storage.setIgnorePatternText(originalIgnorePattern);
			// 重新创建过滤器以恢复原始配置
			filter = new AwesomeLinkFilter(getProject());
		}
	}

	/**
	 * 测试空忽略模式
	 * 验证当忽略模式复选框被选中但表达式为空时的行为
	 * 空字符串会被setIgnorePatternText方法捕获并回退到默认值
	 */
	public void testEmptyIgnorePattern() {
		System.out.println("Test empty ignore pattern:");
		
		awesome.console.config.AwesomeConsoleStorage storage = awesome.console.config.AwesomeConsoleStorage.getInstance();
		
		// 保存原始配置
		boolean originalUseIgnorePattern = storage.useIgnorePattern;
		String originalIgnorePattern = storage.getIgnorePatternText();
		
		try {
			// 启用忽略模式
			storage.useIgnorePattern = true;
			
			// 尝试设置空字符串作为忽略模式
			storage.setIgnorePatternText("");
			
			// 验证空字符串会导致回退到默认值
			// 因为Pattern.compile("")虽然合法，但在AwesomeConsoleConfig.checkRegex()中
			// 会检测到pattern.isEmpty()并显示错误对话框
			// 而在AwesomeConsoleStorage.setIgnorePatternText()中，
			// 如果发生PatternSyntaxException会回退到默认值
			String currentPattern = storage.getIgnorePatternText();
			assertNotNull("Pattern should not be null", currentPattern);
			
			// 验证当前模式不是空字符串（应该是默认值或原始值）
			assertFalse("Pattern should not be empty string", currentPattern.isEmpty());
			
			// 重新创建过滤器以应用配置
			filter = new AwesomeLinkFilter(getProject());
			
			// 空串回退到默认忽略：node_modules 仍被挡；相对路径符号由内置规则挡住
			assertPathNoMatches("Path: ", "./");
			assertPathNoMatches("Path: ", "node_modules/");
			
			// 正常的文件路径应该能被识别
			assertPathDetection(
				"Error in src/main.java:10",
				"src/main.java:10"
			);
			
			// 测试设置null值的情况
			storage.setIgnorePatternText(null);
			String patternAfterNull = storage.getIgnorePatternText();
			assertNotNull("Pattern should not be null after setting null", patternAfterNull);
			assertFalse("Pattern should not be empty after setting null", patternAfterNull.isEmpty());
			
			// 验证过滤器在null值后仍然正常工作
			filter = new AwesomeLinkFilter(getProject());
			assertPathDetection(
				"Error in test.java:20",
				"test.java:20"
			);
			
		} finally {
			// 恢复原始配置
			storage.useIgnorePattern = originalUseIgnorePattern;
			storage.setIgnorePatternText(originalIgnorePattern);
			// 重新创建过滤器以恢复原始配置
			filter = new AwesomeLinkFilter(getProject());
		}
	}

	/**
	 * 测试构建工具输出中的常见词汇
	 * 验证类似 "Building..."、"Starting..." 等带省略号或大写的词不会被误识别为文件
	 */
	public void testBuildToolOutput() {
		System.out.println("Test build tool output:");
		
		awesome.console.config.AwesomeConsoleStorage storage = awesome.console.config.AwesomeConsoleStorage.getInstance();
		
		// 保存原始配置
		boolean originalUseIgnorePattern = storage.useIgnorePattern;
		String originalIgnorePattern = storage.getIgnorePatternText();
		
		try {
			// 启用忽略模式
			storage.useIgnorePattern = true;
			storage.setIgnorePatternText("^\"(\\.{1,2}[\\\\/]*)\"$|^(\\.{3,}[\\\\/]*|[\\\\/]+\\.{0,2})$|^node_modules/|^(?i)(dev|test|testing|build|building|start|starting|run|running|serve|serving|watch|watching|prod|production|development|staging|debug|release|install|installing|update|updating|upgrade|upgrading|init|create|creating|generat(e|ing)|deploy|deploying|publish|publishing|lint|linting|format|formatting|clean|cleaning|compil(e|ing)|bundl(e|ing)|pack|packing|transpil(e|ing)|minify|minifying)(\\.\\.\\.|[,:;!?].*|\\s.*|(?![a-zA-Z0-9_]))$");
			
			// 重新创建过滤器以应用新配置
			filter = new AwesomeLinkFilter(getProject());
			
			// 测试常见的构建工具输出 - 这些不应该被识别为文件
			assertPathNoMatches("Build output: ", "Building...");
			assertPathNoMatches("Build output: ", "Starting...");
			assertPathNoMatches("Build output: ", "Testing...");
			assertPathNoMatches("Build output: ", "Compiling...");
			assertPathNoMatches("Build output: ", "Running...");
			assertPathNoMatches("Build output: ", "Serving...");
			assertPathNoMatches("Build output: ", "Watching...");
			
			// 测试大写开头的命令词
			assertPathNoMatches("Build output: ", "Build");
			assertPathNoMatches("Build output: ", "Start");
			assertPathNoMatches("Build output: ", "Test");
			assertPathNoMatches("Build output: ", "Dev");
			
			// 但是真正的文件路径仍然应该被识别
			assertPathDetection(
				"Building src/main.java",
				"src/main.java"
			);
			
			assertPathDetection(
				"start   Building... src/app.ts:10",
				"src/app.ts:10"
			);
		} finally {
			// 恢复原始配置
			storage.useIgnorePattern = originalUseIgnorePattern;
			storage.setIgnorePatternText(originalIgnorePattern);
			// 重新创建过滤器以恢复原始配置
			filter = new AwesomeLinkFilter(getProject());
		}
	}

	/**
	 * 测试忽略模式过滤命令词
	 * 验证被忽略的命令词不进入 detectPaths 结果，同时包含这些词的真实文件路径仍能被识别
	 */
	public void testIgnorePatternSkipsCommandWordsButKeepsRealPaths() {
		System.out.println("Test ignore pattern skips command words:");
		
		awesome.console.config.AwesomeConsoleStorage storage = awesome.console.config.AwesomeConsoleStorage.getInstance();
		
		// 保存原始配置
		boolean originalUseIgnorePattern = storage.useIgnorePattern;
		String originalIgnorePattern = storage.getIgnorePatternText();
		
		try {
			storage.useIgnorePattern = true;
			storage.setIgnorePatternText("^(dev|test|build)$");
			
			// 重新创建过滤器以应用新配置
			filter = new AwesomeLinkFilter(getProject());
			
			// 被忽略的命令词不进入 detectPaths 结果（未忽略时会被认出，见 testCorrectedDefaultIgnorePattern）
			assertPathNoMatches("Command: ", "dev");
			assertPathNoMatches("Command: ", "test");
			assertPathNoMatches("Command: ", "build");
			
			// 包含命令词的真实文件路径仍然能被识别
			assertPathDetection(
				"Error in src/dev/index.js:10",
				"src/dev/index.js:10"
			);
			
			assertPathDetection(
				"Build failed: ./test.config.js",
				"./test.config.js"
			);
			
			assertPathDetection(
				"Error in src/main.java:20",
				"src/main.java:20"
			);
		} finally {
			// 恢复原始配置
			storage.useIgnorePattern = originalUseIgnorePattern;
			storage.setIgnorePatternText(originalIgnorePattern);
			// 重新创建过滤器以恢复原始配置
			filter = new AwesomeLinkFilter(getProject());
		}
	}

	/**
	 * 测试忽略模式过滤斜杠单词与相对路径符号
	 * 验证被忽略的片段不成链，正常的绝对/相对路径仍能被识别
	 */
	public void testIgnorePatternSkipsSlashWordsAndRelativeSymbols() {
		System.out.println("Test ignore pattern skips slash words and relative symbols:");
		
		awesome.console.config.AwesomeConsoleStorage storage = awesome.console.config.AwesomeConsoleStorage.getInstance();
		
		// 保存原始配置
		boolean originalUseIgnorePattern = storage.useIgnorePattern;
		String originalIgnorePattern = storage.getIgnorePatternText();
		
		try {
			// 对照：未启用忽略时，斜杠单词会被识别为路径，保证下面的反向断言不是空转
			storage.useIgnorePattern = false;
			filter = new AwesomeLinkFilter(getProject());
			assertPathDetection("/gzip", "/gzip");
			
			storage.useIgnorePattern = true;
			// 设置忽略模式：忽略以斜杠开头的单个单词（如 "/gzip"）
			storage.setIgnorePatternText("^/[a-z]+$");
			
			// 重新创建过滤器以应用新配置
			filter = new AwesomeLinkFilter(getProject());
			
			// 被忽略的斜杠单词不进入 detectPaths 结果
			assertPathNoMatches("Path: ", "/gzip");
			
			// 验证正常的路径仍然能被识别
			assertPathDetection(
				"Compressing /dist/assets/main.js with gzip",
				"/dist/assets/main.js"
			);
			
			assertPathDetection(
				"Output: /build/output.js",
				"/build/output.js"
			);
			
			// 测试相对路径符号的忽略
			storage.setIgnorePatternText("^(\"?)[./]+\\1$");
			filter = new AwesomeLinkFilter(getProject());
			
			assertPathNoMatches("Path: ", "./");
			assertPathNoMatches("Path: ", "../");
			assertPathNoMatches("Path: ", "\"./\"");
			assertPathNoMatches("Path: ", "\"../\"");
			
			// 但是包含文件名的相对路径应该被识别
			assertPathDetection(
				"Path: ./src/main.java",
				"./src/main.java"
			);
			
			assertPathDetection(
				"Path: ../config/app.json",
				"../config/app.json"
			);
			
		} finally {
			// 恢复原始配置
			storage.useIgnorePattern = originalUseIgnorePattern;
			storage.setIgnorePatternText(originalIgnorePattern);
			// 重新创建过滤器以恢复原始配置
			filter = new AwesomeLinkFilter(getProject());
		}
	}

	/**
	 * 测试默认忽略模式
	 * 验证相对路径符号与 node_modules 片段不成链，带文件名的路径仍能被识别
	 */
	public void testDefaultIgnorePatternSkipsRelativeSymbolsAndNodeModules() {
		System.out.println("Test default ignore pattern skips relative symbols and node_modules:");
		
		awesome.console.config.AwesomeConsoleStorage storage = awesome.console.config.AwesomeConsoleStorage.getInstance();
		
		// 保存原始配置
		boolean originalUseIgnorePattern = storage.useIgnorePattern;
		String originalIgnorePattern = storage.getIgnorePatternText();
		
		try {
			// 使用默认的忽略模式
			storage.useIgnorePattern = true;
			storage.setIgnorePatternText(awesome.console.config.AwesomeConsoleDefaults.DEFAULT_IGNORE_PATTERN_TEXT);
			
			// 重新创建过滤器以应用新配置
			filter = new AwesomeLinkFilter(getProject());

			// 默认忽略模式: ^node_modules/；相对路径符号由 Filter 内置规则始终忽略
		
			// 测试相对路径符号被内置规则忽略
			assertPathNoMatches("Path: ", "./");
			assertPathNoMatches("Path: ", "../");
			assertPathNoMatches("Path: ", "\"./\"");
			assertPathNoMatches("Path: ", "\"../\"");
		
			/*
			 * 测试 node_modules 目录被忽略（匹配 ^node_modules/ 部分）
			 * 独立的 node_modules/ 和 node_modules/package 应该被忽略
			 */
			assertPathNoMatches("Path: ", "node_modules/");
			assertPathNoMatches("Path: ", "node_modules/package");
		
			// ./src/main.java:10 不匹配忽略模式（包含文件名和扩展名，不是单纯的相对路径符号）
			assertPathDetection("Error in ./src/main.java:10", "./src/main.java:10");
		
			// ./node_modules/package/index.js:20 不匹配 ^node_modules/（因为以 ./ 开头，不是以 node_modules/ 开头）
			assertPathDetection("Build: ./node_modules/package/index.js:20", "./node_modules/package/index.js:20");
		
			assertPathDetection("File: start.sh", "start.sh");
			assertPathDetection("Script: dev.config.js", "dev.config.js");
		} finally {
			// 恢复原始配置
			storage.useIgnorePattern = originalUseIgnorePattern;
			storage.setIgnorePatternText(originalIgnorePattern);
			// 重新创建过滤器以恢复原始配置
			filter = new AwesomeLinkFilter(getProject());
		}
	}

	/**
	 * 测试默认忽略模式正则表达式
	 * 验证 DEFAULT_IGNORE_PATTERN_TEXT 中的正则表达式是否正确工作
	 *
	 * 默认正则只含 ^node_modules/，匹配根目录 node_modules；
	 * 相对路径符号（如 .、..、./、.\、"."、".." 等）由 Filter 内置规则始终忽略，此处一并验证。
	 * 裸命令词（start/dev/test）不再写入默认忽略，由路径引用口径处理。
	 */
	public void testCorrectedDefaultIgnorePattern() {
		System.out.println("Test corrected DEFAULT_IGNORE_PATTERN_TEXT:");
		
		awesome.console.config.AwesomeConsoleStorage storage = awesome.console.config.AwesomeConsoleStorage.getInstance();
		
		// 保存原始配置
		boolean originalUseIgnorePattern = storage.useIgnorePattern;
		String originalIgnorePattern = storage.getIgnorePatternText();
		
		try {
			// 使用当前默认忽略模式
			storage.useIgnorePattern = true;
			storage.setIgnorePatternText(awesome.console.config.AwesomeConsoleDefaults.DEFAULT_IGNORE_PATTERN_TEXT);
			
			// 重新创建过滤器以应用新配置
			filter = new AwesomeLinkFilter(getProject());
			
			// 相对路径符号：由 Filter 内置规则忽略
			System.out.println("Testing relative path symbols (should be ignored):");
			assertPathNoMatches("Path: ", ".");
			assertPathNoMatches("Path: ", "..");
			assertPathNoMatches("Path: ", "./");
			assertPathNoMatches("Path: ", ".\\");
			assertPathNoMatches("Path: ", "../");
			assertPathNoMatches("Path: ", "..\\");
			assertPathNoMatches("Path: ", "../../");
			assertPathNoMatches("Path: ", "..\\..\\");
			assertPathNoMatches("Path: ", ".//");
			assertPathNoMatches("Path: ", ".\\\\");
			
			// 测试带引号的相对路径符号
			System.out.println("Testing quoted relative path symbols (should be ignored):");
			assertPathNoMatches("Path: ", "\".\"");
			assertPathNoMatches("Path: ", "\"..\"");
			assertPathNoMatches("Path: ", "\"./\"");
			assertPathNoMatches("Path: ", "\".\\\"");
			assertPathNoMatches("Path: ", "\"../\"");
			assertPathNoMatches("Path: ", "\"..\\\"");
			assertPathNoMatches("Path: ", "\"../../\"");
			assertPathNoMatches("Path: ", "\"..\\..\\\"");
			
			// 测试混合斜杠的相对路径符号
			System.out.println("Testing mixed slash relative path symbols (should be ignored):");
			assertPathNoMatches("Path: ", "./\\");
			assertPathNoMatches("Path: ", ".\\//");
			assertPathNoMatches("Path: ", "../\\");
			assertPathNoMatches("Path: ", "..\\//");
			
			// node_modules：由默认正则 ^node_modules/ 忽略
			System.out.println("Testing node_modules paths (should be ignored):");
			assertPathNoMatches("Path: ", "node_modules/");
			assertPathNoMatches("Path: ", "node_modules/package");
			assertPathNoMatches("Path: ", "node_modules/package/index.js");
			assertPathNoMatches("Path: ", "node_modules/@scope/package");
			
			// 裸命令词不再被默认忽略模式过滤（detectPaths 仍可能认出，上链由路径引用口径决定）
			System.out.println("Testing command words are no longer ignored by default pattern:");
			assertPathDetection("Command: start", "start");
			assertPathDetection("Command: dev", "dev");
			assertPathDetection("Command: test", "test");
			Assert.assertTrue(
					"npm run dev 不应因默认忽略收窄而重新上链",
					filter.extractFileLinksFromLine("npm run dev", 0).isEmpty()
			);
			Assert.assertTrue(
					"单独的 start 不应上链",
					filter.extractFileLinksFromLine("Command: start", 0).isEmpty()
			);
			
			// 测试不应该被忽略的路径（组合路径）
			System.out.println("Testing paths that should NOT be ignored:");
			assertPathDetection("Path: ./src", "./src");
			assertPathDetection("Path: ../lib", "../lib");
			assertPathDetection("Path: ./file.txt", "./file.txt");
			assertPathDetection("Path: ../test.js", "../test.js");
			assertPathDetection("Path: .gitignore", ".gitignore");
			assertPathDetection("Path: ..config", "..config");
			
			// 带扩展名的文件名不应被默认忽略
			System.out.println("Testing filenames that should NOT be ignored (contain command prefixes but have extensions):");
			assertPathDetection("File: start.js", "start.js");
			assertPathDetection("File: dev.config", "dev.config");
			assertPathDetection("File: test.txt", "test.txt");
			assertPathDetection("File: start.sh", "start.sh");
			assertPathDetection("File: dev.json", "dev.json");
			assertPathDetection("File: test.py", "test.py");
			
			// 测试不应该被忽略的路径（不以 node_modules/ 开头）
			System.out.println("Testing paths that should NOT be ignored (not starting with node_modules/):");
			assertPathDetection("Error in src/node_modules", "src/node_modules");
			assertPathDetection("File: my_node_modules/package", "my_node_modules/package");
			assertPathDetection("See: node_modules.txt", "node_modules.txt");
			
		} finally {
			// 恢复原始配置
			storage.useIgnorePattern = originalUseIgnorePattern;
			storage.setIgnorePatternText(originalIgnorePattern);
			// 重新创建过滤器以恢复原始配置
			filter = new AwesomeLinkFilter(getProject());
		}
	}

	/**
	 * 默认 Ignore 在 applyFilter 上也不上链。
	 * {@code ./src/...} 带真实文件名，不应被第一段相对路径符号规则误伤。
	 */
	public void testDefaultIgnorePatternDoesNotCreateHyperlinks() throws Exception {
		String basePath = getProject().getBasePath();
		Assert.assertNotNull("Test project base path should exist", basePath);
		Path mainJava = Path.of(basePath, "src/acx-ignore-link/Main.java");
		Path lodash = Path.of(basePath, "node_modules/acx-lodash/index.js");
		awesome.console.config.AwesomeConsoleStorage storage = awesome.console.config.AwesomeConsoleStorage.getInstance();
		boolean originalUse = storage.useIgnorePattern;
		String originalPattern = storage.getIgnorePatternText();
		try {
			Files.createDirectories(mainJava.getParent());
			Files.createDirectories(lodash.getParent());
			Files.writeString(mainJava, "class Main {}\n");
			Files.writeString(lodash, "module.exports = {};\n");

			storage.useIgnorePattern = true;
			storage.setIgnorePatternText(awesome.console.config.AwesomeConsoleDefaults.DEFAULT_IGNORE_PATTERN_TEXT);
			filter = new AwesomeLinkFilter(getProject());

			assertApplyFilterHasNoLinks("./");
			assertApplyFilterHasNoLinks("Error in node_modules/acx-lodash/index.js:10");
			List<Filter.ResultItem> links = filter.extractFileLinksFromLine(
					"Error in ./src/acx-ignore-link/Main.java:10", 0
			);
			assertSingleHyperlinkEndsWith(links, "src/acx-ignore-link/Main.java");
		} finally {
			storage.useIgnorePattern = originalUse;
			storage.setIgnorePatternText(originalPattern);
			filter = new AwesomeLinkFilter(getProject());
			deleteCreatedPathTree(mainJava, mainJava.getParent(), Path.of(basePath, "src"));
			deleteCreatedPathTree(lodash, lodash.getParent(), Path.of(basePath, "node_modules"));
		}
	}

	/**
	 * 默认 {@code ^node_modules/} 只挡根上依赖目录；嵌套的
	 * {@code packages/.../node_modules/} 仍应识别并可上链。
	 */
	public void testDefaultIgnoreDoesNotBlockNestedNodeModules() throws Exception {
		String basePath = getProject().getBasePath();
		Assert.assertNotNull("Test project base path should exist", basePath);
		Path nested = Path.of(basePath, "packages/acx-app/node_modules/x.js");
		awesome.console.config.AwesomeConsoleStorage storage = awesome.console.config.AwesomeConsoleStorage.getInstance();
		boolean originalUse = storage.useIgnorePattern;
		String originalPattern = storage.getIgnorePatternText();
		try {
			Files.createDirectories(nested.getParent());
			Files.writeString(nested, "module.exports = 1;\n");

			storage.useIgnorePattern = true;
			storage.setIgnorePatternText(awesome.console.config.AwesomeConsoleDefaults.DEFAULT_IGNORE_PATTERN_TEXT);
			filter = new AwesomeLinkFilter(getProject());

			assertPathNoMatches("Path: ", "node_modules/x.js");
			assertPathDetection("Error in packages/acx-app/node_modules/x.js", "packages/acx-app/node_modules/x.js");
			List<Filter.ResultItem> links = filter.extractFileLinksFromLine(
					"Error in packages/acx-app/node_modules/x.js", 0
			);
			assertSingleHyperlinkEndsWith(links, "packages/acx-app/node_modules/x.js");
		} finally {
			storage.useIgnorePattern = originalUse;
			storage.setIgnorePatternText(originalPattern);
			filter = new AwesomeLinkFilter(getProject());
			deleteCreatedPathTree(
					nested,
					nested.getParent(),
					Path.of(basePath, "packages/acx-app"),
					Path.of(basePath, "packages")
			);
		}
	}

	/**
	 * Ignore 在 applyFilter 里对 URL 生效；detectURLs 仍能认出被忽略的 URL。
	 */
	public void testIgnorePatternFiltersUrls() {
		awesome.console.config.AwesomeConsoleStorage storage = awesome.console.config.AwesomeConsoleStorage.getInstance();
		boolean originalUse = storage.useIgnorePattern;
		String originalPattern = storage.getIgnorePatternText();
		try {
			storage.useIgnorePattern = true;
			storage.setIgnorePatternText("^https://example\\.com");
			filter = new AwesomeLinkFilter(getProject());

			assertURLDetection("Visit https://example.com/docs", "https://example.com/docs");
			assertApplyFilterHasNoLinks("Visit https://example.com/docs");

			String keptLine = "Visit https://github.com/foo";
			Filter.Result kept = filter.applyFilter(keptLine, keptLine.length());
			Assert.assertNotNull("未命中忽略的 URL 应有 Result", kept);
			Assert.assertEquals("该行只应有一条 URL 链", 1, kept.getResultItems().size());
			Assert.assertTrue(
					"未命中忽略的应是 URL 超链接",
					kept.getResultItems().get(0).getHyperlinkInfo() instanceof OpenUrlHyperlinkInfo
			);
		} finally {
			storage.useIgnorePattern = originalUse;
			storage.setIgnorePatternText(originalPattern);
			filter = new AwesomeLinkFilter(getProject());
		}
	}

	/**
	 * 相对路径符号由 Filter 内置规则挡住，与 Ignore 正则无关：
	 * 自定义正则不含原默认第一段 "^(\"?)[./\\\\]+\\1$" 时，. / .. / ./ / ../ 及带引号形式仍不成链。
	 */
	public void testRelativePathSymbolsIgnoredRegardlessOfPattern() {
		System.out.println("Test relative path symbols ignored regardless of ignore pattern:");
		
		awesome.console.config.AwesomeConsoleStorage storage = awesome.console.config.AwesomeConsoleStorage.getInstance();
		
		// 保存原始配置
		boolean originalUseIgnorePattern = storage.useIgnorePattern;
		String originalIgnorePattern = storage.getIgnorePatternText();
		
		try {
			// 自定义忽略模式：只含 node_modules 和命令参数部分
			storage.useIgnorePattern = true;
			storage.setIgnorePatternText("^node_modules/|^(?i)(start|dev|test)$");
			
			// 重新创建过滤器以应用新配置
			filter = new AwesomeLinkFilter(getProject());
			
			assertPathNoMatches("Path: ", ".", "..", "./", "../", "../../", ".\\", "..\\..\\", "//");
			assertPathNoMatches("Path: ", "\".\"", "\"..\"", "\"./\"", "\"../\"", "\"../../\"");
			
			// 测试组合路径（这些应该一直都能被匹配）
			System.out.println("Testing combined paths:");
			assertPathDetection("Path: ./src", "./src");
			assertPathDetection("Path: ../lib", "../lib");
			assertPathDetection("Path: ./file.txt", "./file.txt");
			assertPathDetection("Path: ../test.js", "../test.js");
			
			// 验证 node_modules 和命令参数仍然被忽略
			System.out.println("Testing that node_modules and commands are still ignored:");
			assertPathNoMatches("Path: ", "node_modules/");
			assertPathNoMatches("Path: ", "node_modules/package");
			assertPathNoMatches("Command: ", "start");
			assertPathNoMatches("Command: ", "dev");
			assertPathNoMatches("Command: ", "test");
			assertPathNoMatches("Command: ", "START");
			assertPathNoMatches("Command: ", "DEV");
			assertPathNoMatches("Command: ", "TEST");
		} finally {
			// 恢复原始配置
			storage.useIgnorePattern = originalUseIgnorePattern;
			storage.setIgnorePatternText(originalIgnorePattern);
			// 重新创建过滤器以恢复原始配置
			filter = new AwesomeLinkFilter(getProject());
		}
	}

	/**
	 * 测试自定义忽略模式：专门忽略start.js文件
	 * 验证可以通过自定义正则表达式来忽略特定的文件名
	 */
	public void testCustomIgnorePatternForStartJs() {
		System.out.println("Test custom ignore pattern to ignore start.js file:");
		
		awesome.console.config.AwesomeConsoleStorage storage = awesome.console.config.AwesomeConsoleStorage.getInstance();
		
		// 保存原始配置
		boolean originalUseIgnorePattern = storage.useIgnorePattern;
		String originalIgnorePattern = storage.getIgnorePatternText();
		
		try {
			// 设置自定义忽略模式：专门忽略start.js文件
			storage.useIgnorePattern = true;
			storage.setIgnorePatternText("^start\\.js$");
			
			// 重新创建过滤器以应用新配置
			filter = new AwesomeLinkFilter(getProject());
			
			// 测试start.js文件应该被忽略
			System.out.println("Testing start.js file (should be ignored):");
			assertPathNoMatches("File: ", "start.js");
			assertPathNoMatches("Error in ", "start.js");
			assertPathNoMatches("Loading ", "start.js");
			
			// 测试其他类似文件名不应该被忽略
			System.out.println("Testing similar files that should NOT be ignored:");
			assertPathDetection("File: starter.js", "starter.js");
			assertPathDetection("File: start.sh", "start.sh");
			assertPathDetection("File: start.json", "start.json");
			assertPathDetection("File: restart.js", "restart.js");
			assertPathDetection("File: start", "start");
			assertPathDetection("File: START.js", "START.js");  // 大小写敏感
			
			// 测试路径中包含start.js但不是单独文件名的情况
			System.out.println("Testing paths containing start.js but not as standalone filename:");
			assertPathDetection("Path: src/start.js", "src/start.js");
			assertPathDetection("Path: ./start.js", "./start.js");
			assertPathDetection("Path: ../config/start.js", "../config/start.js");
			
		} finally {
			// 恢复原始配置
			storage.useIgnorePattern = originalUseIgnorePattern;
			storage.setIgnorePatternText(originalIgnorePattern);
			// 重新创建过滤器以恢复原始配置
			filter = new AwesomeLinkFilter(getProject());
		}
	}

	/**
	 * 测试自定义忽略模式：忽略多个特定文件
	 * 验证可以通过一个正则表达式同时忽略多个特定文件
	 */
	public void testCustomIgnorePatternForMultipleFiles() {
		System.out.println("Test custom ignore pattern to ignore multiple specific files:");
		
		awesome.console.config.AwesomeConsoleStorage storage = awesome.console.config.AwesomeConsoleStorage.getInstance();
		
		// 保存原始配置
		boolean originalUseIgnorePattern = storage.useIgnorePattern;
		String originalIgnorePattern = storage.getIgnorePatternText();
		
		try {
			// 设置自定义忽略模式：忽略start.js、dev.config和test.txt文件
			storage.useIgnorePattern = true;
			storage.setIgnorePatternText("^(start\\.js|dev\\.config|test\\.txt)$");
			
			// 重新创建过滤器以应用新配置
			filter = new AwesomeLinkFilter(getProject());
			
			// 测试指定的文件应该被忽略
			System.out.println("Testing specific files that should be ignored:");
			assertPathNoMatches("File: ", "start.js");
			assertPathNoMatches("File: ", "dev.config");
			assertPathNoMatches("File: ", "test.txt");
			
			// 测试类似但不完全匹配的文件名不应该被忽略
			System.out.println("Testing similar files that should NOT be ignored:");
			assertPathDetection("File: starter.js", "starter.js");
			assertPathDetection("File: start.json", "start.json");
			assertPathDetection("File: dev.json", "dev.json");
			assertPathDetection("File: development.config", "development.config");
			assertPathDetection("File: test.py", "test.py");
			assertPathDetection("File: unittest.txt", "unittest.txt");
			
			// 测试大小写敏感性
			System.out.println("Testing case sensitivity:");
			assertPathDetection("File: START.JS", "START.JS");
			assertPathDetection("File: Dev.Config", "Dev.Config");
			assertPathDetection("File: TEST.TXT", "TEST.TXT");
			
		} finally {
			// 恢复原始配置
			storage.useIgnorePattern = originalUseIgnorePattern;
			storage.setIgnorePatternText(originalIgnorePattern);
			// 重新创建过滤器以恢复原始配置
			filter = new AwesomeLinkFilter(getProject());
		}
	}

	// ========== 索引管理功能测试 ==========

	/**
	 * 测试手动重建索引功能
	 * 验证手动重建索引后，索引数据正确更新且功能正常
	 */
	public void testManualRebuildIndex() throws InterruptedException {
		// 获取重建前的统计信息
		int filesBefore = filter.getTotalCachedFiles();
		
		// 执行手动重建（不应抛出异常）
		filter.manualRebuild();
		Thread.sleep(1000); // 等待重建完成
		
		// 获取重建后的统计信息
		int filesAfter = filter.getTotalCachedFiles();
		
		// 验证重建方法执行成功（不验证文件数，因为测试项目可能为空）
		assertTrue("Rebuild should complete without error", filesAfter >= 0);
		
		// 验证路径检测功能仍然正常（即使没有索引文件）
		List<FileLinkMatch> results = filter.detectPaths("Error in test.java:10");
		assertNotNull("Detection should return non-null result", results);
		
		// 验证索引统计信息对象可以正常获取
		AwesomeLinkFilter.IndexStatistics stats = filter.getIndexStatistics();
		assertNotNull("Statistics should not be null", stats);
		assertTrue("File cache size should be non-negative", stats.getFileCacheSize() >= 0);
		assertTrue("Base cache size should be non-negative", stats.getFileBaseCacheSize() >= 0);
		assertTrue("Total files should be non-negative", stats.getTotalCachedFiles() >= 0);
	}

	/**
	 * 测试带进度回调的手动重建功能
	 * 验证进度回调能够正确报告重建进度
	 */
	public void testManualRebuildWithProgress() throws InterruptedException {
		java.util.concurrent.atomic.AtomicInteger lastProgress = new java.util.concurrent.atomic.AtomicInteger(-1);
		java.util.List<Integer> progressUpdates = new java.util.ArrayList<>();
		
		// 执行带进度回调的重建
		filter.manualRebuild(count -> {
			lastProgress.set(count);
			progressUpdates.add(count);
		});
		
		Thread.sleep(1000); // 等待重建完成
		
		// 验证重建方法执行成功（即使项目为空，也应该调用回调）
		assertTrue("Progress callback should be called at least once", lastProgress.get() >= 0);
		
		// 如果有进度更新，验证进度是递增的
		if (progressUpdates.size() > 1) {
			for (int i = 1; i < progressUpdates.size(); i++) {
				assertTrue("Progress should be non-decreasing", 
					progressUpdates.get(i) >= progressUpdates.get(i - 1));
			}
		}
		
		// 验证最终进度与实际索引文件数一致
		int totalFiles = filter.getTotalCachedFiles();
		assertTrue("Final progress should match total files", 
			lastProgress.get() >= 0 && lastProgress.get() == totalFiles);
		
		// 验证路径检测功能仍然正常
		List<FileLinkMatch> results = filter.detectPaths("Error in test.java:10");
		assertNotNull("Detection should return non-null result", results);
	}

	/**
	 * 测试配置变更触发的重建会被防抖合并
	 * 验证短时间内多次变更只会触发一次重建
	 */
	public void testConfigChangedDebouncesReloads() throws Exception {
		waitForReloadsToQuiesce(500, 5000);

		long baselineTime = rebuildWithProgress("baseline", true, 5000);
		waitForReloadsToQuiesce(500, 5000);

		AtomicInteger progressCalls = new AtomicInteger();
		CompletableFuture<Void> future = scheduleReloadForTest(
			"config changed: debounce",
			count -> progressCalls.incrementAndGet(),
			false
		);

		filter.configChanged(AwesomeConsoleConfigListener.ConfigChangeType.SEARCH_FILES_CHANGED);
		filter.configChanged(AwesomeConsoleConfigListener.ConfigChangeType.FILE_TYPES_CHANGED);
		filter.configChanged(AwesomeConsoleConfigListener.ConfigChangeType.SEARCH_CLASSES_CHANGED);

		future.get(5000, TimeUnit.MILLISECONDS);
		assertTrue("Progress callback should be invoked", progressCalls.get() > 0);

		long rebuiltTime = filter.getIndexStatistics().getLastRebuildTime();
		assertTrue("Rebuild time should advance", rebuiltTime > baselineTime);

		waitForReloadsToQuiesce(800, 5000);
		long finalTime = filter.getIndexStatistics().getLastRebuildTime();
		assertEquals("Debounced reloads should coalesce into a single rebuild", rebuiltTime, finalTime);
	}

	/**
	 * 测试清除缓存功能
	 * 验证清除缓存后索引为空，且能自动重建
	 */
	public void testClearCache() throws InterruptedException {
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
		
		// 验证统计信息也被重置（含忽略计数，否则扫描总数会残留上一轮忽略数）
		AwesomeLinkFilter.IndexStatistics stats = filter.getIndexStatistics();
		assertEquals("Statistics should show 0 files", 0, stats.getTotalCachedFiles());
		assertEquals("Statistics should show 0 file cache", 0, stats.getFileCacheSize());
		assertEquals("Statistics should show 0 base cache", 0, stats.getFileBaseCacheSize());
		assertEquals("Clear must reset ignored count with the maps", 0, stats.getIgnoredFiles());
		assertEquals("Cleared index has nothing scanned", 0, stats.getScannedFiles());
		assertFalse("Cleared index must not keep ignore statistics", stats.hasIgnoreStatistics());
		assertEquals("Last rebuild time should be cleared", 0, stats.getLastRebuildTime());
		
		// 验证清除后路径检测仍然可以工作（会触发自动重建）
		List<FileLinkMatch> results = filter.detectPaths("Error in test.java:10");
		assertNotNull("Detection should return non-null result", results);
		Thread.sleep(500);
		
		// 验证索引状态（可能已自动重建，也可能仍为空）
		int filesAfterDetection = filter.getTotalCachedFiles();
		assertTrue("File count should be non-negative", filesAfterDetection >= 0);
	}

	/**
	 * 验证异步初始化完成前 lastRebuildTime 为 0，whenCacheReady 之后才完成首次重建。
	 * 覆盖设置页打开时读到「0 files indexed」的竞态。
	 */
	public void testWhenCacheReadyAfterAsyncInit() throws Exception {
		AwesomeLinkFilter fresh = new AwesomeLinkFilter(getProject());
		Disposer.register(getTestRootDisposable(), fresh);

		assertTrue("before 契约不可跳过：构造后 init 必须仍在途，否则抢跑",
				fresh.isCacheBuilding() || fresh.isReloadScheduledOrRunning());
		AwesomeLinkFilter.IndexStatistics before = fresh.getIndexStatistics();
		assertEquals("Last rebuild time should be 0 before init completes", 0, before.getLastRebuildTime());
		assertEquals("File cache should be empty before init completes", 0, before.getTotalCachedFiles());

		fresh.whenCacheReady().get(10, TimeUnit.SECONDS);
		assertFalse("Cache should not be building after whenCacheReady", fresh.isCacheBuilding());
		assertTrue("Cache should be initialized", fresh.isCacheInitialized());
		assertTrue("Last rebuild time should be set after init",
				fresh.getIndexStatistics().getLastRebuildTime() > 0);
	}

	/**
	 * 验证 Clear 之后 whenCacheReady 立即返回，不会无限等待，统计保持为 0。
	 */
	public void testWhenCacheReadyAfterClearDoesNotWaitForever() throws Exception {
		filter.whenCacheReady().get(10, TimeUnit.SECONDS);
		filter.clearCache();

		assertFalse("Clear should not leave a building state", filter.isCacheBuilding());
		assertFalse("Cache should not be initialized after clear", filter.isCacheInitialized());
		filter.whenCacheReady().get(2, TimeUnit.SECONDS);
		assertEquals("Cleared cache should stay empty", 0, filter.getTotalCachedFiles());
		assertEquals("Cleared cache should reset last rebuild time",
				0, filter.getIndexStatistics().getLastRebuildTime());
	}

	public void testClearInvalidatesRunningAndQueuedReloads() throws Exception {
		filter.whenCacheReady().get(10, TimeUnit.SECONDS);
		CompletableFuture<Void> atSwap = new CompletableFuture<>();
		CompletableFuture<Void> release = new CompletableFuture<>();
		filter.beforeCacheSwapHook = () -> {
			atSwap.complete(null);
			release.orTimeout(10, TimeUnit.SECONDS).join();
		};
		try {
			CompletableFuture<Void> running = filter.scheduleReloadAsync("running", null, true);
			atSwap.get(10, TimeUnit.SECONDS);
			CompletableFuture<Void> queued = filter.scheduleReloadAsync("queued", null, false);
			CompletableFuture<Void> ready = filter.whenCacheReady();
			filter.clearCache();
			assertTrue(queued.isCancelled());
			ready.get(2, TimeUnit.SECONDS);
			assertFalse(filter.isReloadScheduledOrRunning());
			release.complete(null);
			Assert.assertThrows(CancellationException.class, () -> running.get(10, TimeUnit.SECONDS));
			assertFalse(filter.isCacheInitialized());
			assertEquals(0, filter.getIndexStatistics().getLastRebuildTime());
		} finally {
			filter.beforeCacheSwapHook = null;
			release.complete(null);
		}
	}

	public void testClearDiscardsOldFailureButKeepsNewRequest() throws Exception {
		myFixture.addFileToProject("reload/clear.ts", "export {};");
		filter.whenCacheReady().get(10, TimeUnit.SECONDS);
		waitForReloadsToQuiesce(500, 5000);
		CompletableFuture<Void> scanning = new CompletableFuture<>();
		CompletableFuture<Void> release = new CompletableFuture<>();
		filter.reloadSnapshotExclusion = file -> {
			scanning.complete(null);
			release.orTimeout(10, TimeUnit.SECONDS).join();
			throw storageFailure("cleared reload");
		};
		try {
			CompletableFuture<Void> old = filter.scheduleReloadAsync("old", null, true);
			scanning.get(10, TimeUnit.SECONDS);
			filter.clearCache();
			filter.reloadSnapshotExclusion = null;
			CompletableFuture<Void> next = filter.scheduleReloadAsync("after clear", null, true);
			CompletableFuture<Void> ready = filter.whenCacheReady();
			assertFalse(ready.isDone());
			release.complete(null);
			Assert.assertThrows(CancellationException.class, () -> old.get(10, TimeUnit.SECONDS));
			next.get(10, TimeUnit.SECONDS);
			ready.get(2, TimeUnit.SECONDS);
			assertTrue(filter.isCacheInitialized());
		} finally {
			filter.reloadSnapshotExclusion = null;
			release.complete(null);
		}
	}

	public void testIncompleteRootsAbortReloadBeforeSwap() throws Exception {
		AtomicInteger failAt = new AtomicInteger();
		UncheckedIOException failure = storageFailure("incomplete roots");
		AwesomeLinkFilter live = new AwesomeLinkFilter(getProject()) {
			@Override
			List<String> collectRootPaths(Stream<VirtualFile> roots) {
				if (failAt.get() > 0 && failAt.decrementAndGet() == 0) {
					roots = Stream.concat(roots, Stream.generate(() -> { throw failure; }));
				}
				return super.collectRootPaths(roots);
			}
		};
		try {
			live.whenCacheReady().get(10, TimeUnit.SECONDS);
			AtomicInteger swaps = new AtomicInteger();
			live.beforeCacheSwapHook = swaps::incrementAndGet;
			// 分别在排除根和内容根收集结束前抛出异常。
			for (int i : new int[]{1, 2}) {
				failAt.set(i);
				CompletableFuture<Void> reload = live.scheduleReloadAsync("incomplete roots", null, true);
				ExecutionException thrown = Assert.assertThrows(ExecutionException.class,
						() -> reload.get(10, TimeUnit.SECONDS));
				assertSame(failure, thrown.getCause());
				assertTrue(live.isCacheInitialized());
				assertEquals(0, swaps.get());
			}
		} finally {
			Disposer.dispose(live);
		}
	}

	/** 遍历中的平台存储故障必须使整轮失败，不能把残缺的临时缓存发布为成功。 */
	public void testStorageFailureDuringIterationPreservesPreviousIndex() throws Exception {
		myFixture.addFileToProject("reload/keep-on-failure.ts", "export {};\n");
		filter.scheduleReloadAsync("baseline", null, true).get(10, TimeUnit.SECONDS);
		waitForReloadsToQuiesce(500, 5000);
		int previousCount = filter.getTotalCachedFiles();
		assertTrue(previousCount > 0);
		long previousTime = filter.getIndexStatistics().getLastRebuildTime();
		UncheckedIOException failure = storageFailure("file traversal");
		filter.reloadSnapshotExclusion = file -> { throw failure; };
		try {
			CompletableFuture<Void> reload = filter.scheduleReloadAsync("storage failure", null, true);
			ExecutionException thrown = Assert.assertThrows(ExecutionException.class,
					() -> reload.get(10, TimeUnit.SECONDS));
			assertSame(failure, thrown.getCause());
			assertTrue(filter.isCacheInitialized());
			assertEquals(previousCount, filter.getTotalCachedFiles());
			assertEquals(previousTime, filter.getIndexStatistics().getLastRebuildTime());
			CompletableFuture<Void> idle = filter.whenCacheReady();
			assertTrue("空闲时仍须保留失败状态", idle.isCompletedExceptionally());
			assertEquals(failure.getMessage(), idle.exceptionNow().getMessage());
			assertFalse("查询失败状态不应触发重试", filter.isReloadScheduledOrRunning());
		} finally {
			filter.reloadSnapshotExclusion = null;
		}
		filter.scheduleReloadAsync("retry", null, true).get(10, TimeUnit.SECONDS);
		assertTrue(filter.getIndexStatistics().getLastRebuildTime() > previousTime);
		filter.whenCacheReady().get(2, TimeUnit.SECONDS);
	}

	/**
	 * 验证空闲时 whenCacheReady 不会额外触发重建。
	 */
	public void testWhenCacheReadyDoesNotTriggerExtraRebuild() throws Exception {
		filter.whenCacheReady().get(10, TimeUnit.SECONDS);
		long firstRebuildTime = filter.getIndexStatistics().getLastRebuildTime();
		assertTrue("Cache should have been rebuilt at least once", firstRebuildTime > 0);

		filter.whenCacheReady().get(2, TimeUnit.SECONDS);
		assertEquals("Idle whenCacheReady should not rebuild",
				firstRebuildTime, filter.getIndexStatistics().getLastRebuildTime());
	}

	/**
	 * 验证实时进度监听器在重建过程中会被调用（含最终进度），即使没有 schedule 回调。
	 */
	public void testLiveProgressListenerFiresDuringReload() throws Exception {
		myFixture.addFileToProject("r34/keep.ts", "export {};\n");
		AtomicInteger listenerCalls = new AtomicInteger();
		AtomicInteger lastProcessed = new AtomicInteger(-1);
		AtomicInteger lastIndexed = new AtomicInteger(-1);
		AtomicInteger lastIgnored = new AtomicInteger(-1);
		Consumer<AwesomeLinkFilter.ReloadProgress> listener = progress -> {
			listenerCalls.incrementAndGet();
			lastProcessed.set(progress.getProcessedCount());
			lastIndexed.set(progress.getIndexedCount());
			lastIgnored.set(progress.getIgnoredCount());
			assertTrue("Indexed count should be non-negative", progress.getIndexedCount() >= 0);
			assertTrue("Ignored count should be non-negative", progress.getIgnoredCount() >= 0);
		};
		filter.addReloadProgressListener(listener);
		try {
			filter.scheduleReloadAsync("progress listener", null, true).get(10, TimeUnit.SECONDS);
			assertTrue("Live progress listener should be invoked", listenerCalls.get() > 0);
			AwesomeLinkFilter.IndexStatistics stats = filter.getIndexStatistics();
			assertTrue("夹具须使扫描数>0，否则终态全 0 无法锁 publish",
					stats.getScannedFiles() > 0);
			assertEquals("终态 processed 应对齐 scanned",
					stats.getScannedFiles(), lastProcessed.get());
			assertEquals("终态 indexed 应对齐 matched",
					stats.getMatchedFiles(), lastIndexed.get());
			assertEquals("终态 ignored 应对齐 IndexStatistics",
					stats.getIgnoredFiles(), lastIgnored.get());
		} finally {
			filter.removeReloadProgressListener(listener);
		}
	}

	/**
	 * 验证重建已经开始后仍能挂接监听器（设置页中途打开的场景）。
	 */
	public void testLiveProgressListenerAttachesAfterReloadStarted() throws Exception {
		filter.whenCacheReady().get(10, TimeUnit.SECONDS);
		assertFalse("挂接前应先空闲，再开二次 rebuild", filter.isReloadScheduledOrRunning());

		CountDownLatch arrivedAtSwap = new CountDownLatch(1);
		CountDownLatch releaseSwap = new CountDownLatch(1);
		filter.beforeCacheSwapHook = () -> {
			arrivedAtSwap.countDown();
			try {
				if (!releaseSwap.await(10, TimeUnit.SECONDS)) {
					throw new IllegalStateException("Timed out waiting to release cache swap");
				}
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				throw new IllegalStateException(e);
			}
		};

		AtomicInteger lateCalls = new AtomicInteger();
		Consumer<AwesomeLinkFilter.ReloadProgress> lateListener = progress -> lateCalls.incrementAndGet();
		try {
			CompletableFuture<Void> reload = filter.scheduleReloadAsync("r28 mid-attach", null, true);
			assertTrue("应先进入 reloadInProgress/swap 窗口", arrivedAtSwap.await(10, TimeUnit.SECONDS));
			assertTrue("中途挂接前 rebuild 必须仍在途", filter.isReloadScheduledOrRunning());

			filter.addReloadProgressListener(lateListener);
			assertTrue("重建已开始后挂接必须立即回放进行中快照", lateCalls.get() > 0);

			releaseSwap.countDown();
			reload.get(10, TimeUnit.SECONDS);
		} finally {
			releaseSwap.countDown();
			filter.beforeCacheSwapHook = null;
			filter.removeReloadProgressListener(lateListener);
		}
	}

	/**
	 * 已挂接监听在每一轮重建开始必须先收到 (0,0,0)；防抖排队尚未 reloadInProgress 时挂接不得回放上一轮终态。
	 */
	public void testExistingProgressListenerReceivesZeroAtEachReloadStart() throws Exception {
		myFixture.addFileToProject("r15/keep.ts", "export {};\n");
		filter.manualRebuild();
		filter.whenCacheReady().get(10, TimeUnit.SECONDS);
		assertFalse("第一轮结束后应空闲", filter.isReloadScheduledOrRunning());

		List<AwesomeLinkFilter.ReloadProgress> snapshots = new CopyOnWriteArrayList<>();
		Consumer<AwesomeLinkFilter.ReloadProgress> listener = snapshots::add;
		filter.addReloadProgressListener(listener);
		try {
			assertEquals("空闲挂接不得回放终态", 0, snapshots.size());

			filter.scheduleReloadAsync("r15 second", null, true).get(10, TimeUnit.SECONDS);
			Assert.assertFalse("第二轮应发布进度", snapshots.isEmpty());
			AwesomeLinkFilter.ReloadProgress first = snapshots.get(0);
			Assert.assertEquals("第二轮第一条必须是起步 0", 0, first.getProcessedCount());
			Assert.assertEquals(0, first.getIndexedCount());
			Assert.assertEquals(0, first.getIgnoredCount());
			Assert.assertTrue(
					"第二轮随后应有非零进度，否则 (0,0,0) 无法与空项目终态区分",
					snapshots.stream().anyMatch(p ->
							p.getProcessedCount() > 0 || p.getIndexedCount() > 0)
			);

			filter.whenCacheReady().get(10, TimeUnit.SECONDS);
			assertFalse(filter.isReloadScheduledOrRunning());

			AtomicInteger debounceAttachCalls = new AtomicInteger();
			filter.scheduleReloadAsync("r15 debounce", null, false);
			Assert.assertTrue(
					"防抖排队后应显示 scheduled",
					filter.isReloadScheduledOrRunning()
			);
			filter.addReloadProgressListener(progress -> debounceAttachCalls.incrementAndGet());
			Assert.assertEquals(
					"防抖间隙尚未 reloadInProgress 时挂接不得回放上一轮终态",
					0,
					debounceAttachCalls.get()
			);
			filter.whenCacheReady().get(10, TimeUnit.SECONDS);
		} finally {
			filter.removeReloadProgressListener(listener);
		}
	}

	/**
	 * 验证空闲时挂接监听不会回放上一次终态，避免点 Rebuild 先闪旧进度。
	 */
	public void testIdleProgressListenerDoesNotReplayFinishedSnapshot() throws Exception {
		filter.whenCacheReady().get(10, TimeUnit.SECONDS);
		assertFalse("Reload should be idle after init", filter.isReloadScheduledOrRunning());

		AtomicInteger idleCalls = new AtomicInteger();
		Consumer<AwesomeLinkFilter.ReloadProgress> idleListener = progress -> idleCalls.incrementAndGet();
		filter.addReloadProgressListener(idleListener);
		try {
			assertEquals("Idle attach must not replay the previous finished snapshot", 0, idleCalls.get());
		} finally {
			filter.removeReloadProgressListener(idleListener);
		}
	}

	/**
	 * 验证首次初始化之后，后续 rebuild 期间 isReloadScheduledOrRunning 为 true，
	 * 设置页才能挂上进度而不是停在 Not initialized。
	 */
	public void testSecondaryReloadIsVisibleToSettingsPage() throws Exception {
		filter.whenCacheReady().get(10, TimeUnit.SECONDS);
		assertTrue("Cache should be initialized before secondary reload", filter.isCacheInitialized());
		assertFalse("First-init building flag should be false after init", filter.isCacheBuilding());

		CountDownLatch arrivedAtSwap = new CountDownLatch(1);
		CountDownLatch releaseSwap = new CountDownLatch(1);
		filter.beforeCacheSwapHook = () -> {
			arrivedAtSwap.countDown();
			try {
				if (!releaseSwap.await(10, TimeUnit.SECONDS)) {
					throw new IllegalStateException("Timed out waiting to release cache swap");
				}
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				throw new IllegalStateException(e);
			}
		};

		AtomicInteger progressCalls = new AtomicInteger();
		Consumer<AwesomeLinkFilter.ReloadProgress> listener = progress -> progressCalls.incrementAndGet();
		filter.addReloadProgressListener(listener);
		try {
			CompletableFuture<Void> reload = filter.scheduleReloadAsync("secondary reload", null, true);
			assertTrue("二次 reload 应进入 swap 窗口", arrivedAtSwap.await(10, TimeUnit.SECONDS));
			assertTrue("设置页可见性必须看 flag，不得 || isDone()",
					filter.isReloadScheduledOrRunning());
			releaseSwap.countDown();
			reload.get(10, TimeUnit.SECONDS);
			assertTrue("Secondary reload should publish progress to live listeners", progressCalls.get() > 0);
		} finally {
			releaseSwap.countDown();
			filter.beforeCacheSwapHook = null;
			filter.removeReloadProgressListener(listener);
			filter.whenCacheReady().get(10, TimeUnit.SECONDS);
			assertFalse("Reload should be idle after secondary reload", filter.isReloadScheduledOrRunning());
		}
	}

	/**
	 * rebuild 窗口内真实 VFS after() 必须把 create 记入 unabsorbed，swap 后仍能解析。
	 * 禁止 addToLiveFileCache，禁止等二次全量把旧实现救绿。
	 */
	public void testVfsCreateDuringReloadIsRecordedByAfter() throws Exception {
		filter.whenCacheReady().get(10, TimeUnit.SECONDS);
		String relativePath = "vfs-after-delta/unique-created-file-xyz123.ts";

		CountDownLatch arrivedAtSwap = new CountDownLatch(1);
		CountDownLatch releaseSwap = new CountDownLatch(1);
		filter.reloadSnapshotExclusion = file ->
				file.getPath().replace('\\', '/').endsWith(relativePath);
		filter.beforeCacheSwapHook = () -> {
			arrivedAtSwap.countDown();
			try {
				if (!releaseSwap.await(10, TimeUnit.SECONDS)) {
					throw new IllegalStateException("Timed out waiting to release cache swap");
				}
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				throw new IllegalStateException(e);
			}
		};
		try {
			CompletableFuture<Void> reload = filter.scheduleReloadAsync("reload before after()", null, true);
			Assert.assertTrue("Reload should reach swap hook", arrivedAtSwap.await(10, TimeUnit.SECONDS));

			PsiFile createdPsi = myFixture.addFileToProject(relativePath, "export {};\n");
			VirtualFile created = createdPsi.getVirtualFile();
			PlatformTestUtil.waitWithEventsDispatching(
					() -> "Timed out waiting for after() to record unabsorbed add",
					() -> filter.isUnabsorbedAdd(created),
					10_000
			);

			releaseSwap.countDown();
			reload.get(10, TimeUnit.SECONDS);

			List<VirtualFile> resolved = filter.resolveCachedFilesForPath(relativePath);
			Assert.assertFalse(
					"File created via VFS after() during reload must survive stale snapshot swap",
					resolved.isEmpty()
			);
			Assert.assertTrue(
					resolved.get(0).getPath().replace('\\', '/').endsWith(relativePath)
			);
		} finally {
			releaseSwap.countDown();
			filter.beforeCacheSwapHook = null;
			filter.reloadSnapshotExclusion = null;
		}
	}

	/**
	 * 同批 needsFullRebuild（rename/move）不得把已分类的 create 丢掉。
	 */
	public void testClassifiedCreateWithFullRebuildStillJoinsDelta() throws Exception {
		filter.whenCacheReady().get(10, TimeUnit.SECONDS);
		String relativePath = "vfs-mixed-rebuild/unique-created-file-xyz123.ts";
		PsiFile createdPsi = myFixture.addFileToProject(relativePath, "export {};\n");
		VirtualFile created = createdPsi.getVirtualFile();
		filter.whenCacheReady().get(10, TimeUnit.SECONDS);
		waitForReloadsToQuiesce(500, 5000);

		CountDownLatch arrivedAtSwap = new CountDownLatch(1);
		CountDownLatch releaseSwap = new CountDownLatch(1);
		filter.reloadSnapshotExclusion = file ->
				file.getPath().replace('\\', '/').endsWith(relativePath);
		filter.beforeCacheSwapHook = () -> {
			arrivedAtSwap.countDown();
			try {
				if (!releaseSwap.await(10, TimeUnit.SECONDS)) {
					throw new IllegalStateException("Timed out waiting to release cache swap");
				}
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				throw new IllegalStateException(e);
			}
		};
		try {
			CompletableFuture<Void> reload = filter.scheduleReloadAsync("mixed full rebuild", null, true);
			Assert.assertTrue("Reload should reach swap hook", arrivedAtSwap.await(10, TimeUnit.SECONDS));

			filter.dispatchClassifiedVfsChanges(List.of(created), List.of(), true);
			PlatformTestUtil.waitWithEventsDispatching(
					() -> "Timed out waiting for mixed-batch create to enter unabsorbed adds",
					() -> filter.isUnabsorbedAdd(created),
					10_000
			);

			releaseSwap.countDown();
			reload.get(10, TimeUnit.SECONDS);

			List<VirtualFile> resolved = filter.resolveCachedFilesForPath(relativePath);
			Assert.assertFalse(
					"Create classified alongside needsFullRebuild must join the stale snapshot",
					resolved.isEmpty()
			);
		} finally {
			releaseSwap.countDown();
			filter.beforeCacheSwapHook = null;
			filter.reloadSnapshotExclusion = null;
		}
	}

	/** 内存文件不会额外触发 VFS 通知，也不会被全量扫描自行补回。 */
	private static VirtualFile vfsDeltaFile(String name) {
		return new com.intellij.testFramework.LightVirtualFile(name);
	}

	public void testClearDiscardsQueuedVfsTasksButKeepsNewEvents() throws Exception {
		filter.whenCacheReady().get(10, TimeUnit.SECONDS);
		VirtualFile old = vfsDeltaFile("before-clear.ts");
		VirtualFile current = vfsDeltaFile("after-clear.ts");
		Runnable oldCreate = filter.createVfsUpdateTask(List.of(old), List.of(), false);
		Runnable oldDelete = filter.createVfsUpdateTask(List.of(), List.of(current), false);
		Runnable oldRename = filter.createVfsUpdateTask(List.of(), List.of(), true);

		filter.clearCache();
		oldCreate.run();
		oldRename.run();
		assertFalse("旧新增不能写回增量", filter.isUnabsorbedAdd(old));
		assertEquals(0, filter.getTotalCachedFiles());
		assertFalse("旧重命名不能重新排队全量", filter.isReloadScheduledOrRunning());
		assertFalse(filter.isCacheInitialized());

		filter.createVfsUpdateTask(List.of(current), List.of(), false).run();
		filter.whenCacheReady().get(10, TimeUnit.SECONDS);
		assertTrue("清空后的新事件仍应触发重建", filter.isCacheInitialized());
		oldDelete.run();
		assertFalse("新索引就绪后旧删除仍须失效", filter.isUnabsorbedDelete(current));
		assertTrue(filter.isUnabsorbedAdd(current));
		assertEquals(List.of(current), filter.resolveCachedFilesForPath(".../" + current.getName()));
	}

	public void testDisposeDiscardsQueuedVfsChanges() throws Exception {
		filter.whenCacheReady().get(10, TimeUnit.SECONDS);
		VirtualFile added = vfsDeltaFile("disposed-create.ts");
		VirtualFile deleted = vfsDeltaFile("disposed-delete.ts");
		Runnable queued = filter.createVfsUpdateTask(List.of(added), List.of(deleted), false);
		filter.dispose();
		queued.run();
		assertFalse(filter.isUnabsorbedAdd(added));
		assertFalse(filter.isUnabsorbedDelete(deleted));
		assertEquals(0, filter.getTotalCachedFiles());
		assertFalse(filter.isReloadScheduledOrRunning());
	}

	public void testCreateOnlyVfsBatchHonorsIgnorePatternOnFreshThread() throws Exception {
		filter.whenCacheReady().get(10, TimeUnit.SECONDS);
		AwesomeConsoleStorage storage = AwesomeConsoleStorage.getInstance();
		boolean originalUse = storage.useIgnorePattern;
		String originalPattern = storage.getIgnorePatternText();
		try {
			storage.useIgnorePattern = true;
			storage.setIgnorePatternText("^vfs-ignored\\.ts$");
			VirtualFile ignored = vfsDeltaFile("vfs-ignored.ts");
			VirtualFile kept = vfsDeltaFile("vfs-kept.ts");
			AwesomeLinkFilter.IndexStatistics before = filter.getIndexStatistics();
			Runnable queued = filter.createVfsUpdateTask(List.of(ignored, kept), List.of(), false);
			// 独立线程保证没有从上一轮重建继承已初始化的匹配器。
			CompletableFuture.runAsync(queued, Thread.ofPlatform()::start).get(10, TimeUnit.SECONDS);
			AwesomeLinkFilter.IndexStatistics after = filter.getIndexStatistics();
			assertEquals(before.getIgnoredFiles() + 1, after.getIgnoredFiles());
			assertEquals(before.getTotalCachedFiles() + 1, after.getTotalCachedFiles());
			assertEquals(List.of(kept), filter.resolveCachedFilesForPath(".../" + kept.getName()));
		} finally {
			storage.useIgnorePattern = originalUse;
			storage.setIgnorePatternText(originalPattern);
		}
	}

	/**
	 * 磁盘 memo 失效后，在飞 search 不得把旧闭合结果 put 回来。
	 * <p>
	 * 文件必须写在本用例独占、且未进 VFS 的目录里。Light 测试复用同一项目，
	 * 前面的 {@code addFileToProject("mod-a/...")} 会让 {@code mod-a} 被监视；
	 * 若再往该树下 {@code Files.writeString}，fileCache 可能抢先命中，
	 * 整条用例就走不到 {@code truncatedPathDiskCache} 的世代门闩。
	 */
	public void testTruncatedPathDiskCachePutRespectsGeneration() throws Exception {
		filter.whenCacheReady().get(10, TimeUnit.SECONDS);
		String basePath = getProject().getBasePath();
		Assert.assertNotNull("Test project base path should exist", basePath);
		String suffix = "pages/epoch/r44-hit.ts";
		String statLine = " .../" + suffix + " | 2";
		Path fileA = Path.of(basePath, "r44-epoch", suffix);
		Files.createDirectories(fileA.getParent());
		Files.writeString(fileA, "export const a = 1;\n");
		CountDownLatch arrivedAtPut = new CountDownLatch(1);
		CountDownLatch releasePut = new CountDownLatch(1);
		try {
			Assert.assertTrue(
					"Setup file must stay out of fileCache so the search goes through disk memo",
					filter.resolveCachedFilesForPath(suffix).isEmpty()
			);
			Assert.assertFalse(
					"First closed search should produce a hyperlink",
					filter.extractFileLinksFromLine(statLine, 0).isEmpty()
			);
			Assert.assertTrue(
					"Closed disk search should populate truncatedPathDiskCache",
					filter.isTruncatedPathDiskCached(suffix)
			);

			filter.beforeTruncatedPathDiskCachePut = () -> {
				arrivedAtPut.countDown();
				try {
					if (!releasePut.await(10, TimeUnit.SECONDS)) {
						throw new IllegalStateException("Timed out waiting to release disk cache put");
					}
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					throw new IllegalStateException(e);
				}
			};
			filter.clearCache();
			Thread searchThread = new Thread(
					() -> filter.extractFileLinksFromLine(statLine, 0),
					"truncated-path-disk-put"
			);
			searchThread.start();
			Assert.assertTrue("Search should reach put hook", arrivedAtPut.await(10, TimeUnit.SECONDS));
			Assert.assertFalse(
					"In-flight search must not have put yet",
					filter.isTruncatedPathDiskCached(suffix)
			);

			filter.clearCache();
			releasePut.countDown();
			searchThread.join(10_000);
			Assert.assertFalse("Search thread should finish", searchThread.isAlive());
			Assert.assertFalse(
					"Stale generation must not put the old closed result back",
					filter.isTruncatedPathDiskCached(suffix)
			);
		} finally {
			releasePut.countDown();
			filter.beforeTruncatedPathDiskCachePut = null;
			Files.deleteIfExists(fileA);
		}
	}

	public void testTruncatedPathDiskCacheIsBounded() throws Exception {
		filter.whenCacheReady().get(10, TimeUnit.SECONDS);
		int max = AwesomeLinkFilter.TRUNCATED_PATH_DISK_CACHE_MAX_ENTRIES;
		AwesomeLinkFilter.DiskSearchResult dummy = AwesomeLinkFilter.DiskSearchResult.of(
				List.of("/tmp/r43-memo"),
				AwesomeLinkFilter.DiskSearchStatus.EXHAUSTED
		);
		for (int i = 0; i < max + 1; i++) {
			filter.putTruncatedPathDiskCacheForTest("memo/" + i + ".ts", dummy);
		}
		Assert.assertFalse(
				"memo 触顶清空后旧 suffix 不得仍在表中",
				filter.isTruncatedPathDiskCached("memo/0.ts")
		);
		Assert.assertTrue(
				"memo 触顶清空后只保留刚写入的那条",
				filter.isTruncatedPathDiskCached("memo/" + max + ".ts")
		);
	}

	/**
	 * 增量写入 live cache 的文件，不得被一份不含该文件的 FileIndex snapshot 换表后永远消失。
	 * 这条锁 absorb/sticky；after() 记账由 {@link #testVfsCreateDuringReloadIsRecordedByAfter} 覆盖。
	 */
	public void testUnabsorbedVfsDeltaSurvivesStaleSnapshotSwap() throws Exception {
		filter.whenCacheReady().get(10, TimeUnit.SECONDS);
		assertFalse("Reload should be idle before TOCTOU fixture", filter.isReloadScheduledOrRunning());

		String relativePath = "vfs-swap-toctou/unique-created-file-xyz123.ts";
		PsiFile createdPsi = myFixture.addFileToProject(relativePath, "export {};\n");
		VirtualFile created = createdPsi.getVirtualFile();
		filter.whenCacheReady().get(10, TimeUnit.SECONDS);
		waitForReloadsToQuiesce(500, 5000);

		CountDownLatch arrivedAtSwap = new CountDownLatch(1);
		CountDownLatch releaseSwap = new CountDownLatch(1);
		filter.reloadSnapshotExclusion = file ->
				file.getPath().replace('\\', '/').endsWith(relativePath);
		filter.beforeCacheSwapHook = () -> {
			arrivedAtSwap.countDown();
			try {
				if (!releaseSwap.await(10, TimeUnit.SECONDS)) {
					throw new IllegalStateException("Timed out waiting to release cache swap");
				}
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				throw new IllegalStateException(e);
			}
		};
		try {
			CompletableFuture<Void> reload = filter.scheduleReloadAsync("toctou swap", null, true);
			Assert.assertTrue("Reload should reach swap hook", arrivedAtSwap.await(10, TimeUnit.SECONDS));

			// 保持 exclusion：本轮 snapshot 已建完，清不掉；且避免第二次全量把旧实现救绿。
			filter.addToLiveFileCache(created);

			releaseSwap.countDown();
			reload.get(10, TimeUnit.SECONDS);

			List<VirtualFile> resolved = filter.resolveCachedFilesForPath(relativePath);
			Assert.assertFalse(
					"Incrementally accepted file must survive a stale FileIndex snapshot swap",
					resolved.isEmpty()
			);
			Assert.assertTrue(
					resolved.get(0).getPath().replace('\\', '/').endsWith(relativePath)
			);
		} finally {
			releaseSwap.countDown();
			filter.beforeCacheSwapHook = null;
			filter.reloadSnapshotExclusion = null;
			filter.whenCacheReady().get(10, TimeUnit.SECONDS);
		}
	}

	public void testQueuedIgnoredCreateAfterReloadIsCountedOnce() throws Exception {
		AwesomeConsoleStorage storage = AwesomeConsoleStorage.getInstance();
		boolean originalUse = storage.useIgnorePattern;
		String originalPattern = storage.getIgnorePatternText();
		String name = "queued-ignored-create.ts";
		CompletableFuture<Runnable> queued = new CompletableFuture<>();
		try {
			storage.useIgnorePattern = true;
			storage.setIgnorePatternText("^queued-ignored-create\\.ts$");
			AwesomeLinkFilter live = new AwesomeLinkFilter(getProject()) {
				@Override
				void dispatchClassifiedVfsChanges(List<VirtualFile> added, List<VirtualFile> deleted, boolean rebuild) {
					// 截留真实创建事件在提交时生成的任务，只控制它何时执行。
					if (added.stream().anyMatch(file -> name.equals(file.getName()))) {
						queued.complete(createVfsUpdateTask(added, deleted, rebuild));
					} else {
						super.dispatchClassifiedVfsChanges(added, deleted, rebuild);
					}
				}
			};
			Disposer.register(getTestRootDisposable(), live);
			live.whenCacheReady().get(10, TimeUnit.SECONDS);
			myFixture.addFileToProject(name, "export {};\n");
			Runnable create = queued.get(10, TimeUnit.SECONDS);
			live.scheduleReloadAsync("before queued create", null, true);
			live.whenCacheReady().get(10, TimeUnit.SECONDS);
			assertEquals("全量快照应已统计该文件", 1, live.getIndexStatistics().getIgnoredFiles());

			create.run();
			assertEquals("迟到的创建任务不能重复计数", 1, live.getIndexStatistics().getIgnoredFiles());
		} finally {
			storage.useIgnorePattern = originalUse;
			storage.setIgnorePatternText(originalPattern);
		}
	}

	/**
	 * 忽略的 unabsorbed add 不得与本轮 FileIndex 忽略统计重复计数。
	 */
	public void testIgnoredUnabsorbedAddIsCountedOnce() throws Exception {
		awesome.console.config.AwesomeConsoleStorage storage =
				awesome.console.config.AwesomeConsoleStorage.getInstance();
		boolean originalUse = storage.useIgnorePattern;
		String originalPattern = storage.getIgnorePatternText();
		CountDownLatch arrivedSeen = new CountDownLatch(1);
		CountDownLatch releaseSeen = new CountDownLatch(1);
		CountDownLatch arrivedMiss = new CountDownLatch(1);
		CountDownLatch releaseMiss = new CountDownLatch(1);
		AwesomeLinkFilter fresh = null;
		try {
			storage.useIgnorePattern = true;
			storage.setIgnorePatternText("r40-unique-ignored-xyz");
			fresh = new AwesomeLinkFilter(getProject());
			Disposer.register(getTestRootDisposable(), fresh);
			PsiFile createdPsi = myFixture.addFileToProject(
					"r40/r40-unique-ignored-xyz.ts", "export {};\n"
			);
			VirtualFile created = createdPsi.getVirtualFile();
			fresh.manualRebuild();
			fresh.whenCacheReady().get(10, TimeUnit.SECONDS);
			int afterFirst = fresh.getIndexStatistics().getIgnoredFiles();
			Assert.assertTrue("忽略文件应计入统计", afterFirst >= 1);

			fresh.beforeCacheSwapHook = () -> {
				arrivedSeen.countDown();
				try {
					if (!releaseSeen.await(10, TimeUnit.SECONDS)) {
						throw new IllegalStateException("Timed out waiting to release seen-swap");
					}
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					throw new IllegalStateException(e);
				}
			};
			CompletableFuture<Void> seenReload = fresh.scheduleReloadAsync("r40 seen", null, true);
			Assert.assertTrue(arrivedSeen.await(10, TimeUnit.SECONDS));
			fresh.addToLiveFileCache(created);
			releaseSeen.countDown();
			seenReload.get(10, TimeUnit.SECONDS);
			Assert.assertEquals(
					"快照已统计则 absorb 不得再加一次",
					afterFirst,
					fresh.getIndexStatistics().getIgnoredFiles()
			);

			fresh.reloadSnapshotExclusion = file -> file.equals(created);
			fresh.beforeCacheSwapHook = () -> {
				arrivedMiss.countDown();
				try {
					if (!releaseMiss.await(10, TimeUnit.SECONDS)) {
						throw new IllegalStateException("Timed out waiting to release miss-swap");
					}
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					throw new IllegalStateException(e);
				}
			};
			CompletableFuture<Void> missReload = fresh.scheduleReloadAsync("r40 miss", null, true);
			Assert.assertTrue(arrivedMiss.await(10, TimeUnit.SECONDS));
			fresh.addToLiveFileCache(created);
			releaseMiss.countDown();
			missReload.get(10, TimeUnit.SECONDS);
			Assert.assertEquals(
					"快照未见时仍须补计一次",
					afterFirst,
					fresh.getIndexStatistics().getIgnoredFiles()
			);
		} finally {
			releaseSeen.countDown();
			releaseMiss.countDown();
			if (fresh != null) {
				fresh.beforeCacheSwapHook = null;
				fresh.reloadSnapshotExclusion = null;
			}
			storage.useIgnorePattern = originalUse;
			storage.setIgnorePatternText(originalPattern);
		}
	}

	/**
	 * dispose 必须清 unabsorbed，且在飞 reload 不得把 snapshot 写回已释放实例。
	 */
	public void testDisposePreventsInFlightReloadFromSwappingCache() throws Exception {
		myFixture.addFileToProject("r13/keep.ts", "export {};\n");
		filter.manualRebuild();
		filter.whenCacheReady().get(10, TimeUnit.SECONDS);
		Assert.assertTrue("重建完成后缓存不应为空", filter.getTotalCachedFiles() > 0);

		CountDownLatch arrivedAtSwap = new CountDownLatch(1);
		CountDownLatch releaseSwap = new CountDownLatch(1);
		filter.beforeCacheSwapHook = () -> {
			arrivedAtSwap.countDown();
			try {
				if (!releaseSwap.await(10, TimeUnit.SECONDS)) {
					throw new IllegalStateException("Timed out waiting to release cache swap");
				}
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				throw new IllegalStateException(e);
			}
		};
		try {
			CompletableFuture<Void> reload = filter.scheduleReloadAsync("r13 dispose", null, true);
			Assert.assertTrue("Reload should reach swap hook", arrivedAtSwap.await(10, TimeUnit.SECONDS));
			CompletableFuture<Void> waiting = filter.whenCacheReady();
			filter.dispose();
			Assert.assertEquals("dispose 后缓存应为空", 0, filter.getTotalCachedFiles());
			assertTrue("释放时应取消现有等待者", waiting.isCancelled());
			assertFalse("已释放实例不应再显示重建中", filter.isReloadScheduledOrRunning());
			boolean cancelledImmediately = filter.whenCacheReady().isCancelled();
			releaseSwap.countDown();
			Assert.assertThrows(CancellationException.class, () -> reload.get(10, TimeUnit.SECONDS));
			assertTrue("dispose 后的新就绪请求应立即取消，不应等待在飞重建退出", cancelledImmediately);
			assertTrue("在飞重建退出后也不能将已释放实例报告为就绪", filter.whenCacheReady().isCancelled());
			Assert.assertEquals(
					"在飞 reload 不得把 snapshot 写回已 dispose 的实例",
					0,
					filter.getTotalCachedFiles()
			);
		} finally {
			releaseSwap.countDown();
			filter.beforeCacheSwapHook = null;
		}
	}

	/**
	 * 测试获取缓存大小功能
	 * 验证各种缓存大小统计方法返回正确的值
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
		
		// 验证统计信息与单独方法返回值一致
		AwesomeLinkFilter.IndexStatistics stats = filter.getIndexStatistics();
		assertEquals("Statistics file cache should match", 
			fileCacheSize, stats.getFileCacheSize());
		assertEquals("Statistics base cache should match", 
			fileBaseCacheSize, stats.getFileBaseCacheSize());
		assertEquals("Statistics total files should match", 
			totalFiles, stats.getTotalCachedFiles());
	}

	/**
	 * 测试获取索引统计信息功能
	 * 验证IndexStatistics对象包含完整且正确的统计信息
	 */
	public void testGetIndexStatistics() throws InterruptedException {
		// 执行手动重建以确保有完整的统计信息
		filter.manualRebuild();
		Thread.sleep(1000);
		
		// 获取统计信息
		AwesomeLinkFilter.IndexStatistics stats = filter.getIndexStatistics();
		
		// 验证统计对象不为空
		assertNotNull("Statistics should not be null", stats);
		
		// 验证基本统计信息（非负数）
		assertTrue("Total files should be non-negative", stats.getTotalCachedFiles() >= 0);
		assertTrue("File cache size should be non-negative", stats.getFileCacheSize() >= 0);
		assertTrue("Base cache size should be non-negative", stats.getFileBaseCacheSize() >= 0);
		
		// 验证重建时间信息
		assertTrue("Last rebuild time should be set", stats.getLastRebuildTime() > 0);
		assertTrue("Rebuild duration should be non-negative", stats.getLastRebuildDuration() >= 0);
		
		// 验证重建时间的合理性（应该在最近）
		long now = System.currentTimeMillis();
		long timeSinceRebuild = now - stats.getLastRebuildTime();
		assertTrue("Rebuild time should be recent", timeSinceRebuild < 10000); // 10秒内
		
		// 验证统计信息的一致性
		assertEquals("Total files should match", 
			stats.getTotalCachedFiles(), filter.getTotalCachedFiles());
		assertEquals("File cache size should match", 
			stats.getFileCacheSize(), filter.getFileCacheSize());
		assertEquals("File base cache size should match", 
			stats.getFileBaseCacheSize(), filter.getFileBaseCacheSize());
		
		// 验证统计信息的逻辑关系
		assertTrue("Total files should >= file cache size", 
			stats.getTotalCachedFiles() >= stats.getFileCacheSize());
		assertTrue("File cache size should >= base cache size", 
			stats.getFileCacheSize() >= stats.getFileBaseCacheSize());
		assertEquals("Matched files should equal cached files",
			stats.getTotalCachedFiles(), stats.getMatchedFiles());
		assertEquals("Scanned files should be cached plus ignored",
			stats.getMatchedFiles() + stats.getIgnoredFiles(), stats.getScannedFiles());
	}

	/**
	 * 验证 IndexStatistics 口径：缓存数即匹配数，扫描总数为匹配+忽略。
	 * 进度条百分比必须以扫描总数为分母，不能再用缓存数减忽略数。
	 */
	public void testIndexStatisticsTreatsCachedFilesAsMatched() {
		AwesomeLinkFilter.IndexStatistics mixed = new AwesomeLinkFilter.IndexStatistics(80, 70, 80, 20, 0, 0);
		assertEquals(80, mixed.getTotalCachedFiles());
		assertEquals(80, mixed.getMatchedFiles());
		assertEquals(20, mixed.getIgnoredFiles());
		assertEquals(100, mixed.getScannedFiles());
		assertEquals("匹配百分比分母必须是扫描总数", 80, mixed.getMatchedPercentage());
		assertEquals("忽略百分比分母必须是扫描总数", 20, mixed.getIgnoredPercentage());
		assertEquals("匹配+忽略百分比应互补为 100", 100,
			mixed.getMatchedPercentage() + mixed.getIgnoredPercentage());

		AwesomeLinkFilter.IndexStatistics allIgnored = new AwesomeLinkFilter.IndexStatistics(0, 0, 0, 50, 0, 0);
		assertEquals(0, allIgnored.getMatchedFiles());
		assertEquals(50, allIgnored.getScannedFiles());
		assertEquals(0, allIgnored.getMatchedPercentage());
		assertEquals(100, allIgnored.getIgnoredPercentage());

		AwesomeLinkFilter.IndexStatistics ignoredExceedsCached = new AwesomeLinkFilter.IndexStatistics(50, 40, 50, 200, 0, 0);
		assertEquals("忽略多于缓存时匹配数仍是缓存数，不能减成 0", 50, ignoredExceedsCached.getMatchedFiles());
		assertEquals(20, ignoredExceedsCached.getMatchedPercentage());
		assertEquals(80, ignoredExceedsCached.getIgnoredPercentage());
		assertTrue("忽略占比不得超过 100", ignoredExceedsCached.getIgnoredPercentage() <= 100);

		// 全部忽略是重建完成后的合法态，不能和 Clear 后的全 0 快照混为一谈
		AwesomeLinkFilter.IndexStatistics cleared = new AwesomeLinkFilter.IndexStatistics(0, 0, 0, 0, 0, 0);
		assertEquals(0, cleared.getScannedFiles());
		assertFalse(cleared.hasIgnoreStatistics());
		assertEquals(0, cleared.getMatchedPercentage());
		assertEquals(0, cleared.getIgnoredPercentage());
	}

	public void testIgnoredCountAdjustsByCacheMembership() throws Exception {
		filter.whenCacheReady().get(10, TimeUnit.SECONDS);
		AwesomeConsoleStorage storage = AwesomeConsoleStorage.getInstance();
		boolean originalUse = storage.useIgnorePattern;
		String originalPattern = storage.getIgnorePatternText();
		try {
			storage.useIgnorePattern = true;
			storage.setIgnorePatternText("^ignored-");
			VirtualFile first = vfsDeltaFile("ignored-first.ts");
			VirtualFile second = vfsDeltaFile("ignored-second.ts");
			int before = filter.getIndexStatistics().getIgnoredFiles();
			filter.processPublishedAdditions(List.of(first, first, second));
			assertEquals(before + 2, filter.getIndexStatistics().getIgnoredFiles());

			// 删除必须依据已发布的文件身份，不能按当前配置重新猜测。
			storage.useIgnorePattern = false;
			filter.processPublishedDeletions(List.of(first, first));
			assertEquals("重复删除不能扣掉另一个文件", before + 1, filter.getIndexStatistics().getIgnoredFiles());
			filter.dispose();
			assertEquals("释放时应丢弃忽略集合", 0, filter.getIndexStatistics().getIgnoredFiles());
		} finally {
			storage.useIgnorePattern = originalUse;
			storage.setIgnorePatternText(originalPattern);
		}
	}

	/**
	 * 删除从未索引的非内容文件不得误减忽略数；
	 * 确曾忽略的内容文件仍应递减；命中缓存的匹配文件删除不得改计数。
	 */
	public void testDeletingNonContentFileDoesNotDecreaseIgnoredCount() throws Exception {
		awesome.console.config.AwesomeConsoleStorage storage =
				awesome.console.config.AwesomeConsoleStorage.getInstance();
		boolean originalUse = storage.useIgnorePattern;
		String originalPattern = storage.getIgnorePatternText();
		AwesomeLinkFilter fresh = null;
		String basePath = getProject().getBasePath();
		Assert.assertNotNull("测试项目 basePath 应存在", basePath);
		Path excludedDir = Path.of(basePath, "r41-build");
		Path outsiderPath = excludedDir.resolve("r41-outsider.txt");
		try {
			storage.useIgnorePattern = true;
			// 非内容夹具也要命中忽略正则，否则只锁住「不匹配正则」那一半。
			storage.setIgnorePatternText("r41-canary-ignored|r41-outsider");
			fresh = new AwesomeLinkFilter(getProject());
			Disposer.register(getTestRootDisposable(), fresh);

			PsiFile canaryPsi = myFixture.addFileToProject(
					"r41/r41-canary-ignored.ts", "export {};\n");
			VirtualFile canary = canaryPsi.getVirtualFile();
			PsiFile matchedPsi = myFixture.addFileToProject(
					"r41/r41-matched-keep.ts", "export {};\n");
			VirtualFile matched = matchedPsi.getVirtualFile();

			fresh.manualRebuild();
			fresh.whenCacheReady().get(10, TimeUnit.SECONDS);
			waitForReloadsToQuiesce(300, 5000);
			int canaryIgnored = fresh.getIndexStatistics().getIgnoredFiles();
			Assert.assertTrue("夹具必须包含已忽略的文件", canaryIgnored >= 1);
			Assert.assertFalse(
					"匹配文件应在缓存中",
					fresh.resolveCachedFilesForPath("r41/r41-matched-keep.ts").isEmpty()
			);

			Files.createDirectories(excludedDir);
			Files.writeString(outsiderPath, "not-in-content\n");
			VirtualFile outsider = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(outsiderPath);
			Assert.assertNotNull("非内容文件应进入 VFS", outsider);
			String normalizedBase = basePath.replace('\\', '/');
			if (!normalizedBase.endsWith("/")) {
				normalizedBase += "/";
			}
			Assert.assertTrue(
					"非内容文件仍在 basePath 下，删除才会走进 filesToDelete",
					outsider.getPath().replace('\\', '/').startsWith(normalizedBase)
			);
			Assert.assertFalse(
					"夹具必须在 content 外，且文件名命中忽略正则",
					ProjectFileIndex.getInstance(getProject()).isInContent(outsider)
			);

			AwesomeLinkFilter waitFresh = fresh;
			WriteAction.runAndWait(() -> outsider.delete(this));
			PlatformTestUtil.waitWithEventsDispatching(
					() -> "等待非内容文件删除进入 unabsorbedDeletes",
					() -> waitFresh.isUnabsorbedDelete(outsider),
					10_000
			);
			Assert.assertEquals(
					"删除非内容文件不得误减忽略计数",
					canaryIgnored,
					fresh.getIndexStatistics().getIgnoredFiles()
			);

			// Light 内容文件在 temp://，delete 的 basePath 前缀对不上；直接走精准删除分支。
			fresh.processPublishedDeletions(List.of(canary));
			Assert.assertEquals(
					"确曾忽略的内容文件删除仍应递减",
					canaryIgnored - 1,
					fresh.getIndexStatistics().getIgnoredFiles()
			);

			int afterIgnoredDelete = fresh.getIndexStatistics().getIgnoredFiles();
			fresh.processPublishedDeletions(List.of(matched));
			Assert.assertEquals(
					"命中缓存的匹配文件删除不得改忽略计数",
					afterIgnoredDelete,
					fresh.getIndexStatistics().getIgnoredFiles()
			);
		} finally {
			storage.useIgnorePattern = originalUse;
			storage.setIgnorePatternText(originalPattern);
			Files.deleteIfExists(outsiderPath);
			try {
				if (Files.exists(excludedDir)) {
					Files.delete(excludedDir);
				}
			} catch (Exception ignored) {
				// 排除根可能仍被模块占用
			}
		}
	}

	/**
	 * 同一批 VFS 事件里父目录已被删除时，VFileCreateEvent.getFile() 因父目录失效返回 null。
	 * 此时不得再对失效父目录调用 findChild：读锁下 VirtualDirectoryImpl.handleInvalidDirectory
	 * 会抛 InvalidVirtualFileAccessException，被 after() 记成 error 上报到 Marketplace。
	 */
	public void testVfsCreateEventUnderDeletedParentDoesNotAccessInvalidDirectory() throws Exception {
		VirtualFile goneParent = WriteAction.computeAndWait(
				() -> myFixture.getTempDirFixture().findOrCreateDir("r45-gone-parent"));
		WriteAction.runAndWait(() -> goneParent.delete(this));
		Assert.assertFalse("夹具：父目录应已失效", goneParent.isValid());

		VFileCreateEvent createEvent = new VFileCreateEvent(
				this, goneParent, "R45Child.java", false, null, null, null);
		Assert.assertNull("夹具：父目录失效时平台 getFile() 返回 null", createEvent.getFile());

		// BulkFileListener.after 在写锁下派发，必须在写锁内重放才能复现 handleInvalidDirectory 抛出。
		// app 级 VFS_CHANGES 伪造发布会撞上平台 AsyncEventSupport，故直接驱动本插件监听器。
		AwesomeLinkFilter.FileCacheUpdateListener listener = filter.new FileCacheUpdateListener();
		WriteAction.runAndWait(() -> listener.after(List.of(createEvent)));

		Assert.assertTrue(
				"失效父目录下的创建事件不应登记为新增文件",
				filter.resolveCachedFilesForPath("r45-gone-parent/R45Child.java").isEmpty()
		);
	}

	/**
	 * 对应 Marketplace 上报（File.exists(path)=true）：本机目录在 VFS 中被删除后又在磁盘上被重建
	 * （构建清理输出目录、git checkout 等），create 事件仍持有旧的失效父目录实例。
	 * 监听器不得对其 findChild，也不得在 after() 里刷新磁盘去追新目录；新目录交给后续 refresh 事件。
	 */
	public void testVfsCreateEventUnderRecreatedLocalParentDoesNotAccessInvalidDirectory() throws Exception {
		Path root = Files.createTempDirectory("r45-recreated");
		Path parentPath = root.resolve("out");
		Path childPath = parentPath.resolve("R45Child.java");
		try {
			Files.createDirectories(parentPath);
			VirtualFile staleParent = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(parentPath);
			Assert.assertNotNull("夹具：本机父目录应进入 VFS", staleParent);
			Assert.assertEquals("夹具：必须是 file 协议", "file", staleParent.getFileSystem().getProtocol());
			WriteAction.runAndWait(() -> staleParent.delete(this));
			Files.createDirectories(parentPath);
			Files.writeString(childPath, "class R45Child {}\n");
			Assert.assertFalse("夹具：旧父目录实例应已失效", staleParent.isValid());
			Assert.assertTrue("夹具：与上报一致，磁盘上父目录仍存在", Files.isDirectory(parentPath));

			VFileCreateEvent createEvent = new VFileCreateEvent(
					this, staleParent, "R45Child.java", false, null, null, null);
			AwesomeLinkFilter.FileCacheUpdateListener listener = filter.new FileCacheUpdateListener();
			WriteAction.runAndWait(() -> listener.after(List.of(createEvent)));

			Assert.assertTrue(
					"失效父目录下的创建事件不应登记为新增文件",
					filter.resolveCachedFilesForPath("out/R45Child.java").isEmpty()
			);
		} finally {
			Files.deleteIfExists(childPath);
			Files.deleteIfExists(parentPath);
			Files.deleteIfExists(root);
			LocalFileSystem.getInstance().refreshNioFiles(List.of(root));
		}
	}

	/**
	 * Clear 必须把忽略计数和缓存一起清掉。
	 * 否则 scanned = 0 + 过时忽略数，进度条会把空索引画成「全部忽略」。
	 */
	public void testClearCacheResetsIgnoreStatistics() throws Exception {
		awesome.console.config.AwesomeConsoleStorage storage =
				awesome.console.config.AwesomeConsoleStorage.getInstance();
		boolean originalUseIgnorePattern = storage.useIgnorePattern;
		String originalIgnorePattern = storage.getIgnorePatternText();
		try {
			myFixture.addFileToProject("r30/keep.ts", "export {};\n");
			storage.useIgnorePattern = true;
			storage.setIgnorePatternText(".");
			// 立即重建，避免防抖导致 whenCacheReady 在任务入队前就返回
			filter.scheduleReloadAsync("test ignore-all for clear", null, true)
					.get(10, TimeUnit.SECONDS);

			AwesomeLinkFilter.IndexStatistics before = filter.getIndexStatistics();
			assertTrue("夹具文件必须被扫描到，scanned=" + before.getScannedFiles(),
					before.getScannedFiles() > 0);
			assertTrue("Ignore-all rebuild should record ignored files, ignored="
							+ before.getIgnoredFiles(),
					before.getIgnoredFiles() > 0);

			filter.clearCache();
			AwesomeLinkFilter.IndexStatistics after = filter.getIndexStatistics();
			assertEquals("Cached files must be 0 after clear", 0, after.getTotalCachedFiles());
			assertEquals("Ignored count must reset with the cache", 0, after.getIgnoredFiles());
			assertEquals("Scanned total must be 0 after clear", 0, after.getScannedFiles());
			assertFalse("Clear must not look like all-ignored", after.hasIgnoreStatistics());
			assertEquals("Rebuild timestamp must reset", 0, after.getLastRebuildTime());
			assertEquals(0, after.getMatchedPercentage());
			assertEquals(0, after.getIgnoredPercentage());
		} finally {
			storage.useIgnorePattern = originalUseIgnorePattern;
			storage.setIgnorePatternText(originalIgnorePattern);
			filter.scheduleReloadAsync("restore ignore pattern after clear test", null, true)
					.get(10, TimeUnit.SECONDS);
		}
	}

	/**
	 * 测试线程安全性
	 * 验证多线程并发访问索引管理API时不会出现异常
	 */
	public void testThreadSafety() throws InterruptedException {
		// 触发索引初始化
		filter.detectPaths("Error in test.java:10");
		Thread.sleep(500);
		
		// 创建多个线程并发访问索引API
		Thread[] threads = new Thread[10];
		final java.util.concurrent.atomic.AtomicInteger errorCount = new java.util.concurrent.atomic.AtomicInteger(0);
		
		for (int i = 0; i < 10; i++) {
			threads[i] = new Thread(() -> {
				try {
					for (int j = 0; j < 5; j++) {
						// 并发读取操作
						filter.getFileCacheSize();
						filter.getTotalCachedFiles();
						filter.getFileBaseCacheSize();
						filter.getIndexStatistics();
						
						// 短暂休眠
						Thread.sleep(10);
					}
				} catch (Exception e) {
					errorCount.incrementAndGet();
					e.printStackTrace();
				}
			});
			threads[i].start();
		}
		
		// 等待所有线程完成
		for (Thread thread : threads) {
			thread.join(5000);
		}
		
		// 验证没有发生错误
		assertEquals("No errors should occur during concurrent access", 0, errorCount.get());
		
		// 验证索引仍然正常工作
		List<FileLinkMatch> results = filter.detectPaths("Error in test.java:10");
		assertNotNull("Detection should return non-null result", results);
		assertTrue("File count should be non-negative", filter.getTotalCachedFiles() >= 0);
	}

	/**
	 * 测试重建后功能验证
	 * 验证手动重建索引后，所有路径检测功能仍然正常工作
	 */
	public void testFunctionalityAfterRebuild() throws InterruptedException {
		// 测试重建前的功能
		List<FileLinkMatch> before1 = filter.detectPaths("Error in test.java:10");
		List<FileLinkMatch> before2 = filter.detectPaths("File: src/main/java/App.java:20");
		assertNotNull("Detection should work before rebuild", before1);
		assertNotNull("Detection should work before rebuild", before2);
		
		// 执行手动重建
		filter.manualRebuild();
		Thread.sleep(1000);
		
		// 验证重建后所有功能仍然正常
		List<FileLinkMatch> after1 = filter.detectPaths("Error in test.java:10");
		List<FileLinkMatch> after2 = filter.detectPaths("File: src/main/java/App.java:20");
		assertNotNull("Detection should work after rebuild", after1);
		assertNotNull("Detection should work after rebuild", after2);
		
		// 测试各种路径格式
		assertNotNull(filter.detectPaths("Error in src/test/resources/file1.java:5"));
		assertNotNull(filter.detectPaths("File: ./build.gradle:10"));
		assertNotNull(filter.detectPaths("Path: ../README.md"));
		
		// 测试带行列号的路径
		assertNotNull(filter.detectPaths("Error at test.java:10:5"));
		assertNotNull(filter.detectPaths("File: src/main.java:20:10"));
		
		// 验证URL检测不受影响
		assertURLDetection("Visit https://example.com", "https://example.com");
		assertURLDetection("Download from ftp://server.com/file.zip", "ftp://server.com/file.zip");
		
		// 验证索引统计信息正常
		AwesomeLinkFilter.IndexStatistics stats = filter.getIndexStatistics();
		assertNotNull("Statistics should not be null", stats);
		assertTrue("File count should be non-negative", stats.getTotalCachedFiles() >= 0);
	}

	public void testClearStaysEmptyUntilNewRebuildRequest() throws Exception {
		String path = "reload/after-clear.ts";
		myFixture.addFileToProject(path, "export {};");
		filter.scheduleReloadAsync("baseline", null, true).get(10, TimeUnit.SECONDS);
		assertFalse(filter.resolveCachedFilesForPath(path).isEmpty());
		filter.clearCache();
		assertFalse(filter.detectPaths(path).isEmpty());
		assertFalse(filter.isReloadScheduledOrRunning());
		assertEquals(0, filter.getTotalCachedFiles());
		filter.manualRebuild();
		filter.whenCacheReady().get(10, TimeUnit.SECONDS);
		assertFalse(filter.resolveCachedFilesForPath(path).isEmpty());
	}

	private long rebuildWithProgress(String reason, boolean immediate, long timeoutMs) throws Exception {
		AtomicInteger progressCalls = new AtomicInteger();
		CompletableFuture<Void> future = scheduleReloadForTest(
			reason,
			count -> progressCalls.incrementAndGet(),
			immediate
		);
		future.get(timeoutMs, TimeUnit.MILLISECONDS);
		assertTrue("Progress callback should be invoked", progressCalls.get() > 0);
		return filter.getIndexStatistics().getLastRebuildTime();
	}

	private CompletableFuture<Void> scheduleReloadForTest(
			String reason,
			Consumer<Integer> progressCallback,
			boolean immediate
	) {
		return filter.scheduleReloadAsync(reason, progressCallback, immediate);
	}

	private void waitForReloadsToQuiesce(long stableMs, long timeoutMs) {
		final long[] lastRebuildTime = {filter.getIndexStatistics().getLastRebuildTime()};
		final long[] stableStart = {System.currentTimeMillis()};
		int timeout = (int) Math.min(Integer.MAX_VALUE, timeoutMs);

		PlatformTestUtil.waitWithEventsDispatching(
			() -> "Timed out waiting for reloads to quiesce",
			() -> {
				long current = filter.getIndexStatistics().getLastRebuildTime();
				if (current != lastRebuildTime[0]) {
					lastRebuildTime[0] = current;
					stableStart[0] = System.currentTimeMillis();
				}
				return System.currentTimeMillis() - stableStart[0] >= stableMs;
			},
			timeout
		);
	}

	private void assertApplyFilterHasNoLinks(@NotNull String line) {
		Filter.Result result = filter.applyFilter(line, line.length());
		Assert.assertNotNull("applyFilter 对无链行仍应返回 Result", result);
		Assert.assertTrue("不应上链: " + line, result.getResultItems().isEmpty());
	}

	/**
	 * 删除本用例创建的文件，再由内向外尝试删除空目录。
	 * 目录非空（项目里原先就有内容）则保留，不往上强删。
	 */
	private static void deleteCreatedPathTree(@NotNull Path file, Path... dirsInnermostFirst) {
		try {
			Files.deleteIfExists(file);
		} catch (IOException ignored) {
		}
		for (Path dir : dirsInnermostFirst) {
			try {
				Files.deleteIfExists(dir);
			} catch (DirectoryNotEmptyException ignored) {
				return;
			} catch (IOException ignored) {
				return;
			}
		}
	}

	/** 断言解析出的超链接指向以 suffix 结尾的文件，而不是「有链即可」。 */
	private void assertSingleHyperlinkEndsWith(List<Filter.ResultItem> links, String suffix) {
		Assert.assertFalse("Expected a hyperlink", links.isEmpty());
		Assert.assertNotNull("Hyperlink info should be present", links.get(0).getHyperlinkInfo());
		Assert.assertTrue(
				"Expected SingleFileFileHyperlinkInfo, got " + links.get(0).getHyperlinkInfo().getClass().getName(),
				links.get(0).getHyperlinkInfo() instanceof SingleFileFileHyperlinkInfo
		);
		String path = ((SingleFileFileHyperlinkInfo) links.get(0).getHyperlinkInfo()).getFilePath()
				.replace('\\', '/');
		Assert.assertTrue("Expected hyperlink to end with " + suffix + ", got: " + path, path.endsWith(suffix));
	}

	private void assertHyperlinkRange(
			Filter.ResultItem link,
			@NotNull String line,
			@NotNull String expectedText
	) {
		int expectedStart = line.indexOf(expectedText);
		Assert.assertTrue("Expected text should appear in the line: " + expectedText, expectedStart >= 0);
		Assert.assertEquals(
				"Hyperlink should start at the cited path",
				expectedStart,
				link.getHighlightStartOffset()
		);
		Assert.assertEquals(
				"Hyperlink should cover only the cited path",
				expectedStart + expectedText.length(),
				link.getHighlightEndOffset()
		);
	}

	// ========== Go语言测试用例 ==========

	/**
	 * 测试Go语言的panic堆栈跟踪格式
	 * Go的panic堆栈格式：文件路径:行号 +偏移量
	 */
	public void testGoPanicStackTrace() {
		System.out.println("Go panic stack trace format:");
		
		// 测试Go堆栈跟踪中的文件路径和行号
		assertPathDetection(
			"	/usr/local/go/src/runtime/panic.go:969 +0x166",
			"/usr/local/go/src/runtime/panic.go:969",
			969
		);
		
		assertPathDetection(
			"	/home/user/project/main.go:42 +0x1a5",
			"/home/user/project/main.go:42",
			42
		);
		
		// 测试相对路径的Go文件
		assertPathDetection(
			"	src/handlers/user.go:156 +0x2b",
			"src/handlers/user.go:156",
			156
		);
		
		// 测试Windows路径的Go文件
		assertPathDetection(
			"	C:\\Users\\dev\\project\\main.go:25 +0x45",
			"C:\\Users\\dev\\project\\main.go:25",
			25
		);
	}

	/**
	 * 测试Go编译器错误格式
	 * Go编译器错误格式：文件路径:行号:列号: 错误信息
	 */
	public void testGoCompilerError() {
		System.out.println("Go compiler error format:");
		
		// 测试标准的Go编译错误格式（带行号和列号）
		assertPathDetection(
			"./main.go:15:2: undefined: fmt",
			"./main.go:15:2",
			15, 2
		);
		
		assertPathDetection(
			"src/handlers/user.go:42:10: syntax error: unexpected newline, expecting comma or }",
			"src/handlers/user.go:42:10",
			42, 10
		);
		
		// 测试绝对路径的Go编译错误
		assertPathDetection(
			"/home/user/project/main.go:100:5: cannot use x (type int) as type string",
			"/home/user/project/main.go:100:5",
			100, 5
		);
		
		// 测试Windows路径的Go编译错误
		assertPathDetection(
			"C:\\project\\src\\main.go:20:15: missing return at end of function",
			"C:\\project\\src\\main.go:20:15",
			20, 15
		);
	}

	/**
	 * 测试Go测试框架输出格式
	 * Go test输出格式：--- FAIL: TestName (0.00s) 文件路径:行号: 错误信息
	 */
	public void testGoTestOutput() {
		System.out.println("Go test output format:");
		
		// 测试Go test失败输出
		assertPathDetection(
			"--- FAIL: TestUserHandler (0.01s)",
			"TestUserHandler"
		);
		
		assertPathDetection(
			"    user_test.go:45: Expected 200, got 404",
			"user_test.go:45",
			45
		);
		
		assertPathDetection(
			"    /home/user/project/handlers/user_test.go:78: assertion failed",
			"/home/user/project/handlers/user_test.go:78",
			78
		);
		
		// 测试相对路径的测试文件
		assertPathDetection(
			"    ./tests/integration_test.go:123: connection timeout",
			"./tests/integration_test.go:123",
			123
		);
	}

	/**
	 * 测试Go模块路径格式
	 * Go模块路径格式：包路径/文件名:行号
	 */
	public void testGoModulePath() {
		System.out.println("Go module path format:");
		
		// 测试Go模块路径
		assertPathDetection(
			"github.com/user/project/handlers/user.go:42",
			"github.com/user/project/handlers/user.go:42",
			42
		);
		
		assertPathDetection(
			"internal/database/connection.go:156:10",
			"internal/database/connection.go:156:10",
			156, 10
		);
		
		// 测试pkg目录下的文件
		assertPathDetection(
			"pkg/utils/helper.go:89",
			"pkg/utils/helper.go:89",
			89
		);
		
		// 测试cmd目录下的文件
		assertPathDetection(
			"cmd/server/main.go:25:5",
			"cmd/server/main.go:25:5",
			25, 5
		);
	}

	// ========== Ruby语言测试用例 ==========

	/**
	 * 测试Ruby异常堆栈跟踪格式
	 * Ruby堆栈格式：文件路径:行号:in `方法名'
	 */
	public void testRubyExceptionStackTrace() {
		System.out.println("Ruby exception stack trace format:");
		
		// 测试标准的Ruby异常堆栈格式
		assertPathDetection(
			"app/controllers/users_controller.rb:42:in `create'",
			"app/controllers/users_controller.rb:42",
			42
		);
		
		assertPathDetection(
			"/home/user/project/lib/helper.rb:156:in `process_data'",
			"/home/user/project/lib/helper.rb:156",
			156
		);
		
		// 测试相对路径的Ruby文件
		assertPathDetection(
			"./config/initializers/setup.rb:10:in `<top (required)>'",
			"./config/initializers/setup.rb:10",
			10
		);
		
		// 测试Windows路径的Ruby文件
		assertPathDetection(
			"C:\\Ruby\\project\\app\\models\\user.rb:89:in `validate'",
			"C:\\Ruby\\project\\app\\models\\user.rb:89",
			89
		);
	}

	/**
	 * 测试Ruby错误信息格式
	 * Ruby错误格式：文件路径:行号: 错误类型: 错误信息
	 */
	public void testRubyErrorMessage() {
		System.out.println("Ruby error message format:");
		
		// 测试Ruby语法错误
		assertPathDetection(
			"app/models/user.rb:25: syntax error, unexpected end-of-input",
			"app/models/user.rb:25",
			25
		);
		
		assertPathDetection(
			"/home/user/project/config/routes.rb:100: undefined method `resources'",
			"/home/user/project/config/routes.rb:100",
			100
		);
		
		// 测试Ruby运行时错误
		assertPathDetection(
			"lib/utils/parser.rb:45: warning: already initialized constant",
			"lib/utils/parser.rb:45",
			45
		);
		
		// 测试带列号的Ruby错误（较少见，但有些工具会输出）
		assertPathDetection(
			"app/controllers/api_controller.rb:78:10: error: undefined local variable",
			"app/controllers/api_controller.rb:78:10",
			78, 10
		);
	}

	/**
	 * 测试Ruby测试框架输出格式
	 * RSpec和Minitest的输出格式
	 */
	public void testRubyTestOutput() {
		System.out.println("Ruby test framework output format:");
		
		assertPathDetection(
			"# ./spec/models/user_spec.rb:42:in `block (3 levels) in <top (required)>'",
			"./spec/models/user_spec.rb:42",
			42
		);
		
		// 测试Minitest输出格式
		assertPathDetection(
			"test/models/user_test.rb:25:in `test_user_validation'",
			"test/models/user_test.rb:25",
			25
		);
		
		assertPathDetection(
			"test/integration/api_test.rb:156: Expected response to be a <200>, but was <404>",
			"test/integration/api_test.rb:156",
			156
		);
	}

	/**
	 * 测试Ruby Gem路径格式
	 * Ruby Gem中的文件路径格式
	 */
	public void testRubyGemPath() {
		System.out.println("Ruby Gem path format:");
		
		// 测试Gem路径
		assertPathDetection(
			"/usr/local/lib/ruby/gems/3.0.0/gems/rails-7.0.0/lib/action_controller.rb:100",
			"/usr/local/lib/ruby/gems/3.0.0/gems/rails-7.0.0/lib/action_controller.rb:100",
			100
		);
		
		assertPathDetection(
			"~/.rbenv/versions/3.0.0/lib/ruby/gems/3.0.0/gems/rspec-3.10.0/lib/rspec/core.rb:45",
			"~/.rbenv/versions/3.0.0/lib/ruby/gems/3.0.0/gems/rspec-3.10.0/lib/rspec/core.rb:45",
			45
		);
		
		// 测试bundler路径
		assertPathDetection(
			"vendor/bundle/ruby/3.0.0/gems/devise-4.8.0/lib/devise.rb:200",
			"vendor/bundle/ruby/3.0.0/gems/devise-4.8.0/lib/devise.rb:200",
			200
		);
	}

	// ========== PHP语言测试用例 ==========

	/**
	 * 测试PHP错误堆栈跟踪格式
	 * PHP堆栈格式：#序号 文件路径(行号): 方法调用
	 */
	public void testPhpErrorStackTrace() {
		System.out.println("PHP error stack trace format:");
		
		// 测试标准的PHP堆栈格式
		assertPathDetection(
			"#0 /var/www/html/index.php(42): Database->connect()",
			"/var/www/html/index.php(42)",
			42
		);
		
		assertPathDetection(
			"#1 /home/user/project/src/Controller/UserController.php(156): UserService->create()",
			"/home/user/project/src/Controller/UserController.php(156)",
			156
		);
		
		// 测试相对路径的PHP文件
		assertPathDetection(
			"#2 ./app/Models/User.php(89): validate()",
			"./app/Models/User.php(89)",
			89
		);
		
		// 测试Windows路径的PHP文件
		assertPathDetection(
			"#3 C:\\xampp\\htdocs\\project\\index.php(25): main()",
			"C:\\xampp\\htdocs\\project\\index.php(25)",
			25
		);
	}

	/**
	 * 测试PHP错误信息格式
	 * PHP错误格式：错误类型: 错误信息 in 文件路径 on line 行号
	 */
	public void testPhpErrorMessage() {
		System.out.println("PHP error message format:");
		
		// 测试PHP Fatal Error
		assertPathDetection(
			"Fatal error: Uncaught Error: Call to undefined function in /var/www/html/index.php on line 42",
			"/var/www/html/index.php"
		);
		
		assertPathDetection(
			"Fatal error: Class 'Database' not found in /home/user/project/src/Database.php on line 10",
			"/home/user/project/src/Database.php"
		);
		
		// 测试PHP Warning
		assertPathDetection(
			"Warning: Division by zero in /var/www/html/calculator.php on line 156",
			"/var/www/html/calculator.php"
		);
		
		// 测试PHP Notice
		assertPathDetection(
			"Notice: Undefined variable: user in /home/user/project/app/Controllers/UserController.php on line 89",
			"/home/user/project/app/Controllers/UserController.php"
		);
		
		// 测试PHP Parse Error
		assertPathDetection(
			"Parse error: syntax error, unexpected '}' in /var/www/html/config.php on line 25",
			"/var/www/html/config.php"
		);
	}

	/**
	 * 测试PHP异常格式
	 * PHP异常格式：Exception: 错误信息 in 文件路径:行号
	 */
	public void testPhpException() {
		System.out.println("PHP exception format:");
		
		// 测试标准的PHP异常格式
		assertPathDetection(
			"Exception: Database connection failed in /var/www/html/Database.php:42",
			"/var/www/html/Database.php:42",
			42
		);
		
		assertPathDetection(
			"RuntimeException: File not found in /home/user/project/src/FileHandler.php:156",
			"/home/user/project/src/FileHandler.php:156",
			156
		);
		
		// 测试自定义异常
		assertPathDetection(
			"InvalidArgumentException: Invalid user ID in ./app/Services/UserService.php:89",
			"./app/Services/UserService.php:89",
			89
		);
		
		// 测试PDOException
		assertPathDetection(
			"PDOException: SQLSTATE[42S02]: Base table or view not found in /var/www/html/models/User.php:200",
			"/var/www/html/models/User.php:200",
			200
		);
	}

	/**
	 * 测试PHP测试框架输出格式
	 * PHPUnit的输出格式
	 */
	public void testPhpTestOutput() {
		System.out.println("PHP test framework output format:");

		assertPathDetection(
			"/home/user/project/tests/UserTest.php:42",
			"/home/user/project/tests/UserTest.php:42",
			42
		);
		
		assertPathDetection(
			"/var/www/html/tests/DatabaseTest.php:156",
			"/var/www/html/tests/DatabaseTest.php:156",
			156
		);
	}

	/**
	 * 测试PHP Composer路径格式
	 * Composer vendor目录中的文件路径
	 */
	public void testPhpComposerPath() {
		System.out.println("PHP Composer path format:");
		
		// 测试vendor路径
		assertPathDetection(
			"Fatal error in /var/www/html/vendor/symfony/http-foundation/Response.php on line 100",
			"/var/www/html/vendor/symfony/http-foundation/Response.php"
		);
		
		assertPathDetection(
			"#0 /home/user/project/vendor/laravel/framework/src/Illuminate/Database/Connection.php(42): query()",
			"/home/user/project/vendor/laravel/framework/src/Illuminate/Database/Connection.php(42)",
			42
		);
		
		// 测试PSR-4自动加载路径
		assertPathDetection(
			"Exception in vendor/monolog/monolog/src/Monolog/Logger.php:200",
			"vendor/monolog/monolog/src/Monolog/Logger.php:200",
			200
		);
		
		// 测试Windows Composer路径
		assertPathDetection(
			"Warning in C:\\xampp\\htdocs\\project\\vendor\\guzzlehttp\\guzzle\\src\\Client.php on line 89",
			"C:\\xampp\\htdocs\\project\\vendor\\guzzlehttp\\guzzle\\src\\Client.php"
		);
	}

	/**
	 * 测试超长行的路径检测
	 * 验证在超长行（10000字符）中能够正确检测到文件路径
	 * 这个测试用于确保过滤器在处理大量文本时不会出现性能问题或崩溃
	 */
	public void testVeryLongLine() {
		System.out.println("Test very long line (10000 characters):");
		
		// 构造一个10000字符的超长行，其中包含文件路径
		StringBuilder longLine = new StringBuilder();
		
		// 添加前缀填充（约4000字符）
		for (int i = 0; i < 100; i++) {
			longLine.append("This is a very long line with lots of text. ");
		}
		
		// 在中间位置添加一个文件路径
		String filePath1 = "src/main/java/awesome/console/AwesomeLinkFilter.java:100:50";
		longLine.append("Error in ").append(filePath1).append(" - ");
		
		// 继续添加填充文本（约3000字符）
		for (int i = 0; i < 75; i++) {
			longLine.append("More text to make this line extremely long. ");
		}
		
		// 添加另一个文件路径
		String filePath2 = "/home/user/project/test/integration/TestCase.java:200:10";
		longLine.append("Also see ").append(filePath2).append(" for details. ");
		
		// 继续添加填充文本直到达到10000字符
		while (longLine.length() < 10000) {
			longLine.append("Additional padding text to reach 10000 characters. ");
		}
		
		// 确保长度至少为10000字符
		String testLine = longLine.toString();
		assertTrue("Line should be at least 10000 characters", testLine.length() >= 10000);
		
		System.out.println("Line length: " + testLine.length() + " characters");
		
		// 测试路径检测功能
		List<FileLinkMatch> results = filter.detectPaths(testLine);
		
		// 验证能够检测到路径
		assertNotNull("Detection should return non-null result", results);
		assertFalse("Should detect at least one path", results.isEmpty());
		
		// 验证检测到的路径
		List<String> detectedPaths = results.stream().map(it -> it.match).collect(Collectors.toList());
		System.out.println("Detected paths: " + detectedPaths);
		
		// 验证第一个路径被检测到
		boolean foundPath1 = detectedPaths.stream().anyMatch(p -> p.contains("AwesomeLinkFilter.java"));
		assertTrue("Should detect first file path", foundPath1);
		
		// 验证第二个路径被检测到
		boolean foundPath2 = detectedPaths.stream().anyMatch(p -> p.contains("TestCase.java"));
		assertTrue("Should detect second file path", foundPath2);
		
		// 测试带行号和列号的路径
		FileLinkMatch match1 = results.stream()
			.filter(m -> m.match.contains("AwesomeLinkFilter.java"))
			.findFirst()
			.orElse(null);
		
		if (match1 != null) {
			System.out.println("First match: " + match1.match + " at line " + match1.linkedRow + ", col " + match1.linkedCol);
			// 验证行号和列号（如果检测到）
			if (match1.linkedRow > 0) {
				assertEquals("Should detect correct line number", 100, match1.linkedRow);
			}
			if (match1.linkedCol > 0) {
				assertEquals("Should detect correct column number", 50, match1.linkedCol);
			}
		}
		
		// 测试性能：确保处理超长行不会超时
		long startTime = System.currentTimeMillis();
		filter.detectPaths(testLine);
		long endTime = System.currentTimeMillis();
		long duration = endTime - startTime;
		
		System.out.println("Processing time: " + duration + "ms");
		assertTrue("Processing should complete within 5 seconds", duration < 5000);
	}

	/**
	 * 测试极端超长行的路径检测
	 * 验证在极端情况下（50000字符）过滤器的稳定性
	 */
	public void testExtremelyLongLine() {
		System.out.println("Test extremely long line (50000 characters):");
		
		// 构造一个50000字符的极端超长行
		StringBuilder extremeLine = new StringBuilder();
		
		// 添加大量填充文本
		String padding = "Lorem ipsum dolor sit amet, consectetur adipiscing elit. ";
		while (extremeLine.length() < 25000) {
			extremeLine.append(padding);
		}
		
		// 在中间添加文件路径
		String filePath = "src/test/resources/data/config.json:500:25";
		extremeLine.append("Configuration error in ").append(filePath).append(". ");
		
		// 继续添加填充直到50000字符
		while (extremeLine.length() < 50000) {
			extremeLine.append(padding);
		}
		
		String testLine = extremeLine.toString();
		assertTrue("Line should be at least 50000 characters", testLine.length() >= 50000);
		
		System.out.println("Line length: " + testLine.length() + " characters");
		
		// 测试路径检测功能
		long startTime = System.currentTimeMillis();
		List<FileLinkMatch> results = filter.detectPaths(testLine);
		long endTime = System.currentTimeMillis();
		long duration = endTime - startTime;
		
		System.out.println("Processing time: " + duration + "ms");
		
		// 验证能够检测到路径
		assertNotNull("Detection should return non-null result", results);
		
		// 验证性能：即使是极端长度，也应该在合理时间内完成
		assertTrue("Processing should complete within 10 seconds", duration < 10000);
		
		// 如果检测到路径，验证其正确性
		if (!results.isEmpty()) {
			List<String> detectedPaths = results.stream().map(it -> it.match).collect(Collectors.toList());
			System.out.println("Detected paths: " + detectedPaths);
			
			boolean foundPath = detectedPaths.stream().anyMatch(p -> p.contains("config.json"));
			assertTrue("Should detect the file path", foundPath);
		}
	}

	/**
	 * 测试包含多个路径的超长行
	 * 验证在超长行中能够检测到多个文件路径
	 */
	public void testLongLineWithMultiplePaths() {
		System.out.println("Test long line with multiple paths:");
		
		// 构造一个包含多个路径的超长行（约15000字符）
		StringBuilder longLine = new StringBuilder();
		
		// 定义多个文件路径
		String[] filePaths = {
			"src/main/java/com/example/Controller.java:50:10",
			"src/main/java/com/example/Service.java:100:20",
			"src/main/java/com/example/Repository.java:150:30",
			"src/test/java/com/example/ControllerTest.java:200:40",
			"src/test/resources/application.properties:10:5"
		};
		
		// 在不同位置插入文件路径，中间用大量文本分隔
		for (int i = 0; i < filePaths.length; i++) {
			// 添加填充文本
			for (int j = 0; j < 50; j++) {
				longLine.append("This is padding text number ").append(j).append(". ");
			}
			
			// 添加文件路径
			longLine.append("Error occurred in file ").append(filePaths[i]).append(". ");
		}
		
		// 继续添加填充直到超过15000字符
		while (longLine.length() < 15000) {
			longLine.append("Additional text to increase line length. ");
		}
		
		String testLine = longLine.toString();
		assertTrue("Line should be at least 15000 characters", testLine.length() >= 15000);
		
		System.out.println("Line length: " + testLine.length() + " characters");
		
		// 测试路径检测功能
		List<FileLinkMatch> results = filter.detectPaths(testLine);
		
		// 验证能够检测到路径
		assertNotNull("Detection should return non-null result", results);
		assertFalse("Should detect at least one path", results.isEmpty());
		
		// 验证检测到的路径数量
		List<String> detectedPaths = results.stream().map(it -> it.match).collect(Collectors.toList());
		System.out.println("Detected " + detectedPaths.size() + " paths: " + detectedPaths);
		
		// 验证至少检测到大部分路径（可能不是全部，取决于过滤器的限制）
		assertTrue("Should detect multiple paths", detectedPaths.size() >= 3);
		
		// 验证特定路径被检测到
		boolean foundController = detectedPaths.stream().anyMatch(p -> p.contains("Controller.java"));
		boolean foundService = detectedPaths.stream().anyMatch(p -> p.contains("Service.java"));
		boolean foundRepository = detectedPaths.stream().anyMatch(p -> p.contains("Repository.java"));
		
		assertTrue("Should detect Controller.java", foundController);
		assertTrue("Should detect Service.java", foundService);
		assertTrue("Should detect Repository.java", foundRepository);
	}

	// ==================== PR#18: Windows 非法路径日志洪泛修复测试 ====================

	/**
	 * 测试包含 HTTP URL 的控制台输出不应将 URL 部分识别为文件路径
	 * PR#18 修复场景：URL 中的冒号在 Windows 上会导致 InvalidPathException
	 *
	 * @see <a href="https://github.com/github-2013/intellij-awesome-console-x/pull/18">PR#18</a>
	 */
	public void testUrlInConsoleShouldNotBeDetectedAsFilePath() {
		System.out.println("PR#18: URL in console output should not cause path detection errors");

		// HTTP URL 应被识别为 URL 而非文件路径
		List<URLLinkMatch> urlResults = filter.detectURLs("Loading http://localhost:4000/assets/css/app.css");
		assertFalse("HTTP URL should be detected as URL", urlResults.isEmpty());

		// HTTPS URL 同理
		List<URLLinkMatch> httpsResults = filter.detectURLs("Fetching https://cdn.example.com/bundle.js");
		assertFalse("HTTPS URL should be detected as URL", httpsResults.isEmpty());
	}

	/**
	 * 测试 WSL 路径拼接 URL 的场景不应导致异常
	 * 这是 PR#18 中报告的实际错误场景：
	 * //wsl.localhost/Ubuntu/home/user/dev/awesome\http://localhost:4000/assets/css/app.css
	 *
	 * @see <a href="https://github.com/github-2013/intellij-awesome-console-x/pull/18">PR#18</a>
	 */
	public void testWslPathConcatenatedWithUrlShouldNotCauseError() {
		System.out.println("PR#18: WSL path concatenated with URL should not cause errors");

		// 模拟 PR#18 中报告的实际错误场景
		String wslUrlLine = "//wsl.localhost/Ubuntu/home/user/dev/awesome\\http://localhost:4000/assets/css/app.css";

		// 不应抛出异常，即使无法检测到有效路径
		List<FileLinkMatch> pathResults = filter.detectPaths(wslUrlLine);
		// 只要不抛异常就算通过，结果可能为空也可能不为空
		assertNotNull("Detection should return non-null result", pathResults);

		// URL 部分应该被正确识别
		List<URLLinkMatch> urlResults = filter.detectURLs(wslUrlLine);
		assertNotNull("URL detection should return non-null result", urlResults);
	}

	/**
	 * 括号 / 方括号 / 单引号包裹的 http(s) URL 不能被当作文件路径。
	 * <p>
	 * Marketplace 异常：V8 堆栈帧 {@code at Foo (https://host/app/chunk-XXXX.js:1:2345)} 中，
	 * link 以 {@code (} 开头导致协议校验被绕过，{@code https://...} 作为相对路径拼到项目根，
	 * Windows 上 {@code File.toPath()} 抛 InvalidPathException。
	 */
	public void testBracketedUrlShouldNotBeDetectedAsFilePath() {
		String[] lines = {
				"    at Object.foo (https://contralto-coll-api.sdw-rec3.hm.dm.ad/contralto-coll/chunk-BVZJ3W2M.js:1:2345)",
				"Loaded [https://cdn.example.com/contralto-coll/chunk-W6SV2HEF.js:1:2]",
				"Fetching 'http://localhost:4200/contralto-coll/chunk-ABC.js'",
		};
		for (String line : lines) {
			for (FileLinkMatch match : filter.detectPaths(line)) {
				Assert.assertFalse("URL 不应被识别为文件路径: " + match.path + " in " + line,
						match.path.contains("://") || match.path.contains("chunk-"));
			}
			Assert.assertTrue("URL 仍应被 URL 识别: " + line,
					filter.detectURLs(line).stream().anyMatch(url -> url.match.contains("chunk-")));
		}
	}

	/**
	 * 括号包裹的 file: URL 仍应识别为文件，且协议前缀被剥掉，不能把 {@code file:} 留在路径里。
	 */
	public void testBracketedFileUrlStripsProtocol() {
		String line = "WARNING: Illegal reflective access by X (file:/src/test/resources/file1.java) to field Y";
		List<FileLinkMatch> results = filter.detectPaths(line).stream()
				.filter(match -> match.match.equals("file:/src/test/resources/file1.java"))
				.collect(Collectors.toList());
		Assert.assertEquals(1, results.size());
		Assert.assertEquals("/src/test/resources/file1.java", results.get(0).path);
	}

	/**
	 * 端到端：项目里存在同路径后缀的 chunk 文件时，括号 URL 也不能链到它。
	 * 精确相对路径分支会拿 match.path 拼已知根做磁盘复核，URL 混进来在 Windows 上会抛异常。
	 */
	public void testBracketedUrlDoesNotLinkProjectFileWithSameSuffix() throws Exception {
		myFixture.addFileToProject("contralto-coll/chunk-BVZJ3W2M.js", "export {}\n");
		filter.manualRebuild();
		waitForReloadsToQuiesce(500, 5000);

		Assert.assertFalse("完整相对路径应可链（cache canary）",
				filter.extractFileLinksFromLine("Error in contralto-coll/chunk-BVZJ3W2M.js", 0).isEmpty());
		Assert.assertTrue("括号内的 https URL 不得链到项目文件",
				filter.extractFileLinksFromLine(
						"    at loadChunk (https://contralto-coll-api.sdw-rec3.hm.dm.ad/contralto-coll/chunk-BVZJ3W2M.js:1:2345)",
						0).isEmpty());
	}

	/**
	 * 测试包含 Node.js 伪协议的控制台输出不应导致路径检测异常
	 * 如 node:fs, node:path 等在 Node.js 控制台中常见
	 *
	 * @see <a href="https://github.com/github-2013/intellij-awesome-console-x/pull/18">PR#18</a>
	 */
	public void testNodePseudoSchemeInConsoleShouldNotCauseError() {
		System.out.println("PR#18: Node.js pseudo-schemes should not cause path detection errors");

		String[] nodeSchemeLines = {
			"Error: Cannot find module 'node:fs'",
			"    at require (node:internal/modules/cjs/loader:1005:25)",
			"    at node:internal/main/run_main_module:28:49",
			"import { readFile } from 'node:fs/promises'",
			"const path = require('node:path')"
		};

		for (String line : nodeSchemeLines) {
			// 不应抛出异常
			List<FileLinkMatch> results = filter.detectPaths(line);
			assertNotNull("Detection should return non-null for: " + line, results);
		}
	}

	/**
	 * 测试包含 host:port 格式的控制台输出不应导致路径检测异常
	 * 如 localhost:3000, 127.0.0.1:8080 等
	 *
	 * @see <a href="https://github.com/github-2013/intellij-awesome-console-x/pull/18">PR#18</a>
	 */
	public void testHostPortInConsoleShouldNotCauseError() {
		System.out.println("PR#18: host:port format should not cause path detection errors");

		String[] hostPortLines = {
			"Server listening on localhost:3000",
			"Connected to database at 127.0.0.1:5432",
			"Redis connection established at redis:6379",
			"Proxy forwarding to upstream:8080",
			"MySQL running on mysql:3306"
		};

		for (String line : hostPortLines) {
			List<FileLinkMatch> results = filter.detectPaths(line);
			assertNotNull("Detection should return non-null for: " + line, results);
		}
	}

	/**
	 * 测试包含类型注解的控制台输出不应导致路径检测异常
	 * 如 TypeScript 的 param:string, Java 的 Map:Entry 等
	 *
	 * @see <a href="https://github.com/github-2013/intellij-awesome-console-x/pull/18">PR#18</a>
	 */
	public void testTypeAnnotationInConsoleShouldNotCauseError() {
		System.out.println("PR#18: Type annotations should not cause path detection errors");

		String[] typeAnnotationLines = {
			"Type error: Property 'name' is missing in type 'Foo:String'",
			"Expected param:number but got param:string",
			"Cannot assign Map:Entry to Map:Value"
		};

		for (String line : typeAnnotationLines) {
			List<FileLinkMatch> results = filter.detectPaths(line);
			assertNotNull("Detection should return non-null for: " + line, results);
		}
	}

	/**
	 * 测试包含 file:// URI 的控制台输出不应导致路径检测异常
	 *
	 * @see <a href="https://github.com/github-2013/intellij-awesome-console-x/pull/18">PR#18</a>
	 */
	public void testFileUriInConsoleShouldNotCauseError() {
		System.out.println("PR#18: file:// URIs should not cause path detection errors");

		String[] fileUriLines = {
			"Opening file:///C:/Users/dev/project/index.html",
			"Source: file:///home/user/workspace/app.js",
			"file://localhost/share/document.pdf"
		};

		for (String line : fileUriLines) {
			List<FileLinkMatch> results = filter.detectPaths(line);
			assertNotNull("Detection should return non-null for: " + line, results);
		}
	}

	/**
	 * 测试混合场景：一行中同时包含合法文件路径和 URL/伪协议
	 * 确保合法路径仍然能被正确检测，而非法路径不会导致异常
	 *
	 * @see <a href="https://github.com/github-2013/intellij-awesome-console-x/pull/18">PR#18</a>
	 */
	public void testMixedPathAndUrlInSameLineShouldNotCauseError() {
		System.out.println("PR#18: Mixed path and URL in same line should work correctly");

		// 同一行中包含文件路径和 URL
		String mixedLine = "Error in src/main/java/App.java while fetching http://api.example.com:8080/data";
		List<FileLinkMatch> pathResults = filter.detectPaths(mixedLine);
		assertNotNull("Path detection should return non-null", pathResults);

		// 文件路径部分应该被检测到
		List<String> detectedPaths = pathResults.stream().map(it -> it.match).collect(Collectors.toList());
		boolean foundJavaFile = detectedPaths.stream().anyMatch(p -> p.contains("App.java"));
		assertTrue("Should detect the Java file path", foundJavaFile);

		// URL 部分应该被 URL 检测器检测到
		List<URLLinkMatch> urlResults = filter.detectURLs(mixedLine);
		assertFalse("Should detect the URL", urlResults.isEmpty());
	}

	/**
	 * 测试 webpack 伪协议路径不应导致异常
	 *
	 * @see <a href="https://github.com/github-2013/intellij-awesome-console-x/pull/18">PR#18</a>
	 */
	public void testWebpackPseudoPathShouldNotCauseError() {
		System.out.println("PR#18: Webpack pseudo paths should not cause errors");

		String[] webpackLines = {
			"webpack:///src/components/App.vue",
			"webpack-internal:///./node_modules/vue/dist/vue.runtime.esm.js",
			"webpack:///./src/index.ts?abc123"
		};

		for (String line : webpackLines) {
			List<FileLinkMatch> results = filter.detectPaths(line);
			assertNotNull("Detection should return non-null for: " + line, results);
		}
	}

	/**
	 * 测试 data: URI 不应导致路径检测异常
	 *
	 * @see <a href="https://github.com/github-2013/intellij-awesome-console-x/pull/18">PR#18</a>
	 */
	public void testDataUriShouldNotCauseError() {
		System.out.println("PR#18: data: URIs should not cause path detection errors");

		String dataUriLine = "Background image: data:image/png;base64,iVBORw0KGgoAAAANSUhEUg==";
		List<FileLinkMatch> results = filter.detectPaths(dataUriLine);
		assertNotNull("Detection should return non-null", results);
	}

	// ==================== VS Code 借鉴特性测试：#L 锚点、自然语言行列号、括号配平 ====================

	/**
	 * 测试 GitHub / Markdown 风格的 #L 行列号锚点（#L10、#L10C5、#L10-L20 及 file://...#L10）
	 */
	public void testHashLineAndColumnAnchorSyntax() throws Exception {
		// 正向：单行号、行列号、小写、行号范围、引号路径、括号包围
		assertPathDetection("Check src/App.tsx#L42 for details", "src/App.tsx#L42", 42, 0);
		assertPathDetection("Check src/App.tsx#L42C10 for details", "src/App.tsx#L42C10", 42, 10);
		assertPathDetection("Check src/App.tsx#l42c10 for details", "src/App.tsx#l42c10", 42, 10);
		assertPathDetection("Range src/App.tsx#L42-L50 here", "src/App.tsx#L42-L50", 42, 0);
		assertPathDetection("Range src/App.tsx#L42-50 here", "src/App.tsx#L42-50", 42, 0);
		assertPathDetection("Range src/App.tsx#L42C5-L50C12 here", "src/App.tsx#L42C5-L50C12", 42, 5);
		assertPathDetection("Quoted \"src/test/resources/中文 空格.txt\"#L15C4 here", "\"src/test/resources/中文 空格.txt\"#L15C4", 15, 4);
		assertPathDetection("In parens (src/App.tsx#L42C10):", "src/App.tsx#L42C10", 42, 10);
		assertPathDetection("Question See src/App.tsx#L42?", "src/App.tsx#L42", 42, 0);

		// 反向：路径与 #L 之间有空格时，#L42 不属于路径行号；非 #L 数字的普通锚点不解析为行号
		assertPathDetection("Updated src/App.tsx #L42", "src/App.tsx", 0, 0);
		FileLinkMatch sectionMatch = assertPathDetection("See docs/README.md#section", "docs/README.md#section").get(0);
		Assert.assertEquals("普通 #section 锚点不应解析出非零行号", 0, sectionMatch.linkedRow);

		// Windows file:///C:/...#L10 路径规范化验证
		Assert.assertEquals(
				"Windows file:///C:/ 应剥离前导斜杠与 #L 锚点",
				"C:/Users/dev/App.java",
				filter.getFileFromUrl("file:///C:/Users/dev/App.java#L10C5")
		);

		// file:// URL 携带 #L 行列号锚点时，存在的文件应生成带行列号的 SingleFileFileHyperlinkInfo，且 applyFilter 不产生重复项
		Path tempFile = Files.createTempFile("awesome-hash-url-", ".java");
		try {
			String fileUriWithAnchor = "file://" + tempFile.toAbsolutePath().toString().replace('\\', '/') + "#L24C8";
			List<Filter.ResultItem> urlItems = filter.extractUrlLinksFromLine("See " + fileUriWithAnchor, 0);
			Assert.assertEquals("存在的文件 file://#L24C8 应生成超链接", 1, urlItems.size());
			Assert.assertTrue(
					"带 #L 行列号的 file:// 链接应生成文件超链接以支持跳转行列",
					urlItems.get(0).getHyperlinkInfo() instanceof SingleFileFileHyperlinkInfo
			);

			// applyFilter 整体入口不应因文件通道与 URL 通道同时命中而产生两条同区间链接
			String fullLine = "See " + fileUriWithAnchor;
			Filter.Result fullResult = filter.applyFilter(fullLine, fullLine.length());
			Assert.assertNotNull(fullResult);
			Assert.assertEquals("applyFilter 应去重同区间链接", 1, fullResult.getResultItems().size());

			// #L0 或超大行号溢出时仍应生成 SingleFileFileHyperlinkInfo 在 IDE 打开，而非退回外部浏览器
			String zeroAnchorUri = "file://" + tempFile.toAbsolutePath().toString().replace('\\', '/') + "#L0";
			List<Filter.ResultItem> zeroItems = filter.extractUrlLinksFromLine("See " + zeroAnchorUri, 0);
			Assert.assertEquals(1, zeroItems.size());
			Assert.assertTrue(zeroItems.get(0).getHyperlinkInfo() instanceof SingleFileFileHyperlinkInfo);

			// 反向：不存在的 file://#L24 不应成链
			List<Filter.ResultItem> missingItems = filter.extractUrlLinksFromLine(
					"See file:///nonexistent/path/missing_anchor_file.java#L24", 0
			);
			Assert.assertTrue("不存在的文件 file://#L24 不应成链", missingItems.isEmpty());
		} finally {
			Files.deleteIfExists(tempFile);
		}
	}

	/**
	 * 测试扩充的自然语言行列号变体（空白后跟 line、单双引号后跟 line、括号内 line/column、无逗号 column）
	 */
	public void testNaturalLanguageRowAndColumnVariants() {
		// 正向：带扩展名文件后空白跟 line / column
		assertPathDetection("Syntax error in script.sh line 24: unexpected EOF", "script.sh line 24", 24, 0);
		assertPathDetection("Error in src/main.py: line 42 column 8", "src/main.py: line 42 column 8", 42, 8);
		assertPathDetection("Error in src/main.py, on line 42, col 5", "src/main.py, on line 42, col 5", 42, 5);
		assertPathDetection("Error in 'build.gradle' line 14", "'build.gradle' line 14", 14, 0);
		assertPathDetection("Error in 'build.gradle' on line 14, column 3", "'build.gradle' on line 14, column 3", 14, 3);
		assertPathDetection("File \"src/test/resources/中文 空格.txt\" line 18 column 3", "\"src/test/resources/中文 空格.txt\" line 18 column 3", 18, 3);
		assertPathDetection("Location: src/api/service.ts(line 29, column 50)", "src/api/service.ts(line 29, column 50)", 29, 50);
		assertPathDetection("Location: src/api/service.ts(line 29)", "src/api/service.ts(line 29)", 29, 0);

		// 反向 1：普通英文单词后跟 on line 42 不应把普通单词与行号拼成路径
		List<FileLinkMatch> matches = filter.detectPaths("Error on line 42 in src/main.py");
		Assert.assertTrue(
				"不应把普通单词 Error 与 on line 42 拼成带行号匹配",
				matches.stream().noneMatch(m -> m.match.contains("Error on line"))
		);
		// 反向 2：版本号 1.5 的纯数字小数部分不应被当成文件扩展名吞入 line 3
		List<FileLinkMatch> versionMatches = filter.detectPaths("version 1.5 line 3 has errors");
		Assert.assertTrue(
				"纯数字小数 1.5 不应与 line 3 拼成带行号路径",
				versionMatches.stream().noneMatch(m -> m.match.contains("1.5 line"))
		);
		// 反向 3：无扩展名普通标识符后接 (line 10) 不应识别为带行号路径
		List<FileLinkMatch> callMatches = filter.detectPaths("call print(line 10) in console");
		Assert.assertTrue(
				"函数调用 print(line 10) 不应解析出行号",
				callMatches.stream().noneMatch(m -> m.linkedRow == 10)
		);
		// 反向 4：数字后紧贴字母/Unicode/小数（如 24ms、24毫秒、24.5）不应截断解析为第 24 行
		assertPathDetection("Executed script.sh line 24ms elapsed", "script.sh", 0, 0);
		assertPathDetection("Executed script.sh line 24毫秒 elapsed", "script.sh", 0, 0);
		assertPathDetection("Executed script.sh line 24.5s elapsed", "script.sh", 0, 0);
		// 反向 5：行号后跟普通数字或逗号统计（无 col/column）不应误判为列号
		assertPathDetection("HTTP log src/main.py:42 200 OK", "src/main.py:42", 42, 0);
		assertPathDetection("Summary: src/main.py, on line 10, 5 errors found", "src/main.py, on line 10", 10, 0);
		assertPathDetection("Summary: src/main.py:42, 5 errors found", "src/main.py:42", 42, 0);

		// 正向：冒号行号后紧贴逗号列号（GCC/Clang 风格 file:row,col）
		assertPathDetection("foo.c:10,5: error: expected ';'", "foo.c:10,5", 10, 5);
		assertPathDetection("src/main.ts:10,5", "src/main.ts:10,5", 10, 5);
		// 正向：冒号行号后跟 ".数字"（Go 覆盖率 file.go:10.5,12.3）仍保留行号
		assertPathDetection("cover src/app/main.go:10.5,12.3 1 0", "src/app/main.go:10", 10, 0);
		// 正向：紧跟扩展名的括号行号后接 ".xxx" 时，仍按 "文件(行号)" 解析
		assertPathDetection("Check Foo.java(10).bar", "Foo.java(10)", 10, 0);
		// 反向：无扩展名文件名中的 (1) 仍属于文件名本身
		assertPathDetection("Saved src/report(1).pdf", "src/report(1).pdf", 0, 0);
	}

	/**
	 * 测试 URL 与路径的括号配平及句末标点符号剥离
	 */
	public void testBalancedParenthesesAndTrailingPunctuationStripping() {
		// 正向：Markdown 链接中包含配平括号（如 Wikipedia 词条）
		assertURLDetection(
				"See [Parenthesis](https://en.wikipedia.org/wiki/Parenthesis_(disambiguation)) for info",
				"https://en.wikipedia.org/wiki/Parenthesis_(disambiguation)"
		);
		// 正向：括号短语末尾的 URL（左括号不在 URL 开头）
		assertURLDetection(
				"(see https://example.com/docs/guide)",
				"https://example.com/docs/guide"
		);
		// 正向：未闭合左括号 + URL 内部自带配平括号，不应误删属于 URL 内部的右括号
		assertURLDetection(
				"(https://en.wikipedia.org/wiki/Parenthesis_(disambiguation)",
				"https://en.wikipedia.org/wiki/Parenthesis_(disambiguation)"
		);
		// 正向：URL 中间出现未配平右括号、但末尾是配平括号时，末尾配平括号应保留
		assertURLDetection(
				"Check https://example.com/a)b_(c) here",
				"https://example.com/a)b_(c)"
		);
		// 正向：句末标点剥离（. , ; ?）及与单引号、括号的组合
		assertURLDetection("Visit https://example.com/docs.", "https://example.com/docs");
		assertURLDetection("Visit 'https://example.com/docs'.", "https://example.com/docs");
		assertURLDetection("Is it https://example.com/docs?", "https://example.com/docs");
		assertURLDetection("Check (https://example.com/docs).", "https://example.com/docs");
		assertURLDetection(
				"Read [Wiki](https://en.wikipedia.org/wiki/Parenthesis_(disambiguation)).",
				"https://en.wikipedia.org/wiki/Parenthesis_(disambiguation)"
		);

		// 反向：URL 自身合法的尾部 ! 或查询参数中的 ? 不应被误剥离
		assertURLDetection(
				"See https://en.wikipedia.org/wiki/Yahoo! now",
				"https://en.wikipedia.org/wiki/Yahoo!"
		);
		assertURLDetection(
				"Query https://example.com/search?q=why? now",
				"https://example.com/search?q=why?"
		);

		// 正向：文件路径本身含配平括号且位于外层括号短语末尾
		assertPathDetection("(see src/app_(v2)_dir/file(1).ts)", "src/app_(v2)_dir/file(1).ts");
		// 反向：文件路径内部含配平括号时不应被拆断，完整外层括号包裹应正常剥离外层括号
		assertPathDetection("Modified src/app_(v2)_dir/file(1).ts", "src/app_(v2)_dir/file(1).ts");
		assertPathDetection("(src/app_(v2)_dir/file(1).ts)", "src/app_(v2)_dir/file(1).ts");
	}
}
