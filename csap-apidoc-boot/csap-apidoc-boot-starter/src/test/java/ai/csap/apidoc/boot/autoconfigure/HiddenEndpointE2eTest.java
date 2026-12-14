package ai.csap.apidoc.boot.autoconfigure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.stream.Collectors;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.MethodParameter;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import ai.csap.apidoc.ApiStrategyType;
import ai.csap.apidoc.boot.autoconfigure.hiddene2e.HiddenReq;
import ai.csap.apidoc.boot.autoconfigure.hiddene2e.OpenController;
import ai.csap.apidoc.boot.autoconfigure.hiddene2e.SecretController;
import ai.csap.apidoc.database.DatabaseParamGroupStrategy;
import ai.csap.apidoc.database.autoconfigure.DatabaseAutoConfiguration;
import ai.csap.apidoc.model.CsapDocMethod;
import ai.csap.apidoc.model.CsapDocModelController;
import ai.csap.apidoc.model.CsapDocResponse;
import ai.csap.apidoc.runtime.autoconfigure.RuntimeFilterAutoConfiguration;
import ai.csap.apidoc.service.ApidocContext;
import ai.csap.apidoc.strategy.store.RuleJson;
import ai.csap.validation.ValidateIntercept;
import ai.csap.validation.factory.DefaultValidateFactoryImpl;
import ai.csap.validation.factory.IValidateFactory;
import ai.csap.validation.properties.ValidationMode;
import ai.csap.validation.properties.ValidationProperties;
import ai.csap.validation.runtime.ValidationExecutor;

/**
 * 隐藏接口和隐藏类只是不进文档:返回字段过滤和请求校验照常生效。
 */
class HiddenEndpointE2eTest {

    @Configuration
    @EnableWebMvc
    @Import({OpenController.class, SecretController.class})
    @EnableApidoc(value = "ai.csap.apidoc.boot.autoconfigure.hiddene2e", paramType = ApiStrategyType.DATABASE)
    static class App {
        @Bean
        DataSource dataSource() {
            JdbcDataSource ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:hidden_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
            ds.setUser("sa");
            return ds;
        }
    }

    private static final String RULE = "{\"request\":{\"req.name\":{\"include\":true,\"required\":true,"
            + "\"validate\":[{\"type\":\"NotEmpty\",\"code\":\"1001\",\"message\":\"名称不能为空\"}]}},"
            + "\"response\":{\"id\":{\"include\":true}}}";

    private static final List<String> ENDPOINTS = List.of("/open/visible", "/open/secret-annotation",
            "/open/secret-list", "/secret-class/call");

    private static final List<String> KEYS = List.of(
            OpenController.class.getName() + ".visible",
            OpenController.class.getName() + ".byAnnotation",
            OpenController.class.getName() + ".byList",
            SecretController.class.getName() + ".call");

    @Test
    void hiddenEndpointsAreOnlyLeftOutOfTheDocument() {
        new WebApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(ApidocAutoConfiguration.class, DatabaseAutoConfiguration.class,
                        RuntimeFilterAutoConfiguration.class))
                .withUserConfiguration(App.class)
                .withPropertyValues("csap.apidoc.database.poll-interval=0", "csap.apidoc.devtool.enabled=true",
                        "csap.apidoc.runtime.filter.enabled=true")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    DatabaseParamGroupStrategy strategy = ctx.getBean(DatabaseParamGroupStrategy.class);
                    for (String key : KEYS) {
                        strategy.store().save(key, RuleJson.write(RuleJson.read(RULE)), "test");
                    }
                    strategy.reload();
                    CsapDocResponse doc = ApidocContext.cmd(true, false);

                    assertOnlyVisibleDocumented(doc);
                    MockMvc mvc = MockMvcBuilders.webAppContextSetup((WebApplicationContext) ctx).build();
                    for (String path : List.of("/csap/apidoc", "/csap/apidoc/parent", "/csap/openapi.json",
                            "/csap/openapi/postman")) {
                        String body = mvc.perform(get(path)).andReturn().getResponse()
                                         .getContentAsString(StandardCharsets.UTF_8);
                        assertThat(body).as(path).contains("visible")
                                        .doesNotContain("secret-", "SecretController", "secretGroup", "隐藏类接口");
                    }
                    assertFiltered(mvc);
                    assertValidated(ctx.getBean(OpenController.class),
                            ctx.getBean(SecretController.class));

                    // DevTools 改规则后按类重新扫描:隐藏接口的规则不能丢
                    for (Class<?> c : List.of(OpenController.class, SecretController.class)) {
                        ApidocContext.cmd(c.getName(), null, false);
                    }
                    assertOnlyVisibleDocumented(ApidocContext.cmd(false, false));
                    assertFiltered(mvc);
                });
    }

    private static void assertOnlyVisibleDocumented(CsapDocResponse doc) {
        assertThat(doc.getApiList()).extracting(CsapDocModelController::getName)
                                    .containsExactly(OpenController.class.getName());
        assertThat(doc.getApiList().stream().flatMap(c -> c.getMethodList().stream()).map(CsapDocMethod::getName)
                      .collect(Collectors.toList())).containsExactly("visible");
        assertThat(doc.getGroups()).doesNotContain("secretGroup");
    }

    private static void assertFiltered(MockMvc mvc) throws Exception {
        for (String path : ENDPOINTS) {
            String body = mvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"a\"}"))
                             .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
            assertThat(body).as(path).isEqualTo("{\"id\":1}");
        }
    }

    private static void assertValidated(Object open, Object secret) throws Exception {
        // 规则在扫描时登记到全局表,这里的工厂只负责按表执行
        IValidateFactory factory = new DefaultValidateFactoryImpl(null, new ValidationProperties());
        ValidationProperties properties = new ValidationProperties();
        properties.setMode(ValidationMode.ENFORCE);
        ValidationExecutor executor = new ValidationExecutor(properties,
                () -> List.of(new ValidateIntercept(factory)), List::of);
        for (String key : KEYS) {
            Object bean = key.startsWith(SecretController.class.getName()) ? secret : open;
            MethodParameter parameter = new HandlerMethod(bean, key.substring(key.lastIndexOf('.') + 1),
                    HiddenReq.class).getMethodParameters()[0];
            assertThatThrownBy(() -> executor.validate(parameter, new HiddenReq()))
                    .as(key).hasMessageContaining("名称不能为空");
        }
    }
}
