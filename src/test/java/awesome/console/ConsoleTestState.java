package awesome.console;

import awesome.console.config.AwesomeConsoleConfig;
import awesome.console.config.AwesomeConsoleConfigForm;
import awesome.console.config.IndexManagementService;
import com.intellij.execution.filters.Filter;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.Disposer;
import java.lang.reflect.Field;
import java.util.Map;

/** 集中处理公开接口无法准备的测试状态，不为测试扩展插件接口。 */
final class ConsoleTestState {
    private ConsoleTestState() {}

    static AwesomeConsoleConfigForm createForm(AwesomeConsoleConfig config) throws ReflectiveOperationException {
        config.createComponent();
        Field field = AwesomeConsoleConfig.class.getDeclaredField("form");
        field.setAccessible(true);
        return (AwesomeConsoleConfigForm) field.get(config);
    }

    static void evictProviderFilter(Project project) throws ReflectiveOperationException {
        Field field = AwesomeLinkFilterProvider.class.getDeclaredField("cache");
        field.setAccessible(true);
        Object removed = ((Map<?, ?>) field.get(null)).remove(project);
        if (removed instanceof Filter[] filters && filters.length > 0 && filters[0] instanceof AwesomeLinkFilter filter) {
            Disposer.dispose(filter);
        }
    }

    @SuppressWarnings("unchecked")
    static Map<String, Long> rebuildTimes() throws ReflectiveOperationException {
        Field field = IndexManagementService.class.getDeclaredField("LAST_REBUILD_TIME");
        field.setAccessible(true);
        return (Map<String, Long>) field.get(null);
    }
}
