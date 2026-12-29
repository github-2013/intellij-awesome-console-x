package awesome.console.config;

import com.intellij.openapi.components.State;
import com.intellij.openapi.util.JDOMUtil;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;
import java.io.InputStream;
import org.jdom.Element;

/**
 * 状态名 / 存储文件 / 设置页 id 专属化测试。
 * <p>
 * 旧状态名与上游 Awesome Console 插件完全相同，两者同时安装会触发
 * ComponentStoreImpl 的 "Conflicting component name"，因此本插件必须与上游解耦。
 * 本插件刻意不迁移旧状态：改名后旧文件不再被读取，避免误读可能属于上游插件的配置。
 */
public class AwesomeConsoleStorageStateSpecTest extends BasePlatformTestCase {

    /**
     * 状态名与存储文件名必须与上游插件区分开，否则平台注册组件时仍会冲突。
     * 断言用字面量，避免与生产常量同源自证。
     */
    public void testStateSpecIsPluginSpecific() {
        State state = AwesomeConsoleStorage.class.getAnnotation(State.class);
        assertNotNull(state);
        assertEquals("Awesome Console X Config", state.name());
        assertEquals(1, state.storages().length);
        assertEquals("awesomeconsolex.xml", state.storages()[0].value());
    }

    /**
     * 设置页扩展 id 同样不能与上游重复，否则该项修复可以独立回退而测试全绿。
     */
    public void testPluginXmlConfigurableIdIsPluginSpecific() throws Exception {
        Element root;
        try (InputStream stream = getClass().getResourceAsStream("/META-INF/plugin.xml")) {
            assertNotNull(stream);
            root = JDOMUtil.load(stream);
        }

        for (Element extensions : root.getChildren("extensions")) {
            for (Element child : extensions.getChildren("applicationConfigurable")) {
                if (AwesomeConsoleConfig.class.getName().equals(child.getAttributeValue("instance"))) {
                    assertEquals("awesome.console.x.config.AwesomeConsoleConfig", child.getAttributeValue("id"));
                    return;
                }
            }
        }
        fail("未注册 AwesomeConsoleConfig 设置页");
    }

    public void testLoadStateRepairsOnlyInvalidLineLength() {
        AwesomeConsoleStorage saved = new AwesomeConsoleStorage();
        saved.SPLIT_ON_LIMIT = true;
        AwesomeConsoleStorage loaded = new AwesomeConsoleStorage();
        for (int length : new int[]{0, -1, 1, 256}) {
            saved.LINE_MAX_LENGTH = length;
            loaded.loadState(saved);
            assertEquals(length > 0 ? length : AwesomeConsoleDefaults.DEFAULT_LINE_MAX_LENGTH, loaded.LINE_MAX_LENGTH);
            assertTrue(loaded.SPLIT_ON_LIMIT);
        }
    }
}
