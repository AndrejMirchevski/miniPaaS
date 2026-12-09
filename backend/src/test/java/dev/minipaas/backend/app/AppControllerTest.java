package dev.minipaas.backend.app;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import dev.minipaas.backend.build.BuildRepository;

@SpringBootTest
@AutoConfigureMockMvc
class AppControllerTest {

    @Autowired
    MockMvc mvc;

    @Autowired
    AppRepository apps;

    @Autowired
    BuildRepository builds;

    /** The in-memory DB is shared by all test classes in this JVM: delete builds (FK) before apps. */
    @BeforeEach
    void emptyDatabase() {
        builds.deleteAll();
        apps.deleteAll();
    }

    private ResultActions register(String json) throws Exception {
        return mvc.perform(post("/api/apps").contentType(MediaType.APPLICATION_JSON).content(json));
    }

    private ResultActions registerDemo() throws Exception {
        return register("""
                {"name": "demo", "gitUrl": "file:///home/andrej/minipaas", "subfolder": "./demo-app/"}""");
    }

    @Test
    void registersAppWithDefaults() throws Exception {
        registerDemo()
                .andExpect(status().isCreated())
                .andExpect(header().string("Location", "/api/apps/demo"))
                .andExpect(jsonPath("$.name").value("demo"))
                .andExpect(jsonPath("$.gitUrl").value("file:///home/andrej/minipaas"))
                .andExpect(jsonPath("$.subfolder").value("demo-app"))
                .andExpect(jsonPath("$.port").value(8080))
                .andExpect(jsonPath("$.url").value("http://demo.localhost"))
                .andExpect(jsonPath("$.status").value("NOT_DEPLOYED"))
                .andExpect(jsonPath("$.createdAt").isString());
    }

    @Test
    void listsAppsSortedByName() throws Exception {
        register("""
                {"name": "zeta", "gitUrl": "https://github.com/x/zeta.git", "port": 3000}""")
                .andExpect(status().isCreated());
        registerDemo().andExpect(status().isCreated());

        mvc.perform(get("/api/apps"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(2)))
                .andExpect(jsonPath("$[0].name").value("demo"))
                .andExpect(jsonPath("$[1].name").value("zeta"))
                .andExpect(jsonPath("$[1].subfolder").value("."))
                .andExpect(jsonPath("$[1].port").value(3000));
    }

    @Test
    void getsOneApp() throws Exception {
        registerDemo();
        mvc.perform(get("/api/apps/demo"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.url").value("http://demo.localhost"));
    }

    @Test
    void unknownAppIs404Problem() throws Exception {
        mvc.perform(get("/api/apps/nope"))
                .andExpect(status().isNotFound())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.detail").value("App 'nope' not found"));
    }

    @Test
    void duplicateNameIs409() throws Exception {
        registerDemo().andExpect(status().isCreated());
        registerDemo()
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value("App 'demo' already exists"));
    }

    @Test
    void invalidInputIs400WithFieldErrors() throws Exception {
        register("""
                {"name": "Bad_Name", "gitUrl": "https://user:pw@github.com/x/y.git", "subfolder": "../up"}""")
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.title").value("Validation failed"))
                .andExpect(jsonPath("$.errors.name").exists())
                .andExpect(jsonPath("$.errors.gitUrl").value("must not contain credentials"))
                .andExpect(jsonPath("$.errors.subfolder").exists());
    }

    @Test
    void missingFieldsAndBadPortAre400() throws Exception {
        register("""
                {"name": "", "port": 70000}""")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors.name").exists())
                .andExpect(jsonPath("$.errors.gitUrl").exists())
                .andExpect(jsonPath("$.errors.port").exists());
    }

    @Test
    void malformedJsonIs400() throws Exception {
        register("{not json").andExpect(status().isBadRequest());
    }

    @Test
    void deletesApp() throws Exception {
        registerDemo();
        mvc.perform(delete("/api/apps/demo")).andExpect(status().isNoContent());
        mvc.perform(get("/api/apps/demo")).andExpect(status().isNotFound());
        mvc.perform(delete("/api/apps/demo")).andExpect(status().isNotFound());
    }

    @Test
    void errorResponsesDoNotLeakStackTraces() throws Exception {
        register("{not json")
                .andExpect(content().string(not(containsString("Exception"))));
    }
}
