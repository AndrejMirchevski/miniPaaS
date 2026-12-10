package dev.minipaas.backend.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.forwardedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.hamcrest.Matchers;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import dev.minipaas.backend.build.LocalImages;
import dev.minipaas.backend.k8s.KubeAppCleaner;
import dev.minipaas.backend.k8s.PodLogService;
import dev.minipaas.backend.k8s.RuntimeStatusService;

/** The dashboard is served at / and works offline (no external resources). */
@SpringBootTest
@AutoConfigureMockMvc
class DashboardTest {

    @Autowired
    MockMvc mvc;

    // Same mocks as AppControllerTest, so the Spring context is shared and k3s is never asked.
    @MockitoBean
    RuntimeStatusService runtime;

    @MockitoBean
    PodLogService podLogs;

    @MockitoBean
    KubeAppCleaner kubeCleaner;

    @MockitoBean
    LocalImages localImages;

    @Test
    void rootServesTheDashboard() throws Exception {
        mvc.perform(get("/")).andExpect(status().isOk()).andExpect(forwardedUrl("index.html"));
        mvc.perform(get("/index.html"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith("text/html"))
                .andExpect(content().string(Matchers.containsString("<title>MiniPaaS")))
                .andExpect(content().string(Matchers.containsString("/js/apps.js")));
    }

    @ParameterizedTest
    @CsvSource({
            "/css/app.css, text/css",
            "/js/api.js, text/javascript",
            "/js/ui.js, text/javascript",
            "/js/apps.js, text/javascript",
            "/new.html, text/html",
            "/js/new-app.js, text/javascript",
            "/app.html, text/html",
            "/js/app.js, text/javascript",
            "/js/logpanel.js, text/javascript",
            "/js/stream.js, text/javascript",
            "/favicon.svg, image/svg+xml",
    })
    void assetsAreServedWithTheRightType(String path, String type) throws Exception {
        // ES modules only load with a JavaScript MIME type.
        mvc.perform(get(path))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(type));
    }

    /** src/href/url()/@import/import/fetch/EventSource pointing to http(s):// or //host. */
    private static final Pattern EXTERNAL = Pattern.compile(
            "(?i)(?:(?:src|href|action)\\s*=\\s*[\"']?|url\\(\\s*[\"']?|@import\\s+[\"']?|\\bfrom\\s+[\"']"
                    + "|\\bimport\\s*\\(\\s*[\"']|\\bfetch\\s*\\(\\s*[\"'`]|EventSource\\s*\\(\\s*[\"'`])"
                    + "\\s*(?:https?:)?//");

    @Test
    void dashboardWorksOfflineWithoutExternalResources() throws IOException {
        Resource[] files = new PathMatchingResourcePatternResolver().getResources("classpath:static/**/*.*");
        assertThat(files).as("static files").hasSizeGreaterThanOrEqualTo(5);
        List<String> external = new ArrayList<>();
        for (Resource f : files) {
            String text = f.getContentAsString(StandardCharsets.UTF_8);
            Matcher m = EXTERNAL.matcher(text);
            while (m.find()) {
                int end = Math.min(text.length(), m.end() + 40);
                external.add(f.getFilename() + ": " + text.substring(m.start(), end).lines().findFirst().orElse(""));
            }
        }
        assertThat(external).as("external references (the dashboard must work offline)").isEmpty();
    }

    @Test
    void offlineGuardCatchesExternalReferences() {
        for (String bad : List.of("<script src=\"https://cdn.example/x.js\">", "<link href='//fonts.example/css'>",
                "@import url(https://x)", "import x from \"https://esm.sh/y\"", "src: url('//x/font.woff2')")) {
            assertThat(EXTERNAL.matcher(bad).find()).as(bad).isTrue();
        }
        for (String ok : List.of("<a href=\"/new.html\">", "xmlns=\"http://www.w3.org/2000/svg\"",
                "\"Builds run at http://<name>.localhost\"", "import { h } from \"./ui.js\"")) {
            assertThat(EXTERNAL.matcher(ok).find()).as(ok).isFalse();
        }
    }
}
