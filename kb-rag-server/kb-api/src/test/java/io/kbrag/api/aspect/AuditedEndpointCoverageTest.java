package io.kbrag.api.aspect;

import io.kbrag.api.annotation.AuditedOperation;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;

import java.lang.reflect.Method;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 防止新增管理端写接口时漏掉操作审计：每个写接口要么带审计注解，要么在这里写明不审计的理由。
 *
 * @author owlzhangfq@gmail.com
 */
class AuditedEndpointCoverageTest {

    /** 没有管理端登录主体，或者由专门的记录负责（登录审计、开放接口调用审计、注册审核记录）。 */
    private static final Set<String> RECORDED_ELSEWHERE = Set.of(
            "AuthController", "SsoController", "RegistrationController", "RegistrationReviewController",
            "KnowledgeMcpController", "KnowledgeOpenApiController", "MemoryMcpController", "MemoryOpenApiController");

    /** 员工本人的会话与反馈，不是管理操作。 */
    private static final Set<String> EMPLOYEE_OWNED = Set.of(
            "EmployeeConversationController", "EmployeeFeedbackController", "ResourceVisitController");

    /** 不改变任何已保存数据：预估、试算、检索调试与连通性测试。 */
    private static final Set<String> READ_ONLY = Set.of(
            "AppController#chatPreview", "AppController#chatPreviewStream", "EvalRunController#estimate",
            "ExtSourceController#test", "KnowledgeBaseController#previewChatImport",
            "MemoryLibraryController#searchDebug", "SearchController#search");

    @Test
    void everyConsoleWriteIsAuditedOrExplicitlyExempt() throws Exception {
        Set<String> unaudited = new TreeSet<>();
        int inspected = 0;
        ClassPathScanningCandidateComponentProvider scanner = new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AnnotationTypeFilter(RestController.class));
        for (BeanDefinition definition : scanner.findCandidateComponents("io.kbrag.api.controller")) {
            Class<?> controller = Class.forName(definition.getBeanClassName());
            if (RECORDED_ELSEWHERE.contains(controller.getSimpleName())
                    || EMPLOYEE_OWNED.contains(controller.getSimpleName())) {
                continue;
            }
            for (Method method : controller.getDeclaredMethods()) {
                if (!writes(method)) {
                    continue;
                }
                inspected++;
                if (!method.isAnnotationPresent(AuditedOperation.class)) {
                    unaudited.add(controller.getSimpleName() + "#" + method.getName());
                }
            }
        }

        assertTrue(inspected > READ_ONLY.size(), "no write endpoint was inspected");
        assertEquals(new TreeSet<>(READ_ONLY), unaudited);
    }

    private boolean writes(Method method) {
        RequestMapping mapping = AnnotatedElementUtils.findMergedAnnotation(method, RequestMapping.class);
        return mapping != null && Set.of(mapping.method()).stream()
                .anyMatch(verb -> verb != RequestMethod.GET && verb != RequestMethod.HEAD);
    }
}
